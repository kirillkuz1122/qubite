//! «Фото» (Этап 4, D-1253): лента снимков и видео по дате съёмки и пользовательские альбомы
//! поверх единого слоя хранения Диска (`drive_items` + `drive_blobs`).
//!
//! Строгая изоляция по `owner_id` на каждом запросе. Координаты GPS из `drive_blobs` в
//! ленте и гостевых ссылках `/d/<token>` не отдаются.

use axum::{
    Json,
    extract::{Path, Query, State, rejection::JsonRejection},
    http::StatusCode,
};
use qubite_policy::{Read, Write};
use serde::{Deserialize, Serialize};
use sqlx::{Connection, PgConnection};
use time::OffsetDateTime;
use utoipa::{IntoParams, ToSchema};
use uuid::Uuid;

use super::{ApiErrorBody, DriveItem, ITEM, MODULE, connection, db_error, invalid};
use crate::{
    AppState,
    auth::{ApiError, Authenticated},
    modules::authorize,
};

/// Сколько снимков отдавать за один запрос по умолчанию и максимум.
const DEFAULT_LIMIT: i64 = 120;
const MAX_LIMIT: i64 = 500;
const MAX_ALBUM_TITLE: usize = 120;
const MAX_BATCH: usize = 500;

/// Признак скриншота: явный флаг `photo_meta`, имя файла или папка `Screenshots`/`Снимки экрана`.
const SCREENSHOT_EXPR: &str = "(coalesce(pm.is_screenshot, false) \
    OR i.name ~* '(^|[ _.-])(screenshot|screen[ _-]?shot|скрин|снимок[ _-]?экрана)' \
    OR EXISTS (SELECT 1 FROM drive_items p WHERE p.id = i.parent_id AND p.owner_id = i.owner_id \
        AND p.name ~* '^(screenshots?|снимки экрана|скриншоты)$'))";

fn album_missing() -> ApiError {
    ApiError::new(StatusCode::NOT_FOUND, "not_found", "Такого альбома нет")
}

fn photo_missing() -> ApiError {
    ApiError::new(StatusCode::NOT_FOUND, "not_found", "Такого фото нет")
}

fn clean_title(raw: &str) -> Result<String, ApiError> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err(invalid("Название альбома не может быть пустым"));
    }
    if trimmed.chars().count() > MAX_ALBUM_TITLE {
        return Err(invalid("Название альбома слишком длинное (до 120 знаков)"));
    }
    if trimmed.chars().any(char::is_control) {
        return Err(invalid(
            "В названии альбома не должно быть управляющих знаков",
        ));
    }
    Ok(trimmed.to_owned())
}

/// Быстрый фильтр ленты «Фото».
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, ToSchema)]
#[serde(rename_all = "snake_case")]
pub enum PhotoFilter {
    #[default]
    All,
    Camera,
    Screenshots,
    Videos,
    Starred,
}

impl PhotoFilter {
    fn as_str(self) -> &'static str {
        match self {
            Self::All => "all",
            Self::Camera => "camera",
            Self::Screenshots => "screenshots",
            Self::Videos => "videos",
            Self::Starred => "starred",
        }
    }
}

#[derive(Debug, Default, Deserialize, IntoParams)]
#[into_params(parameter_in = Query)]
pub struct PhotoTimelineQuery {
    #[serde(default)]
    pub filter: PhotoFilter,
    /// Показать снимки конкретного альбома.
    pub album: Option<Uuid>,
    #[serde(default)]
    pub skip: i64,
    /// Сколько снимков вернуть (1–500, по умолчанию 120).
    pub limit: Option<i64>,
}

/// Страница ленты «Фото».
#[derive(Debug, Serialize, ToSchema)]
pub struct PhotoTimeline {
    pub items: Vec<DriveItem>,
    /// Сколько пропустить в следующем запросе (`skip`); нет — конец ленты.
    pub next: Option<i64>,
    /// Сколько всего снимков подходит под фильтр.
    pub total: i64,
}

