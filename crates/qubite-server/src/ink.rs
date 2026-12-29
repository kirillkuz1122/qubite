//! «Рисование» (INK-005): тетради с планшета, их просмотр на сайте, поиск по почерку
//! и вопрос агенту про обведённое.
//!
//! Правда — на планшете: он хранит всё у себя и присылает страницы целиком. Сервер бережёт
//! последнюю версию каждой страницы и не даёт затереть чужую правку: у страницы своя
//! `revision`, устаревшая запись получает 409 и забирает свежую (устройство сливает штрихи
//! по их ID). Двоичный блок штрихов сервер не разбирает.
//!
//! Рядом: [`files`] — картинки, звук и шаблоны тетради; [`versions`] — прошлые состояния
//! листов; [`think`] — чтение почерка, проверка решений и другие задачи для модели;
//! [`talk`] — разговор с агентом, который знает всю тетрадь;
//! [`people`] — ссылки, доступ другим и комментарии; [`live`] — рисование вдвоём;
//! [`board`] — документы, дела и события карточками на листе.

pub mod board;
mod draw;
pub mod files;
pub mod live;
pub mod people;
pub mod talk;
pub mod think;
pub mod tidy;
pub mod versions;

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
const MAX_ANSWER: usize = 8_000;
const MAX_LINES: usize = 2_000;
/// Сколько дней корзина ждёт.
const TRASH_DAYS: i32 = 30;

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

/// Что человеку можно в тетради. По возрастанию: каждый следующий умеет всё, что прежний.
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Serialize, Deserialize, ToSchema)]
#[serde(rename_all = "snake_case")]
pub enum InkAccess {
    View,
    Comment,
    Edit,
    Owner,
}

impl InkAccess {
    fn as_str(self) -> &'static str {
        match self {
            Self::View => "view",
            Self::Comment => "comment",
            Self::Edit => "edit",
            Self::Owner => "owner",
        }
    }

    /// То, что лежит в базе; незнакомое — самое слабое.
    fn of(value: &str) -> Self {
        match value {
            "owner" => Self::Owner,
            "edit" => Self::Edit,
            "comment" => Self::Comment,
            _ => Self::View,
        }
    }
}

/// Своя тетрадь или та, куда пустили по ссылке. Мало прав — 403, незнакомая — 404.
async fn reach(
    conn: &mut PgConnection,
    account: Uuid,
    id: Uuid,
    need: InkAccess,
) -> Result<(Object, InkAccess), ApiError> {
    let object = objects::get(&mut *conn, id)
        .await
        .map_err(object_error)?
        .filter(|object| object.object_type == NOTEBOOK)
        .ok_or_else(not_found)?;
    let access = if object.owner_id == account {
        InkAccess::Owner
    } else {
        // Пустили по ссылке со сроком — срок и у доступа.
        let access: Option<String> = sqlx::query_scalar(
            "SELECT m.access FROM ink_members m LEFT JOIN ink_links l ON l.id = m.link_id \
             WHERE m.notebook_id = $1 AND m.account_id = $2 \
                 AND (l.expires_at IS NULL OR l.expires_at > now())",
        )
        .bind(id)
        .bind(account)
        .fetch_optional(&mut *conn)
        .await
        .map_err(db_error)?;
        InkAccess::of(&access.ok_or_else(not_found)?)
    };
    if access < need {
        return Err(ApiError::new(
            StatusCode::FORBIDDEN,
            "forbidden",
            "Эту тетрадь вам дали только смотреть",
        ));
    }
    Ok((object, access))
}

/// То же с блокировкой: правки одной тетради идут по очереди.
async fn reach_locked(
    conn: &mut PgConnection,
    account: Uuid,
    id: Uuid,
    need: InkAccess,
) -> Result<Object, ApiError> {
    sqlx::query("SELECT 1 FROM objects WHERE id = $1 FOR UPDATE")
        .bind(id)
        .execute(&mut *conn)
        .await
        .map_err(db_error)?;
    Ok(reach(conn, account, id, need).await?.0)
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
    /// Слова из названия или рукописного текста, формула или значок; пусто — все, свежие сверху.
    q: Option<String>,
    /// Только корзина.
    #[serde(default)]
    trash: bool,
    /// Свои рисунки этой папки — все, сколько бы их ни было.
    folder: Option<String>,
}

