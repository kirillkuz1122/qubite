//! Загрузка «Диска» кусками через настоящий HTTP-сервер: продолжение с места обрыва, повтор,
//! проверка хеша, перезапуск, место, корзина, отмена и очередь слотов.

mod common;

use std::{
    net::SocketAddr,
    path::PathBuf,
    time::{Duration, Instant},
};

use axum::{Router, body::Bytes};
use common::{Browser, EMAIL, PASSWORD};
use qubite_auth::{Passwords, accounts::NewAccount};
use qubite_db::Database;
use qubite_objects::Sha256;
use qubite_server::{
    AppState,
    auth::AuthSettings,
    drive::{Drive, store::Place, uploads},
};
use qubite_testkit::TestDb;
use reqwest::{Method, StatusCode};
use serde_json::{Value, json};
use sha2::{Digest, Sha256 as Hasher};
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    sync::Semaphore,
};
use uuid::Uuid;

struct Reply {
    status: StatusCode,
    body: Value,
}

async fn call(
    me: &Browser,
    address: SocketAddr,
    method: Method,
    path: &str,
    raw: Option<&[u8]>,
    json_body: Option<&Value>,
) -> Reply {
    let client = qubite_testkit::http_client();
    let mut request = client.request(method.clone(), format!("http://{address}{path}"));
    let mut cookies = Vec::new();
    if let Some(session) = &me.session {
        cookies.push(format!("qubite_session={session}"));
    }
    if let Some(csrf) = &me.csrf {
        cookies.push(format!("qubite_csrf={csrf}"));
        if method != Method::GET {
            request = request.header("x-csrf-token", csrf);
        }
    }
    if !cookies.is_empty() {
        request = request.header("cookie", cookies.join("; "));
    }
    if let Some(account) = &me.account {
        request = request.header("x-qubite-account", account);
    }
    if let Some(bytes) = raw {
        request = request
            .header("content-type", "application/octet-stream")
            .body(bytes.to_vec());
    } else if let Some(body) = json_body {
        request = request.json(body);
    }
    let response = request.send().await.unwrap();
    let status = response.status();
    let bytes = response.bytes().await.unwrap();
    let body = if bytes.is_empty() {
        Value::Null
    } else {
        serde_json::from_slice(&bytes).unwrap_or(Value::Null)
    };
    Reply { status, body }
}

async fn spawn_state(state: AppState) -> SocketAddr {
    let app = qubite_server::router_with(state, Router::new())
        .into_make_service_with_connect_info::<SocketAddr>();
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let address = listener.local_addr().unwrap();
    tokio::spawn(async move {
        axum::serve(listener, app).await.unwrap();
    });
    address
}

fn unique_root() -> PathBuf {
    std::env::temp_dir().join(format!("qubite-drive-uploads-{}", Uuid::now_v7()))
}

fn unique(prefix: &str) -> Vec<u8> {
    format!("{prefix} {}", Uuid::now_v7()).into_bytes()
}

fn digest(bytes: &[u8]) -> Sha256 {
    Sha256(Hasher::digest(bytes).into())
}

fn sha_hex(bytes: &[u8]) -> String {
    hex::encode(Hasher::digest(bytes))
}

fn names(body: &Value) -> Vec<String> {
    body["items"]
        .as_array()
        .unwrap()
        .iter()
        .map(|item| item["name"].as_str().unwrap().to_owned())
        .collect()
}

async fn wait_settled(me: &Browser, address: SocketAddr, id: Uuid) -> Value {
    let deadline = tokio::time::Instant::now() + Duration::from_secs(15);
    loop {
        let reply = call(
            me,
            address,
            Method::GET,
            &format!("/api/v1/drive/uploads/{id}"),
            None,
            None,
        )
        .await;
        assert_eq!(reply.status, 200, "{}", reply.body);
        let state = reply.body["state"].as_str().unwrap_or_default();
        if state == "done" || state == "failed" {
            return reply.body;
        }
        assert!(
            tokio::time::Instant::now() < deadline,
            "загрузка не закончилась: {}",
            reply.body
        );
        tokio::time::sleep(Duration::from_millis(20)).await;
    }
}

async fn wait_db_done(db: &Database, id: Uuid) {
    let deadline = tokio::time::Instant::now() + Duration::from_secs(15);
    loop {
        let row: Option<(String, Option<String>)> =
            sqlx::query_as("SELECT state, message FROM drive_uploads WHERE id = $1")
                .bind(id)
                .fetch_optional(db.pool())
                .await
                .unwrap();
        match row {
            Some((state, _)) if state == "done" => return,
            Some((state, message)) if state == "failed" => {
                panic!("загрузка {id} не удалась: {message:?}");
            }
            _ => {}
        }
        assert!(
            tokio::time::Instant::now() < deadline,
            "загрузка {id} не доведена до конца"
        );
        tokio::time::sleep(Duration::from_millis(20)).await;
    }
}

async fn stored(drive: &Drive, content: &[u8]) -> Vec<u8> {
    let opened = drive
        .store
        .open(Place::whole(digest(content)), None)
        .await
        .unwrap();
    axum::body::to_bytes(opened.body, usize::MAX)
        .await
        .unwrap()
        .to_vec()
}

async fn blob_look(db: &Database, content: &[u8]) -> String {
    sqlx::query_scalar("SELECT look FROM drive_blobs WHERE sha256 = $1")
        .bind(digest(content).0.as_slice())
        .fetch_one(db.pool())
        .await
        .unwrap()
}

async fn blob_count(db: &Database, content: &[u8]) -> i64 {
    sqlx::query_scalar("SELECT count(*) FROM drive_blobs WHERE sha256 = $1")
        .bind(digest(content).0.as_slice())
        .fetch_one(db.pool())
        .await
        .unwrap()
}

async fn item_count(db: &Database, owner: Uuid, name: &str) -> i64 {
    sqlx::query_scalar("SELECT count(*) FROM drive_items WHERE owner_id = $1 AND name = $2")
        .bind(owner)
        .bind(name)
        .fetch_one(db.pool())
        .await
        .unwrap()
}

struct Setup {
    _test_db: TestDb,
    db: Database,
    address: SocketAddr,
    state: AppState,
    root: PathBuf,
    me: Browser,
    owner: Uuid,
}

impl Drop for Setup {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.root);
    }
}

impl Setup {
    async fn new() -> Self {
        let root = unique_root();
        Self::install(Drive::local(&root), root).await
    }

    async fn with_quota(quota: i64) -> Self {
        let root = unique_root();
        let mut drive = Drive::local(&root);
        drive.quota = quota;
        Self::install(drive, root).await
    }