/// Пользовательский альбом в разделе «Фото».
#[derive(Debug, Clone, Serialize, ToSchema, sqlx::FromRow)]
pub struct PhotoAlbum {
    pub id: Uuid,
    pub title: String,
    pub count: i64,
    /// Снимок на обложке: выбранный вручную или самый свежий в альбоме.
    pub cover_item_id: Option<Uuid>,
    /// Состояние превью обложки: `ready`, `wait` или `none`.
    pub cover_preview: String,
    #[serde(with = "time::serde::rfc3339")]
    pub created_at: OffsetDateTime,
    #[serde(with = "time::serde::rfc3339")]
    pub updated_at: OffsetDateTime,
}

#[derive(Debug, Serialize, ToSchema)]
pub struct PhotoAlbums {
    pub items: Vec<PhotoAlbum>,
}

#[derive(Debug, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct PhotoAlbumNew {
    pub title: String,
    #[serde(default)]
    pub item_ids: Vec<Uuid>,
}

#[derive(Debug, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct PhotoAlbumPatch {
    pub title: Option<String>,
    pub cover_item_id: Option<Uuid>,
}

#[derive(Debug, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct PhotoAlbumIds {
    pub ids: Vec<Uuid>,
}

async fn own_album(conn: &mut PgConnection, owner: Uuid, id: Uuid) -> Result<bool, ApiError> {
    sqlx::query_scalar("SELECT EXISTS (SELECT 1 FROM photo_albums WHERE id = $1 AND owner_id = $2)")
        .bind(id)
        .bind(owner)
        .fetch_one(conn)
        .await
        .map_err(db_error)
}

async fn item_in_album(
    conn: &mut PgConnection,
    owner: Uuid,
    album_id: Uuid,
    item_id: Uuid,
) -> Result<bool, ApiError> {
    sqlx::query_scalar(
        "SELECT EXISTS (SELECT 1 FROM photo_album_items ai \
         JOIN drive_items di ON di.id = ai.item_id \
         WHERE ai.album_id = $1 AND ai.item_id = $2 AND di.owner_id = $3 \
           AND di.kind = 'file' AND di.trashed_at IS NULL \
           AND (di.mime LIKE 'image/%' OR di.mime LIKE 'video/%'))",
    )
    .bind(album_id)
    .bind(item_id)
    .bind(owner)
    .fetch_one(conn)
    .await
    .map_err(db_error)
}

async fn fetch_album(
    conn: &mut PgConnection,
    owner: Uuid,
    id: Uuid,
) -> Result<Option<PhotoAlbum>, ApiError> {
    sqlx::query_as(
        "SELECT a.id, a.title, \
            (SELECT count(*)::bigint FROM photo_album_items ai \
             JOIN drive_items di ON di.id = ai.item_id \
             WHERE ai.album_id = a.id AND di.owner_id = a.owner_id \
               AND di.kind = 'file' AND di.trashed_at IS NULL \
               AND (di.mime LIKE 'image/%' OR di.mime LIKE 'video/%')) AS count, \
            cov.id AS cover_item_id, \
            CASE WHEN cov.small THEN 'ready' WHEN cov.look IN ('wait', 'work') THEN 'wait' \
                 ELSE 'none' END AS cover_preview, \
            a.created_at, a.updated_at \
         FROM photo_albums a \
         LEFT JOIN LATERAL ( \
             SELECT di.id, b.small, b.look \
             FROM photo_album_items ai \
             JOIN drive_items di ON di.id = ai.item_id \
             LEFT JOIN drive_blobs b ON b.sha256 = di.sha256 \
             WHERE ai.album_id = a.id \
               AND di.owner_id = a.owner_id AND di.kind = 'file' AND di.trashed_at IS NULL \
               AND (di.mime LIKE 'image/%' OR di.mime LIKE 'video/%') \
             ORDER BY (di.id = a.cover_item_id) IS TRUE DESC, \
                      coalesce(b.taken_at, di.modified_at) DESC, di.id DESC \
             LIMIT 1 \
         ) cov ON true \
         WHERE a.id = $1 AND a.owner_id = $2",
    )
    .bind(id)
    .bind(owner)
    .fetch_optional(conn)
    .await
    .map_err(db_error)
}

