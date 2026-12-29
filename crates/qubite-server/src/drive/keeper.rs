//! «Кладовщик»: папка с байтами ([`Disk`]) по HTTP. Сервер — `qubite storage-agent` на
//! хранилище, слушает только сам себя; до него основной сервер дотягивается через
//! SSH-туннель. Клиент — [`Client`]. Адреса и ответы: docs/engineering/DRIVE.md §3.

use std::{ops::Range, path::PathBuf, sync::Arc, time::Duration};

use anyhow::Context;
use axum::{
    Json, Router,
    body::{Body, Bytes},
    extract::{DefaultBodyLimit, Path, Query, Request, State, rejection::BytesRejection},
    http::{HeaderMap, HeaderValue, StatusCode, header},
    middleware::{self, Next},
    response::{IntoResponse, Response},
    routing::{get, post},
};
use futures_util::{Stream, stream};
use qubite_objects::Sha256;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256 as Hasher};
use tokio::sync::oneshot;
use uuid::Uuid;

use super::{
    MAX_CHUNK,
    content::{RangeAsk, header_range},
    disk::{Disk, Finished},
    store::{Opened, Part, Place, Space, StoreError},
};

/// Версия договора. Сервер и кладовщик ставятся по отдельности: разошлись — кладовщик
/// отвечает 426, а сервер говорит «хранилище не отвечает».
pub const PROTOCOL: &str = "1";

/// Заголовок с версией договора.
const VERSION: &str = "x-qubite-storage";
/// Короткий секрет не остановит перебор.
const MIN_SECRET: usize = 32;
/// Как часто кладовщик убирает забытые куски.
const CLEAN_EVERY: Duration = Duration::from_secs(6 * 60 * 60);
/// Сроки клиента: с запасом к срокам запроса, чтобы он получал понятный отказ, а не обрыв.
const CONNECT: Duration = Duration::from_secs(5);
const PLAIN: Duration = Duration::from_secs(30);
const CHUNK: Duration = Duration::from_secs(2 * 60);
const LONG: Duration = Duration::from_secs(60 * 60);
/// Пауза между кусками при чтении файла — тот же срок, что на начало ответа.
const FILE_READ: Duration = Duration::from_secs(30);
/// Паузы перед повтором безопасного запроса: чтения и куска.
const PAUSES: [Duration; 2] = [Duration::from_millis(300), Duration::from_secs(1)];

type Result<T> = std::result::Result<T, StoreError>;

#[derive(clap::Args)]
pub struct KeeperArgs {
    /// Где слушать. Наружу не открывать: сюда ходят через SSH-туннель.
    #[arg(long, env = "QUBITE_STORAGE_BIND", default_value = "127.0.0.1:9290")]
    bind: std::net::SocketAddr,
    /// Папка «Диска» на хранилище.
    #[arg(long, env = "QUBITE_STORAGE_ROOT")]
    root: PathBuf,
    /// Общий секрет с основным сервером, не короче 32 знаков.
    #[arg(long, env = "QUBITE_STORAGE_SECRET", hide_env_values = true)]
    secret: String,
}

/// Работать, пока не остановят.
pub async fn serve(
    args: KeeperArgs,
    stop: impl Future<Output = ()> + Send + 'static,
) -> anyhow::Result<()> {
    anyhow::ensure!(
        args.secret.chars().count() >= MIN_SECRET,
        "QUBITE_STORAGE_SECRET короче {MIN_SECRET} знаков"
    );
    check_secret(&args.secret)?;
    tokio::fs::create_dir_all(&args.root)
        .await
        .with_context(|| format!("не удалось создать папку хранилища {}", args.root.display()))?;
    let disk = Arc::new(Disk::new(&args.root));
    let listener = tokio::net::TcpListener::bind(args.bind)
        .await
        .with_context(|| format!("не удалось занять адрес {}", args.bind))?;
    tracing::info!(address = %args.bind, root = %args.root.display(), "кладовщик запущен");
    let clean = {
        let disk = disk.clone();
        tokio::spawn(async move {
            let mut every = tokio::time::interval(CLEAN_EVERY);
            // Первый тик проходит сразу: уборка нужна и после перезапуска.
            loop {
                every.tick().await;
                match disk.clean().await {
                    Ok(0) => {}
                    Ok(removed) => tracing::info!(removed, "кладовщик убрал забытые куски"),
                    Err(error) => tracing::warn!(%error, "кладовщик не смог убрать забытые куски"),
                }
            }
        })
    };
    let served = axum::serve(listener, router(disk, &args.secret))
        .with_graceful_shutdown(stop)
        .await;
    // Уборка не держит остановку: при выходе задача просто снимается.
    clean.abort();
    served?;
    tracing::info!("кладовщик остановлен");
    Ok(())
}

