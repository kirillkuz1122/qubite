//! «Рисование» (INK-005): тетради с планшета, их просмотр на сайте, поиск по почерку
//! и вопрос агенту про обведённое.
//!
//! Правда — на планшете: он хранит всё у себя и присылает страницы целиком. Сервер бережёт
//! последнюю версию каждой страницы и не даёт затереть чужую правку: у страницы своя
//! `revision`, устаревшая запись получает 409 и забирает свежую (устройство сливает штрихи
//! по их ID). Двоичный блок штрихов сервер не разбирает.

use axum::{
    Json,
    body::Body,
    extract::{Path, Query, State, rejection::JsonRejection},
    http::{HeaderMap, StatusCode, header},
    response::{IntoResponse, Response},
};
use base64::{Engine, engine::general_purpose::STANDARD};
use qubite_ai::{AiRequest, Image, Untrusted};
use qubite_objects::{NewObject, Object, objects};
use qubite_policy::{Read, UseAi, Write};
use serde::{Deserialize, Serialize};
use sqlx::{Connection, PgConnection, Postgres, pool::PoolConnection};
use time::OffsetDateTime;
use utoipa::{IntoParams, ToSchema};
use uuid::Uuid;

use crate::{
    AppState,
    auth::{ApiError, ApiErrorBody, Authenticated},
    modules::authorize,
};

pub const MODULE: &str = "ink";
pub const NOTEBOOK: &str = "ink.notebook";
/// Задача шлюза: модель выбирает owner в консоли AI, иначе — модель по умолчанию.
pub const ASK_TASK: &str = "ink.ask";

const PDF_NAME: &str = "source.pdf";
/// Штрихи одной страницы после сжатия.
const MAX_DATA: usize = 8 * 1024 * 1024;
const MAX_PREVIEW: usize = 6 * 1024 * 1024;
/// Тело запроса страницы: base64 штрихов и картинки с запасом.
pub const MAX_PAGE_BODY: usize = (MAX_DATA + MAX_PREVIEW) / 3 * 4 + 512 * 1024;
pub const MAX_PDF: usize = 80 * 1024 * 1024;
pub const MAX_ASK_BODY: usize = qubite_ai::MAX_IMAGE_BYTES / 3 * 4 + 64 * 1024;
const MAX_TEXT: usize = 200_000;
const MAX_TITLE: usize = 200;
const MAX_PAGES: i64 = 2_000;
const MAX_QUESTION: usize = 2_000;
const MAX_HISTORY: usize = 8;

/// Инструкция — только из кода; картинка, вопрос и прошлые реплики идут данными.
const ASK_PROMPT: &str = "Ты — помощник Qubite в тетради школьника. На картинке — фрагмент, который \
он обвёл в своём рукописном конспекте (физика, математика или другой предмет). Прочитай его \
внимательно, вместе с рисунками и формулами. Если задан вопрос — ответь на него; если вопроса нет: \
задачу реши по шагам и дай ответ, решение проверь и укажи на первую ошибку, термин или схему \
коротко объясни. Считай аккуратно и проверь себя. Если почерк где-то не разобрать, скажи, как ты \
прочитал это место. Пиши по-русски, коротко и по делу. Формулы — обычными символами (x², √, ≤, \
·, π, v₀, дроби через /), без LaTeX и без разметки Markdown; шаги — с новой строки.";

fn invalid(message: &str) -> ApiError {
    ApiError::new(StatusCode::BAD_REQUEST, "invalid", message)
}

fn not_found() -> ApiError {
    ApiError::new(StatusCode::NOT_FOUND, "not_found", "Рисунок не найден")
}

fn conflict() -> ApiError {
    ApiError::new(
        StatusCode::CONFLICT,
        "conflict",
        "Страницу уже изменили на другом устройстве — забери свежую",
    )
}

fn db_error(error: sqlx::Error) -> ApiError {
    tracing::error!(%error, "Рисование: база недоступна");
    ApiError::internal()
}

fn object_error(error: qubite_objects::Error) -> ApiError {
    use qubite_objects::Error as E;
    match error {
        E::NotFound | E::Deleted => not_found(),
        E::Conflict { .. } => conflict(),
        other => {
            tracing::error!(error = %other, "Рисование: ошибка объекта");
            ApiError::internal()
        }
    }
}

async fn connection(state: &AppState) -> Result<PoolConnection<Postgres>, ApiError> {
    state.db.pool().acquire().await.map_err(db_error)
}

async fn find(
    conn: &mut PgConnection,
    account: Uuid,
    id: Uuid,
) -> Result<Option<Object>, ApiError> {
    Ok(objects::get(conn, id)
        .await
        .map_err(object_error)?
        .filter(|object| object.owner_id == account && object.object_type == NOTEBOOK))
}

