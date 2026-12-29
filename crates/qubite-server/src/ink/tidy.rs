//! «Навести порядок» в рисунках: ИИ предлагает названия тетрадям с именем по умолчанию,
//! раскладывает по папкам и убирает суточные пустышки в корзину.
//!
//! Работает по кнопке (`POST /api/v1/ink/tidy/run`) и сам в фоне через 10 минут без правок
//! (`when_done`), раз на версию тетради. Действия в режиме `auto` пишутся в ленту Агента
//! с причиной и откатом; применённое целиком откатывается через `POST /api/v1/ink/tidy/undo`.

use std::{
    collections::{HashMap, HashSet},
    time::Duration,
};

use axum::{
    Json,
    extract::{State, rejection::JsonRejection},
    http::StatusCode,
};
use qubite_ai::{AiRequest, Untrusted};
use qubite_objects::objects;
use qubite_policy::{ModuleId, Read, Subject, UseAi, Write};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use sqlx::{Connection, PgConnection, PgPool};
use time::OffsetDateTime;
use utoipa::ToSchema;
use uuid::Uuid;

use super::{
    MODULE, NOTEBOOK, PDF_NAME, connection, db_error, invalid, label, object_error, title_of,
};
use crate::{
    AppState,
    auth::{ApiError, ApiErrorBody, Authenticated},
    modules::authorize,
};

/// Задача AI-шлюза для разбора тетрадей.
pub const TIDY_TASK: &str = "ink.tidy";

/// Через сколько тишины после правки фоновый разбор считает, что человек закончил рисовать.
const IDLE_MINUTES: i64 = 10;
/// Возраст пустой тетради, прежде чем её можно предложить убрать в корзину.
const EMPTY_HOURS: i64 = 24;
/// Сколько тетрадей разбираем за один вызов модели.
const MAX_BATCH: usize = 25;
/// Сколько знаков текста одной тетради отдаём модели.
const MAX_SNIPPET_CHARS: usize = 800;
/// Верхний предел разжатия заголовка QINK при проверке пустоты листа.
const MAX_QINK_HEAD: usize = 64 * 1024;

const TIDY_PROMPT: &str = "Ты — Нейт, помощник Qubite, который наводит порядок в тетрадях и \
черновиках школьника. Тебе дан JSON со списком существующих папок (`folders`) и тетрадей \
(`notebooks`: id, title, needs_title, needs_folder, text). Верни ТОЛЬКО JSON без пояснений и без \
``` вида: {\"items\":[{\"notebook_id\":\"uuid\",\"title\":\"...\",\"title_why\":\"...\",\
\"folder\":\"...\",\"folder_why\":\"...\"}]}. Правила: \
1) `title` заполняй ТОЛЬКО когда `needs_title` = true и по `text` понятно содержание: 2–5 слов, \
предмет впереди если очевиден (например «Физика: закон Ома»); если по тексту неясно — не пиши `title`. \
2) `folder` заполняй ТОЛЬКО когда `needs_folder` = true: прежде всего бери из существующих `folders`; \
новую папку предлагай, только если к ней относятся хотя бы ДВЕ тетради из списка. \
3) `title_why` и `folder_why` — короткая фраза по-русски (до 120 знаков), почему именно так.";

/// Режим для каждого вида порядка.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, ToSchema)]
#[serde(rename_all = "snake_case")]
pub enum TidyMode {
    Auto,
    Ask,
    Off,
}

impl TidyMode {
    fn as_str(self) -> &'static str {
        match self {
            Self::Auto => "auto",
            Self::Ask => "ask",
            Self::Off => "off",
        }
    }

    fn from_db(value: &str) -> Self {
        match value {
            "auto" => Self::Auto,
            "off" => Self::Off,
            _ => Self::Ask,
        }
    }
}

/// Настройки «Порядок в рисунках».
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct TidySettings {
    pub titles: TidyMode,
    pub folders: TidyMode,
    pub empties: TidyMode,
    pub when_done: bool,
}

impl Default for TidySettings {
    fn default() -> Self {
        Self {
            titles: TidyMode::Auto,
            folders: TidyMode::Ask,
            empties: TidyMode::Ask,
            when_done: true,
        }
    }
}

/// Что предлагается сделать с тетрадью.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize, ToSchema)]
#[serde(rename_all = "snake_case")]
pub enum TidyKind {
    Title,
    Folder,
    Trash,
}

impl TidyKind {
    fn as_str(self) -> &'static str {
        match self {
            Self::Title => "title",
            Self::Folder => "folder",
            Self::Trash => "trash",
        }
    }

    fn from_db(value: &str) -> Self {
        match value {
            "title" => Self::Title,
            "folder" => Self::Folder,
            _ => Self::Trash,
        }
    }
}

/// Одно предложение порядка.
#[derive(Debug, Clone, Serialize, Deserialize, ToSchema)]
pub struct TidyItem {
    pub id: Uuid,
    pub notebook_id: Uuid,
    pub kind: TidyKind,
    pub from: String,
    pub to: String,
    pub why: String,
}

/// Состояние порядка: настройки и ожидающие предложения.
#[derive(Debug, Serialize, ToSchema)]
pub struct TidyView {
    pub settings: TidySettings,
    pub items: Vec<TidyItem>,
}

/// Сохранение настроек порядка.
#[derive(Debug, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct TidySettingsBody {
    pub settings: TidySettings,
}

/// Итог проверки сейчас (`POST /api/v1/ink/tidy/run`).
#[derive(Debug, Serialize, ToSchema)]
pub struct TidyRunResponse {
    pub settings: TidySettings,
    pub items: Vec<TidyItem>,
    /// Сколько правок сразу применилось в режиме `auto`.
    pub applied: usize,
    /// Пакет для отката, если что-то применилось в режиме `auto`.
    pub batch: Option<Uuid>,
}

/// Выбранный пункт для применения; `to` — поправленное человеком название или папка.
#[derive(Debug, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct TidyApplyPick {
    pub id: Uuid,
    #[serde(default)]
    pub to: Option<String>,
}

#[derive(Debug, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct TidyApplyBody {
    pub items: Vec<TidyApplyPick>,
}

#[derive(Debug, Serialize, ToSchema)]
pub struct TidyApplyResponse {
    pub batch: Uuid,
    pub applied: usize,
}

#[derive(Debug, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct TidyUndoBody {
    pub batch: Uuid,
}

#[derive(Debug, Serialize, ToSchema)]
pub struct TidyUndoResponse {
    pub reverted: usize,
}

#[derive(Debug, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct TidySkipBody {
    pub ids: Vec<Uuid>,
}

// ------------------------------------------------------------ HTTP-обработчики

/// Настройки «Порядок в рисунках» и накопленные предложения.
#[utoipa::path(get, path = "/api/v1/ink/tidy", tag = "ink", operation_id = "ink_tidy_get",
    responses(
        (status = 200, description = "Настройки и предложения", body = TidyView),
        (status = 403, description = "Нет права читать Рисование", body = ApiErrorBody),
    ))]
pub async fn get(
    State(state): State<AppState>,
    session: Authenticated,
) -> Result<Json<TidyView>, ApiError> {
    authorize::<Read>(&state, &session, MODULE).await?;
    let mut conn = connection(&state).await?;
    let settings = load_settings(&mut conn, session.0.account_id).await?;
    let items = load_items(&mut conn, session.0.account_id).await?;
    Ok(Json(TidyView { settings, items }))
}

/// Сохранить настройки «Порядок в рисунках».
#[utoipa::path(put, path = "/api/v1/ink/tidy", tag = "ink", operation_id = "ink_tidy_put",
    request_body = TidySettingsBody,
    responses(
        (status = 200, description = "Сохранено", body = TidySettings),
        (status = 400, description = "Неверные настройки", body = ApiErrorBody),
        (status = 403, description = "Нет права менять Рисование", body = ApiErrorBody),
    ))]
pub async fn save_settings(
    State(state): State<AppState>,
    session: Authenticated,
    input: Result<Json<TidySettingsBody>, JsonRejection>,
) -> Result<Json<TidySettings>, ApiError> {
    authorize::<Write>(&state, &session, MODULE).await?;
    let Json(input) = input.map_err(|_| invalid("Нужны настройки settings"))?;
    let s = input.settings;
    let mut conn = connection(&state).await?;
    sqlx::query(
        "INSERT INTO ink_tidy_settings (account_id, titles, folders, empties, when_done, updated_at) \
         VALUES ($1, $2, $3, $4, $5, now()) \
         ON CONFLICT (account_id) DO UPDATE SET \
             titles = EXCLUDED.titles, \
             folders = EXCLUDED.folders, \
             empties = EXCLUDED.empties, \
             when_done = EXCLUDED.when_done, \
             updated_at = now()",
    )
    .bind(session.0.account_id)
    .bind(s.titles.as_str())
    .bind(s.folders.as_str())
    .bind(s.empties.as_str())
    .bind(s.when_done)
    .execute(&mut *conn)
    .await
    .map_err(db_error)?;
    Ok(Json(s))
}