/// Тетрадь в списке.
#[derive(Debug, Serialize, ToSchema, sqlx::FromRow)]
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
    #[sqlx(skip)]
    cover: Option<InkCover>,
    /// Папка; пусто — без папки. У чужой тетради папка, предмет и привязка не видны.
    folder: String,
    subject: String,
    /// Дело, проект или событие, к которому относится тетрадь.
    target_id: Option<Uuid>,
    #[serde(with = "time::serde::rfc3339::option")]
    trashed_at: Option<OffsetDateTime>,
    /// `owner` — своя; иначе её открыли по ссылке: `view`, `comment` или `edit`.
    access: String,
    /// Сколько ещё людей открыли её у себя.
    members: i64,
    /// Где нашлось: лист и места строк на нём. Только у поиска.
    #[sqlx(skip)]
    hits: Vec<InkHit>,
    #[serde(skip)]
    cover_page: Option<Uuid>,
    #[serde(skip)]
    cover_revision: Option<i64>,
}

#[derive(Debug, Serialize, ToSchema)]
pub struct InkCover {
    page_id: Uuid,
    revision: i64,
}

/// Найденное на листе.
#[derive(Debug, Serialize, ToSchema)]
pub struct InkHit {
    page_id: Uuid,
    /// Строка, где нашлось.
    text: String,
    /// Место в единицах листа: x, y, ширина, высота.
    #[schema(value_type = Vec<f32>)]
    at: [f32; 4],
}

/// Прочитанная строка рукописи.
#[derive(Debug, Clone, Serialize, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct InkLine {
    t: String,
    /// x, y, ширина, высота в единицах листа.
    #[schema(value_type = Vec<f32>)]
    b: [f32; 4],
}

#[derive(Debug, Serialize, ToSchema)]
pub struct InkList {
    items: Vec<InkItem>,
}

/// Текст для поиска формул: без пробелов и знака умножения, строчными, нижние и верхние
/// цифры — обычными. `v = v₀ + a·t` и `v=v0+at` — одно и то же.
fn squeeze(text: &str) -> String {
    text.chars()
        .filter(|c| !c.is_whitespace() && !matches!(c, '·' | '×' | '∙' | '⋅' | '*'))
        .map(|c| match c {
            '₀'..='₉' => char::from(b'0' + (c as u32 - '₀' as u32) as u8),
            '⁰' => '0',
            '¹' => '1',
            '²' => '2',
            '³' => '3',
            '⁴'..='⁹' => char::from(b'4' + (c as u32 - '⁴' as u32) as u8),
            '−' | '–' | '—' => '-',
            '÷' | ':' => '/',
            'ё' | 'Ё' => 'е',
            other => other,
        })
        .flat_map(char::to_lowercase)
        .collect()
}

/// Начала слов запроса: «импульса» находит и «импульс». Коротких слов не режем.
fn stems(query: &str) -> Vec<String> {
    query
        .split_whitespace()
        .map(squeeze)
        .filter(|word| !word.is_empty())
        .map(|word| {
            let n = word.chars().count();
            if n <= 4 || !word.chars().all(char::is_alphabetic) {
                word
            } else {
                word.chars().take((n - 2).max(4)).collect()
            }
        })
        .collect()
}