/// С блокировкой строки: правки страниц одной тетради идут по очереди.
async fn find_locked(
    conn: &mut PgConnection,
    account: Uuid,
    id: Uuid,
) -> Result<Option<Object>, ApiError> {
    sqlx::query("SELECT 1 FROM objects WHERE id = $1 FOR UPDATE")
        .bind(id)
        .execute(&mut *conn)
        .await
        .map_err(db_error)?;
    find(conn, account, id).await
}

/// Живая тетрадь этого человека; чужая и удалённая — 404.
async fn owned(conn: &mut PgConnection, account: Uuid, id: Uuid) -> Result<Object, ApiError> {
    find(conn, account, id).await?.ok_or_else(not_found)
}

async fn owned_locked(
    conn: &mut PgConnection,
    account: Uuid,
    id: Uuid,
) -> Result<Object, ApiError> {
    find_locked(conn, account, id).await?.ok_or_else(not_found)
}

fn title_of(value: &str) -> Result<String, ApiError> {
    let title = value.split_whitespace().collect::<Vec<_>>().join(" ");
    if title.is_empty() || title.chars().count() > MAX_TITLE {
        return Err(invalid("Название — от 1 до 200 знаков"));
    }
    Ok(title)
}

fn decode(value: &str, max: usize, what: &str) -> Result<Vec<u8>, ApiError> {
    // Не выделяем память под заведомо слишком большой base64.
    if value.len() > max.div_ceil(3) * 4 {
        return Err(invalid(&format!("{what}: слишком большой размер")));
    }
    STANDARD
        .decode(value)
        .map_err(|_| invalid(&format!("{what}: битый base64")))
}

/// Тип картинки — по первым байтам, а не по словам устройства.
fn image_mime(bytes: &[u8]) -> Option<&'static str> {
    if bytes.starts_with(b"\x89PNG\r\n\x1a\n") {
        Some("image/png")
    } else if bytes.starts_with(&[0xff, 0xd8, 0xff]) {
        Some("image/jpeg")
    } else if bytes.len() > 12 && bytes.starts_with(b"RIFF") && &bytes[8..12] == b"WEBP" {
        Some("image/webp")
    } else {
        None
    }
}

#[derive(Debug, Deserialize, IntoParams)]
pub struct ListQuery {
    /// Слова из названия или рукописного текста; пусто — все, свежие сверху.
    q: Option<String>,
}

/// Тетрадь в списке.
#[derive(Debug, Serialize, ToSchema)]
pub struct InkItem {
    id: Uuid,
    title: String,
    /// `pages` — тетрадь, `canvas` — черновик без краёв.
    kind: String,
    revision: i64,
    #[serde(with = "time::serde::rfc3339")]
    updated_at: OffsetDateTime,
    pages: i64,
    /// Страница для обложки (у поиска — первая найденная), если её картинка уже пришла.
    cover: Option<InkCover>,
}

#[derive(Debug, Serialize, ToSchema)]
pub struct InkCover {
    page_id: Uuid,
    revision: i64,
}

#[derive(Debug, Serialize, ToSchema)]
pub struct InkList {
    items: Vec<InkItem>,
}

type ItemRow = (
    Uuid,
    String,
    String,
    i64,
    OffsetDateTime,
    i64,
    Option<Uuid>,
    Option<i64>,
);

/// Мои тетради и черновики; с `q` — поиск по названию и рукописному тексту.
#[utoipa::path(get, path = "/api/v1/ink", tag = "ink", operation_id = "ink_list", params(ListQuery),
    responses(
        (status = 200, description = "Свежие сверху, до 500", body = InkList),
        (status = 403, description = "Нет права читать Рисование", body = ApiErrorBody),
    ))]
pub async fn list(
    State(state): State<AppState>,
    session: Authenticated,
    Query(query): Query<ListQuery>,
) -> Result<Json<InkList>, ApiError> {
    authorize::<Read>(&state, &session, MODULE).await?;
    // PostgreSQL не принимает нулевой символ в text.
    let q = query
        .q
        .unwrap_or_default()
        .replace('\0', "")
        .trim()
        .to_owned();
    if q.chars().count() > 200 {
        return Err(invalid("Поиск — до 200 знаков"));
    }
    let rows: Vec<ItemRow> = sqlx::query_as(
        "SELECT o.id, o.title, n.kind, o.revision, o.updated_at, \
             (SELECT count(*) FROM ink_pages p WHERE p.notebook_id = o.id), c.page_id, c.revision \
         FROM objects o JOIN ink_notebooks n ON n.object_id = o.id \
         LEFT JOIN LATERAL ( \
             SELECT p.page_id, p.revision FROM ink_pages p \
             WHERE p.notebook_id = o.id AND p.preview IS NOT NULL \
             ORDER BY ($2 <> '' AND p.search @@ websearch_to_tsquery('russian', $2)) DESC, \
                 p.position, p.page_id \
             LIMIT 1) c ON true \
         WHERE o.owner_id = $1 AND o.type = 'ink.notebook' AND o.deleted_at IS NULL \
             AND ($2 = '' OR position(lower($2) IN lower(o.title)) > 0 OR EXISTS ( \
                 SELECT 1 FROM ink_pages p WHERE p.notebook_id = o.id \
                     AND p.search @@ websearch_to_tsquery('russian', $2))) \
         ORDER BY o.updated_at DESC, o.id DESC LIMIT 500",
    )
    .bind(session.0.account_id)
    .bind(&q)
    .fetch_all(state.db.pool())
    .await
    .map_err(db_error)?;
    Ok(Json(InkList {
        items: rows
            .into_iter()
            .map(
                |(id, title, kind, revision, updated_at, pages, cover, cover_revision)| InkItem {
                    id,
                    title,
                    kind,
                    revision,
                    updated_at,
                    pages,
                    cover: cover
                        .zip(cover_revision)
                        .map(|(page_id, revision)| InkCover { page_id, revision }),
                },
            )
            .collect(),
    }))
}

