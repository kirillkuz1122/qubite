//! Входящие по обычному HTTP (CMD-001): список, запись мысли, архив, корзина.
//!
//! Изменения идут через тот же движок синхронизации, что и `/api/v1/sync/push`
//! (одна проверка полей, одна история, «есть новое» на все устройства).
//! Права — модуль `inbox`: `read` для чтения, `write` для изменений.

use axum::{
    Json,
    body::Body,
    extract::{Path, Query, State},
    http::{StatusCode, header},
    response::{IntoResponse, Response},
};
use qubite_inbox::{Item, Link, View};
use qubite_policy::{Read, Write};
use qubite_sync::{OpKind, OpResult, Operation, RejectReason};
use qubite_sync_server::Rules;
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use time::OffsetDateTime;
use utoipa::{IntoParams, ToSchema};
use uuid::Uuid;

use crate::{
    AppState,
    auth::{ApiError, ApiErrorBody, Authenticated},
    modules::authorize,
    sync::sync_error,
};

/// Элемент Входящих.
#[derive(Debug, Serialize, ToSchema)]
pub struct InboxItem {
    id: Uuid,
    /// Первая строка мысли.
    title: String,
    /// Полный текст.
    body: String,
    /// Версия: её передают при изменении, чтобы не затереть чужую правку.
    revision: i64,
    /// `text`, `link`, `file`, `voice`.
    kind: String,
    url: Option<String>,
    /// `web`, `desktop`, `android`, `telegram`, `api`.
    source: String,
    /// `new` — ждёт разбора; `archived` — разобрано или в архиве.
    status: String,
    /// В корзине (можно вернуть).
    deleted: bool,
    #[serde(with = "time::serde::rfc3339")]
    captured_at: OffsetDateTime,
    #[serde(with = "time::serde::rfc3339::option")]
    archived_at: Option<OffsetDateTime>,
    /// Command не уверен, что это и куда положить, — «посмотри сам».
    needs_review: bool,
    review_reason: Option<String>,
    triage: InboxTriage,
}

/// Результат разбора (заполняют CMD-003 и CMD-004).
#[derive(Debug, Serialize, ToSchema)]
pub struct InboxTriage {
    /// `pending`, `suggested`, `confirmed`, `skipped`.
    status: String,
    /// `task`, `note`, `project_thought`, `agent_request`, `other`.
    intent: Option<String>,
    /// Кто разобрал (`by`), уверенность, краткая суть.
    #[schema(value_type = Object)]
    details: Value,
}

/// Объект, с которым связан элемент.
#[derive(Debug, Serialize, ToSchema)]
pub struct InboxLink {
    to_id: Uuid,
    /// Тип объекта, например `planner.project`.
    to_type: String,
    title: String,
    /// `manual`, `ai`, `system`.
    source: String,
    confidence: Option<f32>,
}

/// Элемент вместе со связями.
#[derive(Debug, Serialize, ToSchema)]
pub struct InboxItemDetail {
    item: InboxItem,
    links: Vec<InboxLink>,
}

fn as_text<T: Serialize>(value: T) -> String {
    serde_json::to_value(value)
        .ok()
        .and_then(|value| value.as_str().map(str::to_owned))
        .unwrap_or_default()
}

impl From<Item> for InboxItem {
    fn from(item: Item) -> Self {
        Self {
            id: item.id,
            title: item.title,
            body: item.body,
            revision: item.revision,
            kind: as_text(item.kind),
            url: item.url,
            source: as_text(item.source),
            status: as_text(item.status),
            deleted: item.deleted,
            captured_at: item.captured_at,
            archived_at: item.archived_at,
            needs_review: item.needs_review,
            review_reason: item.review_reason,
            triage: InboxTriage {
                status: as_text(item.triage.status),
                intent: item.triage.intent.map(as_text),
                details: item.triage.details,
            },
        }
    }
}

impl From<Link> for InboxLink {
    fn from(link: Link) -> Self {
        Self {
            to_id: link.to_id,
            to_type: link.to_type,
            title: link.title,
            source: link.source,
            confidence: link.confidence,
        }
    }
}

fn not_found() -> ApiError {
    ApiError::new(StatusCode::NOT_FOUND, "not_found", "Элемент не найден")
}

fn objects_error(error: qubite_objects::Error) -> ApiError {
    tracing::error!(%error, "Входящие: ошибка чтения");
    ApiError::internal()
}

async fn load(state: &AppState, owner: Uuid, id: Uuid) -> Result<Item, ApiError> {
    let mut conn = state.db.pool().acquire().await.map_err(|error| {
        tracing::error!(%error, "Входящие: база недоступна");
        ApiError::internal()
    })?;
    qubite_inbox::get(&mut conn, owner, id)
        .await
        .map_err(objects_error)?
        .ok_or_else(not_found)
}

