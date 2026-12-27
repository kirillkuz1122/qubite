//! Общая доска (INK-010): карточки Qubite на листе — документ, дело, проект, событие.
//!
//! Лист хранит только ID и то, что карточка показывала в последний раз; свежее состояние
//! устройство берёт отсюда. «Готово» на карточке — обычная правка дела через
//! `/api/v1/sync/push` с `revision` отсюда. Другие рисунки на доске устройство знает само.

use axum::{
    Json,
    extract::{Query, State, rejection::JsonRejection},
};
use qubite_planner::{event, format_date, format_time, millis, ydoc};
use qubite_policy::Read;
use serde::{Deserialize, Serialize};
use sqlx::PgConnection;
use time::{Date, OffsetDateTime, Time};
use utoipa::{IntoParams, ToSchema};
use uuid::Uuid;

use super::{MODULE, connection, db_error, invalid};
use crate::{
    AppState,
    auth::{ApiError, ApiErrorBody, Authenticated},
    docs::readable_modules,
    modules::authorize,
};

/// Что можно положить на доску.
const KINDS: [&str; 4] = [
    "docs.page",
    "planner.task",
    "planner.project",
    "calendar.event",
];
const MAX_CARDS: usize = 200;
const FOUND: i64 = 40;
/// Повторяющееся событие показывает ближайший раз: ищем его всё дальше, дней вперёд.
const AHEAD: [i64; 3] = [8, 62, 400];
const DAY: i64 = 86_400_000;

#[derive(Debug, Deserialize, IntoParams)]
pub struct BoardQuery {
    /// Слова из названия; пусто — то, что меняли недавно.
    #[serde(default)]
    q: String,
    /// Только один вид: `docs.page`, `planner.task`, `planner.project` или `calendar.event`.
    kind: Option<String>,
}

#[derive(Debug, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct InkBoardAsk {
    /// Что лежит на листе, до 200.
    ids: Vec<Uuid>,
}

#[derive(Debug, Serialize, ToSchema)]
pub struct InkBoard {
    cards: Vec<InkCard>,
}

/// Карточка: то, что видно на листе.
#[derive(Debug, Serialize, ToSchema)]
pub struct InkCard {
    id: Uuid,
    /// `docs.page`, `planner.task`, `planner.project` или `calendar.event`.
    kind: String,
    title: String,
    /// Начало документа, заметка к делу или проекту, место события.
    note: String,
    /// С этой версией дело отмечают выполненным.
    revision: i64,
    /// Дело сделано, проект в архиве.
    done: bool,
    /// Срок дела или день события по часам Qubite: `2026-12-28`.
    date: Option<String>,
    /// `16:00`; у события на весь день и дела без времени — нет.
    time: Option<String>,
    /// Сколько дел в проекте и сколько из них сделано.
    tasks: i64,
    tasks_done: i64,
}

#[derive(sqlx::FromRow)]
struct Row {
    id: Uuid,
    kind: String,
    title: String,
    text: String,
    revision: i64,
    done: bool,
    date: Option<Date>,
    time: Option<Time>,
    tasks: i64,
    tasks_done: i64,
    repeats: bool,
}

/// `$1` — чьё, `$2` — модули, которые человеку можно читать, `$3` — пояс, если платформа
/// своего не назвала.
const SELECT: &str = "SELECT o.id, o.type AS kind, o.title, o.revision, \
         left(coalesce(d.body, t.notes, p.notes, e.place, ''), 2000) AS text, \
         coalesce(t.status = 'done', p.status = 'archived', false) AS done, \
         coalesce(t.due_date, w.starts::date) AS date, \
         coalesce(t.due_time, CASE WHEN NOT e.all_day THEN w.starts::time END) AS time, \
         coalesce(k.tasks, 0) AS tasks, coalesce(k.tasks_done, 0) AS tasks_done, \
         e.recurrence IS NOT NULL AS repeats \
     FROM objects o \
     LEFT JOIN docs_pages d ON d.object_id = o.id \
     LEFT JOIN planner_tasks t ON t.object_id = o.id \
     LEFT JOIN planner_projects p ON p.object_id = o.id \
     LEFT JOIN calendar_events e ON e.id = o.id \
     LEFT JOIN LATERAL (SELECT to_timestamp(e.starts_at / 1000.0) AT TIME ZONE coalesce( \
         (SELECT value #>> '{}' FROM platform_settings WHERE key = 'platform.timezone'), $3) AS starts) w ON true \
     LEFT JOIN LATERAL (SELECT count(*) AS tasks, count(*) FILTER (WHERE x.status = 'done') AS tasks_done \
         FROM relations r JOIN planner_tasks x ON x.object_id = r.from_id \
         JOIN objects xo ON xo.id = x.object_id AND xo.deleted_at IS NULL \
         WHERE r.to_id = p.object_id AND r.type = 'part_of' AND r.deleted_at IS NULL) k ON true \
     WHERE o.owner_id = $1 AND o.deleted_at IS NULL AND o.module_id = ANY($2)";