/// Новая тетрадь или черновик.
#[derive(Debug, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct InkCreate {
    /// ID, который дало устройство: повтор запроса не создаёт вторую тетрадь.
    id: Uuid,
    title: String,
    /// `pages` или `canvas`.
    kind: String,
}

/// Тетрадь со списком страниц (без штрихов).
#[derive(Debug, Serialize, ToSchema)]
pub struct InkNotebook {
    id: Uuid,
    title: String,
    kind: String,
    revision: i64,
    #[serde(with = "time::serde::rfc3339")]
    updated_at: OffsetDateTime,
    /// Есть исходный PDF.
    pdf: bool,
    pages: Vec<InkPageInfo>,
}

#[derive(Debug, Serialize, ToSchema, sqlx::FromRow)]
pub struct InkPageInfo {
    id: Uuid,
    position: f64,
    width: f32,
    height: f32,
    /// `blank`, `lines`, `grid` или `dots`.
    paper: String,
    pdf_page: Option<i32>,
    revision: i64,
    /// Картинка страницы уже пришла с планшета.
    has_preview: bool,
}

async fn notebook(conn: &mut PgConnection, object: Object) -> Result<InkNotebook, ApiError> {
    let kind: String = sqlx::query_scalar("SELECT kind FROM ink_notebooks WHERE object_id = $1")
        .bind(object.id)
        .fetch_one(&mut *conn)
        .await
        .map_err(db_error)?;
    let pages: Vec<InkPageInfo> = sqlx::query_as(
        "SELECT page_id AS id, position, width, height, paper, pdf_page, revision, \
             preview IS NOT NULL AS has_preview \
         FROM ink_pages WHERE notebook_id = $1 ORDER BY position, page_id",
    )
    .bind(object.id)
    .fetch_all(&mut *conn)
    .await
    .map_err(db_error)?;
    let pdf = pdf_of(conn, object.id).await?.is_some();
    Ok(InkNotebook {
        id: object.id,
        title: object.title,
        kind,
        revision: object.revision,
        updated_at: object.updated_at,
        pdf,
        pages,
    })
}

async fn pdf_of(
    conn: &mut PgConnection,
    id: Uuid,
) -> Result<Option<qubite_objects::files::Attachment>, ApiError> {
    Ok(qubite_objects::files::attachments(conn, id)
        .await
        .map_err(object_error)?
        .into_iter()
        .find(|file| file.name == PDF_NAME))
}

/// Создать тетрадь. Повтор с тем же ID возвращает уже созданную.
#[utoipa::path(post, path = "/api/v1/ink", tag = "ink", operation_id = "ink_create", request_body = InkCreate,
    responses(
        (status = 200, description = "Тетрадь", body = InkNotebook),
        (status = 400, description = "Неверное название или вид", body = ApiErrorBody),
        (status = 403, description = "Нет права писать в Рисование", body = ApiErrorBody),
        (status = 409, description = "ID занят другим объектом или тетрадь удалена", body = ApiErrorBody),
    ))]
pub async fn create(
    State(state): State<AppState>,
    session: Authenticated,
    input: Result<Json<InkCreate>, JsonRejection>,
) -> Result<Json<InkNotebook>, ApiError> {
    authorize::<Write>(&state, &session, MODULE).await?;
    let Json(input) = input.map_err(|_| invalid("Нужны id, title и kind"))?;
    let title = title_of(&input.title)?;
    if !matches!(input.kind.as_str(), "pages" | "canvas") {
        return Err(invalid("kind — pages или canvas"));
    }
    let account = session.0.account_id;
    let mut conn = connection(&state).await?;
    let mut tx = conn.begin().await.map_err(db_error)?;
    let existing = objects::get_any(&mut tx, input.id)
        .await
        .map_err(object_error)?;
    let object = match existing {
        Some(object)
            if object.owner_id == account
                && object.object_type == NOTEBOOK
                && !object.is_deleted() =>
        {
            object
        }
        Some(_) => {
            return Err(ApiError::new(
                StatusCode::CONFLICT,
                "taken",
                "Тетрадь с таким ID удалена или занята",
            ));
        }
        None => {
            let mut new = NewObject::new(NOTEBOOK, account, title);
            new.id = Some(input.id);
            let object = objects::create(&mut tx, new).await.map_err(object_error)?;
            sqlx::query("INSERT INTO ink_notebooks (object_id, kind) VALUES ($1, $2)")
                .bind(object.id)
                .bind(&input.kind)
                .execute(&mut *tx)
                .await
                .map_err(db_error)?;
            object
        }
    };
    let reply = notebook(&mut tx, object).await?;
    tx.commit().await.map_err(db_error)?;
    Ok(Json(reply))
}

