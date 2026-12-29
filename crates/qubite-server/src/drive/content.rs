//! Отдать файл: целиком, кусками для перемотки видео и продолжения скачивания, картинкой.
//!
//! Чужой HTML не должен выполниться как страница Qubite, поэтому показывать на месте можно
//! только картинки, видео, звук, PDF и простой текст; остальное браузер скачивает.

use std::{
    ops::Range,
    sync::Mutex,
    time::{Duration, Instant, SystemTime},
};

use axum::{
    body::{Body, Bytes},
    extract::{Path, Query, State},
    http::{HeaderMap, HeaderName, HeaderValue, StatusCode, Uri, header},
    response::{IntoResponse, Response},
};
use qubite_objects::Sha256;
use qubite_policy::Read;
use serde::Deserialize;
use utoipa::IntoParams;
use uuid::Uuid;

use super::{
    ApiErrorBody, DriveItem, MODULE, connection, db_error, not_found, own,
    store::{Opened, Part, Place, StoreError},
    store_error,
};
use crate::{
    AppState,
    auth::{ApiError, Authenticated},
    modules::authorize,
};

/// Больше этого кэш маленьких картинок не занимает.
const CACHE_MAX: u64 = 4 * 1024 * 1024 * 1024;
/// Кэш убираем не чаще раза в час.
const TRIM_EVERY: Duration = Duration::from_secs(60 * 60);
/// Брошенный временный файл кэша убираем, когда ему больше часа.
const STALE_TMP: Duration = Duration::from_secs(60 * 60);
/// Маленькая картинка не бывает больше: защита памяти сервера от битого файла.
const MAX_PICTURE: usize = 8 * 1024 * 1024;
const NO_CACHE: &str = "private, no-cache";
pub(super) const IMMUTABLE: &str = "private, max-age=31536000, immutable";
const CSP_SANDBOX: &str = "default-src 'none'; sandbox";
/// У PDF без `sandbox`: иначе просмотрщик браузера не работает.
const CSP_PDF: &str = "default-src 'none'";

/// Когда последний раз убирали кэш картинок.
static LAST_TRIM: Mutex<Option<Instant>> = Mutex::new(None);

#[derive(Debug, Default, Deserialize, IntoParams)]
#[into_params(parameter_in = Query)]
pub struct ContentQuery {
    /// Скачать, а не показать.
    #[serde(default)]
    pub download: bool,
}

#[derive(Debug, Default, Deserialize, IntoParams)]
#[into_params(parameter_in = Query)]
pub struct PictureQuery {
    /// Большая (до 2560 px); иначе маленькая, до 512.
    #[serde(default)]
    pub large: bool,
}

/// Сам файл. Понимает `Range` и `If-None-Match`.
#[utoipa::path(get, path = "/api/v1/drive/items/{id}/content", tag = "drive", operation_id = "drive_content",
    params(("id" = Uuid, Path, description = "ID файла"), ContentQuery),
    responses(
        (status = 200, description = "Файл", content_type = "application/octet-stream", body = Vec<u8>),
        (status = 206, description = "Кусок по `Range`", content_type = "application/octet-stream", body = Vec<u8>),
        (status = 304, description = "Не изменился"),
        (status = 404, description = "Нет такого файла или чужой", body = ApiErrorBody),
        (status = 416, description = "Такого куска нет", body = ApiErrorBody),
        (status = 503, description = "`storage_offline`: хранилище не отвечает", body = ApiErrorBody),
    ))]
pub async fn content(
    State(state): State<AppState>,
    session: Authenticated,
    Path(id): Path<Uuid>,
    Query(query): Query<ContentQuery>,
    headers: HeaderMap,
) -> Result<Response, ApiError> {
    authorize::<Read>(&state, &session, MODULE).await?;
    let mut conn = connection(&state).await?;
    let item = own(&mut conn, session.0.account_id, id).await?;
    drop(conn);
    send(&state, &item, Part::Whole, &headers, query.download).await
}

/// Картинка файла (WebP). Маленькие берутся из кэша сервера.
#[utoipa::path(get, path = "/api/v1/drive/items/{id}/picture", tag = "drive", operation_id = "drive_picture",
    params(("id" = Uuid, Path, description = "ID файла"), PictureQuery),
    responses(
        (status = 200, description = "Картинка", content_type = "image/webp", body = Vec<u8>),
        (status = 304, description = "Не изменилась"),
        (status = 404, description = "Картинки нет или она ещё готовится", body = ApiErrorBody),
    ))]
