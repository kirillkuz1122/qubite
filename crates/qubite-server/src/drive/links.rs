//! Ссылка на файл или папку: срок, пароль, счётчики. По ней смотрят и скачивают без входа.
//!
//! Устроено как ссылки «Рисования» (`crate::ink::people`): адрес на сайте — `/d/{token}`,
//! после верного пароля гость получает пропуск и прикладывает его к адресам файлов.

use std::{
    collections::HashMap,
    sync::{Mutex, OnceLock},
    time::{Duration, Instant},
};

use axum::{
    Json,
    extract::{Path, Query, State, rejection::JsonRejection},
    http::{HeaderMap, HeaderValue, Method, StatusCode, Uri, header},
    response::Response,
};
use qubite_policy::{Read, Write};
use serde::{Deserialize, Serialize};
use sqlx::PgConnection;
use time::OffsetDateTime;
use utoipa::{IntoParams, ToSchema};
use uuid::Uuid;

use super::{
    ApiErrorBody, DriveItem, MODULE,
    archive::send_archive,
    connection,
    content::{IMMUTABLE, send, versioned},
    db_error, invalid,
    items::{DriveCrumb, PAGE, children, inside, path_of},
    not_found, own,
    store::Part,
};
use crate::{
    AppState,
    auth::{ApiError, Authenticated},
    modules::authorize,
};

/// Больше действующих ссылок на один файл или папку не делаем.
const MAX_LINKS: i64 = 20;
/// Столько раз можно ошибиться паролем ссылки за [`TRIES_FOR`].
const TRIES: u32 = 10;
const TRIES_FOR: Duration = Duration::from_secs(600);
fn no_link() -> ApiError {
    ApiError::new(
        StatusCode::NOT_FOUND,
        "not_found",
        "Ссылка не работает: её закрыли или вышел срок",
    )
}

#[derive(Debug, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct DriveLinkNew {
    /// От 4 знаков; нет — без пароля.
    pub password: Option<String>,
    /// Сколько дней работает, 1–365; нет — пока не закроют.
    pub days: Option<i32>,
}

#[derive(Debug, Serialize, ToSchema, sqlx::FromRow)]
pub struct DriveLink {
    pub id: Uuid,
    pub item_id: Uuid,
    /// Имя и вид того, на что она.
    pub name: String,
    pub kind: String,
    /// Адрес на сайте — `/d/{token}`.
    pub token: String,
    pub has_password: bool,
    #[serde(with = "time::serde::rfc3339::option")]
    pub expires_at: Option<OffsetDateTime>,
    #[serde(with = "time::serde::rfc3339")]
    pub created_at: OffsetDateTime,
    /// Сколько раз открывали и скачивали.
    pub opened: i64,
    pub downloads: i64,
    #[serde(with = "time::serde::rfc3339::option")]
    pub used_at: Option<OffsetDateTime>,
}

#[derive(Debug, Serialize, ToSchema)]
pub struct DriveLinks {
    pub items: Vec<DriveLink>,
}

#[derive(Debug, Deserialize, IntoParams)]
#[into_params(parameter_in = Query)]
pub struct LinksQuery {
    /// Только ссылки на этот файл или папку.
    pub item: Option<Uuid>,
}

/// Действующие ссылки, новые сверху.
#[utoipa::path(get, path = "/api/v1/drive/links", tag = "drive", operation_id = "drive_links", params(LinksQuery),
    responses((status = 200, description = "Ссылки", body = DriveLinks)))]
