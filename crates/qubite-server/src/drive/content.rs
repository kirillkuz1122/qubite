//! Отдать файл: целиком, кусками для перемотки видео и продолжения скачивания, картинкой.
//!
//! Чужой HTML не должен выполниться как страница Qubite, поэтому показывать на месте можно
//! только картинки, видео, звук, PDF и простой текст; остальное браузер скачивает.

use axum::{
    extract::{Path, Query, State},
    http::HeaderMap,
    response::Response,
};
use serde::Deserialize;
use utoipa::IntoParams;
use uuid::Uuid;

use super::{ApiErrorBody, DriveItem, soon, store::Part};
use crate::{
    AppState,
    auth::{ApiError, Authenticated},
};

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
    State(_state): State<AppState>,
    _session: Authenticated,
    Path(_id): Path<Uuid>,
    Query(_query): Query<ContentQuery>,
    _headers: HeaderMap,
) -> Result<Response, ApiError> {
    Err(soon())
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
    State(_state): State<AppState>,
    _session: Authenticated,
    Path(_id): Path<Uuid>,
    Query(_query): Query<PictureQuery>,
    _headers: HeaderMap,
) -> Result<Response, ApiError> {
    Err(soon())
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
    State(_state): State<AppState>,
    _session: Authenticated,
    Path(_id): Path<Uuid>,
    _headers: HeaderMap,
) -> Result<Response, ApiError> {
    Err(soon())
}

/// Отдать файл или то, что из него сделано. Права уже проверены: так отдаёт и хозяину, и
/// гостю по ссылке.
pub(super) async fn send(
    _state: &AppState,
    _item: &DriveItem,
    _part: Part,
    _headers: &HeaderMap,
    _download: bool,
) -> Result<Response, ApiError> {
    Err(soon())
}