pub async fn picture(
    State(state): State<AppState>,
    session: Authenticated,
    Path(id): Path<Uuid>,
    Query(query): Query<PictureQuery>,
    uri: Uri,
    headers: HeaderMap,
) -> Result<Response, ApiError> {
    authorize::<Read>(&state, &session, MODULE).await?;
    let mut conn = connection(&state).await?;
    let item = own(&mut conn, session.0.account_id, id).await?;
    drop(conn);
    let part = if query.large {
        Part::Large
    } else {
        Part::Small
    };
    let mut response = send(&state, &item, part, &headers, false).await?;
    if versioned(uri.query()) {
        set_header(response.headers_mut(), header::CACHE_CONTROL, IMMUTABLE);
    }
    Ok(response)
}

/// Лёгкая копия видео (MP4 до 720p). Понимает `Range`.
#[utoipa::path(get, path = "/api/v1/drive/items/{id}/light", tag = "drive", operation_id = "drive_light",
    params(("id" = Uuid, Path, description = "ID файла")),
    responses(
        (status = 200, description = "Видео", content_type = "video/mp4", body = Vec<u8>),
        (status = 206, description = "Кусок по `Range`", content_type = "video/mp4", body = Vec<u8>),
        (status = 404, description = "Копии нет или она ещё готовится", body = ApiErrorBody),
    ))]
pub async fn light(
    State(state): State<AppState>,
    session: Authenticated,
    Path(id): Path<Uuid>,
    headers: HeaderMap,
) -> Result<Response, ApiError> {
    authorize::<Read>(&state, &session, MODULE).await?;
    let mut conn = connection(&state).await?;
    let item = own(&mut conn, session.0.account_id, id).await?;
    drop(conn);
    send(&state, &item, Part::Light, &headers, false).await
}

/// Отдать файл или то, что из него сделано. Права уже проверены: так отдаёт и хозяину, и
/// гостю по ссылке.
pub(super) async fn send(
    state: &AppState,
    item: &DriveItem,
    part: Part,
    headers: &HeaderMap,
    download: bool,
) -> Result<Response, ApiError> {
    if item.kind != "file" {
        return Err(not_found());
    }
    let ready = match part {
        Part::Whole => true,
        Part::Small => item.preview == "ready",
        Part::Large => item.large,
        Part::Light => item.light == "ready",
    };
    if !ready {
        return Err(not_found());
    }
    let sha = sha_of(state, item.id).await?;
    let etag = etag_for(part, &sha);

    let (content_type, disposition, csp, ranged) = match part {
        Part::Small => return small_picture(state, &sha, &etag, headers).await,
        Part::Large => ("image/webp".to_owned(), None, CSP_SANDBOX, false),
        Part::Light => (
            "video/mp4".to_owned(),
            Some("inline".to_owned()),
            CSP_SANDBOX,
            true,
        ),
        Part::Whole => {
            let shown = if download { None } else { shown_as(&item.mime) };
            match shown {
                Some(mime) => (
                    mime.to_owned(),
                    Some(disposition("inline", &item.name)),
                    if mime == "application/pdf" {
                        CSP_PDF
                    } else {
                        CSP_SANDBOX
                    },
                    true,
                ),
                None => (
                    "application/octet-stream".to_owned(),
                    Some(disposition("attachment", &item.name)),
                    CSP_SANDBOX,
                    true,
                ),
            }
        }
    };

    if not_modified(headers, &etag) {
        return Ok(not_modified_response(&etag, csp));
    }

    let place = Place { sha256: sha, part };
    let opened = match part {
        // У самого файла размер уже в строке: просим нужный кусок сразу, одним запросом.
        Part::Whole => {
            let size = u64::try_from(item.size).unwrap_or(0);
            open_whole(state, place, headers, &etag, ranged, size).await?
        }
        _ => open_derived(state, place, headers, &etag, ranged).await?,
    };
    let (status, opened) = match opened {
        Ok(opened) => opened,
        Err(size) => return Ok(unsatisfiable(size)),
    };
    let length = opened.range.end - opened.range.start;
    let mut out = HeaderMap::new();
    set_header(&mut out, header::CONTENT_TYPE, &content_type);
    set_header(&mut out, header::CONTENT_LENGTH, &length.to_string());
    set_header(&mut out, header::ETAG, &etag);
    set_header(&mut out, header::CACHE_CONTROL, NO_CACHE);
    set_header(&mut out, header::ACCEPT_RANGES, "bytes");
    if let Some(disposition) = disposition {
        set_header(&mut out, header::CONTENT_DISPOSITION, &disposition);
    }
    safety(&mut out, csp);
    if status == StatusCode::PARTIAL_CONTENT && opened.range.end > opened.range.start {
        let content_range = format!(
            "bytes {}-{}/{}",
            opened.range.start,
            opened.range.end - 1,
            opened.size
        );
        set_header(&mut out, header::CONTENT_RANGE, &content_range);
    }
    Ok(reply(status, out, opened.body))
}

