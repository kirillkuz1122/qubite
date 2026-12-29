//! Общий порядок списков между устройствами (`GET/PUT /api/v1/shelf/{section}`).
//!
//! Своя раскладка раздела: порядок карточек и папок (`order`), закреплённые (`pinned`) и
//! пустые папки (`folders`). Побеждает последнее изменение (`updated_at`).

use std::collections::HashSet;

use axum::{
    Json,
    extract::{Path, State, rejection::JsonRejection},
    http::StatusCode,
};
use qubite_policy::{Read, Write};
use serde::{Deserialize, Serialize};
use sqlx::{Postgres, pool::PoolConnection};
use time::{Duration, OffsetDateTime};
use utoipa::ToSchema;

use crate::{
    AppState,
    auth::{ApiError, ApiErrorBody, Authenticated},
    modules::authorize,
};

const MAX_ORDER: usize = 2_000;
const MAX_PINNED: usize = 200;
const MAX_FOLDERS: usize = 500;
const MAX_ITEM_CHARS: usize = 200;
/// Не позволяем сбитым часам устройства навечно «заморозить» порядок датой из будущего.
const MAX_FUTURE_SKEW: Duration = Duration::minutes(5);

/// Модуль Policy Gate для каждого раздела.
fn module_of_section(section: &str) -> Result<&'static str, ApiError> {
    match section {
        "ink" => Ok(crate::ink::MODULE),
        "drive" => Ok(crate::drive::MODULE),
        "docs" => Ok(qubite_planner::folder::DOCS_MODULE),
        "planner" => Ok(qubite_planner::MODULE),
        "inbox" => Ok(qubite_inbox::MODULE),
        _ => Err(ApiError::new(
            StatusCode::BAD_REQUEST,
            "invalid",
            "Неизвестный раздел: нужен ink, drive, docs, planner или inbox",
        )),
    }
}

fn db_error(error: sqlx::Error) -> ApiError {
    tracing::error!(%error, "Порядок списка: база недоступна");
    ApiError::internal()
}

async fn conn(state: &AppState) -> Result<PoolConnection<Postgres>, ApiError> {
    state.db.pool().acquire().await.map_err(db_error)
}

fn clean_list(items: Vec<String>, max: usize, what: &str) -> Result<Vec<String>, ApiError> {
    if items.len() > max {
        return Err(ApiError::new(
            StatusCode::BAD_REQUEST,
            "invalid",
            format!("{what}: не больше {max} элементов"),
        ));
    }
    let mut seen = HashSet::with_capacity(items.len());
    let mut out = Vec::with_capacity(items.len());
    for raw in items {
        let item = raw.replace('\0', "").trim().to_owned();
        if item.is_empty() {
            continue;
        }
        if item.chars().count() > MAX_ITEM_CHARS {
            return Err(ApiError::new(
                StatusCode::BAD_REQUEST,
                "invalid",
                format!("{what}: элемент длиннее {MAX_ITEM_CHARS} знаков"),
            ));
        }
        if seen.insert(item.clone()) {
            out.push(item);
        }
    }
    Ok(out)
}

/// Состояние своего порядка раздела.
#[derive(Debug, Clone, Serialize, Deserialize, ToSchema, PartialEq, Eq)]
pub struct ShelfLayout {
    /// Свой порядок ID карточек и папок (`f:Имя`).
    pub order: Vec<String>,
    /// Закреплённые элементы — всегда впереди.
    pub pinned: Vec<String>,
    /// Пустые папки, чтобы не пропадали на другом устройстве.
    pub folders: Vec<String>,
    #[serde(with = "time::serde::rfc3339")]
    pub updated_at: OffsetDateTime,
}

impl Default for ShelfLayout {
    fn default() -> Self {
        Self {
            order: Vec::new(),
            pinned: Vec::new(),
            folders: Vec::new(),
            updated_at: OffsetDateTime::UNIX_EPOCH,
        }
    }
}

/// Сохранить свой порядок раздела; `updated_at` необязателен (по умолчанию сейчас).
#[derive(Debug, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct ShelfLayoutWrite {
    #[serde(default)]
    pub order: Vec<String>,
    #[serde(default)]
    pub pinned: Vec<String>,
    #[serde(default)]
    pub folders: Vec<String>,
    #[serde(default, with = "time::serde::rfc3339::option")]
    pub updated_at: Option<OffsetDateTime>,
}

type LayoutRow = (
    serde_json::Value,
    serde_json::Value,
    serde_json::Value,
    OffsetDateTime,
);

fn decode_row(row: LayoutRow) -> ShelfLayout {
    let parse = |value: serde_json::Value| -> Vec<String> {
        serde_json::from_value(value).unwrap_or_default()
    };
    ShelfLayout {
        order: parse(row.0),
        pinned: parse(row.1),
        folders: parse(row.2),
        updated_at: row.3,
    }
}