pub async fn list(
    State(state): State<AppState>,
    session: Authenticated,
    Query(query): Query<LinksQuery>,
) -> Result<Json<DriveLinks>, ApiError> {
    authorize::<Read>(&state, &session, MODULE).await?;
    let mut conn = connection(&state).await?;
    let items: Vec<DriveLink> = sqlx::query_as(
        "SELECT l.id, l.item_id, i.name, i.kind, l.token, \
             l.password_hash IS NOT NULL AS has_password, l.expires_at, l.created_at, \
             l.opened, l.downloads, l.used_at \
         FROM drive_links l JOIN drive_items i ON i.id = l.item_id \
         WHERE i.owner_id = $1 AND i.trashed_at IS NULL AND l.revoked_at IS NULL \
             AND (l.expires_at IS NULL OR l.expires_at > now()) \
             AND ($2::uuid IS NULL OR l.item_id = $2) \
         ORDER BY l.created_at DESC, l.id DESC",
    )
    .bind(session.0.account_id)
    .bind(query.item)
    .fetch_all(&mut *conn)
    .await
    .map_err(db_error)?;
    Ok(Json(DriveLinks { items }))
}

/// Сделать ссылку.
#[utoipa::path(post, path = "/api/v1/drive/items/{id}/links", tag = "drive", operation_id = "drive_link_create", request_body = DriveLinkNew,
    params(("id" = Uuid, Path, description = "ID файла или папки")),
    responses(
        (status = 200, description = "Ссылка", body = DriveLink),
        (status = 400, description = "Неверный пароль, срок или ссылок уже 20", body = ApiErrorBody),
        (status = 404, description = "Нет такого файла или он в корзине", body = ApiErrorBody),
    ))]
pub async fn create(
    State(state): State<AppState>,
    session: Authenticated,
    Path(id): Path<Uuid>,
    input: Result<Json<DriveLinkNew>, JsonRejection>,
) -> Result<Json<DriveLink>, ApiError> {
    authorize::<Write>(&state, &session, MODULE).await?;
    let Json(input) = input.map_err(|_| invalid("Неверный пароль, срок или лишнее поле"))?;
    if input.days.is_some_and(|days| !(1..=365).contains(&days)) {
        return Err(invalid("Срок — от 1 до 365 дней"));
    }
    let password_hash = match input.password.as_deref().map(str::trim) {
        None | Some("") => None,
        Some(password) if !(4..=100).contains(&password.chars().count()) => {
            return Err(invalid("Пароль — от 4 до 100 знаков"));
        }
        Some(password) => Some(state.auth.passwords.hash(password).await.map_err(|error| {
            tracing::error!(%error, "Диск: пароль ссылки не посчитан");
            ApiError::internal()
        })?),
    };
    let account = session.0.account_id;
    let mut conn = connection(&state).await?;
    let item = own(&mut conn, account, id).await?;
    if item.trashed_at.is_some() {
        return Err(not_found());
    }
    let count: i64 = sqlx::query_scalar(
        "SELECT count(*) FROM drive_links WHERE item_id = $1 AND revoked_at IS NULL \
             AND (expires_at IS NULL OR expires_at > now())",
    )
    .bind(id)
    .fetch_one(&mut *conn)
    .await
    .map_err(db_error)?;
    if count >= MAX_LINKS {
        return Err(invalid("Ссылок уже 20 — закройте лишние"));
    }
    let link = Uuid::now_v7();
    let token = qubite_auth::random_token();
    let made: DriveLink = sqlx::query_as(
        "WITH made AS ( \
             INSERT INTO drive_links (id, item_id, token, password_hash, expires_at, created_by) \
             VALUES ($1, $2, $3, $4, now() + make_interval(days => $5), $6) \
             RETURNING id, item_id, token, password_hash, expires_at, created_at, opened, \
                 downloads, used_at \
         ) \
         SELECT m.id, m.item_id, i.name, i.kind, m.token, \
             m.password_hash IS NOT NULL AS has_password, m.expires_at, m.created_at, \
             m.opened, m.downloads, m.used_at \
         FROM made m JOIN drive_items i ON i.id = m.item_id",
    )
    .bind(link)
    .bind(id)
    .bind(&token)
    .bind(password_hash)
    .bind(input.days)
    .bind(account)
    .fetch_one(&mut *conn)
    .await
    .map_err(db_error)?;
    Ok(Json(made))
}