/// Открытый ответ или размер файла для ответа 416.
type OpenedFile = Result<(StatusCode, Opened), u64>;

/// Сам файл: размер из строки, поэтому хранилище открываем один раз под нужный кусок.
async fn open_whole(
    state: &AppState,
    place: Place,
    headers: &HeaderMap,
    etag: &str,
    ranged: bool,
    size: u64,
) -> Result<OpenedFile, ApiError> {
    let wanted = if ranged {
        wanted_range(headers, etag, size)
    } else {
        WantedRange::Whole
    };
    match wanted {
        WantedRange::Unsatisfiable => {
            // 416 называет размер из хранилища: строка с размером могла устареть.
            let full = state
                .drive
                .store
                .open(place, None)
                .await
                .map_err(store_error)?;
            Ok(Err(full.size))
        }
        WantedRange::Whole => match state.drive.store.open(place, Some(0..size)).await {
            Ok(opened) if opened.size == size => Ok(Ok((StatusCode::OK, opened))),
            Ok(_) => {
                // Размер в строке разошёлся с хранилищем — отдаём то, что там лежит.
                let full = state
                    .drive
                    .store
                    .open(place, None)
                    .await
                    .map_err(store_error)?;
                Ok(Ok((StatusCode::OK, full)))
            }
            Err(StoreError::Range(actual)) => {
                open_by_actual(state, place, headers, etag, ranged, actual).await
            }
            Err(error) => Err(store_error(error)),
        },
        WantedRange::Part(range) => match state.drive.store.open(place, Some(range)).await {
            Ok(opened) if opened.size == size => Ok(Ok((StatusCode::PARTIAL_CONTENT, opened))),
            Ok(opened) => open_by_actual(state, place, headers, etag, ranged, opened.size).await,
            Err(StoreError::Range(actual)) => {
                open_by_actual(state, place, headers, etag, ranged, actual).await
            }
            Err(error) => Err(store_error(error)),
        },
    }
}

/// Размер в строке разошёлся с хранилищем: выбрать кусок заново по настоящему размеру.
async fn open_by_actual(
    state: &AppState,
    place: Place,
    headers: &HeaderMap,
    etag: &str,
    ranged: bool,
    actual: u64,
) -> Result<OpenedFile, ApiError> {
    let wanted = if ranged {
        wanted_range(headers, etag, actual)
    } else {
        WantedRange::Whole
    };
    match wanted {
        WantedRange::Unsatisfiable => Ok(Err(actual)),
        WantedRange::Whole => {
            let full = state
                .drive
                .store
                .open(place, None)
                .await
                .map_err(store_error)?;
            Ok(Ok((StatusCode::OK, full)))
        }
        WantedRange::Part(range) => {
            let opened = state
                .drive
                .store
                .open(place, Some(range))
                .await
                .map_err(store_error)?;
            Ok(Ok((StatusCode::PARTIAL_CONTENT, opened)))
        }
    }
}

/// Производный файл (лёгкая копия, большая картинка): размера заранее нет.
async fn open_derived(
    state: &AppState,
    place: Place,
    headers: &HeaderMap,
    etag: &str,
    ranged: bool,
) -> Result<OpenedFile, ApiError> {
    let full = state
        .drive
        .store
        .open(place, None)
        .await
        .map_err(store_error)?;
    let size = full.size;
    let wanted = if ranged {
        wanted_range(headers, etag, size)
    } else {
        WantedRange::Whole
    };
    match wanted {
        WantedRange::Unsatisfiable => Ok(Err(size)),
        WantedRange::Whole => Ok(Ok((StatusCode::OK, full))),
        WantedRange::Part(range) if range == (0..size) => {
            Ok(Ok((StatusCode::PARTIAL_CONTENT, full)))
        }
        WantedRange::Part(range) => {
            let opened = state
                .drive
                .store
                .open(place, Some(range))
                .await
                .map_err(store_error)?;
            Ok(Ok((StatusCode::PARTIAL_CONTENT, opened)))
        }
    }
}