/// Кладовщик как маршруты: его же поднимает тест на свободном порту.
pub fn router(disk: Arc<Disk>, secret: &str) -> Router {
    let keeper = Arc::new(Keeper {
        disk,
        secret: digest(secret.as_bytes()),
    });
    Router::new()
        .route("/v1/space", get(space))
        .route("/v1/uploads/{id}", get(uploaded).put(append).delete(cancel))
        .route("/v1/uploads/{id}/finish", post(finish))
        .route("/v1/files", get(list))
        .route("/v1/files/{sha}", axum::routing::delete(remove))
        .route("/v1/files/{sha}/check", post(check))
        .route("/v1/files/{sha}/{part}", get(open).put(put))
        // Кусок загрузки и производный файл — до 16 МБ.
        .layer(DefaultBodyLimit::max(MAX_CHUNK))
        .layer(middleware::from_fn_with_state(keeper.clone(), gate))
        .with_state(keeper)
}

struct Keeper {
    disk: Arc<Disk>,
    /// Хеш секрета: сравниваем хеши, чтобы время ответа не подсказывало секрет.
    secret: [u8; 32],
}

fn digest(bytes: &[u8]) -> [u8; 32] {
    Hasher::digest(bytes).into()
}

#[derive(Serialize, Deserialize)]
struct ErrorBody {
    error: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    size: Option<u64>,
}

fn error_reply(status: StatusCode, error: &str, size: Option<u64>) -> Response {
    let mut reply = Json(ErrorBody {
        error: error.to_owned(),
        size,
    })
    .into_response();
    *reply.status_mut() = status;
    reply
}

/// Отказ по таблице договора: статус и `{error, size?}`. `None` — 500 `broken`.
fn refuse(error: Option<StoreError>) -> Response {
    match error {
        Some(StoreError::Missing) => error_reply(StatusCode::NOT_FOUND, "missing", None),
        Some(StoreError::Gap(size)) => error_reply(StatusCode::CONFLICT, "gap", Some(size)),
        Some(StoreError::Range(size)) => {
            error_reply(StatusCode::RANGE_NOT_SATISFIABLE, "range", Some(size))
        }
        Some(StoreError::Full) => error_reply(StatusCode::INSUFFICIENT_STORAGE, "full", None),
        Some(StoreError::Offline(why) | StoreError::Broken(why)) => {
            tracing::warn!(why, "кладовщик наткнулся на ошибку хранилища");
            error_reply(StatusCode::INTERNAL_SERVER_ERROR, "broken", None)
        }
        None => error_reply(StatusCode::INTERNAL_SERVER_ERROR, "broken", None),
    }
}

fn reply<T: Serialize>(result: Result<T>) -> Response {
    match result {
        Ok(value) => Json(value).into_response(),
        Err(error) => refuse(Some(error)),
    }
}

fn broken(why: &str) -> Response {
    refuse(Some(StoreError::Broken(why.to_owned())))
}

fn heard_error(error: BytesRejection) -> Response {
    tracing::warn!(%error, "кладовщик не прочитал запрос");
    broken(&error.to_string())
}

fn unauthorized() -> Response {
    let mut reply = error_reply(StatusCode::UNAUTHORIZED, "unauthorized", None);
    reply
        .headers_mut()
        .insert(header::WWW_AUTHENTICATE, HeaderValue::from_static("Bearer"));
    reply
}

/// Проверка секрета и версии до любой работы с диском: без секрета — 401, чужая
/// версия — 426.
async fn gate(State(keeper): State<Arc<Keeper>>, request: Request, next: Next) -> Response {
    let token = request
        .headers()
        .get(header::AUTHORIZATION)
        .and_then(|value| value.to_str().ok())
        .and_then(|value| value.strip_prefix("Bearer "));
    match token {
        Some(token) if digest(token.as_bytes()) == keeper.secret => {}
        _ => return unauthorized(),
    }
    let version = request
        .headers()
        .get(VERSION)
        .and_then(|value| value.to_str().ok());
    if version != Some(PROTOCOL) {
        return error_reply(StatusCode::UPGRADE_REQUIRED, "version", None);
    }
    next.run(request).await
}

#[derive(Serialize, Deserialize)]
struct SizeBody {
    size: u64,
}

#[derive(Deserialize)]
struct AppendQuery {
    offset: u64,
}

#[derive(Serialize, Deserialize)]
struct EntryBody {
    sha256: String,
    size: u64,
}