/// Закрыть ссылку: дальше по ней ничего не открыть.
#[utoipa::path(delete, path = "/api/v1/drive/links/{id}", tag = "drive", operation_id = "drive_link_remove",
    params(("id" = Uuid, Path, description = "ID ссылки")),
    responses(
        (status = 204, description = "Закрыта"),
        (status = 404, description = "Нет такой ссылки или чужая", body = ApiErrorBody),
    ))]
pub async fn remove(
    State(state): State<AppState>,
    session: Authenticated,
    Path(id): Path<Uuid>,
) -> Result<StatusCode, ApiError> {
    authorize::<Write>(&state, &session, MODULE).await?;
    let mut conn = connection(&state).await?;
    let closed = sqlx::query(
        "UPDATE drive_links l SET revoked_at = now() \
         FROM drive_items i \
         WHERE l.id = $2 AND l.item_id = i.id AND i.owner_id = $1 AND l.revoked_at IS NULL",
    )
    .bind(session.0.account_id)
    .bind(id)
    .execute(&mut *conn)
    .await
    .map_err(db_error)?
    .rows_affected();
    if closed == 0 {
        return Err(ApiError::new(
            StatusCode::NOT_FOUND,
            "not_found",
            "Ссылка уже закрыта или её нет",
        ));
    }
    Ok(StatusCode::NO_CONTENT)
}

// ---------------------------------------------------------------- гостю

#[derive(Debug, Default, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct DriveOpen {
    pub password: Option<String>,
    /// Пропуск из прошлого ответа: пароль второй раз не нужен.
    pub pass: Option<String>,
    /// Папка внутри открытой папки; нет — она сама.
    pub folder: Option<Uuid>,
    #[serde(default)]
    pub skip: i64,
}

/// Файл или папка, открытые по ссылке.
#[derive(Debug, Serialize, ToSchema)]
pub struct DriveShared {
    /// На что ссылка.
    pub item: DriveItem,
    /// Папки от открытой по ссылке до той, что показана; у файла пусто.
    pub path: Vec<DriveCrumb>,
    /// Содержимое показанной папки; у файла пусто.
    pub items: Vec<DriveItem>,
    /// Есть продолжение: столько строк пропустить в следующем запросе.
    pub next: Option<i64>,
    /// Пропуск: приложить к следующим запросам и адресам файлов; есть и у ссылки без пароля.
    pub pass: String,
    #[serde(with = "time::serde::rfc3339::option")]
    pub expires_at: Option<OffsetDateTime>,
}

/// Найденная ссылка вместе с владельцем её файла или папки.
#[derive(Debug, sqlx::FromRow)]
struct Link {
    id: Uuid,
    item_id: Uuid,
    owner_id: Uuid,
    password_hash: Option<String>,
    expires_at: Option<OffsetDateTime>,
}

/// Действующая ссылка на живой файл или папку.
async fn link_of(conn: &mut PgConnection, token: &str) -> Result<Link, ApiError> {
    if token.is_empty() || token.len() > 200 {
        return Err(no_link());
    }
    sqlx::query_as(
        "SELECT l.id, l.item_id, i.owner_id, l.password_hash, l.expires_at \
         FROM drive_links l JOIN drive_items i ON i.id = l.item_id \
         WHERE l.token = $1 AND l.revoked_at IS NULL \
             AND (l.expires_at IS NULL OR l.expires_at > now()) \
             AND i.trashed_at IS NULL",
    )
    .bind(token)
    .fetch_optional(&mut *conn)
    .await
    .map_err(db_error)?
    .ok_or_else(no_link)
}

/// Пропуск после верного пароля: посчитать его может только сервер, хранить не нужно.
fn pass_of(token: &str, password_hash: &str) -> String {
    qubite_auth::token_hash(&format!("drive-pass:{token}:{password_hash}"))
        .iter()
        .map(|byte| format!("{byte:02x}"))
        .collect()
}