/// Применить одну операцию от имени сессии (устройство — сама сессия).
async fn apply(
    state: &AppState,
    session: &Authenticated,
    object_id: Uuid,
    base_revision: Option<i64>,
    kind: OpKind,
) -> Result<OpResult, ApiError> {
    let rules = Rules {
        registry: state.sync.clone(),
        strict: true,
        // Право write во Входящих уже проверено.
        writable: Some([qubite_inbox::MODULE.to_owned()].into()),
        readable: None,
    };
    let op = Operation {
        op_id: Uuid::now_v7(),
        object_id,
        base_revision,
        kind,
    };
    qubite_sync_server::apply_one(
        state.db.pool(),
        session.0.account_id,
        session.0.id,
        &op,
        &rules,
    )
    .await
    .map_err(sync_error)
}

/// Ответ на изменение: применено — свежий элемент; иначе понятная ошибка.
async fn finish(
    state: &AppState,
    owner: Uuid,
    id: Uuid,
    result: OpResult,
) -> Result<Json<InboxItem>, ApiError> {
    match result {
        OpResult::Applied { .. } => Ok(Json(load(state, owner, id).await?.into())),
        OpResult::Conflict { current, .. } => Err(ApiError::new(
            StatusCode::CONFLICT,
            "conflict",
            format!(
                "Элемент уже изменили (версия {}). Обновите и повторите.",
                current.revision
            ),
        )),
        // Объект другого модуля для Входящих — «нет такого элемента».
        OpResult::Rejected {
            reason: RejectReason::NotFound | RejectReason::Forbidden,
            ..
        } => Err(not_found()),
        OpResult::Rejected { message, .. } => {
            Err(ApiError::new(StatusCode::BAD_REQUEST, "invalid", message))
        }
    }
}

#[derive(Debug, Deserialize, IntoParams)]
pub struct ListQuery {
    /// `new` (по умолчанию), `review` («посмотри сам»), `archived` или `trash`.
    view: Option<String>,
    /// До 500, по умолчанию 100.
    limit: Option<i64>,
}

/// Элементы Входящих, свежие сверху.
#[utoipa::path(get, path = "/api/v1/inbox", tag = "inbox", params(ListQuery),
    responses(
        (status = 200, description = "Список", body = [InboxItem]),
        (status = 400, description = "Неизвестный вид списка", body = ApiErrorBody),
        (status = 401, description = "Нужно войти", body = ApiErrorBody),
        (status = 403, description = "Нет доступа к Входящим", body = ApiErrorBody),
    ))]
pub async fn list(
    State(state): State<AppState>,
    session: Authenticated,
    Query(query): Query<ListQuery>,
) -> Result<Json<Vec<InboxItem>>, ApiError> {
    let proof = authorize::<Read>(&state, &session, qubite_inbox::MODULE).await?;
    let view: View = serde_json::from_value(json!(query.view.as_deref().unwrap_or("new")))
        .map_err(|_| {
            ApiError::new(
                StatusCode::BAD_REQUEST,
                "invalid",
                "Вид: new, review, archived или trash",
            )
        })?;
    let mut conn = state.db.pool().acquire().await.map_err(|error| {
        tracing::error!(%error, "Входящие: база недоступна");
        ApiError::internal()
    })?;
    let items = qubite_inbox::list(
        &mut conn,
        proof.account_id(),
        view,
        query.limit.unwrap_or(100),
    )
    .await
    .map_err(objects_error)?;
    Ok(Json(items.into_iter().map(InboxItem::from).collect()))
}

/// Записать мысль.
#[derive(Debug, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct CaptureRequest {
    /// ID, придуманный клиентом (UUIDv7). Повтор с тем же ID не создаёт дубль.
    id: Option<Uuid>,
    text: String,
    url: Option<String>,
    /// `web` (по умолчанию), `desktop`, `android`, `api`.
    source: Option<String>,
}

/// Записать мысль во Входящие.
#[utoipa::path(post, path = "/api/v1/inbox", tag = "inbox", request_body = CaptureRequest,
    responses(
        (status = 201, description = "Записано", body = InboxItem),
        (status = 200, description = "Такой ID уже записан — возвращается он же", body = InboxItem),
        (status = 400, description = "Пустая мысль, неверная ссылка или слишком длинный текст", body = ApiErrorBody),
        (status = 401, description = "Нужно войти", body = ApiErrorBody),
        (status = 403, description = "Нет права записывать во Входящие", body = ApiErrorBody),
    ))]