#[derive(Deserialize)]
struct FinishQuery {
    size: u64,
    #[serde(default)]
    sha256: Option<String>,
    #[serde(default)]
    part: Option<String>,
}

#[derive(Deserialize)]
struct RemoveQuery {
    older: u64,
}

#[derive(Deserialize)]
struct ListQuery {
    first: String,
}

#[derive(Serialize, Deserialize)]
struct CheckBody {
    ok: bool,
}

async fn space(State(keeper): State<Arc<Keeper>>) -> Response {
    reply(keeper.disk.space().await)
}

async fn uploaded(State(keeper): State<Arc<Keeper>>, Path(id): Path<Uuid>) -> Response {
    reply(keeper.disk.uploaded(id).await.map(|size| SizeBody { size }))
}

async fn append(
    State(keeper): State<Arc<Keeper>>,
    Path(id): Path<Uuid>,
    Query(query): Query<AppendQuery>,
    body: std::result::Result<Bytes, BytesRejection>,
) -> Response {
    let bytes = match body {
        Ok(bytes) => bytes,
        Err(error) => return heard_error(error),
    };
    reply(
        keeper
            .disk
            .append(id, query.offset, &bytes)
            .await
            .map(|size| SizeBody { size }),
    )
}

/// Долгая проверка хеша идёт в своей задаче: пока она считается, кладовщик принимает
/// остальные запросы. Если клиент ушёл, задача всё равно доведёт перенос до конца:
/// повторный `finish` возьмёт готовый ответ из `.done`.
async fn finish(
    State(keeper): State<Arc<Keeper>>,
    Path(id): Path<Uuid>,
    Query(query): Query<FinishQuery>,
) -> Response {
    let task = keeper.clone();
    let (done, received) = oneshot::channel::<Response>();
    tokio::spawn(async move {
        let response = match (query.sha256, query.part.as_deref()) {
            (Some(sha), Some(part)) => finish_as(&task, id, query.size, &sha, part).await,
            (None, None) => match task.disk.finish(id, query.size).await {
                Ok(finished) => Json(finished).into_response(),
                Err(error) => refuse(Some(error)),
            },
            _ => broken("нужны оба: sha256 и part, либо ни одного"),
        };
        let _ = done.send(response);
    });
    match received.await {
        Ok(response) => response,
        Err(_) => refuse(None),
    }
}

async fn finish_as(keeper: &Keeper, id: Uuid, size: u64, sha: &str, part: &str) -> Response {
    let Ok(sha256) = Sha256::from_hex(sha) else {
        return broken("не годится sha256");
    };
    let Some(part) = Part::of(part) else {
        return broken("неизвестная часть файла");
    };
    match keeper
        .disk
        .finish_as(id, size, Place { sha256, part })
        .await
    {
        Ok(()) => StatusCode::NO_CONTENT.into_response(),
        Err(error) => refuse(Some(error)),
    }
}

async fn cancel(State(keeper): State<Arc<Keeper>>, Path(id): Path<Uuid>) -> Response {
    match keeper.disk.cancel(id).await {
        Ok(()) => StatusCode::NO_CONTENT.into_response(),
        Err(error) => refuse(Some(error)),
    }
}

async fn put(
    State(keeper): State<Arc<Keeper>>,
    Path((sha, part)): Path<(String, String)>,
    body: std::result::Result<Bytes, BytesRejection>,
) -> Response {
    let bytes = match body {
        Ok(bytes) => bytes,
        Err(error) => return heard_error(error),
    };
    let Ok(sha256) = Sha256::from_hex(&sha) else {
        return broken("не годится sha256");
    };
    match Part::of(&part) {
        Some(part @ (Part::Small | Part::Large)) => {
            match keeper.disk.put(Place { sha256, part }, &bytes).await {
                Ok(()) => StatusCode::NO_CONTENT.into_response(),
                Err(error) => refuse(Some(error)),
            }
        }
        _ => broken("так кладут только картинки small и large"),
    }
}