fn unsatisfiable(size: u64) -> Response {
    let error = ApiError::new(
        StatusCode::RANGE_NOT_SATISFIABLE,
        "range",
        "Такого куска в файле нет",
    );
    let mut response = error.into_response();
    let headers = response.headers_mut();
    set_header(headers, header::CONTENT_RANGE, &format!("bytes */{size}"));
    safety(headers, CSP_SANDBOX);
    response
}

/// С каким типом можно показать файл прямо на браузере. `None` — только скачать:
/// чужой HTML или SVG с нашего адреса выполнил бы свой код.
pub(super) fn shown_as(mime: &str) -> Option<&str> {
    let base = mime.split(';').next().unwrap_or("").trim();
    match base {
        "image/png" | "image/jpeg" | "image/gif" | "image/webp" | "image/avif"
        | "application/pdf" => Some(base),
        "text/plain" | "text/markdown" | "text/csv" | "application/json" => {
            Some("text/plain; charset=utf-8")
        }
        _ if base.starts_with("video/") || base.starts_with("audio/") => Some(base),
        _ => None,
    }
}

/// `Content-Disposition`: запасное латинское имя и полное по RFC 5987. Кавычки, точка с
/// запятой и переводы строк в имени не ломают заголовок.
fn disposition(kind: &str, name: &str) -> String {
    format!(
        "{kind}; filename=\"{}\"; filename*=UTF-8''{}",
        fallback_name(name),
        crate::agent_memory::encode_filename(name)
    )
}

/// Латинское имя на случай браузера без `filename*`: только безопасные знаки.
fn fallback_name(name: &str) -> String {
    let clean: String = name
        .chars()
        .map(|c| {
            if c.is_ascii_alphanumeric() || matches!(c, '.' | '-' | '_') {
                c
            } else {
                '_'
            }
        })
        .collect();
    let trimmed = clean.trim_matches('.');
    if trimmed.is_empty() {
        "file".to_owned()
    } else {
        trimmed.to_owned()
    }
}

fn etag_for(part: Part, sha: &Sha256) -> String {
    let hex = sha.to_hex();
    let suffix = match part {
        Part::Whole => "",
        Part::Small => "-small",
        Part::Large => "-large",
        Part::Light => "-light",
    };
    format!("\"{hex}{suffix}\"")
}

fn bare(tag: &str) -> &str {
    tag.trim().strip_prefix("W/").unwrap_or(tag.trim())
}

/// Совпал ли `If-None-Match` с нашим `ETag`.
fn not_modified(headers: &HeaderMap, etag: &str) -> bool {
    let Some(value) = headers
        .get(header::IF_NONE_MATCH)
        .and_then(|value| value.to_str().ok())
    else {
        return false;
    };
    value
        .split(',')
        .any(|part| part.trim() == "*" || bare(part) == bare(etag))
}

/// Есть ли в адресе `v=…`: картинка не меняется, её можно хранить вечно.
pub(super) fn versioned(query: Option<&str>) -> bool {
    query.is_some_and(|query| {
        query.split('&').any(|pair| {
            let key = pair.split_once('=').map_or(pair, |(key, _)| key);
            key == "v"
        })
    })
}

/// Подходит ли `If-Range`: его нет или он про этот же `ETag`.
fn if_range_matches(headers: &HeaderMap, etag: &str) -> bool {
    match headers
        .get(header::IF_RANGE)
        .and_then(|value| value.to_str().ok())
    {
        Some(value) => bare(value) == bare(etag),
        None => true,
    }
}

/// Что просят в `Range`.
#[derive(Debug, PartialEq, Eq)]
pub(super) enum WantedRange {
    /// Отдать файл целиком, 200.
    Whole,
    /// Отдать кусок, 206 (конец не входит).
    Part(Range<u64>),
    /// Такого куска нет, 416.
    Unsatisfiable,
}

/// Что попросили в `Range` до того, как известен размер файла.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(super) enum RangeAsk {
    /// Заголовка нет или его надо проигнорировать (несколько кусков, чужая единица).
    Whole,
    /// `bytes=a-b` включительно (конец не входит).
    Part(Range<u64>),
    /// `bytes=a-` — с места `a` до конца.
    From(u64),
    /// `bytes=-n` — последние `n` байт.
    Tail(u64),
    /// Мусор: 416.
    Bad,
}

fn wanted_range(headers: &HeaderMap, etag: &str, size: u64) -> WantedRange {
    if headers.get(header::RANGE).is_none() || !if_range_matches(headers, etag) {
        return WantedRange::Whole;
    }
    resolve_range(header_range(headers), size)
}