/// Посмотреть тетради прямо сейчас: `auto` применяется сразу, `ask` остаётся в списке.
#[utoipa::path(post, path = "/api/v1/ink/tidy/run", tag = "ink", operation_id = "ink_tidy_run",
    responses(
        (status = 200, description = "Итог разбора", body = TidyRunResponse),
        (status = 403, description = "Нет доступа к Рисованию или AI", body = ApiErrorBody),
    ))]
pub async fn run(
    State(state): State<AppState>,
    session: Authenticated,
) -> Result<Json<TidyRunResponse>, ApiError> {
    authorize::<Write>(&state, &session, MODULE).await?;
    let ai_auth = authorize::<UseAi>(&state, &session, MODULE).await.ok();
    let result = run_for_account(
        &state,
        session.0.account_id,
        ai_auth,
        false,
        Duration::from_secs(EMPTY_HOURS as u64 * 3600),
    )
    .await?;
    Ok(Json(result))
}

/// Принять выбранные предложения (можно поправить название или папку прямо в списке).
#[utoipa::path(post, path = "/api/v1/ink/tidy/apply", tag = "ink", operation_id = "ink_tidy_apply",
    request_body = TidyApplyBody,
    responses(
        (status = 200, description = "Применено; по batch можно вернуть всё", body = TidyApplyResponse),
        (status = 400, description = "Пустой список или неверное значение", body = ApiErrorBody),
        (status = 403, description = "Нет права менять Рисование", body = ApiErrorBody),
    ))]
pub async fn apply(
    State(state): State<AppState>,
    session: Authenticated,
    input: Result<Json<TidyApplyBody>, JsonRejection>,
) -> Result<Json<TidyApplyResponse>, ApiError> {
    authorize::<Write>(&state, &session, MODULE).await?;
    let Json(input) = input.map_err(|_| invalid("Нужен список items"))?;
    if input.items.is_empty() || input.items.len() > 200 {
        return Err(invalid("Нужно от 1 до 200 предложений"));
    }
    let account = session.0.account_id;
    let ids: Vec<Uuid> = input.items.iter().map(|pick| pick.id).collect();
    let overrides: HashMap<Uuid, Option<String>> = input
        .items
        .into_iter()
        .map(|pick| (pick.id, pick.to))
        .collect();

    let mut conn = connection(&state).await?;
    let rows: Vec<StoredItem> = sqlx::query_as(
        "SELECT id, notebook_id, kind, from_value, to_value, why, revision \
         FROM ink_tidy_items WHERE account_id = $1 AND id = ANY($2)",
    )
    .bind(account)
    .bind(&ids)
    .fetch_all(&mut *conn)
    .await
    .map_err(db_error)?;
    if rows.is_empty() {
        return Err(ApiError::new(
            StatusCode::NOT_FOUND,
            "not_found",
            "Выбранных предложений больше нет",
        ));
    }

    let mut actions = Vec::with_capacity(rows.len());
    for row in rows {
        let kind = TidyKind::from_db(&row.kind);
        let target = match (kind, overrides.get(&row.id).and_then(|v| v.as_deref())) {
            (TidyKind::Title, Some(custom)) => title_of(custom)?,
            (TidyKind::Title, None) => title_of(&row.to_value)?,
            (TidyKind::Folder, Some(custom)) => {
                let folder = label(custom, 200, "Папка")?;
                if folder.is_empty() {
                    return Err(invalid("Название папки не может быть пустым"));
                }
                folder
            }
            (TidyKind::Folder, None) => label(&row.to_value, 200, "Папка")?,
            (TidyKind::Trash, _) => String::new(),
        };
        actions.push(PendingApply {
            item_id: Some(row.id),
            notebook_id: row.notebook_id,
            revision: row.revision,
            kind,
            to: target,
            why: row.why,
        });
    }
    drop(conn);

    let (batch, applied) = apply_batch(state.db.pool(), account, &actions, false, None).await?;
    Ok(Json(TidyApplyResponse { batch, applied }))
}

/// Вернуть всё, что сделал пакет разбора (`batch`).
#[utoipa::path(post, path = "/api/v1/ink/tidy/undo", tag = "ink", operation_id = "ink_tidy_undo",
    request_body = TidyUndoBody,
    responses(
        (status = 200, description = "Возвращено", body = TidyUndoResponse),
        (status = 404, description = "Пакет не найден", body = ApiErrorBody),
        (status = 409, description = "Уже возвращено", body = ApiErrorBody),
    ))]
pub async fn undo(
    State(state): State<AppState>,
    session: Authenticated,
    input: Result<Json<TidyUndoBody>, JsonRejection>,
) -> Result<Json<TidyUndoResponse>, ApiError> {
    authorize::<Write>(&state, &session, MODULE).await?;
    let Json(input) = input.map_err(|_| invalid("Нужен batch"))?;
    let account = session.0.account_id;
    let mut conn = connection(&state).await?;
    let row: Option<(Option<Uuid>, Option<OffsetDateTime>)> = sqlx::query_as(
        "SELECT agent_batch, reverted_at FROM ink_tidy_batches \
         WHERE batch_id = $1 AND account_id = $2",
    )
    .bind(input.batch)
    .bind(account)
    .fetch_optional(&mut *conn)
    .await
    .map_err(db_error)?;
    let Some((agent_batch, reverted_at)) = row else {
        return Err(ApiError::new(
            StatusCode::NOT_FOUND,
            "not_found",
            "Пакет разбора не найден",
        ));
    };
    if reverted_at.is_some() {
        return Err(ApiError::new(
            StatusCode::CONFLICT,
            "already_reverted",
            "Этот пакет уже откатили",
        ));
    }
    let steps: Vec<BatchStepRow> = sqlx::query_as(
        "SELECT notebook_id, kind, from_value, before_trash \
         FROM ink_tidy_batch_steps WHERE batch_id = $1 ORDER BY id DESC",
    )
    .bind(input.batch)
    .fetch_all(&mut *conn)
    .await
    .map_err(db_error)?;
    drop(conn);

    // Если пакет писался в ленту Агента — откатываем строго через неё, чтобы уже отменённый
    // в ленте Агента пакет не откатился повторно поверх новых правок человека.
    let mut reverted = 0usize;
    let mut reverted_via_agent = false;
    if let Some(agent_batch) = agent_batch {
        let who = qubite_agent::Who::owner(account, Some(session.0.id));
        match qubite_agent::revert_batch(state.db.pool(), &who, agent_batch, true).await {
            Ok(qubite_agent::RevertOutcome::Reverted { actions }) => {
                reverted = actions.len();
                reverted_via_agent = true;
            }
            Err(qubite_agent::Error::NotRevertible(_)) => {
                let mut conn = connection(&state).await?;
                let _ = sqlx::query(
                    "UPDATE ink_tidy_batches SET reverted_at = coalesce(reverted_at, now()) \
                     WHERE batch_id = $1 AND account_id = $2",
                )
                .bind(input.batch)
                .bind(account)
                .execute(&mut *conn)
                .await;
                return Err(ApiError::new(
                    StatusCode::CONFLICT,
                    "already_reverted",
                    "Этот пакет уже откатили",
                ));
            }
            Ok(qubite_agent::RevertOutcome::Conflict { .. }) => {
                return Err(ApiError::new(
                    StatusCode::CONFLICT,
                    "conflict",
                    "Тетради изменились после разбора",
                ));
            }
            Err(qubite_agent::Error::Denied(_)) => {
                return Err(ApiError::new(
                    StatusCode::FORBIDDEN,
                    "forbidden",
                    "Нет права откатить действия агента",
                ));
            }
            Err(error) => {
                tracing::error!(%error, batch = %input.batch, "порядок: ошибка отката через агента");
                return Err(ApiError::internal());
            }
        }
    }

    let mut conn = connection(&state).await?;
    let mut tx = conn.begin().await.map_err(db_error)?;
    let locked: Option<Option<OffsetDateTime>> = sqlx::query_scalar(
        "SELECT reverted_at FROM ink_tidy_batches WHERE batch_id = $1 AND account_id = $2 FOR UPDATE",
    )
    .bind(input.batch)
    .bind(account)
    .fetch_optional(&mut *tx)
    .await
    .map_err(db_error)?;
    if matches!(locked, Some(Some(_))) {
        return Err(ApiError::new(
            StatusCode::CONFLICT,
            "already_reverted",
            "Этот пакет уже откатили",
        ));
    }
    if !reverted_via_agent {
        for step in &steps {
            let Some(object) = super::find_locked(&mut tx, account, step.notebook_id).await? else {
                continue;
            };
            match TidyKind::from_db(&step.kind) {
                TidyKind::Title => {
                    if object.title != step.from_value {
                        objects::rename(
                            &mut tx,
                            object.id,
                            object.revision,
                            &step.from_value,
                            account,
                        )
                        .await
                        .map_err(object_error)?;
                    }
                    reverted += 1;
                }
                TidyKind::Folder => {
                    sqlx::query("UPDATE ink_notebooks SET folder = $2 WHERE object_id = $1")
                        .bind(object.id)
                        .bind(&step.from_value)
                        .execute(&mut *tx)
                        .await
                        .map_err(db_error)?;
                    objects::bump(&mut tx, object.id, object.revision, account, &["place"])
                        .await
                        .map_err(object_error)?;
                    reverted += 1;
                }
                TidyKind::Trash => {
                    sqlx::query("UPDATE ink_notebooks SET trashed_at = $2 WHERE object_id = $1")
                        .bind(object.id)
                        .bind(step.before_trash)
                        .execute(&mut *tx)
                        .await
                        .map_err(db_error)?;
                    objects::bump(&mut tx, object.id, object.revision, account, &["place"])
                        .await
                        .map_err(object_error)?;
                    reverted += 1;
                }
            }
        }
    }
    sqlx::query("UPDATE ink_tidy_batches SET reverted_at = now() WHERE batch_id = $1")
        .bind(input.batch)
        .execute(&mut *tx)
        .await
        .map_err(db_error)?;
    tx.commit().await.map_err(db_error)?;
    Ok(Json(TidyUndoResponse { reverted }))
}