/// Прочитать свой порядок раздела.
#[utoipa::path(get, path = "/api/v1/shelf/{section}", tag = "shelf", operation_id = "shelf_get",
    params(("section" = String, Path, description = "Раздел: ink, drive, docs, planner или inbox")),
    responses(
        (status = 200, description = "Порядок раздела", body = ShelfLayout),
        (status = 400, description = "Неизвестный раздел", body = ApiErrorBody),
        (status = 401, description = "Нужно войти", body = ApiErrorBody),
        (status = 403, description = "Нет права читать раздел", body = ApiErrorBody),
    ))]
pub async fn get(
    State(state): State<AppState>,
    session: Authenticated,
    Path(section): Path<String>,
) -> Result<Json<ShelfLayout>, ApiError> {
    let module = module_of_section(&section)?;
    authorize::<Read>(&state, &session, module).await?;
    let mut conn = conn(&state).await?;
    let row: Option<LayoutRow> = sqlx::query_as(
        "SELECT item_order, pinned, folders, updated_at \
         FROM shelf_layouts WHERE account_id = $1 AND section = $2",
    )
    .bind(session.0.account_id)
    .bind(&section)
    .fetch_optional(&mut *conn)
    .await
    .map_err(db_error)?;
    Ok(Json(row.map(decode_row).unwrap_or_default()))
}

/// Сохранить свой порядок раздела. Побеждает более свежее `updated_at`; если на сервере
/// лежит более новая запись, сервер сохраняет её и возвращает в ответе.
#[utoipa::path(put, path = "/api/v1/shelf/{section}", tag = "shelf", operation_id = "shelf_put",
    params(("section" = String, Path, description = "Раздел: ink, drive, docs, planner или inbox")),
    request_body = ShelfLayoutWrite,
    responses(
        (status = 200, description = "Итоговый порядок раздела (победившее изменение)", body = ShelfLayout),
        (status = 400, description = "Неверные данные", body = ApiErrorBody),
        (status = 401, description = "Нужно войти", body = ApiErrorBody),
        (status = 403, description = "Нет права менять раздел", body = ApiErrorBody),
    ))]
pub async fn put(
    State(state): State<AppState>,
    session: Authenticated,
    Path(section): Path<String>,
    input: Result<Json<ShelfLayoutWrite>, JsonRejection>,
) -> Result<Json<ShelfLayout>, ApiError> {
    let module = module_of_section(&section)?;
    authorize::<Write>(&state, &session, module).await?;
    let Json(input) = input.map_err(|_| {
        ApiError::new(
            StatusCode::BAD_REQUEST,
            "invalid",
            "Нужны массивы order, pinned и folders",
        )
    })?;
    let order = clean_list(input.order, MAX_ORDER, "order")?;
    let pinned = clean_list(input.pinned, MAX_PINNED, "pinned")?;
    let folders = clean_list(input.folders, MAX_FOLDERS, "folders")?;
    let now = OffsetDateTime::now_utc();
    let max_allowed = now + MAX_FUTURE_SKEW;
    let updated_at = input.updated_at.unwrap_or(now).min(max_allowed);

    let mut conn = conn(&state).await?;
    let row: LayoutRow = sqlx::query_as(
        "INSERT INTO shelf_layouts (account_id, section, item_order, pinned, folders, updated_at) \
         VALUES ($1, $2, $3, $4, $5, $6) \
         ON CONFLICT (account_id, section) DO UPDATE SET \
             item_order = CASE WHEN EXCLUDED.updated_at >= shelf_layouts.updated_at \
                 THEN EXCLUDED.item_order ELSE shelf_layouts.item_order END, \
             pinned = CASE WHEN EXCLUDED.updated_at >= shelf_layouts.updated_at \
                 THEN EXCLUDED.pinned ELSE shelf_layouts.pinned END, \
             folders = CASE WHEN EXCLUDED.updated_at >= shelf_layouts.updated_at \
                 THEN EXCLUDED.folders ELSE shelf_layouts.folders END, \
             updated_at = GREATEST(shelf_layouts.updated_at, EXCLUDED.updated_at) \
         RETURNING item_order, pinned, folders, updated_at",
    )
    .bind(session.0.account_id)
    .bind(&section)
    .bind(serde_json::to_value(&order).unwrap_or_default())
    .bind(serde_json::to_value(&pinned).unwrap_or_default())
    .bind(serde_json::to_value(&folders).unwrap_or_default())
    .bind(updated_at)
    .fetch_one(&mut *conn)
    .await
    .map_err(db_error)?;
    Ok(Json(decode_row(row)))
}