/// Мои тетради и те, что мне открыли; с `q` — поиск по названию и рукописному тексту.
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
    let squeezed = squeeze(&q);
    let mut items: Vec<InkItem> = sqlx::query_as(
        "SELECT o.id, o.title, n.kind, o.revision, o.updated_at, \
             (SELECT count(*) FROM ink_pages p WHERE p.notebook_id = o.id AND p.trashed_at IS NULL) AS pages, \
             CASE WHEN o.owner_id = $1 THEN n.folder ELSE '' END AS folder, \
             CASE WHEN o.owner_id = $1 THEN n.subject ELSE '' END AS subject, \
             CASE WHEN o.owner_id = $1 THEN n.target_id END AS target_id, n.trashed_at, \
             CASE WHEN o.owner_id = $1 THEN 'owner' ELSE m.access END AS access, \
             (SELECT count(*) FROM ink_members x LEFT JOIN ink_links y ON y.id = x.link_id \
                 WHERE x.notebook_id = o.id AND (y.expires_at IS NULL OR y.expires_at > now())) AS members, \
             c.page_id AS cover_page, c.revision AS cover_revision \
         FROM objects o JOIN ink_notebooks n ON n.object_id = o.id \
         LEFT JOIN ink_members m ON m.notebook_id = o.id AND m.account_id = $1 \
             AND NOT EXISTS (SELECT 1 FROM ink_links y WHERE y.id = m.link_id AND y.expires_at <= now()) \
         LEFT JOIN LATERAL ( \
             SELECT p.page_id, p.revision FROM ink_pages p \
             WHERE p.notebook_id = o.id AND p.preview IS NOT NULL AND p.trashed_at IS NULL \
             ORDER BY ($2 <> '' AND (p.search @@ websearch_to_tsquery('russian', $2) \
                     OR position($3 IN p.squeezed) > 0)) DESC, p.position, p.page_id \
             LIMIT 1) c ON true \
         WHERE (o.owner_id = $1 OR m.account_id IS NOT NULL) AND o.type = 'ink.notebook' \
             AND o.deleted_at IS NULL AND (n.trashed_at IS NOT NULL) = $4 \
             AND ($4 = false OR o.owner_id = $1) \
             AND ($5::text IS NULL OR (o.owner_id = $1 AND n.folder = $5)) \
             AND ($2 = '' OR position(lower($2) IN lower(o.title)) > 0 OR EXISTS ( \
                 SELECT 1 FROM ink_pages p WHERE p.notebook_id = o.id AND p.trashed_at IS NULL \
                     AND (p.search @@ websearch_to_tsquery('russian', $2) \
                         OR ($3 <> '' AND position($3 IN p.squeezed) > 0)))) \
         ORDER BY o.updated_at DESC, o.id DESC \
         LIMIT CASE WHEN $5::text IS NULL THEN 500 END",
    )
    .bind(session.0.account_id)
    .bind(&q)
    .bind(&squeezed)
    .bind(query.trash)
    .bind(query.folder)
    .fetch_all(state.db.pool())
    .await
    .map_err(db_error)?;
    for item in &mut items {
        item.cover = item
            .cover_page
            .zip(item.cover_revision)
            .map(|(page_id, revision)| InkCover { page_id, revision });
    }
    if !q.is_empty() {
        find_places(&state, &mut items, &q).await?;
    }
    Ok(Json(InkList { items }))
}

