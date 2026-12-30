//! Загрузка кусками: обрыв сети, закрытая вкладка и перезапуск сервера её не портят.
//!
//! Начали ([`start`]) → куски подряд ([`chunk`]) → последний байт пришёл, сервер сам проверяет
//! и кладёт файл (`checking` → `done`). После обрыва [`one`] говорит, откуда продолжить.

use std::{
    collections::{HashMap, HashSet},
    sync::{Arc, LazyLock, Mutex as StdMutex, PoisonError, Weak},
    time::Duration,
};

use axum::{
    Json,
    body::{Body, to_bytes},
    extract::{Path, Query, State, rejection::JsonRejection},
    http::{StatusCode, header},
    response::{IntoResponse, Response},
};
use qubite_objects::Sha256;
use qubite_policy::{Read, Write};
use serde::{Deserialize, Serialize};
use sqlx::{Connection, PgConnection};
use time::OffsetDateTime;
use tokio::sync::{Mutex as AsyncMutex, Semaphore};
use utoipa::{IntoParams, ToSchema};
use uuid::Uuid;

use super::{
    ApiErrorBody, DriveItem, MAX_CHUNK, MODULE, connection, db_error, invalid, items, name_of,
    no_space, own,
    store::{Place, StoreError},
    store_error,
};
use crate::{
    AppState,
    auth::{ApiError, Authenticated},
    modules::authorize,
};

/// Сколько ждём свободный слот под кусок, прежде чем ответить `busy`.
const SLOT_WAIT: Duration = Duration::from_secs(10);
/// Сколько ждём проверку последнего куска прямо в ответе: мелкий файл успевает за это время.
const FINISH_WAIT: Duration = Duration::from_secs(2);
/// Как часто [`spawn_unfinished`] подбирает то, что осталось после перезапуска.
const FINISH_EVERY: Duration = Duration::from_secs(60);
/// Сколько первых байт читаем из хранилища, чтобы узнать тип файла по новому имени.
const HEAD_BYTES: u64 = 512;
/// Сколько запросов к хранилищу идёт разом: список из 1000 загрузок не ждёт их по очереди.
const STORE_AT_ONCE: usize = 16;
/// Путь папки загрузки: длиннее или глубже — 400, иначе один запрос создаст тысячи папок.
const MAX_FOLDER_PATH: usize = 1024;
const MAX_FOLDER_DEPTH: usize = 64;

#[derive(Debug, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct DriveUploadNew {
    /// Идентификатор попытки: повтор POST после обрыва вернёт ту же загрузку.
    pub id: Option<Uuid>,
    /// Папка; нет — корень.
    pub parent_id: Option<Uuid>,
    /// Путь внутри неё, если загружают папку: `Лето/2026`. Чего нет — создастся.
    pub folder: Option<String>,
    pub name: String,
    /// Размер в байтах, 0 тоже можно.
    pub size: i64,
    /// Дата самого файла.
    #[serde(default, with = "time::serde::rfc3339::option")]
    pub modified_at: Option<OffsetDateTime>,
    /// Хеш содержимого (hex), если устройство его посчитало: такой файл уже есть — байты не
    /// нужны, а после загрузки сервер сверит.
    pub sha256: Option<String>,
    /// Если в этой папке уже лежит файл с тем же именем и тем же `sha256` — вернуть его без дубля.
    #[serde(default)]
    pub same: bool,
    /// Обновить существующий файл на месте, положив прежнюю версию в корзину.
    pub replaces: Option<Uuid>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, ToSchema)]
#[serde(rename_all = "snake_case")]
pub enum DriveUploadState {
    /// Ждёт кусок с места `offset`.
    Uploading,
    /// Все байты пришли, файл проверяется и кладётся на место; спросить ещё раз через секунду.
    Checking,
    /// Файл лежит на Диске: он в `item`.
    Done,
    /// Не вышло, почему — в `message`. Начать заново.
    Failed,
}

/// Загрузка: этот же ответ на начало, кусок и вопрос «как дела».
#[derive(Debug, Serialize, ToSchema)]
pub struct DriveUpload {
    pub id: Uuid,
    pub parent_id: Option<Uuid>,
    pub name: String,
    pub size: i64,
    /// Столько байт уже у сервера: следующий кусок — отсюда.
    pub offset: i64,
    pub state: DriveUploadState,
    pub message: Option<String>,
    pub item: Option<DriveItem>,
    #[serde(with = "time::serde::rfc3339")]
    pub created_at: OffsetDateTime,
}

/// Незаконченные загрузки: сайт предлагает их продолжить.
#[derive(Debug, Serialize, ToSchema)]
pub struct DriveUploads {
    pub items: Vec<DriveUpload>,
}

/// Строка `drive_uploads`.
#[derive(Debug, sqlx::FromRow)]
struct UploadRow {
    id: Uuid,
    owner_id: Uuid,
    parent_id: Option<Uuid>,
    name: String,
    size: i64,
    sha256: Option<Vec<u8>>,
    modified_at: OffsetDateTime,
    received: i64,
    state: String,
    message: Option<String>,
    item_id: Option<Uuid>,
    same: bool,
    replaces: Option<Uuid>,
    created_at: OffsetDateTime,
}

const COLUMNS: &str = "id, owner_id, parent_id, name, size, sha256, modified_at, received, state, \
     message, item_id, same, replaces, created_at";

fn upload_not_found() -> ApiError {
    ApiError::new(StatusCode::NOT_FOUND, "not_found", "Нет такой загрузки")
}

fn folder_missing() -> ApiError {
    ApiError::new(StatusCode::NOT_FOUND, "not_found", "Нет такой папки")
}

/// Тело ответа `busy`.
#[derive(Debug, Serialize)]
struct BusyBody {
    error: &'static str,
    message: &'static str,
}

/// Ошибка куска: обычная ошибка API или занятые слоты со своим заголовком `Retry-After`.
pub enum ChunkError {
    Api(ApiError),
    Busy,
}

impl From<ApiError> for ChunkError {
    fn from(error: ApiError) -> Self {
        Self::Api(error)
    }
}

impl IntoResponse for ChunkError {
    fn into_response(self) -> Response {
        match self {
            Self::Api(error) => error.into_response(),
            Self::Busy => (
                StatusCode::TOO_MANY_REQUESTS,
                [(header::RETRY_AFTER, "1")],
                Json(BusyBody {
                    error: "busy",
                    message: "Сейчас загружается слишком много файлов. Повторите через секунду",
                }),
            )
                .into_response(),
        }
    }
}

fn gap(have: i64) -> ApiError {
    ApiError::new(
        StatusCode::CONFLICT,
        "gap",
        format!("Кусок не с того места: уже принято {have} байт, продолжайте с них"),
    )
}

/// Хеш из запроса — 64 шестнадцатеричных знака.
fn sha_of(value: &str) -> Result<Sha256, ApiError> {
    Sha256::from_hex(value.trim()).map_err(|_| invalid("Не получилось разобрать отпечаток файла"))
}

/// Сколько байт уже у сервера, по строке загрузки.
fn offset_of(row: &UploadRow) -> i64 {
    match row.state.as_str() {
        "uploading" | "failed" => row.received.min(row.size).max(0),
        _ => row.size,
    }
}

