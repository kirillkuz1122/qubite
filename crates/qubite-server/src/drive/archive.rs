//! Несколько файлов или папка одним ZIP. Архив пишется прямо в ответ: ни целиком в память, ни
//! на диск он не попадает. Без сжатия — фото и видео уже сжаты.

use axum::{
    extract::{Query, State},
    response::Response,
};
use serde::Deserialize;
use utoipa::IntoParams;
use uuid::Uuid;

use super::{ApiErrorBody, soon};
use crate::{
    AppState,
    auth::{ApiError, Authenticated},
};

#[derive(Debug, Deserialize, IntoParams)]
#[into_params(parameter_in = Query)]
pub struct ArchiveQuery {
    /// ID файлов и папок через запятую.
    pub ids: String,
}

/// Скачать выбранное одним ZIP.
#[utoipa::path(get, path = "/api/v1/drive/archive", tag = "drive", operation_id = "drive_archive", params(ArchiveQuery),
    responses(
        (status = 200, description = "Архив", content_type = "application/zip", body = Vec<u8>),
        (status = 404, description = "Чего-то из списка нет или оно чужое", body = ApiErrorBody),
        (status = 503, description = "`storage_offline`: хранилище не отвечает", body = ApiErrorBody),
    ))]
pub async fn archive(
    State(_state): State<AppState>,
    _session: Authenticated,
    Query(_query): Query<ArchiveQuery>,
) -> Result<Response, ApiError> {
    Err(soon())
}

/// Архив из живых файлов и папок `roots` под именем `name`.zip. Права уже проверены.
pub(super) async fn send_archive(
    _state: &AppState,
    _roots: &[Uuid],
    _name: &str,
) -> Result<Response, ApiError> {
    Err(soon())
}