/// `Range` из заголовков в понятном виде; нечитаемый заголовок — `Bad`.
pub(super) fn header_range(headers: &HeaderMap) -> RangeAsk {
    match headers.get(header::RANGE) {
        None => RangeAsk::Whole,
        Some(value) => match value.to_str() {
            Ok(text) => range_ask(text),
            Err(_) => RangeAsk::Bad,
        },
    }
}

/// Разбор `Range: bytes=a-b`, `a-`, `-n` без размера файла. Несколько кусков сразу и чужая
/// единица — как будто `Range` нет; мусор и перевёрнутый кусок — `Bad` (416).
pub(super) fn range_ask(value: &str) -> RangeAsk {
    let value = value.trim();
    let Some((unit, spec)) = value.split_once('=') else {
        return RangeAsk::Whole;
    };
    if !unit.trim().eq_ignore_ascii_case("bytes") {
        return RangeAsk::Whole;
    }
    let spec = spec.trim();
    if spec.contains(',') {
        return RangeAsk::Whole;
    }
    let Some((start_text, end_text)) = spec.split_once('-') else {
        return RangeAsk::Bad;
    };
    let (start_text, end_text) = (start_text.trim(), end_text.trim());
    if start_text.is_empty() {
        return match end_text.parse::<u64>() {
            Ok(0) | Err(_) => RangeAsk::Bad,
            Ok(count) => RangeAsk::Tail(count),
        };
    }
    let Ok(start) = start_text.parse::<u64>() else {
        return RangeAsk::Bad;
    };
    if end_text.is_empty() {
        return RangeAsk::From(start);
    }
    match end_text.parse::<u64>() {
        Ok(last) if last >= start => RangeAsk::Part(start..last.saturating_add(1)),
        _ => RangeAsk::Bad,
    }
}

/// Применить запрошенный `Range` к файлу известного размера.
pub(super) fn resolve_range(ask: RangeAsk, size: u64) -> WantedRange {
    match ask {
        RangeAsk::Whole => WantedRange::Whole,
        RangeAsk::Bad => WantedRange::Unsatisfiable,
        RangeAsk::Part(range) => {
            if range.start >= size {
                WantedRange::Unsatisfiable
            } else {
                WantedRange::Part(range.start..range.end.min(size))
            }
        }
        RangeAsk::From(from) => {
            if from >= size {
                WantedRange::Unsatisfiable
            } else {
                WantedRange::Part(from..size)
            }
        }
        RangeAsk::Tail(tail) => {
            if tail == 0 || size == 0 {
                WantedRange::Unsatisfiable
            } else {
                WantedRange::Part(size.saturating_sub(tail)..size)
            }
        }
    }
}

/// Разбор `Range` для известного размера файла.
pub(super) fn parse_range(value: &str, size: u64) -> WantedRange {
    resolve_range(range_ask(value), size)
}

/// Маленькая картинка: кэш сервера → хранилище → положить в кэш.
async fn small_picture(
    state: &AppState,
    sha: &Sha256,
    etag: &str,
    headers: &HeaderMap,
) -> Result<Response, ApiError> {
    if not_modified(headers, etag) {
        return Ok(not_modified_response(etag, CSP_SANDBOX));
    }
    let path = cache_path(&state.drive.cache, sha);
    if let Some(bytes) = read_cache(&path).await {
        touch(&path).await;
        trim_if_due(&state.drive.cache);
        return Ok(webp_response(bytes, etag));
    }
    let place = Place {
        sha256: *sha,
        part: Part::Small,
    };
    let bytes = state
        .drive
        .store
        .read(place, MAX_PICTURE)
        .await
        .map_err(store_error)?;
    if is_webp(&bytes) {
        if let Err(error) = write_cache(&path, &bytes).await {
            tracing::warn!(%error, "Диск: маленькая картинка не легла в кэш");
        }
    } else {
        tracing::warn!("Диск: из хранилища пришла не WebP-картинка, в кэш не кладу");
    }
    trim_if_due(&state.drive.cache);
    Ok(webp_response(bytes, etag))
}

fn webp_response(bytes: Bytes, etag: &str) -> Response {
    let mut out = HeaderMap::new();
    set_header(&mut out, header::CONTENT_TYPE, "image/webp");
    set_header(&mut out, header::CONTENT_LENGTH, &bytes.len().to_string());
    set_header(&mut out, header::ETAG, etag);
    set_header(&mut out, header::CACHE_CONTROL, NO_CACHE);
    safety(&mut out, CSP_SANDBOX);
    reply(StatusCode::OK, out, Body::from(bytes))
}