/// Общая лента фото и видео по дате съёмки (новые сверху).
#[utoipa::path(get, path = "/api/v1/photos/timeline", tag = "photos", operation_id = "photos_timeline",
    params(PhotoTimelineQuery),
    responses(
        (status = 200, description = "Лента снимков и видео", body = PhotoTimeline),
        (status = 404, description = "Альбом не найден", body = ApiErrorBody),
    ))]
pub async fn timeline(
    State(state): State<AppState>,
    session: Authenticated,
    Query(query): Query<PhotoTimelineQuery>,
) -> Result<Json<PhotoTimeline>, ApiError> {
    authorize::<Read>(&state, &session, MODULE).await?;
    let owner = session.0.account_id;
    let skip = query.skip.max(0);
    let limit = query.limit.unwrap_or(DEFAULT_LIMIT).clamp(1, MAX_LIMIT);
    let mut conn = connection(&state).await?;

    if let Some(album_id) = query.album
        && !own_album(&mut conn, owner, album_id).await?
    {
        return Err(album_missing());
    }

    let where_clause = format!(
        "WHERE i.owner_id = $1 \
           AND i.kind = 'file' \
           AND i.trashed_at IS NULL \
           AND (i.mime LIKE 'image/%' OR i.mime LIKE 'video/%') \
           AND ($2::uuid IS NULL OR EXISTS ( \
               SELECT 1 FROM photo_album_items ai \
               WHERE ai.album_id = $2 AND ai.item_id = i.id)) \
           AND ( \
               $3 = 'all' \
               OR ($3 = 'videos' AND i.mime LIKE 'video/%') \
               OR ($3 = 'starred' AND i.starred) \
               OR ($3 = 'screenshots' AND i.mime LIKE 'image/%' AND {SCREENSHOT_EXPR}) \
               OR ($3 = 'camera' AND NOT (i.mime LIKE 'image/%' AND {SCREENSHOT_EXPR})) \
           )"
    );

    let from_clause = "FROM drive_items i \
         LEFT JOIN drive_blobs b ON b.sha256 = i.sha256 \
         LEFT JOIN photo_meta pm ON pm.item_id = i.id AND pm.owner_id = i.owner_id";

    let count_sql = format!("SELECT count(*)::bigint {from_clause} {where_clause}");
    let total: i64 = sqlx::query_scalar(sqlx::AssertSqlSafe(count_sql))
        .bind(owner)
        .bind(query.album)
        .bind(query.filter.as_str())
        .fetch_one(&mut *conn)
        .await
        .map_err(db_error)?;

    let list_sql = format!(
        "SELECT {ITEM} {from_clause} {where_clause} \
         ORDER BY coalesce(b.taken_at, i.modified_at) DESC, i.id DESC \
         LIMIT $4 OFFSET $5"
    );
    let mut items: Vec<DriveItem> = sqlx::query_as(sqlx::AssertSqlSafe(list_sql))
        .bind(owner)
        .bind(query.album)
        .bind(query.filter.as_str())
        .bind(limit.saturating_add(1))
        .bind(skip)
        .fetch_all(&mut *conn)
        .await
        .map_err(db_error)?;

    let next = if items.len() as i64 > limit {
        items.truncate(limit as usize);
        Some(skip.saturating_add(limit))
    } else {
        None
    };

    Ok(Json(PhotoTimeline { items, next, total }))
}

/// Пользовательские альбомы (свежие сверху).
#[utoipa::path(get, path = "/api/v1/photos/albums", tag = "photos", operation_id = "photos_albums_list",
    responses((status = 200, description = "Список альбомов", body = PhotoAlbums)))]
