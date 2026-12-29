//! Тетрадь для других: ссылка со сроком и паролем, люди, которые открыли её у себя, и
//! комментарии к местам на листе.
//!
//! Адрес ссылки показывается один раз: в базе лежит только хеш. Кто не вошёл в Qubite,
//! видит по ссылке картинки листов и, если разрешено, оставляет комментарии; кто вошёл —
//! может открыть тетрадь у себя ([`join`]) и рисовать в ней вместе с хозяином.

use std::{
    collections::HashMap,
    sync::{Mutex, OnceLock},
    time::{Duration, Instant},
};

use axum::{
    Json,
    extract::{Path, Query, State, rejection::JsonRejection},
    http::{HeaderMap, StatusCode},
    response::Response,
};
use qubite_policy::{Read, Write};
use serde::{Deserialize, Serialize};
use sqlx::PgConnection;
use time::OffsetDateTime;
use utoipa::{IntoParams, ToSchema};
use uuid::Uuid;

use super::{
    InkAccess, InkPageInfo, MODULE, connection, db_error, invalid, label, not_found, owned,
    picture, reach, sheets,
};
use crate::{
    AppState,
    auth::{ApiError, ApiErrorBody, Authenticated},
    modules::authorize,
};

const MAX_LINKS: i64 = 20;
const MAX_COMMENTS: i64 = 2_000;
/// Столько раз можно ошибиться паролем ссылки за [`TRIES_FOR`].
const TRIES: u32 = 10;
const TRIES_FOR: Duration = Duration::from_secs(600);

fn no_link() -> ApiError {
    ApiError::new(
        StatusCode::NOT_FOUND,
        "not_found",
        "Ссылка не работает: её закрыли или вышел срок",
    )
}

// ---------------------------------------------------------------- хозяину

#[derive(Debug, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct InkLinkNew {
    /// `view`, `comment` или `edit`.
    access: InkAccess,
    /// От 4 знаков; нет — без пароля.
    password: Option<String>,
    /// Сколько дней работает, 1–365; нет — пока не закроют.
    days: Option<i32>,
}

/// Новая ссылка. `token` больше нигде не показывается.
#[derive(Debug, Serialize, ToSchema)]
pub struct InkLinkMade {
    id: Uuid,
    /// Адрес на сайте — `/r/{token}`.
    token: String,
}

#[derive(Debug, Serialize, ToSchema, sqlx::FromRow)]
pub struct InkLinkView {
    id: Uuid,
    access: String,
    has_password: bool,
    #[serde(with = "time::serde::rfc3339::option")]
    expires_at: Option<OffsetDateTime>,
    #[serde(with = "time::serde::rfc3339")]
    created_at: OffsetDateTime,
    /// Сколько раз открывали.
    opened: i64,
}

#[derive(Debug, Serialize, ToSchema, sqlx::FromRow)]
pub struct InkMember {
    account_id: Uuid,
    name: String,
    access: String,
    #[serde(with = "time::serde::rfc3339")]
    joined_at: OffsetDateTime,
}

#[derive(Debug, Serialize, ToSchema)]
pub struct InkPeople {
    links: Vec<InkLinkView>,
    members: Vec<InkMember>,
}

/// Кому открыта тетрадь: действующие ссылки и люди.
#[utoipa::path(get, path = "/api/v1/ink/{id}/people", tag = "ink", operation_id = "ink_people",
    params(("id" = Uuid, Path, description = "ID тетради")),
    responses(
        (status = 200, description = "Ссылки и люди", body = InkPeople),
        (status = 404, description = "Нет такой тетради или чужая", body = ApiErrorBody),
    ))]