async fn load_row(
    conn: &mut PgConnection,
    account: Uuid,
    id: Uuid,
) -> Result<Option<UploadRow>, ApiError> {
    let sql = format!("SELECT {COLUMNS} FROM drive_uploads WHERE id = $1 AND owner_id = $2");
    sqlx::query_as(sqlx::AssertSqlSafe(sql))
        .bind(id)
        .bind(account)
        .fetch_optional(&mut *conn)
        .await
        .map_err(db_error)
}

async fn load_any(conn: &mut PgConnection, id: Uuid) -> Result<Option<UploadRow>, ApiError> {
    let sql = format!("SELECT {COLUMNS} FROM drive_uploads WHERE id = $1");
    sqlx::query_as(sqlx::AssertSqlSafe(sql))
        .bind(id)
        .fetch_optional(&mut *conn)
        .await
        .map_err(db_error)
}

/// Ответ по строке загрузки; смещение считается из самой строки.
async fn reply(conn: &mut PgConnection, row: UploadRow) -> Result<DriveUpload, ApiError> {
    let account = row.owner_id;
    let offset = offset_of(&row);
    let item = match row.item_id {
        Some(item_id) => Some(own(&mut *conn, account, item_id).await?),
        None => None,
    };
    let state = match row.state.as_str() {
        "uploading" => DriveUploadState::Uploading,
        "checking" => DriveUploadState::Checking,
        "done" => DriveUploadState::Done,
        _ => DriveUploadState::Failed,
    };
    Ok(DriveUpload {
        id: row.id,
        parent_id: row.parent_id,
        name: row.name,
        size: row.size,
        offset,
        state,
        message: row.message,
        item,
        created_at: row.created_at,
    })
}

/// Условный перевод `uploading → checking`: выигрывает ровно один запрос, он и запускает проверку.
async fn claim_checking(conn: &mut PgConnection, id: Uuid) -> Result<bool, ApiError> {
    let updated = sqlx::query(
        "UPDATE drive_uploads SET state = 'checking', received = size, touched_at = now() \
         WHERE id = $1 AND state = 'uploading'",
    )
    .bind(id)
    .execute(&mut *conn)
    .await
    .map_err(db_error)?;
    Ok(updated.rows_affected() > 0)
}

/// Последний байт пришёл: переводим в `checking` (выигрывает один), ждём проверку и отвечаем.
async fn finish_tail(
    state: &AppState,
    conn: &mut PgConnection,
    account: Uuid,
    id: Uuid,
) -> Result<DriveUpload, ApiError> {
    if claim_checking(&mut *conn, id).await?
        && let Some(task) = try_spawn_finish(state.clone(), id)
    {
        let _ = tokio::time::timeout(FINISH_WAIT, task).await;
    }
    let row = load_row(&mut *conn, account, id)
        .await?
        .ok_or_else(upload_not_found)?;
    reply(&mut *conn, row).await
}

// ---------------------------------------------------------------- очередь кусков и проверок

/// Куски одной загрузки идут по очереди: повтор, пришедший в тот же миг, ждёт первого и видит,
/// что тот уже записал.
static UPLOAD_LOCKS: LazyLock<StdMutex<HashMap<Uuid, Weak<AsyncMutex<()>>>>> =
    LazyLock::new(|| StdMutex::new(HashMap::new()));

pub(super) async fn lock_upload(id: Uuid) -> tokio::sync::OwnedMutexGuard<()> {
    let lock = {
        let mut locks = UPLOAD_LOCKS.lock().unwrap_or_else(PoisonError::into_inner);
        match locks.get(&id).and_then(Weak::upgrade) {
            Some(lock) => lock,
            None => {
                let lock = Arc::new(AsyncMutex::new(()));
                if locks.len() >= 256 {
                    locks.retain(|_, weak| weak.strong_count() > 0);
                }
                locks.insert(id, Arc::downgrade(&lock));
                lock
            }
        }
    };
    lock.lock_owned().await
}

/// Загрузки, которые прямо сейчас проверяются в этом процессе: второй проверки не будет.
static FINISHING: LazyLock<StdMutex<HashSet<Uuid>>> =
    LazyLock::new(|| StdMutex::new(HashSet::new()));

struct FinishingGuard(Uuid);

impl Drop for FinishingGuard {
    fn drop(&mut self) {
        FINISHING
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .remove(&self.0);
    }
}

/// Запустить проверку загрузки, если она уже не идёт.
fn try_spawn_finish(state: AppState, id: Uuid) -> Option<tokio::task::JoinHandle<()>> {
    {
        let mut finishing = FINISHING.lock().unwrap_or_else(PoisonError::into_inner);
        if !finishing.insert(id) {
            return None;
        }
    }
    Some(tokio::spawn(async move {
        let _guard = FinishingGuard(id);
        if let Err(error) = finish_upload(&state, id).await {
            tracing::error!(?error, %id, "Диск: проверка загрузки не удалась");
        }
    }))
}

// ---------------------------------------------------------------- начало, куски, отмена

#[utoipa::path(get, path = "/api/v1/drive/uploads", tag = "drive", operation_id = "drive_uploads",
    responses((status = 200, description = "Незаконченные, старые сверху", body = DriveUploads)))]
pub async fn list(
    State(state): State<AppState>,
    session: Authenticated,
) -> Result<Json<DriveUploads>, ApiError> {
    authorize::<Read>(&state, &session, MODULE).await?;
    let account = session.0.account_id;
    let mut conn = connection(&state).await?;
    let sql = format!(
        "SELECT {COLUMNS} FROM drive_uploads WHERE owner_id = $1 AND state = 'uploading' \
         ORDER BY created_at, id"
    );
    let rows: Vec<UploadRow> = sqlx::query_as(sqlx::AssertSqlSafe(sql))
        .bind(account)
        .fetch_all(&mut *conn)
        .await
        .map_err(db_error)?;
    let ids: Vec<Uuid> = rows.iter().map(|row| row.id).collect();
    // Пока спрашиваем хранилище, соединение с базой не держим.
    drop(conn);
    let mut uploaded = uploaded_all(&state, &ids).await;
    let mut conn = connection(&state).await?;
    let mut items = Vec::with_capacity(rows.len());
    for row in rows {
        let have = if row.size > 0 {
            Some(uploaded.remove(&row.id).unwrap_or(Ok(0)))
        } else {
            None
        };
        items.push(present_from(&state, &mut conn, row, have).await?);
    }
    Ok(Json(DriveUploads { items }))
}

/// Сколько байт каждой загрузки уже в хранилище: спрашиваем по 16 сразу, а не по очереди.
async fn uploaded_all(state: &AppState, ids: &[Uuid]) -> HashMap<Uuid, Result<u64, StoreError>> {
    use futures_util::stream::{self, StreamExt};

    let store = &state.drive.store;
    let results: Vec<(Uuid, Result<u64, StoreError>)> = stream::iter(
        ids.iter()
            .copied()
            .map(|id| async move { (id, store.uploaded(id).await) }),
    )
    .buffer_unordered(STORE_AT_ONCE)
    .collect()
    .await;
    results.into_iter().collect()
}