    async fn with_chunks(slots: usize) -> Self {
        let root = unique_root();
        let mut drive = Drive::local(&root);
        drive.chunks = Semaphore::new(slots);
        Self::install(drive, root).await
    }

    async fn install(drive: Drive, root: PathBuf) -> Self {
        let (test_db, db) = TestDb::migrated().await;
        qubite_auth::owner::create(db.pool(), &Passwords::default(), EMAIL, "Кирилл", PASSWORD)
            .await
            .unwrap();
        let state = AppState::with_auth(db.clone(), AuthSettings::default()).with_drive(drive);
        let address = spawn_state(state.clone()).await;
        let me = common::logged_in(address).await;
        let owner: Uuid = sqlx::query_scalar("SELECT id FROM accounts WHERE email = $1")
            .bind(EMAIL)
            .fetch_one(db.pool())
            .await
            .unwrap();
        Self {
            _test_db: test_db,
            db,
            address,
            state,
            root,
            me,
            owner,
        }
    }

    async fn get(&self, path: &str) -> Reply {
        call(&self.me, self.address, Method::GET, path, None, None).await
    }

    async fn post(&self, path: &str, body: Value) -> Reply {
        call(
            &self.me,
            self.address,
            Method::POST,
            path,
            None,
            Some(&body),
        )
        .await
    }

    async fn delete(&self, path: &str) -> Reply {
        call(&self.me, self.address, Method::DELETE, path, None, None).await
    }

    async fn start_upload(&self, body: Value) -> Reply {
        self.post("/api/v1/drive/uploads", body).await
    }

    async fn chunk(&self, id: Uuid, offset: i64, bytes: &[u8]) -> Reply {
        call(
            &self.me,
            self.address,
            Method::PUT,
            &format!("/api/v1/drive/uploads/{id}?offset={offset}"),
            Some(bytes),
            None,
        )
        .await
    }

    /// Загрузить маленький файл целиком (одним куском) и дождаться итога.
    async fn upload(&self, name: &str, content: &[u8]) -> Value {
        let started = self
            .start_upload(json!({ "name": name, "size": content.len() }))
            .await;
        assert_eq!(started.status, 200, "{}", started.body);
        let id: Uuid = started.body["id"].as_str().unwrap().parse().unwrap();
        if started.body["state"] == "done" {
            return started.body;
        }
        if content.is_empty() {
            return wait_settled(&self.me, self.address, id).await;
        }
        let reply = self.chunk(id, 0, content).await;
        assert_eq!(reply.status, 200, "{}", reply.body);
        if reply.body["state"] == "checking" {
            return wait_settled(&self.me, self.address, id).await;
        }
        reply.body
    }

    async fn folder(&self, name: &str) -> Uuid {
        let reply = self
            .post("/api/v1/drive/folders", json!({ "name": name }))
            .await;
        assert_eq!(reply.status, 200, "{}", reply.body);
        reply.body["id"].as_str().unwrap().parse().unwrap()
    }
}

async fn add_friend(s: &Setup) -> (Uuid, Browser) {
    let account = qubite_auth::accounts::create(
        s.db.pool(),
        &Passwords::default(),
        NewAccount {
            email: "friend@qubite.ru",
            display_name: "Лёша",
            password: "пароль друга",
            email_verified: true,
        },
        None,
    )
    .await
    .unwrap();
    let grant_body = json!({ "read": true, "write": true, "manage": false, "ai": false });
    let grant = call(
        &s.me,
        s.address,
        Method::PUT,
        &format!("/api/owner/accounts/{}/grants/drive", account.id),
        None,
        Some(&grant_body),
    )
    .await;
    assert!(grant.status.is_success(), "{} {}", grant.status, grant.body);
    let mut friend = Browser::default();
    let reply = friend
        .login(s.address, "friend@qubite.ru", "пароль друга")
        .await;
    assert_eq!(reply.status, 200, "{:?}", reply.body);
    (account.id, friend)
}

#[tokio::test]
async fn chunks_repeat_gap_limit_and_done() {
    let s = Setup::new().await;
    let content = unique("три куска");
    let total = content.len();
    let first = total / 3;
    let second = 2 * total / 3;
    let started = s
        .start_upload(json!({
            "name": "ролик.mp4",
            "size": total,
            "modified_at": "2026-05-01T10:00:00Z",
        }))
        .await;
    assert_eq!(started.status, 200, "{}", started.body);
    assert_eq!(started.body["state"], "uploading");
    assert_eq!(started.body["offset"], 0);
    let id: Uuid = started.body["id"].as_str().unwrap().parse().unwrap();

    // Первый кусок и его повтор.
    let reply = s.chunk(id, 0, &content[..first]).await;
    assert_eq!(reply.status, 200, "{}", reply.body);
    assert_eq!(reply.body["state"], "uploading");
    assert_eq!(reply.body["offset"], first as i64);
    let repeat = s.chunk(id, 0, &content[..first]).await;
    assert_eq!(repeat.status, 200, "{}", repeat.body);
    assert_eq!(repeat.body["offset"], first as i64);

    let reply = s.chunk(id, first as i64, &content[first..second]).await;
    assert_eq!(reply.status, 200, "{}", reply.body);
    assert_eq!(reply.body["offset"], second as i64);

    // Кусок не с того места: хранилище знает, что лежит ровно `second` байт.
    let gap = s
        .chunk(
            id,
            second as i64 + 2,
            &content[second + 2..total.min(second + 5)],
        )
        .await;
    assert_eq!(gap.status, 409, "{}", gap.body);
    assert_eq!(gap.body["error"], "gap");
    let state = s.get(&format!("/api/v1/drive/uploads/{id}")).await;
    assert_eq!(state.status, 200, "{}", state.body);
    assert_eq!(state.body["offset"], second as i64);
    assert_eq!(state.body["state"], "uploading");

    // Байтов больше, чем обещали, — 400 и ничего не записано.
    let mut too_many = content[second..].to_vec();
    too_many.push(b'!');
    let extra = s.chunk(id, second as i64, &too_many).await;
    assert_eq!(extra.status, 400, "{}", extra.body);
    let state = s.get(&format!("/api/v1/drive/uploads/{id}")).await;
    assert_eq!(state.body["offset"], second as i64);

    // Последний кусок: мелкий файл успевает сохраниться прямо в ответе.
    let last = s.chunk(id, second as i64, &content[second..]).await;
    assert_eq!(last.status, 200, "{}", last.body);
    assert_eq!(last.body["state"], "done", "{}", last.body);
    assert_eq!(last.body["offset"], total as i64);
    assert_eq!(last.body["item"]["name"], "ролик.mp4");
    assert_eq!(last.body["item"]["size"], total as i64);
    assert_eq!(last.body["item"]["mime"], "video/mp4");
    assert_eq!(last.body["item"]["modified_at"], "2026-05-01T10:00:00Z");
    assert_eq!(last.body["item"]["parent_id"], Value::Null);
    assert_eq!(stored(&s.state.drive, &content).await, content);
    assert_eq!(blob_look(&s.db, &content).await, "wait");
}