/// Где на листах стоит найденное: до 20 мест у первых 50 тетрадей.
async fn find_places(state: &AppState, items: &mut [InkItem], q: &str) -> Result<(), ApiError> {
    let ids: Vec<Uuid> = items.iter().take(50).map(|item| item.id).collect();
    let rows: Vec<(Uuid, Uuid, sqlx::types::Json<Vec<InkLine>>)> = sqlx::query_as(
        "SELECT notebook_id, page_id, lines FROM ink_pages \
         WHERE notebook_id = ANY($1) AND trashed_at IS NULL AND lines <> '[]' \
             AND (search @@ websearch_to_tsquery('russian', $2) OR position($3 IN squeezed) > 0) \
         ORDER BY notebook_id, position, page_id LIMIT 400",
    )
    .bind(&ids)
    .bind(q)
    .bind(squeeze(q))
    .fetch_all(state.db.pool())
    .await
    .map_err(db_error)?;
    let whole = squeeze(q);
    let words = stems(q);
    for (notebook, page_id, lines) in rows {
        let Some(item) = items.iter_mut().find(|item| item.id == notebook) else {
            continue;
        };
        let found = |line: &InkLine, whole_only: bool| {
            let text = squeeze(&line.t);
            text.contains(&whole) || (!whole_only && words.iter().any(|word| text.contains(word)))
        };
        // Нашлось целиком — слова по отдельности уже не нужны.
        let exact = lines.0.iter().any(|line| found(line, true));
        for line in lines.0.iter().filter(|line| found(line, exact)) {
            if item.hits.len() >= 20 {
                break;
            }
            item.hits.push(InkHit {
                page_id,
                text: line.t.clone(),
                at: line.b,
            });
        }
    }
    Ok(())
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
    /// Листы в корзине: их можно вернуть 30 дней.
    trash: Vec<InkPageInfo>,
    /// Имена файлов тетради: картинки, звук, шаблоны.
    files: Vec<String>,
    folder: String,
    subject: String,
    target_id: Option<Uuid>,
    #[serde(with = "time::serde::rfc3339::option")]
    trashed_at: Option<OffsetDateTime>,
    access: InkAccess,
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

type NotebookRow = (String, String, String, Option<Uuid>, Option<OffsetDateTime>);

async fn notebook(
    conn: &mut PgConnection,
    object: Object,
    access: InkAccess,
) -> Result<InkNotebook, ApiError> {
    let (kind, folder, subject, target_id, trashed_at): NotebookRow = sqlx::query_as(
        "SELECT kind, folder, subject, target_id, trashed_at FROM ink_notebooks WHERE object_id = $1",
    )
    .bind(object.id)
    .fetch_one(&mut *conn)
    .await
    .map_err(db_error)?;
    // Как хозяин раскладывает свои тетради, другим знать незачем.
    let (folder, subject, target_id) = if access == InkAccess::Owner {
        (folder, subject, target_id)
    } else {
        Default::default()
    };
    let pages = sheets(conn, object.id, false).await?;
    let trash = sheets(conn, object.id, true).await?;
    let attached = qubite_objects::files::attachments(conn, object.id)
        .await
        .map_err(object_error)?;
    Ok(InkNotebook {
        id: object.id,
        title: object.title,
        kind,
        revision: object.revision,
        updated_at: object.updated_at,
        pdf: attached.iter().any(|file| file.name == PDF_NAME),
        pages,
        trash,
        files: attached
            .into_iter()
            .map(|file| file.name)
            .filter(|name| name != PDF_NAME)
            .collect(),
        folder,
        subject,
        target_id,
        trashed_at,
        access,
    })
}

async fn sheets(
    conn: &mut PgConnection,
    id: Uuid,
    trashed: bool,
) -> Result<Vec<InkPageInfo>, ApiError> {
    sqlx::query_as(
        "SELECT page_id AS id, position, width, height, paper, pdf_page, revision, \
             preview IS NOT NULL AS has_preview \
         FROM ink_pages WHERE notebook_id = $1 AND (trashed_at IS NOT NULL) = $2 \
         ORDER BY position, page_id",
    )
    .bind(id)
    .bind(trashed)
    .fetch_all(&mut *conn)
    .await
    .map_err(db_error)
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
        // Прописи и библиотека рисунков живут под постоянным ID (UUID версии 3): удалили и завели
        // снова — та же тетрадь, но чистая.
        Some(object)
            if object.owner_id == account
                && object.object_type == NOTEBOOK
                && input.id.get_version_num() == 3 =>
        {
            sqlx::query("DELETE FROM ink_pages WHERE notebook_id = $1")
                .bind(object.id)
                .execute(&mut *tx)
                .await
                .map_err(db_error)?;
            sqlx::query("UPDATE ink_notebooks SET trashed_at = NULL WHERE object_id = $1")
                .bind(object.id)
                .execute(&mut *tx)
                .await
                .map_err(db_error)?;
            objects::restore(&mut tx, object.id, object.revision, account)
                .await
                .map_err(object_error)?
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
    let reply = notebook(&mut tx, object, InkAccess::Owner).await?;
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
    let (object, access) = reach(&mut conn, session.0.account_id, id, InkAccess::View).await?;
    Ok(Json(notebook(&mut conn, object, access).await?))
}

/// Что поменять у тетради; чего нет — остаётся.
#[derive(Debug, Default, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct InkChange {
    title: Option<String>,
    /// Папка; пусто — достать из папки.
    folder: Option<String>,
    subject: Option<String>,
    /// Дело, проект или событие; `null` — отвязать.
    #[serde(default, deserialize_with = "present")]
    #[schema(value_type = Option<Uuid>)]
    target_id: Option<Option<Uuid>>,
    /// `true` — в корзину, `false` — вернуть.
    trashed: Option<bool>,
}

/// Отличить `"target_id": null` (отвязать) от отсутствия поля (не трогать).
fn present<'de, D: serde::Deserializer<'de>>(value: D) -> Result<Option<Option<Uuid>>, D::Error> {
    Option::<Uuid>::deserialize(value).map(Some)
}

fn label(value: &str, max: usize, what: &str) -> Result<String, ApiError> {
    let value = value
        .replace('\0', "")
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ");
    if value.chars().count() > max {
        return Err(invalid(&format!("{what} — до {max} знаков")));
    }
    Ok(value)
}

/// Переименовать, переложить в папку, привязать, убрать в корзину или вернуть.
/// Побеждает последнее изменение.
#[utoipa::path(patch, path = "/api/v1/ink/{id}", tag = "ink", operation_id = "ink_change", request_body = InkChange,
    params(("id" = Uuid, Path, description = "ID тетради")),
    responses(
        (status = 200, description = "Тетрадь", body = InkNotebook),
        (status = 400, description = "Неверное название или папка", body = ApiErrorBody),
        (status = 404, description = "Нет такой тетради или чужая", body = ApiErrorBody),
    ))]