/// Первые байты содержимого из хранилища: тип нового имени не должен зависеть от старого.
async fn head_of(state: &AppState, sha: Sha256, size: i64) -> Vec<u8> {
    let end = u64::try_from(size).unwrap_or(0).min(HEAD_BYTES);
    match state
        .drive
        .store
        .open(Place::whole(sha), Some(0..end))
        .await
    {
        Ok(opened) => to_bytes(opened.body, HEAD_BYTES as usize)
            .await
            .map(|bytes| bytes.to_vec())
            .unwrap_or_default(),
        Err(_) => Vec::new(),
    }
}

fn upload_id_taken() -> ApiError {
    ApiError::new(
        StatusCode::CONFLICT,
        "upload_id_taken",
        "Этот номер загрузки уже занят",
    )
}

fn is_unique_violation(error: &sqlx::Error) -> bool {
    error
        .as_database_error()
        .and_then(|db| db.code())
        .as_deref()
        == Some("23505")
}

/// Если загрузка с этим id уже есть: своя — возвращаем её, чужая — 409.
async fn existing_upload(
    conn: &mut PgConnection,
    account: Uuid,
    id: Uuid,
) -> Result<Option<UploadRow>, ApiError> {
    let Some(row) = load_any(conn, id).await? else {
        return Ok(None);
    };
    if row.owner_id != account {
        return Err(upload_id_taken());
    }
    Ok(Some(row))
}

/// Новым байтам нужно место: предел Диска и свободное на хранилище считаем и вставляем строку
/// одной транзакцией под замком, чтобы два одновременных начала не переполнили Диск.
/// Возвращает `(id, created)`: при повторе с тем же `input.id` — `(id, false)`.
async fn insert_upload(
    state: &AppState,
    conn: &mut PgConnection,
    account: Uuid,
    input: &DriveUploadNew,
    name: &str,
    modified_at: OffsetDateTime,
    promised: Option<Sha256>,
) -> Result<(Uuid, bool), ApiError> {
    let space = state.drive.store.space().await.map_err(store_error)?;
    let mut tx = conn.begin().await.map_err(db_error)?;
    sqlx::query("SELECT pg_advisory_xact_lock(hashtextextended('qubite.drive.uploads', 0))")
        .execute(&mut *tx)
        .await
        .map_err(db_error)?;
    if let Some(id) = input.id
        && existing_upload(&mut tx, account, id).await?.is_some()
    {
        tx.commit().await.map_err(db_error)?;
        return Ok((id, false));
    }
    // Все три суммы — одним запросом, чтобы завершение соседней загрузки не выпало между чтениями.
    let (occupied, reserved, received): (i64, i64, i64) = sqlx::query_as(
        "SELECT \
             (SELECT COALESCE(SUM(b.size), 0)::bigint FROM drive_blobs b \
              WHERE EXISTS (SELECT 1 FROM drive_items i WHERE i.sha256 = b.sha256)), \
             (SELECT COALESCE(SUM(size), 0)::bigint FROM drive_uploads \
              WHERE state IN ('uploading', 'checking')), \
             (SELECT COALESCE(SUM(received), 0)::bigint FROM drive_uploads \
              WHERE state IN ('uploading', 'checking'))",
    )
    .fetch_one(&mut *tx)
    .await
    .map_err(db_error)?;
    let available = items::room_of(&state.drive, occupied, reserved, received, space.free);
    if input.size > available {
        return Err(no_space());
    }
    let folder = input.folder.as_deref().unwrap_or("");
    let parent = items::folder_at(&mut tx, account, input.parent_id, folder).await?;
    let replaces = match input.replaces {
        Some(old_id) => sqlx::query_scalar::<_, Uuid>(
            "SELECT id FROM drive_items \
             WHERE id = $1 AND owner_id = $2 AND kind = 'file' AND trashed_at IS NULL",
        )
        .bind(old_id)
        .bind(account)
        .fetch_optional(&mut *tx)
        .await
        .map_err(db_error)?,
        None => None,
    };
    let id = input.id.unwrap_or_else(Uuid::now_v7);
    let inserted = sqlx::query(
        "INSERT INTO drive_uploads \
             (id, owner_id, parent_id, name, size, sha256, modified_at, state, same, replaces) \
         VALUES ($1, $2, $3, $4, $5, $6, $7, 'uploading', $8, $9)",
    )
    .bind(id)
    .bind(account)
    .bind(parent)
    .bind(name)
    .bind(input.size)
    .bind(promised.map(|sha| sha.0.to_vec()))
    .bind(modified_at)
    .bind(input.same)
    .bind(replaces)
    .execute(&mut *tx)
    .await;
    if let Err(error) = inserted {
        if input.id.is_some() && is_unique_violation(&error) {
            drop(tx);
            if existing_upload(conn, account, id).await?.is_some() {
                return Ok((id, false));
            }
        }
        return Err(db_error(error));
    }
    tx.commit().await.map_err(db_error)?;
    Ok((id, true))
}

/// Начать загрузку.
#[utoipa::path(post, path = "/api/v1/drive/uploads", tag = "drive", operation_id = "drive_upload_start", request_body = DriveUploadNew,
    responses(
        (status = 200, description = "`uploading` — слать куски; `done` — такой файл уже был", body = DriveUpload),
        (status = 400, description = "Плохое имя, размер или хеш", body = ApiErrorBody),
        (status = 404, description = "Нет такой папки", body = ApiErrorBody),
        (status = 409, description = "`upload_id_taken`: номер загрузки уже занят", body = ApiErrorBody),
        (status = 503, description = "`storage_offline`: хранилище не отвечает", body = ApiErrorBody),
        (status = 507, description = "`no_space`: не хватает места", body = ApiErrorBody),
    ))]