pub async fn people(
    State(state): State<AppState>,
    session: Authenticated,
    Path(id): Path<Uuid>,
) -> Result<Json<InkPeople>, ApiError> {
    authorize::<Read>(&state, &session, MODULE).await?;
    let mut conn = connection(&state).await?;
    owned(&mut conn, session.0.account_id, id).await?;
    let links = sqlx::query_as(
        "SELECT id, access, password_hash IS NOT NULL AS has_password, expires_at, created_at, opened \
         FROM ink_links WHERE notebook_id = $1 AND revoked_at IS NULL \
             AND (expires_at IS NULL OR expires_at > now()) ORDER BY created_at DESC",
    )
    .bind(id)
    .fetch_all(&mut *conn)
    .await
    .map_err(db_error)?;
    let members = sqlx::query_as(
        "SELECT m.account_id, coalesce(nullif(a.display_name, ''), split_part(a.email, '@', 1)) AS name, \
             m.access, m.joined_at \
         FROM ink_members m JOIN accounts a ON a.id = m.account_id \
         LEFT JOIN ink_links l ON l.id = m.link_id \
         WHERE m.notebook_id = $1 AND (l.expires_at IS NULL OR l.expires_at > now()) \
         ORDER BY m.joined_at",
    )
    .bind(id)
    .fetch_all(&mut *conn)
    .await
    .map_err(db_error)?;
    Ok(Json(InkPeople { links, members }))
}

/// Сделать ссылку.
#[utoipa::path(post, path = "/api/v1/ink/{id}/links", tag = "ink", operation_id = "ink_link_create", request_body = InkLinkNew,
    params(("id" = Uuid, Path, description = "ID тетради")),
    responses(
        (status = 200, description = "Адрес — только сейчас", body = InkLinkMade),
        (status = 400, description = "Неверный пароль, срок или ссылок уже 20", body = ApiErrorBody),
        (status = 404, description = "Нет такой тетради или чужая", body = ApiErrorBody),
    ))]
pub async fn create_link(
    State(state): State<AppState>,
    session: Authenticated,
    Path(id): Path<Uuid>,
    input: Result<Json<InkLinkNew>, JsonRejection>,
) -> Result<Json<InkLinkMade>, ApiError> {
    authorize::<Write>(&state, &session, MODULE).await?;
    let Json(input) = input.map_err(|_| invalid("Нужно access: view, comment или edit"))?;
    if input.access == InkAccess::Owner {
        return Err(invalid("access — view, comment или edit"));
    }
    if input.days.is_some_and(|days| !(1..=365).contains(&days)) {
        return Err(invalid("Срок — от 1 до 365 дней"));
    }
    let password_hash = match input.password.as_deref().map(str::trim) {
        None | Some("") => None,
        Some(password) if !(4..=100).contains(&password.chars().count()) => {
            return Err(invalid("Пароль — от 4 до 100 знаков"));
        }
        Some(password) => Some(state.auth.passwords.hash(password).await.map_err(|error| {
            tracing::error!(%error, "Рисование: пароль ссылки не посчитан");
            ApiError::internal()
        })?),
    };
    let account = session.0.account_id;
    let mut conn = connection(&state).await?;
    owned(&mut conn, account, id).await?;
    let count: i64 = sqlx::query_scalar(
        "SELECT count(*) FROM ink_links WHERE notebook_id = $1 AND revoked_at IS NULL \
             AND (expires_at IS NULL OR expires_at > now())",
    )
    .bind(id)
    .fetch_one(&mut *conn)
    .await
    .map_err(db_error)?;
    if count >= MAX_LINKS {
        return Err(invalid("Ссылок уже 20 — закройте лишние"));
    }
    let link = Uuid::now_v7();
    let token = qubite_auth::random_token();
    sqlx::query(
        "INSERT INTO ink_links (id, notebook_id, token_hash, access, password_hash, expires_at, created_by) \
         VALUES ($1, $2, $3, $4, $5, now() + make_interval(days => $6), $7)",
    )
    .bind(link)
    .bind(id)
    .bind(qubite_auth::token_hash(&token))
    .bind(input.access.as_str())
    .bind(password_hash)
    .bind(input.days)
    .bind(account)
    .execute(&mut *conn)
    .await
    .map_err(db_error)?;
    Ok(Json(InkLinkMade { id: link, token }))
}

/// Закрыть ссылку. Те, кто пришёл по ней, тетрадь больше не видят.
#[utoipa::path(delete, path = "/api/v1/ink/{id}/links/{link}", tag = "ink", operation_id = "ink_link_remove",
    params(("id" = Uuid, Path, description = "ID тетради"), ("link" = Uuid, Path, description = "ID ссылки")),
    responses(
        (status = 204, description = "Закрыта"),
        (status = 404, description = "Нет такой тетради или чужая", body = ApiErrorBody),
    ))]