#[tokio::test]
async fn empty_file_and_start_checks() {
    let s = Setup::new().await;
    let empty = s.upload("заметка.md", b"").await;
    assert_eq!(empty["state"], "done", "{}", empty);
    assert_eq!(empty["offset"], 0);
    assert_eq!(empty["item"]["size"], 0);
    assert_eq!(empty["item"]["mime"], "text/markdown");
    assert_eq!(stored(&s.state.drive, b"").await, b"");
    assert_eq!(blob_look(&s.db, b"").await, "none");

    // Плохие запросы начала загрузки.
    let negative = s
        .start_upload(json!({ "name": "файл.txt", "size": -1 }))
        .await;
    assert_eq!(negative.status, 400, "{}", negative.body);
    let bad_name = s
        .start_upload(json!({ "name": "а/б.txt", "size": 1 }))
        .await;
    assert_eq!(bad_name.status, 400, "{}", bad_name.body);
    let bad_hash = s
        .start_upload(json!({ "name": "файл.txt", "size": 1, "sha256": "не-хеш" }))
        .await;
    assert_eq!(bad_hash.status, 400, "{}", bad_hash.body);
    let bad_folder = s
        .start_upload(json!({ "name": "файл.txt", "size": 1, "folder": "Лето/.." }))
        .await;
    assert_eq!(bad_folder.status, 400, "{}", bad_folder.body);
    let missing_parent = s
        .start_upload(json!({
            "name": "файл.txt",
            "size": 1,
            "parent_id": Uuid::now_v7(),
        }))
        .await;
    assert_eq!(missing_parent.status, 404, "{}", missing_parent.body);

    // Папка в корзине — тоже 404.
    let folder = s.folder("Старая").await;
    let trashed = s
        .post("/api/v1/drive/trash", json!({ "ids": [folder] }))
        .await;
    assert_eq!(trashed.status, 204, "{}", trashed.body);
    let into_trash = s
        .start_upload(json!({
            "name": "файл.txt",
            "size": 1,
            "parent_id": folder,
        }))
        .await;
    assert_eq!(into_trash.status, 404, "{}", into_trash.body);
}

#[tokio::test]
async fn same_hash_shortcut_other_person_and_wrong_hash() {
    let s = Setup::new().await;
    let content = unique("общий файл");
    let size = content.len();
    let sha = sha_hex(&content);

    // Первая загрузка обычная; хеш обещан и совпадает.
    let first = s
        .start_upload(json!({ "name": "первый.md", "size": size, "sha256": sha }))
        .await;
    assert_eq!(first.status, 200, "{}", first.body);
    assert_eq!(first.body["state"], "uploading");
    let first_id: Uuid = first.body["id"].as_str().unwrap().parse().unwrap();
    let first_done = s.chunk(first_id, 0, &content).await;
    assert_eq!(first_done.body["state"], "done", "{}", first_done.body);
    assert_eq!(first_done.body["item"]["mime"], "text/markdown");

    // Тот же sha256 у того же человека — сразу done, без байтов и без кусков.
    // Тип нового файла — по новому имени, а не от «первый.md».
    let second = s
        .start_upload(json!({ "name": "копия.csv", "size": size, "sha256": sha }))
        .await;
    assert_eq!(second.status, 200, "{}", second.body);
    assert_eq!(second.body["state"], "done", "{}", second.body);
    assert_eq!(second.body["offset"], size as i64);
    assert_eq!(second.body["item"]["name"], "копия.csv");
    assert_eq!(second.body["item"]["size"], size as i64);
    assert_eq!(second.body["item"]["mime"], "text/csv");
    assert_eq!(item_count(&s.db, s.owner, "копия.csv").await, 1);
    assert_eq!(blob_count(&s.db, &content).await, 1);
    assert_eq!(stored(&s.state.drive, &content).await, content);
    let upload_id: Uuid = second.body["id"].as_str().unwrap().parse().unwrap();

    // Размер в присланном sha256 не сошёлся с настоящим — быстрого пути нет.
    let wrong_size = s
        .start_upload(json!({
            "name": "не-то.txt",
            "size": size + 1,
            "sha256": sha,
        }))
        .await;
    assert_eq!(wrong_size.status, 200, "{}", wrong_size.body);
    assert_eq!(wrong_size.body["state"], "uploading", "{}", wrong_size.body);
    let wrong_id: Uuid = wrong_size.body["id"].as_str().unwrap().parse().unwrap();
    assert_eq!(
        s.delete(&format!("/api/v1/drive/uploads/{wrong_id}"))
            .await
            .status,
        204
    );

    // У другого человека того же содержимого нет: грузим как обычно и получаем свой файл.
    let (_friend_id, friend) = add_friend(&s).await;
    let foreign = call(
        &friend,
        s.address,
        Method::POST,
        "/api/v1/drive/uploads",
        None,
        Some(&json!({ "name": "друг.txt", "size": size, "sha256": sha })),
    )
    .await;
    assert_eq!(foreign.status, 200, "{}", foreign.body);
    assert_eq!(foreign.body["state"], "uploading", "{}", foreign.body);
    let foreign_id: Uuid = foreign.body["id"].as_str().unwrap().parse().unwrap();
    let foreign_done = call(
        &friend,
        s.address,
        Method::PUT,
        &format!("/api/v1/drive/uploads/{foreign_id}?offset=0"),
        Some(&content),
        None,
    )
    .await;
    assert_eq!(foreign_done.status, 200, "{}", foreign_done.body);
    assert_eq!(foreign_done.body["state"], "done", "{}", foreign_done.body);
    assert_eq!(blob_count(&s.db, &content).await, 1);
    let friend_list = call(
        &friend,
        s.address,
        Method::GET,
        "/api/v1/drive/items",
        None,
        None,
    )
    .await;
    assert_eq!(names(&friend_list.body), ["друг.txt"]);

    // Чужую загрузку не видно и не потрогать.
    for method in [Method::GET, Method::DELETE] {
        let reply = call(
            &friend,
            s.address,
            method,
            &format!("/api/v1/drive/uploads/{upload_id}"),
            None,
            None,
        )
        .await;
        assert_eq!(reply.status, 404, "{}", reply.body);
    }
    let foreign_chunk = call(
        &friend,
        s.address,
        Method::PUT,
        &format!("/api/v1/drive/uploads/{upload_id}?offset=0"),
        Some(&content),
        None,
    )
    .await;
    assert_eq!(foreign_chunk.status, 404, "{}", foreign_chunk.body);

    // Неверный обещанный хеш: байты пришли, но файла нет.
    let real = unique("настоящее");
    let promise = sha_hex("совсем другое".as_bytes());
    let wrong = s
        .start_upload(json!({
            "name": "обман.bin",
            "size": real.len(),
            "sha256": promise,
        }))
        .await;
    assert_eq!(wrong.status, 200, "{}", wrong.body);
    assert_eq!(wrong.body["state"], "uploading");
    let wrong_upload: Uuid = wrong.body["id"].as_str().unwrap().parse().unwrap();
    let sent = s.chunk(wrong_upload, 0, &real).await;
    assert_eq!(sent.status, 200, "{}", sent.body);
    let failed = if sent.body["state"] == "checking" {
        wait_settled(&s.me, s.address, wrong_upload).await
    } else {
        sent.body.clone()
    };
    assert_eq!(failed["state"], "failed", "{}", failed);
    assert!(failed["item"].is_null(), "{}", failed);
    assert!(
        failed["message"]
            .as_str()
            .is_some_and(|text| !text.is_empty()),
        "{}",
        failed
    );
    let again = s
        .get(&format!("/api/v1/drive/uploads/{wrong_upload}"))
        .await;
    assert_eq!(again.body["state"], "failed", "{}", again.body);
    assert_eq!(item_count(&s.db, s.owner, "обман.bin").await, 0);
    assert_eq!(blob_count(&s.db, &real).await, 0);
    let root = s.get("/api/v1/drive/items").await;
    assert!(!names(&root.body).contains(&"обман.bin".to_owned()));
}