pub async fn start(
    State(state): State<AppState>,
    session: Authenticated,
    input: Result<Json<DriveUploadNew>, JsonRejection>,
) -> Result<Json<DriveUpload>, ApiError> {
    authorize::<Write>(&state, &session, MODULE).await?;
    let Json(input) = input.map_err(|_| invalid("Нужно имя, размер и папка"))?;
    let name = name_of(&input.name)?;
    if input.size < 0 {
        return Err(invalid("Размер файла не может быть меньше нуля"));
    }
    let promised = input.sha256.as_deref().map(sha_of).transpose()?;
    let modified_at = input.modified_at.unwrap_or_else(OffsetDateTime::now_utc);
    let account = session.0.account_id;
    let mut conn = connection(&state).await?;

    // Повтор POST с тем же идентификатором попытки возвращает уже созданную загрузку.
    if let Some(req_id) = input.id
        && let Some(row) = existing_upload(&mut conn, account, req_id).await?
    {
        return Ok(Json(reply(&mut conn, row).await?));
    }

    // Папка, куда просят положить: чужая, не папка или в корзине — 404.
    if let Some(parent) = input.parent_id {
        let alive: Option<Uuid> = sqlx::query_scalar(
            "SELECT id FROM drive_items WHERE id = $1 AND owner_id = $2 AND kind = 'folder' \
             AND trashed_at IS NULL",
        )
        .bind(parent)
        .bind(account)
        .fetch_optional(&mut *conn)
        .await
        .map_err(db_error)?;
        if alive.is_none() {
            return Err(folder_missing());
        }
    }
    // Путь внутри папки проверяем до любых записей: слишком длинный или глубокий — 400.
    let folder = input
        .folder
        .as_deref()
        .unwrap_or("")
        .trim()
        .trim_matches('/');
    let parts: Vec<&str> = folder.split('/').filter(|part| !part.is_empty()).collect();
    if folder.chars().count() > MAX_FOLDER_PATH || parts.len() > MAX_FOLDER_DEPTH {
        return Err(invalid("Слишком длинный путь папки"));
    }
    for part in parts {
        name_of(part)?;
    }

    // Такое содержимое уже есть у этого же человека — байты не нужны, место не тратим.
    if let Some(sha) = promised {
        let existing: Option<i64> = sqlx::query_scalar(
            "SELECT b.size FROM drive_blobs b \
             WHERE b.sha256 = $1 \
               AND EXISTS (SELECT 1 FROM drive_items i \
                   WHERE i.owner_id = $2 AND i.sha256 = b.sha256)",
        )
        .bind(sha.0.as_slice())
        .bind(account)
        .fetch_optional(&mut *conn)
        .await
        .map_err(db_error)?;
        if let Some(size) = existing
            && size == input.size
        {
            // Тип берём по новому имени и первым байтам, а не от старого файла.
            let head = head_of(&state, sha, size).await;
            let mime = mime_of(&name, &head);
            let upload_id = input.id.unwrap_or_else(Uuid::now_v7);
            let mut tx = conn.begin().await.map_err(db_error)?;
            let parent = items::folder_at(&mut tx, account, input.parent_id, folder).await?;
            let item = items::add_file(
                &mut tx,
                account,
                items::NewFile {
                    parent,
                    name: &name,
                    sha256: sha,
                    size: input.size,
                    mime: &mime,
                    modified_at,
                    same: input.same,
                    replaces: input.replaces,
                },
            )
            .await?;
            let inserted = sqlx::query(
                "INSERT INTO drive_uploads \
                     (id, owner_id, parent_id, name, size, sha256, modified_at, received, state, item_id) \
                 VALUES ($1, $2, $3, $4, $5, $6, $7, $5, 'done', $8)",
            )
            .bind(upload_id)
            .bind(account)
            .bind(parent)
            .bind(&name)
            .bind(input.size)
            .bind(sha.0.as_slice())
            .bind(modified_at)
            .bind(item.id)
            .execute(&mut *tx)
            .await;
            if let Err(error) = inserted {
                if input.id.is_some() && is_unique_violation(&error) {
                    drop(tx);
                    if let Some(row) = existing_upload(&mut conn, account, upload_id).await? {
                        return Ok(Json(reply(&mut conn, row).await?));
                    }
                }
                return Err(db_error(error));
            }
            tx.commit().await.map_err(db_error)?;
            let row = load_row(&mut conn, account, upload_id)
                .await?
                .ok_or_else(ApiError::internal)?;
            return Ok(Json(reply(&mut conn, row).await?));
        }
    }

    let (id, created) = insert_upload(
        &state,
        &mut conn,
        account,
        &input,
        &name,
        modified_at,
        promised,
    )
    .await?;
    if created && input.size == 0 {
        // Пустой файл проходит тот же путь сразу, без кусков.
        return Ok(Json(finish_tail(&state, &mut conn, account, id).await?));
    }

    let row = load_row(&mut conn, account, id)
        .await?
        .ok_or_else(ApiError::internal)?;
    Ok(Json(reply(&mut conn, row).await?))
}

#[utoipa::path(get, path = "/api/v1/drive/uploads/{id}", tag = "drive", operation_id = "drive_upload",
    params(("id" = Uuid, Path, description = "ID загрузки")),
    responses(
        (status = 200, description = "Как дела", body = DriveUpload),
        (status = 404, description = "Нет такой загрузки", body = ApiErrorBody),
    ))]
pub async fn one(
    State(state): State<AppState>,
    session: Authenticated,
    Path(id): Path<Uuid>,
) -> Result<Json<DriveUpload>, ApiError> {
    authorize::<Read>(&state, &session, MODULE).await?;
    let mut conn = connection(&state).await?;
    let row = load_row(&mut conn, session.0.account_id, id)
        .await?
        .ok_or_else(upload_not_found)?;
    Ok(Json(present(&state, &mut conn, row).await?))
}

/// Свежий ответ по строке: для идущей загрузки правду о месте спрашиваем у хранилища,
/// а если там уже все байты — запускаем проверку.
async fn present(
    state: &AppState,
    conn: &mut PgConnection,
    row: UploadRow,
) -> Result<DriveUpload, ApiError> {
    let uploaded = if row.state == "uploading" && row.size > 0 {
        Some(state.drive.store.uploaded(row.id).await)
    } else {
        None
    };
    present_from(state, conn, row, uploaded).await
}

/// То же по уже спрошенному у хранилища размеру: список спрашивает все размеры разом.
async fn present_from(
    state: &AppState,
    conn: &mut PgConnection,
    mut row: UploadRow,
    uploaded: Option<Result<u64, StoreError>>,
) -> Result<DriveUpload, ApiError> {
    if row.state == "checking" {
        let _ = try_spawn_finish(state.clone(), row.id);
    }
    if row.state == "uploading" {
        let have = match uploaded {
            Some(Ok(bytes)) => i64::try_from(bytes).unwrap_or(i64::MAX).min(row.size),
            Some(Err(error)) => return Err(store_error(error)),
            None => 0,
        };
        if have >= row.size {
            if claim_checking(&mut *conn, row.id).await? {
                let _ = try_spawn_finish(state.clone(), row.id);
            }
            row = load_row(&mut *conn, row.owner_id, row.id)
                .await?
                .ok_or_else(upload_not_found)?;
        } else {
            row.received = have;
        }
    }
    reply(&mut *conn, row).await
}

#[derive(Debug, Deserialize, IntoParams)]
#[into_params(parameter_in = Query)]
pub struct ChunkQuery {
    /// С какого байта файла этот кусок.
    pub offset: i64,
}

/// Кусок до 16 МБ. Повторить тот же кусок безопасно.
#[utoipa::path(put, path = "/api/v1/drive/uploads/{id}", tag = "drive", operation_id = "drive_upload_chunk",
    params(("id" = Uuid, Path, description = "ID загрузки"), ChunkQuery),
    request_body(content = Vec<u8>, content_type = "application/octet-stream"),
    responses(
        (status = 200, description = "Принят; `offset` — откуда следующий", body = DriveUpload),
        (status = 400, description = "Байтов больше, чем обещали", body = ApiErrorBody),
        (status = 404, description = "Нет такой загрузки", body = ApiErrorBody),
        (status = 409, description = "`gap`: кусок не с того места — спросить `offset` и продолжить", body = ApiErrorBody),
        (status = 429, description = "`busy`: сейчас пишется слишком много кусков; заголовок `Retry-After` — через сколько секунд повторить", body = ApiErrorBody),
        (status = 503, description = "`storage_offline`: хранилище не отвечает", body = ApiErrorBody),
        (status = 507, description = "`no_space`: место кончилось", body = ApiErrorBody),
    ))]