/// Отклонить предложения: больше не показывать их, пока тетрадь не изменится.
#[utoipa::path(post, path = "/api/v1/ink/tidy/skip", tag = "ink", operation_id = "ink_tidy_skip",
    request_body = TidySkipBody,
    responses(
        (status = 204, description = "Пропущено"),
        (status = 400, description = "Пустой список", body = ApiErrorBody),
        (status = 403, description = "Нет права менять Рисование", body = ApiErrorBody),
    ))]
pub async fn skip(
    State(state): State<AppState>,
    session: Authenticated,
    input: Result<Json<TidySkipBody>, JsonRejection>,
) -> Result<StatusCode, ApiError> {
    authorize::<Write>(&state, &session, MODULE).await?;
    let Json(input) = input.map_err(|_| invalid("Нужен список ids"))?;
    if input.ids.is_empty() || input.ids.len() > 200 {
        return Err(invalid("Нужно от 1 до 200 идентификаторов"));
    }
    let account = session.0.account_id;
    let mut conn = connection(&state).await?;
    let mut tx = conn.begin().await.map_err(db_error)?;
    let rows: Vec<(Uuid, Uuid, String, i64)> = sqlx::query_as(
        "DELETE FROM ink_tidy_items \
         WHERE account_id = $1 AND id = ANY($2) \
         RETURNING id, notebook_id, kind, revision",
    )
    .bind(account)
    .bind(&input.ids)
    .fetch_all(&mut *tx)
    .await
    .map_err(db_error)?;
    for (_, notebook_id, kind, revision) in rows {
        sqlx::query(
            "INSERT INTO ink_tidy_skips (account_id, notebook_id, kind, revision, skipped_at) \
             VALUES ($1, $2, $3, $4, now()) \
             ON CONFLICT (account_id, notebook_id, kind) DO UPDATE SET \
                 revision = EXCLUDED.revision, skipped_at = now()",
        )
        .bind(account)
        .bind(notebook_id)
        .bind(kind)
        .bind(revision)
        .execute(&mut *tx)
        .await
        .map_err(db_error)?;
    }
    tx.commit().await.map_err(db_error)?;
    Ok(StatusCode::NO_CONTENT)
}

// ------------------------------------------------------------ разбор и фоновый цикл

/// Фоновый цикл: каждые 2 минуты проверяет тетради, которые не трогали >= 10 минут,
/// у аккаунтов с включённым «Разбирать, когда закончил рисовать».
pub fn spawn_tidy_loop(state: AppState) -> tokio::task::JoinHandle<()> {
    tokio::spawn(async move {
        tokio::time::sleep(Duration::from_secs(30)).await;
        let mut every = tokio::time::interval(Duration::from_secs(120));
        loop {
            every.tick().await;
            if let Err(error) = sweep_idle(&state).await {
                tracing::warn!(%error, "Рисование: фоновый разбор не удался");
            }
        }
    })
}

async fn sweep_idle(state: &AppState) -> Result<(), sqlx::Error> {
    let accounts: Vec<Uuid> = sqlx::query_scalar(
        "SELECT DISTINCT o.owner_id \
         FROM objects o \
         JOIN ink_notebooks n ON n.object_id = o.id \
         LEFT JOIN ink_tidy_settings s ON s.account_id = o.owner_id \
         LEFT JOIN ink_tidy_seen seen ON seen.account_id = o.owner_id AND seen.notebook_id = o.id \
         WHERE o.type = $1 AND o.deleted_at IS NULL AND n.trashed_at IS NULL \
           AND coalesce(s.when_done, true) = true \
           AND o.updated_at <= now() - make_interval(mins => $2) \
           AND coalesce(seen.revision, 0) < o.revision \
         LIMIT 20",
    )
    .bind(NOTEBOOK)
    .bind(IDLE_MINUTES as i32)
    .fetch_all(state.db.pool())
    .await?;

    let Ok(module) = ModuleId::new(MODULE) else {
        return Ok(());
    };
    for account in accounts {
        let subject = Subject::account(account, None);
        if qubite_policy::decide::<Write>(state.db.pool(), &subject, &module)
            .await
            .is_err()
        {
            continue;
        }
        let ai_auth = qubite_policy::decide::<UseAi>(state.db.pool(), &subject, &module)
            .await
            .ok();
        if let Err(error) = run_for_account(
            state,
            account,
            ai_auth,
            true,
            Duration::from_secs(EMPTY_HOURS as u64 * 3600),
        )
        .await
        {
            tracing::debug!(%account, ?error, "Рисование: фоновый разбор аккаунта пропущен");
        }
    }
    Ok(())
}

#[derive(sqlx::FromRow)]
struct StoredItem {
    id: Uuid,
    notebook_id: Uuid,
    kind: String,
    from_value: String,
    to_value: String,
    why: String,
    revision: i64,
}

#[derive(sqlx::FromRow)]
struct BatchStepRow {
    notebook_id: Uuid,
    kind: String,
    from_value: String,
    before_trash: Option<OffsetDateTime>,
}

#[derive(sqlx::FromRow)]
struct NotebookCandidate {
    id: Uuid,
    title: String,
    folder: String,
    revision: i64,
    updated_at: OffsetDateTime,
    has_pdf: bool,
}

#[derive(sqlx::FromRow)]
struct PageBlob {
    notebook_id: Uuid,
    text: String,
    data: Vec<u8>,
}

struct PendingApply {
    item_id: Option<Uuid>,
    notebook_id: Uuid,
    revision: i64,
    kind: TidyKind,
    to: String,
    why: String,
}

struct Proposal {
    notebook_id: Uuid,
    revision: i64,
    kind: TidyKind,
    from: String,
    to: String,
    why: String,
}

async fn load_settings(conn: &mut PgConnection, account: Uuid) -> Result<TidySettings, ApiError> {
    let row: Option<(String, String, String, bool)> = sqlx::query_as(
        "SELECT titles, folders, empties, when_done FROM ink_tidy_settings WHERE account_id = $1",
    )
    .bind(account)
    .fetch_optional(&mut *conn)
    .await
    .map_err(db_error)?;
    Ok(match row {
        Some((titles, folders, empties, when_done)) => TidySettings {
            titles: TidyMode::from_db(&titles),
            folders: TidyMode::from_db(&folders),
            empties: TidyMode::from_db(&empties),
            when_done,
        },
        None => TidySettings::default(),
    })
}

async fn load_items(conn: &mut PgConnection, account: Uuid) -> Result<Vec<TidyItem>, ApiError> {
    // Показываем только актуальные предложения для живых, не удалённых в корзину тетрадей.
    let rows: Vec<StoredItem> = sqlx::query_as(
        "SELECT i.id, i.notebook_id, i.kind, i.from_value, i.to_value, i.why, i.revision \
         FROM ink_tidy_items i \
         JOIN objects o ON o.id = i.notebook_id \
         JOIN ink_notebooks n ON n.object_id = i.notebook_id \
         WHERE i.account_id = $1 AND o.owner_id = $1 \
           AND o.deleted_at IS NULL AND n.trashed_at IS NULL \
           AND i.revision = o.revision \
         ORDER BY i.created_at DESC",
    )
    .bind(account)
    .fetch_all(&mut *conn)
    .await
    .map_err(db_error)?;
    Ok(rows
        .into_iter()
        .map(|row| TidyItem {
            id: row.id,
            notebook_id: row.notebook_id,
            kind: TidyKind::from_db(&row.kind),
            from: row.from_value,
            to: row.to_value,
            why: row.why,
        })
        .collect())
}