pub async fn capture(
    State(state): State<AppState>,
    session: Authenticated,
    Json(request): Json<CaptureRequest>,
) -> Result<(StatusCode, Json<InboxItem>), ApiError> {
    let proof = authorize::<Write>(&state, &session, qubite_inbox::MODULE).await?;
    let owner = proof.account_id();
    if request.source.as_deref() == Some("telegram") {
        return Err(ApiError::new(
            StatusCode::BAD_REQUEST,
            "invalid",
            "Источник telegram ставит только бот",
        ));
    }
    let id = request.id.unwrap_or_else(Uuid::now_v7);
    let mut fields = json!({ "body": request.text });
    if let Some(url) = &request.url {
        fields["url"] = json!(url);
    }
    if let Some(source) = &request.source {
        fields["source"] = json!(source);
    }
    let title = qubite_inbox::title_from(&request.text);
    let title = if title.is_empty() {
        request
            .url
            .clone()
            .map(|url| qubite_inbox::title_from(&url))
            .unwrap_or_default()
    } else {
        title
    };
    let result = apply(
        &state,
        &session,
        id,
        None,
        OpKind::Create {
            object_type: qubite_inbox::ITEM_TYPE.into(),
            title,
            fields: Some(fields),
        },
    )
    .await?;
    if let OpResult::Rejected { .. } = &result
        && request.id.is_some()
        && let Ok(existing) = load(&state, owner, id).await
    {
        return Ok((StatusCode::OK, Json(existing.into())));
    }
    let item = finish(&state, owner, id, result).await?;
    Ok((StatusCode::CREATED, item))
}

/// Элемент со связями.
#[utoipa::path(get, path = "/api/v1/inbox/{id}", tag = "inbox",
    params(("id" = Uuid, Path, description = "ID элемента")),
    responses(
        (status = 200, description = "Элемент", body = InboxItemDetail),
        (status = 404, description = "Нет такого (или чужой)", body = ApiErrorBody),
    ))]
pub async fn detail(
    State(state): State<AppState>,
    session: Authenticated,
    Path(id): Path<Uuid>,
) -> Result<Json<InboxItemDetail>, ApiError> {
    let proof = authorize::<Read>(&state, &session, qubite_inbox::MODULE).await?;
    let item = load(&state, proof.account_id(), id).await?;
    let mut conn = state.db.pool().acquire().await.map_err(|error| {
        tracing::error!(%error, "Входящие: база недоступна");
        ApiError::internal()
    })?;
    let links = qubite_inbox::links(&mut conn, id)
        .await
        .map_err(objects_error)?;
    Ok(Json(InboxItemDetail {
        item: item.into(),
        links: links.into_iter().map(InboxLink::from).collect(),
    }))
}

/// Прослушать аудиовложение элемента Входящих.
#[utoipa::path(get, path = "/api/v1/inbox/{id}/audio", tag = "inbox",
    params(("id" = Uuid, Path, description = "ID элемента")),
    responses(
        (status = 200, description = "Аудио целиком; Accept-Ranges: none", content_type = "application/octet-stream", body = Vec<u8>),
        (status = 401, description = "Нужно войти", body = ApiErrorBody),
        (status = 403, description = "Нет права чтения Входящих", body = ApiErrorBody),
        (status = 404, description = "Нет элемента или аудиовложения (или чужой)", body = ApiErrorBody),
    ))]
pub async fn download_audio(
    State(state): State<AppState>,
    session: Authenticated,
    Path(id): Path<Uuid>,
) -> Result<Response, ApiError> {
    let proof = authorize::<Read>(&state, &session, qubite_inbox::MODULE).await?;
    let item = load(&state, proof.account_id(), id).await?;
    let attachment = {
        let mut conn = state.db.pool().acquire().await.map_err(|error| {
            tracing::error!(%error, "Входящие: база недоступна");
            ApiError::internal()
        })?;
        qubite_objects::files::attachments(&mut conn, item.id)
            .await
            .map_err(objects_error)?
            .into_iter()
            .find(|file| file.name.starts_with("voice."))
            .ok_or_else(not_found)?
    };
    // Соединение с БД освобождено до открытия файла и передачи потока.
    let file = state.blobs.open(attachment.sha256).await.map_err(|error| {
        tracing::error!(%error, "Входящие: аудио пропало с диска");
        not_found()
    })?;
    // Параметры вроде codecs=opus не нужны для выбора безопасного типа.
    let mime = attachment.mime.split(';').next().unwrap_or("").trim();
    let mime = if matches!(
        mime,
        "audio/webm" | "audio/ogg" | "audio/mp4" | "audio/wav" | "audio/x-wav" | "audio/mpeg"
    ) {
        mime
    } else {
        "application/octet-stream"
    };
    Ok((
        [
            (header::CONTENT_TYPE, mime.to_owned()),
            (header::CONTENT_DISPOSITION, "inline".to_owned()),
            (header::X_CONTENT_TYPE_OPTIONS, "nosniff".to_owned()),
            (
                header::CONTENT_SECURITY_POLICY,
                "sandbox; default-src 'none'".to_owned(),
            ),
            (header::CACHE_CONTROL, "private, max-age=0".to_owned()),
            (header::CONTENT_LENGTH, attachment.size.to_string()),
            (header::ACCEPT_RANGES, "none".to_owned()),
        ],
        Body::from_stream(tokio_util::io::ReaderStream::new(file)),
    )
        .into_response())
}