#[tokio::test]
async fn restart_finishes_all_bytes_and_checking() {
    let s = Setup::new().await;
    let content_a = unique("после перезапуска");
    let content_b = unique("во время проверки");

    let started_a = s
        .start_upload(json!({ "name": "первый.bin", "size": content_a.len() }))
        .await;
    assert_eq!(started_a.status, 200, "{}", started_a.body);
    assert_eq!(started_a.body["state"], "uploading");
    let id_a: Uuid = started_a.body["id"].as_str().unwrap().parse().unwrap();

    let started_b = s
        .start_upload(json!({ "name": "второй.bin", "size": content_b.len() }))
        .await;
    assert_eq!(started_b.status, 200, "{}", started_b.body);
    let id_b: Uuid = started_b.body["id"].as_str().unwrap().parse().unwrap();

    // Сервер упал, когда все байты уже легли в хранилище:
    // у A не успелась запись в базу, у B — сама проверка.
    s.state
        .drive
        .store
        .append(id_a, 0, Bytes::copy_from_slice(&content_a))
        .await
        .unwrap();
    s.state
        .drive
        .store
        .append(id_b, 0, Bytes::copy_from_slice(&content_b))
        .await
        .unwrap();
    sqlx::query("UPDATE drive_uploads SET state = 'checking', received = size WHERE id = $1")
        .bind(id_b)
        .execute(s.db.pool())
        .await
        .unwrap();

    // Новая AppState с той же папкой и базой — перезапуск сервера.
    let restarted = AppState::with_auth(s.db.clone(), AuthSettings::default())
        .with_drive(Drive::local(&s.root));
    let address = spawn_state(restarted.clone()).await;
    let job = uploads::spawn_unfinished(restarted);

    wait_db_done(&s.db, id_a).await;
    wait_db_done(&s.db, id_b).await;
    job.abort();

    let reply = call(
        &s.me,
        address,
        Method::GET,
        &format!("/api/v1/drive/uploads/{id_a}"),
        None,
        None,
    )
    .await;
    assert_eq!(reply.status, 200, "{}", reply.body);
    assert_eq!(reply.body["state"], "done", "{}", reply.body);
    assert_eq!(reply.body["item"]["name"], "первый.bin");
    assert_eq!(stored(&s.state.drive, &content_a).await, content_a);
    assert_eq!(stored(&s.state.drive, &content_b).await, content_b);
    assert_eq!(item_count(&s.db, s.owner, "первый.bin").await, 1);
    assert_eq!(item_count(&s.db, s.owner, "второй.bin").await, 1);
}

#[tokio::test]
async fn offset_comes_from_storage() {
    let s = Setup::new().await;
    let content = unique("правда в хранилище");
    let half = content.len() / 2;
    let started = s
        .start_upload(json!({ "name": "обрыв.bin", "size": content.len() }))
        .await;
    assert_eq!(started.status, 200, "{}", started.body);
    let id: Uuid = started.body["id"].as_str().unwrap().parse().unwrap();

    // Байты успели лечь в хранилище, а строка в базе ещё помнит ноль.
    s.state
        .drive
        .store
        .append(id, 0, Bytes::copy_from_slice(&content[..half]))
        .await
        .unwrap();
    let state = s.get(&format!("/api/v1/drive/uploads/{id}")).await;
    assert_eq!(state.status, 200, "{}", state.body);
    assert_eq!(state.body["state"], "uploading");
    assert_eq!(state.body["offset"], half as i64);

    let rest = s.chunk(id, half as i64, &content[half..]).await;
    assert_eq!(rest.status, 200, "{}", rest.body);
    assert_eq!(rest.body["state"], "done", "{}", rest.body);
    assert_eq!(stored(&s.state.drive, &content).await, content);
}

#[tokio::test]
async fn trashed_folder_takes_file_to_root() {
    let s = Setup::new().await;
    let folder = s.folder("Лето").await;
    let content = unique("снимок в удалённой папке");
    let half = content.len() / 2;
    let started = s
        .start_upload(json!({
            "name": "фото.jpg",
            "size": content.len(),
            "parent_id": folder,
        }))
        .await;
    assert_eq!(started.status, 200, "{}", started.body);
    let id: Uuid = started.body["id"].as_str().unwrap().parse().unwrap();
    let first = s.chunk(id, 0, &content[..half]).await;
    assert_eq!(first.status, 200, "{}", first.body);

    let trashed = s
        .post("/api/v1/drive/trash", json!({ "ids": [folder] }))
        .await;
    assert_eq!(trashed.status, 204, "{}", trashed.body);

    let last = s.chunk(id, half as i64, &content[half..]).await;
    assert_eq!(last.status, 200, "{}", last.body);
    let done = if last.body["state"] == "checking" {
        wait_settled(&s.me, s.address, id).await
    } else {
        last.body
    };
    assert_eq!(done["state"], "done", "{}", done);
    assert_eq!(done["item"]["name"], "фото.jpg");
    assert!(done["item"]["parent_id"].is_null(), "{}", done);

    let root = s.get("/api/v1/drive/items").await;
    assert_eq!(root.status, 200, "{}", root.body);
    assert_eq!(names(&root.body), ["фото.jpg"]);
}