fn not_modified_response(etag: &str, csp: &str) -> Response {
    let mut out = HeaderMap::new();
    set_header(&mut out, header::ETAG, etag);
    set_header(&mut out, header::CACHE_CONTROL, NO_CACHE);
    safety(&mut out, csp);
    reply(StatusCode::NOT_MODIFIED, out, Body::empty())
}

/// Заголовки, без которых чужой файл мог бы выполниться как страница Qubite.
fn safety(out: &mut HeaderMap, csp: &str) {
    set_header(out, header::X_CONTENT_TYPE_OPTIONS, "nosniff");
    set_header(out, header::CONTENT_SECURITY_POLICY, csp);
}

fn set_header(headers: &mut HeaderMap, name: HeaderName, value: &str) {
    if let Ok(value) = HeaderValue::from_str(value) {
        headers.insert(name, value);
    }
}

fn reply(status: StatusCode, headers: HeaderMap, body: Body) -> Response {
    let mut response = Response::new(body);
    *response.status_mut() = status;
    *response.headers_mut() = headers;
    response
}

fn cache_path(dir: &std::path::Path, sha: &Sha256) -> std::path::PathBuf {
    let hex = sha.to_hex();
    dir.join(&hex[..2]).join(format!("{hex}.webp"))
}

async fn read_cache(path: &std::path::Path) -> Option<Bytes> {
    let meta = tokio::fs::metadata(path).await.ok()?;
    if !meta.is_file() || meta.len() > MAX_PICTURE as u64 {
        return None;
    }
    let bytes = tokio::fs::read(path).await.ok()?;
    if !is_webp(&bytes) {
        tracing::warn!("Диск: битая картинка в кэше, заменю из хранилища");
        let _ = tokio::fs::remove_file(path).await;
        return None;
    }
    Some(Bytes::from(bytes))
}

/// Подпись WebP: `RIFF....WEBP`. Пустой или обрезанный файл кэша не отдаём.
fn is_webp(bytes: &[u8]) -> bool {
    bytes.len() >= 12 && &bytes[..4] == b"RIFF" && &bytes[8..12] == b"WEBP"
}

/// Запись через временный файл и переименование: читатель видит только целый файл.
async fn write_cache(path: &std::path::Path, bytes: &[u8]) -> std::io::Result<()> {
    let Some(dir) = path.parent() else {
        return Ok(());
    };
    tokio::fs::create_dir_all(dir).await?;
    let tmp = dir.join(format!(".{}.tmp", Uuid::now_v7()));
    if let Err(error) = tokio::fs::write(&tmp, bytes).await {
        let _ = tokio::fs::remove_file(&tmp).await;
        return Err(error);
    }
    let renamed = tokio::fs::rename(&tmp, path).await;
    if renamed.is_err() {
        let _ = tokio::fs::remove_file(&tmp).await;
    }
    renamed
}

/// «Недавно читали» — это дата файла в кэше.
async fn touch(path: &std::path::Path) {
    if let Ok(file) = tokio::fs::OpenOptions::new().write(true).open(path).await {
        let file = file.into_std().await;
        let _ = file.set_modified(SystemTime::now());
    }
}

fn trim_if_due(dir: &std::path::Path) {
    let now = Instant::now();
    let due = {
        let mut last = LAST_TRIM.lock().unwrap_or_else(|error| error.into_inner());
        match *last {
            Some(at) if now.duration_since(at) < TRIM_EVERY => false,
            _ => {
                *last = Some(now);
                true
            }
        }
    };
    if due {
        let dir = dir.to_path_buf();
        tokio::spawn(async move {
            trim_cache(&dir, CACHE_MAX).await;
        });
    }
}

