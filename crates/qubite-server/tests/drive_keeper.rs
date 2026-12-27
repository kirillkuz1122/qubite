//! Кладовщик: клиент через маршруты на свободном порту даёт то же, что `Disk` напрямую,
//! ошибки связи понятны, большой файл идёт потоком, обрыв виден читающему.

use std::{
    net::SocketAddr,
    path::PathBuf,
    sync::Arc,
    time::{Duration, Instant},
};

use axum::body::Bytes;
use futures_util::StreamExt;
use qubite_objects::Sha256;
use qubite_server::drive::{
    MAX_CHUNK,
    disk::Disk,
    keeper::{self, Client},
    store::{Opened, Part, Place, StoreError},
};
use qubite_testkit::fake_http::{self, Action, FakeHttp};
use sha2::{Digest, Sha256 as Hasher};
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    net::TcpListener,
};
use uuid::Uuid;

const SECRET: &str = "keeper-test-secret-0123456789abcdef0123456789";
const ALIEN: &str = "alien-test-secret-fedcba9876543210fedcba9876";

/// Своя папка на тест; в конце убирается.
struct Temp(PathBuf);

impl Temp {
    fn new() -> Self {
        Self(std::env::temp_dir().join(format!("qubite-keeper-{}", Uuid::now_v7())))
    }
}