pub async fn remove_link(
    State(state): State<AppState>,
    session: Authenticated,
    Path((id, link)): Path<(Uuid, Uuid)>,
) -> Result<StatusCode, ApiError> {
    authorize::<Write>(&state, &session, MODULE).await?;
    let mut conn = connection(&state).await?;
    owned(&mut conn, session.0.account_id, id).await?;
    sqlx::query(
        "WITH closed AS (UPDATE ink_links SET revoked_at = now() \
             WHERE id = $2 AND notebook_id = $1 AND revoked_at IS NULL RETURNING id) \
         DELETE FROM ink_members WHERE notebook_id = $1 AND link_id IN (SELECT id FROM closed)",
    )
    .bind(id)
    .bind(link)
    .execute(&mut *conn)
    .await
    .map_err(db_error)?;
    Ok(StatusCode::NO_CONTENT)
}

/// Убрать человека (хозяин) или выйти самому.
#[utoipa::path(delete, path = "/api/v1/ink/{id}/members/{account}", tag = "ink", operation_id = "ink_member_remove",
    params(("id" = Uuid, Path, description = "ID тетради"), ("account" = Uuid, Path, description = "Кого убрать")),
    responses(
        (status = 204, description = "Готово"),
        (status = 404, description = "Нет такой тетради или чужая", body = ApiErrorBody),
    ))]
pub async fn remove_member(
    State(state): State<AppState>,
    session: Authenticated,
    Path((id, account)): Path<(Uuid, Uuid)>,
) -> Result<StatusCode, ApiError> {
    authorize::<Read>(&state, &session, MODULE).await?;
    let me = session.0.account_id;
    let mut conn = connection(&state).await?;
    if account != me {
        owned(&mut conn, me, id).await?;
    }
    sqlx::query("DELETE FROM ink_members WHERE notebook_id = $1 AND account_id = $2")
        .bind(id)
        .bind(account)
        .execute(&mut *conn)
        .await
        .map_err(db_error)?;
    Ok(StatusCode::NO_CONTENT)
}

// ---------------------------------------------------------------- по ссылке

#[derive(Debug, sqlx::FromRow)]
struct Link {
    id: Uuid,
    notebook_id: Uuid,
    access: String,
    password_hash: Option<String>,
    title: String,
    kind: String,
}

/// Действующая ссылка живой тетради.
async fn link_of(conn: &mut PgConnection, token: &str) -> Result<Link, ApiError> {
    if token.is_empty() || token.len() > 200 {
        return Err(no_link());
    }
    sqlx::query_as(
        "SELECT l.id, l.notebook_id, l.access, l.password_hash, o.title, n.kind \
         FROM ink_links l JOIN objects o ON o.id = l.notebook_id \
         JOIN ink_notebooks n ON n.object_id = l.notebook_id \
         WHERE l.token_hash = $1 AND l.revoked_at IS NULL \
             AND (l.expires_at IS NULL OR l.expires_at > now()) \
             AND o.deleted_at IS NULL AND n.trashed_at IS NULL",
    )
    .bind(qubite_auth::token_hash(token))
    .fetch_optional(&mut *conn)
    .await
    .map_err(db_error)?
    .ok_or_else(no_link)
}

/// Пропуск после верного пароля: посчитать его может только сервер, хранить не нужно.
fn pass_of(token: &str, password_hash: &str) -> String {
    qubite_auth::token_hash(&format!("ink-pass:{token}:{password_hash}"))
        .iter()
        .map(|byte| format!("{byte:02x}"))
        .collect()
}

/// Не больше [`TRIES`] ошибок пароля на ссылку за [`TRIES_FOR`].
fn tries() -> &'static Mutex<HashMap<Uuid, (u32, Instant)>> {
    static TRIED: OnceLock<Mutex<HashMap<Uuid, (u32, Instant)>>> = OnceLock::new();
    TRIED.get_or_init(Mutex::default)
}

fn too_many(link: Uuid) -> bool {
    let mut tried = tries().lock().expect("попытки");
    tried.retain(|_, (_, since)| since.elapsed() < TRIES_FOR);
    tried.get(&link).is_some_and(|(count, _)| *count >= TRIES)
}

fn missed(link: Uuid) {
    let mut tried = tries().lock().expect("попытки");
    tried.entry(link).or_insert((0, Instant::now())).0 += 1;
}