async fn open(
    State(keeper): State<Arc<Keeper>>,
    Path((sha, part)): Path<(String, String)>,
    headers: HeaderMap,
) -> Response {
    let (Ok(sha256), Some(part)) = (Sha256::from_hex(&sha), Part::of(&part)) else {
        return broken("неизвестная часть файла");
    };
    let place = Place { sha256, part };
    let (range, ranged) = match wanted(&keeper.disk, place, header_range(&headers)).await {
        Ok(wanted) => wanted,
        Err(error) => return refuse(Some(error)),
    };
    let opened = match keeper.disk.open(place, range).await {
        Ok(opened) => opened,
        Err(error) => return refuse(Some(error)),
    };
    let length = opened.range.end.saturating_sub(opened.range.start);
    let mut head = HeaderMap::new();
    head.insert(header::ACCEPT_RANGES, HeaderValue::from_static("bytes"));
    head.insert(header::CONTENT_LENGTH, HeaderValue::from(length));
    if ranged {
        let spec = format!(
            "bytes {}-{}/{}",
            opened.range.start,
            opened.range.end.saturating_sub(1),
            opened.size
        );
        let Ok(value) = HeaderValue::from_str(&spec) else {
            return refuse(None);
        };
        head.insert(header::CONTENT_RANGE, value);
    }
    let mut response = Response::new(opened.body);
    *response.status_mut() = if ranged {
        StatusCode::PARTIAL_CONTENT
    } else {
        StatusCode::OK
    };
    *response.headers_mut() = head;
    response
}

/// Какой кусок файла отдать: разбор `Range` и один пробный взгляд на размер, если он нужен.
async fn wanted(disk: &Disk, place: Place, ask: RangeAsk) -> Result<(Option<Range<u64>>, bool)> {
    match ask {
        RangeAsk::Whole => Ok((None, false)),
        RangeAsk::Part(range) => Ok((Some(range), true)),
        RangeAsk::From(from) => {
            let size = probe_size(disk, place).await?;
            if from >= size {
                return Err(StoreError::Range(size));
            }
            Ok((Some(from..size), true))
        }
        RangeAsk::Tail(tail) => {
            let size = probe_size(disk, place).await?;
            if tail == 0 || size == 0 {
                return Err(StoreError::Range(size));
            }
            Ok((Some(size.saturating_sub(tail)..size), true))
        }
        RangeAsk::Bad => Err(StoreError::Range(probe_size(disk, place).await?)),
    }
}

/// Размер файла для разбора `Range`: сам файл не читается, тело открытия не нужно.
async fn probe_size(disk: &Disk, place: Place) -> Result<u64> {
    let probe = disk.open(place, None).await?;
    Ok(probe.size)
}

async fn remove(
    State(keeper): State<Arc<Keeper>>,
    Path(sha): Path<String>,
    Query(query): Query<RemoveQuery>,
) -> Response {
    let Ok(sha256) = Sha256::from_hex(&sha) else {
        return broken("не годится sha256");
    };
    match keeper
        .disk
        .remove(sha256, Duration::from_secs(query.older))
        .await
    {
        Ok(true) => StatusCode::NO_CONTENT.into_response(),
        Ok(false) => error_reply(StatusCode::CONFLICT, "fresh", None),
        Err(error) => refuse(Some(error)),
    }
}

async fn check(State(keeper): State<Arc<Keeper>>, Path(sha): Path<String>) -> Response {
    let Ok(sha256) = Sha256::from_hex(&sha) else {
        return broken("не годится sha256");
    };
    reply(keeper.disk.check(sha256).await.map(|ok| CheckBody { ok }))
}

async fn list(State(keeper): State<Arc<Keeper>>, Query(query): Query<ListQuery>) -> Response {
    let Ok(first) = u8::from_str_radix(query.first.trim(), 16) else {
        return broken("первый байт — два знака hex");
    };
    match keeper.disk.list(first).await {
        Ok(found) => {
            let entries: Vec<EntryBody> = found
                .into_iter()
                .map(|(sha256, size)| EntryBody {
                    sha256: sha256.to_hex(),
                    size,
                })
                .collect();
            Json(entries).into_response()
        }
        Err(error) => refuse(Some(error)),
    }
}

/// Что мешает ответить: временная беда (сеть, время, 5xx) или окончательный отказ.
enum Trouble {
    /// Может пройти само: повторяем, если запрос безопасен.
    Again(StoreError),
    /// Повтор не поможет.
    Stop(StoreError),
    /// 409 `fresh`: содержимое ещё свежее, удалять нельзя.
    Fresh,
}

fn classify(status: StatusCode, body: &str) -> Trouble {
    let parsed = serde_json::from_str::<ErrorBody>(body).ok();
    let code = parsed.as_ref().map(|error| error.error.as_str());
    let size = parsed.as_ref().and_then(|error| error.size);
    match status.as_u16() {
        401 => Trouble::Stop(StoreError::Offline("кладовщик не принял секрет".into())),
        426 => Trouble::Stop(StoreError::Offline(
            "версия кладовщика не совпадает с сервером".into(),
        )),
        404 => Trouble::Stop(StoreError::Missing),
        409 if code == Some("gap") => Trouble::Stop(StoreError::Gap(size.unwrap_or_default())),
        409 if code == Some("fresh") => Trouble::Fresh,
        416 => Trouble::Stop(StoreError::Range(size.unwrap_or_default())),
        507 => Trouble::Stop(StoreError::Full),
        500..=599 => Trouble::Again(StoreError::Offline(format!("кладовщик ответил {status}"))),
        other => Trouble::Stop(StoreError::Broken(format!("кладовщик ответил {other}"))),
    }
}