/// Изменение элемента.
#[derive(Debug, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct ChangeRequest {
    /// Версия, которую видел клиент.
    revision: i64,
    /// `new` или `archived`.
    status: Option<String>,
    body: Option<String>,
}

/// Изменить текст или статус (в архив и обратно).
#[utoipa::path(patch, path = "/api/v1/inbox/{id}", tag = "inbox", request_body = ChangeRequest,
    params(("id" = Uuid, Path, description = "ID элемента")),
    responses(
        (status = 200, description = "Изменено", body = InboxItem),
        (status = 404, description = "Нет такого (или чужой)", body = ApiErrorBody),
        (status = 409, description = "Элемент уже изменили — версия устарела", body = ApiErrorBody),
    ))]
pub async fn change(
    State(state): State<AppState>,
    session: Authenticated,
    Path(id): Path<Uuid>,
    Json(request): Json<ChangeRequest>,
) -> Result<Json<InboxItem>, ApiError> {
    let proof = authorize::<Write>(&state, &session, qubite_inbox::MODULE).await?;
    let mut fields = json!({});
    if let Some(status) = request.status {
        fields["status"] = json!(status);
    }
    if let Some(body) = request.body {
        fields["body"] = json!(body);
    }
    let result = apply(
        &state,
        &session,
        id,
        Some(request.revision),
        OpKind::Patch { fields },
    )
    .await?;
    finish(&state, proof.account_id(), id, result).await
}

/// Версия для удаления и возврата.
#[derive(Debug, Deserialize, ToSchema, IntoParams)]
pub struct RevisionBody {
    revision: i64,
}

/// Убрать в корзину (вернуть — `restore`).
#[utoipa::path(delete, path = "/api/v1/inbox/{id}", tag = "inbox",
    params(("id" = Uuid, Path, description = "ID элемента"), RevisionBody),
    responses(
        (status = 200, description = "В корзине", body = InboxItem),
        (status = 404, description = "Нет такого (или чужой)", body = ApiErrorBody),
        (status = 409, description = "Версия устарела", body = ApiErrorBody),
    ))]
pub async fn remove(
    State(state): State<AppState>,
    session: Authenticated,
    Path(id): Path<Uuid>,
    Query(query): Query<RevisionBody>,
) -> Result<Json<InboxItem>, ApiError> {
    let proof = authorize::<Write>(&state, &session, qubite_inbox::MODULE).await?;
    let result = apply(&state, &session, id, Some(query.revision), OpKind::Delete).await?;
    finish(&state, proof.account_id(), id, result).await
}

/// Вернуть из корзины (отмена удаления).
#[utoipa::path(post, path = "/api/v1/inbox/{id}/restore", tag = "inbox", request_body = RevisionBody,
    params(("id" = Uuid, Path, description = "ID элемента")),
    responses(
        (status = 200, description = "Возвращён", body = InboxItem),
        (status = 404, description = "Нет такого (или чужой)", body = ApiErrorBody),
        (status = 409, description = "Версия устарела", body = ApiErrorBody),
    ))]
pub async fn restore(
    State(state): State<AppState>,
    session: Authenticated,
    Path(id): Path<Uuid>,
    Json(request): Json<RevisionBody>,
) -> Result<Json<InboxItem>, ApiError> {
    let proof = authorize::<Write>(&state, &session, qubite_inbox::MODULE).await?;
    let result = apply(
        &state,
        &session,
        id,
        Some(request.revision),
        OpKind::Restore,
    )
    .await?;
    finish(&state, proof.account_id(), id, result).await
}

/// Решение владельца: что это и с чем связать.
#[derive(Debug, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct DecideRequest {
    revision: i64,
    /// `task`, `note`, `project_thought`, `agent_request`, `other`.
    intent: String,
    /// Свои объекты (проекты, задачи, документы), к которым относится элемент.
    #[serde(default)]
    link_to: Vec<Uuid>,
}

/// Владелец решил сам («посмотри сам»): элемент разобран и уходит в архив.
#[utoipa::path(post, path = "/api/v1/inbox/{id}/decide", tag = "inbox", request_body = DecideRequest,
    params(("id" = Uuid, Path, description = "ID элемента")),
    responses(
        (status = 200, description = "Разобрано, в архиве", body = InboxItem),
        (status = 400, description = "Неизвестный вид", body = ApiErrorBody),
        (status = 404, description = "Нет такого элемента или объекта для связи", body = ApiErrorBody),
        (status = 409, description = "Версия устарела", body = ApiErrorBody),
    ))]