/// Верный пароль или пропуск — вернуть пропуск (пустой, если пароля у ссылки нет).
async fn enter(
    state: &AppState,
    link: &Link,
    token: &str,
    password: Option<&str>,
    pass: Option<&str>,
) -> Result<String, ApiError> {
    let Some(hash) = &link.password_hash else {
        return Ok(String::new());
    };
    let expected = pass_of(token, hash);
    // Сравниваем хеши: время сравнения ничего не говорит о самом пропуске.
    if pass.is_some_and(|pass| qubite_auth::token_hash(pass) == qubite_auth::token_hash(&expected))
    {
        return Ok(expected);
    }
    let need = |message: &str| ApiError::new(StatusCode::FORBIDDEN, "password_needed", message);
    let Some(password) = password.map(str::trim).filter(|value| !value.is_empty()) else {
        return Err(need("Нужен пароль"));
    };
    if too_many(link.id) {
        return Err(ApiError::new(
            StatusCode::TOO_MANY_REQUESTS,
            "too_many",
            "Слишком много попыток. Подождите десять минут",
        ));
    }
    let right = state
        .auth
        .passwords
        .verify(password, hash)
        .await
        .map_err(|error| {
            tracing::error!(%error, "Рисование: пароль ссылки не проверен");
            ApiError::internal()
        })?;
    if !right {
        missed(link.id);
        return Err(need("Пароль не подошёл"));
    }
    Ok(expected)
}

#[derive(Debug, Default, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct InkOpen {
    password: Option<String>,
    /// Пропуск из прошлого ответа: пароль второй раз не нужен.
    pass: Option<String>,
}

/// Тетрадь, открытая по ссылке.
#[derive(Debug, Serialize, ToSchema)]
pub struct InkShared {
    title: String,
    /// `pages` или `canvas`.
    kind: String,
    access: String,
    pages: Vec<InkPageInfo>,
    comments: Vec<InkComment>,
    /// Приложить к адресам картинок и комментариям (`?pass=`); пусто — ссылка без пароля.
    pass: String,
}

/// Открыть тетрадь по ссылке. Вход в Qubite не нужен.
#[utoipa::path(post, path = "/api/ink-link/{token}", tag = "ink", operation_id = "ink_shared", request_body = InkOpen,
    params(("token" = String, Path, description = "Из адреса ссылки")),
    responses(
        (status = 200, description = "Тетрадь", body = InkShared),
        (status = 403, description = "password_needed: нужен пароль или он не подошёл", body = ApiErrorBody),
        (status = 404, description = "Ссылку закрыли или вышел срок", body = ApiErrorBody),
        (status = 429, description = "Слишком много попыток", body = ApiErrorBody),
    ))]
pub async fn shared(
    State(state): State<AppState>,
    Path(token): Path<String>,
    input: Option<Json<InkOpen>>,
) -> Result<Json<InkShared>, ApiError> {
    let input = input.map(|Json(input)| input).unwrap_or_default();
    let mut conn = connection(&state).await?;
    let link = link_of(&mut conn, &token).await?;
    let pass = enter(
        &state,
        &link,
        &token,
        input.password.as_deref(),
        input.pass.as_deref(),
    )
    .await?;
    if input.pass.is_none() {
        sqlx::query("UPDATE ink_links SET opened = opened + 1 WHERE id = $1")
            .bind(link.id)
            .execute(&mut *conn)
            .await
            .map_err(db_error)?;
    }
    Ok(Json(InkShared {
        pages: sheets(&mut conn, link.notebook_id, false).await?,
        comments: comments_of(&mut conn, link.notebook_id, None).await?,
        title: link.title,
        kind: link.kind,
        access: link.access,
        pass,
    }))
}

#[derive(Debug, Deserialize, IntoParams)]
pub struct PassQuery {
    /// Пропуск ссылки с паролем.
    pass: Option<String>,
}

/// Картинка листа по ссылке.
#[utoipa::path(get, path = "/api/ink-link/{token}/pages/{page}/preview", tag = "ink", operation_id = "ink_shared_preview",
    params(("token" = String, Path, description = "Из адреса ссылки"), ("page" = Uuid, Path, description = "ID страницы"), PassQuery),
    responses(
        (status = 200, description = "WebP, PNG или JPEG", content_type = "image/webp", body = Vec<u8>),
        (status = 304, description = "Не изменилась"),
        (status = 403, description = "Нужен пропуск", body = ApiErrorBody),
        (status = 404, description = "Ссылку закрыли или картинки нет", body = ApiErrorBody),
    ))]