/// Повтор показываем ближайший, а не первый в серии.
async fn nearest(conn: &mut PgConnection, account: Uuid, row: &mut Row) -> Result<(), ApiError> {
    let failed = |error: qubite_objects::Error| {
        tracing::error!(%error, "доска: событие не читается");
        ApiError::internal()
    };
    let value = event::get(conn, account, row.id).await.map_err(failed)?;
    let now = millis(OffsetDateTime::now_utc());
    for days in AHEAD {
        let next = event::occurrences(conn, &value, now, now + days * DAY)
            .await
            .map_err(failed)?;
        if let Some((starts_at, _)) = next.first() {
            let at = event::local(conn, *starts_at).await.map_err(failed)?;
            row.date = Some(at.date());
            row.time = row.time.map(|_| at.time());
            break;
        }
    }
    Ok(())
}

async fn cards(
    conn: &mut PgConnection,
    account: Uuid,
    rows: Vec<Row>,
) -> Result<Json<InkBoard>, ApiError> {
    let mut cards = Vec::with_capacity(rows.len());
    for mut row in rows {
        if row.repeats {
            nearest(conn, account, &mut row).await?;
        }
        cards.push(InkCard {
            id: row.id,
            note: if row.kind == "calendar.event" {
                row.text
            } else {
                ydoc::preview(&row.text)
            },
            kind: row.kind,
            title: row.title,
            revision: row.revision,
            done: row.done,
            date: row.date.map(format_date),
            time: row.time.map(format_time),
            tasks: row.tasks,
            tasks_done: row.tasks_done,
        });
    }
    Ok(Json(InkBoard { cards }))
}

/// Что положить на доску: свои документы, дела, проекты и события.
#[utoipa::path(get, path = "/api/v1/ink/board", tag = "ink", operation_id = "ink_board_find", params(BoardQuery),
    responses(
        (status = 200, description = "Свежие сверху, до 40; только из открытых человеку разделов", body = InkBoard),
        (status = 400, description = "Незнакомый вид или длинный поиск", body = ApiErrorBody),
        (status = 403, description = "Нет права читать Рисование", body = ApiErrorBody),
    ))]
pub async fn find(
    State(state): State<AppState>,
    session: Authenticated,
    Query(query): Query<BoardQuery>,
) -> Result<Json<InkBoard>, ApiError> {
    authorize::<Read>(&state, &session, MODULE).await?;
    let q = query.q.replace('\0', "").trim().to_owned();
    if q.chars().count() > 200 {
        return Err(invalid("Поиск — до 200 знаков"));
    }
    let kinds = match query.kind {
        None => KINDS.map(str::to_owned).to_vec(),
        Some(kind) if KINDS.contains(&kind.as_str()) => vec![kind],
        Some(_) => return Err(invalid("Такое на доску не кладётся")),
    };
    let modules = readable_modules(&state, &session).await?;
    let account = session.0.account_id;
    let mut conn = connection(&state).await?;
    // Сделанное и архивное — в конце: на доску чаще кладут живое.
    let rows = sqlx::query_as(sqlx::AssertSqlSafe(format!(
        "{SELECT} AND o.type = ANY($4) AND position(lower($5) IN lower(o.title)) > 0 \
         ORDER BY done, o.updated_at DESC, o.id DESC LIMIT $6"
    )))
    .bind(account)
    .bind(&modules)
    .bind(qubite_planner::DEFAULT_TIMEZONE)
    .bind(&kinds)
    .bind(&q)
    .bind(FOUND)
    .fetch_all(&mut *conn)
    .await
    .map_err(db_error)?;
    cards(&mut conn, account, rows).await
}

/// Свежее состояние карточек листа. Удалённого и чужого в ответе нет.
#[utoipa::path(post, path = "/api/v1/ink/board", tag = "ink", operation_id = "ink_board", request_body = InkBoardAsk,
    responses(
        (status = 200, description = "Карточки", body = InkBoard),
        (status = 400, description = "Больше 200 карточек", body = ApiErrorBody),
        (status = 403, description = "Нет права читать Рисование", body = ApiErrorBody),
    ))]
pub async fn fresh(
    State(state): State<AppState>,
    session: Authenticated,
    input: Result<Json<InkBoardAsk>, JsonRejection>,
) -> Result<Json<InkBoard>, ApiError> {
    authorize::<Read>(&state, &session, MODULE).await?;
    let Json(input) = input.map_err(|_| invalid("Нужны ids"))?;
    if input.ids.len() > MAX_CARDS {
        return Err(invalid("За один раз — до 200 карточек"));
    }
    let modules = readable_modules(&state, &session).await?;
    let account = session.0.account_id;
    let mut conn = connection(&state).await?;
    let rows = sqlx::query_as(sqlx::AssertSqlSafe(format!(
        "{SELECT} AND o.type = ANY($4) AND o.id = ANY($5)"
    )))
    .bind(account)
    .bind(&modules)
    .bind(qubite_planner::DEFAULT_TIMEZONE)
    .bind(KINDS.map(str::to_owned).to_vec())
    .bind(&input.ids)
    .fetch_all(&mut *conn)
    .await
    .map_err(db_error)?;
    cards(&mut conn, account, rows).await
}