/// Не больше [`TRIES`] ошибок пароля на ссылку за [`TRIES_FOR`].
fn tries() -> &'static Mutex<HashMap<Uuid, (u32, Instant)>> {
    static TRIED: OnceLock<Mutex<HashMap<Uuid, (u32, Instant)>>> = OnceLock::new();
    TRIED.get_or_init(Mutex::default)
}

/// Занять попытку до проверки пароля: тогда параллельные запросы видят уже занятые,
/// и ошибок проходит ровно [`TRIES`], а не сколько успело проскочить.
fn take_try(link: Uuid) -> bool {
    let mut tried = tries().lock().expect("попытки");
    tried.retain(|_, (_, since)| since.elapsed() < TRIES_FOR);
    let entry = tried.entry(link).or_insert((0, Instant::now()));
    if entry.0 >= TRIES {
        return false;
    }
    entry.0 += 1;
    true
}

/// Вернуть занятую попытку: пароль верный или проверить его не удалось.
fn give_back(link: Uuid) {
    let mut tried = tries().lock().expect("попытки");
    let left = match tried.get_mut(&link) {
        Some((count, _)) => {
            *count = count.saturating_sub(1);
            *count
        }
        None => return,
    };
    if left == 0 {
        tried.remove(&link);
    }
}

/// Верный пароль или пропуск — вернуть пропуск. Он есть и у ссылки без пароля:
/// так сервер отличает первый заход от хождения по папкам и страницам.
async fn enter(
    state: &AppState,
    link: &Link,
    token: &str,
    password: Option<&str>,
    pass: Option<&str>,
) -> Result<String, ApiError> {
    let Some(hash) = &link.password_hash else {
        return Ok(pass_of(token, ""));
    };
    let expected = pass_of(token, hash);
    // Сравниваем хеши: время сравнения ничего не говорит о самом пропуске.
    if pass.is_some_and(|pass| qubite_auth::token_hash(pass) == qubite_auth::token_hash(&expected))
    {
        return Ok(expected);
    }
    let need = |message: &str| ApiError::new(StatusCode::FORBIDDEN, "password_needed", message);
    let Some(password) = password.map(str::trim).filter(|value| !value.is_empty()) else {
        return Err(need("Нужен пароль"));
    };
    if !take_try(link.id) {
        return Err(ApiError::new(
            StatusCode::TOO_MANY_REQUESTS,
            "too_many",
            "Слишком много попыток. Подождите десять минут",
        ));
    }
    let right = match state.auth.passwords.verify(password, hash).await {
        Ok(right) => right,
        Err(error) => {
            give_back(link.id);
            tracing::error!(%error, "Диск: пароль ссылки не проверен");
            return Err(ApiError::internal());
        }
    };
    if !right {
        return Err(need("Пароль не подошёл"));
    }
    give_back(link.id);
    Ok(expected)
}

/// Что гость видит от строки: без звёздочки, без отметки о ссылках и без папки выше открытой.
fn for_guest(mut item: DriveItem, root: Uuid) -> DriveItem {
    item.starred = false;
    item.shared = false;
    if item.id == root {
        item.parent_id = None;
    }
    item
}

/// Живой файл или папка по ссылке: сам корень или что-то живое внутри него.
async fn guest_item(conn: &mut PgConnection, link: &Link, id: Uuid) -> Result<DriveItem, ApiError> {
    if id != link.item_id && !inside(conn, link.item_id, id).await? {
        return Err(not_found());
    }
    let item = own(conn, link.owner_id, id).await?;
    if item.trashed_at.is_some() {
        return Err(if id == link.item_id {
            no_link()
        } else {
            not_found()
        });
    }
    Ok(for_guest(item, link.item_id))
}