/// Повторить безопасный запрос после временной беды или вернуть отказ. 409 `fresh`
/// приходит только на удаление, поэтому в чтении и записи это ошибка.
async fn retry_or_fail(trouble: Trouble, safe: bool, attempt: &mut usize) -> Result<()> {
    match trouble {
        Trouble::Again(_) if safe && *attempt < PAUSES.len() => {
            tokio::time::sleep(PAUSES[*attempt]).await;
            *attempt += 1;
            Ok(())
        }
        Trouble::Again(error) | Trouble::Stop(error) => Err(error),
        Trouble::Fresh => Err(StoreError::Broken(
            "кладовщик сказал: файл ещё свежий".into(),
        )),
    }
}

/// Ошибка связи с кладовщиком понятными словами.
fn unreachable(error: &reqwest::Error) -> StoreError {
    if error.is_timeout() {
        return StoreError::Offline("кладовщик не ответил вовремя".into());
    }
    let mut text = error.to_string();
    if let Some(at) = text.find(" for url (") {
        text.truncate(at);
    }
    // Корень цепочки понятнее: «Connection refused» вместо «error sending request».
    let mut current: &dyn std::error::Error = error;
    while let Some(next) = current.source() {
        current = next;
        let next_text = next.to_string();
        if !next_text.is_empty() {
            text = next_text;
        }
    }
    StoreError::Offline(format!("нет связи с кладовщиком: {text}"))
}

/// Секрет годится для заголовка `Authorization`: печатные ASCII без пробелов по краям.
fn check_secret(secret: &str) -> anyhow::Result<()> {
    if secret.is_empty() {
        anyhow::bail!("секрет хранилища пуст");
    }
    let printable = secret.bytes().all(|byte| (b' '..=b'~').contains(&byte));
    if !printable || secret.trim() != secret {
        anyhow::bail!("секрет хранилища содержит недопустимые знаки");
    }
    Ok(())
}

/// Секрет для заголовка `Authorization`.
fn bearer(secret: &str) -> anyhow::Result<HeaderValue> {
    check_secret(secret)?;
    let mut value = HeaderValue::from_str(&format!("Bearer {secret}"))
        .map_err(|_| anyhow::anyhow!("секрет хранилища содержит недопустимые знаки"))?;
    value.set_sensitive(true);
    Ok(value)
}

/// Кладовщик по адресу туннеля.
pub struct Client {
    http: reqwest::Client,
    url: String,
    bearer: HeaderValue,
}

impl Client {
    pub fn new(url: &str, secret: &str) -> anyhow::Result<Self> {
        // Провайдер нужен и без TLS: за ним reqwest проверяет криптографию при сборке.
        let _ = rustls::crypto::ring::default_provider().install_default();
        let base = url.trim().trim_end_matches('/').to_owned();
        reqwest::Url::parse(&base)
            .map_err(|error| anyhow::anyhow!("адрес кладовщика «{base}» не разобран: {error}"))?;
        let http = reqwest::Client::builder()
            .no_proxy()
            .redirect(reqwest::redirect::Policy::none())
            .connect_timeout(CONNECT)
            .build()?;
        Ok(Self {
            http,
            url: base,
            bearer: bearer(secret)?,
        })
    }

    fn request(&self, method: reqwest::Method, path: &str) -> reqwest::RequestBuilder {
        self.http
            .request(method, format!("{}{path}", self.url))
            .header(header::AUTHORIZATION, self.bearer.clone())
            .header(VERSION, PROTOCOL)
    }

    /// Запрос с небольшим ответом: `None` — 204. Повторяет, только если `safe`
    /// (чтение и кусок): они безопасны.
    async fn call(
        &self,
        method: reqwest::Method,
        path: &str,
        body: Option<Bytes>,
        limit: Duration,
        safe: bool,
    ) -> Result<Option<String>> {
        let mut attempt = 0;
        loop {
            let mut request = self.request(method.clone(), path).timeout(limit);
            if let Some(bytes) = &body {
                request = request.body(bytes.clone());
            }
            let trouble = match request.send().await {
                Ok(response) => {
                    let status = response.status();
                    if status.is_success() {
                        if status == StatusCode::NO_CONTENT {
                            return Ok(None);
                        }
                        match response.text().await {
                            Ok(text) => return Ok(Some(text)),
                            Err(error) => Trouble::Again(unreachable(&error)),
                        }
                    } else {
                        let text = response.text().await.unwrap_or_default();
                        classify(status, &text)
                    }
                }
                Err(error) => Trouble::Again(unreachable(&error)),
            };
            retry_or_fail(trouble, safe, &mut attempt).await?;
        }
    }