pub async fn shared_preview(
    State(state): State<AppState>,
    Path((token, page)): Path<(String, String)>,
    Query(query): Query<PassQuery>,
    headers: HeaderMap,
) -> Result<Response, ApiError> {
    // Сначала ссылка: по чужому адресу не видно даже, что с запросом не так.
    let mut conn = connection(&state).await?;
    let link = link_of(&mut conn, &token).await?;
    enter(&state, &link, &token, None, query.pass.as_deref()).await?;
    let page = Uuid::parse_str(&page).map_err(|_| not_found())?;
    // Лист убрали в корзину — гостю его больше не видно, даже если адрес он запомнил.
    let alive: bool = sqlx::query_scalar(
        "SELECT EXISTS (SELECT 1 FROM ink_pages \
             WHERE notebook_id = $1 AND page_id = $2 AND trashed_at IS NULL)",
    )
    .bind(link.notebook_id)
    .bind(page)
    .fetch_one(&mut *conn)
    .await
    .map_err(db_error)?;
    if !alive {
        return Err(not_found());
    }
    picture(&mut conn, link.notebook_id, page, &headers).await
}

#[derive(Debug, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct InkJoin {
    token: String,
    password: Option<String>,
    /// Или пропуск, который дали после верного пароля: страницу обновили, а пароль уже не помнят.
    pass: Option<String>,
}

#[derive(Debug, Serialize, ToSchema)]
pub struct InkJoined {
    id: Uuid,
    access: String,
}

/// Открыть тетрадь по ссылке у себя: она появится в «Рисовании» рядом со своими.
#[utoipa::path(post, path = "/api/v1/ink/join", tag = "ink", operation_id = "ink_join", request_body = InkJoin,
    responses(
        (status = 200, description = "Тетрадь теперь и ваша", body = InkJoined),
        (status = 403, description = "Нужен пароль или нет Рисования", body = ApiErrorBody),
        (status = 404, description = "Ссылку закрыли или вышел срок", body = ApiErrorBody),
    ))]
pub async fn join(
    State(state): State<AppState>,
    session: Authenticated,
    input: Result<Json<InkJoin>, JsonRejection>,
) -> Result<Json<InkJoined>, ApiError> {
    authorize::<Write>(&state, &session, MODULE).await?;
    let Json(input) = input.map_err(|_| invalid("Нужен token"))?;
    let account = session.0.account_id;
    let mut conn = connection(&state).await?;
    let link = link_of(&mut conn, &input.token).await?;
    enter(
        &state,
        &link,
        &input.token,
        input.password.as_deref(),
        input.pass.as_deref(),
    )
    .await?;
    if let Ok((_, InkAccess::Owner)) =
        reach(&mut conn, account, link.notebook_id, InkAccess::Owner).await
    {
        return Ok(Json(InkJoined {
            id: link.notebook_id,
            access: InkAccess::Owner.as_str().into(),
        }));
    }
    // Прежний доступ кончился вместе со сроком своей ссылки: он не в счёт.
    sqlx::query(
        "DELETE FROM ink_members m USING ink_links l \
         WHERE m.notebook_id = $1 AND m.account_id = $2 AND l.id = m.link_id AND l.expires_at <= now()",
    )
    .bind(link.notebook_id)
    .bind(account)
    .execute(&mut *conn)
    .await
    .map_err(db_error)?;
    // Пришёл по второй ссылке — остаётся больший доступ, а из равных тот, что дольше.
    let access: String = sqlx::query_scalar(
        "INSERT INTO ink_members (notebook_id, account_id, access, link_id) VALUES ($1, $2, $3, $4) \
         ON CONFLICT (notebook_id, account_id) DO UPDATE SET \
             access = CASE WHEN array_position(ARRAY['view','comment','edit'], EXCLUDED.access) \
                 > array_position(ARRAY['view','comment','edit'], ink_members.access) \
                 THEN EXCLUDED.access ELSE ink_members.access END, \
             link_id = CASE WHEN array_position(ARRAY['view','comment','edit'], EXCLUDED.access) \
                 > array_position(ARRAY['view','comment','edit'], ink_members.access) \
                 OR EXCLUDED.access = ink_members.access \
                     AND (SELECT coalesce(expires_at, 'infinity') FROM ink_links WHERE id = EXCLUDED.link_id) \
                         > (SELECT coalesce(expires_at, 'infinity') FROM ink_links WHERE id = ink_members.link_id) \
                 THEN EXCLUDED.link_id ELSE ink_members.link_id END \
         RETURNING access",
    )
    .bind(link.notebook_id)
    .bind(account)
    .bind(&link.access)
    .bind(link.id)
    .fetch_one(&mut *conn)
    .await
    .map_err(db_error)?;
    Ok(Json(InkJoined {
        id: link.notebook_id,
        access,
    }))
}