/// Файл или папка по ссылке: сначала ссылка и пропуск, потом разбор id и проверка «внутри».
/// По чужому адресу не видно даже, что с запросом не так. `id` — нет: сама папка ссылки.
async fn guest_file(
    state: &AppState,
    conn: &mut PgConnection,
    token: &str,
    id: Option<&str>,
    pass: Option<&str>,
) -> Result<(Link, DriveItem), ApiError> {
    let link = link_of(conn, token).await?;
    enter(state, &link, token, None, pass).await?;
    let id = match id {
        Some(id) => Uuid::parse_str(id).map_err(|_| not_found())?,
        None => link.item_id,
    };
    let item = guest_item(conn, &link, id).await?;
    Ok((link, item))
}

/// Счётчик скачиваний: один UPDATE, ошибка счётчика не мешает отдать файл.
async fn add_download(state: &AppState, link: Uuid) {
    if let Err(error) = sqlx::query(
        "UPDATE drive_links SET downloads = downloads + 1, used_at = now() WHERE id = $1",
    )
    .bind(link)
    .execute(state.db.pool())
    .await
    {
        tracing::warn!(%error, "Диск: счётчик ссылки не записан");
    }
}

/// Файл скачан целиком: 200 или 206 с начала файла. Докачка с середины не считается.
fn downloaded_whole(response: &Response) -> bool {
    match response.status() {
        StatusCode::OK => true,
        StatusCode::PARTIAL_CONTENT => response
            .headers()
            .get(header::CONTENT_RANGE)
            .and_then(|value| value.to_str().ok())
            .is_some_and(|value| value.trim_start().starts_with("bytes 0-")),
        _ => false,
    }
}

/// Открыть ссылку. Вход в Qubite не нужен.
#[utoipa::path(post, path = "/api/drive-link/{token}", tag = "drive", operation_id = "drive_shared", request_body = DriveOpen,
    params(("token" = String, Path, description = "Из адреса ссылки")),
    responses(
        (status = 200, description = "Файл или папка", body = DriveShared),
        (status = 403, description = "`password_needed`: нужен пароль или он не подошёл", body = ApiErrorBody),
        (status = 404, description = "Ссылку закрыли, вышел срок или файл удалён", body = ApiErrorBody),
        (status = 429, description = "Слишком много попыток", body = ApiErrorBody),
    ))]
pub async fn shared(
    State(state): State<AppState>,
    Path(token): Path<String>,
    input: Option<Json<DriveOpen>>,
) -> Result<Json<DriveShared>, ApiError> {
    let input = input.map(|Json(input)| input).unwrap_or_default();
    let mut conn = connection(&state).await?;
    let link = link_of(&mut conn, &token).await?;
    let pass = enter(
        &state,
        &link,
        &token,
        input.password.as_deref(),
        input.pass.as_deref(),
    )
    .await?;
    let root = guest_item(&mut conn, &link, link.item_id).await?;
    let skip = input.skip.max(0);
    let shown = match (root.kind.as_str(), input.folder) {
        ("folder", Some(folder)) => {
            let item = guest_item(&mut conn, &link, folder).await?;
            if item.kind != "folder" {
                return Err(not_found());
            }
            Some(item.id)
        }
        ("folder", None) => Some(root.id),
        (_, Some(_)) => return Err(not_found()),
        (_, None) => None,
    };
    let (path, items, next) = match shown {
        Some(folder) => {
            let path = path_of(&mut conn, folder, Some(root.id)).await?;
            let items = children(&mut conn, folder, skip).await?;
            let next = if items.len() as i64 >= PAGE {
                let after = skip.saturating_add(PAGE);
                let more: bool = sqlx::query_scalar(
                    "SELECT EXISTS (SELECT 1 FROM drive_items WHERE parent_id = $1 \
                         AND trashed_at IS NULL LIMIT 1 OFFSET $2)",
                )
                .bind(folder)
                .bind(after)
                .fetch_one(&mut *conn)
                .await
                .map_err(db_error)?;
                more.then_some(after)
            } else {
                None
            };
            let items: Vec<DriveItem> = items
                .into_iter()
                .map(|item| for_guest(item, root.id))
                .collect();
            (path, items, next)
        }
        None => (Vec::new(), Vec::new(), None),
    };
    // Открытие — первый заход без пропуска (skip == 0), даже сразу в подпапке.
    // Пропуск есть у любой ссылки, поэтому перелистывание страницы и хождение по подпапкам
    // (с пропуском) счётчик не крутят. У ссылки с паролем первый запрос без пароля до счётчика
    // не доходит, а верный пароль сразу возвращает пропуск.
    let no_pass = input
        .pass
        .as_deref()
        .is_none_or(|pass| pass.trim().is_empty());
    let opened = skip == 0 && no_pass;
    if opened
        && let Err(error) =
            sqlx::query("UPDATE drive_links SET opened = opened + 1, used_at = now() WHERE id = $1")
                .bind(link.id)
                .execute(&mut *conn)
                .await
    {
        tracing::warn!(%error, "Диск: счётчик ссылки не записан");
    }
    Ok(Json(DriveShared {
        item: root,
        path,
        items,
        next,
        pass,
        expires_at: link.expires_at,
    }))
}