/// Основной движок разбора для одного аккаунта.
pub async fn run_for_account(
    state: &AppState,
    account: Uuid,
    ai_auth: Option<qubite_policy::Authorized<UseAi>>,
    only_idle: bool,
    empty_age: Duration,
) -> Result<TidyRunResponse, ApiError> {
    let mut conn = connection(state).await?;
    let settings = load_settings(&mut conn, account).await?;
    if settings.titles == TidyMode::Off
        && settings.folders == TidyMode::Off
        && settings.empties == TidyMode::Off
    {
        let items = load_items(&mut conn, account).await?;
        return Ok(TidyRunResponse {
            settings,
            items,
            applied: 0,
            batch: None,
        });
    }

    let idle_secs = if only_idle { IDLE_MINUTES * 60 } else { 0 };
    let books: Vec<NotebookCandidate> = sqlx::query_as(
        "SELECT o.id, o.title, n.folder, o.revision, o.updated_at, \
             EXISTS (SELECT 1 FROM attachments a WHERE a.object_id = o.id AND a.name = $2) AS has_pdf \
         FROM objects o \
         JOIN ink_notebooks n ON n.object_id = o.id \
         LEFT JOIN ink_tidy_seen seen ON seen.account_id = $1 AND seen.notebook_id = o.id \
         WHERE o.owner_id = $1 AND o.type = $3 AND o.deleted_at IS NULL AND n.trashed_at IS NULL \
           AND ($4 = 0 OR o.updated_at <= now() - make_interval(secs => $4)) \
           AND ($4 = 0 OR coalesce(seen.revision, 0) < o.revision) \
         ORDER BY o.updated_at DESC \
         LIMIT 200",
    )
    .bind(account)
    .bind(PDF_NAME)
    .bind(NOTEBOOK)
    .bind(idle_secs as f64)
    .fetch_all(&mut *conn)
    .await
    .map_err(db_error)?;

    // Служебные тетради («Мой почерк», «Библиотека рисунков») имеют UUID версии 3 — их не трогаем.
    let books: Vec<NotebookCandidate> = books
        .into_iter()
        .filter(|book| book.id.get_version_num() != 3)
        .collect();

    let existing_folders: Vec<String> = sqlx::query_scalar(
        "SELECT DISTINCT n.folder \
         FROM ink_notebooks n JOIN objects o ON o.id = n.object_id \
         WHERE o.owner_id = $1 AND o.deleted_at IS NULL AND n.trashed_at IS NULL AND n.folder <> '' \
         ORDER BY n.folder",
    )
    .bind(account)
    .fetch_all(&mut *conn)
    .await
    .map_err(db_error)?;

    let skip_rows: Vec<(Uuid, String, i64)> = sqlx::query_as(
        "SELECT notebook_id, kind, revision FROM ink_tidy_skips WHERE account_id = $1",
    )
    .bind(account)
    .fetch_all(&mut *conn)
    .await
    .map_err(db_error)?;
    let skips: HashMap<(Uuid, TidyKind), i64> = skip_rows
        .into_iter()
        .map(|(id, kind, rev)| ((id, TidyKind::from_db(&kind)), rev))
        .collect();

    let book_ids: Vec<Uuid> = books.iter().map(|b| b.id).collect();
    let pages: Vec<PageBlob> = if book_ids.is_empty() {
        Vec::new()
    } else {
        sqlx::query_as(
            "SELECT notebook_id, text, data FROM ink_pages \
             WHERE notebook_id = ANY($1) AND trashed_at IS NULL \
             ORDER BY notebook_id, position, page_id",
        )
        .bind(&book_ids)
        .fetch_all(&mut *conn)
        .await
        .map_err(db_error)?
    };
    drop(conn);

    let mut pages_by_book: HashMap<Uuid, Vec<&PageBlob>> = HashMap::new();
    for page in &pages {
        pages_by_book
            .entry(page.notebook_id)
            .or_default()
            .push(page);
    }

    let now = OffsetDateTime::now_utc();
    let empty_cutoff = now - time::Duration::seconds(empty_age.as_secs() as i64);

    let mut proposals: Vec<Proposal> = Vec::new();
    let mut ai_candidates: Vec<(&NotebookCandidate, bool, bool, String)> = Vec::new();
    let mut checked_revs: Vec<(Uuid, i64)> = Vec::new();

    for book in &books {
        let book_pages = pages_by_book
            .get(&book.id)
            .map(Vec::as_slice)
            .unwrap_or(&[]);
        let combined_text: String = book_pages
            .iter()
            .map(|p| p.text.trim())
            .filter(|t| !t.is_empty())
            .collect::<Vec<_>>()
            .join("\n");
        let is_empty = !book.has_pdf
            && combined_text.is_empty()
            && book_pages.iter().all(|p| qink_is_empty(&p.data));

        if is_empty {
            if settings.empties != TidyMode::Off && book.updated_at > empty_cutoff {
                // Молодую пустышку (< 24 ч) в `ink_tidy_seen` не пишем, чтобы проверить снова позже.
                continue;
            }
            checked_revs.push((book.id, book.revision));
            if settings.empties != TidyMode::Off
                && skips.get(&(book.id, TidyKind::Trash)).copied().unwrap_or(0) < book.revision
            {
                proposals.push(Proposal {
                    notebook_id: book.id,
                    revision: book.revision,
                    kind: TidyKind::Trash,
                    from: book.title.clone(),
                    to: String::new(),
                    why: "Пустой лист старше суток — без штрихов и текста".into(),
                });
            }
            continue;
        }

        let needs_title = settings.titles != TidyMode::Off
            && is_default_title(&book.title)
            && !combined_text.is_empty()
            && skips.get(&(book.id, TidyKind::Title)).copied().unwrap_or(0) < book.revision;
        let needs_folder = settings.folders != TidyMode::Off
            && book.folder.is_empty()
            && (!combined_text.is_empty() || !is_default_title(&book.title))
            && skips
                .get(&(book.id, TidyKind::Folder))
                .copied()
                .unwrap_or(0)
                < book.revision;

        if needs_title || needs_folder {
            // Кандидатов сверх лимита `MAX_BATCH` оставляем непроверенными для следующего прохода.
            if ai_candidates.len() < MAX_BATCH {
                let snippet: String = combined_text.chars().take(MAX_SNIPPET_CHARS).collect();
                ai_candidates.push((book, needs_title, needs_folder, snippet));
                if ai_auth.is_some() {
                    checked_revs.push((book.id, book.revision));
                }
            }
        } else {
            checked_revs.push((book.id, book.revision));
        }
    }

    let mut ai_call_id = None;
    if !ai_candidates.is_empty()
        && let Some(auth) = ai_auth
    {
        let payload = json!({
            "folders": existing_folders,
            "notebooks": ai_candidates.iter().map(|(book, needs_title, needs_folder, snippet)| json!({
                "id": book.id,
                "title": book.title,
                "needs_title": needs_title,
                "needs_folder": needs_folder,
                "text": snippet,
            })).collect::<Vec<_>>(),
        });
        let model = state.ai.model_for(TIDY_TASK).await?;
        let request = AiRequest {
            request_id: format!("ink.tidy:{}", Uuid::now_v7()),
            model,
            prompt: TIDY_PROMPT.to_owned(),
            untrusted: vec![Untrusted::new("ink.tidy", payload.to_string())],
            input_tokens: 0,
            max_output_tokens: 4_000,
            job_id: None,
            quick: true,
        };
        let reply = state.ai.complete(&auth, request).await?;
        ai_call_id = Some(reply.call_id);
        let parsed = parse_ai_proposals(&reply.text, &ai_candidates, &existing_folders);
        proposals.extend(parsed);
    }

    // Разделяем на `auto` (делаем сразу) и `ask` (кладём в список предложений).
    let mut auto_actions: Vec<PendingApply> = Vec::new();
    let mut ask_items: Vec<Proposal> = Vec::new();
    for proposal in proposals {
        let mode = match proposal.kind {
            TidyKind::Title => settings.titles,
            TidyKind::Folder => settings.folders,
            TidyKind::Trash => settings.empties,
        };
        match mode {
            TidyMode::Auto => auto_actions.push(PendingApply {
                item_id: None,
                notebook_id: proposal.notebook_id,
                revision: proposal.revision,
                kind: proposal.kind,
                to: proposal.to,
                why: proposal.why,
            }),
            TidyMode::Ask => ask_items.push(proposal),
            TidyMode::Off => {}
        }
    }

    let (batch, applied) = if auto_actions.is_empty() {
        (None, 0)
    } else {
        let (batch, count) =
            apply_batch(state.db.pool(), account, &auto_actions, true, ai_call_id).await?;
        (if count > 0 { Some(batch) } else { None }, count)
    };
    let auto_bumped: HashSet<Uuid> = if applied > 0 {
        auto_actions.iter().map(|a| a.notebook_id).collect()
    } else {
        HashSet::new()
    };
    let auto_skipped: HashSet<Uuid> = if !auto_actions.is_empty() && applied == 0 {
        auto_actions.iter().map(|a| a.notebook_id).collect()
    } else {
        HashSet::new()
    };

    let mut conn = connection(state).await?;
    let mut tx = conn.begin().await.map_err(db_error)?;
    for item in &ask_items {
        // Если для этой же тетради только что авто-применилось название, берём обновлённую версию.
        let item_rev = if auto_bumped.contains(&item.notebook_id) {
            sqlx::query_scalar::<_, i64>("SELECT revision FROM objects WHERE id = $1")
                .bind(item.notebook_id)
                .fetch_optional(&mut *tx)
                .await
                .map_err(db_error)?
                .unwrap_or(item.revision)
        } else {
            item.revision
        };
        sqlx::query(
            "INSERT INTO ink_tidy_items (id, account_id, notebook_id, kind, from_value, to_value, why, revision) \
             VALUES ($1, $2, $3, $4, $5, $6, $7, $8) \
             ON CONFLICT (account_id, notebook_id, kind) DO UPDATE SET \
                 from_value = EXCLUDED.from_value, \
                 to_value = EXCLUDED.to_value, \
                 why = EXCLUDED.why, \
                 revision = EXCLUDED.revision, \
                 created_at = now()",
        )
        .bind(Uuid::now_v7())
        .bind(account)
        .bind(item.notebook_id)
        .bind(item.kind.as_str())
        .bind(&item.from)
        .bind(&item.to)
        .bind(&item.why)
        .bind(item_rev)
        .execute(&mut *tx)
        .await
        .map_err(db_error)?;
    }
    // Запоминаем разобранную версию (для авто-применённых версия выросла — перечитываем актуальную).
    for (book_id, _) in &checked_revs {
        if auto_skipped.contains(book_id) {
            continue;
        }
        sqlx::query(
            "INSERT INTO ink_tidy_seen (account_id, notebook_id, revision, checked_at) \
             SELECT $1, o.id, o.revision, now() FROM objects o WHERE o.id = $2 \
             ON CONFLICT (account_id, notebook_id) DO UPDATE SET \
                 revision = EXCLUDED.revision, checked_at = now()",
        )
        .bind(account)
        .bind(book_id)
        .execute(&mut *tx)
        .await
        .map_err(db_error)?;
    }
    tx.commit().await.map_err(db_error)?;

    let items = load_items(&mut conn, account).await?;
    Ok(TidyRunResponse {
        settings,
        items,
        applied,
        batch,
    })
}