impl Drop for Temp {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

/// Кладовщик на свободном порту: диск, адрес, клиент с тем же секретом.
struct Keeper {
    dir: Temp,
    disk: Arc<Disk>,
    addr: SocketAddr,
    url: String,
    task: tokio::task::JoinHandle<()>,
    client: Client,
}

impl Keeper {
    async fn start() -> Self {
        let dir = Temp::new();
        let disk = Arc::new(Disk::new(&dir.0));
        let app = keeper::router(disk.clone(), SECRET);
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let task = tokio::spawn(async move {
            let _ = axum::serve(listener, app).await;
        });
        let url = format!("http://{addr}");
        let client = Client::new(&url, SECRET).unwrap();
        Self {
            dir,
            disk,
            addr,
            url,
            task,
            client,
        }
    }
}

impl Drop for Keeper {
    fn drop(&mut self) {
        self.task.abort();
    }
}

/// Ответ через обычный HTTP-клиент: статус, заголовки, тело.
async fn ask(
    addr: SocketAddr,
    method: &str,
    path: &str,
    headers: &[(&str, &str)],
) -> (u16, String) {
    let http = qubite_testkit::http_client();
    let method = reqwest::Method::from_bytes(method.as_bytes()).unwrap();
    let mut request = http.request(method, format!("http://{addr}{path}"));
    for (name, value) in headers {
        request = request.header(*name, *value);
    }
    let response = request.send().await.unwrap();
    let status = response.status().as_u16();
    let body = response.text().await.unwrap_or_default();
    (status, body)
}

fn bearer() -> String {
    format!("Bearer {SECRET}")
}

async fn closed_url() -> String {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    drop(listener);
    format!("http://{addr}")
}

fn sha_of(bytes: &[u8]) -> Sha256 {
    Sha256(Hasher::digest(bytes).into())
}

async fn read_all(opened: Opened) -> Vec<u8> {
    axum::body::to_bytes(opened.body, usize::MAX)
        .await
        .unwrap()
        .to_vec()
}

#[tokio::test]
async fn client_matches_disk_directly() {
    let keeper = Keeper::start().await;
    let disk = &keeper.disk;
    let client = &keeper.client;
    // Тот же диск, но собранный заново: видит только файлы на диске.
    let local = Disk::new(&keeper.dir.0);

    // Место: одна и та же папка — один и тот же размер.
    let direct = disk.space().await.unwrap();
    let remote = client.space().await.unwrap();
    assert_eq!(remote.total, direct.total);
    assert!(remote.total > 0);
    assert!(remote.free > 0 && remote.free <= remote.total);

    // Загрузка кусками: повтор куска, хвост заново, Gap.
    let nonce = Uuid::now_v7().to_string();
    let content = format!("hello {nonce}").into_bytes();
    let cut = content.len() - 6;
    let id = Uuid::now_v7();
    assert_eq!(client.uploaded(id).await.unwrap(), 0);
    assert_eq!(
        client
            .append(id, 0, Bytes::copy_from_slice(&content[..cut]))
            .await
            .unwrap(),
        cut as u64
    );
    assert_eq!(
        client
            .append(id, cut as u64, Bytes::from_static(b"wor"))
            .await
            .unwrap(),
        cut as u64 + 3
    );
    // Ответ потерялся — тот же кусок ещё раз, теперь целиком.
    assert_eq!(
        client
            .append(id, cut as u64, Bytes::copy_from_slice(&content[cut..]))
            .await
            .unwrap(),
        content.len() as u64
    );
    assert_eq!(disk.uploaded(id).await.unwrap(), content.len() as u64);
    match client
        .append(id, content.len() as u64 + 9, Bytes::from_static(b"!"))
        .await
    {
        Err(StoreError::Gap(size)) => assert_eq!(size, content.len() as u64),
        other => panic!("ждали Gap, вышло {other:?}"),
    }
    assert_eq!(client.uploaded(id).await.unwrap(), content.len() as u64);

    // Завершение и повтор: тот же ответ, что и у диска напрямую.
    let first = client.finish(id, content.len() as u64).await.unwrap();
    let second = client.finish(id, content.len() as u64).await.unwrap();
    assert_eq!(first, second);
    assert_eq!(local.finish(id, content.len() as u64).await.unwrap(), first);
    let sha = sha_of(&content);
    assert_eq!(first.sha().unwrap(), sha);
    assert_eq!(first.size, content.len() as u64);
    assert_eq!(first.head(), content);
    assert_eq!(client.uploaded(id).await.unwrap(), 0);

    // Чтение: целиком, с куском, с несуществующим куском.
    let place = Place::whole(sha);
    let whole = client.open(place, None).await.unwrap();
    assert_eq!(
        (whole.size, whole.range.clone()),
        (content.len() as u64, 0..content.len() as u64)
    );
    assert_eq!(read_all(whole).await, content);
    let part = client.open(place, Some(6..9)).await.unwrap();
    assert_eq!(
        (part.size, part.range.clone()),
        (content.len() as u64, 6..9)
    );
    assert_eq!(read_all(part).await, content[6..9]);
    match client.open(place, Some(6..content.len() as u64 + 1)).await {
        Err(StoreError::Range(size)) => assert_eq!(size, content.len() as u64),
        other => panic!("ждали Range, вышло {other:?}"),
    }
    // Диск напрямую отдаёт то же самое.
    let direct = local.open(place, Some(6..9)).await.unwrap();
    assert_eq!(direct.range, 6..9);
    assert_eq!(read_all(direct).await, content[6..9]);

    // Производный файл: put и finish_as.
    let small = Place {
        sha256: sha,
        part: Part::Small,
    };
    client
        .put(small, Bytes::from_static(b"small-picture"))
        .await
        .unwrap();
    assert_eq!(
        read_all(client.open(small, None).await.unwrap()).await,
        b"small-picture"
    );
    assert_eq!(
        read_all(local.open(small, None).await.unwrap()).await,
        b"small-picture"
    );
    let derived_id = Uuid::now_v7();
    client
        .append(derived_id, 0, Bytes::from_static(b"light-video"))
        .await
        .unwrap();
    let light = Place {
        sha256: sha,
        part: Part::Light,
    };
    client.finish_as(derived_id, 11, light).await.unwrap();
    assert_eq!(
        read_all(client.open(light, None).await.unwrap()).await,
        b"light-video"
    );
    assert_eq!(
        read_all(local.open(light, None).await.unwrap()).await,
        b"light-video"
    );

    // Отмена: куски уходят.
    let cancelled = Uuid::now_v7();
    client
        .append(cancelled, 0, Bytes::from_static(b"no"))
        .await
        .unwrap();
    client.cancel(cancelled).await.unwrap();
    assert_eq!(client.uploaded(cancelled).await.unwrap(), 0);
    client.cancel(cancelled).await.unwrap();

    // Сверка и список по первому байту.
    assert!(client.check(sha).await.unwrap());
    assert!(local.check(sha).await.unwrap());
    let from_client = client.list(sha.0[0]).await.unwrap();
    assert_eq!(from_client, local.list(sha.0[0]).await.unwrap());
    assert_eq!(from_client, [(sha, content.len() as u64)]);

    // Удаление: свежее не трогаем, старое убираем вместе с производными.
    assert!(!client.remove(sha, Duration::from_secs(3600)).await.unwrap());
    assert!(client.remove(sha, Duration::ZERO).await.unwrap());
    // Повторное удаление — тоже не ошибка.
    assert!(client.remove(sha, Duration::ZERO).await.unwrap());
    for gone in [Place::whole(sha), small, light] {
        match client.open(gone, None).await {
            Err(StoreError::Missing) => {}
            Err(other) => panic!("ждали Missing, вышло {other:?}"),
            Ok(_) => panic!("ждали Missing, файл нашёлся"),
        }
    }
    assert!(client.list(sha.0[0]).await.unwrap().is_empty());

    // Наоборот: положили диском напрямую — клиент читает и сверяет.
    let written = Uuid::now_v7();
    let body = format!("с диска {nonce}").into_bytes();
    assert_eq!(
        local.append(written, 0, &body).await.unwrap(),
        body.len() as u64
    );
    let done = local.finish(written, body.len() as u64).await.unwrap();
    let from_disk = done.sha().unwrap();
    assert!(client.check(from_disk).await.unwrap());
    let opened = client.open(Place::whole(from_disk), None).await.unwrap();
    assert_eq!(read_all(opened).await, body);
}

#[tokio::test]
async fn gate_refuses_alien_secret_and_other_version() {
    let keeper = Keeper::start().await;

    // Без заголовков и с неверным секретом — 401.
    let (status, _) = ask(keeper.addr, "GET", "/v1/space", &[]).await;
    assert_eq!(status, 401);
    let (status, _) = ask(
        keeper.addr,
        "GET",
        "/v1/space",
        &[
            ("authorization", "Bearer wrong-secret-0123456789abcdef"),
            ("x-qubite-storage", "1"),
        ],
    )
    .await;
    assert_eq!(status, 401);

    // Свой секрет и своя версия — ответ по делу.
    let token = bearer();
    let ok = [("authorization", token.as_str()), ("x-qubite-storage", "1")];
    let (status, body) = ask(keeper.addr, "GET", "/v1/space", &ok).await;
    assert_eq!(status, 200, "{body}");
    assert!(
        body.contains("\"total\"") && body.contains("\"free\""),
        "{body}"
    );

    // Чужая версия — 426 с {error:"version"}.
    let wrong_version = [("authorization", token.as_str()), ("x-qubite-storage", "2")];
    let (status, body) = ask(keeper.addr, "GET", "/v1/space", &wrong_version).await;
    assert_eq!(status, 426);
    assert!(body.contains("\"error\":\"version\""), "{body}");

    // Клиент с чужим секретом — Offline с понятной причиной.
    let alien = Client::new(&keeper.url, ALIEN).unwrap();
    match alien.space().await {
        Err(StoreError::Offline(why)) => assert!(why.contains("секрет"), "{why}"),
        other => panic!("ждали Offline, вышло {other:?}"),
    }

    // Кладовщик старой или новой версии отвечает 426 — клиент говорит про версию.
    let other_version =
        FakeHttp::start([], Action::Respond(426, "{\"error\":\"version\"}".into())).await;
    let client = Client::new(&other_version.root_url(), SECRET).unwrap();
    match client.space().await {
        Err(StoreError::Offline(why)) => assert!(why.contains("версия"), "{why}"),
        other => panic!("ждали Offline, вышло {other:?}"),
    }
}

#[tokio::test]
async fn offline_keeper_is_fast_and_clear() {
    let url = closed_url().await;
    let client = Client::new(&url, SECRET).unwrap();
    let id = Uuid::now_v7();
    let sha = Sha256([5_u8; 32]);
    let started = Instant::now();

    // Обычный запрос — сразу Offline с причиной.
    match client.space().await {
        Err(StoreError::Offline(why)) => assert!(why.contains("кладовщик"), "{why}"),
        other => panic!("ждали Offline, вышло {other:?}"),
    }
    // Кусок и чтение повторяются три раза, но всё равно укладываются раньше 10 с.
    match client.append(id, 0, Bytes::from_static(b"abc")).await {
        Err(StoreError::Offline(why)) => assert!(why.contains("кладовщик"), "{why}"),
        other => panic!("ждали Offline, вышло {other:?}"),
    }
    match client.open(Place::whole(sha), None).await {
        Err(StoreError::Offline(why)) => assert!(why.contains("кладовщик"), "{why}"),
        other => panic!("ждали Offline, вышло {other:?}"),
    }
    // Остальные запросы не повторяются.
    match client.cancel(id).await {
        Err(StoreError::Offline(why)) => assert!(why.contains("кладовщик"), "{why}"),
        other => panic!("ждали Offline, вышло {other:?}"),
    }
    let took = started.elapsed();
    assert!(
        took < Duration::from_secs(10),
        "ждали меньше 10 с, вышло {took:?}"
    );
}

#[tokio::test]
async fn chunks_and_reads_repeat_but_other_requests_do_not() {
    // Первые две попытки обрываются, третья отвечает: кусок повторить безопасно.
    let chunk = FakeHttp::start(
        [
            Action::Close,
            Action::Close,
            Action::Respond(200, "{\"size\":7}".into()),
        ],
        Action::Respond(500, "{\"error\":\"broken\"}".into()),
    )
    .await;
    let client = Client::new(&chunk.root_url(), SECRET).unwrap();
    let started = Instant::now();
    let size = client
        .append(Uuid::now_v7(), 0, Bytes::from_static(b"abcdefg"))
        .await
        .unwrap();
    assert_eq!(size, 7);
    assert_eq!(chunk.received().len(), 3);
    assert!(started.elapsed() >= Duration::from_millis(1200));
    let seen = chunk.received();
    assert_eq!(seen[0].header("x-qubite-storage"), Some("1"));
    let token = bearer();
    assert_eq!(seen[0].header("authorization"), Some(token.as_str()));

    // Чтение файла тоже повторяется до трёх раз.
    let file = FakeHttp::start(
        [
            Action::Close,
            Action::Close,
            Action::Respond(200, "hello".into()),
        ],
        Action::Respond(500, "{\"error\":\"broken\"}".into()),
    )
    .await;
    let reader = Client::new(&file.root_url(), SECRET).unwrap();
    let opened = reader
        .open(Place::whole(Sha256([3_u8; 32])), None)
        .await
        .unwrap();
    assert_eq!(opened.size, 5);
    assert_eq!(read_all(opened).await, b"hello");
    assert_eq!(file.received().len(), 3);

    // Отмена не повторяется: после первого обрыва сразу Offline.
    let once = FakeHttp::start([Action::Close], Action::Respond(204, String::new())).await;
    let strict = Client::new(&once.root_url(), SECRET).unwrap();
    match strict.cancel(Uuid::now_v7()).await {
        Err(StoreError::Offline(why)) => assert!(why.contains("кладовщик"), "{why}"),
        other => panic!("ждали Offline, вышло {other:?}"),
    }
    assert_eq!(once.received().len(), 1);
}

#[tokio::test]
async fn big_file_streams_whole() {
    let keeper = Keeper::start().await;
    // 40 МБ своим содержимым, чтобы не совпало с другими тестами.
    let len = 40 * 1024 * 1024;
    let filler = Uuid::now_v7().to_string();
    let mut data = Vec::with_capacity(len);
    while data.len() < len {
        data.extend_from_slice(filler.as_bytes());
    }
    data.truncate(len);
    let id = Uuid::now_v7();
    for (index, piece) in data.chunks(MAX_CHUNK).enumerate() {
        let offset = (index * MAX_CHUNK) as u64;
        let size = keeper
            .client
            .append(id, offset, Bytes::copy_from_slice(piece))
            .await
            .unwrap();
        assert_eq!(size, offset + piece.len() as u64);
    }
    let done = keeper.client.finish(id, len as u64).await.unwrap();
    let sha = done.sha().unwrap();
    assert_eq!(sha, sha_of(&data));

    let opened = keeper.client.open(Place::whole(sha), None).await.unwrap();
    assert_eq!(opened.size, len as u64);
    assert_eq!(opened.range, 0..len as u64);
    // Читаем потоком, кусок за куском.
    let mut body = opened.body.into_data_stream();
    let mut got = Vec::with_capacity(len);
    while let Some(chunk) = body.next().await {
        got.extend_from_slice(&chunk.unwrap());
    }
    assert_eq!(got.len(), len);
    assert_eq!(got, data);

    // Справочная сверка: диск напрямую отдаёт то же.
    let local = keeper.disk.open(Place::whole(sha), None).await.unwrap();
    assert_eq!(read_all(local).await, data);
}

#[tokio::test]
async fn cut_connection_mid_file_is_an_error() {
    // Сырой сервер: заголовок на 1000 байт, а данных только 100 — и обрыв.
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let server = tokio::spawn(async move {
        let (mut stream, _) = listener.accept().await.unwrap();
        let mut buf = [0_u8; 1024];
        let _ = stream.read(&mut buf).await;
        let head = "HTTP/1.1 200 OK\r\ncontent-length: 1000\r\nconnection: close\r\n\r\n";
        stream.write_all(head.as_bytes()).await.unwrap();
        stream.write_all(&[7_u8; 100]).await.unwrap();
        stream.shutdown().await.unwrap();
    });
    let client = Client::new(&format!("http://{addr}"), SECRET).unwrap();
    let sha = Sha256([9_u8; 32]);
    let opened = client.open(Place::whole(sha), None).await.unwrap();
    assert_eq!((opened.size, opened.range.clone()), (1000, 0..1000));
    let result = axum::body::to_bytes(opened.body, usize::MAX).await;
    assert!(
        result.is_err(),
        "обрыв после 100 из 1000 байт должен быть ошибкой, а не тихим концом"
    );
    server.await.unwrap();

    // То же при чтении куска шаг за шагом: байты дошли, потом ошибка.
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let server = tokio::spawn(async move {
        let (mut stream, _) = listener.accept().await.unwrap();
        let mut buf = [0_u8; 1024];
        let _ = stream.read(&mut buf).await;
        let head = "HTTP/1.1 206 Partial Content\r\ncontent-range: bytes 0-999/5000\r\n\
                    content-length: 1000\r\n\r\n";
        stream.write_all(head.as_bytes()).await.unwrap();
        stream.write_all(&[7_u8; 100]).await.unwrap();
        stream.shutdown().await.unwrap();
    });
    let client = Client::new(&format!("http://{addr}"), SECRET).unwrap();
    let opened = client.open(Place::whole(sha), Some(0..1000)).await.unwrap();
    assert_eq!((opened.size, opened.range.clone()), (5000, 0..1000));
    let mut stream = opened.body.into_data_stream();
    let mut total = 0_usize;
    let mut failed = false;
    while let Some(chunk) = stream.next().await {
        match chunk {
            Ok(bytes) => total += bytes.len(),
            Err(_) => {
                failed = true;
                break;
            }
        }
    }
    assert!(failed, "обрыв на {total} байтах не виден");
    assert!(total < 1000);
    server.await.unwrap();
}

#[tokio::test]
async fn closed_port_url_is_offline() {
    // Тот же отказ, что и у выключенного кладовщика, через готовый помощник.
    let url = fake_http::closed_port_url().await;
    let client = Client::new(&url, SECRET).unwrap();
    assert!(matches!(client.space().await, Err(StoreError::Offline(_))));
}