// ---------------------------------------------------------------- комментарии

#[derive(Debug, Serialize, ToSchema, sqlx::FromRow)]
pub struct InkComment {
    id: Uuid,
    page_id: Uuid,
    /// Ответ на этот комментарий.
    parent_id: Option<Uuid>,
    /// Место в единицах листа.
    x: f32,
    y: f32,
    author: String,
    /// Мой: можно поправить и удалить.
    mine: bool,
    body: String,
    #[serde(with = "time::serde::rfc3339")]
    created_at: OffsetDateTime,
    #[serde(with = "time::serde::rfc3339::option")]
    resolved_at: Option<OffsetDateTime>,
}

#[derive(Debug, Serialize, ToSchema)]
pub struct InkComments {
    items: Vec<InkComment>,
}

async fn comments_of(
    conn: &mut PgConnection,
    id: Uuid,
    me: Option<Uuid>,
) -> Result<Vec<InkComment>, ApiError> {
    sqlx::query_as(
        // Лист в корзине — и комментарии к нему не видны; вернут лист — вернутся и они.
        "SELECT c.id, c.page_id, c.parent_id, c.x, c.y, c.author_name AS author, \
             coalesce(c.author_id = $2, false) AS mine, c.body, c.created_at, c.resolved_at \
         FROM ink_comments c JOIN ink_pages p \
             ON p.notebook_id = c.notebook_id AND p.page_id = c.page_id AND p.trashed_at IS NULL \
         WHERE c.notebook_id = $1 ORDER BY c.created_at, c.id",
    )
    .bind(id)
    .bind(me)
    .fetch_all(&mut *conn)
    .await
    .map_err(db_error)
}

/// Комментарии тетради, старые сверху.
#[utoipa::path(get, path = "/api/v1/ink/{id}/comments", tag = "ink", operation_id = "ink_comments",
    params(("id" = Uuid, Path, description = "ID тетради")),
    responses(
        (status = 200, description = "Все", body = InkComments),
        (status = 404, description = "Нет такой тетради или чужая", body = ApiErrorBody),
    ))]
pub async fn comments(
    State(state): State<AppState>,
    session: Authenticated,
    Path(id): Path<Uuid>,
) -> Result<Json<InkComments>, ApiError> {
    authorize::<Read>(&state, &session, MODULE).await?;
    let me = session.0.account_id;
    let mut conn = connection(&state).await?;
    reach(&mut conn, me, id, InkAccess::View).await?;
    Ok(Json(InkComments {
        items: comments_of(&mut conn, id, Some(me)).await?,
    }))
}

#[derive(Debug, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct InkCommentNew {
    /// ID даёт устройство: повтор не создаёт второй комментарий.
    id: Uuid,
    page_id: Uuid,
    parent_id: Option<Uuid>,
    x: f32,
    y: f32,
    body: String,
    /// Как подписать гостя по ссылке; у вошедшего — имя аккаунта.
    name: Option<String>,
}

