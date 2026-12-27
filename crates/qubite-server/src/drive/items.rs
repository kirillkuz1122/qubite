//! Папки и файлы «Диска»: список, поиск, имена, переезды, корзина и место.

use axum::{
    Json,
    extract::{Path, Query, State, rejection::JsonRejection},
    http::StatusCode,
};
use qubite_objects::Sha256;
use serde::{Deserialize, Serialize};
use sqlx::PgConnection;
use time::OffsetDateTime;
use utoipa::{IntoParams, ToSchema};
use uuid::Uuid;

use super::{ApiErrorBody, DriveItem, soon};
use crate::{
    AppState,
    auth::{ApiError, Authenticated},
};

/// Строк в одном ответе списка.
pub const PAGE: i64 = 500;

/// Папка в пути.
#[derive(Debug, Clone, Serialize, ToSchema, sqlx::FromRow)]
pub struct DriveCrumb {
    pub id: Uuid,
    pub name: String,
}

#[derive(Debug, Serialize, ToSchema)]
pub struct DriveList {
    /// От корня до открытой папки, она последняя. У корня, поиска и общих списков — пусто.
    pub path: Vec<DriveCrumb>,
    pub items: Vec<DriveItem>,
    /// Есть продолжение: столько строк пропустить (`skip`) в следующем запросе.
    pub next: Option<i64>,
}

#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, ToSchema)]
#[serde(rename_all = "snake_case")]
pub enum DriveView {
    /// Одна папка (`parent`; нет — корень).
    #[default]
    Folder,
    /// Недавно положенные файлы.
    Recent,
    Starred,
    /// То, на что есть действующая ссылка.
    Shared,
    /// Корзина: только то, что удаляли руками; содержимое удалённых папок не показывается.
    Trash,
}

#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, ToSchema)]
#[serde(rename_all = "snake_case")]
pub enum DriveSort {
    /// Папки сверху, дальше по имени без учёта регистра; числа — по величине.
    #[default]
    Name,
    /// Новые сверху.
    Modified,
    /// Большие сверху.
    Size,
}

#[derive(Debug, Default, Deserialize, IntoParams)]
#[into_params(parameter_in = Query)]
pub struct ListQuery {
    #[serde(default)]
    pub view: DriveView,
    /// Папка; нет — корень.
    pub parent: Option<Uuid>,
    /// Часть имени: ищет по всему Диску, `view` и `parent` не важны.
    pub q: Option<String>,
    #[serde(default)]
    pub sort: DriveSort,
    #[serde(default)]
    pub skip: i64,
}

/// Содержимое папки, корзина, недавнее или найденное.
#[utoipa::path(get, path = "/api/v1/drive/items", tag = "drive", operation_id = "drive_list", params(ListQuery),
    responses(
        (status = 200, description = "Не больше 500 строк", body = DriveList),
        (status = 404, description = "Нет такой папки", body = ApiErrorBody),
    ))]
pub async fn list(
    State(_state): State<AppState>,
    _session: Authenticated,
    Query(_query): Query<ListQuery>,
) -> Result<Json<DriveList>, ApiError> {
    Err(soon())
}

/// Один файл или папка и путь к ним.
#[derive(Debug, Serialize, ToSchema)]
pub struct DriveOne {
    pub item: DriveItem,
    /// Папки от корня; сам файл сюда не входит.
    pub path: Vec<DriveCrumb>,
}

#[utoipa::path(get, path = "/api/v1/drive/items/{id}", tag = "drive", operation_id = "drive_get",
    params(("id" = Uuid, Path, description = "ID файла или папки")),
    responses(
        (status = 200, description = "Файл или папка", body = DriveOne),
        (status = 404, description = "Нет такого или чужой", body = ApiErrorBody),
    ))]
pub async fn get(
    State(_state): State<AppState>,
    _session: Authenticated,
    Path(_id): Path<Uuid>,
) -> Result<Json<DriveOne>, ApiError> {
    Err(soon())
}

#[derive(Debug, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct DriveFolderNew {
    /// Где создать; нет — в корне.
    pub parent_id: Option<Uuid>,
    pub name: String,
}