#[derive(Debug, Default, Deserialize, IntoParams)]
#[into_params(parameter_in = Query)]
pub struct SharedQuery {
    /// Пропуск ссылки с паролем.
    pub pass: Option<String>,
    /// Скачать, а не показать.
    #[serde(default)]
    pub download: bool,
    /// Большая картинка, а не маленькая.
    #[serde(default)]
    pub large: bool,
}

/// Файл по ссылке: сам или внутри открытой папки.
#[utoipa::path(get, path = "/api/drive-link/{token}/items/{id}/content", tag = "drive", operation_id = "drive_shared_content",
    params(("token" = String, Path, description = "Из адреса ссылки"), ("id" = Uuid, Path, description = "ID файла"), SharedQuery),
    responses(
        (status = 200, description = "Файл", content_type = "application/octet-stream", body = Vec<u8>),
        (status = 206, description = "Кусок по `Range`", content_type = "application/octet-stream", body = Vec<u8>),
        (status = 403, description = "Нужен пропуск", body = ApiErrorBody),
        (status = 404, description = "Ссылку закрыли или файла по ней нет", body = ApiErrorBody),
    ))]
pub async fn shared_content(
    State(state): State<AppState>,
    Path((token, id)): Path<(String, String)>,
    Query(query): Query<SharedQuery>,
    method: Method,
    headers: HeaderMap,
) -> Result<Response, ApiError> {
    let mut conn = connection(&state).await?;
    // Сначала ссылка: по чужому адресу не видно даже, что с запросом не так.
    let (link, item) = guest_file(
        &state,
        &mut conn,
        &token,
        Some(id.as_str()),
        query.pass.as_deref(),
    )
    .await?;
    drop(conn);
    let response = send(&state, &item, Part::Whole, &headers, query.download).await?;
    // HEAD — это только «есть ли файл», скачиванием не считается.
    if method == Method::GET && query.download && downloaded_whole(&response) {
        add_download(&state, link.id).await;
    }
    Ok(response)
}

/// Картинка файла по ссылке.
#[utoipa::path(get, path = "/api/drive-link/{token}/items/{id}/picture", tag = "drive", operation_id = "drive_shared_picture",
    params(("token" = String, Path, description = "Из адреса ссылки"), ("id" = Uuid, Path, description = "ID файла"), SharedQuery),
    responses(
        (status = 200, description = "Картинка", content_type = "image/webp", body = Vec<u8>),
        (status = 403, description = "Нужен пропуск", body = ApiErrorBody),
        (status = 404, description = "Ссылку закрыли или картинки нет", body = ApiErrorBody),
    ))]