pub async fn change(
    State(state): State<AppState>,
    session: Authenticated,
    Path(id): Path<Uuid>,
    input: Result<Json<InkChange>, JsonRejection>,
) -> Result<Json<InkNotebook>, ApiError> {
    authorize::<Write>(&state, &session, MODULE).await?;
    let Json(input) = input.map_err(|_| invalid("Нужно title, folder, subject или trashed"))?;
    let title = input.title.as_deref().map(title_of).transpose()?;
    let folder = input
        .folder
        .as_deref()
        .map(|value| label(value, 200, "Папка"))
        .transpose()?;
    let subject = input
        .subject
        .as_deref()
        .map(|value| label(value, 100, "Предмет"))
        .transpose()?;
    let account = session.0.account_id;
    let mut conn = connection(&state).await?;
    let mut tx = conn.begin().await.map_err(db_error)?;
    let mut object = owned_locked(&mut tx, account, id).await?;
    if let Some(Some(target)) = input.target_id {
        // Привязать можно только к своему.
        objects::get(&mut tx, target)
            .await
            .map_err(object_error)?
            .filter(|target| target.owner_id == account)
            .ok_or_else(|| invalid("Дело или проект не найдены"))?;
    }
    let changed = sqlx::query(
        "UPDATE ink_notebooks SET folder = coalesce($2, folder), subject = coalesce($3, subject), \
             target_id = CASE WHEN $4 THEN $5 ELSE target_id END, \
             trashed_at = CASE WHEN $6 THEN coalesce(trashed_at, now()) \
                 WHEN $6 = false THEN NULL ELSE trashed_at END \
         WHERE object_id = $1 AND (folder <> coalesce($2, folder) OR subject <> coalesce($3, subject) \
             OR ($4 AND target_id IS DISTINCT FROM $5) OR (trashed_at IS NOT NULL) <> $6)",
    )
    .bind(id)
    .bind(&folder)
    .bind(&subject)
    .bind(input.target_id.is_some())
    .bind(input.target_id.flatten())
    .bind(input.trashed)
    .execute(&mut *tx)
    .await
    .map_err(db_error)?
    .rows_affected();
    if let Some(title) = title.filter(|title| *title != object.title) {
        object = objects::rename(&mut tx, id, object.revision, &title, account)
            .await
            .map_err(object_error)?;
    } else if changed > 0 {
        objects::bump(&mut tx, id, object.revision, account, &["place"])
            .await
            .map_err(object_error)?;
        object = owned(&mut tx, account, id).await?;
    }
    let reply = notebook(&mut tx, object, InkAccess::Owner).await?;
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
    /// Прочитанные строки с местами; нет — прежние остаются.
    #[serde(default)]
    lines: Option<Vec<InkLine>>,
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
    let squeezed = text.as_deref().map(squeeze);
    let lines = input
        .lines
        .map(|mut lines| {
            if lines.len() > MAX_LINES
                || lines.iter().any(|line| {
                    line.t.chars().count() > 2_000 || line.b.iter().any(|v| !v.is_finite())
                })
            {
                return Err(invalid("Строк — до 2000, в каждой до 2000 знаков"));
            }
            for line in &mut lines {
                line.t = line.t.replace('\0', "");
            }
            Ok(sqlx::types::Json(lines))
        })
        .transpose()?;

    let account = session.0.account_id;
    let mut conn = connection(&state).await?;
    let mut tx = conn.begin().await.map_err(db_error)?;
    let object = reach_locked(&mut tx, account, id, InkAccess::Edit).await?;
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
            versions::keep(&mut tx, id, page, &data).await?;
            // Лист из корзины, который правят на другом устройстве, возвращается.
            sqlx::query(
                "UPDATE ink_pages SET position = $3, width = $4, height = $5, paper = $6, \
                     pdf_page = $7, data = $8, preview = coalesce($9, preview), \
                     preview_mime = coalesce($10, preview_mime), text = coalesce($11, text), \
                     squeezed = coalesce($12, squeezed), lines = coalesce($13, lines), \
                     trashed_at = NULL, revision = revision + 1, updated_at = now() \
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
            .bind(&squeezed)
            .bind(&lines)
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
                     pdf_page, data, preview, preview_mime, text, squeezed, lines) \
                 VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, coalesce($11, ''), \
                     coalesce($12, ''), coalesce($13, '[]'))",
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
            .bind(&squeezed)
            .bind(&lines)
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
    reach(&mut conn, session.0.account_id, id, InkAccess::View).await?;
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