pub async fn decide(
    State(state): State<AppState>,
    session: Authenticated,
    Path(id): Path<Uuid>,
    Json(request): Json<DecideRequest>,
) -> Result<Json<InboxItem>, ApiError> {
    let proof = authorize::<Write>(&state, &session, qubite_inbox::MODULE).await?;
    let intent: qubite_inbox::Intent = request
        .intent
        .parse()
        .map_err(|message: String| ApiError::new(StatusCode::BAD_REQUEST, "invalid", message))?;
    let mut conn = state.db.pool().acquire().await.map_err(|error| {
        tracing::error!(%error, "Входящие: база недоступна");
        ApiError::internal()
    })?;
    let item = qubite_inbox::decide(
        &mut conn,
        proof.account_id(),
        id,
        request.revision,
        proof.account_id(),
        intent,
        request.link_to,
    )
    .await
    .map_err(|error| match error {
        qubite_objects::Error::NotFound | qubite_objects::Error::Deleted => not_found(),
        qubite_objects::Error::Conflict { current, .. } => ApiError::new(
            StatusCode::CONFLICT,
            "conflict",
            format!("Элемент уже изменили (версия {current}). Обновите и повторите."),
        ),
        qubite_objects::Error::Invalid(message) => {
            ApiError::new(StatusCode::BAD_REQUEST, "invalid", message)
        }
        other => objects_error(other),
    })?;
    Ok(Json(item.into()))
}

/// Раз в час удалять навсегда то, что лежит в корзине Входящих дольше `days`
/// дней (D-199). `0` — не чистить.
pub fn spawn_trash_cleanup(pool: sqlx::PgPool, days: u32) -> tokio::task::JoinHandle<()> {
    tokio::spawn(async move {
        if days == 0 {
            return;
        }
        let mut every = tokio::time::interval(std::time::Duration::from_secs(60 * 60));
        loop {
            every.tick().await;
            let result = async {
                let mut conn = pool.acquire().await?;
                qubite_inbox::purge_trash(&mut conn, days).await
            }
            .await;
            match result {
                Ok(0) => {}
                Ok(count) => tracing::info!(count, days, "корзина Входящих очищена"),
                Err(error) => tracing::warn!(%error, "корзина Входящих не очищена"),
            }
        }
    })
}

/// Где распознавать запись (D-686).
#[derive(Debug, Clone, Copy, Deserialize, Serialize, ToSchema)]
#[serde(rename_all = "snake_case")]
pub enum VoiceMethod {
    Cloud,
    Device,
    Local,
    OwnKey,
}

/// Настройка голосового ввода. Без сохранённой настройки используется cloud.
#[derive(Debug, Deserialize, Serialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct VoicePrefs {
    method: VoiceMethod,
}

fn voice_db_error(error: sqlx::Error) -> ApiError {
    tracing::error!(%error, "Голосовой ввод: ошибка базы");
    ApiError::internal()
}

/// Настройка и кто на самом деле распознаёт в «Облаке»: модель выбирает владелец в консоли AI.
#[derive(Debug, Serialize, ToSchema)]
pub struct VoiceChoice {
    method: VoiceMethod,
    /// Сервис облака: `ds_free`, `elevenlabs`…; `null` — не выбран.
    cloud: Option<String>,
}

async fn voice_choice(state: &AppState, method: VoiceMethod) -> Result<VoiceChoice, ApiError> {
    let cloud = match state.ai.model_for(qubite_ai::voice::STT_TASK).await {
        Ok(model) => sqlx::query_scalar("SELECT provider_id FROM ai_models WHERE id = $1")
            .bind(model)
            .fetch_optional(state.db.pool())
            .await
            .map_err(voice_db_error)?,
        Err(_) => None,
    };
    Ok(VoiceChoice { method, cloud })
}

async fn voice_method(state: &AppState, owner: Uuid) -> Result<VoiceMethod, ApiError> {
    let method: Option<String> =
        sqlx::query_scalar("SELECT method FROM voice_prefs WHERE account_id = $1")
            .bind(owner)
            .fetch_optional(state.db.pool())
            .await
            .map_err(voice_db_error)?;
    serde_json::from_value(json!(method.as_deref().unwrap_or("cloud")))
        .map_err(|_| ApiError::internal())
}

/// Способ распознавания голосовых записей.
#[utoipa::path(get, path = "/api/v1/voice/prefs", tag = "inbox",
    responses(
        (status = 200, description = "Настройка", body = VoiceChoice),
        (status = 401, description = "Нужно войти", body = ApiErrorBody),
        (status = 403, description = "Нет права записи", body = ApiErrorBody),
    ))]
pub async fn voice_prefs(
    State(state): State<AppState>,
    session: Authenticated,
) -> Result<Json<VoiceChoice>, ApiError> {
    let proof = authorize::<Write>(&state, &session, qubite_inbox::MODULE).await?;
    let method = voice_method(&state, proof.account_id()).await?;
    Ok(Json(voice_choice(&state, method).await?))
}