    async fn json<T: serde::de::DeserializeOwned>(
        &self,
        method: reqwest::Method,
        path: &str,
        body: Option<Bytes>,
        limit: Duration,
        safe: bool,
    ) -> Result<T> {
        let text = self
            .call(method, path, body, limit, safe)
            .await?
            .ok_or_else(|| StoreError::Broken("кладовщик прислал пустой ответ".into()))?;
        serde_json::from_str(&text)
            .map_err(|error| StoreError::Broken(format!("кладовщик прислал не то: {error}")))
    }

    pub async fn space(&self) -> Result<Space> {
        self.json(reqwest::Method::GET, "/v1/space", None, PLAIN, false)
            .await
    }

    pub async fn uploaded(&self, id: Uuid) -> Result<u64> {
        let body: SizeBody = self
            .json(
                reqwest::Method::GET,
                &format!("/v1/uploads/{id}"),
                None,
                PLAIN,
                false,
            )
            .await?;
        Ok(body.size)
    }

    pub async fn append(&self, id: Uuid, offset: u64, bytes: Bytes) -> Result<u64> {
        let body: SizeBody = self
            .json(
                reqwest::Method::PUT,
                &format!("/v1/uploads/{id}?offset={offset}"),
                Some(bytes),
                CHUNK,
                true,
            )
            .await?;
        Ok(body.size)
    }

    pub async fn finish(&self, id: Uuid, size: u64) -> Result<Finished> {
        self.json(
            reqwest::Method::POST,
            &format!("/v1/uploads/{id}/finish?size={size}"),
            None,
            LONG,
            false,
        )
        .await
    }

    pub async fn finish_as(&self, id: Uuid, size: u64, place: Place) -> Result<()> {
        let path = format!(
            "/v1/uploads/{id}/finish?size={size}&sha256={}&part={}",
            place.sha256.to_hex(),
            place.part.as_str()
        );
        self.call(reqwest::Method::POST, &path, None, LONG, false)
            .await
            .map(|_| ())
    }

    pub async fn cancel(&self, id: Uuid) -> Result<()> {
        self.call(
            reqwest::Method::DELETE,
            &format!("/v1/uploads/{id}"),
            None,
            PLAIN,
            false,
        )
        .await
        .map(|_| ())
    }

    pub async fn put(&self, place: Place, bytes: Bytes) -> Result<()> {
        let path = format!(
            "/v1/files/{}/{}",
            place.sha256.to_hex(),
            place.part.as_str()
        );
        self.call(reqwest::Method::PUT, &path, Some(bytes), CHUNK, false)
            .await
            .map(|_| ())
    }

    pub async fn open(&self, place: Place, range: Option<Range<u64>>) -> Result<Opened> {
        let path = format!(
            "/v1/files/{}/{}",
            place.sha256.to_hex(),
            place.part.as_str()
        );
        let Some(range) = range else {
            let response = self.start(&path, None).await?;
            return assemble(response, None);
        };
        if range.start > range.end {
            return Err(StoreError::Range(self.size_of(&path).await?));
        }
        if range.start == range.end {
            return self.open_empty(&path, range.start).await;
        }
        let response = self
            .start(&path, Some((range.start, range.end - 1)))
            .await?;
        assemble(response, Some(range))
    }

    /// Узнать размер файла одним байтом: `Range: bytes=0-0` отдаёт 206 с общим размером,
    /// а пустой файл — 416, где размер и лежит.
    async fn size_of(&self, path: &str) -> Result<u64> {
        match self.start(path, Some((0, 0))).await {
            Ok(response) => {
                if response.status() == StatusCode::PARTIAL_CONTENT {
                    let (range, size) = content_range(&response)?;
                    // Дочитываем байт, чтобы соединение вернулось в пул, а не закрылось.
                    if range.start == 0 && range.end == 1 {
                        response
                            .bytes()
                            .await
                            .map_err(|error| unreachable(&error))?;
                    }
                    Ok(size)
                } else {
                    // Сервер отдал файл целиком, проигнорировав Range: тело не читаем.
                    content_length(&response)
                }
            }
            Err(StoreError::Range(size)) => Ok(size),
            Err(error) => Err(error),
        }
    }