pub async fn chunk(
    State(state): State<AppState>,
    session: Authenticated,
    Path(id): Path<Uuid>,
    Query(query): Query<ChunkQuery>,
    body: Body,
) -> Result<Json<DriveUpload>, ChunkError> {
    authorize::<Write>(&state, &session, MODULE).await?;
    let account = session.0.account_id;
    let offset =
        u64::try_from(query.offset).map_err(|_| invalid("Смещение не может быть меньше нуля"))?;
    let mut conn = connection(&state).await?;
    let row = load_row(&mut conn, account, id)
        .await?
        .ok_or_else(upload_not_found)?;
    // Ответ потерялся, а кусок повторили: проверка уже идёт или файл готов — в хранилище не пишем.
    if row.state != "uploading" {
        return Ok(Json(reply(&mut conn, row).await?));
    }
    let size = u64::try_from(row.size).map_err(|_| ApiError::internal())?;
    if offset > size {
        return Err(invalid("Кусок за пределами файла").into());
    }

    let _guard = lock_upload(id).await;
    // Пока ждали очередь, строку могли перевести в checking, убрать или дописать.
    let Some(row) = load_row(&mut conn, account, id).await? else {
        return Err(upload_not_found().into());
    };
    if row.state != "uploading" {
        return Ok(Json(reply(&mut conn, row).await?));
    }
    // Соединение с базой на время ожидания слота и записи не держим.
    drop(conn);

    let slot = match tokio::time::timeout(SLOT_WAIT, state.drive.chunks.acquire()).await {
        Ok(Ok(slot)) => slot,
        Ok(Err(_closed)) => return Err(ApiError::internal().into()),
        Err(_) => return Err(ChunkError::Busy),
    };
    // Пока ждали слот, проверку уже могли запустить — тогда тело даже не читаем.
    let mut conn = connection(&state).await?;
    let Some(mut row) = load_row(&mut conn, account, id).await? else {
        return Err(upload_not_found().into());
    };
    if row.state != "uploading" {
        return Ok(Json(reply(&mut conn, row).await?));
    }
    let size = u64::try_from(row.size).map_err(|_| ApiError::internal())?;
    drop(conn);

    // Тело читаем только под слотом: иначе десяток запросов держит в памяти сотни мегабайт.
    let body = to_bytes(body, MAX_CHUNK)
        .await
        .map_err(|_| invalid("Кусок больше 16 МБ или оборвался"))?;
    if offset
        .checked_add(u64::try_from(body.len()).unwrap_or(u64::MAX))
        .is_none_or(|end| end > size)
    {
        return Err(invalid("Байтов больше, чем обещали").into());
    }
    let appended = state.drive.store.append(id, offset, body).await;
    drop(slot);

    let mut conn = connection(&state).await?;
    let end = match appended {
        Ok(end) => end,
        Err(StoreError::Gap(have)) => {
            let have = i64::try_from(have).unwrap_or(i64::MAX).min(row.size);
            sqlx::query(
                "UPDATE drive_uploads SET received = $2, touched_at = now() \
                 WHERE id = $1 AND state = 'uploading'",
            )
            .bind(id)
            .bind(have)
            .execute(&mut *conn)
            .await
            .map_err(db_error)?;
            return Err(gap(have).into());
        }
        Err(error) => return Err(store_error(error).into()),
    };
    let end_i = i64::try_from(end).unwrap_or(i64::MAX).min(row.size);
    let updated = sqlx::query(
        "UPDATE drive_uploads SET received = $2, touched_at = now() \
         WHERE id = $1 AND owner_id = $3 AND state = 'uploading'",
    )
    .bind(id)
    .bind(end_i)
    .bind(account)
    .execute(&mut *conn)
    .await
    .map_err(db_error)?;
    if updated.rows_affected() == 0 {
        // Пока кусок писался, строку могли убрать или перевести в checking (GET или проход).
        let Some(fresh) = load_row(&mut conn, account, id).await? else {
            return Err(upload_not_found().into());
        };
        return Ok(Json(reply(&mut conn, fresh).await?));
    }
    row.received = end_i;

    if end == size {
        return Ok(Json(finish_tail(&state, &mut conn, account, id).await?));
    }
    Ok(Json(reply(&mut conn, row).await?))
}

/// Бросить загрузку.
#[utoipa::path(delete, path = "/api/v1/drive/uploads/{id}", tag = "drive", operation_id = "drive_upload_cancel",
    params(("id" = Uuid, Path, description = "ID загрузки")),
    responses(
        (status = 204, description = "Забыта"),
        (status = 404, description = "Нет такой загрузки", body = ApiErrorBody),
    ))]
pub async fn cancel(
    State(state): State<AppState>,
    session: Authenticated,
    Path(id): Path<Uuid>,
) -> Result<StatusCode, ApiError> {
    authorize::<Write>(&state, &session, MODULE).await?;
    let account = session.0.account_id;
    let _guard = lock_upload(id).await;
    let mut conn = connection(&state).await?;
    let row = load_row(&mut conn, account, id)
        .await?
        .ok_or_else(upload_not_found)?;
    match row.state.as_str() {
        "uploading" => state.drive.store.cancel(id).await.map_err(store_error)?,
        // Проверка уже идёт в фоне: дождёмся её молча, файл она не заведёт без строки загрузки.
        "checking" => {}
        _ => {
            // Ответ на законченную загрузку больше не нужен; сам файл на Диске не трогаем.
            let _ = state.drive.store.cancel(id).await;
        }
    }
    sqlx::query("DELETE FROM drive_uploads WHERE id = $1 AND owner_id = $2")
        .bind(id)
        .bind(account)
        .execute(&mut *conn)
        .await
        .map_err(db_error)?;
    Ok(StatusCode::NO_CONTENT)
}

// ---------------------------------------------------------------- проверка и доведение

/// Файл больше этого проверяется минуты.
const LONG_CHECK: u64 = 64 * 1024 * 1024;
/// Сколько больших файлов хранилище перечитывает разом: диск там один, больше — только дольше.
/// Маленькие очереди не ждут.
static LONG_CHECKS: Semaphore = Semaphore::const_new(2);