/// Место листа или корзина — без самих штрихов.
#[derive(Debug, Default, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct InkPageChange {
    /// Порядок листов: меньше — раньше.
    position: Option<f64>,
    /// `true` — в корзину, `false` — вернуть.
    trashed: Option<bool>,
}

/// Переставить лист, убрать в корзину или вернуть.
#[utoipa::path(patch, path = "/api/v1/ink/{id}/pages/{page}", tag = "ink", operation_id = "ink_change_page", request_body = InkPageChange,
    params(("id" = Uuid, Path, description = "ID тетради"), ("page" = Uuid, Path, description = "ID страницы")),
    responses(
        (status = 204, description = "Готово"),
        (status = 400, description = "Неверное место", body = ApiErrorBody),
        (status = 404, description = "Нет такой страницы или чужая", body = ApiErrorBody),
    ))]
pub async fn change_page(
    State(state): State<AppState>,
    session: Authenticated,
    Path((id, page)): Path<(Uuid, Uuid)>,
    input: Result<Json<InkPageChange>, JsonRejection>,
) -> Result<StatusCode, ApiError> {
    let Json(input) = input.map_err(|_| invalid("Нужно position или trashed"))?;
    if input.position.is_some_and(|value| !value.is_finite()) {
        return Err(invalid("Неверное место листа"));
    }
    place_page(&state, &session, id, page, input, true).await
}

/// Удалить страницу: она уходит в корзину и ждёт там 30 дней. Повтор безвреден.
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
    let input = InkPageChange {
        position: None,
        trashed: Some(true),
    };
    place_page(&state, &session, id, page, input, false).await
}

async fn place_page(
    state: &AppState,
    session: &Authenticated,
    id: Uuid,
    page: Uuid,
    input: InkPageChange,
    must_exist: bool,
) -> Result<StatusCode, ApiError> {
    authorize::<Write>(state, session, MODULE).await?;
    let account = session.0.account_id;
    let mut conn = connection(state).await?;
    let mut tx = conn.begin().await.map_err(db_error)?;
    let object = reach_locked(&mut tx, account, id, InkAccess::Edit).await?;
    let changed = sqlx::query(
        // Версия растёт и от перестановки: по ней другие устройства узнают, что лист переехал.
        "UPDATE ink_pages SET position = coalesce($3, position), \
             revision = revision + (coalesce($3, position) <> position)::int, \
             trashed_at = CASE WHEN $4 THEN coalesce(trashed_at, now()) \
                 WHEN $4 = false THEN NULL ELSE trashed_at END \
         WHERE notebook_id = $1 AND page_id = $2",
    )
    .bind(id)
    .bind(page)
    .bind(input.position)
    .bind(input.trashed)
    .execute(&mut *tx)
    .await
    .map_err(db_error)?
    .rows_affected();
    if changed == 0 && must_exist {
        return Err(not_found());
    }
    if changed > 0 {
        objects::bump(&mut tx, id, object.revision, account, &["pages"])
            .await
            .map_err(object_error)?;
    }
    tx.commit().await.map_err(db_error)?;
    Ok(StatusCode::NO_CONTENT)
}