#[tokio::test]
async fn folder_path_created_once_under_parallel_uploads() {
    let s = Setup::new().await;
    let first_content = unique("первый в папке");
    let second_content = unique("второй в папке");
    let (first, second) = tokio::join!(
        s.start_upload(json!({
            "name": "первый.txt",
            "size": first_content.len(),
            "folder": "Поездка/2026",
        })),
        s.start_upload(json!({
            "name": "второй.txt",
            "size": second_content.len(),
            "folder": "Поездка/2026",
        })),
    );
    assert_eq!(first.status, 200, "{}", first.body);
    assert_eq!(second.status, 200, "{}", second.body);
    assert_eq!(first.body["state"], "uploading");
    assert_eq!(second.body["state"], "uploading");
    assert!(first.body["parent_id"].is_string(), "{}", first.body);
    assert_eq!(first.body["parent_id"], second.body["parent_id"]);
    let parent: Uuid = first.body["parent_id"].as_str().unwrap().parse().unwrap();
    let first_id: Uuid = first.body["id"].as_str().unwrap().parse().unwrap();
    let second_id: Uuid = second.body["id"].as_str().unwrap().parse().unwrap();

    let (first_done, second_done) = tokio::join!(
        s.chunk(first_id, 0, &first_content),
        s.chunk(second_id, 0, &second_content),
    );
    assert_eq!(first_done.status, 200, "{}", first_done.body);
    assert_eq!(second_done.status, 200, "{}", second_done.body);
    for (id, reply) in [(first_id, first_done), (second_id, second_done)] {
        let state = if reply.body["state"] == "checking" {
            wait_settled(&s.me, s.address, id).await
        } else {
            reply.body
        };
        assert_eq!(state["state"], "done", "{}", state);
    }

    let roots: Vec<Uuid> = sqlx::query_scalar(
        "SELECT id FROM drive_items WHERE owner_id = $1 AND kind = 'folder' \
         AND parent_id IS NULL AND name = 'Поездка'",
    )
    .bind(s.owner)
    .fetch_all(s.db.pool())
    .await
    .unwrap();
    assert_eq!(roots.len(), 1);
    let years: i64 = sqlx::query_scalar(
        "SELECT count(*) FROM drive_items WHERE owner_id = $1 AND kind = 'folder' \
         AND parent_id = $2 AND name = '2026'",
    )
    .bind(s.owner)
    .bind(roots[0])
    .fetch_one(s.db.pool())
    .await
    .unwrap();
    assert_eq!(years, 1);

    let listing = s.get(&format!("/api/v1/drive/items?parent={parent}")).await;
    assert_eq!(listing.status, 200, "{}", listing.body);
    let mut found = names(&listing.body);
    found.sort();
    let mut expected = vec!["второй.txt".to_owned(), "первый.txt".to_owned()];
    expected.sort();
    assert_eq!(found, expected);
    let root = s.get("/api/v1/drive/items").await;
    assert_eq!(names(&root.body), ["Поездка"]);
}

#[tokio::test]
async fn no_space_and_room_counts_promised() {
    let content = unique("заполним место");
    let quota = content.len() as i64;
    let s = Setup::with_quota(quota).await;
    let done = s.upload("первый.txt", &content).await;
    assert_eq!(done["state"], "done", "{}", done);

    // Место кончилось — новым байтам 507.
    let other = unique("не влезет");
    let refused = s
        .start_upload(json!({ "name": "новое.bin", "size": other.len() }))
        .await;
    assert_eq!(refused.status, 507, "{}", refused.body);
    assert_eq!(refused.body["error"], "no_space");

    // А то же содержимое по sha256 — сразу done: место не нужно, только новая строка.
    let shortcut = s
        .start_upload(json!({
            "name": "копия.txt",
            "size": content.len(),
            "sha256": sha_hex(&content),
        }))
        .await;
    assert_eq!(shortcut.status, 200, "{}", shortcut.body);
    assert_eq!(shortcut.body["state"], "done", "{}", shortcut.body);
    assert_eq!(item_count(&s.db, s.owner, "копия.txt").await, 1);

    // Обещанное незаконченным загрузкам тоже занимает место.
    let tight = Setup::with_quota(30).await;
    let a = tight
        .start_upload(json!({ "name": "а.txt", "size": 20 }))
        .await;
    assert_eq!(a.status, 200, "{}", a.body);
    let a_id: Uuid = a.body["id"].as_str().unwrap().parse().unwrap();
    let b = tight
        .start_upload(json!({ "name": "б.txt", "size": 15 }))
        .await;
    assert_eq!(b.status, 507, "{}", b.body);
    let cancelled = tight.delete(&format!("/api/v1/drive/uploads/{a_id}")).await;
    assert_eq!(cancelled.status, 204, "{}", cancelled.body);
    let b = tight
        .start_upload(json!({ "name": "б.txt", "size": 15 }))
        .await;
    assert_eq!(b.status, 200, "{}", b.body);
    assert_eq!(b.body["state"], "uploading");
}

#[tokio::test]
async fn room_counts_received_bytes_and_checking_uploads() {
    let s = Setup::with_quota(100).await;
    let mut content = unique("место");
    while content.len() < 60 {
        content.push(b'.');
    }
    content.truncate(60);
    let started = s.start_upload(json!({ "name": "а.bin", "size": 60 })).await;
    assert_eq!(started.status, 200, "{}", started.body);
    let id: Uuid = started.body["id"].as_str().unwrap().parse().unwrap();
    let sent = s.chunk(id, 0, &content[..50]).await;
    assert_eq!(sent.status, 200, "{}", sent.body);
    assert_eq!(sent.body["offset"], 50);

    // Принято 50 из 60, но предел Диска считает загрузку целиком: 100 - 60 = 40.
    let b = s.start_upload(json!({ "name": "б.bin", "size": 60 })).await;
    assert_eq!(b.status, 507, "{}", b.body);

    // Во время проверки (received = size) загрузка тоже занимает все 60 байт.
    sqlx::query("UPDATE drive_uploads SET state = 'checking', received = size WHERE id = $1")
        .bind(id)
        .execute(s.db.pool())
        .await
        .unwrap();
    let c = s.start_upload(json!({ "name": "в.bin", "size": 41 })).await;
    assert_eq!(c.status, 507, "{}", c.body);
    let fits = s.start_upload(json!({ "name": "г.bin", "size": 40 })).await;
    assert_eq!(fits.status, 200, "{}", fits.body);
}