    /// Пустой кусок (`at..at`): заголовком Range его не попросить, поэтому берём только
    /// размер файла.
    async fn open_empty(&self, path: &str, at: u64) -> Result<Opened> {
        let size = self.size_of(path).await?;
        if at > size {
            return Err(StoreError::Range(size));
        }
        Ok(Opened {
            size,
            range: at..at,
            body: Body::empty(),
        })
    }

    /// Начало ответа на чтение: срок 30 с; обрыв до ответа — до трёх попыток. Само тело
    /// читается потом, без общего срока.
    async fn start(&self, path: &str, bytes: Option<(u64, u64)>) -> Result<reqwest::Response> {
        let mut attempt = 0;
        loop {
            let mut request = self.request(reqwest::Method::GET, path);
            if let Some((from, to)) = bytes {
                request = request.header(header::RANGE, format!("bytes={from}-{to}"));
            }
            let trouble = match tokio::time::timeout(FILE_READ, request.send()).await {
                Ok(Ok(response)) => {
                    let status = response.status();
                    if status.is_success() {
                        return Ok(response);
                    }
                    match tokio::time::timeout(FILE_READ, response.text()).await {
                        Ok(Ok(text)) => classify(status, &text),
                        Ok(Err(error)) => Trouble::Again(unreachable(&error)),
                        Err(_) => Trouble::Again(StoreError::Offline(
                            "кладовщик не прислал ответ за 30 с".into(),
                        )),
                    }
                }
                Ok(Err(error)) => Trouble::Again(unreachable(&error)),
                Err(_) => Trouble::Again(StoreError::Offline(
                    "кладовщик не начал отдавать файл за 30 с".into(),
                )),
            };
            retry_or_fail(trouble, true, &mut attempt).await?;
        }
    }

    pub async fn remove(&self, sha: Sha256, older: Duration) -> Result<bool> {
        // Срок вверх: иначе клиент удалит свежее, чем просили.
        let older = older
            .as_secs()
            .saturating_add(u64::from(older.subsec_nanos() > 0));
        let path = format!("/v1/files/{}?older={older}", sha.to_hex());
        let request = self.request(reqwest::Method::DELETE, &path).timeout(PLAIN);
        let response = request.send().await.map_err(|error| unreachable(&error))?;
        let status = response.status();
        if status == StatusCode::NO_CONTENT {
            return Ok(true);
        }
        let text = response.text().await.unwrap_or_default();
        match classify(status, &text) {
            Trouble::Fresh => Ok(false),
            Trouble::Again(error) | Trouble::Stop(error) => Err(error),
        }
    }

    pub async fn check(&self, sha: Sha256) -> Result<bool> {
        let body: CheckBody = self
            .json(
                reqwest::Method::POST,
                &format!("/v1/files/{}/check", sha.to_hex()),
                None,
                LONG,
                false,
            )
            .await?;
        Ok(body.ok)
    }

    pub async fn list(&self, first: u8) -> Result<Vec<(Sha256, u64)>> {
        let entries: Vec<EntryBody> = self
            .json(
                reqwest::Method::GET,
                &format!("/v1/files?first={first:02x}"),
                None,
                PLAIN,
                false,
            )
            .await?;
        entries
            .into_iter()
            .map(|entry| {
                let sha = Sha256::from_hex(&entry.sha256)
                    .map_err(|error| StoreError::Broken(error.to_string()))?;
                Ok((sha, entry.size))
            })
            .collect()
    }
}

/// Собрать открытый файл из ответа 200 (весь) или 206 (кусок).
fn assemble(response: reqwest::Response, asked: Option<Range<u64>>) -> Result<Opened> {
    let (size, range) = if response.status() == StatusCode::PARTIAL_CONTENT {
        let (range, size) = content_range(&response)?;
        if let Some(asked) = asked
            && range != asked
        {
            return Err(StoreError::Broken(
                "кладовщик отдал не тот кусок файла".into(),
            ));
        }
        (size, range)
    } else {
        let size = content_length(&response)?;
        if let Some(asked) = asked
            && asked != (0..size)
        {
            return Err(StoreError::Broken(
                "кладовщик отдал файл целиком вместо куска".into(),
            ));
        }
        (size, 0..size)
    };
    Ok(Opened {
        size,
        range,
        body: Body::from_stream(body_stream(response)),
    })
}

fn content_length(response: &reqwest::Response) -> Result<u64> {
    response
        .headers()
        .get(header::CONTENT_LENGTH)
        .and_then(|value| value.to_str().ok())
        .and_then(|value| value.parse::<u64>().ok())
        .ok_or_else(|| StoreError::Broken("кладовщик не назвал размер файла".into()))
}