async fn write_comment(
    conn: &mut PgConnection,
    id: Uuid,
    input: InkCommentNew,
    author: Option<Uuid>,
    name: String,
) -> Result<(), ApiError> {
    // Абзацы в комментарии остаются, пустые строки по краям — нет.
    let body = input.body.replace('\0', "").trim().to_owned();
    if body.is_empty() || body.chars().count() > 2_000 {
        return Err(invalid("Комментарий — от 1 до 2000 знаков"));
    }
    if !input.x.is_finite() || !input.y.is_finite() {
        return Err(invalid("Неверное место"));
    }
    let count: i64 = sqlx::query_scalar("SELECT count(*) FROM ink_comments WHERE notebook_id = $1")
        .bind(id)
        .fetch_one(&mut *conn)
        .await
        .map_err(db_error)?;
    if count >= MAX_COMMENTS {
        return Err(invalid("В тетради уже 2000 комментариев"));
    }
    // Чужой лист и ответ на комментарий из другой тетради не проходят.
    let written = sqlx::query(
        "INSERT INTO ink_comments (id, notebook_id, page_id, parent_id, x, y, author_id, author_name, body) \
         SELECT $1, $2, $3, $4, $5, $6, $7, $8, $9 \
         WHERE EXISTS (SELECT 1 FROM ink_pages WHERE notebook_id = $2 AND page_id = $3) \
             AND ($4 IS NULL OR EXISTS (SELECT 1 FROM ink_comments WHERE id = $4 AND notebook_id = $2)) \
         ON CONFLICT (id) DO NOTHING",
    )
    .bind(input.id)
    .bind(id)
    .bind(input.page_id)
    .bind(input.parent_id)
    .bind(input.x)
    .bind(input.y)
    .bind(author)
    .bind(name)
    .bind(body)
    .execute(&mut *conn)
    .await
    .map_err(db_error)?
    .rows_affected();
    if written == 0 {
        let again: bool = sqlx::query_scalar(
            "SELECT EXISTS (SELECT 1 FROM ink_comments WHERE id = $1 AND notebook_id = $2)",
        )
        .bind(input.id)
        .bind(id)
        .fetch_one(&mut *conn)
        .await
        .map_err(db_error)?;
        if !again {
            return Err(not_found());
        }
    }
    Ok(())
}

/// Оставить комментарий у места на листе или ответить.
#[utoipa::path(post, path = "/api/v1/ink/{id}/comments", tag = "ink", operation_id = "ink_comment_create", request_body = InkCommentNew,
    params(("id" = Uuid, Path, description = "ID тетради")),
    responses(
        (status = 204, description = "Сохранён"),
        (status = 400, description = "Пустой или слишком длинный", body = ApiErrorBody),
        (status = 403, description = "Тетрадь дали только смотреть", body = ApiErrorBody),
        (status = 404, description = "Нет такой тетради или листа", body = ApiErrorBody),
    ))]
pub async fn create_comment(
    State(state): State<AppState>,
    session: Authenticated,
    Path(id): Path<Uuid>,
    input: Result<Json<InkCommentNew>, JsonRejection>,
) -> Result<StatusCode, ApiError> {
    authorize::<Read>(&state, &session, MODULE).await?;
    let Json(input) = input.map_err(|_| invalid("Нужны id, page_id, x, y и body"))?;
    let me = session.0.account_id;
    let mut conn = connection(&state).await?;
    reach(&mut conn, me, id, InkAccess::Comment).await?;
    let name = if session.0.display_name.trim().is_empty() {
        session
            .0
            .email
            .split('@')
            .next()
            .unwrap_or("Без имени")
            .to_owned()
    } else {
        session.0.display_name.clone()
    };
    let name = name.chars().take(60).collect();
    write_comment(&mut conn, id, input, Some(me), name).await?;
    Ok(StatusCode::NO_CONTENT)
}

/// Комментарий гостя по ссылке.
#[utoipa::path(post, path = "/api/ink-link/{token}/comments", tag = "ink", operation_id = "ink_shared_comment", request_body = InkCommentNew,
    params(("token" = String, Path, description = "Из адреса ссылки"), PassQuery),
    responses(
        (status = 204, description = "Сохранён"),
        (status = 400, description = "Нет имени или текста", body = ApiErrorBody),
        (status = 403, description = "По этой ссылке комментировать нельзя", body = ApiErrorBody),
        (status = 404, description = "Ссылку закрыли", body = ApiErrorBody),
    ))]