/// Под блокировкой убеждаемся, что тетрадь действительно пуста, прежде чем убрать её в корзину.
async fn notebook_still_empty(tx: &mut PgConnection, notebook_id: Uuid) -> Result<bool, ApiError> {
    let has_pdf: bool = sqlx::query_scalar(
        "SELECT EXISTS (SELECT 1 FROM attachments WHERE object_id = $1 AND name = $2)",
    )
    .bind(notebook_id)
    .bind(super::PDF_NAME)
    .fetch_one(&mut *tx)
    .await
    .map_err(db_error)?;
    if has_pdf {
        return Ok(false);
    }
    let pages: Vec<(String, Vec<u8>)> =
        sqlx::query_as("SELECT text, data FROM ink_pages WHERE notebook_id = $1")
            .bind(notebook_id)
            .fetch_all(&mut *tx)
            .await
            .map_err(db_error)?;
    Ok(pages
        .iter()
        .all(|(text, data)| text.trim().is_empty() && qink_is_empty(data)))
}

/// Применить пакет правок, записать его для отката и (если это «Сам») отразить в ленте Агента.
async fn apply_batch(
    pool: &PgPool,
    account: Uuid,
    actions: &[PendingApply],
    auto_agent: bool,
    ai_call_id: Option<Uuid>,
) -> Result<(Uuid, usize), ApiError> {
    let batch = Uuid::now_v7();
    let agent_run = if auto_agent {
        match qubite_agent::start_run(pool, account, qubite_agent::Trigger::Review).await {
            Ok(run) => Some(run),
            Err(error) => {
                // Если запуск агента запрещён политикой, фоновый «Сам» не делает прямых правок.
                tracing::warn!(%error, %account, "порядок: запуск агента отклонён, автоприменение пропущено");
                return Ok((batch, 0));
            }
        }
    } else {
        None
    };

    let mut conn = pool.acquire().await.map_err(db_error)?;
    let mut tx = conn.begin().await.map_err(db_error)?;
    let mut applied = 0usize;
    let mut steps_to_save: Vec<(Uuid, TidyKind, String, String, Option<OffsetDateTime>)> =
        Vec::new();
    let mut applied_item_ids: Vec<Uuid> = Vec::new();
    let mut stale_item_ids: Vec<Uuid> = Vec::new();
    // Если в одном пакете идут сразу название и папка для одной тетради, первый шаг
    // повышает `objects.revision` — запоминаем свежую версию, чтобы второй шаг не отбросило.
    let mut expected_revs: HashMap<Uuid, i64> = HashMap::new();
    let mut used_agent = false;

    if let Some(run) = &agent_run {
        sqlx::query(
            "SELECT pg_advisory_xact_lock(hashtextextended('qubite.agent:' || $1::text, 0))",
        )
        .bind(account)
        .execute(&mut *tx)
        .await
        .map_err(db_error)?;
        let mut who = qubite_agent::Who::agent(run);
        if let Some(call) = ai_call_id {
            who = who.with_ai_call(call);
        }
        for action in actions {
            let Some(object) = super::find_locked(&mut tx, account, action.notebook_id).await?
            else {
                continue;
            };
            let want_rev = expected_revs
                .get(&object.id)
                .copied()
                .unwrap_or(action.revision);
            if object.revision != want_rev {
                if let Some(id) = action.item_id {
                    stale_item_ids.push(id);
                }
                continue;
            }
            let (folder, trashed_at): (String, Option<OffsetDateTime>) =
                sqlx::query_as("SELECT folder, trashed_at FROM ink_notebooks WHERE object_id = $1")
                    .bind(object.id)
                    .fetch_one(&mut *tx)
                    .await
                    .map_err(db_error)?;
            if trashed_at.is_some() {
                continue;
            }
            if action.kind == TidyKind::Trash && !notebook_still_empty(&mut tx, object.id).await? {
                if let Some(id) = action.item_id {
                    stale_item_ids.push(id);
                }
                continue;
            }
            let (op, from_val, summary) = match action.kind {
                TidyKind::Title => (
                    qubite_agent::ink::TidyOp::Title(action.to.clone()),
                    object.title.clone(),
                    format!("Назвал тетрадь «{}» → «{}»", object.title, action.to),
                ),
                TidyKind::Folder => (
                    qubite_agent::ink::TidyOp::Folder(action.to.clone()),
                    folder,
                    format!("Положил «{}» в папку «{}»", object.title, action.to),
                ),
                TidyKind::Trash => (
                    qubite_agent::ink::TidyOp::Trash,
                    object.title.clone(),
                    format!("Убрал пустую тетрадь «{}» в корзину", object.title),
                ),
            };
            match qubite_agent::ink::apply_step_in(
                &mut tx,
                &who,
                batch,
                object.id,
                op,
                summary,
                action.why.clone(),
            )
            .await
            {
                Ok(_) => {
                    used_agent = true;
                    applied += 1;
                    if let Some(new_rev) =
                        sqlx::query_scalar::<_, i64>("SELECT revision FROM objects WHERE id = $1")
                            .bind(object.id)
                            .fetch_optional(&mut *tx)
                            .await
                            .map_err(db_error)?
                    {
                        expected_revs.insert(object.id, new_rev);
                    }
                    steps_to_save.push((
                        object.id,
                        action.kind,
                        from_val,
                        action.to.clone(),
                        trashed_at,
                    ));
                    if let Some(id) = action.item_id {
                        applied_item_ids.push(id);
                    }
                }
                Err(error) => {
                    tracing::warn!(%error, notebook_id = %object.id, "порядок: шаг через агента пропущен");
                }
            }
        }
    } else {
        for action in actions {
            let Some(object) = super::find_locked(&mut tx, account, action.notebook_id).await?
            else {
                continue;
            };
            let want_rev = expected_revs
                .get(&object.id)
                .copied()
                .unwrap_or(action.revision);
            if object.revision != want_rev {
                if let Some(id) = action.item_id {
                    stale_item_ids.push(id);
                }
                continue;
            }
            let (folder, trashed_at): (String, Option<OffsetDateTime>) =
                sqlx::query_as("SELECT folder, trashed_at FROM ink_notebooks WHERE object_id = $1")
                    .bind(object.id)
                    .fetch_one(&mut *tx)
                    .await
                    .map_err(db_error)?;
            if trashed_at.is_some() {
                continue;
            }
            if action.kind == TidyKind::Trash && !notebook_still_empty(&mut tx, object.id).await? {
                if let Some(id) = action.item_id {
                    stale_item_ids.push(id);
                }
                continue;
            }
            let from_val = match action.kind {
                TidyKind::Title => {
                    let before = object.title.clone();
                    if before != action.to {
                        objects::rename(&mut tx, object.id, object.revision, &action.to, account)
                            .await
                            .map_err(object_error)?;
                    }
                    before
                }
                TidyKind::Folder => {
                    sqlx::query("UPDATE ink_notebooks SET folder = $2 WHERE object_id = $1")
                        .bind(object.id)
                        .bind(&action.to)
                        .execute(&mut *tx)
                        .await
                        .map_err(db_error)?;
                    objects::bump(&mut tx, object.id, object.revision, account, &["place"])
                        .await
                        .map_err(object_error)?;
                    folder
                }
                TidyKind::Trash => {
                    sqlx::query(
                        "UPDATE ink_notebooks SET trashed_at = coalesce(trashed_at, now()) \
                         WHERE object_id = $1",
                    )
                    .bind(object.id)
                    .execute(&mut *tx)
                    .await
                    .map_err(db_error)?;
                    objects::bump(&mut tx, object.id, object.revision, account, &["place"])
                        .await
                        .map_err(object_error)?;
                    object.title.clone()
                }
            };
            applied += 1;
            if let Some(new_rev) =
                sqlx::query_scalar::<_, i64>("SELECT revision FROM objects WHERE id = $1")
                    .bind(object.id)
                    .fetch_optional(&mut *tx)
                    .await
                    .map_err(db_error)?
            {
                expected_revs.insert(object.id, new_rev);
            }
            steps_to_save.push((
                object.id,
                action.kind,
                from_val,
                action.to.clone(),
                trashed_at,
            ));
            if let Some(id) = action.item_id {
                applied_item_ids.push(id);
            }
        }
    }

    if applied > 0 {
        sqlx::query(
            "INSERT INTO ink_tidy_batches (batch_id, account_id, agent_batch) VALUES ($1, $2, $3)",
        )
        .bind(batch)
        .bind(account)
        .bind(used_agent.then_some(batch))
        .execute(&mut *tx)
        .await
        .map_err(db_error)?;
        for (notebook_id, kind, from_value, to_value, before_trash) in steps_to_save {
            sqlx::query(
                "INSERT INTO ink_tidy_batch_steps (batch_id, notebook_id, kind, from_value, to_value, before_trash) \
                 VALUES ($1, $2, $3, $4, $5, $6)",
            )
            .bind(batch)
            .bind(notebook_id)
            .bind(kind.as_str())
            .bind(from_value)
            .bind(to_value)
            .bind(before_trash)
            .execute(&mut *tx)
            .await
            .map_err(db_error)?;
            // Убираем одноимённое предложение из очереди.
            sqlx::query(
                "DELETE FROM ink_tidy_items WHERE account_id = $1 AND notebook_id = $2 AND kind = $3",
            )
            .bind(account)
            .bind(notebook_id)
            .bind(kind.as_str())
            .execute(&mut *tx)
            .await
            .map_err(db_error)?;
        }
        if !applied_item_ids.is_empty() {
            sqlx::query("DELETE FROM ink_tidy_items WHERE account_id = $1 AND id = ANY($2)")
                .bind(account)
                .bind(&applied_item_ids)
                .execute(&mut *tx)
                .await
                .map_err(db_error)?;
        }
    }
    if !stale_item_ids.is_empty() {
        sqlx::query("DELETE FROM ink_tidy_items WHERE account_id = $1 AND id = ANY($2)")
            .bind(account)
            .bind(&stale_item_ids)
            .execute(&mut *tx)
            .await
            .map_err(db_error)?;
    }

    tx.commit().await.map_err(db_error)?;
    if let Some(run) = &agent_run {
        let _ = qubite_agent::finish_run(pool, run, true).await;
    }
    Ok((batch, applied))
}