/// Выбрать способ распознавания голосовых записей.
#[utoipa::path(put, path = "/api/v1/voice/prefs", tag = "inbox", request_body = VoicePrefs,
    responses(
        (status = 200, description = "Сохранено", body = VoiceChoice),
        (status = 401, description = "Нужно войти", body = ApiErrorBody),
        (status = 403, description = "Нет права записи", body = ApiErrorBody),
    ))]
pub async fn set_voice_prefs(
    State(state): State<AppState>,
    session: Authenticated,
    Json(prefs): Json<VoicePrefs>,
) -> Result<Json<VoiceChoice>, ApiError> {
    let proof = authorize::<Write>(&state, &session, qubite_inbox::MODULE).await?;
    sqlx::query(
        "INSERT INTO voice_prefs (account_id, method) VALUES ($1, $2) \
         ON CONFLICT (account_id) DO UPDATE SET method = EXCLUDED.method, updated_at = now()",
    )
    .bind(proof.account_id())
    .bind(as_text(prefs.method))
    .execute(state.db.pool())
    .await
    .map_err(voice_db_error)?;
    Ok(Json(voice_choice(&state, prefs.method).await?))
}

/// Аудио вместе с необязательным текстом, распознанным на устройстве.
#[derive(Debug, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct VoiceCaptureRequest {
    id: Option<Uuid>,
    audio_base64: String,
    /// audio/webm, audio/ogg, audio/mp4, audio/wav, audio/mpeg (можно с codecs).
    mime: String,
    duration_ms: u64,
    text: Option<String>,
    /// web (по умолчанию), desktop или android.
    source: Option<String>,
}

/// Аудио сохранено и при возможности распознано.
#[derive(Debug, Serialize, ToSchema)]
pub struct VoiceCaptureResponse {
    item: InboxItem,
    transcribed: bool,
    /// Почему осталась только запись; null, если текст получен.
    reason: Option<String>,
}

fn invalid_voice(message: &str) -> ApiError {
    ApiError::new(StatusCode::BAD_REQUEST, "invalid", message)
}

async fn transcribe_voice(
    state: &AppState,
    session: &Authenticated,
    id: Uuid,
    audio: Vec<u8>,
    mime: &str,
    request: &VoiceCaptureRequest,
) -> Result<String, String> {
    let auth = authorize::<qubite_policy::UseAi>(state, session, qubite_inbox::MODULE)
        .await
        .map_err(|_| "Нет разрешения на AI-распознавание".to_owned())?;
    let result = tokio::time::timeout(std::time::Duration::from_secs(15), async {
        let model = state.ai.model_for(qubite_ai::voice::STT_TASK).await?;
        state
            .ai
            .transcribe(
                &auth,
                qubite_ai::ListenRequest {
                    request_id: format!("inbox:{id}:transcribe"),
                    model,
                    audio,
                    mime: mime.to_owned(),
                    language: None,
                    duration_ms: request.duration_ms,
                },
            )
            .await
    })
    .await;
    match result {
        Ok(Ok(heard))
            if !heard.text.trim().is_empty()
                && heard.text.chars().count() <= qubite_inbox::MAX_BODY_CHARS =>
        {
            Ok(heard.text)
        }
        _ => Err("Не удалось распознать речь. Аудиозапись сохранена".into()),
    }
}

/// Сколько записей принимается одновременно (см. комментарий в `capture_voice`).
static VOICE_SLOTS: tokio::sync::Semaphore = tokio::sync::Semaphore::const_new(4);

/// Сохранить голосовую запись во Входящие.
#[utoipa::path(post, path = "/api/v1/inbox/voice", tag = "inbox", request_body = VoiceCaptureRequest,
    responses(
        (status = 201, description = "Запись сохранена", body = VoiceCaptureResponse),
        (status = 200, description = "Этот ID уже сохранён", body = VoiceCaptureResponse),
        (status = 400, description = "Неверная или слишком большая запись", body = ApiErrorBody),
        (status = 401, description = "Нужно войти", body = ApiErrorBody),
        (status = 403, description = "Нет права записи", body = ApiErrorBody),
        (status = 404, description = "ID недоступен", body = ApiErrorBody),
        (status = 409, description = "В браузере вошёл другой аккаунт (`account_mismatch`)", body = ApiErrorBody),
    ))]
pub async fn capture_voice(
    State(state): State<AppState>,
    session: Authenticated,
    headers: axum::http::HeaderMap,
    request: Result<Json<VoiceCaptureRequest>, axum::extract::rejection::JsonRejection>,
) -> Result<(StatusCode, Json<VoiceCaptureResponse>), ApiError> {
    match capture_voice_inner(&state, &session, &headers, request, false).await? {
        VoiceOutcome::Saved(status, item) => Ok((status, Json(*item))),
        VoiceOutcome::Transcript(_) => Err(ApiError::internal()),
    }
}

#[derive(Debug, Serialize, ToSchema)]
pub struct CommandTranscript {
    /// Текст для dispatch. При отсутствии текста аудио осталось во Входящих.
    text: Option<String>,
}