pub async fn shared_comment(
    State(state): State<AppState>,
    Path(token): Path<String>,
    Query(query): Query<PassQuery>,
    input: Result<Json<InkCommentNew>, JsonRejection>,
) -> Result<StatusCode, ApiError> {
    let mut conn = connection(&state).await?;
    let link = link_of(&mut conn, &token).await?;
    enter(&state, &link, &token, None, query.pass.as_deref()).await?;
    let Json(input) = input.map_err(|_| invalid("Нужны id, page_id, x, y, name и body"))?;
    let name = label(input.name.as_deref().unwrap_or_default(), 40, "Имя")?;
    if name.is_empty() {
        return Err(invalid("Как вас подписать?"));
    }
    if InkAccess::of(&link.access) < InkAccess::Comment {
        return Err(ApiError::new(
            StatusCode::FORBIDDEN,
            "forbidden",
            "По этой ссылке можно только смотреть",
        ));
    }
    write_comment(
        &mut conn,
        link.notebook_id,
        input,
        None,
        format!("{name} (по ссылке)"),
    )
    .await?;
    Ok(StatusCode::NO_CONTENT)
}

#[derive(Debug, Default, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct InkCommentChange {
    /// Поправить свой текст.
    body: Option<String>,
    /// `true` — решено, `false` — снова открыть.
    resolved: Option<bool>,
}

/// Поправить свой комментарий или отметить решённым.
#[utoipa::path(patch, path = "/api/v1/ink/{id}/comments/{comment}", tag = "ink", operation_id = "ink_comment_change", request_body = InkCommentChange,
    params(("id" = Uuid, Path, description = "ID тетради"), ("comment" = Uuid, Path, description = "ID комментария")),
    responses(
        (status = 204, description = "Готово"),
        (status = 404, description = "Нет такого комментария или он чужой", body = ApiErrorBody),
    ))]
pub async fn change_comment(
    State(state): State<AppState>,
    session: Authenticated,
    Path((id, comment)): Path<(Uuid, Uuid)>,
    input: Result<Json<InkCommentChange>, JsonRejection>,
) -> Result<StatusCode, ApiError> {
    authorize::<Read>(&state, &session, MODULE).await?;
    let Json(input) = input.map_err(|_| invalid("Нужно body или resolved"))?;
    let body = input
        .body
        .map(|body| {
            let body = body.replace('\0', "").trim().to_owned();
            if body.is_empty() || body.chars().count() > 2_000 {
                Err(invalid("Комментарий — от 1 до 2000 знаков"))
            } else {
                Ok(body)
            }
        })
        .transpose()?;
    let me = session.0.account_id;
    let mut conn = connection(&state).await?;
    reach(&mut conn, me, id, InkAccess::Comment).await?;
    let changed = sqlx::query(
        "UPDATE ink_comments SET body = coalesce($4, body), \
             resolved_at = CASE WHEN $5 THEN coalesce(resolved_at, now()) \
                 WHEN $5 = false THEN NULL ELSE resolved_at END \
         WHERE id = $2 AND notebook_id = $1 AND ($4 IS NULL OR author_id = $3)",
    )
    .bind(id)
    .bind(comment)
    .bind(me)
    .bind(body)
    .bind(input.resolved)
    .execute(&mut *conn)
    .await
    .map_err(db_error)?
    .rows_affected();
    if changed == 0 {
        return Err(not_found());
    }
    Ok(StatusCode::NO_CONTENT)
}

/// Удалить комментарий вместе с ответами: свой или, хозяину, любой.
#[utoipa::path(delete, path = "/api/v1/ink/{id}/comments/{comment}", tag = "ink", operation_id = "ink_comment_remove",
    params(("id" = Uuid, Path, description = "ID тетради"), ("comment" = Uuid, Path, description = "ID комментария")),
    responses(
        (status = 204, description = "Удалён"),
        (status = 404, description = "Нет такой тетради или чужая", body = ApiErrorBody),
    ))]
pub async fn remove_comment(
    State(state): State<AppState>,
    session: Authenticated,
    Path((id, comment)): Path<(Uuid, Uuid)>,
) -> Result<StatusCode, ApiError> {
    authorize::<Read>(&state, &session, MODULE).await?;
    let me = session.0.account_id;
    let mut conn = connection(&state).await?;
    let (_, access) = reach(&mut conn, me, id, InkAccess::Comment).await?;
    sqlx::query(
        "DELETE FROM ink_comments WHERE id = $2 AND notebook_id = $1 AND ($4 OR author_id = $3)",
    )
    .bind(id)
    .bind(comment)
    .bind(me)
    .bind(access == InkAccess::Owner)
    .execute(&mut *conn)
    .await
    .map_err(db_error)?;
    Ok(StatusCode::NO_CONTENT)
}