#[utoipa::path(post, path = "/api/v1/drive/folders", tag = "drive", operation_id = "drive_folder_create", request_body = DriveFolderNew,
    responses(
        (status = 200, description = "Новая папка", body = DriveItem),
        (status = 400, description = "Плохое имя", body = ApiErrorBody),
        (status = 404, description = "Нет папки, в которой создавать", body = ApiErrorBody),
        (status = 409, description = "`exists`: такое имя здесь уже есть", body = ApiErrorBody),
    ))]
pub async fn create_folder(
    State(_state): State<AppState>,
    _session: Authenticated,
    _input: Result<Json<DriveFolderNew>, JsonRejection>,
) -> Result<Json<DriveItem>, ApiError> {
    Err(soon())
}

/// Чего нет в запросе — не меняется.
#[derive(Debug, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct DriveChange {
    pub name: Option<String>,
    pub starred: Option<bool>,
}

#[utoipa::path(patch, path = "/api/v1/drive/items/{id}", tag = "drive", operation_id = "drive_change", request_body = DriveChange,
    params(("id" = Uuid, Path, description = "ID файла или папки")),
    responses(
        (status = 200, description = "Как стало", body = DriveItem),
        (status = 400, description = "Плохое имя", body = ApiErrorBody),
        (status = 404, description = "Нет такого или чужой", body = ApiErrorBody),
        (status = 409, description = "`exists`: такое имя здесь уже есть", body = ApiErrorBody),
    ))]
pub async fn change(
    State(_state): State<AppState>,
    _session: Authenticated,
    Path(_id): Path<Uuid>,
    _input: Result<Json<DriveChange>, JsonRejection>,
) -> Result<Json<DriveItem>, ApiError> {
    Err(soon())
}

/// Сразу несколько файлов и папок, от 1 до 1000.
#[derive(Debug, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct DriveIds {
    pub ids: Vec<Uuid>,
}

#[derive(Debug, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct DriveMove {
    pub ids: Vec<Uuid>,
    /// Куда; нет — в корень.
    pub parent_id: Option<Uuid>,
}

/// Переложить. Тёзка на новом месте — «имя (2)». Всё или ничего.
#[utoipa::path(post, path = "/api/v1/drive/move", tag = "drive", operation_id = "drive_move", request_body = DriveMove,
    responses(
        (status = 204, description = "Переложено"),
        (status = 400, description = "Папку нельзя положить в неё саму", body = ApiErrorBody),
        (status = 404, description = "Чего-то из списка нет или оно чужое", body = ApiErrorBody),
    ))]
pub async fn move_to(
    State(_state): State<AppState>,
    _session: Authenticated,
    _input: Result<Json<DriveMove>, JsonRejection>,
) -> Result<StatusCode, ApiError> {
    Err(soon())
}

/// В корзину: папка — вместе с содержимым. Ссылки на удалённое сразу перестают работать.
#[utoipa::path(post, path = "/api/v1/drive/trash", tag = "drive", operation_id = "drive_trash", request_body = DriveIds,
    responses(
        (status = 204, description = "В корзине на 30 дней"),
        (status = 404, description = "Чего-то из списка нет или оно чужое", body = ApiErrorBody),
    ))]
pub async fn trash(
    State(_state): State<AppState>,
    _session: Authenticated,
    _input: Result<Json<DriveIds>, JsonRejection>,
) -> Result<StatusCode, ApiError> {
    Err(soon())
}

/// Вернуть из корзины на прежнее место; папки там уже нет — в корень. Тёзка — «имя (2)».
#[utoipa::path(post, path = "/api/v1/drive/restore", tag = "drive", operation_id = "drive_restore", request_body = DriveIds,
    responses(
        (status = 204, description = "Вернули"),
        (status = 404, description = "Чего-то из списка нет в корзине", body = ApiErrorBody),
    ))]
pub async fn restore(
    State(_state): State<AppState>,
    _session: Authenticated,
    _input: Result<Json<DriveIds>, JsonRejection>,
) -> Result<StatusCode, ApiError> {
    Err(soon())
}