#[tokio::test]
async fn parallel_starts_do_not_oversell_space() {
    let s = Setup::with_quota(30).await;
    let (a, b) = tokio::join!(
        s.start_upload(json!({ "name": "а.txt", "size": 20 })),
        s.start_upload(json!({ "name": "б.txt", "size": 15 })),
    );
    let mut statuses = [a.status.as_u16(), b.status.as_u16()];
    statuses.sort_unstable();
    assert_eq!(statuses, [200, 507], "{} {}", a.body, b.body);
    let (ok, refused) = if a.status == StatusCode::OK {
        (a, b)
    } else {
        (b, a)
    };
    assert_eq!(ok.body["state"], "uploading", "{}", ok.body);
    assert_eq!(refused.body["error"], "no_space", "{}", refused.body);
}

#[tokio::test]
async fn upload_folder_path_is_limited() {
    let s = Setup::new().await;
    let deep = vec!["папка"; 100].join("/");
    let reply = s
        .start_upload(json!({ "name": "файл.txt", "size": 1, "folder": deep }))
        .await;
    assert_eq!(reply.status, 400, "{}", reply.body);

    let long = vec!["я".repeat(20); 60].join("/");
    let reply = s
        .start_upload(json!({ "name": "файл.txt", "size": 1, "folder": long }))
        .await;
    assert_eq!(reply.status, 400, "{}", reply.body);

    let created: i64 = sqlx::query_scalar("SELECT count(*) FROM drive_items WHERE owner_id = $1")
        .bind(s.owner)
        .fetch_one(s.db.pool())
        .await
        .unwrap();
    assert_eq!(created, 0);
}

#[tokio::test]
async fn cancel_and_unfinished_list() {
    let s = Setup::new().await;
    let first = unique("первый");
    let second = unique("второй");
    let started = s
        .start_upload(json!({ "name": "первый.txt", "size": first.len() }))
        .await;
    assert_eq!(started.status, 200, "{}", started.body);
    let first_id: Uuid = started.body["id"].as_str().unwrap().parse().unwrap();
    let started = s
        .start_upload(json!({ "name": "второй.txt", "size": second.len() }))
        .await;
    assert_eq!(started.status, 200, "{}", started.body);
    let second_id: Uuid = started.body["id"].as_str().unwrap().parse().unwrap();

    let sent = s.chunk(first_id, 0, &first[..5]).await;
    assert_eq!(sent.status, 200, "{}", sent.body);
    assert_eq!(sent.body["offset"], 5);

    // Список незаконченных: старые сверху, смещение — настоящее.
    let list = s.get("/api/v1/drive/uploads").await;
    assert_eq!(list.status, 200, "{}", list.body);
    assert_eq!(names(&list.body), ["первый.txt", "второй.txt"]);
    assert_eq!(list.body["items"][0]["offset"], 5);
    assert_eq!(list.body["items"][1]["offset"], 0);
    assert_eq!(list.body["items"][0]["state"], "uploading");

    // Отмена убирает и строку, и байты.
    let cancelled = s.delete(&format!("/api/v1/drive/uploads/{first_id}")).await;
    assert_eq!(cancelled.status, 204, "{}", cancelled.body);
    let gone = s.get(&format!("/api/v1/drive/uploads/{first_id}")).await;
    assert_eq!(gone.status, 404, "{}", gone.body);
    assert_eq!(s.state.drive.store.uploaded(first_id).await.unwrap(), 0);
    let list = s.get("/api/v1/drive/uploads").await;
    assert_eq!(names(&list.body), ["второй.txt"]);
    let again = s.delete(&format!("/api/v1/drive/uploads/{first_id}")).await;
    assert_eq!(again.status, 404, "{}", again.body);
    let unknown = s
        .delete(&format!("/api/v1/drive/uploads/{}", Uuid::now_v7()))
        .await;
    assert_eq!(unknown.status, 404, "{}", unknown.body);

    // Законченная загрузка в списке незаконченных не висит.
    let done = s.chunk(second_id, 0, &second).await;
    assert_eq!(done.status, 200, "{}", done.body);
    assert_eq!(done.body["state"], "done", "{}", done.body);
    let list = s.get("/api/v1/drive/uploads").await;
    assert_eq!(names(&list.body), Vec::<String>::new());
}

#[tokio::test]
async fn repeat_after_done_is_safe() {
    let s = Setup::new().await;
    let content = unique("один кусок");
    let started = s
        .start_upload(json!({ "name": "один.txt", "size": content.len() }))
        .await;
    assert_eq!(started.status, 200, "{}", started.body);
    let id: Uuid = started.body["id"].as_str().unwrap().parse().unwrap();
    let done = s.chunk(id, 0, &content).await;
    assert_eq!(done.status, 200, "{}", done.body);
    assert_eq!(done.body["state"], "done", "{}", done.body);
    let item_id = done.body["item"]["id"].clone();

    // Ответ на последний кусок потерялся — телефон прислал тот же кусок ещё раз.
    let repeat = s.chunk(id, 0, &content).await;
    assert_eq!(repeat.status, 200, "{}", repeat.body);
    assert_eq!(repeat.body["state"], "done", "{}", repeat.body);
    assert_eq!(repeat.body["item"]["id"], item_id);
    assert_eq!(repeat.body["item"]["name"], "один.txt");
    assert_eq!(s.state.drive.store.uploaded(id).await.unwrap(), 0);
    assert_eq!(item_count(&s.db, s.owner, "один.txt").await, 1);
    assert_eq!(item_count(&s.db, s.owner, "один (2).txt").await, 0);

    // И кусок с другого места после done — тоже просто done, без записи.
    let elsewhere = s.chunk(id, 2, "часть".as_bytes()).await;
    assert_eq!(elsewhere.status, 200, "{}", elsewhere.body);
    assert_eq!(elsewhere.body["state"], "done", "{}", elsewhere.body);
    assert_eq!(s.state.drive.store.uploaded(id).await.unwrap(), 0);
    assert_eq!(item_count(&s.db, s.owner, "один.txt").await, 1);
}

