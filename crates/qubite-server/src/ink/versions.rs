//! История листа: прошлые состояния, не чаще раза в десять минут, до 60 на лист.
//! Вернуть старое — обычная новая запись листа: делает это устройство.

use axum::{
    Json,
    extract::{Path, State},
    http::{HeaderMap, StatusCode, header},
    response::{IntoResponse, Response},
};
use base64::{Engine, engine::general_purpose::STANDARD};
use qubite_policy::Read;
use serde::Serialize;
use sqlx::PgConnection;
use time::OffsetDateTime;
use utoipa::ToSchema;
use uuid::Uuid;

use super::{InkAccess, MODULE, connection, db_error, not_found, reach};
use crate::{
    AppState,
    auth::{ApiError, ApiErrorBody, Authenticated},
    modules::authorize,
};

/// Сколько прошлых состояний хранить у листа.
const KEEP: i64 = 60;

/// Прошлое состояние листа.
#[derive(Debug, Serialize, ToSchema, sqlx::FromRow)]
pub struct InkVersion {
    revision: i64,
    /// Когда лист был таким.
    #[serde(with = "time::serde::rfc3339")]
    saved_at: OffsetDateTime,
    has_preview: bool,
}

#[derive(Debug, Serialize, ToSchema)]
pub struct InkVersions {
    items: Vec<InkVersion>,
}

/// Содержимое прошлого состояния.
#[derive(Debug, Serialize, ToSchema)]
pub struct InkVersionData {
    revision: i64,
    /// Штрихи: сжатый блок QINK, standard base64.
    data: String,
}

/// Перед записью листа: отложить то, каким он был, если рисунок меняется и прошлое
/// состояние отложено давно. Вызывать в той же транзакции.
pub(super) async fn keep(
    conn: &mut PgConnection,
    id: Uuid,
    page: Uuid,
    next: &[u8],
) -> Result<(), ApiError> {
    let kept = sqlx::query(
        "INSERT INTO ink_versions (notebook_id, page_id, revision, data, preview, preview_mime, saved_at) \
         SELECT p.notebook_id, p.page_id, p.revision, p.data, p.preview, p.preview_mime, p.updated_at \
         FROM ink_pages p WHERE p.notebook_id = $1 AND p.page_id = $2 AND p.data <> $3 \
             AND NOT EXISTS (SELECT 1 FROM ink_versions v WHERE v.notebook_id = $1 \
                 AND v.page_id = $2 AND v.kept_at > now() - interval '10 minutes') \
         ON CONFLICT DO NOTHING",
    )
    .bind(id)
    .bind(page)
    .bind(next)
    .execute(&mut *conn)
    .await
    .map_err(db_error)?
    .rows_affected();
    if kept > 0 {
        sqlx::query(
            "DELETE FROM ink_versions WHERE notebook_id = $1 AND page_id = $2 AND revision IN ( \
                 SELECT revision FROM ink_versions WHERE notebook_id = $1 AND page_id = $2 \
                 ORDER BY revision DESC OFFSET $3)",
        )
        .bind(id)
        .bind(page)
        .bind(KEEP)
        .execute(&mut *conn)
        .await
        .map_err(db_error)?;
    }
    Ok(())
}

/// Прошлые состояния листа, свежие сверху.
#[utoipa::path(get, path = "/api/v1/ink/{id}/pages/{page}/versions", tag = "ink", operation_id = "ink_versions",
    params(("id" = Uuid, Path, description = "ID тетради"), ("page" = Uuid, Path, description = "ID страницы")),
    responses(
        (status = 200, description = "До 60", body = InkVersions),
        (status = 404, description = "Нет такой тетради или чужая", body = ApiErrorBody),
    ))]