pub async fn albums_list(
    State(state): State<AppState>,
    session: Authenticated,
) -> Result<Json<PhotoAlbums>, ApiError> {
    authorize::<Read>(&state, &session, MODULE).await?;
    let mut conn = connection(&state).await?;
    let items: Vec<PhotoAlbum> = sqlx::query_as(
        "SELECT a.id, a.title, \
            (SELECT count(*)::bigint FROM photo_album_items ai \
             JOIN drive_items di ON di.id = ai.item_id \
             WHERE ai.album_id = a.id AND di.owner_id = a.owner_id \
               AND di.kind = 'file' AND di.trashed_at IS NULL \
               AND (di.mime LIKE 'image/%' OR di.mime LIKE 'video/%')) AS count, \
            cov.id AS cover_item_id, \
            CASE WHEN cov.small THEN 'ready' WHEN cov.look IN ('wait', 'work') THEN 'wait' \
                 ELSE 'none' END AS cover_preview, \
            a.created_at, a.updated_at \
         FROM photo_albums a \
         LEFT JOIN LATERAL ( \
             SELECT di.id, b.small, b.look \
             FROM photo_album_items ai \
             JOIN drive_items di ON di.id = ai.item_id \
             LEFT JOIN drive_blobs b ON b.sha256 = di.sha256 \
             WHERE ai.album_id = a.id \
               AND di.owner_id = a.owner_id AND di.kind = 'file' AND di.trashed_at IS NULL \
               AND (di.mime LIKE 'image/%' OR di.mime LIKE 'video/%') \
             ORDER BY (di.id = a.cover_item_id) IS TRUE DESC, \
                      coalesce(b.taken_at, di.modified_at) DESC, di.id DESC \
             LIMIT 1 \
         ) cov ON true \
         WHERE a.owner_id = $1 \
         ORDER BY a.updated_at DESC, a.id DESC",
    )
    .bind(session.0.account_id)
    .fetch_all(&mut *conn)
    .await
    .map_err(db_error)?;
    Ok(Json(PhotoAlbums { items }))
}

/// Создать пользовательский альбом (и сразу положить в него выбранные фото).
#[utoipa::path(post, path = "/api/v1/photos/albums", tag = "photos", operation_id = "photos_album_create",
    request_body = PhotoAlbumNew,
    responses(
        (status = 201, description = "Альбом создан", body = PhotoAlbum),
        (status = 400, description = "Неверное название", body = ApiErrorBody),
    ))]
pub async fn album_create(
    State(state): State<AppState>,
    session: Authenticated,
    body: Result<Json<PhotoAlbumNew>, JsonRejection>,
) -> Result<(StatusCode, Json<PhotoAlbum>), ApiError> {
    authorize::<Write>(&state, &session, MODULE).await?;
    let Json(body) = body.map_err(|_| invalid("Неверный запрос"))?;
    let title = clean_title(&body.title)?;
    if body.item_ids.len() > MAX_BATCH {
        return Err(invalid("Слишком много файлов за один раз"));
    }
    let owner = session.0.account_id;
    let id = Uuid::now_v7();
    let mut conn = connection(&state).await?;
    let mut tx = conn.begin().await.map_err(db_error)?;

    sqlx::query("INSERT INTO photo_albums (id, owner_id, title) VALUES ($1, $2, $3)")
        .bind(id)
        .bind(owner)
        .bind(&title)
        .execute(&mut *tx)
        .await
        .map_err(db_error)?;

    if !body.item_ids.is_empty() {
        sqlx::query(
            "INSERT INTO photo_album_items (album_id, item_id) \
             SELECT $1, i.id FROM drive_items i \
             WHERE i.owner_id = $2 AND i.id = ANY($3) \
               AND i.kind = 'file' AND i.trashed_at IS NULL \
               AND (i.mime LIKE 'image/%' OR i.mime LIKE 'video/%') \
             ON CONFLICT DO NOTHING",
        )
        .bind(id)
        .bind(owner)
        .bind(&body.item_ids)
        .execute(&mut *tx)
        .await
        .map_err(db_error)?;
    }

    let album = fetch_album(&mut tx, owner, id)
        .await?
        .ok_or_else(album_missing)?;
    tx.commit().await.map_err(db_error)?;
    Ok((StatusCode::CREATED, Json(album)))
}