/// Тетрадь и её страницы.
#[utoipa::path(get, path = "/api/v1/ink/{id}", tag = "ink", operation_id = "ink_get",
    params(("id" = Uuid, Path, description = "ID тетради")),
    responses(
        (status = 200, description = "Тетрадь", body = InkNotebook),
        (status = 404, description = "Нет такой тетради или чужая", body = ApiErrorBody),
    ))]
pub async fn get(
    State(state): State<AppState>,
    session: Authenticated,
    Path(id): Path<Uuid>,
) -> Result<Json<InkNotebook>, ApiError> {
    authorize::<Read>(&state, &session, MODULE).await?;
    let mut conn = connection(&state).await?;
    let object = owned(&mut conn, session.0.account_id, id).await?;
    Ok(Json(notebook(&mut conn, object).await?))
}

#[derive(Debug, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct InkRename {
    title: String,
}

/// Переименовать тетрадь: побеждает последнее название.
#[utoipa::path(patch, path = "/api/v1/ink/{id}", tag = "ink", operation_id = "ink_rename", request_body = InkRename,
    params(("id" = Uuid, Path, description = "ID тетради")),
    responses(
        (status = 200, description = "Тетрадь", body = InkNotebook),
        (status = 400, description = "Неверное название", body = ApiErrorBody),
        (status = 404, description = "Нет такой тетради или чужая", body = ApiErrorBody),
    ))]
pub async fn rename(
    State(state): State<AppState>,
    session: Authenticated,
    Path(id): Path<Uuid>,
    input: Result<Json<InkRename>, JsonRejection>,
) -> Result<Json<InkNotebook>, ApiError> {
    authorize::<Write>(&state, &session, MODULE).await?;
    let Json(input) = input.map_err(|_| invalid("Нужно title"))?;
    let title = title_of(&input.title)?;
    let account = session.0.account_id;
    let mut conn = connection(&state).await?;
    let mut tx = conn.begin().await.map_err(db_error)?;
    let mut object = owned_locked(&mut tx, account, id).await?;
    if object.title != title {
        object = objects::rename(&mut tx, id, object.revision, &title, account)
            .await
            .map_err(object_error)?;
    }
    let reply = notebook(&mut tx, object).await?;
    tx.commit().await.map_err(db_error)?;
    Ok(Json(reply))
}

/// Удалить тетрадь (мягко: данные остаются в базе). Повтор безвреден.
#[utoipa::path(delete, path = "/api/v1/ink/{id}", tag = "ink", operation_id = "ink_remove",
    params(("id" = Uuid, Path, description = "ID тетради")),
    responses(
        (status = 204, description = "Удалена"),
        (status = 403, description = "Нет права писать в Рисование", body = ApiErrorBody),
    ))]
pub async fn remove(
    State(state): State<AppState>,
    session: Authenticated,
    Path(id): Path<Uuid>,
) -> Result<StatusCode, ApiError> {
    authorize::<Write>(&state, &session, MODULE).await?;
    let account = session.0.account_id;
    let mut conn = connection(&state).await?;
    let mut tx = conn.begin().await.map_err(db_error)?;
    if let Some(object) = find_locked(&mut tx, account, id).await? {
        objects::delete(&mut tx, id, object.revision, account)
            .await
            .map_err(object_error)?;
    }
    tx.commit().await.map_err(db_error)?;
    Ok(StatusCode::NO_CONTENT)
}

/// Страница целиком: устройство присылает её после каждой паузы в письме.
#[derive(Debug, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct InkPageWrite {
    /// Версия страницы, от которой отталкивалось устройство; `0` — новая страница.
    base_revision: i64,
    position: f64,
    width: f32,
    height: f32,
    /// `blank`, `lines`, `grid` или `dots`.
    paper: String,
    pdf_page: Option<i32>,
    /// Штрихи: сжатый блок QINK, standard base64.
    data: String,
    /// Картинка страницы (WebP, PNG или JPEG), standard base64; нет — прежняя остаётся.
    preview: Option<String>,
    /// Распознанный рукописный текст; нет — прежний остаётся.
    text: Option<String>,
}

#[derive(Debug, Serialize, ToSchema)]
pub struct InkPageSaved {
    revision: i64,
}