// ------------------------------------------------------------ разбор ответа модели и правила

#[derive(Deserialize)]
struct AiReply {
    #[serde(default)]
    items: Vec<AiReplyItem>,
}

#[derive(Deserialize)]
struct AiReplyItem {
    notebook_id: Uuid,
    #[serde(default)]
    title: Option<String>,
    #[serde(default)]
    title_why: Option<String>,
    #[serde(default)]
    folder: Option<String>,
    #[serde(default)]
    folder_why: Option<String>,
}

fn json_of(text: &str) -> Option<Value> {
    let start = text.find('{')?;
    let end = text.rfind('}')?;
    serde_json::from_str(text.get(start..=end)?).ok()
}

fn clean_short(raw: &str, max: usize) -> String {
    raw.replace('\0', "")
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ")
        .chars()
        .take(max)
        .collect()
}

fn parse_ai_proposals(
    reply_text: &str,
    candidates: &[(&NotebookCandidate, bool, bool, String)],
    existing_folders: &[String],
) -> Vec<Proposal> {
    let Some(value) = json_of(reply_text) else {
        tracing::warn!("Рисование (порядок): модель ответила не JSON");
        return Vec::new();
    };
    let Ok(parsed) = serde_json::from_value::<AiReply>(value) else {
        tracing::warn!("Рисование (порядок): неожиданный формат JSON");
        return Vec::new();
    };

    let by_id: HashMap<Uuid, (&NotebookCandidate, bool, bool)> = candidates
        .iter()
        .map(|(book, needs_title, needs_folder, _)| (book.id, (*book, *needs_title, *needs_folder)))
        .collect();
    let existing_lower: HashMap<String, String> = existing_folders
        .iter()
        .map(|f| (f.to_lowercase(), f.clone()))
        .collect();

    struct ValidRow {
        notebook_id: Uuid,
        title: Option<(String, String)>,
        folder: Option<(String, String)>,
    }

    // Первый проход: собираем валидные предложения папок, чтобы проверить правило «новая папка >= 2».
    let mut new_folder_counts: HashMap<String, usize> = HashMap::new();
    let mut seen_books: HashSet<Uuid> = HashSet::new();
    let mut valid_rows: Vec<ValidRow> = Vec::new();

    for item in parsed.items {
        if !seen_books.insert(item.notebook_id) {
            continue;
        }
        let Some(&(book, needs_title, needs_folder)) = by_id.get(&item.notebook_id) else {
            continue;
        };
        let title_prop = if needs_title {
            item.title.as_deref().and_then(|raw| {
                let clean = clean_short(raw, 120);
                let words = clean.split_whitespace().count();
                if clean.is_empty()
                    || words > 8
                    || clean.eq_ignore_ascii_case(&book.title)
                    || is_default_title(&clean)
                {
                    None
                } else {
                    let why = item
                        .title_why
                        .as_deref()
                        .map(|w| clean_short(w, 200))
                        .filter(|w| !w.is_empty())
                        .unwrap_or_else(|| "По записям на листах".into());
                    Some((clean, why))
                }
            })
        } else {
            None
        };

        let folder_prop = if needs_folder {
            item.folder.as_deref().and_then(|raw| {
                let clean = clean_short(raw, 100);
                if clean.is_empty() {
                    return None;
                }
                let lower = clean.to_lowercase();
                let canonical = if let Some(existing) = existing_lower.get(&lower) {
                    existing.clone()
                } else {
                    *new_folder_counts.entry(lower).or_insert(0) += 1;
                    clean
                };
                let why = item
                    .folder_why
                    .as_deref()
                    .map(|w| clean_short(w, 200))
                    .filter(|w| !w.is_empty())
                    .unwrap_or_else(|| "Подходит по теме".into());
                Some((canonical, why))
            })
        } else {
            None
        };

        valid_rows.push(ValidRow {
            notebook_id: item.notebook_id,
            title: title_prop,
            folder: folder_prop,
        });
    }

    let mut out = Vec::new();
    for ValidRow {
        notebook_id: id,
        title: title_prop,
        folder: folder_prop,
    } in valid_rows
    {
        let &(book, _, _) = &by_id[&id];
        if let Some((to, why)) = title_prop {
            out.push(Proposal {
                notebook_id: id,
                revision: book.revision,
                kind: TidyKind::Title,
                from: book.title.clone(),
                to,
                why,
            });
        }
        if let Some((to, why)) = folder_prop {
            let lower = to.to_lowercase();
            let allowed = existing_lower.contains_key(&lower)
                || new_folder_counts.get(&lower).copied().unwrap_or(0) >= 2;
            if allowed {
                out.push(Proposal {
                    notebook_id: id,
                    revision: book.revision,
                    kind: TidyKind::Folder,
                    from: book.folder.clone(),
                    to,
                    why,
                });
            }
        }
    }
    out
}