#[tokio::test]
async fn two_identical_chunks_at_once_do_not_corrupt() {
    let s = Setup::new().await;
    let content = unique("два одинаковых запроса сразу");
    let total = content.len();
    let mid = total / 2;
    let started = s
        .start_upload(json!({ "name": "одновременно.bin", "size": total }))
        .await;
    assert_eq!(started.status, 200, "{}", started.body);
    let id: Uuid = started.body["id"].as_str().unwrap().parse().unwrap();

    let (first, second) = tokio::join!(
        s.chunk(id, 0, &content[..mid]),
        s.chunk(id, 0, &content[..mid]),
    );
    assert_eq!(first.status, 200, "{}", first.body);
    assert_eq!(second.status, 200, "{}", second.body);
    assert_eq!(first.body["offset"], mid as i64);
    assert_eq!(second.body["offset"], mid as i64);
    assert_eq!(first.body["state"], "uploading");
    assert_eq!(second.body["state"], "uploading");

    // Два одинаковых последних куска в один миг: проверка одна, файл один.
    let (last_a, last_b) = tokio::join!(
        s.chunk(id, mid as i64, &content[mid..]),
        s.chunk(id, mid as i64, &content[mid..]),
    );
    assert_eq!(last_a.status, 200, "{}", last_a.body);
    assert_eq!(last_b.status, 200, "{}", last_b.body);
    for reply in [&last_a, &last_b] {
        let state = reply.body["state"].as_str().unwrap_or_default();
        assert!(state == "done" || state == "checking", "{}", reply.body);
    }
    let settled = wait_settled(&s.me, s.address, id).await;
    assert_eq!(settled["state"], "done", "{}", settled);
    assert_eq!(stored(&s.state.drive, &content).await, content);
    assert_eq!(item_count(&s.db, s.owner, "одновременно.bin").await, 1);
    assert_eq!(item_count(&s.db, s.owner, "одновременно (2).bin").await, 0);
}

#[tokio::test]
async fn checking_during_last_chunk_does_not_404() {
    let s = Setup::new().await;
    let content = unique("гонка последнего куска");
    let started = s
        .start_upload(json!({ "name": "гонка.bin", "size": content.len() }))
        .await;
    assert_eq!(started.status, 200, "{}", started.body);
    let id: Uuid = started.body["id"].as_str().unwrap().parse().unwrap();

    // Занимаем все слоты, чтобы последний кусок ждал очереди, а GET тем временем
    // видит все байты в хранилище и переводит загрузку в checking.
    let slots = s.state.drive.chunks.available_permits();
    let permits = s
        .state
        .drive
        .chunks
        .acquire_many(slots as u32)
        .await
        .unwrap();
    let content_ref = content.as_slice();
    let s_ref = &s;
    let (reply, ()) = tokio::join!(s.chunk(id, 0, content_ref), async move {
        tokio::time::sleep(Duration::from_millis(200)).await;
        s_ref
            .state
            .drive
            .store
            .append(id, 0, Bytes::copy_from_slice(content_ref))
            .await
            .unwrap();
        let list = s_ref.get("/api/v1/drive/uploads").await;
        assert_eq!(list.status, 200, "{}", list.body);
        let state = s_ref.get(&format!("/api/v1/drive/uploads/{id}")).await;
        assert_eq!(state.status, 200, "{}", state.body);
        let seen = state.body["state"].as_str().unwrap_or_default();
        assert!(seen == "checking" || seen == "done", "{}", state.body);
        drop(permits);
    });
    assert_eq!(reply.status, 200, "{}", reply.body);
    let seen = reply.body["state"].as_str().unwrap_or_default();
    assert!(seen == "done" || seen == "checking", "{}", reply.body);
    let settled = wait_settled(&s.me, s.address, id).await;
    assert_eq!(settled["state"], "done", "{}", settled);
    assert_eq!(stored(&s.state.drive, &content).await, content);
    assert_eq!(item_count(&s.db, s.owner, "гонка.bin").await, 1);
}

#[tokio::test]
async fn busy_when_all_slots_taken() {
    let s = Setup::with_chunks(0).await;
    let started = s
        .start_upload(json!({ "name": "медленный.bin", "size": 1024 }))
        .await;
    assert_eq!(started.status, 200, "{}", started.body);
    let id: Uuid = started.body["id"].as_str().unwrap().parse().unwrap();
    let session = s.me.session.clone().unwrap();
    let csrf = s.me.csrf.clone().unwrap();
    let account = s.me.account.clone().unwrap();

    // Тело шлём не целиком: 429 должен прийти, не дожидаясь его конца и не держа тело в памяти.
    let mut stream = tokio::net::TcpStream::connect(s.address).await.unwrap();
    let head = format!(
        "PUT /api/v1/drive/uploads/{id}?offset=0 HTTP/1.1\r\n\
         Host: {}\r\n\
         Connection: close\r\n\
         x-csrf-token: {csrf}\r\n\
         Cookie: qubite_session={session}; qubite_csrf={csrf}\r\n\
         X-Qubite-Account: {account}\r\n\
         Content-Type: application/octet-stream\r\n\
         Content-Length: 1024\r\n\r\n",
        s.address
    );
    stream.write_all(head.as_bytes()).await.unwrap();
    stream.write_all(&[1u8; 8]).await.unwrap();
    let started_at = Instant::now();
    let mut response = Vec::new();
    tokio::time::timeout(Duration::from_secs(15), stream.read_to_end(&mut response))
        .await
        .expect("ответ 429 не пришёл, пока тело не дочитано")
        .unwrap();
    assert!(
        started_at.elapsed() < Duration::from_secs(14),
        "ответ ждал конца тела"
    );
    let text = String::from_utf8_lossy(&response);
    assert!(text.starts_with("HTTP/1.1 429"), "{text}");
    assert!(
        text.to_ascii_lowercase().contains("\r\nretry-after: 1\r\n"),
        "нет Retry-After: {text}"
    );
    let body_start = text.find("\r\n\r\n").map(|at| at + 4).unwrap_or(0);
    let body: Value = serde_json::from_str(&text[body_start..]).unwrap_or(Value::Null);
    assert_eq!(body["error"], "busy", "{text}");
    assert_eq!(s.state.drive.store.uploaded(id).await.unwrap(), 0);
    let state = s.get(&format!("/api/v1/drive/uploads/{id}")).await;
    assert_eq!(state.body["state"], "uploading", "{}", state.body);
    assert_eq!(state.body["offset"], 0);
}