/// Страница со штрихами — для другого устройства.
#[derive(Debug, Serialize, ToSchema)]
pub struct InkPage {
    id: Uuid,
    position: f64,
    width: f32,
    height: f32,
    paper: String,
    pdf_page: Option<i32>,
    revision: i64,
    /// Штрихи: сжатый блок QINK, standard base64.
    data: String,
}

/// Сохранить страницу.
#[utoipa::path(put, path = "/api/v1/ink/{id}/pages/{page}", tag = "ink", operation_id = "ink_put_page", request_body = InkPageWrite,
    params(("id" = Uuid, Path, description = "ID тетради"), ("page" = Uuid, Path, description = "ID страницы")),
    responses(
        (status = 200, description = "Сохранено", body = InkPageSaved),
        (status = 400, description = "Неверные размеры или данные", body = ApiErrorBody),
        (status = 404, description = "Нет такой тетради или чужая", body = ApiErrorBody),
        (status = 409, description = "conflict: страницу изменили на другом устройстве", body = ApiErrorBody),
    ))]
pub async fn put_page(
    State(state): State<AppState>,
    session: Authenticated,
    Path((id, page)): Path<(Uuid, Uuid)>,
    input: Result<Json<InkPageWrite>, JsonRejection>,
) -> Result<Json<InkPageSaved>, ApiError> {
    authorize::<Write>(&state, &session, MODULE).await?;
    let Json(input) = input.map_err(|_| invalid("Неверное тело страницы"))?;
    let side = |value: f32| value.is_finite() && value > 0.0 && value <= 100_000.0;
    if !side(input.width) || !side(input.height) || !input.position.is_finite() {
        return Err(invalid("Неверные размеры страницы"));
    }
    if !matches!(input.paper.as_str(), "blank" | "lines" | "grid" | "dots") {
        return Err(invalid("paper — blank, lines, grid или dots"));
    }
    if input.pdf_page.is_some_and(|n| n < 0) || input.base_revision < 0 {
        return Err(invalid("Неверный номер страницы или версии"));
    }
    if input
        .text
        .as_ref()
        .is_some_and(|text| text.chars().count() > MAX_TEXT)
    {
        return Err(invalid("Текст страницы длиннее 200 000 знаков"));
    }
    let data = decode(&input.data, MAX_DATA, "Штрихи")?;
    let preview = input
        .preview
        .as_deref()
        .map(|value| decode(value, MAX_PREVIEW, "Картинка"))
        .transpose()?;
    let mime = preview
        .as_deref()
        .map(|bytes| {
            image_mime(bytes).ok_or_else(|| invalid("Картинка — только WebP, PNG или JPEG"))
        })
        .transpose()?;
    // PostgreSQL не хранит нулевой символ в text.
    let text = input.text.map(|text| text.replace('\0', ""));

    let account = session.0.account_id;
    let mut conn = connection(&state).await?;
    let mut tx = conn.begin().await.map_err(db_error)?;
    let object = owned_locked(&mut tx, account, id).await?;
    let current: Option<i64> = sqlx::query_scalar(
        "SELECT revision FROM ink_pages WHERE notebook_id = $1 AND page_id = $2",
    )
    .bind(id)
    .bind(page)
    .fetch_optional(&mut *tx)
    .await
    .map_err(db_error)?;
    let revision = match current {
        Some(current) if current == input.base_revision => {
            sqlx::query(
                "UPDATE ink_pages SET position = $3, width = $4, height = $5, paper = $6, \
                     pdf_page = $7, data = $8, preview = coalesce($9, preview), \
                     preview_mime = coalesce($10, preview_mime), text = coalesce($11, text), \
                     revision = revision + 1, updated_at = now() \
                 WHERE notebook_id = $1 AND page_id = $2",
            )
            .bind(id)
            .bind(page)
            .bind(input.position)
            .bind(input.width)
            .bind(input.height)
            .bind(&input.paper)
            .bind(input.pdf_page)
            .bind(&data)
            .bind(&preview)
            .bind(mime)
            .bind(&text)
            .execute(&mut *tx)
            .await
            .map_err(db_error)?;
            current + 1
        }
        Some(_) => return Err(conflict()),
        // Страницу удалили на другом устройстве, а здесь её правили: правка важнее,
        // страница возвращается.
        None => {
            let pages: i64 =
                sqlx::query_scalar("SELECT count(*) FROM ink_pages WHERE notebook_id = $1")
                    .bind(id)
                    .fetch_one(&mut *tx)
                    .await
                    .map_err(db_error)?;
            if pages >= MAX_PAGES {
                return Err(invalid("В тетради не больше 2000 страниц"));
            }
            sqlx::query(
                "INSERT INTO ink_pages (notebook_id, page_id, position, width, height, paper, \
                     pdf_page, data, preview, preview_mime, text) \
                 VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, coalesce($11, ''))",
            )
            .bind(id)
            .bind(page)
            .bind(input.position)
            .bind(input.width)
            .bind(input.height)
            .bind(&input.paper)
            .bind(input.pdf_page)
            .bind(&data)
            .bind(&preview)
            .bind(mime)
            .bind(&text)
            .execute(&mut *tx)
            .await
            .map_err(db_error)?;
            1
        }
    };
    objects::bump(&mut tx, id, object.revision, account, &["pages"])
        .await
        .map_err(object_error)?;
    tx.commit().await.map_err(db_error)?;
    Ok(Json(InkPageSaved { revision }))
}