/// Название по умолчанию («Тетрадь, 29 декабря», «Черновик, 1 мая», «Тетрадь 2», «Без названия»).
/// Свои осмысленные названия вроде «Тетрадь по физике» или «Черновик сочинения» НЕ трогаем.
pub fn is_default_title(title: &str) -> bool {
    let lower = title.trim().to_lowercase();
    if lower.is_empty() {
        return true;
    }
    const PREFIXES: &[&str] = &[
        "новый рисунок",
        "новая тетрадь",
        "новый черновик",
        "без названия",
        "тетрадь",
        "черновик",
        "рисунок",
        "untitled",
        "notebook",
        "draft",
    ];
    let Some(rest) = PREFIXES.iter().find_map(|prefix| {
        lower
            .strip_prefix(prefix)
            .filter(|tail| tail.is_empty() || tail.starts_with([',', ' ', '№', '#', '(', '-']))
    }) else {
        return false;
    };
    let tail = rest
        .trim_start_matches([',', ' ', '№', '#', '-', '(', ')'])
        .trim();
    if tail.is_empty() {
        return true;
    }
    // Числа, даты вроде «29 декабря», «29.12», «29.12.2026». Точное совпадение
    // форм месяцев — иначе «математика», «майндмэп» и «marketing» путаются с датами.
    const MONTHS: &[&str] = &[
        "январь",
        "января",
        "янв",
        "февраль",
        "февраля",
        "фев",
        "март",
        "марта",
        "мар",
        "апрель",
        "апреля",
        "апр",
        "май",
        "мая",
        "июнь",
        "июня",
        "июн",
        "июль",
        "июля",
        "июл",
        "август",
        "августа",
        "авг",
        "сентябрь",
        "сентября",
        "сен",
        "сент",
        "октябрь",
        "октября",
        "окт",
        "ноябрь",
        "ноября",
        "ноя",
        "декабрь",
        "декабря",
        "дек",
        "jan",
        "january",
        "feb",
        "february",
        "mar",
        "march",
        "apr",
        "april",
        "may",
        "jun",
        "june",
        "jul",
        "july",
        "aug",
        "august",
        "sep",
        "sept",
        "september",
        "oct",
        "october",
        "nov",
        "november",
        "dec",
        "december",
    ];
    let mut saw_month = false;
    let mut saw_number = false;
    let all_date_tokens = tail.split_whitespace().all(|token| {
        let clean =
            token.trim_matches(|c: char| matches!(c, ',' | '.' | '(' | ')' | ':' | '-' | '/'));
        if clean.is_empty() {
            return false;
        }
        if clean
            .chars()
            .all(|c| c.is_ascii_digit() || matches!(c, '.' | '/' | '-'))
            && clean.chars().any(|c| c.is_ascii_digit())
        {
            saw_number = true;
            return true;
        }
        if MONTHS.contains(&clean) {
            saw_month = true;
            return true;
        }
        false
    });
    all_date_tokens && (!saw_month || saw_number)
}

// ------------------------------------------------------------ проверка пустоты листа QINK

/// Пустой ли двоичный лист QINK (ни одного штриха или предмета).
/// Если формат незнакомый или повреждённый — возвращает `false`, чтобы никогда не выкинуть нужное.
pub fn qink_is_empty(bytes: &[u8]) -> bool {
    if bytes.is_empty() {
        return true;
    }
    if bytes.len() < 15 || &bytes[..4] != b"QINK" {
        return false;
    }
    let version = bytes[4];
    if version != 1 && version != 2 {
        return false;
    }
    let Some(raw) = inflate_gzip_prefix(&bytes[5..], MAX_QINK_HEAD) else {
        return false;
    };
    let mut pos = 0usize;
    if version == 2 {
        let Some(head_len) = read_varint(&raw, &mut pos) else {
            return false;
        };
        if head_len > raw.len().saturating_sub(pos) {
            return false;
        }
        pos += head_len;
    }
    matches!(read_varint(&raw, &mut pos), Some(0))
}

fn read_varint(buf: &[u8], pos: &mut usize) -> Option<usize> {
    let mut result = 0usize;
    let mut shift = 0u32;
    loop {
        let byte = *buf.get(*pos)?;
        *pos += 1;
        result |= ((byte & 0x7f) as usize) << shift;
        if byte & 0x80 == 0 {
            return Some(result);
        }
        shift += 7;
        if shift > 28 {
            return None;
        }
    }
}

/// Разжать начало gzip-потока (RFC 1952 + RFC 1951) без внешних зависимостей, не больше `limit` байт.
fn inflate_gzip_prefix(data: &[u8], limit: usize) -> Option<Vec<u8>> {
    if data.len() < 18 || data[0] != 0x1f || data[1] != 0x8b || data[2] != 8 {
        return None;
    }
    let flags = data[3];
    let mut idx = 10usize;
    if flags & 0x04 != 0 {
        let xlen = u16::from_le_bytes([*data.get(idx)?, *data.get(idx + 1)?]) as usize;
        idx = idx.checked_add(2 + xlen)?;
    }
    if flags & 0x08 != 0 {
        while *data.get(idx)? != 0 {
            idx += 1;
        }
        idx += 1;
    }
    if flags & 0x10 != 0 {
        while *data.get(idx)? != 0 {
            idx += 1;
        }
        idx += 1;
    }
    if flags & 0x02 != 0 {
        idx = idx.checked_add(2)?;
    }
    if idx > data.len() {
        return None;
    }
    let mut reader = BitReader::new(&data[idx..]);
    let mut out = Vec::new();
    loop {
        let bfinal = reader.read_bits(1)?;
        let btype = reader.read_bits(2)?;
        match btype {
            0 => {
                reader.align();
                let len = reader.read_u16()? as usize;
                let nlen = reader.read_u16()?;
                if (len as u16) != !nlen {
                    return None;
                }
                for _ in 0..len {
                    let b = reader.read_byte()?;
                    out.push(b);
                    if out.len() >= limit {
                        return Some(out);
                    }
                }
            }
            1 => {
                let (lit, dist) = fixed_trees()?;
                inflate_block(&mut reader, &lit, &dist, &mut out, limit)?;
            }
            2 => {
                let (lit, dist) = dynamic_trees(&mut reader)?;
                inflate_block(&mut reader, &lit, &dist, &mut out, limit)?;
            }
            _ => return None,
        }
        if bfinal != 0 || out.len() >= limit {
            return Some(out);
        }
    }
}

struct BitReader<'a> {
    data: &'a [u8],
    pos: usize,
    buf: u32,
    bits: u32,
}

impl<'a> BitReader<'a> {
    fn new(data: &'a [u8]) -> Self {
        Self {
            data,
            pos: 0,
            buf: 0,
            bits: 0,
        }
    }

    fn read_bits(&mut self, count: u32) -> Option<u32> {
        while self.bits < count {
            let b = *self.data.get(self.pos)? as u32;
            self.pos += 1;
            self.buf |= b << self.bits;
            self.bits += 8;
        }
        let val = self.buf & ((1u32 << count) - 1);
        self.buf >>= count;
        self.bits -= count;
        Some(val)
    }

    fn align(&mut self) {
        let drop = self.bits & 7;
        self.buf >>= drop;
        self.bits -= drop;
    }

    fn read_byte(&mut self) -> Option<u8> {
        self.read_bits(8).map(|v| v as u8)
    }

    fn read_u16(&mut self) -> Option<u16> {
        let lo = self.read_byte()? as u16;
        let hi = self.read_byte()? as u16;
        Some(lo | (hi << 8))
    }
}

struct Huffman {
    counts: [u16; 16],
    symbols: Vec<u16>,
}

impl Huffman {
    fn build(lengths: &[u8]) -> Option<Self> {
        let mut counts = [0u16; 16];
        for &len in lengths {
            if len as usize >= counts.len() {
                return None;
            }
            if len > 0 {
                counts[len as usize] += 1;
            }
        }
        let mut offsets = [0u16; 16];
        let mut total = 0u16;
        for bits in 1..16 {
            offsets[bits] = total;
            total = total.checked_add(counts[bits])?;
        }
        let mut symbols = vec![0u16; total as usize];
        for (sym, &len) in lengths.iter().enumerate() {
            if len > 0 {
                let slot = &mut offsets[len as usize];
                symbols[*slot as usize] = sym as u16;
                *slot += 1;
            }
        }
        Some(Self { counts, symbols })
    }

    fn decode(&self, reader: &mut BitReader<'_>) -> Option<u16> {
        let mut code = 0i32;
        let mut first = 0i32;
        let mut index = 0i32;
        for len in 1..16 {
            code |= reader.read_bits(1)? as i32;
            let count = self.counts[len] as i32;
            if code - count < first {
                return self.symbols.get((index + (code - first)) as usize).copied();
            }
            index += count;
            first = (first + count) << 1;
            code <<= 1;
        }
        None
    }
}

fn fixed_trees() -> Option<(Huffman, Huffman)> {
    let mut lit = [0u8; 288];
    lit[0..144].fill(8);
    lit[144..256].fill(9);
    lit[256..280].fill(7);
    lit[280..288].fill(8);
    let dist = [5u8; 32];
    Some((Huffman::build(&lit)?, Huffman::build(&dist)?))
}

