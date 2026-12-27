//! Загрузка кусками: обрыв сети, закрытая вкладка и перезапуск сервера её не портят.
//!
//! Начали ([`start`]) → куски подряд ([`chunk`]) → последний байт пришёл, сервер сам проверяет
//! и кладёт файл (`checking` → `done`). После обрыва [`one`] говорит, откуда продолжить.

use axum::{
    Json,
    body::Bytes,
    extract::{Path, Query, State, rejection::JsonRejection},
    http::StatusCode,
};
use serde::{Deserialize, Serialize};
use time::OffsetDateTime;
use utoipa::{IntoParams, ToSchema};
use uuid::Uuid;

use super::{ApiErrorBody, DriveItem, soon};
use crate::{
    AppState,
    auth::{ApiError, Authenticated},
};

#[derive(Debug, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct DriveUploadNew {
    /// Папка; нет — корень.
    pub parent_id: Option<Uuid>,
    /// Путь внутри неё, если загружают папку: `Лето/2026`. Чего нет — создастся.
    pub folder: Option<String>,
    pub name: String,
    /// Размер в байтах, 0 тоже можно.
    pub size: i64,
    /// Дата самого файла.
    #[serde(default, with = "time::serde::rfc3339::option")]
    pub modified_at: Option<OffsetDateTime>,
    /// Хеш содержимого (hex), если устройство его посчитало: такой файл уже есть — байты не
    /// нужны, а после загрузки сервер сверит.
    pub sha256: Option<String>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, ToSchema)]
#[serde(rename_all = "snake_case")]
pub enum DriveUploadState {
    /// Ждёт кусок с места `offset`.
    Uploading,
    /// Все байты пришли, файл проверяется и кладётся на место; спросить ещё раз через секунду.
    Checking,
    /// Файл лежит на Диске: он в `item`.
    Done,
    /// Не вышло, почему — в `message`. Начать заново.
    Failed,
}

/// Загрузка: этот же ответ на начало, кусок и вопрос «как дела».
#[derive(Debug, Serialize, ToSchema)]
pub struct DriveUpload {
    pub id: Uuid,
    pub parent_id: Option<Uuid>,
    pub name: String,
    pub size: i64,
    /// Столько байт уже у сервера: следующий кусок — отсюда.
    pub offset: i64,
    pub state: DriveUploadState,
    pub message: Option<String>,
    pub item: Option<DriveItem>,
    #[serde(with = "time::serde::rfc3339")]
    pub created_at: OffsetDateTime,
}

/// Незаконченные загрузки: сайт предлагает их продолжить.
#[derive(Debug, Serialize, ToSchema)]
pub struct DriveUploads {
    pub items: Vec<DriveUpload>,
}

#[utoipa::path(get, path = "/api/v1/drive/uploads", tag = "drive", operation_id = "drive_uploads",
    responses((status = 200, description = "Незаконченные, старые сверху", body = DriveUploads)))]
pub async fn list(
    State(_state): State<AppState>,
    _session: Authenticated,
) -> Result<Json<DriveUploads>, ApiError> {
    Err(soon())
}

/// Начать загрузку.
#[utoipa::path(post, path = "/api/v1/drive/uploads", tag = "drive", operation_id = "drive_upload_start", request_body = DriveUploadNew,
    responses(
        (status = 200, description = "`uploading` — слать куски; `done` — такой файл уже был", body = DriveUpload),
        (status = 400, description = "Плохое имя, размер или хеш", body = ApiErrorBody),
        (status = 404, description = "Нет такой папки", body = ApiErrorBody),
        (status = 503, description = "`storage_offline`: хранилище не отвечает", body = ApiErrorBody),
        (status = 507, description = "`no_space`: не хватает места", body = ApiErrorBody),
    ))]
pub async fn start(
    State(_state): State<AppState>,
    _session: Authenticated,
    _input: Result<Json<DriveUploadNew>, JsonRejection>,
) -> Result<Json<DriveUpload>, ApiError> {
    Err(soon())
}

#[utoipa::path(get, path = "/api/v1/drive/uploads/{id}", tag = "drive", operation_id = "drive_upload",
    params(("id" = Uuid, Path, description = "ID загрузки")),
    responses(
        (status = 200, description = "Как дела", body = DriveUpload),
        (status = 404, description = "Нет такой загрузки", body = ApiErrorBody),
    ))]
pub async fn one(
    State(_state): State<AppState>,
    _session: Authenticated,
    Path(_id): Path<Uuid>,
) -> Result<Json<DriveUpload>, ApiError> {
    Err(soon())
}

#[derive(Debug, Deserialize, IntoParams)]
#[into_params(parameter_in = Query)]
pub struct ChunkQuery {
    /// С какого байта файла этот кусок.
    pub offset: i64,
}

/// Кусок до 16 МБ. Повторить тот же кусок безопасно.
#[utoipa::path(put, path = "/api/v1/drive/uploads/{id}", tag = "drive", operation_id = "drive_upload_chunk",
    params(("id" = Uuid, Path, description = "ID загрузки"), ChunkQuery),
    request_body(content = Vec<u8>, content_type = "application/octet-stream"),
    responses(
        (status = 200, description = "Принят; `offset` — откуда следующий", body = DriveUpload),
        (status = 400, description = "Байтов больше, чем обещали", body = ApiErrorBody),
        (status = 404, description = "Нет такой загрузки", body = ApiErrorBody),
        (status = 409, description = "`gap`: кусок не с того места — спросить `offset` и продолжить", body = ApiErrorBody),
        (status = 429, description = "`busy`: сейчас пишется слишком много кусков — повторить через секунду", body = ApiErrorBody),
        (status = 503, description = "`storage_offline`: хранилище не отвечает", body = ApiErrorBody),
        (status = 507, description = "`no_space`: место кончилось", body = ApiErrorBody),
    ))]
pub async fn chunk(
    State(_state): State<AppState>,
    _session: Authenticated,
    Path(_id): Path<Uuid>,
    Query(_query): Query<ChunkQuery>,
    _body: Bytes,
) -> Result<Json<DriveUpload>, ApiError> {
    Err(soon())
}

/// Бросить загрузку.
#[utoipa::path(delete, path = "/api/v1/drive/uploads/{id}", tag = "drive", operation_id = "drive_upload_cancel",
    params(("id" = Uuid, Path, description = "ID загрузки")),
    responses(
        (status = 204, description = "Забыта"),
        (status = 404, description = "Нет такой загрузки", body = ApiErrorBody),
    ))]
pub async fn cancel(
    State(_state): State<AppState>,
    _session: Authenticated,
    Path(_id): Path<Uuid>,
) -> Result<StatusCode, ApiError> {
    Err(soon())
}

/// Загрузки, которые проверялись, когда сервер остановили, довести до конца.
pub fn spawn_unfinished(_state: AppState) -> tokio::task::JoinHandle<()> {
    tokio::spawn(async {})
}