/// Проверить загрузку и положить файл на Диск. Запускается ровно один раз на `checking`.
async fn finish_upload(state: &AppState, id: Uuid) -> Result<(), ApiError> {
    let row = load_any(&mut *connection(state).await?, id).await?;
    let Some(row) = row.filter(|row| row.state == "checking") else {
        return Ok(());
    };
    let size = u64::try_from(row.size).unwrap_or(0);
    // Хранилище перечитывает файл целиком: соединение с базой в это время свободно.
    let done = {
        let _turn = if size > LONG_CHECK {
            Some(
                LONG_CHECKS
                    .acquire()
                    .await
                    .map_err(|_| ApiError::internal())?,
            )
        } else {
            None
        };
        state.drive.store.finish(id, size).await
    };
    let mut conn = connection(state).await?;
    let done = match done {
        Ok(done) => done,
        Err(StoreError::Gap(have)) => {
            // Байтов в хранилище меньше, чем думали: загрузка снова ждёт продолжения.
            let have = i64::try_from(have).unwrap_or(i64::MAX).min(row.size);
            sqlx::query(
                "UPDATE drive_uploads SET state = 'uploading', received = $2, touched_at = now() \
                 WHERE id = $1 AND state = 'checking'",
            )
            .bind(id)
            .bind(have)
            .execute(&mut *conn)
            .await
            .map_err(db_error)?;
            return Ok(());
        }
        Err(StoreError::Offline(why)) => {
            // Хранилище молчит — проверку повторит следующий проход spawn_unfinished.
            tracing::warn!(%why, %id, "Диск: хранилище не отвечает при проверке загрузки");
            return Ok(());
        }
        Err(error) => {
            let message = store_error(error).message;
            return fail_upload(&mut conn, id, &message).await;
        }
    };
    let actual = match done.sha() {
        Ok(sha) => sha,
        Err(error) => {
            let message = store_error(error).message;
            return fail_upload(&mut conn, id, &message).await;
        }
    };
    if let Some(promised) = row.sha256.as_deref()
        && promised != actual.0.as_slice()
    {
        return fail_upload(
            &mut conn,
            id,
            "Файл изменился при загрузке. Загрузите его ещё раз",
        )
        .await;
    }
    if done.size != size {
        return fail_upload(
            &mut conn,
            id,
            "Файл пришёл не целиком. Загрузите его ещё раз",
        )
        .await;
    }

    let head = done.head();
    let mime = mime_of(&row.name, &head);
    let look = if size == 0 { "none" } else { look_of(&mime) };
    let mut tx = conn.begin().await.map_err(db_error)?;
    // Отмена могла убрать строку, пока шла проверка: тогда файл не заводим.
    let still: Option<String> =
        sqlx::query_scalar("SELECT state FROM drive_uploads WHERE id = $1 FOR UPDATE")
            .bind(id)
            .fetch_optional(&mut *tx)
            .await
            .map_err(db_error)?;
    if still.as_deref() != Some("checking") {
        return Ok(());
    }
    sqlx::query(
        "INSERT INTO drive_blobs (sha256, size, look) VALUES ($1, $2, $3) \
         ON CONFLICT (sha256) DO UPDATE \
         SET look = 'wait', look_tries = 0, look_error = NULL \
         WHERE drive_blobs.look = 'none' AND EXCLUDED.look = 'wait'",
    )
    .bind(actual.0.as_slice())
    .bind(row.size)
    .bind(look)
    .execute(&mut *tx)
    .await
    .map_err(db_error)?;
    let item = match items::add_file(
        &mut tx,
        row.owner_id,
        items::NewFile {
            parent: row.parent_id,
            name: &row.name,
            sha256: actual,
            size: row.size,
            mime: &mime,
            modified_at: row.modified_at,
            same: row.same,
            replaces: row.replaces,
        },
    )
    .await
    {
        Ok(item) => item,
        Err(error) => {
            drop(tx);
            return fail_upload(&mut conn, id, &error.message).await;
        }
    };
    let updated = sqlx::query(
        "UPDATE drive_uploads SET state = 'done', item_id = $2, received = size, \
             message = NULL, touched_at = now() \
         WHERE id = $1 AND state = 'checking'",
    )
    .bind(id)
    .bind(item.id)
    .execute(&mut *tx)
    .await
    .map_err(db_error)?;
    if updated.rows_affected() == 0 {
        return Ok(());
    }
    tx.commit().await.map_err(db_error)?;
    Ok(())
}

async fn fail_upload(conn: &mut PgConnection, id: Uuid, message: &str) -> Result<(), ApiError> {
    sqlx::query(
        "UPDATE drive_uploads SET state = 'failed', message = $2, item_id = NULL, \
             received = size, touched_at = now() \
         WHERE id = $1 AND state = 'checking'",
    )
    .bind(id)
    .bind(message)
    .execute(&mut *conn)
    .await
    .map_err(db_error)?;
    Ok(())
}

/// Загрузки, которые проверялись, когда сервер остановили, довести до конца.
pub fn spawn_unfinished(state: AppState) -> tokio::task::JoinHandle<()> {
    tokio::spawn(async move {
        let mut every = tokio::time::interval(FINISH_EVERY);
        let mut first = true;
        loop {
            // Первый тик проходит сразу: после перезапуска ждать минуту незачем.
            every.tick().await;
            if let Err(error) = resume_unfinished(&state, first).await {
                tracing::warn!(?error, "Диск: не получилось довести незаконченные загрузки");
            }
            first = false;
        }
    })
}

/// Один проход: всё, что осталось в `checking`, и загрузки, у которых все байты уже в хранилище.
async fn resume_unfinished(state: &AppState, first: bool) -> Result<(), ApiError> {
    let mut conn = connection(state).await?;
    // После первого прохода свежие строки ведёт обработчик куска: их не дёргаем.
    let rows: Vec<(Uuid, i64, i64, String)> = sqlx::query_as(
        "SELECT id, size, received, state FROM drive_uploads \
         WHERE state = 'checking' \
            OR (state = 'uploading' AND ($1 OR touched_at < now() - interval '60 seconds')) \
         ORDER BY created_at, id",
    )
    .bind(first)
    .fetch_all(&mut *conn)
    .await
    .map_err(db_error)?;
    let mut uploading = Vec::new();
    for (id, size, received, kind) in rows {
        if kind == "checking" {
            let _ = try_spawn_finish(state.clone(), id);
        } else {
            uploading.push((id, size, received));
        }
    }
    if uploading.is_empty() {
        return Ok(());
    }
    let ids: Vec<Uuid> = uploading.iter().map(|(id, _, _)| *id).collect();
    drop(conn);
    let mut uploaded = uploaded_all(state, &ids).await;
    let mut conn = connection(state).await?;
    let mut offline = false;
    for (id, size, received) in uploading {
        let have = match uploaded.remove(&id) {
            Some(Ok(have)) => i64::try_from(have).unwrap_or(i64::MAX).min(size),
            Some(Err(StoreError::Offline(why))) => {
                if !offline {
                    tracing::warn!(%why, "Диск: хранилище не отвечает, незаконченные загрузки подождут");
                    offline = true;
                }
                continue;
            }
            Some(Err(error)) => {
                tracing::warn!(%error, %id, "Диск: не удалось узнать, сколько байт загрузки пришло");
                continue;
            }
            None => continue,
        };
        if have >= size {
            if claim_checking(&mut conn, id).await? {
                let _ = try_spawn_finish(state.clone(), id);
            }
        } else if have > received {
            sqlx::query(
                "UPDATE drive_uploads SET received = $2, touched_at = now() \
                 WHERE id = $1 AND state = 'uploading' AND received < $2",
            )
            .bind(id)
            .bind(have)
            .execute(&mut *conn)
            .await
            .map_err(db_error)?;
        }
    }
    Ok(())
}

// ---------------------------------------------------------------- тип файла