fn dynamic_trees(reader: &mut BitReader<'_>) -> Option<(Huffman, Huffman)> {
    const ORDER: [usize; 19] = [
        16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15,
    ];
    let hlit = reader.read_bits(5)? as usize + 257;
    let hdist = reader.read_bits(5)? as usize + 1;
    let hclen = reader.read_bits(4)? as usize + 4;
    if hlit > 286 || hdist > 30 {
        return None;
    }
    let mut cl_lens = [0u8; 19];
    for &idx in ORDER.iter().take(hclen) {
        cl_lens[idx] = reader.read_bits(3)? as u8;
    }
    let cl_tree = Huffman::build(&cl_lens)?;
    let total = hlit + hdist;
    let mut lengths = Vec::with_capacity(total);
    while lengths.len() < total {
        let sym = cl_tree.decode(reader)?;
        match sym {
            0..=15 => lengths.push(sym as u8),
            16 => {
                let prev = *lengths.last()?;
                let repeat = reader.read_bits(2)? as usize + 3;
                lengths.resize(lengths.len() + repeat, prev);
            }
            17 => {
                let repeat = reader.read_bits(3)? as usize + 3;
                lengths.resize(lengths.len() + repeat, 0);
            }
            18 => {
                let repeat = reader.read_bits(7)? as usize + 11;
                lengths.resize(lengths.len() + repeat, 0);
            }
            _ => return None,
        }
    }
    if lengths.len() != total {
        return None;
    }
    Some((
        Huffman::build(&lengths[..hlit])?,
        Huffman::build(&lengths[hlit..])?,
    ))
}

fn inflate_block(
    reader: &mut BitReader<'_>,
    lit_tree: &Huffman,
    dist_tree: &Huffman,
    out: &mut Vec<u8>,
    limit: usize,
) -> Option<()> {
    const LEN_BASE: [u16; 29] = [
        3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 19, 23, 27, 31, 35, 43, 51, 59, 67, 83, 99, 115,
        131, 163, 195, 227, 258,
    ];
    const LEN_EXTRA: [u32; 29] = [
        0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 0,
    ];
    const DIST_BASE: [u16; 30] = [
        1, 2, 3, 4, 5, 7, 9, 13, 17, 25, 33, 49, 65, 97, 129, 193, 257, 385, 513, 769, 1025, 1537,
        2049, 3073, 4097, 6145, 8193, 12289, 16385, 24577,
    ];
    const DIST_EXTRA: [u32; 30] = [
        0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 8, 9, 9, 10, 10, 11, 11, 12, 12,
        13, 13,
    ];

    loop {
        let sym = lit_tree.decode(reader)?;
        match sym {
            0..=255 => {
                out.push(sym as u8);
                if out.len() >= limit {
                    return Some(());
                }
            }
            256 => return Some(()),
            257..=285 => {
                let idx = (sym - 257) as usize;
                let len = LEN_BASE[idx] as usize + reader.read_bits(LEN_EXTRA[idx])? as usize;
                let dsym = dist_tree.decode(reader)? as usize;
                if dsym >= DIST_BASE.len() {
                    return None;
                }
                let dist = DIST_BASE[dsym] as usize + reader.read_bits(DIST_EXTRA[dsym])? as usize;
                if dist == 0 || dist > out.len() {
                    return None;
                }
                for _ in 0..len {
                    let b = out[out.len() - dist];
                    out.push(b);
                    if out.len() >= limit {
                        return Some(());
                    }
                }
            }
            _ => return None,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const V2_EMPTY: &[u8] = &[
        81, 73, 78, 75, 2, 31, 139, 8, 0, 0, 0, 0, 0, 4, 255, 155, 203, 88, 173, 148, 147, 88, 153,
        90, 84, 172, 100, 165, 16, 93, 173, 148, 153, 2, 164, 13, 117, 20, 148, 242, 18, 115, 83,
        129, 76, 165, 11, 11, 47, 236, 190, 176, 239, 194, 78, 5, 67, 37, 160, 104, 89, 102, 113,
        102, 82, 14, 72, 162, 164, 168, 52, 21, 40, 144, 95, 144, 152, 156, 89, 82, 9, 210, 164,
        103, 0, 228, 231, 228, 39, 103, 167, 130, 204, 72, 75, 204, 41, 78, 173, 141, 5, 10, 21,
        151, 84, 130, 117, 84, 3, 89, 169, 5, 64, 41, 144, 186, 220, 196, 162, 244, 204, 60, 40,
        167, 36, 51, 175, 4, 198, 76, 205, 45, 200, 73, 44, 1, 91, 173, 84, 91, 203, 0, 0, 41, 231,
        225, 208, 160, 0, 0, 0,
    ];
    const V2_ONE: &[u8] = &[
        81, 73, 78, 75, 2, 31, 139, 8, 0, 0, 0, 0, 0, 4, 255, 155, 203, 88, 173, 148, 147, 88, 153,
        90, 84, 172, 100, 165, 16, 93, 173, 148, 153, 2, 164, 13, 117, 20, 148, 242, 18, 115, 83,
        129, 76, 165, 11, 11, 47, 236, 190, 176, 239, 194, 78, 5, 67, 37, 160, 104, 89, 102, 113,
        102, 82, 14, 72, 162, 164, 168, 52, 21, 40, 144, 95, 144, 152, 156, 89, 82, 9, 210, 164,
        103, 0, 228, 231, 228, 39, 103, 167, 130, 204, 72, 75, 204, 41, 78, 173, 141, 5, 10, 21,
        151, 84, 130, 117, 84, 3, 89, 169, 5, 64, 41, 144, 186, 220, 196, 162, 244, 204, 60, 40,
        167, 36, 51, 175, 4, 198, 76, 205, 45, 200, 73, 44, 1, 91, 173, 84, 91, 203, 200, 200, 146,
        152, 148, 156, 2, 0, 35, 145, 178, 188, 166, 0, 0, 0,
    ];
    const V2_MULTI_LAYERS_EMPTY: &[u8] = &[
        81, 73, 78, 75, 2, 31, 139, 8, 0, 0, 0, 0, 0, 4, 255, 173, 211, 75, 10, 194, 48, 16, 6, 96,
        119, 94, 35, 100, 45, 98, 95, 10, 94, 69, 92, 196, 26, 37, 152, 214, 210, 68, 161, 148,
        130, 174, 61, 133, 55, 16, 81, 84, 108, 61, 195, 244, 4, 94, 197, 169, 143, 11, 152, 108,
        146, 127, 102, 49, 243, 109, 230, 217, 206, 169, 100, 25, 79, 21, 29, 146, 81, 78, 197, 20,
        127, 167, 67, 104, 204, 34, 142, 145, 194, 30, 238, 240, 128, 27, 169, 183, 4, 78, 152,
        175, 80, 65, 85, 239, 160, 36, 24, 14, 112, 129, 35, 190, 21, 182, 207, 159, 214, 3, 74,
        56, 215, 27, 226, 80, 156, 178, 22, 74, 76, 100, 51, 72, 167, 43, 142, 141, 101, 194, 66,
        161, 179, 102, 73, 183, 135, 181, 92, 134, 11, 222, 236, 156, 49, 169, 120, 209, 33, 95,
        130, 107, 131, 224, 26, 17, 60, 27, 4, 207, 136, 224, 219, 32, 248, 70, 132, 192, 6, 33,
        48, 34, 244, 109, 16, 250, 70, 132, 129, 13, 194, 224, 31, 194, 24, 55, 43, 157, 189, 111,
        40, 199, 196, 19, 60, 150, 230, 114, 34, 150, 206, 69, 252, 45, 180, 136, 245, 47, 242, 40,
        145, 76, 191, 143, 151, 22, 69, 235, 5, 126, 42, 218, 118, 226, 3, 0, 0,
    ];
    const V1_EMPTY: &[u8] = &[
        81, 73, 78, 75, 1, 31, 139, 8, 0, 0, 0, 0, 0, 0, 255, 99, 0, 0, 141, 239, 2, 210, 1, 0, 0,
        0,
    ];
    const V1_ONE: &[u8] = &[
        81, 73, 78, 75, 1, 31, 139, 8, 0, 0, 0, 0, 0, 0, 255, 99, 100, 96, 100, 2, 0, 20, 232, 237,
        110, 4, 0, 0, 0,
    ];

    #[test]
    fn detects_empty_qink_pages() {
        assert!(qink_is_empty(&[]));
        assert!(qink_is_empty(V2_EMPTY));
        assert!(qink_is_empty(V2_MULTI_LAYERS_EMPTY));
        assert!(qink_is_empty(V1_EMPTY));
        assert!(!qink_is_empty(V2_ONE));
        assert!(!qink_is_empty(V1_ONE));
        assert!(!qink_is_empty(b"arbitrary non-qink stroke bytes"));
    }

    #[test]
    fn detects_default_titles_only() {
        assert!(is_default_title("Тетрадь, 29 декабря"));
        assert!(is_default_title("Черновик, 1 января"));
        assert!(is_default_title("Тетрадь"));
        assert!(is_default_title("Тетрадь 2"));
        assert!(is_default_title("Черновик №3"));
        assert!(is_default_title("Без названия"));
        assert!(is_default_title("Новый рисунок"));
        assert!(!is_default_title("Тетрадь по физике"));
        assert!(!is_default_title("Физика: закон Ома"));
        assert!(!is_default_title("Черновик сочинения"));
        assert!(!is_default_title("Тетрадь, 10 класс"));
        assert!(!is_default_title("Тетрадь математика"));
        assert!(!is_default_title("Черновик майндмэп"));
        assert!(!is_default_title("Notebook marketing"));
        assert!(!is_default_title("Тетрадь май"));
        assert!(is_default_title("Тетрадь 5 мая"));
    }
}