#[utoipa::path(post, path = "/api/command/voice", tag = "agent", request_body = VoiceCaptureRequest,
    responses(
        (status = 200, description = "Текст для Command или аудио во Входящих", body = CommandTranscript),
        (status = 400, description = "Неверная запись", body = ApiErrorBody),
        (status = 401, description = "Нужно войти", body = ApiErrorBody),
        (status = 403, description = "Нет доступа", body = ApiErrorBody)
    ))]
pub async fn command_voice(
    State(state): State<AppState>,
    session: Authenticated,
    headers: axum::http::HeaderMap,
    request: Result<Json<VoiceCaptureRequest>, axum::extract::rejection::JsonRejection>,
) -> Result<Json<CommandTranscript>, ApiError> {
    crate::command::authorize(&state, &session).await?;
    let text = match capture_voice_inner(&state, &session, &headers, request, true).await? {
        VoiceOutcome::Saved(_, item) => item.transcribed.then_some(item.item.body),
        VoiceOutcome::Transcript(text) => Some(text),
    };
    Ok(Json(CommandTranscript { text }))
}

enum VoiceOutcome {
    Saved(StatusCode, Box<VoiceCaptureResponse>),
    Transcript(String),
}

async fn capture_voice_inner(
    state: &AppState,
    session: &Authenticated,
    headers: &axum::http::HeaderMap,
    request: Result<Json<VoiceCaptureRequest>, axum::extract::rejection::JsonRejection>,
    for_command: bool,
) -> Result<VoiceOutcome, ApiError> {
    use base64::Engine;

    // Запись могла ждать сети в очереди браузера: чья она — говорит заголовок.
    crate::auth::require_account_header(session, headers)?;

    let proof = authorize::<Write>(state, session, qubite_inbox::MODULE).await?;
    let Json(request) =
        request.map_err(|_| invalid_voice("Неверная запись или тело больше 2 МБ"))?;
    let owner = proof.account_id();
    let source = request.source.as_deref().unwrap_or("web");
    if !matches!(source, "web" | "desktop" | "android") {
        return Err(invalid_voice("Источник: web, desktop или android"));
    }
    let extension = match request.mime.split(';').next().unwrap_or("").trim() {
        "audio/webm" => "webm",
        "audio/ogg" => "ogg",
        "audio/mp4" | "audio/x-m4a" => "m4a",
        "audio/wav" | "audio/x-wav" => "wav",
        "audio/mpeg" => "mp3",
        _ => return Err(invalid_voice("Неподдерживаемый формат аудио")),
    };
    // Шлюз знает audio/mp4, а не его псевдоним x-m4a.
    let mime = if extension == "m4a" {
        "audio/mp4"
    } else {
        request.mime.as_str()
    };
    if request.audio_base64.len() > qubite_ai::voice::MAX_AUDIO_BYTES.div_ceil(3) * 4 {
        return Err(invalid_voice("Аудиозапись слишком большая"));
    }
    let audio = base64::engine::general_purpose::STANDARD
        .decode(&request.audio_base64)
        .map_err(|_| invalid_voice("Неверное кодирование аудио"))?;
    if audio.is_empty() || audio.len() > qubite_ai::voice::MAX_AUDIO_BYTES {
        return Err(invalid_voice("Аудиозапись пустая или слишком большая"));
    }
    if request.duration_ms == 0 || request.duration_ms > qubite_ai::voice::MAX_SECONDS * 1000 {
        return Err(invalid_voice("Длительность записи: от 1 мс до 120 секунд"));
    }
    if request
        .text
        .as_ref()
        .is_some_and(|text| text.chars().count() > qubite_inbox::MAX_BODY_CHARS)
    {
        return Err(invalid_voice("Текст записи слишком длинный"));
    }
    let id = request.id.unwrap_or_else(Uuid::now_v7);
    // Настройку читаем до транзакции, а число одновременных приёмов ограничено:
    // шлюзу и записи нужны соединения пула сверх того, что держит транзакция.
    let method = voice_method(state, owner).await?;
    let _slot = VOICE_SLOTS
        .acquire()
        .await
        .map_err(|_| ApiError::internal())?;
    let mut tx = state.db.pool().begin().await.map_err(voice_db_error)?;
    // Один ID — одна запись и один вызов шлюза даже при параллельных повторах.
    sqlx::query("SELECT pg_advisory_xact_lock(hashtextextended($1, 0))")
        .bind(id.to_string())
        .execute(&mut *tx)
        .await
        .map_err(voice_db_error)?;
    if let Some(object) = qubite_objects::objects::get_any(&mut tx, id)
        .await
        .map_err(objects_error)?
    {
        if object.owner_id != owner || object.object_type != qubite_inbox::ITEM_TYPE {
            return Err(not_found());
        }
        let (transcribed, reason): (bool, Option<String>) = sqlx::query_as(
            "SELECT transcribed, reason FROM inbox_voice_captures WHERE object_id = $1",
        )
        .bind(id)
        .fetch_optional(&mut *tx)
        .await
        .map_err(voice_db_error)?
        .ok_or_else(not_found)?;
        let item = qubite_inbox::get(&mut tx, owner, id)
            .await
            .map_err(objects_error)?
            .ok_or_else(not_found)?;
        return Ok(VoiceOutcome::Saved(
            StatusCode::OK,
            Box::new(VoiceCaptureResponse {
                item: item.into(),
                transcribed,
                reason,
            }),
        ));
    }
    let text = recognize_voice(state, session, id, &audio, mime, &request, method).await;
    if for_command && let Ok(text) = &text {
        if matches!(method, VoiceMethod::OwnKey) {
            qubite_objects::audit::record(
                &mut tx,
                qubite_objects::NewAuditEntry {
                    actor_id: Some(owner),
                    action: "voice.own_key.transcribe".into(),
                    target_kind: "command".into(),
                    target_id: Some(id.to_string()),
                    after: Some(json!({ "transcribed": true, "cost_usd": 0 })),
                    request_id: Some(format!("inbox:{id}:transcribe")),
                    ..Default::default()
                },
            )
            .await
            .map_err(objects_error)?;
        }
        tx.commit().await.map_err(voice_db_error)?;
        return Ok(VoiceOutcome::Transcript(text.clone()));
    }
    let blob = state
        .blobs
        .put(&mut tx, audio.as_slice(), mime)
        .await
        .map_err(objects_error)?;
    let (body, transcribed, reason) = match text {
        Ok(text) => (text, true, None),
        Err(reason) => ("Голосовая запись".to_owned(), false, Some(reason)),
    };
    let rules = Rules {
        registry: state.sync.clone(),
        strict: true,
        writable: Some([qubite_inbox::MODULE.to_owned()].into()),
        readable: None,
    };
    let op = Operation {
        op_id: Uuid::now_v7(),
        object_id: id,
        base_revision: None,
        kind: OpKind::Create {
            object_type: qubite_inbox::ITEM_TYPE.into(),
            title: qubite_inbox::title_from(&body),
            fields: Some(json!({ "body": body, "kind": "voice", "source": source })),
        },
    };
    match qubite_sync_server::apply_in(&mut tx, owner, session.0.id, &op, &rules)
        .await
        .map_err(sync_error)?
    {
        OpResult::Applied { .. } => {}
        _ => return Err(invalid_voice("Не удалось создать голосовую запись")),
    }
    qubite_objects::files::attach(&mut tx, id, &blob, &format!("voice.{extension}"), owner)
        .await
        .map_err(objects_error)?;
    sqlx::query(
        "INSERT INTO inbox_voice_captures (object_id, transcribed, reason) VALUES ($1, $2, $3)",
    )
    .bind(id)
    .bind(transcribed)
    .bind(&reason)
    .execute(&mut *tx)
    .await
    .map_err(voice_db_error)?;
    if matches!(method, VoiceMethod::OwnKey) {
        // D-854: отдельный аудит вместо расходов шлюза, цена платформы — ноль.
        qubite_objects::audit::record(
            &mut tx,
            qubite_objects::NewAuditEntry {
                actor_id: Some(owner),
                action: "voice.own_key.transcribe".into(),
                target_kind: "inbox_item".into(),
                target_id: Some(id.to_string()),
                after: Some(json!({ "transcribed": transcribed, "cost_usd": 0 })),
                request_id: Some(format!("inbox:{id}:transcribe")),
                ..Default::default()
            },
        )
        .await
        .map_err(objects_error)?;
    }
    let item = qubite_inbox::get(&mut tx, owner, id)
        .await
        .map_err(objects_error)?
        .ok_or_else(not_found)?;
    tx.commit().await.map_err(voice_db_error)?;
    Ok(VoiceOutcome::Saved(
        StatusCode::CREATED,
        Box::new(VoiceCaptureResponse {
            item: item.into(),
            transcribed,
            reason,
        }),
    ))
}

async fn recognize_voice(
    state: &AppState,
    session: &Authenticated,
    id: Uuid,
    audio: &[u8],
    mime: &str,
    request: &VoiceCaptureRequest,
    method: VoiceMethod,
) -> Result<String, String> {
    match method {
        VoiceMethod::Cloud => {
            transcribe_voice(state, session, id, audio.to_vec(), mime, request).await
        }
        VoiceMethod::Device | VoiceMethod::Local => request
            .text
            .clone()
            .filter(|text| !text.trim().is_empty())
            .ok_or_else(|| "Устройство не передало распознанный текст".to_owned()),
        VoiceMethod::OwnKey => {
            crate::voice_key::transcribe(state, session.0.account_id, audio.to_vec(), mime).await
        }
    }
}