/// Переименовать альбом или сменить его обложку.
#[utoipa::path(patch, path = "/api/v1/photos/albums/{id}", tag = "photos", operation_id = "photos_album_patch",
    params(("id" = Uuid, Path, description = "ID альбома")),
    request_body = PhotoAlbumPatch,
    responses(
        (status = 200, description = "Альбом обновлён", body = PhotoAlbum),
        (status = 400, description = "Неверные данные", body = ApiErrorBody),
        (status = 404, description = "Альбом или обложка не найдены", body = ApiErrorBody),
    ))]
pub async fn album_patch(
    State(state): State<AppState>,
    session: Authenticated,
    Path(id): Path<Uuid>,
    body: Result<Json<PhotoAlbumPatch>, JsonRejection>,
) -> Result<Json<PhotoAlbum>, ApiError> {
    authorize::<Write>(&state, &session, MODULE).await?;
    let Json(body) = body.map_err(|_| invalid("Неверный запрос"))?;
    let title = body.title.as_deref().map(clean_title).transpose()?;
    if title.is_none() && body.cover_item_id.is_none() {
        return Err(invalid("Укажите новое название или обложку"));
    }
    let owner = session.0.account_id;
    let mut conn = connection(&state).await?;
    let mut tx = conn.begin().await.map_err(db_error)?;

    if !own_album(&mut tx, owner, id).await? {
        return Err(album_missing());
    }
    if let Some(cover_id) = body.cover_item_id
        && !item_in_album(&mut tx, owner, id, cover_id).await?
    {
        return Err(photo_missing());
    }

    sqlx::query(
        "UPDATE photo_albums \
         SET title = coalesce($3, title), \
             cover_item_id = coalesce($4, cover_item_id), \
             updated_at = now() \
         WHERE id = $1 AND owner_id = $2",
    )
    .bind(id)
    .bind(owner)
    .bind(title.as_deref())
    .bind(body.cover_item_id)
    .execute(&mut *tx)
    .await
    .map_err(db_error)?;

    let album = fetch_album(&mut tx, owner, id)
        .await?
        .ok_or_else(album_missing)?;
    tx.commit().await.map_err(db_error)?;
    Ok(Json(album))
}

/// Удалить альбом (сами файлы на Диске остаются нетронутыми).
#[utoipa::path(delete, path = "/api/v1/photos/albums/{id}", tag = "photos", operation_id = "photos_album_delete",
    params(("id" = Uuid, Path, description = "ID альбома")),
    responses(
        (status = 204, description = "Альбом удалён"),
        (status = 404, description = "Альбом не найден", body = ApiErrorBody),
    ))]
pub async fn album_delete(
    State(state): State<AppState>,
    session: Authenticated,
    Path(id): Path<Uuid>,
) -> Result<StatusCode, ApiError> {
    authorize::<Write>(&state, &session, MODULE).await?;
    let mut conn = connection(&state).await?;
    let deleted = sqlx::query("DELETE FROM photo_albums WHERE id = $1 AND owner_id = $2")
        .bind(id)
        .bind(session.0.account_id)
        .execute(&mut *conn)
        .await
        .map_err(db_error)?;
    if deleted.rows_affected() == 0 {
        return Err(album_missing());
    }
    Ok(StatusCode::NO_CONTENT)
}

/// Добавить фото или видео в альбом.
#[utoipa::path(post, path = "/api/v1/photos/albums/{id}/items", tag = "photos", operation_id = "photos_album_add",
    params(("id" = Uuid, Path, description = "ID альбома")),
    request_body = PhotoAlbumIds,
    responses(
        (status = 200, description = "Обновлённый альбом", body = PhotoAlbum),
        (status = 400, description = "Неверный список", body = ApiErrorBody),
        (status = 404, description = "Альбом не найден", body = ApiErrorBody),
    ))]