/// Тип файла: по первым байтам, если они известны, иначе по расширению, иначе
/// `application/octet-stream`. Расширение уточняет то, что байты не различают: `docx`
/// внутри — ZIP, а `md` и `csv` — текст.
pub fn mime_of(name: &str, head: &[u8]) -> String {
    let ext = extension_of(name);
    if let Some(mime) = by_head(head) {
        if mime == "application/zip"
            && let Some(office) = office_mime(&ext)
        {
            return office.to_owned();
        }
        // Снимки большинства камер внутри — TIFF; какой именно, говорит имя.
        if mime == "image/tiff"
            && let Some(raw) = raw_mime(&ext)
        {
            return raw.to_owned();
        }
        // Звук в общем контейнере MP4 по имени всё равно звук, а не видео.
        if mime == "video/mp4" && ext == "m4a" {
            return "audio/mp4".to_owned();
        }
        return mime.to_owned();
    }
    by_extension(&ext)
        .unwrap_or("application/octet-stream")
        .to_owned()
}

fn extension_of(name: &str) -> String {
    let file = name.rsplit('/').next().unwrap_or(name);
    match file.rsplit_once('.') {
        Some((stem, ext)) if !stem.is_empty() && !ext.is_empty() => ext.to_ascii_lowercase(),
        _ => String::new(),
    }
}

fn by_head(head: &[u8]) -> Option<&'static str> {
    if head.starts_with(b"\x89PNG\r\n\x1a\n") {
        return Some("image/png");
    }
    if head.starts_with(&[0xFF, 0xD8, 0xFF]) {
        return Some("image/jpeg");
    }
    if head.starts_with(b"GIF87a") || head.starts_with(b"GIF89a") {
        return Some("image/gif");
    }
    if head.starts_with(b"RIFF") && head.len() >= 12 {
        match &head[8..12] {
            b"WEBP" => return Some("image/webp"),
            b"WAVE" => return Some("audio/wav"),
            _ => {}
        }
    }
    if head.starts_with(b"%PDF-") {
        return Some("application/pdf");
    }
    if head.len() >= 12 && &head[4..8] == b"ftyp" {
        return Some(match &head[8..12] {
            b"avif" | b"avis" => "image/avif",
            // `mif1` пишут и HEIC, и AVIF: разница — в списке совместимых форматов.
            b"mif1" | b"msf1" if head[12..].chunks(4).any(|brand| brand == b"avif") => "image/avif",
            b"heic" | b"heix" | b"hevc" | b"hevx" | b"heim" | b"heis" | b"mif1" | b"msf1" => {
                "image/heic"
            }
            b"crx " => "image/x-canon-cr3",
            b"M4A " | b"M4B " | b"F4A " => "audio/mp4",
            b"qt  " => "video/quicktime",
            _ => "video/mp4",
        });
    }
    if head.starts_with(b"IIRO")
        || head.starts_with(b"IIRS")
        || head.starts_with(b"MMOR")
        || head.starts_with(b"MMRS")
    {
        return Some("image/x-olympus-orf");
    }
    if head.starts_with(b"IIU\0") {
        return Some("image/x-panasonic-rw2");
    }
    if head.starts_with(b"FUJIFILMCCD-RAW") {
        return Some("image/x-fuji-raf");
    }
    if head.starts_with(b"II*\0") || head.starts_with(b"MM\0*") {
        return Some("image/tiff");
    }
    if head.starts_with(&[0x1A, 0x45, 0xDF, 0xA3]) {
        // Матрешка и WebM начинаются одинаково; WebM узнаём по имени формата в заголовке.
        let webm = head.windows(4).any(|window| window == b"webm");
        return Some(if webm {
            "video/webm"
        } else {
            "video/x-matroska"
        });
    }
    if head.starts_with(b"OggS") {
        return Some("audio/ogg");
    }
    if head.starts_with(b"fLaC") {
        return Some("audio/flac");
    }
    if head.starts_with(b"ID3") {
        return Some("audio/mpeg");
    }
    // Кадр MP3 без тега: 11 единиц, не резервные версия и слой.
    if head.len() >= 2
        && head[0] == 0xFF
        && head[1] & 0xE0 == 0xE0
        && head[1] & 0x18 != 0x08
        && head[1] & 0x06 != 0
    {
        return Some("audio/mpeg");
    }
    if head.starts_with(b"PK\x03\x04")
        || head.starts_with(b"PK\x05\x06")
        || head.starts_with(b"PK\x07\x08")
    {
        return Some("application/zip");
    }
    None
}

fn office_mime(ext: &str) -> Option<&'static str> {
    match ext {
        "docx" => Some("application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
        "xlsx" => Some("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
        "pptx" => Some("application/vnd.openxmlformats-officedocument.presentationml.presentation"),
        "odt" => Some("application/vnd.oasis.opendocument.text"),
        "ods" => Some("application/vnd.oasis.opendocument.spreadsheet"),
        "odp" => Some("application/vnd.oasis.opendocument.presentation"),
        "rtf" => Some("application/rtf"),
        "epub" => Some("application/epub+zip"),
        _ => None,
    }
}

/// Сырые кадры камер.
fn raw_mime(ext: &str) -> Option<&'static str> {
    Some(match ext {
        "cr2" => "image/x-canon-cr2",
        "cr3" => "image/x-canon-cr3",
        "dng" => "image/x-adobe-dng",
        "nef" => "image/x-nikon-nef",
        "arw" => "image/x-sony-arw",
        "orf" => "image/x-olympus-orf",
        "raf" => "image/x-fuji-raf",
        "rw2" => "image/x-panasonic-rw2",
        "pef" => "image/x-pentax-pef",
        "srw" => "image/x-samsung-srw",
        _ => return None,
    })
}

fn by_extension(ext: &str) -> Option<&'static str> {
    if let Some(known) = office_mime(ext).or_else(|| raw_mime(ext)) {
        return Some(known);
    }
    Some(match ext {
        "png" => "image/png",
        "jpg" | "jpeg" => "image/jpeg",
        "gif" => "image/gif",
        "webp" => "image/webp",
        "avif" => "image/avif",
        "heic" | "heif" => "image/heic",
        "tif" | "tiff" => "image/tiff",
        "pdf" => "application/pdf",
        "mp4" => "video/mp4",
        "mov" => "video/quicktime",
        "webm" => "video/webm",
        "mkv" => "video/x-matroska",
        "mp3" => "audio/mpeg",
        "ogg" => "audio/ogg",
        "wav" => "audio/wav",
        "flac" => "audio/flac",
        "m4a" => "audio/mp4",
        "zip" => "application/zip",
        "md" => "text/markdown",
        "csv" => "text/csv",
        "txt" | "log" | "ini" | "conf" | "toml" | "yaml" | "yml" | "rs" | "py" | "ts" | "tsx"
        | "js" | "jsx" | "css" | "sql" | "sh" | "kt" | "java" | "c" | "cpp" | "h" | "go"
        | "tex" => "text/plain",
        "xml" => "application/xml",
        "json" => "application/json",
        _ => return None,
    })
}