type PageRow = (f64, f32, f32, String, Option<i32>, i64, Vec<u8>);

/// Забрать страницу со штрихами.
#[utoipa::path(get, path = "/api/v1/ink/{id}/pages/{page}", tag = "ink", operation_id = "ink_get_page",
    params(("id" = Uuid, Path, description = "ID тетради"), ("page" = Uuid, Path, description = "ID страницы")),
    responses(
        (status = 200, description = "Страница", body = InkPage),
        (status = 404, description = "Нет такой страницы или чужая", body = ApiErrorBody),
    ))]
pub async fn get_page(
    State(state): State<AppState>,
    session: Authenticated,
    Path((id, page)): Path<(Uuid, Uuid)>,
) -> Result<Json<InkPage>, ApiError> {
    authorize::<Read>(&state, &session, MODULE).await?;
    let mut conn = connection(&state).await?;
    owned(&mut conn, session.0.account_id, id).await?;
    let row: PageRow = sqlx::query_as(
        "SELECT position, width, height, paper, pdf_page, revision, data \
         FROM ink_pages WHERE notebook_id = $1 AND page_id = $2",
    )
    .bind(id)
    .bind(page)
    .fetch_optional(&mut *conn)
    .await
    .map_err(db_error)?
    .ok_or_else(not_found)?;
    let (position, width, height, paper, pdf_page, revision, data) = row;
    Ok(Json(InkPage {
        id: page,
        position,
        width,
        height,
        paper,
        pdf_page,
        revision,
        data: STANDARD.encode(data),
    }))
}

/// Удалить страницу. Повтор безвреден.
#[utoipa::path(delete, path = "/api/v1/ink/{id}/pages/{page}", tag = "ink", operation_id = "ink_remove_page",
    params(("id" = Uuid, Path, description = "ID тетради"), ("page" = Uuid, Path, description = "ID страницы")),
    responses(
        (status = 204, description = "Удалена"),
        (status = 404, description = "Нет такой тетради или чужая", body = ApiErrorBody),
    ))]
pub async fn remove_page(
    State(state): State<AppState>,
    session: Authenticated,
    Path((id, page)): Path<(Uuid, Uuid)>,
) -> Result<StatusCode, ApiError> {
    authorize::<Write>(&state, &session, MODULE).await?;
    let account = session.0.account_id;
    let mut conn = connection(&state).await?;
    let mut tx = conn.begin().await.map_err(db_error)?;
    let object = owned_locked(&mut tx, account, id).await?;
    let removed = sqlx::query("DELETE FROM ink_pages WHERE notebook_id = $1 AND page_id = $2")
        .bind(id)
        .bind(page)
        .execute(&mut *tx)
        .await
        .map_err(db_error)?
        .rows_affected();
    if removed > 0 {
        objects::bump(&mut tx, id, object.revision, account, &["pages"])
            .await
            .map_err(object_error)?;
    }
    tx.commit().await.map_err(db_error)?;
    Ok(StatusCode::NO_CONTENT)
}

/// Картинка страницы. `ETag` — версия страницы: сайт не качает её повторно.
#[utoipa::path(get, path = "/api/v1/ink/{id}/pages/{page}/preview", tag = "ink", operation_id = "ink_preview",
    params(("id" = Uuid, Path, description = "ID тетради"), ("page" = Uuid, Path, description = "ID страницы")),
    responses(
        (status = 200, description = "WebP, PNG или JPEG", content_type = "image/webp", body = Vec<u8>),
        (status = 304, description = "Не изменилась"),
        (status = 404, description = "Картинки ещё нет или страница чужая", body = ApiErrorBody),
    ))]
pub async fn preview(
    State(state): State<AppState>,
    session: Authenticated,
    Path((id, page)): Path<(Uuid, Uuid)>,
    headers: HeaderMap,
) -> Result<Response, ApiError> {
    authorize::<Read>(&state, &session, MODULE).await?;
    let mut conn = connection(&state).await?;
    owned(&mut conn, session.0.account_id, id).await?;
    picture(&mut conn, id, page, &headers).await
}

/// Обложка: картинка первой страницы, у которой она есть. Её показывает рисунок в документе.
#[utoipa::path(get, path = "/api/v1/ink/{id}/cover", tag = "ink", operation_id = "ink_cover",
    params(("id" = Uuid, Path, description = "ID тетради")),
    responses(
        (status = 200, description = "WebP, PNG или JPEG", content_type = "image/webp", body = Vec<u8>),
        (status = 304, description = "Не изменилась"),
        (status = 404, description = "Картинок ещё нет или тетрадь чужая", body = ApiErrorBody),
    ))]
