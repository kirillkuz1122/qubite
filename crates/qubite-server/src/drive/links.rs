//! Ссылка на файл или папку: срок, пароль, счётчики. По ней смотрят и скачивают без входа.
//!
//! Устроено как ссылки «Рисования» (`crate::ink::people`): адрес на сайте — `/d/{token}`,
//! после верного пароля гость получает пропуск и прикладывает его к адресам файлов.

use axum::{
    Json,
    extract::{Path, Query, State, rejection::JsonRejection},
    http::{HeaderMap, StatusCode},
    response::Response,
};
use serde::{Deserialize, Serialize};
use time::OffsetDateTime;
use utoipa::{IntoParams, ToSchema};
use uuid::Uuid;

use super::{ApiErrorBody, DriveItem, items::DriveCrumb, soon};
use crate::{
    AppState,
    auth::{ApiError, Authenticated},
};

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
    State(_state): State<AppState>,
    _session: Authenticated,
    Query(_query): Query<LinksQuery>,
) -> Result<Json<DriveLinks>, ApiError> {
    Err(soon())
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
    State(_state): State<AppState>,
    _session: Authenticated,
    Path(_id): Path<Uuid>,
    _input: Result<Json<DriveLinkNew>, JsonRejection>,
) -> Result<Json<DriveLink>, ApiError> {
    Err(soon())
}

/// Закрыть ссылку: дальше по ней ничего не открыть.
#[utoipa::path(delete, path = "/api/v1/drive/links/{id}", tag = "drive", operation_id = "drive_link_remove",
    params(("id" = Uuid, Path, description = "ID ссылки")),
    responses(
        (status = 204, description = "Закрыта"),
        (status = 404, description = "Нет такой ссылки или чужая", body = ApiErrorBody),
    ))]
pub async fn remove(
    State(_state): State<AppState>,
    _session: Authenticated,
    Path(_id): Path<Uuid>,
) -> Result<StatusCode, ApiError> {
    Err(soon())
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
    /// Приложить к адресам файлов (`?pass=`); пусто — ссылка без пароля.
    pub pass: String,
    #[serde(with = "time::serde::rfc3339::option")]
    pub expires_at: Option<OffsetDateTime>,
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
    State(_state): State<AppState>,
    Path(_token): Path<String>,
    _input: Option<Json<DriveOpen>>,
) -> Result<Json<DriveShared>, ApiError> {
    Err(soon())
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
    State(_state): State<AppState>,
    Path((_token, _id)): Path<(String, String)>,
    Query(_query): Query<SharedQuery>,
    _headers: HeaderMap,
) -> Result<Response, ApiError> {
    Err(soon())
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
    State(_state): State<AppState>,
    Path((_token, _id)): Path<(String, String)>,
    Query(_query): Query<SharedQuery>,
    _headers: HeaderMap,
) -> Result<Response, ApiError> {
    Err(soon())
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
    State(_state): State<AppState>,
    Path((_token, _id)): Path<(String, String)>,
    Query(_query): Query<SharedQuery>,
    _headers: HeaderMap,
) -> Result<Response, ApiError> {
    Err(soon())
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
    State(_state): State<AppState>,
    Path(_token): Path<String>,
    Query(_query): Query<SharedArchiveQuery>,
) -> Result<Response, ApiError> {
    Err(soon())
}