/// Что разбирать службе превью: медиа, PDF, текст, код, офисные документы и ZIP;
/// неизвестные бинарники служба быстро переведёт в `none`.
fn look_of(mime: &str) -> &'static str {
    if mime.starts_with("image/")
        || mime.starts_with("video/")
        || mime.starts_with("audio/")
        || mime.starts_with("text/")
        || matches!(
            mime,
            "application/pdf"
                | "application/json"
                | "application/xml"
                | "application/rtf"
                | "application/zip"
                | "application/epub+zip"
        )
        || mime.starts_with("application/vnd.openxmlformats-officedocument.")
        || mime.starts_with("application/vnd.oasis.opendocument.")
    {
        "wait"
    } else {
        "none"
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn mime_by_first_bytes() {
        let cases: [(&str, &[u8], &str); 31] = [
            ("снимок.dat", b"\x89PNG\r\n\x1a\nrest", "image/png"),
            ("снимок.dat", &[0xFF, 0xD8, 0xFF, 0xE0, 0x00], "image/jpeg"),
            ("кадр", b"GIF89a......", "image/gif"),
            ("кадр", b"GIF87a......", "image/gif"),
            ("кадр", b"RIFF\0\0\0\0WEBPVP8 ", "image/webp"),
            ("кадр", b"\0\0\0\x18ftypheic\0\0\0\0", "image/heic"),
            ("кадр", b"\0\0\0\x18ftypavif\0\0\0\0", "image/avif"),
            ("кадр", b"\0\0\0\x18ftypmif1\0\0\0\0mif1heic", "image/heic"),
            ("кадр", b"\0\0\0\x18ftypmif1\0\0\0\0mif1avif", "image/avif"),
            ("скан.tif", b"II*\0\x08\0\0\0", "image/tiff"),
            ("скан", b"MM\0*\0\0\0\x08", "image/tiff"),
            ("IMG_1.CR2", b"II*\0\x10\0\0\0CR\x02\0", "image/x-canon-cr2"),
            ("DSC_1.nef", b"MM\0*\0\0\0\x08", "image/x-nikon-nef"),
            (
                "IMG_2.cr3",
                b"\0\0\0\x18ftypcrx \0\0\0\0",
                "image/x-canon-cr3",
            ),
            ("P1.orf", b"IIRO\x08\0\0\0", "image/x-olympus-orf"),
            ("P1.rw2", b"IIU\0\x18\0\0\0", "image/x-panasonic-rw2"),
            ("DSCF1.raf", b"FUJIFILMCCD-RAW 0201", "image/x-fuji-raf"),
            ("док.bin", b"%PDF-1.7\n...", "application/pdf"),
            ("ролик", b"\0\0\0\x18ftypisom\0\0\0\0", "video/mp4"),
            ("ролик", b"\0\0\0\x14ftypqt  \0\0\0\0", "video/quicktime"),
            ("голос.m4a", b"\0\0\0\x20ftypM4A \0\0\0\0", "audio/mp4"),
            ("голос.m4a", b"\0\0\0\x20ftypM4B \0\0\0\0", "audio/mp4"),
            ("голос.m4a", b"\0\0\0\x18ftypisom\0\0\0\0", "audio/mp4"),
            ("ролик", b"\x1aE\xdf\xa3....webm", "video/webm"),
            ("ролик", b"\x1aE\xdf\xa3....matroska", "video/x-matroska"),
            ("песня", b"ID3\x03\x00...", "audio/mpeg"),
            ("песня", b"\xff\xfb\x90\x64....", "audio/mpeg"),
            ("песня", b"OggS....", "audio/ogg"),
            ("песня", b"RIFF\0\0\0\0WAVEfmt ", "audio/wav"),
            ("песня", b"fLaC....", "audio/flac"),
            ("архив.bin", b"PK\x03\x04....", "application/zip"),
        ];
        for (name, head, want) in cases {
            assert_eq!(mime_of(name, head), want, "{name}");
        }
    }

    #[test]
    fn mime_by_extension_when_bytes_do_not_say() {
        assert_eq!(mime_of("ФОТО.JPG", &[]), "image/jpeg");
        assert_eq!(mime_of("снимок.png", &[]), "image/png");
        assert_eq!(mime_of("кадр.gif", &[]), "image/gif");
        assert_eq!(mime_of("кадр.webp", &[]), "image/webp");
        assert_eq!(mime_of("снимок.heic", &[]), "image/heic");
        assert_eq!(mime_of("снимок.avif", &[]), "image/avif");
        assert_eq!(mime_of("снимок.dng", &[]), "image/x-adobe-dng");
        assert_eq!(mime_of("скан.TIFF", &[]), "image/tiff");
        assert_eq!(mime_of("ролик.mp4", &[]), "video/mp4");
        assert_eq!(mime_of("ролик.mov", &[]), "video/quicktime");
        assert_eq!(mime_of("ролик.webm", &[]), "video/webm");
        assert_eq!(mime_of("ролик.mkv", &[]), "video/x-matroska");
        assert_eq!(mime_of("песня.mp3", &[]), "audio/mpeg");
        assert_eq!(mime_of("песня.ogg", &[]), "audio/ogg");
        assert_eq!(mime_of("песня.wav", &[]), "audio/wav");
        assert_eq!(mime_of("песня.flac", &[]), "audio/flac");
        assert_eq!(mime_of("песня.m4a", &[]), "audio/mp4");
        assert_eq!(mime_of("документ.pdf", &[]), "application/pdf");
        assert_eq!(mime_of("архив.zip", &[]), "application/zip");
        assert_eq!(mime_of("заметка.md", &[]), "text/markdown");
        assert_eq!(
            mime_of("заметка.md", "# Заголовок".as_bytes()),
            "text/markdown"
        );
        assert_eq!(mime_of("таблица.csv", b"a,b\n1,2"), "text/csv");
        assert_eq!(mime_of("письмо.txt", "привет".as_bytes()), "text/plain");
        assert_eq!(mime_of("журнал.log", b"ok\n"), "text/plain");
        assert_eq!(mime_of("настройки.json", b"{}"), "application/json");
        assert_eq!(
            mime_of("страница.html", b"<html></html>"),
            "application/octet-stream"
        );
        assert_eq!(
            mime_of("таблица.xlsx", b"PK\x03\x04...."),
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        );
        assert_eq!(
            mime_of("презентация.pptx", b"PK\x03\x04...."),
            "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        );
        assert_eq!(
            mime_of("отчёт.odt", b"PK\x03\x04...."),
            "application/vnd.oasis.opendocument.text"
        );
        assert_eq!(
            mime_of("отчёт.docx", b"PK\x03\x04...."),
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        );
        assert_eq!(
            mime_of("отчёт.docx", &[]),
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        );
        assert_eq!(
            mime_of("неизвестное.xyz", b"\x01\x02"),
            "application/octet-stream"
        );
        assert_eq!(mime_of("README", &[]), "application/octet-stream");
        assert_eq!(mime_of(".скрытый", &[]), "application/octet-stream");
    }

    #[test]
    fn look_waits_for_media_and_documents() {
        for mime in [
            "image/png",
            "image/heic",
            "image/avif",
            "image/tiff",
            "image/x-canon-cr2",
            "video/mp4",
            "video/quicktime",
            "audio/mpeg",
            "audio/ogg",
            "audio/mp4",
            "application/pdf",
            "text/plain",
            "text/markdown",
            "text/csv",
            "application/json",
            "application/xml",
            "application/rtf",
            "application/zip",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "application/vnd.openxmlformats-officedocument.presentationml.presentation",
            "application/vnd.oasis.opendocument.text",
        ] {
            assert_eq!(look_of(mime), "wait", "{mime}");
        }
        assert_eq!(look_of("application/octet-stream"), "none");
    }
}