pub async fn list(
    State(state): State<AppState>,
    session: Authenticated,
    Path((id, page)): Path<(Uuid, Uuid)>,
) -> Result<Json<InkVersions>, ApiError> {
    authorize::<Read>(&state, &session, MODULE).await?;
    let mut conn = connection(&state).await?;
    reach(&mut conn, session.0.account_id, id, InkAccess::View).await?;
    let items = sqlx::query_as(
        "SELECT revision, saved_at, preview IS NOT NULL AS has_preview FROM ink_versions \
         WHERE notebook_id = $1 AND page_id = $2 ORDER BY revision DESC",
    )
    .bind(id)
    .bind(page)
    .fetch_all(&mut *conn)
    .await
    .map_err(db_error)?;
    Ok(Json(InkVersions { items }))
}

/// Забрать прошлое состояние.
#[utoipa::path(get, path = "/api/v1/ink/{id}/pages/{page}/versions/{revision}", tag = "ink", operation_id = "ink_version",
    params(("id" = Uuid, Path, description = "ID тетради"), ("page" = Uuid, Path, description = "ID страницы"),
        ("revision" = i64, Path, description = "Номер состояния")),
    responses(
        (status = 200, description = "Штрихи", body = InkVersionData),
        (status = 404, description = "Нет такого состояния", body = ApiErrorBody),
    ))]
pub async fn get(
    State(state): State<AppState>,
    session: Authenticated,
    Path((id, page, revision)): Path<(Uuid, Uuid, i64)>,
) -> Result<Json<InkVersionData>, ApiError> {
    authorize::<Read>(&state, &session, MODULE).await?;
    let mut conn = connection(&state).await?;
    reach(&mut conn, session.0.account_id, id, InkAccess::View).await?;
    let data: Vec<u8> = sqlx::query_scalar(
        "SELECT data FROM ink_versions WHERE notebook_id = $1 AND page_id = $2 AND revision = $3",
    )
    .bind(id)
    .bind(page)
    .bind(revision)
    .fetch_optional(&mut *conn)
    .await
    .map_err(db_error)?
    .ok_or_else(not_found)?;
    Ok(Json(InkVersionData {
        revision,
        data: STANDARD.encode(data),
    }))
}

/// Картинка прошлого состояния. Она никогда не меняется.
#[utoipa::path(get, path = "/api/v1/ink/{id}/pages/{page}/versions/{revision}/preview", tag = "ink", operation_id = "ink_version_preview",
    params(("id" = Uuid, Path, description = "ID тетради"), ("page" = Uuid, Path, description = "ID страницы"),
        ("revision" = i64, Path, description = "Номер состояния")),
    responses(
        (status = 200, description = "WebP, PNG или JPEG", content_type = "image/webp", body = Vec<u8>),
        (status = 404, description = "Картинки нет", body = ApiErrorBody),
    ))]
pub async fn preview(
    State(state): State<AppState>,
    session: Authenticated,
    Path((id, page, revision)): Path<(Uuid, Uuid, i64)>,
    headers: HeaderMap,
) -> Result<Response, ApiError> {
    authorize::<Read>(&state, &session, MODULE).await?;
    let mut conn = connection(&state).await?;
    reach(&mut conn, session.0.account_id, id, InkAccess::View).await?;
    let tag = format!("\"v{page}-{revision}\"");
    let caching = [
        (header::ETAG, tag.clone()),
        (
            header::CACHE_CONTROL,
            "private, max-age=604800, immutable".to_owned(),
        ),
    ];
    if headers
        .get(header::IF_NONE_MATCH)
        .is_some_and(|value| value.as_bytes() == tag.as_bytes())
    {
        return Ok((StatusCode::NOT_MODIFIED, caching).into_response());
    }
    let (bytes, mime): (Vec<u8>, String) = sqlx::query_as(
        "SELECT preview, preview_mime FROM ink_versions \
         WHERE notebook_id = $1 AND page_id = $2 AND revision = $3 AND preview IS NOT NULL",
    )
    .bind(id)
    .bind(page)
    .bind(revision)
    .fetch_optional(&mut *conn)
    .await
    .map_err(db_error)?
    .ok_or_else(not_found)?;
    Ok((caching, [(header::CONTENT_TYPE, mime)], bytes).into_response())
}