pub async fn album_add(
    State(state): State<AppState>,
    session: Authenticated,
    Path(id): Path<Uuid>,
    body: Result<Json<PhotoAlbumIds>, JsonRejection>,
) -> Result<Json<PhotoAlbum>, ApiError> {
    authorize::<Write>(&state, &session, MODULE).await?;
    let Json(body) = body.map_err(|_| invalid("Неверный запрос"))?;
    if body.ids.len() > MAX_BATCH {
        return Err(invalid("Слишком много файлов за один раз"));
    }
    let owner = session.0.account_id;
    let mut conn = connection(&state).await?;
    let mut tx = conn.begin().await.map_err(db_error)?;

    if !own_album(&mut tx, owner, id).await? {
        return Err(album_missing());
    }
    if !body.ids.is_empty() {
        sqlx::query(
            "INSERT INTO photo_album_items (album_id, item_id) \
             SELECT $1, i.id FROM drive_items i \
             WHERE i.owner_id = $2 AND i.id = ANY($3) \
               AND i.kind = 'file' AND i.trashed_at IS NULL \
               AND (i.mime LIKE 'image/%' OR i.mime LIKE 'video/%') \
             ON CONFLICT DO NOTHING",
        )
        .bind(id)
        .bind(owner)
        .bind(&body.ids)
        .execute(&mut *tx)
        .await
        .map_err(db_error)?;
        sqlx::query("UPDATE photo_albums SET updated_at = now() WHERE id = $1 AND owner_id = $2")
            .bind(id)
            .bind(owner)
            .execute(&mut *tx)
            .await
            .map_err(db_error)?;
    }

    let album = fetch_album(&mut tx, owner, id)
        .await?
        .ok_or_else(album_missing)?;
    tx.commit().await.map_err(db_error)?;
    Ok(Json(album))
}

/// Убрать фото или видео из альбома (файлы на Диске не удаляются).
#[utoipa::path(post, path = "/api/v1/photos/albums/{id}/remove", tag = "photos", operation_id = "photos_album_remove",
    params(("id" = Uuid, Path, description = "ID альбома")),
    request_body = PhotoAlbumIds,
    responses(
        (status = 200, description = "Обновлённый альбом", body = PhotoAlbum),
        (status = 400, description = "Неверный список", body = ApiErrorBody),
        (status = 404, description = "Альбом не найден", body = ApiErrorBody),
    ))]
pub async fn album_remove(
    State(state): State<AppState>,
    session: Authenticated,
    Path(id): Path<Uuid>,
    body: Result<Json<PhotoAlbumIds>, JsonRejection>,
) -> Result<Json<PhotoAlbum>, ApiError> {
    authorize::<Write>(&state, &session, MODULE).await?;
    let Json(body) = body.map_err(|_| invalid("Неверный запрос"))?;
    if body.ids.len() > MAX_BATCH {
        return Err(invalid("Слишком много файлов за один раз"));
    }
    let owner = session.0.account_id;
    let mut conn = connection(&state).await?;
    let mut tx = conn.begin().await.map_err(db_error)?;

    if !own_album(&mut tx, owner, id).await? {
        return Err(album_missing());
    }
    if !body.ids.is_empty() {
        sqlx::query("DELETE FROM photo_album_items WHERE album_id = $1 AND item_id = ANY($2)")
            .bind(id)
            .bind(&body.ids)
            .execute(&mut *tx)
            .await
            .map_err(db_error)?;
        sqlx::query(
            "UPDATE photo_albums \
             SET cover_item_id = CASE WHEN cover_item_id = ANY($3) THEN NULL ELSE cover_item_id END, \
                 updated_at = now() \
             WHERE id = $1 AND owner_id = $2",
        )
        .bind(id)
        .bind(owner)
        .bind(&body.ids)
        .execute(&mut *tx)
        .await
        .map_err(db_error)?;
    }

    let album = fetch_album(&mut tx, owner, id)
        .await?
        .ok_or_else(album_missing)?;
    tx.commit().await.map_err(db_error)?;
    Ok(Json(album))
}