pub async fn cover(
    State(state): State<AppState>,
    session: Authenticated,
    Path(id): Path<Uuid>,
    headers: HeaderMap,
) -> Result<Response, ApiError> {
    authorize::<Read>(&state, &session, MODULE).await?;
    let mut conn = connection(&state).await?;
    owned(&mut conn, session.0.account_id, id).await?;
    let page: Uuid = sqlx::query_scalar(
        "SELECT page_id FROM ink_pages WHERE notebook_id = $1 AND preview IS NOT NULL \
         ORDER BY position, page_id LIMIT 1",
    )
    .bind(id)
    .fetch_optional(&mut *conn)
    .await
    .map_err(db_error)?
    .ok_or_else(not_found)?;
    picture(&mut conn, id, page, &headers).await
}

async fn picture(
    conn: &mut PgConnection,
    id: Uuid,
    page: Uuid,
    headers: &HeaderMap,
) -> Result<Response, ApiError> {
    let revision: i64 = sqlx::query_scalar(
        "SELECT revision FROM ink_pages \
         WHERE notebook_id = $1 AND page_id = $2 AND preview IS NOT NULL",
    )
    .bind(id)
    .bind(page)
    .fetch_optional(&mut *conn)
    .await
    .map_err(db_error)?
    .ok_or_else(not_found)?;
    let tag = format!("\"{page}-{revision}\"");
    let caching = [
        (header::ETAG, tag.clone()),
        (header::CACHE_CONTROL, "private, no-cache".to_owned()),
    ];
    if headers
        .get(header::IF_NONE_MATCH)
        .and_then(|value| value.to_str().ok())
        == Some(tag.as_str())
    {
        return Ok((StatusCode::NOT_MODIFIED, caching).into_response());
    }
    let (bytes, mime): (Vec<u8>, String) = sqlx::query_as(
        "SELECT preview, preview_mime FROM ink_pages \
         WHERE notebook_id = $1 AND page_id = $2 AND preview IS NOT NULL",
    )
    .bind(id)
    .bind(page)
    .fetch_optional(&mut *conn)
    .await
    .map_err(db_error)?
    .ok_or_else(not_found)?;
    Ok((caching, [(header::CONTENT_TYPE, mime)], bytes).into_response())
}

/// Прислать исходный PDF тетради. Второй раз тот же файл не пишется.
#[utoipa::path(put, path = "/api/v1/ink/{id}/pdf", tag = "ink", operation_id = "ink_put_pdf",
    params(("id" = Uuid, Path, description = "ID тетради")),
    request_body(content = Vec<u8>, content_type = "application/pdf"),
    responses(
        (status = 204, description = "Сохранён"),
        (status = 400, description = "Не PDF", body = ApiErrorBody),
        (status = 404, description = "Нет такой тетради или чужая", body = ApiErrorBody),
    ))]
pub async fn put_pdf(
    State(state): State<AppState>,
    session: Authenticated,
    Path(id): Path<Uuid>,
    body: axum::body::Bytes,
) -> Result<StatusCode, ApiError> {
    authorize::<Write>(&state, &session, MODULE).await?;
    if !body.starts_with(b"%PDF-") {
        return Err(invalid("Это не PDF"));
    }
    let account = session.0.account_id;
    let mut conn = connection(&state).await?;
    owned(&mut conn, account, id).await?;
    let blob = state
        .blobs
        .put(&mut conn, std::io::Cursor::new(body), "application/pdf")
        .await
        .map_err(object_error)?;
    let mut tx = conn.begin().await.map_err(db_error)?;
    owned_locked(&mut tx, account, id).await?;
    if pdf_of(&mut tx, id).await?.is_none() {
        qubite_objects::files::attach(&mut tx, id, &blob, PDF_NAME, account)
            .await
            .map_err(object_error)?;
    }
    tx.commit().await.map_err(db_error)?;
    Ok(StatusCode::NO_CONTENT)
}

/// Скачать исходный PDF.
#[utoipa::path(get, path = "/api/v1/ink/{id}/pdf", tag = "ink", operation_id = "ink_get_pdf",
    params(("id" = Uuid, Path, description = "ID тетради")),
    responses(
        (status = 200, description = "PDF", content_type = "application/pdf", body = Vec<u8>),
        (status = 404, description = "PDF нет или тетрадь чужая", body = ApiErrorBody),
    ))]