pub async fn shared_picture(
    State(state): State<AppState>,
    Path((token, id)): Path<(String, String)>,
    Query(query): Query<SharedQuery>,
    uri: Uri,
    headers: HeaderMap,
) -> Result<Response, ApiError> {
    let mut conn = connection(&state).await?;
    let (_, item) = guest_file(
        &state,
        &mut conn,
        &token,
        Some(id.as_str()),
        query.pass.as_deref(),
    )
    .await?;
    drop(conn);
    let part = if query.large {
        Part::Large
    } else {
        Part::Small
    };
    let mut response = send(&state, &item, part, &headers, false).await?;
    if versioned(uri.query()) {
        response
            .headers_mut()
            .insert(header::CACHE_CONTROL, HeaderValue::from_static(IMMUTABLE));
    }
    Ok(response)
}

/// Лёгкая копия видео по ссылке.
#[utoipa::path(get, path = "/api/drive-link/{token}/items/{id}/light", tag = "drive", operation_id = "drive_shared_light",
    params(("token" = String, Path, description = "Из адреса ссылки"), ("id" = Uuid, Path, description = "ID файла"), SharedQuery),
    responses(
        (status = 200, description = "Видео", content_type = "video/mp4", body = Vec<u8>),
        (status = 206, description = "Кусок по `Range`", content_type = "video/mp4", body = Vec<u8>),
        (status = 403, description = "Нужен пропуск", body = ApiErrorBody),
        (status = 404, description = "Ссылку закрыли или копии нет", body = ApiErrorBody),
    ))]
pub async fn shared_light(
    State(state): State<AppState>,
    Path((token, id)): Path<(String, String)>,
    Query(query): Query<SharedQuery>,
    headers: HeaderMap,
) -> Result<Response, ApiError> {
    let mut conn = connection(&state).await?;
    let (_, item) = guest_file(
        &state,
        &mut conn,
        &token,
        Some(id.as_str()),
        query.pass.as_deref(),
    )
    .await?;
    drop(conn);
    send(&state, &item, Part::Light, &headers, false).await
}

#[derive(Debug, Default, Deserialize, IntoParams)]
#[into_params(parameter_in = Query)]
pub struct SharedArchiveQuery {
    /// Пропуск ссылки с паролем.
    pub pass: Option<String>,
    /// Папка внутри открытой; нет — она сама.
    pub folder: Option<Uuid>,
}

/// Папка по ссылке одним ZIP.
#[utoipa::path(get, path = "/api/drive-link/{token}/archive", tag = "drive", operation_id = "drive_shared_archive",
    params(("token" = String, Path, description = "Из адреса ссылки"), SharedArchiveQuery),
    responses(
        (status = 200, description = "Архив", content_type = "application/zip", body = Vec<u8>),
        (status = 403, description = "Нужен пропуск", body = ApiErrorBody),
        (status = 404, description = "Ссылку закрыли или папки нет", body = ApiErrorBody),
    ))]
pub async fn shared_archive(
    State(state): State<AppState>,
    Path(token): Path<String>,
    Query(query): Query<SharedArchiveQuery>,
    method: Method,
) -> Result<Response, ApiError> {
    let mut conn = connection(&state).await?;
    let (link, root) = guest_file(&state, &mut conn, &token, None, query.pass.as_deref()).await?;
    if root.kind != "folder" {
        return Err(not_found());
    }
    let (folder, name) = match query.folder {
        Some(folder) => {
            let item = guest_item(&mut conn, &link, folder).await?;
            if item.kind != "folder" {
                return Err(not_found());
            }
            (item.id, item.name)
        }
        None => (root.id, root.name),
    };
    drop(conn);
    let response = send_archive(&state, &[folder], &name).await?;
    // HEAD не скачивает архив: счётчик и дата открытия не меняются.
    if method == Method::GET {
        add_download(&state, link.id).await;
    }
    Ok(response)
}