/// Убрать из кэша самое давно не читанное, пока он не станет меньше `max_bytes`.
/// Смотрит только на `<два hex>/<sha>.webp` и наши давние `.<uuid>.tmp`: чужие файлы рядом
/// (кадры, лёгкие копии) не наши и в предел не входят.
pub async fn trim_cache(dir: &std::path::Path, max_bytes: u64) {
    let Ok(mut dirs) = tokio::fs::read_dir(dir).await else {
        return;
    };
    let mut files: Vec<(std::path::PathBuf, u64, SystemTime)> = Vec::new();
    let mut total = 0u64;
    while let Ok(Some(entry)) = dirs.next_entry().await {
        let name = entry.file_name();
        let Some(name) = name.to_str() else {
            continue;
        };
        if name.len() != 2 || !name.bytes().all(|b| b.is_ascii_hexdigit()) {
            continue;
        }
        let Ok(meta) = entry.metadata().await else {
            continue;
        };
        if !meta.is_dir() {
            continue;
        }
        let Ok(mut inner) = tokio::fs::read_dir(entry.path()).await else {
            continue;
        };
        while let Ok(Some(file)) = inner.next_entry().await {
            let file_name = file.file_name();
            let Some(file_name) = file_name.to_str() else {
                continue;
            };
            let Ok(meta) = file.metadata().await else {
                continue;
            };
            if !meta.is_file() {
                continue;
            }
            if is_temp_name(file_name) {
                let stale = meta
                    .modified()
                    .ok()
                    .and_then(|at| SystemTime::now().duration_since(at).ok())
                    .is_some_and(|age| age > STALE_TMP);
                if stale {
                    let _ = tokio::fs::remove_file(file.path()).await;
                }
                continue;
            }
            // Только `<sha256>.webp`: чужие файлы рядом (кадры, лёгкие копии) не наши.
            let is_picture = file_name.len() == 69
                && file_name.ends_with(".webp")
                && file_name.as_bytes()[..64]
                    .iter()
                    .all(|b| b.is_ascii_hexdigit());
            if !is_picture {
                continue;
            }
            let size = meta.len();
            let at = meta.modified().unwrap_or(SystemTime::UNIX_EPOCH);
            total += size;
            files.push((file.path(), size, at));
        }
    }
    if total <= max_bytes {
        return;
    }
    files.sort_by_key(|(_, _, at)| *at);
    for (path, size, _) in files {
        if total <= max_bytes {
            break;
        }
        if tokio::fs::remove_file(&path).await.is_ok() {
            total = total.saturating_sub(size);
        }
    }
}

/// Наш временный файл записи в кэш: `.<uuid>.tmp` (мог остаться при обрыве).
fn is_temp_name(name: &str) -> bool {
    name.strip_prefix('.')
        .and_then(|name| name.strip_suffix(".tmp"))
        .is_some_and(|id| Uuid::parse_str(id).is_ok())
}