pub async fn get_pdf(
    State(state): State<AppState>,
    session: Authenticated,
    Path(id): Path<Uuid>,
) -> Result<Response, ApiError> {
    authorize::<Read>(&state, &session, MODULE).await?;
    let file = {
        let mut conn = connection(&state).await?;
        owned(&mut conn, session.0.account_id, id).await?;
        pdf_of(&mut conn, id).await?.ok_or_else(not_found)?
    };
    let content = state.blobs.open(file.sha256).await.map_err(|error| {
        tracing::error!(%error, "Рисование: PDF пропал с диска");
        not_found()
    })?;
    Ok((
        [
            (header::CONTENT_TYPE, "application/pdf".to_owned()),
            (
                header::CONTENT_DISPOSITION,
                "attachment; filename=\"source.pdf\"".to_owned(),
            ),
            (header::CONTENT_LENGTH, file.size.to_string()),
            (header::CACHE_CONTROL, "private, max-age=0".to_owned()),
        ],
        Body::from_stream(tokio_util::io::ReaderStream::new(content)),
    )
        .into_response())
}

/// Вопрос агенту про обведённый кусок страницы.
#[derive(Debug, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct InkAsk {
    /// ID действия: повтор с тем же ID не выполняется и не списывается второй раз.
    request_id: Uuid,
    /// Картинка обведённого (PNG, JPEG или WebP), standard base64, до 4 МБ.
    image: String,
    /// Вопрос; пусто — «разберись, что здесь, и помоги».
    #[serde(default)]
    question: String,
    /// Прошлые вопросы и ответы про эту же картинку, до 8.
    #[serde(default)]
    history: Vec<InkAskTurn>,
}

#[derive(Debug, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct InkAskTurn {
    question: String,
    answer: String,
}

#[derive(Debug, Serialize, ToSchema)]
pub struct InkAnswer {
    answer: String,
    /// Стоимость вызова, микродоллары.
    cost_usd_micros: i64,
}

/// Спросить агента про обведённое.
#[utoipa::path(post, path = "/api/v1/ink/ask", tag = "ink", operation_id = "ink_ask", request_body = InkAsk,
    responses(
        (status = 200, description = "Ответ простым текстом", body = InkAnswer),
        (status = 400, description = "Нет картинки или слишком длинный вопрос", body = ApiErrorBody),
        (status = 403, description = "Нет доступа к Рисованию или AI", body = ApiErrorBody),
        (status = 409, description = "Бюджет AI исчерпан, повтор или нет модели", body = ApiErrorBody),
    ))]
pub async fn ask(
    State(state): State<AppState>,
    session: Authenticated,
    input: Result<Json<InkAsk>, JsonRejection>,
) -> Result<Json<InkAnswer>, ApiError> {
    let auth = authorize::<UseAi>(&state, &session, MODULE).await?;
    let Json(input) = input.map_err(|_| invalid("Нужны request_id и image"))?;
    let long = |text: &str| text.chars().count() > MAX_QUESTION;
    if long(&input.question)
        || input.history.len() > MAX_HISTORY
        || input
            .history
            .iter()
            .any(|turn| long(&turn.question) || turn.answer.chars().count() > 8_000)
    {
        return Err(invalid("Вопрос — до 2000 знаков, прошлых реплик — до 8"));
    }
    let data = decode(&input.image, qubite_ai::MAX_IMAGE_BYTES, "Картинка")?;
    let mime = image_mime(&data).ok_or_else(|| invalid("Картинка — только WebP, PNG или JPEG"))?;
    let mut untrusted: Vec<Untrusted> = input
        .history
        .iter()
        .map(|turn| {
            Untrusted::new(
                "ink.history",
                format!("Вопрос: {}\nОтвет: {}", turn.question, turn.answer),
            )
        })
        .collect();
    let question = input.question.trim();
    untrusted.push(Untrusted::new(
        "ink.question",
        if question.is_empty() {
            "Вопроса нет: разберись, что на картинке, и помоги.".to_owned()
        } else {
            question.to_owned()
        },
    ));
    let model = state.ai.model_for(ASK_TASK).await?;
    let reply = state
        .ai
        .look(
            &auth,
            AiRequest {
                request_id: format!("ink.ask:{}", input.request_id),
                model,
                prompt: ASK_PROMPT.to_owned(),
                untrusted,
                input_tokens: 0,
                max_output_tokens: 4_000,
                job_id: None,
            },
            &[Image {
                mime: mime.to_owned(),
                data,
            }],
        )
        .await?;
    Ok(Json(InkAnswer {
        answer: reply.text.trim().to_owned(),
        cost_usd_micros: reply.cost_usd,
    }))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn image_type_comes_from_content() {
        assert_eq!(image_mime(b"\x89PNG\r\n\x1a\nxxxx"), Some("image/png"));
        assert_eq!(image_mime(&[0xff, 0xd8, 0xff, 0xe0]), Some("image/jpeg"));
        assert_eq!(image_mime(b"RIFF\0\0\0\0WEBPVP8 "), Some("image/webp"));
        assert_eq!(image_mime(b"<svg onload=alert(1)>"), None);
    }

    #[test]
    fn title_is_one_clean_line() {
        assert_eq!(title_of("  Физика \n 9 класс ").unwrap(), "Физика 9 класс");
        assert!(title_of(" \n ").is_err());
        assert!(title_of(&"я".repeat(201)).is_err());
    }
}