#[tokio::test]
async fn look_waits_only_for_media() {
    let s = Setup::new().await;
    let id = Uuid::now_v7().to_string();
    let cases: Vec<(String, Vec<u8>, &str, &str)> = vec![
        (
            "снимок".to_owned(),
            [b"\x89PNG\r\n\x1a\n".as_slice(), id.as_bytes()].concat(),
            "image/png",
            "wait",
        ),
        (
            "документ.dat".to_owned(),
            [b"%PDF-1.7\n".as_slice(), id.as_bytes()].concat(),
            "application/pdf",
            "wait",
        ),
        (
            "звук.dat".to_owned(),
            [b"ID3\x03\x00\x00\x00\x00\x00\x00".as_slice(), id.as_bytes()].concat(),
            "audio/mpeg",
            "wait",
        ),
        (
            "голос.m4a".to_owned(),
            [b"\0\0\0\x20ftypM4A ".as_slice(), id.as_bytes()].concat(),
            "audio/mp4",
            "wait",
        ),
        (
            "ролик.dat".to_owned(),
            [b"\0\0\0\x18ftypisom\0\0\0\0".as_slice(), id.as_bytes()].concat(),
            "video/mp4",
            "wait",
        ),
        (
            "заметка.md".to_owned(),
            [
                b"\xd0\xb7\xd0\xb0\xd0\xbc\xd0\xb5\xd1\x82\xd0\xba\xd0\xb0 ".as_slice(),
                id.as_bytes(),
            ]
            .concat(),
            "text/markdown",
            "wait",
        ),
        (
            "отчёт.docx".to_owned(),
            [b"PK\x03\x04".as_slice(), id.as_bytes()].concat(),
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "wait",
        ),
        (
            "прошивка.bin".to_owned(),
            [b"\x00\x01\x02\x03".as_slice(), id.as_bytes()].concat(),
            "application/octet-stream",
            "none",
        ),
    ];
    for (name, content, mime, look) in cases {
        let done = s.upload(&name, &content).await;
        assert_eq!(done["state"], "done", "{}", done);
        assert_eq!(done["item"]["mime"], mime, "{name}");
        assert_eq!(blob_look(&s.db, &content).await, look, "{name}");
    }
}

#[tokio::test]
async fn repeated_start_with_same_id_returns_existing_upload() {
    // Квота 16, файл 12: без идемпотентности повторный POST поймал бы 507.
    let s = Setup::with_quota(16).await;
    let id = Uuid::now_v7();
    let first = s
        .start_upload(json!({ "id": id, "name": "большой.bin", "size": 12 }))
        .await;
    assert_eq!(first.status, 200, "{}", first.body);
    assert_eq!(first.body["id"], id.to_string());

    let again = s
        .start_upload(json!({ "id": id, "name": "большой.bin", "size": 12 }))
        .await;
    assert_eq!(again.status, 200, "{}", again.body);
    assert_eq!(again.body["id"], id.to_string());

    let count: i64 = sqlx::query_scalar("SELECT COUNT(*) FROM drive_uploads WHERE id = $1")
        .bind(id)
        .fetch_one(s.db.pool())
        .await
        .unwrap();
    assert_eq!(count, 1);

    // Пустой файл тоже не создаёт второй записи.
    let empty_id = Uuid::now_v7();
    let e1 = s
        .start_upload(json!({ "id": empty_id, "name": "пусто.txt", "size": 0 }))
        .await;
    let e2 = s
        .start_upload(json!({ "id": empty_id, "name": "пусто.txt", "size": 0 }))
        .await;
    assert_eq!(e1.status, 200, "{}", e1.body);
    assert_eq!(e2.status, 200, "{}", e2.body);
    assert_eq!(e1.body["item"]["id"], e2.body["item"]["id"]);
}

#[tokio::test]
async fn phone_copy_tree_same_and_replaces() {
    let s = Setup::new().await;
    let phone_root = s.folder("Мой телефон").await;

    // 1. Загрузка файла по пути папки с `same: true` и `sha256`.
    let bytes1 = unique("phone-photo-v1");
    let sha1 = sha_hex(&bytes1);
    let start1 = s
        .start_upload(json!({
            "parent_id": phone_root,
            "folder": "DCIM/Camera",
            "name": "IMG_1.jpg",
            "size": bytes1.len(),
            "sha256": sha1,
            "same": true,
        }))
        .await;
    assert_eq!(start1.status, 200, "{}", start1.body);
    let up1: Uuid = start1.body["id"].as_str().unwrap().parse().unwrap();
    let put1 = s.chunk(up1, 0, &bytes1).await;
    assert_eq!(put1.status, 200, "{}", put1.body);
    let done1 = wait_settled(&s.me, s.address, up1).await;
    assert_eq!(done1["state"], "done", "{}", done1);
    let item1 = done1["item"]["id"].as_str().unwrap().to_owned();

    // 2. Повтор с `same: true` и тем же `sha256` возвращает тот же файл, дубль `(2)` не появляется.
    let same_again = s
        .start_upload(json!({
            "parent_id": phone_root,
            "folder": "DCIM/Camera",
            "name": "IMG_1.jpg",
            "size": bytes1.len(),
            "sha256": sha1,
            "same": true,
        }))
        .await;
    assert_eq!(same_again.status, 200, "{}", same_again.body);
    assert_eq!(same_again.body["state"], "done");
    assert_eq!(same_again.body["item"]["id"], item1);

    // 3. `/api/v1/drive/tree/{id}` отдаёт относительный путь и контрольную сумму.
    let tree1 = s
        .get(&format!("/api/v1/drive/tree/{phone_root}?skip=0"))
        .await;
    assert_eq!(tree1.status, 200, "{}", tree1.body);
    let items1 = tree1.body["items"].as_array().unwrap();
    assert_eq!(items1.len(), 1, "{}", tree1.body);
    assert_eq!(items1[0]["id"], item1);
    assert_eq!(items1[0]["path"], "DCIM/Camera/IMG_1.jpg");
    assert_eq!(items1[0]["sha256"], sha1);
    assert!(tree1.body["next"].is_null());

    // 4. Файл обновился с `replaces`: id остаётся тем же, sha256 новый, а прежний лежит в корзине.
    let bytes2 = unique("phone-photo-v2-edited");
    let sha2 = sha_hex(&bytes2);
    let start2 = s
        .start_upload(json!({
            "parent_id": phone_root,
            "folder": "DCIM/Camera",
            "name": "IMG_1.jpg",
            "size": bytes2.len(),
            "sha256": sha2,
            "same": true,
            "replaces": item1,
        }))
        .await;
    assert_eq!(start2.status, 200, "{}", start2.body);
    let up2: Uuid = start2.body["id"].as_str().unwrap().parse().unwrap();
    let put2 = s.chunk(up2, 0, &bytes2).await;
    assert_eq!(put2.status, 200, "{}", put2.body);
    let done2 = wait_settled(&s.me, s.address, up2).await;
    assert_eq!(done2["state"], "done", "{}", done2);
    assert_eq!(done2["item"]["id"], item1);

    let tree2 = s
        .get(&format!("/api/v1/drive/tree/{phone_root}?skip=0"))
        .await;
    assert_eq!(tree2.status, 200, "{}", tree2.body);
    let items2 = tree2.body["items"].as_array().unwrap();
    assert_eq!(items2.len(), 1, "{}", tree2.body);
    assert_eq!(items2[0]["id"], item1);
    assert_eq!(items2[0]["sha256"], sha2);

    let trash = s.get("/api/v1/drive/items?view=trash").await;
    assert_eq!(trash.status, 200, "{}", trash.body);
    assert_eq!(names(&trash.body), vec!["IMG_1.jpg"]);
}