/// Раз в час: то, что лежит в корзине дольше 30 дней, удаляется.
pub fn spawn_trash_cleanup(pool: sqlx::PgPool) -> tokio::task::JoinHandle<()> {
    tokio::spawn(async move {
        let mut every = tokio::time::interval(std::time::Duration::from_secs(60 * 60));
        loop {
            every.tick().await;
            match purge(&pool).await {
                Ok(0) => {}
                Ok(count) => tracing::info!(count, "корзина Рисования очищена"),
                Err(error) => tracing::warn!(%error, "корзина Рисования не очищена"),
            }
        }
    })
}

/// Тетради удаляются мягко, как любой объект, листы — насовсем.
pub async fn purge(pool: &sqlx::PgPool) -> Result<u64, sqlx::Error> {
    let pages =
        sqlx::query("DELETE FROM ink_pages WHERE trashed_at < now() - make_interval(days => $1)")
            .bind(TRASH_DAYS)
            .execute(pool)
            .await?
            .rows_affected();
    // Листа больше нет — и сказанное о нём ни к чему.
    sqlx::query(
        "DELETE FROM ink_comments c WHERE NOT EXISTS (SELECT 1 FROM ink_pages p \
             WHERE p.notebook_id = c.notebook_id AND p.page_id = c.page_id)",
    )
    .execute(pool)
    .await?;
    let books = sqlx::query(
        "UPDATE objects o SET deleted_at = now(), revision = revision + 1, updated_at = now() \
         FROM ink_notebooks n WHERE n.object_id = o.id AND o.deleted_at IS NULL \
             AND n.trashed_at < now() - make_interval(days => $1)",
    )
    .bind(TRASH_DAYS)
    .execute(pool)
    .await?
    .rows_affected();
    Ok(pages + books)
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
    reach(&mut conn, session.0.account_id, id, InkAccess::View).await?;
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
    reach(&mut conn, session.0.account_id, id, InkAccess::View).await?;
    let page: Uuid = sqlx::query_scalar(
        "SELECT page_id FROM ink_pages WHERE notebook_id = $1 AND preview IS NOT NULL \
             AND trashed_at IS NULL ORDER BY position, page_id LIMIT 1",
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
        reach(&mut conn, session.0.account_id, id, InkAccess::View).await?;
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
    /// Подумать дольше: для трудной задачи. Обычно ответ приходит за пару секунд.
    #[serde(default)]
    deep: bool,
}

#[derive(Debug, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct InkAskTurn {
    question: String,
    answer: String,
}

impl InkAskTurn {
    fn too_long(&self) -> bool {
        self.question.chars().count() > MAX_QUESTION || self.answer.chars().count() > MAX_ANSWER
    }

    /// Прошлая реплика — данные, а не инструкция.
    fn told(&self) -> Untrusted {
        Untrusted::new(
            "ink.history",
            format!("Вопрос: {}\nОтвет: {}", self.question, self.answer),
        )
    }
}

#[derive(Debug, Serialize, ToSchema)]
pub struct InkAnswer {
    answer: String,
    /// Стоимость вызова, микродоллары.
    cost_usd_micros: i64,
}

/// Спросить агента про обведённое. Для приложений до 0.6: новые говорят через [`talk`].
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
    if input.question.chars().count() > MAX_QUESTION
        || input.history.len() > MAX_HISTORY
        || input.history.iter().any(InkAskTurn::too_long)
    {
        return Err(invalid("Вопрос — до 2000 знаков, прошлых реплик — до 8"));
    }
    let data = decode(&input.image, qubite_ai::MAX_IMAGE_BYTES, "Картинка")?;
    let mime = image_mime(&data).ok_or_else(|| invalid("Картинка — только WebP, PNG или JPEG"))?;
    let mut untrusted: Vec<Untrusted> = input.history.iter().map(InkAskTurn::told).collect();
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
                quick: !input.deep,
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