/// Хеш содержимого файла: в `DriveItem` его нет, а картинкам и ETag он нужен.
async fn sha_of(state: &AppState, id: Uuid) -> Result<Sha256, ApiError> {
    let mut conn = connection(state).await?;
    let hex: Option<String> = sqlx::query_scalar(
        "SELECT encode(sha256, 'hex') FROM drive_items \
         WHERE id = $1 AND kind = 'file' AND sha256 IS NOT NULL",
    )
    .bind(id)
    .fetch_optional(&mut *conn)
    .await
    .map_err(db_error)?;
    let hex = hex.ok_or_else(not_found)?;
    Sha256::from_hex(&hex).map_err(|error| {
        tracing::error!(%error, "Диск: у файла плохой хеш");
        ApiError::internal()
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn range(start: u64, end: u64) -> WantedRange {
        WantedRange::Part(start..end)
    }

    #[test]
    fn range_forms() {
        assert_eq!(parse_range("bytes=0-4", 10), range(0, 5));
        assert_eq!(parse_range("bytes=5-", 10), range(5, 10));
        assert_eq!(parse_range("bytes=-3", 10), range(7, 10));
        assert_eq!(parse_range("bytes=-30", 10), range(0, 10));
        assert_eq!(parse_range("bytes=5-100", 10), range(5, 10));
        assert_eq!(parse_range("bytes=0-0", 10), range(0, 1));
        assert_eq!(parse_range("bytes=0-", 10), range(0, 10));
        assert_eq!(parse_range(" Bytes = 2 - 3 ", 10), range(2, 4));
        // Несколько кусков сразу — отдаём файл целиком.
        assert_eq!(parse_range("bytes=0-1, 3-4", 10), WantedRange::Whole);
        // Мусор, перевёрнутый кусок и начало за концом — 416.
        assert_eq!(parse_range("bytes=abc", 10), WantedRange::Unsatisfiable);
        assert_eq!(parse_range("bytes=5-3", 10), WantedRange::Unsatisfiable);
        assert_eq!(parse_range("bytes=-", 10), WantedRange::Unsatisfiable);
        assert_eq!(parse_range("bytes=-0", 10), WantedRange::Unsatisfiable);
        assert_eq!(parse_range("bytes=10-", 10), WantedRange::Unsatisfiable);
        assert_eq!(parse_range("bytes=10-12", 10), WantedRange::Unsatisfiable);
        assert_eq!(parse_range("bytes=0-", 0), WantedRange::Unsatisfiable);
        // Чужая единица измерения — как будто Range нет.
        assert_eq!(parse_range("items=0-5", 10), WantedRange::Whole);
    }

    #[test]
    fn if_range_and_etag() {
        let headers = |pairs: &[(&str, &str)]| {
            let mut map = HeaderMap::new();
            for (name, value) in pairs {
                map.insert(
                    HeaderName::from_bytes(name.as_bytes()).unwrap(),
                    HeaderValue::from_str(value).unwrap(),
                );
            }
            map
        };
        let tag = "\"abc\"";
        assert!(not_modified(&headers(&[("if-none-match", "\"abc\"")]), tag));
        assert!(not_modified(
            &headers(&[("if-none-match", "W/\"abc\"")]),
            tag
        ));
        assert!(not_modified(
            &headers(&[("if-none-match", "\"x\", \"abc\"")]),
            tag
        ));
        assert!(not_modified(&headers(&[("if-none-match", "*")]), tag));
        assert!(!not_modified(&headers(&[("if-none-match", "\"x\"")]), tag));
        assert!(!not_modified(&headers(&[]), tag));

        assert_eq!(
            wanted_range(&headers(&[("range", "bytes=0-1")]), tag, 10),
            range(0, 2)
        );
        assert_eq!(
            wanted_range(
                &headers(&[("range", "bytes=0-1"), ("if-range", "\"abc\"")]),
                tag,
                10
            ),
            range(0, 2)
        );
        assert_eq!(
            wanted_range(
                &headers(&[("range", "bytes=0-1"), ("if-range", "\"old\"")]),
                tag,
                10
            ),
            WantedRange::Whole
        );
    }

    #[test]
    fn picture_version_in_address() {
        assert!(versioned(Some("v=1")));
        assert!(versioned(Some("large=true&v=123")));
        assert!(versioned(Some("pass=abc&v=123&large=true")));
        assert!(versioned(Some("v=")));
        assert!(!versioned(None));
        assert!(!versioned(Some("")));
        assert!(!versioned(Some("large=true")));
        assert!(!versioned(Some("version=1")));
    }

    #[test]
    fn webp_signature() {
        assert!(is_webp(b"RIFF\0\0\0\0WEBPVP8 "));
        assert!(is_webp(b"RIFF....WEBP"));
        assert!(!is_webp(b""));
        assert!(!is_webp(b"RIFF....WEB"));
        assert!(!is_webp(b"RIFF....NOPE"));
        assert!(!is_webp(b"GIF89a......"));
    }

    #[test]
    fn what_may_be_shown_in_place() {
        for mime in [
            "image/png",
            "image/jpeg",
            "image/gif",
            "image/webp",
            "image/avif",
            "video/mp4",
            "video/quicktime",
            "audio/mpeg",
            "application/pdf",
        ] {
            assert_eq!(shown_as(mime), Some(mime), "{mime}");
        }
        for mime in [
            "text/plain",
            "text/plain; charset=utf-8",
            "text/csv",
            "application/json",
        ] {
            assert_eq!(shown_as(mime), Some("text/plain; charset=utf-8"), "{mime}");
        }
        for mime in [
            "text/html",
            "image/svg+xml",
            "application/zip",
            "application/octet-stream",
            "text/html; charset=utf-8",
            "",
        ] {
            assert_eq!(shown_as(mime), None, "{mime}");
        }
    }

    #[test]
    fn disposition_keeps_the_name_and_the_header() {
        let name = "Отчёт; \"итог\".pdf";
        let value = disposition("attachment", name);
        assert!(
            HeaderValue::from_str(&value).is_ok(),
            "заголовок должен собираться: {value}"
        );
        assert!(value.starts_with("attachment; filename=\""));
        let (_, rest) = value.split_once("filename=\"").unwrap();
        let (fallback, tail) = rest.split_once("\"; ").unwrap();
        assert!(
            fallback
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b"._-".contains(&b))
        );
        assert_eq!(
            tail,
            "filename*=UTF-8''%D0%9E%D1%82%D1%87%D1%91%D1%82%3B%20%22%D0%B8%D1%82%D0%BE%D0%B3%22.pdf"
        );

        // Перевод строки в имени не разрывает заголовок.
        let evil = "a\r\nX-Evil: 1.txt";
        let value = disposition("inline", evil);
        assert!(HeaderValue::from_str(&value).is_ok());
        assert!(!value.contains('\r') && !value.contains('\n'));
        assert!(value.contains("%0D%0A"));

        assert_eq!(fallback_name(".."), "file");
        assert_eq!(fallback_name("фото 1.png"), "_____1.png");
    }
}