/// Удалить из корзины насовсем. Живое этим не удалить — 404.
#[utoipa::path(post, path = "/api/v1/drive/delete", tag = "drive", operation_id = "drive_delete", request_body = DriveIds,
    responses(
        (status = 204, description = "Удалено"),
        (status = 404, description = "Чего-то из списка нет в корзине", body = ApiErrorBody),
    ))]
pub async fn delete(
    State(_state): State<AppState>,
    _session: Authenticated,
    _input: Result<Json<DriveIds>, JsonRejection>,
) -> Result<StatusCode, ApiError> {
    Err(soon())
}

/// Очистить корзину.
#[utoipa::path(delete, path = "/api/v1/drive/trash", tag = "drive", operation_id = "drive_trash_empty",
    responses((status = 204, description = "Пусто")))]
pub async fn empty_trash(
    State(_state): State<AppState>,
    _session: Authenticated,
) -> Result<StatusCode, ApiError> {
    Err(soon())
}

/// Сколько занято и сколько осталось, байты.
#[derive(Debug, Serialize, ToSchema)]
pub struct DriveUsage {
    /// Живые файлы; одинаковое содержимое считается один раз.
    pub used: i64,
    /// То, что занимает только корзина: столько освободится, если её очистить.
    pub trash: i64,
    /// Предел Диска.
    pub quota: i64,
    /// Сколько ещё можно положить: меньшее из остатка предела и места на хранилище.
    pub free: i64,
    /// Хранилище отвечает.
    pub online: bool,
    /// Есть свежая вторая копия файлов на другом сервере или диске.
    pub second_copy: bool,
}

#[utoipa::path(get, path = "/api/v1/drive/usage", tag = "drive", operation_id = "drive_usage",
    responses((status = 200, description = "Место", body = DriveUsage)))]
pub async fn usage(
    State(_state): State<AppState>,
    _session: Authenticated,
) -> Result<Json<DriveUsage>, ApiError> {
    Err(soon())
}

// ---------------------------------------------------------------- для соседей по модулю

/// Сколько ещё байт можно принять от этого человека: предел Диска и место на хранилище минус
/// то, что уже обещано незаконченным загрузкам.
pub(super) async fn room(_state: &AppState, _account: Uuid) -> Result<i64, ApiError> {
    Err(soon())
}

/// Новый файл, который кладут на Диск.
pub(super) struct NewFile<'a> {
    pub parent: Option<Uuid>,
    pub name: &'a str,
    pub sha256: Sha256,
    pub size: i64,
    pub mime: &'a str,
    pub modified_at: OffsetDateTime,
}

/// Записать файл в папку. Имя занято — «имя (2).jpg». Содержимое уже есть в `drive_blobs`.
pub(super) async fn add_file(
    _conn: &mut PgConnection,
    _account: Uuid,
    _file: NewFile<'_>,
) -> Result<DriveItem, ApiError> {
    Err(soon())
}

/// Папка по пути вроде `Лето/2026` внутри `parent`; чего нет — создаётся.
pub(super) async fn folder_at(
    _conn: &mut PgConnection,
    _account: Uuid,
    _parent: Option<Uuid>,
    _path: &str,
) -> Result<Option<Uuid>, ApiError> {
    Err(soon())
}

/// Живое `id` — это сама папка `root` или лежит где-то внутри неё.
pub(super) async fn inside(
    _conn: &mut PgConnection,
    _root: Uuid,
    _id: Uuid,
) -> Result<bool, ApiError> {
    Err(soon())
}

/// Живое содержимое папки: папки сверху, дальше по имени.
pub(super) async fn children(
    _conn: &mut PgConnection,
    _folder: Uuid,
    _skip: i64,
) -> Result<Vec<DriveItem>, ApiError> {
    Err(soon())
}

/// Папки от `root` (он первый; нет — от корня Диска) до `folder` включительно.
pub(super) async fn path_of(
    _conn: &mut PgConnection,
    _folder: Uuid,
    _root: Option<Uuid>,
) -> Result<Vec<DriveCrumb>, ApiError> {
    Err(soon())
}

/// Раз в час: корзина старше 30 дней, забытые загрузки и содержимое, на которое никто не
/// смотрит больше суток.
pub fn spawn_cleanup(_state: AppState) -> tokio::task::JoinHandle<()> {
    tokio::spawn(async {})
}