/// `Content-Range: bytes 0-9/100` → кусок `0..10` и весь размер 100.
fn content_range(response: &reqwest::Response) -> Result<(Range<u64>, u64)> {
    response
        .headers()
        .get(header::CONTENT_RANGE)
        .and_then(|value| value.to_str().ok())
        .and_then(parse_content_range)
        .ok_or_else(|| StoreError::Broken("кладовщик не назвал кусок файла".into()))
}

fn parse_content_range(value: &str) -> Option<(Range<u64>, u64)> {
    let rest = value.trim().strip_prefix("bytes ")?;
    let (span, total) = rest.split_once('/')?;
    let size: u64 = total.trim().parse().ok()?;
    let (from, to) = span.trim().split_once('-')?;
    let from: u64 = from.trim().parse().ok()?;
    let to: u64 = to.trim().parse().ok()?;
    if from > to || to >= size {
        return None;
    }
    Some((from..to + 1, size))
}

/// Тело файла кусками. Любой сбой чтения — ошибка потока, а не тихий конец.
fn body_stream(
    response: reqwest::Response,
) -> impl Stream<Item = std::result::Result<Bytes, std::io::Error>> + Send + 'static {
    stream::unfold(Some(response), |state| async move {
        let mut response = state?;
        match tokio::time::timeout(FILE_READ, response.chunk()).await {
            Ok(Ok(Some(bytes))) => Some((Ok(bytes), Some(response))),
            Ok(Ok(None)) => None,
            Ok(Err(error)) => Some((
                Err(std::io::Error::other(unreachable(&error).to_string())),
                None,
            )),
            Err(_) => Some((
                Err(std::io::Error::new(
                    std::io::ErrorKind::TimedOut,
                    "кладовщик перестал отдавать файл",
                )),
                None,
            )),
        }
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn args(root: &std::path::Path, secret: &str) -> KeeperArgs {
        KeeperArgs {
            bind: "127.0.0.1:0".parse().expect("адрес"),
            root: root.to_owned(),
            secret: secret.to_owned(),
        }
    }

    #[tokio::test]
    async fn serve_checks_secret_and_stops() {
        let root = std::env::temp_dir().join(format!("qubite-keeper-serve-{}", Uuid::now_v7()));
        let root = root.join("drive");
        assert!(
            serve(args(&root, "коротко"), std::future::ready(()))
                .await
                .is_err()
        );
        assert!(!root.exists());
        // Кириллица и пробелы по краям не годятся для заголовка `Authorization`.
        for bad in [
            "секрет-кладовщика-достаточно-длинный-0123456789",
            " keeper-serve-secret-0123456789abcdef0123456789",
            "keeper-serve-secret-0123456789abcdef0123456789 ",
        ] {
            let result = serve(args(&root, bad), std::future::ready(())).await;
            let error = result.expect_err("недопустимый секрет");
            assert!(error.to_string().contains("недопустимые знаки"), "{error}");
            assert!(!root.exists());
        }
        let long = "keeper-serve-secret-0123456789abcdef0123456789";
        let result = serve(args(&root, long), std::future::ready(())).await;
        assert!(result.is_ok(), "{result:?}");
        // Папка хранилища на чистом сервере создаётся при запуске.
        assert!(root.is_dir());
        if let Some(parent) = root.parent() {
            let _ = std::fs::remove_dir_all(parent);
        }
    }

    #[test]
    fn ranges_are_parsed() {
        assert_eq!(header_range(&HeaderMap::new()), RangeAsk::Whole);
        let range = |text: &str| {
            let mut headers = HeaderMap::new();
            headers.insert(header::RANGE, HeaderValue::from_str(text).unwrap());
            header_range(&headers)
        };
        assert_eq!(range("bytes=0-9"), RangeAsk::Part(0..10));
        assert_eq!(range("bytes=5-"), RangeAsk::From(5));
        assert_eq!(range("bytes=-5"), RangeAsk::Tail(5));
        assert_eq!(range("bytes=0-1, 4-5"), RangeAsk::Whole);
        assert_eq!(range("bytes=9-5"), RangeAsk::Bad);
        assert_eq!(range("bytes=-0"), RangeAsk::Bad);
        assert_eq!(range("items=1-2"), RangeAsk::Whole);
        assert_eq!(parse_content_range("bytes 0-9/100"), Some((0..10, 100)));
        assert_eq!(parse_content_range("bytes 0-9/*"), None);
        assert_eq!(parse_content_range("bytes 0-100/100"), None);
    }
}
