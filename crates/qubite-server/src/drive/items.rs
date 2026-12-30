//! Папки и файлы «Диска»: список, поиск, имена, переезды, корзина и место.

use std::{
    collections::{HashMap, HashSet},
    time::Duration,
};

use axum::{
    Json,
    extract::{Path, Query, State, rejection::JsonRejection},
    http::StatusCode,
};
use qubite_objects::Sha256;
use qubite_policy::{Read, Write};
use serde::{Deserialize, Serialize};
use sqlx::{Connection, PgConnection};
use time::OffsetDateTime;
use utoipa::{IntoParams, ToSchema};
use uuid::Uuid;

use super::{
    ApiErrorBody, Drive, DriveItem, FROM_ITEMS, ITEM, MAX_NAME, MODULE, TRASH_DAYS, UPLOAD_DAYS,
    connection, db_error, invalid, name_of, not_found, own, store::StoreError, store_error,
};
use crate::{
    AppState,
    auth::{ApiError, Authenticated},
    modules::authorize,
};

/// Строк в одном ответе списка.
pub const PAGE: i64 = 500;
/// Сколько раз повторяем операцию в транзакции, если имя заняли в тот же миг.
const TRIES: u32 = 100;
/// Содержимое моложе этого не убираем: его могла только что запросить новая загрузка.
const FRESH: Duration = Duration::from_secs(24 * 60 * 60);
/// Как часто идёт уборка.
const CLEAN_EVERY: Duration = Duration::from_secs(60 * 60);

/// Папка в пути.
#[derive(Debug, Clone, Serialize, ToSchema, sqlx::FromRow)]
pub struct DriveCrumb {
    pub id: Uuid,
    pub name: String,
}

#[derive(Debug, Serialize, ToSchema)]
pub struct DriveList {
    /// От корня до открытой папки, она последняя. У корня, поиска и общих списков — пусто.
    pub path: Vec<DriveCrumb>,
    pub items: Vec<DriveItem>,
    /// Есть продолжение: столько строк пропустить (`skip`) в следующем запросе.
    pub next: Option<i64>,
}

#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, ToSchema)]
#[serde(rename_all = "snake_case")]
pub enum DriveView {
    /// Одна папка (`parent`; нет — корень).
    #[default]
    Folder,
    /// Недавно положенные файлы.
    Recent,
    Starred,
    /// То, на что есть действующая ссылка.
    Shared,
    /// Корзина: только то, что удаляли руками; содержимое удалённых папок не показывается.
    Trash,
}

#[derive(Debug, Default, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, ToSchema)]
#[serde(rename_all = "snake_case")]
pub enum DriveSort {
    /// Папки сверху, дальше по имени без учёта регистра; числа — по величине.
    #[default]
    Name,
    /// Новые сверху.
    Modified,
    /// Большие сверху.
    Size,
}

#[derive(Debug, Default, Deserialize, IntoParams)]
#[into_params(parameter_in = Query)]
pub struct ListQuery {
    #[serde(default)]
    pub view: DriveView,
    /// Папка; нет — корень.
    pub parent: Option<Uuid>,
    /// Часть имени: ищет по всему Диску, `view` и `parent` не важны.
    pub q: Option<String>,
    #[serde(default)]
    pub sort: DriveSort,
    #[serde(default)]
    pub skip: i64,
}

/// Своя живая папка; нет, чужая, в корзине или это файл — 404.
fn folder_missing() -> ApiError {
    ApiError::new(StatusCode::NOT_FOUND, "not_found", "Нет такой папки")
}

fn taken_name() -> ApiError {
    ApiError::new(StatusCode::CONFLICT, "exists", "Такое имя здесь уже есть")
}

/// Условие порядка: папки сверху при любой сортировке, одинаковые ключи — по `id`,
/// чтобы страницы не перекрывались. Имя раскладывается на куски (буквы и числа), числа
/// дополняются нулями до общей ширины, куски склеиваются и сравниваются `lower(name)` под
/// встроенной коллацией `und-x-icu`: регистр не важен, а «фото 2» раньше «фото 10».
/// Свою ICU-коллацию с numeric миграцией не создать, встроенной такой нет.
const NAME_ORDER: &str = "(i.kind = 'folder') DESC, (SELECT string_agg( \
     CASE WHEN m[1] ~ '^[0-9]+$' THEN lpad(m[1], 256, '0') ELSE lower(m[1]) END, \
     '' ORDER BY n) \
 FROM regexp_matches(i.name, '([0-9]+|[^0-9]+)', 'g') WITH ORDINALITY AS t(m, n)) \
 COLLATE \"und-x-icu\", lower(i.name) COLLATE \"und-x-icu\", \
 i.name COLLATE \"und-x-icu\", i.id";

fn order_of(sort: DriveSort) -> &'static str {
    match sort {
        DriveSort::Name => NAME_ORDER,
        DriveSort::Modified => "(i.kind = 'folder') DESC, i.modified_at DESC, i.id",
        DriveSort::Size => "(i.kind = 'folder') DESC, i.size DESC, i.id",
    }
}

/// «Недавние» по умолчанию — новые сверху; под это уже есть индекс `drive_items_recent_idx`.
fn order_of_recent(sort: DriveSort) -> &'static str {
    match sort {
        DriveSort::Name => "i.created_at DESC, i.id",
        other => order_of(other),
    }
}

fn split_page(mut rows: Vec<DriveItem>, skip: i64) -> (Vec<DriveItem>, Option<i64>) {
    if rows.len() as i64 > PAGE {
        rows.truncate(PAGE as usize);
        (rows, Some(skip.saturating_add(PAGE)))
    } else {
        (rows, None)
    }
}

/// Содержимое папки, корзина, недавнее или найденное.
#[utoipa::path(get, path = "/api/v1/drive/items", tag = "drive", operation_id = "drive_list", params(ListQuery),
    responses(
        (status = 200, description = "Не больше 500 строк", body = DriveList),
        (status = 404, description = "Нет такой папки", body = ApiErrorBody),
    ))]
pub async fn list(
    State(state): State<AppState>,
    session: Authenticated,
    Query(query): Query<ListQuery>,
) -> Result<Json<DriveList>, ApiError> {
    authorize::<Read>(&state, &session, MODULE).await?;
    let account = session.0.account_id;
    let mut conn = connection(&state).await?;
    let skip = query.skip.max(0);

    // Поиск идёт по всему Диску: `view` и `parent` ему не важны.
    // `position`, а не `LIKE`: знаки `%` и `_` — обычные буквы в имени.
    let mut path = Vec::new();
    let mut parent: Option<Uuid> = None;
    let mut text: Option<&str> = None;
    let mut order = order_of(query.sort);
    let filter = if let Some(found) = query
        .q
        .as_deref()
        .map(str::trim)
        .filter(|text| !text.is_empty())
    {
        text = Some(found);
        "i.trashed_at IS NULL AND position(lower(args.needle) IN lower(i.name)) > 0"
    } else {
        match query.view {
            DriveView::Folder => {
                if let Some(parent_id) = query.parent {
                    if live_folder(&mut conn, account, parent_id).await?.is_none() {
                        return Err(folder_missing());
                    }
                    path = path_of(&mut conn, parent_id, None).await?;
                }
                parent = query.parent;
                "i.parent_id IS NOT DISTINCT FROM args.parent AND i.trashed_at IS NULL"
            }
            DriveView::Recent => {
                order = order_of_recent(query.sort);
                "i.kind = 'file' AND i.trashed_at IS NULL"
            }
            DriveView::Starred => "i.starred AND i.trashed_at IS NULL",
            DriveView::Shared => {
                "i.trashed_at IS NULL AND EXISTS (SELECT 1 FROM drive_links l \
                     WHERE l.item_id = i.id AND l.revoked_at IS NULL \
                     AND (l.expires_at IS NULL OR l.expires_at > now()))"
            }
            DriveView::Trash => "i.trashed_at IS NOT NULL AND i.trashed_with = i.id",
        }
    };
    // Один запрос на все виды: меняются только условие и один из параметров.
    let sql = format!(
        "WITH args AS (SELECT $1::uuid AS account, $2::uuid AS parent, $3::text AS needle) \
         SELECT {ITEM} FROM {FROM_ITEMS}, args \
         WHERE i.owner_id = args.account AND {filter} \
         ORDER BY {order} LIMIT $4 OFFSET $5"
    );
    let rows: Vec<DriveItem> = sqlx::query_as(sqlx::AssertSqlSafe(sql))
        .bind(account)
        .bind(parent)
        .bind(text)
        .bind(PAGE + 1)
        .bind(skip)
        .fetch_all(&mut *conn)
        .await
        .map_err(db_error)?;
    let (items, next) = split_page(rows, skip);
    Ok(Json(DriveList { path, items, next }))
}

/// Один файл или папка и путь к ним.
#[derive(Debug, Serialize, ToSchema)]
pub struct DriveOne {
    pub item: DriveItem,
    /// Папки от корня; сам файл сюда не входит.
    pub path: Vec<DriveCrumb>,
}

#[utoipa::path(get, path = "/api/v1/drive/items/{id}", tag = "drive", operation_id = "drive_get",
    params(("id" = Uuid, Path, description = "ID файла или папки")),
    responses(
        (status = 200, description = "Файл или папка", body = DriveOne),
        (status = 404, description = "Нет такого или чужой", body = ApiErrorBody),
    ))]
pub async fn get(
    State(state): State<AppState>,
    session: Authenticated,
    Path(id): Path<Uuid>,
) -> Result<Json<DriveOne>, ApiError> {
    authorize::<Read>(&state, &session, MODULE).await?;
    let mut conn = connection(&state).await?;
    let item = own(&mut conn, session.0.account_id, id).await?;
    let path = match (item.kind.as_str(), item.parent_id) {
        ("folder", _) => path_of(&mut conn, id, None).await?,
        (_, Some(parent)) => path_of(&mut conn, parent, None).await?,
        _ => Vec::new(),
    };
    Ok(Json(DriveOne { item, path }))
}

/// Один файл внутри дерева папки (для копии телефона и синхронизации).
#[derive(Debug, Serialize, ToSchema)]
pub struct DriveTreeLeaf {
    pub id: Uuid,
    /// Относительный путь от папки, например `DCIM/Camera/IMG_1.jpg`.
    pub path: String,
    pub size: i64,
    #[serde(with = "time::serde::rfc3339")]
    pub modified_at: OffsetDateTime,
    pub sha256: String,
}

/// Страница дерева живых файлов внутри папки.
#[derive(Debug, Serialize, ToSchema)]
pub struct DriveTree {
    pub items: Vec<DriveTreeLeaf>,
    pub next: Option<i64>,
}

#[derive(Debug, Deserialize, IntoParams)]
pub struct TreeQuery {
    pub skip: Option<i64>,
}

const TREE_PAGE: i64 = 1000;

#[derive(sqlx::FromRow)]
struct TreeRow {
    id: Uuid,
    path: String,
    size: i64,
    modified_at: OffsetDateTime,
    sha256: Vec<u8>,
}

#[utoipa::path(get, path = "/api/v1/drive/tree/{id}", tag = "drive", operation_id = "drive_tree",
    params(("id" = Uuid, Path, description = "ID папки"), TreeQuery),
    responses(
        (status = 200, description = "Живые файлы внутри папки с относительными путями", body = DriveTree),
        (status = 404, description = "Нет такой папки или в корзине", body = ApiErrorBody),
    ))]
pub async fn tree(
    State(state): State<AppState>,
    session: Authenticated,
    Path(id): Path<Uuid>,
    Query(query): Query<TreeQuery>,
) -> Result<Json<DriveTree>, ApiError> {
    authorize::<Read>(&state, &session, MODULE).await?;
    let account = session.0.account_id;
    let skip = query.skip.unwrap_or(0).max(0);
    let mut conn = connection(&state).await?;
    let alive: Option<Uuid> = sqlx::query_scalar(
        "SELECT id FROM drive_items \
         WHERE id = $1 AND owner_id = $2 AND kind = 'folder' AND trashed_at IS NULL",
    )
    .bind(id)
    .bind(account)
    .fetch_optional(&mut *conn)
    .await
    .map_err(db_error)?;
    if alive.is_none() {
        return Err(not_found());
    }
    let mut rows: Vec<TreeRow> = sqlx::query_as(
        "WITH RECURSIVE walk AS ( \
             SELECT i.id, i.kind, i.name::text AS path, i.size, i.modified_at, i.sha256, 1 AS depth \
             FROM drive_items i \
             WHERE i.owner_id = $1 AND i.parent_id = $2 AND i.trashed_at IS NULL \
             UNION ALL \
             SELECT c.id, c.kind, w.path || '/' || c.name, c.size, c.modified_at, c.sha256, w.depth + 1 \
             FROM drive_items c JOIN walk w ON c.parent_id = w.id \
             WHERE c.owner_id = $1 AND c.trashed_at IS NULL AND w.kind = 'folder' AND w.depth < 65 \
         ) \
         SELECT id, path, size, modified_at, sha256 \
         FROM walk \
         WHERE kind = 'file' AND sha256 IS NOT NULL \
         ORDER BY path, id \
         OFFSET $3 LIMIT $4",
    )
    .bind(account)
    .bind(id)
    .bind(skip)
    .bind(TREE_PAGE + 1)
    .fetch_all(&mut *conn)
    .await
    .map_err(db_error)?;
    let more = rows.len() > TREE_PAGE as usize;
    if more {
        rows.truncate(TREE_PAGE as usize);
    }
    let items = rows
        .into_iter()
        .map(|row| DriveTreeLeaf {
            id: row.id,
            path: row.path,
            size: row.size,
            modified_at: row.modified_at,
            sha256: hex::encode(&row.sha256),
        })
        .collect();
    Ok(Json(DriveTree {
        items,
        next: more.then_some(skip + TREE_PAGE),
    }))
}

#[derive(Debug, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct DriveFolderNew {
    /// Где создать; нет — в корне.
    pub parent_id: Option<Uuid>,
    pub name: String,
}

#[utoipa::path(post, path = "/api/v1/drive/folders", tag = "drive", operation_id = "drive_folder_create", request_body = DriveFolderNew,
    responses(
        (status = 200, description = "Новая папка", body = DriveItem),
        (status = 400, description = "Плохое имя", body = ApiErrorBody),
        (status = 404, description = "Нет папки, в которой создавать", body = ApiErrorBody),
        (status = 409, description = "`exists`: такое имя здесь уже есть", body = ApiErrorBody),
    ))]
pub async fn create_folder(
    State(state): State<AppState>,
    session: Authenticated,
    input: Result<Json<DriveFolderNew>, JsonRejection>,
) -> Result<Json<DriveItem>, ApiError> {
    authorize::<Write>(&state, &session, MODULE).await?;
    let Json(input) = input.map_err(|_| invalid("Нужно имя папки"))?;
    let name = name_of(&input.name)?;
    let account = session.0.account_id;
    let mut conn = connection(&state).await?;
    let mut tx = conn.begin().await.map_err(db_error)?;
    hold_tree(&mut tx, account).await.map_err(db_error)?;
    if let Some(parent) = input.parent_id
        && live_folder(&mut tx, account, parent).await?.is_none()
    {
        return Err(folder_missing());
    }
    let id = Uuid::now_v7();
    let inserted = sqlx::query(
        "INSERT INTO drive_items (id, owner_id, parent_id, kind, name) \
         VALUES ($1, $2, $3, 'folder', $4)",
    )
    .bind(id)
    .bind(account)
    .bind(input.parent_id)
    .bind(&name)
    .execute(&mut *tx)
    .await;
    match inserted {
        Ok(_) => {}
        Err(error) if unique_violation(&error) => return Err(taken_name()),
        Err(error) => return Err(db_error(error)),
    }
    let made = own(&mut tx, account, id).await?;
    tx.commit().await.map_err(db_error)?;
    Ok(Json(made))
}

/// Чего нет в запросе — не меняется.
#[derive(Debug, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct DriveChange {
    pub name: Option<String>,
    pub starred: Option<bool>,
}

#[utoipa::path(patch, path = "/api/v1/drive/items/{id}", tag = "drive", operation_id = "drive_change", request_body = DriveChange,
    params(("id" = Uuid, Path, description = "ID файла или папки")),
    responses(
        (status = 200, description = "Как стало", body = DriveItem),
        (status = 400, description = "Плохое имя", body = ApiErrorBody),
        (status = 404, description = "Нет такого или чужой", body = ApiErrorBody),
        (status = 409, description = "`exists`: такое имя здесь уже есть", body = ApiErrorBody),
    ))]
pub async fn change(
    State(state): State<AppState>,
    session: Authenticated,
    Path(id): Path<Uuid>,
    input: Result<Json<DriveChange>, JsonRejection>,
) -> Result<Json<DriveItem>, ApiError> {
    authorize::<Write>(&state, &session, MODULE).await?;
    let Json(input) = input.map_err(|_| invalid("Нужно новое имя или звёздочка"))?;
    let name = input.name.as_deref().map(name_of).transpose()?;
    let account = session.0.account_id;
    let mut conn = connection(&state).await?;
    let item = own(&mut conn, account, id).await?;
    if let Some(name) = name.as_deref()
        && name != item.name
    {
        let occupied: Option<Uuid> = sqlx::query_scalar(
            "SELECT id FROM drive_items WHERE owner_id = $1 \
             AND parent_id IS NOT DISTINCT FROM $2 AND name = $3 AND trashed_at IS NULL AND id <> $4",
        )
        .bind(account)
        .bind(item.parent_id)
        .bind(name)
        .bind(id)
        .fetch_optional(&mut *conn)
        .await
        .map_err(db_error)?;
        if occupied.is_some() {
            return Err(taken_name());
        }
        let renamed = sqlx::query(
            "UPDATE drive_items SET name = $3, updated_at = now() WHERE id = $1 AND owner_id = $2",
        )
        .bind(id)
        .bind(account)
        .bind(name)
        .execute(&mut *conn)
        .await;
        match renamed {
            Ok(_) => {}
            Err(error) if unique_violation(&error) => return Err(taken_name()),
            Err(error) => return Err(db_error(error)),
        }
    }
    if let Some(starred) = input.starred {
        sqlx::query(
            "UPDATE drive_items SET starred = $3, updated_at = now() WHERE id = $1 AND owner_id = $2",
        )
        .bind(id)
        .bind(account)
        .bind(starred)
        .execute(&mut *conn)
        .await
        .map_err(db_error)?;
    }
    Ok(Json(own(&mut conn, account, id).await?))
}

/// Сразу несколько файлов и папок, от 1 до 1000.
#[derive(Debug, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct DriveIds {
    pub ids: Vec<Uuid>,
}

#[derive(Debug, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct DriveMove {
    pub ids: Vec<Uuid>,
    /// Куда; нет — в корень.
    pub parent_id: Option<Uuid>,
}

/// Список ID из запроса: без повторов, от 1 до 1000.
fn ids_of(ids: &[Uuid]) -> Result<Vec<Uuid>, ApiError> {
    if ids.is_empty() {
        return Err(invalid("Не выбран ни один файл или папка"));
    }
    if ids.len() > 1000 {
        return Err(invalid(
            "За раз можно выбрать не больше 1000 файлов и папок",
        ));
    }
    let mut unique = Vec::with_capacity(ids.len());
    for &id in ids {
        if !unique.contains(&id) {
            unique.push(id);
        }
    }
    Ok(unique)
}

/// Дерево папок одного человека меняют по очереди: до конца транзакции. Иначе «A в B» и «B в A»
/// прошли бы обе проверки и замкнули папки в кольцо, а файл лёг бы в папку, которую в этот миг
/// убирают в корзину.
async fn hold_tree(conn: &mut PgConnection, account: Uuid) -> Result<(), sqlx::Error> {
    sqlx::query("SELECT pg_advisory_xact_lock(hashtextextended('qubite.drive.tree:' || $1, 0))")
        .bind(account.to_string())
        .execute(conn)
        .await?;
    Ok(())
}

/// Чем не вышла операция в транзакции: гонку имён повторяем, остальное — отказ.
enum Fail {
    Unique,
    Api(ApiError),
    Db(sqlx::Error),
}

/// Что сделать в транзакции.
#[derive(Clone, Copy)]
enum Work {
    Move(Option<Uuid>),
    Restore,
}

/// Выполнить в транзакции; гонку имён по уникальному индексу повторяем с новым номером.
async fn retry_unique(
    conn: &mut PgConnection,
    account: Uuid,
    ids: &[Uuid],
    work: Work,
) -> Result<(), ApiError> {
    for _ in 0..TRIES {
        let mut tx = conn.begin().await.map_err(db_error)?;
        let done = match work {
            Work::Move(parent) => move_all(&mut tx, account, ids, parent).await,
            Work::Restore => restore_all(&mut tx, account, ids).await,
        };
        match done {
            Ok(()) => match tx.commit().await {
                Ok(()) => return Ok(()),
                Err(error) if unique_violation(&error) => {}
                Err(error) => return Err(db_error(error)),
            },
            Err(Fail::Unique) => {}
            Err(Fail::Api(error)) => return Err(error),
            Err(Fail::Db(error)) => return Err(db_error(error)),
        }
    }
    Err(ApiError::internal())
}

fn not_in_trash() -> ApiError {
    ApiError::new(StatusCode::NOT_FOUND, "not_found", "В корзине такого нет")
}

/// Переложить. Тёзка на новом месте — «имя (2)». Всё или ничего.
#[utoipa::path(post, path = "/api/v1/drive/move", tag = "drive", operation_id = "drive_move", request_body = DriveMove,
    responses(
        (status = 204, description = "Переложено"),
        (status = 400, description = "Папку нельзя положить в неё саму", body = ApiErrorBody),
        (status = 404, description = "Чего-то из списка нет или оно чужое", body = ApiErrorBody),
    ))]
pub async fn move_to(
    State(state): State<AppState>,
    session: Authenticated,
    input: Result<Json<DriveMove>, JsonRejection>,
) -> Result<StatusCode, ApiError> {
    authorize::<Write>(&state, &session, MODULE).await?;
    let Json(input) = input.map_err(|_| invalid("Не выбрано, что переложить"))?;
    let ids = ids_of(&input.ids)?;
    let account = session.0.account_id;
    let mut conn = connection(&state).await?;
    retry_unique(&mut conn, account, &ids, Work::Move(input.parent_id)).await?;
    Ok(StatusCode::NO_CONTENT)
}

/// Строка файла или папки, нужная для переезда.
#[derive(sqlx::FromRow)]
struct MoveItem {
    id: Uuid,
    kind: String,
    name: String,
    parent_id: Option<Uuid>,
}

async fn move_all(
    conn: &mut PgConnection,
    account: Uuid,
    ids: &[Uuid],
    parent: Option<Uuid>,
) -> Result<(), Fail> {
    hold_tree(&mut *conn, account).await.map_err(Fail::Db)?;
    if let Some(parent) = parent
        && live_folder(&mut *conn, account, parent)
            .await
            .map_err(Fail::Api)?
            .is_none()
    {
        return Err(Fail::Api(folder_missing()));
    }
    let rows: Vec<MoveItem> = sqlx::query_as(
        "SELECT id, kind, name, parent_id FROM drive_items \
         WHERE id = ANY($1) AND owner_id = $2 AND trashed_at IS NULL \
         ORDER BY id FOR UPDATE",
    )
    .bind(ids)
    .bind(account)
    .fetch_all(&mut *conn)
    .await
    .map_err(Fail::Db)?;
    if rows.len() != ids.len() {
        return Err(Fail::Api(not_found()));
    }
    if let Some(parent) = parent {
        for row in rows.iter().filter(|row| row.kind == "folder") {
            if inside(&mut *conn, row.id, parent)
                .await
                .map_err(Fail::Api)?
            {
                return Err(Fail::Api(invalid(
                    "Папку нельзя положить в неё саму или её содержимое",
                )));
            }
        }
    }
    // Имена, уже занятые на новом месте, включая выбранные, которые там уже лежат:
    // они остаются как были, а пришедшие тёзки получают номер.
    let mut taken: HashSet<String> = sqlx::query_scalar(
        "SELECT name FROM drive_items WHERE owner_id = $1 AND parent_id IS NOT DISTINCT FROM $2 \
         AND trashed_at IS NULL",
    )
    .bind(account)
    .bind(parent)
    .fetch_all(&mut *conn)
    .await
    .map_err(Fail::Db)?
    .into_iter()
    .collect();
    let mut moving_ids = Vec::new();
    let mut moving_names = Vec::new();
    for row in rows {
        if row.parent_id == parent {
            continue;
        }
        moving_names.push(free_name(&row.name, &mut taken));
        moving_ids.push(row.id);
    }
    if moving_ids.is_empty() {
        return Ok(());
    }
    let moved = sqlx::query(
        "UPDATE drive_items i SET parent_id = $3, name = v.name, updated_at = now() \
         FROM unnest($1::uuid[], $2::text[]) AS v(id, name) \
         WHERE i.id = v.id AND i.owner_id = $4",
    )
    .bind(&moving_ids)
    .bind(&moving_names)
    .bind(parent)
    .bind(account)
    .execute(&mut *conn)
    .await;
    match moved {
        Ok(_) => Ok(()),
        Err(error) if unique_violation(&error) => Err(Fail::Unique),
        Err(error) => Err(Fail::Db(error)),
    }
}

/// В корзину: папка — вместе с содержимым. Ссылки на удалённое сразу перестают работать.
#[utoipa::path(post, path = "/api/v1/drive/trash", tag = "drive", operation_id = "drive_trash", request_body = DriveIds,
    responses(
        (status = 204, description = "В корзине на 30 дней"),
        (status = 404, description = "Чего-то из списка нет или оно чужое", body = ApiErrorBody),
    ))]
pub async fn trash(
    State(state): State<AppState>,
    session: Authenticated,
    input: Result<Json<DriveIds>, JsonRejection>,
) -> Result<StatusCode, ApiError> {
    authorize::<Write>(&state, &session, MODULE).await?;
    let Json(input) = input.map_err(|_| invalid("Не выбрано, что убрать в корзину"))?;
    let ids = ids_of(&input.ids)?;
    let account = session.0.account_id;
    let mut conn = connection(&state).await?;
    let mut tx = conn.begin().await.map_err(db_error)?;
    hold_tree(&mut tx, account).await.map_err(db_error)?;
    let known: Vec<Uuid> =
        sqlx::query_scalar("SELECT id FROM drive_items WHERE id = ANY($1) AND owner_id = $2")
            .bind(&ids)
            .bind(account)
            .fetch_all(&mut *tx)
            .await
            .map_err(db_error)?;
    if known.len() != ids.len() {
        return Err(not_found());
    }
    // Рекурсия по папкам идёт вложенными циклами по индексу parent_id, а не хеш-соединением.
    sqlx::query("SET LOCAL enable_hashjoin = off")
        .execute(&mut *tx)
        .await
        .map_err(db_error)?;
    // Всё живое из выбранного и всё внутри выбранных папок получает `trashed_with` верхней
    // выбранной строки. Вложенная выбранная папка своё дерево не начинает: им уже занялась верхняя.
    // То, что уже было в корзине раньше, не трогаем.
    let touched: Vec<Uuid> = sqlx::query_scalar(
        "WITH RECURSIVE seeds AS ( \
             SELECT id FROM drive_items \
             WHERE owner_id = $1 AND id = ANY($2) AND trashed_at IS NULL \
         ), nested AS ( \
             SELECT i.id FROM drive_items i JOIN seeds s ON i.parent_id = s.id \
                 WHERE i.trashed_at IS NULL \
             UNION \
             SELECT i.id FROM drive_items i JOIN nested n ON i.parent_id = n.id \
                 WHERE i.trashed_at IS NULL \
         ), tops AS ( \
             SELECT id FROM seeds WHERE id NOT IN (SELECT id FROM nested) \
         ), under(root, id) AS ( \
             SELECT id, id FROM tops \
             UNION ALL \
             SELECT u.root, i.id FROM drive_items i JOIN under u ON i.parent_id = u.id \
                 WHERE i.trashed_at IS NULL \
         ) \
         UPDATE drive_items i SET trashed_at = now(), trashed_with = u.root, updated_at = now() \
         FROM under u WHERE i.id = u.id AND i.trashed_at IS NULL \
         RETURNING i.id",
    )
    .bind(account)
    .bind(&ids)
    .fetch_all(&mut *tx)
    .await
    .map_err(db_error)?;
    if !touched.is_empty() {
        sqlx::query(
            "UPDATE drive_links SET revoked_at = now() \
             WHERE item_id = ANY($1) AND revoked_at IS NULL",
        )
        .bind(&touched)
        .execute(&mut *tx)
        .await
        .map_err(db_error)?;
    }
    tx.commit().await.map_err(db_error)?;
    Ok(StatusCode::NO_CONTENT)
}

/// Вернуть из корзины на прежнее место; папки там уже нет — в корень. Тёзка — «имя (2)».
#[utoipa::path(post, path = "/api/v1/drive/restore", tag = "drive", operation_id = "drive_restore", request_body = DriveIds,
    responses(
        (status = 204, description = "Вернули"),
        (status = 404, description = "Чего-то из списка нет в корзине", body = ApiErrorBody),
    ))]
pub async fn restore(
    State(state): State<AppState>,
    session: Authenticated,
    input: Result<Json<DriveIds>, JsonRejection>,
) -> Result<StatusCode, ApiError> {
    authorize::<Write>(&state, &session, MODULE).await?;
    let Json(input) = input.map_err(|_| invalid("Не выбрано, что вернуть"))?;
    let ids = ids_of(&input.ids)?;
    let account = session.0.account_id;
    let mut conn = connection(&state).await?;
    retry_unique(&mut conn, account, &ids, Work::Restore).await?;
    Ok(StatusCode::NO_CONTENT)
}

/// Строка удалённого корня, которую возвращаем из корзины.
#[derive(sqlx::FromRow)]
struct RestoreRow {
    id: Uuid,
    parent_id: Option<Uuid>,
    name: String,
}

async fn restore_all(conn: &mut PgConnection, account: Uuid, ids: &[Uuid]) -> Result<(), Fail> {
    hold_tree(&mut *conn, account).await.map_err(Fail::Db)?;
    let found: Vec<(Uuid, Uuid)> = sqlx::query_as(
        "SELECT id, trashed_with FROM drive_items \
         WHERE id = ANY($1) AND owner_id = $2 AND trashed_at IS NOT NULL",
    )
    .bind(ids)
    .bind(account)
    .fetch_all(&mut *conn)
    .await
    .map_err(Fail::Db)?;
    if found.len() != ids.len() {
        return Err(Fail::Api(not_in_trash()));
    }
    let mut root_ids: Vec<Uuid> = Vec::new();
    for (_, root) in found {
        if !root_ids.contains(&root) {
            root_ids.push(root);
        }
    }
    let mut rows: Vec<RestoreRow> = sqlx::query_as(
        "SELECT id, parent_id, name FROM drive_items \
         WHERE id = ANY($1) AND owner_id = $2 AND trashed_with = id",
    )
    .bind(&root_ids)
    .bind(account)
    .fetch_all(&mut *conn)
    .await
    .map_err(Fail::Db)?;
    if rows.is_empty() {
        return Ok(());
    }
    rows.sort_by_key(|row| row.id);
    let roots: HashSet<Uuid> = rows.iter().map(|row| row.id).collect();

    // Чей корень у старого родителя, если он сам в корзине: такого родителя
    // возвращаем раньше ребёнка, чтобы ребёнок лёг внутрь, а не в корень.
    let parent_ids: Vec<Uuid> = rows.iter().filter_map(|row| row.parent_id).collect();
    let mut parent_root: HashMap<Uuid, Uuid> = HashMap::new();
    if !parent_ids.is_empty() {
        let trashed: Vec<(Uuid, Uuid)> = sqlx::query_as(
            "SELECT id, trashed_with FROM drive_items \
             WHERE id = ANY($1) AND owner_id = $2 AND trashed_at IS NOT NULL",
        )
        .bind(&parent_ids)
        .bind(account)
        .fetch_all(&mut *conn)
        .await
        .map_err(Fail::Db)?;
        for (id, root) in trashed {
            if roots.contains(&root) {
                parent_root.insert(id, root);
            }
        }
    }
    let wait_for = |row: &RestoreRow| -> Option<Uuid> {
        row.parent_id
            .and_then(|parent| parent_root.get(&parent).copied())
            .filter(|&root| root != row.id)
    };

    let mut pending = rows;
    let mut processed: HashSet<Uuid> = HashSet::new();
    while !pending.is_empty() {
        // Возвращаем те корни, чей старый родитель уже жив или вернулся в прошлом круге.
        let (mut wave, rest): (Vec<RestoreRow>, Vec<RestoreRow>) = pending
            .into_iter()
            .partition(|row| wait_for(row).is_none_or(|root| processed.contains(&root)));
        if wave.is_empty() {
            // В дереве папок циклов нет; если всё же вышло, возвращаем оставшихся как есть.
            wave = rest;
            pending = Vec::new();
        } else {
            pending = rest;
        }

        let old_parents: Vec<Uuid> = wave.iter().filter_map(|row| row.parent_id).collect();
        let live: HashSet<Uuid> = if old_parents.is_empty() {
            HashSet::new()
        } else {
            sqlx::query_scalar::<_, Uuid>(
                "SELECT id FROM drive_items \
                 WHERE id = ANY($1) AND owner_id = $2 AND kind = 'folder' AND trashed_at IS NULL",
            )
            .bind(&old_parents)
            .bind(account)
            .fetch_all(&mut *conn)
            .await
            .map_err(Fail::Db)?
            .into_iter()
            .collect()
        };
        // На прежнее место, если папка там жива (или вернулась в прошлом круге); иначе — в корень.
        let mut destinations: Vec<Option<Uuid>> = Vec::with_capacity(wave.len());
        let mut want_root = false;
        for row in &wave {
            let destination = match row.parent_id {
                Some(parent) if live.contains(&parent) => Some(parent),
                _ => {
                    want_root = true;
                    None
                }
            };
            destinations.push(destination);
        }
        let dest_ids: Vec<Uuid> = destinations
            .iter()
            .filter_map(|parent| *parent)
            .collect::<HashSet<Uuid>>()
            .into_iter()
            .collect();
        let mut taken: HashMap<Option<Uuid>, HashSet<String>> = HashMap::new();
        for destination in &destinations {
            taken.entry(*destination).or_default();
        }
        let name_rows: Vec<(Option<Uuid>, String)> = sqlx::query_as(
            "SELECT parent_id, name FROM drive_items \
             WHERE owner_id = $1 AND trashed_at IS NULL \
               AND (parent_id = ANY($2::uuid[]) OR ($3::boolean AND parent_id IS NULL))",
        )
        .bind(account)
        .bind(&dest_ids)
        .bind(want_root)
        .fetch_all(&mut *conn)
        .await
        .map_err(Fail::Db)?;
        for (parent, name) in name_rows {
            if let Some(set) = taken.get_mut(&parent) {
                set.insert(name);
            }
        }
        let mut ids_to_restore = Vec::with_capacity(wave.len());
        let mut parents_to_set = Vec::with_capacity(wave.len());
        let mut names_to_set = Vec::with_capacity(wave.len());
        for (row, destination) in wave.iter().zip(destinations.iter()) {
            let set = taken.entry(*destination).or_default();
            names_to_set.push(free_name(&row.name, set));
            parents_to_set.push(*destination);
            ids_to_restore.push(row.id);
            processed.insert(row.id);
        }
        // Строки корней: новое место и имя, снова живые. Одним запросом на весь круг.
        let roots_updated = sqlx::query(
            "UPDATE drive_items i \
             SET parent_id = v.parent_id, name = v.name, \
                 trashed_at = NULL, trashed_with = NULL, updated_at = now() \
             FROM unnest($1::uuid[], $2::uuid[], $3::text[]) AS v(id, parent_id, name) \
             WHERE i.id = v.id AND i.owner_id = $4 \
               AND i.trashed_with = i.id AND i.trashed_at IS NOT NULL",
        )
        .bind(&ids_to_restore)
        .bind(&parents_to_set)
        .bind(&names_to_set)
        .bind(account)
        .execute(&mut *conn)
        .await;
        match roots_updated {
            Ok(_) => {}
            Err(error) if unique_violation(&error) => return Err(Fail::Unique),
            Err(error) => return Err(Fail::Db(error)),
        }
        // Остальное содержимое этих папок возвращаем одним запросом.
        let children_updated = sqlx::query(
            "UPDATE drive_items SET trashed_at = NULL, trashed_with = NULL, updated_at = now() \
             WHERE owner_id = $1 AND trashed_with = ANY($2) AND trashed_at IS NOT NULL",
        )
        .bind(account)
        .bind(&ids_to_restore)
        .execute(&mut *conn)
        .await;
        match children_updated {
            Ok(_) => {}
            Err(error) if unique_violation(&error) => return Err(Fail::Unique),
            Err(error) => return Err(Fail::Db(error)),
        }
    }
    Ok(())
}

/// Удалить из корзины насовсем. Живое этим не удалить — 404.
#[utoipa::path(post, path = "/api/v1/drive/delete", tag = "drive", operation_id = "drive_delete", request_body = DriveIds,
    responses(
        (status = 204, description = "Удалено"),
        (status = 404, description = "Чего-то из списка нет в корзине", body = ApiErrorBody),
    ))]
pub async fn delete(
    State(state): State<AppState>,
    session: Authenticated,
    input: Result<Json<DriveIds>, JsonRejection>,
) -> Result<StatusCode, ApiError> {
    authorize::<Write>(&state, &session, MODULE).await?;
    let Json(input) = input.map_err(|_| invalid("Не выбрано, что удалить"))?;
    let ids = ids_of(&input.ids)?;
    let account = session.0.account_id;
    let mut conn = connection(&state).await?;
    let mut tx = conn.begin().await.map_err(db_error)?;
    hold_tree(&mut tx, account).await.map_err(db_error)?;
    let trashed: Vec<Uuid> = sqlx::query_scalar(
        "SELECT id FROM drive_items \
         WHERE id = ANY($1) AND owner_id = $2 AND trashed_at IS NOT NULL",
    )
    .bind(&ids)
    .bind(account)
    .fetch_all(&mut *tx)
    .await
    .map_err(db_error)?;
    if trashed.len() != ids.len() {
        return Err(not_in_trash());
    }
    sqlx::query("DELETE FROM drive_items WHERE id = ANY($1) AND owner_id = $2")
        .bind(&ids)
        .bind(account)
        .execute(&mut *tx)
        .await
        .map_err(db_error)?;
    tx.commit().await.map_err(db_error)?;
    Ok(StatusCode::NO_CONTENT)
}

/// Очистить корзину.
#[utoipa::path(delete, path = "/api/v1/drive/trash", tag = "drive", operation_id = "drive_trash_empty",
    responses((status = 204, description = "Пусто")))]
pub async fn empty_trash(
    State(state): State<AppState>,
    session: Authenticated,
) -> Result<StatusCode, ApiError> {
    authorize::<Write>(&state, &session, MODULE).await?;
    let account = session.0.account_id;
    let mut conn = connection(&state).await?;
    let mut tx = conn.begin().await.map_err(db_error)?;
    hold_tree(&mut tx, account).await.map_err(db_error)?;
    sqlx::query("DELETE FROM drive_items WHERE owner_id = $1 AND trashed_at IS NOT NULL")
        .bind(account)
        .execute(&mut *tx)
        .await
        .map_err(db_error)?;
    tx.commit().await.map_err(db_error)?;
    Ok(StatusCode::NO_CONTENT)
}

/// Сколько занято и сколько осталось, байты.
#[derive(Debug, Serialize, ToSchema)]
pub struct DriveUsage {
    /// Живые файлы; одинаковое содержимое считается один раз.
    pub used: i64,
    /// То, что занимает только корзина: столько освободится, если её очистить.
    pub trash: i64,
    /// Предел Диска.
    pub quota: i64,
    /// Сколько ещё можно положить: меньшее из остатка предела и места на хранилище.
    pub free: i64,
    /// Хранилище отвечает.
    pub online: bool,
    /// Есть свежая вторая копия файлов на другом сервере или диске.
    pub second_copy: bool,
}

#[utoipa::path(get, path = "/api/v1/drive/usage", tag = "drive", operation_id = "drive_usage",
    responses((status = 200, description = "Место", body = DriveUsage)))]
pub async fn usage(
    State(state): State<AppState>,
    session: Authenticated,
) -> Result<Json<DriveUsage>, ApiError> {
    authorize::<Read>(&state, &session, MODULE).await?;
    let mut conn = connection(&state).await?;
    let (used, trash) = volume(&mut conn).await?;
    let (promised, received) = unfinished(&mut conn).await?;
    let (online, free) = match state.drive.store.space().await {
        Ok(space) => (
            true,
            Some(room_of(
                &state.drive,
                used.saturating_add(trash),
                promised,
                received,
                space.free,
            )),
        ),
        // Хранилище молчит — это не ошибка: говорим, что связи нет.
        Err(StoreError::Offline(why)) => {
            tracing::warn!(why, "Диск: хранилище не отвечает");
            (false, None)
        }
        Err(error) => return Err(store_error(error)),
    };
    Ok(Json(DriveUsage {
        used,
        trash,
        quota: state.drive.quota,
        // Пока хранилище молчит, класть некуда.
        free: free.unwrap_or(0),
        online,
        // Второй копии пока нет: файла QUBITE_DATA_DIR-соседа ещё не завели.
        second_copy: false,
    }))
}

/// Уникальное содержимое: живых файлов (`used`) и то, что держит только корзина (`trash`).
async fn volume(conn: &mut PgConnection) -> Result<(i64, i64), ApiError> {
    let used: i64 = sqlx::query_scalar(
        "SELECT COALESCE(SUM(b.size), 0)::bigint FROM drive_blobs b \
         WHERE EXISTS (SELECT 1 FROM drive_items i WHERE i.sha256 = b.sha256 AND i.trashed_at IS NULL)",
    )
    .fetch_one(&mut *conn)
    .await
    .map_err(db_error)?;
    let trash: i64 = sqlx::query_scalar(
        "SELECT COALESCE(SUM(b.size), 0)::bigint FROM drive_blobs b \
         WHERE NOT EXISTS (SELECT 1 FROM drive_items i WHERE i.sha256 = b.sha256 AND i.trashed_at IS NULL) \
           AND EXISTS (SELECT 1 FROM drive_items i WHERE i.sha256 = b.sha256 AND i.trashed_at IS NOT NULL)",
    )
    .fetch_one(&mut *conn)
    .await
    .map_err(db_error)?;
    Ok((used, trash))
}

/// Незаконченные загрузки: сколько обещано целиком и сколько из этого уже записано.
pub(super) async fn unfinished(conn: &mut PgConnection) -> Result<(i64, i64), ApiError> {
    sqlx::query_as(
        "SELECT COALESCE(SUM(size), 0)::bigint, COALESCE(SUM(received), 0)::bigint \
         FROM drive_uploads WHERE state IN ('uploading', 'checking')",
    )
    .fetch_one(&mut *conn)
    .await
    .map_err(db_error)
}

/// Меньшее из остатка предела и места на хранилище минус запас.
/// Незаконченные загрузки занимают предел целиком (`promised`), а на хранилище — только
/// недописанное (`promised - received`): принятые байты уже лежат в `.part` и учтены
/// в `storage_free`. Одни и те же правила для `usage`, `POST /uploads` и соседей.
pub(super) fn room_of(
    drive: &Drive,
    occupied: i64,
    promised: i64,
    received: i64,
    storage_free: u64,
) -> i64 {
    let quota_left = drive
        .quota
        .saturating_sub(occupied)
        .saturating_sub(promised);
    let storage_left = i64::try_from(storage_free)
        .unwrap_or(i64::MAX)
        .saturating_sub(drive.reserve)
        .saturating_sub(promised.saturating_sub(received));
    quota_left.min(storage_left).max(0)
}

// ---------------------------------------------------------------- для соседей по модулю

/// Новый файл, который кладут на Диск.
pub(super) struct NewFile<'a> {
    pub parent: Option<Uuid>,
    pub name: &'a str,
    pub sha256: Sha256,
    pub size: i64,
    pub mime: &'a str,
    pub modified_at: OffsetDateTime,
    /// Если файл с тем же именем и тем же `sha256` уже лежит в этой папке — вернуть его без дубля.
    pub same: bool,
    /// Обновить существующий файл на месте, положив прежнюю версию в корзину.
    pub replaces: Option<Uuid>,
}

#[derive(sqlx::FromRow)]
struct ReplaceRow {
    parent_id: Option<Uuid>,
    name: String,
    sha256: Option<Vec<u8>>,
    size: i64,
    mime: String,
    modified_at: OffsetDateTime,
}

/// Записать файл в папку. Имя занято — «имя (2).jpg». Содержимое уже есть в `drive_blobs`.
/// Звать в транзакции: замок дерева держится до её конца.
pub(super) async fn add_file(
    conn: &mut PgConnection,
    account: Uuid,
    file: NewFile<'_>,
) -> Result<DriveItem, ApiError> {
    let name = name_of(file.name)?;
    hold_tree(&mut *conn, account).await.map_err(db_error)?;
    // Папку убрали в корзину, пока файл грузился, — файл ложится в корень.
    let parent = match file.parent {
        Some(parent) => live_folder(&mut *conn, account, parent).await?,
        None => None,
    };
    if let Some(old_id) = file.replaces {
        let old: Option<ReplaceRow> = sqlx::query_as(
            "SELECT parent_id, name, sha256, size, mime, modified_at \
             FROM drive_items \
             WHERE id = $1 AND owner_id = $2 AND kind = 'file' AND trashed_at IS NULL \
             FOR UPDATE",
        )
        .bind(old_id)
        .bind(account)
        .fetch_optional(&mut *conn)
        .await
        .map_err(db_error)?;
        if let Some(old) = old {
            if old.sha256.as_deref() != Some(file.sha256.0.as_slice()) {
                let archive_id = Uuid::now_v7();
                sqlx::query(
                    "INSERT INTO drive_items \
                         (id, owner_id, parent_id, kind, name, sha256, size, mime, modified_at, trashed_at, trashed_with) \
                     VALUES ($1, $2, $3, 'file', $4, $5, $6, $7, $8, now(), $1)",
                )
                .bind(archive_id)
                .bind(account)
                .bind(old.parent_id)
                .bind(&old.name)
                .bind(&old.sha256)
                .bind(old.size)
                .bind(&old.mime)
                .bind(old.modified_at)
                .execute(&mut *conn)
                .await
                .map_err(db_error)?;
            }
            sqlx::query(
                "UPDATE drive_items \
                 SET sha256 = $3, size = $4, mime = $5, modified_at = $6, updated_at = now() \
                 WHERE id = $1 AND owner_id = $2",
            )
            .bind(old_id)
            .bind(account)
            .bind(file.sha256.0.as_slice())
            .bind(file.size)
            .bind(file.mime)
            .bind(file.modified_at)
            .execute(&mut *conn)
            .await
            .map_err(db_error)?;
            return own(&mut *conn, account, old_id).await;
        }
    }
    if file.same {
        let existing: Option<Uuid> = sqlx::query_scalar(
            "SELECT id FROM drive_items \
             WHERE owner_id = $1 AND parent_id IS NOT DISTINCT FROM $2 \
               AND kind = 'file' AND name = $3 AND sha256 = $4 AND trashed_at IS NULL \
             LIMIT 1",
        )
        .bind(account)
        .bind(parent)
        .bind(&name)
        .bind(file.sha256.0.as_slice())
        .fetch_optional(&mut *conn)
        .await
        .map_err(db_error)?;
        if let Some(existing_id) = existing {
            return own(&mut *conn, account, existing_id).await;
        }
    }
    let mut nth = 1u32;
    loop {
        let candidate = if nth == 1 {
            name.clone()
        } else {
            numbered(&name, nth)
        };
        let id = Uuid::now_v7();
        // Гонка двух одинаковых имён: ON CONFLICT не роняет транзакцию, а номер даём новый.
        let inserted = sqlx::query(
            "INSERT INTO drive_items \
                 (id, owner_id, parent_id, kind, name, sha256, size, mime, modified_at) \
             VALUES ($1, $2, $3, 'file', $4, $5, $6, $7, $8) \
             ON CONFLICT (owner_id, parent_id, name) WHERE trashed_at IS NULL DO NOTHING",
        )
        .bind(id)
        .bind(account)
        .bind(parent)
        .bind(&candidate)
        .bind(file.sha256.0.as_slice())
        .bind(file.size)
        .bind(file.mime)
        .bind(file.modified_at)
        .execute(&mut *conn)
        .await
        .map_err(db_error)?;
        if inserted.rows_affected() > 0 {
            return own(&mut *conn, account, id).await;
        }
        nth += 1;
    }
}

/// Папка по пути вроде `Лето/2026` внутри `parent`; чего нет — создаётся. Звать в транзакции.
pub(super) async fn folder_at(
    conn: &mut PgConnection,
    account: Uuid,
    parent: Option<Uuid>,
    path: &str,
) -> Result<Option<Uuid>, ApiError> {
    hold_tree(&mut *conn, account).await.map_err(db_error)?;
    // Папку убрали в корзину, пока файл грузился, — путь начинается от корня.
    let mut current = match parent {
        Some(parent) => live_folder(&mut *conn, account, parent).await?,
        None => None,
    };
    let path = path.trim().trim_matches('/');
    if path.is_empty() {
        return Ok(current);
    }
    for part in path.split('/').filter(|part| !part.is_empty()) {
        let name = name_of(part)?;
        current = Some(folder_in(conn, account, current, &name).await?);
    }
    Ok(current)
}

/// Найти или создать папку `name` внутри `parent`; гонка двух создателей даёт одну папку.
async fn folder_in(
    conn: &mut PgConnection,
    account: Uuid,
    parent: Option<Uuid>,
    name: &str,
) -> Result<Uuid, ApiError> {
    let mut nth = 1u32;
    loop {
        let candidate = if nth == 1 {
            name.to_owned()
        } else {
            numbered(name, nth)
        };
        if let Some(id) = find_folder(&mut *conn, account, parent, &candidate).await? {
            return Ok(id);
        }
        let id = Uuid::now_v7();
        let inserted = sqlx::query(
            "INSERT INTO drive_items (id, owner_id, parent_id, kind, name) \
             VALUES ($1, $2, $3, 'folder', $4) \
             ON CONFLICT (owner_id, parent_id, name) WHERE trashed_at IS NULL DO NOTHING",
        )
        .bind(id)
        .bind(account)
        .bind(parent)
        .bind(&candidate)
        .execute(&mut *conn)
        .await
        .map_err(db_error)?;
        if inserted.rows_affected() > 0 {
            return Ok(id);
        }
        // Кто-то занял имя в тот же миг: если это папка — возьмём её (следующий круг),
        // если файл — пробуем с номером.
        if find_folder(&mut *conn, account, parent, &candidate)
            .await?
            .is_none()
        {
            nth += 1;
        }
    }
}

/// Живое `id` — это сама папка `root` или лежит где-то внутри неё.
pub(super) async fn inside(
    conn: &mut PgConnection,
    root: Uuid,
    id: Uuid,
) -> Result<bool, ApiError> {
    let found: bool = sqlx::query_scalar(
        "WITH RECURSIVE tree(id) AS ( \
             SELECT id FROM drive_items WHERE id = $1 AND trashed_at IS NULL \
             UNION \
             SELECT i.id FROM drive_items i JOIN tree t ON i.parent_id = t.id \
                 WHERE i.trashed_at IS NULL \
         ) \
         SELECT EXISTS (SELECT 1 FROM tree WHERE id = $2)",
    )
    .bind(root)
    .bind(id)
    .fetch_one(&mut *conn)
    .await
    .map_err(db_error)?;
    Ok(found)
}

/// Живое содержимое папки: папки сверху, дальше по имени. Не больше страницы за раз.
pub(super) async fn children(
    conn: &mut PgConnection,
    folder: Uuid,
    skip: i64,
) -> Result<Vec<DriveItem>, ApiError> {
    let sql = format!(
        "SELECT {ITEM} FROM {FROM_ITEMS} WHERE i.parent_id = $1 AND i.trashed_at IS NULL \
         ORDER BY {} LIMIT $2 OFFSET $3",
        order_of(DriveSort::Name)
    );
    sqlx::query_as(sqlx::AssertSqlSafe(sql))
        .bind(folder)
        .bind(PAGE)
        .bind(skip.max(0))
        .fetch_all(&mut *conn)
        .await
        .map_err(db_error)
}

/// Папки от `root` (он первый; нет — от корня Диска) до `folder` включительно.
pub(super) async fn path_of(
    conn: &mut PgConnection,
    folder: Uuid,
    root: Option<Uuid>,
) -> Result<Vec<DriveCrumb>, ApiError> {
    let mut rows: Vec<DriveCrumb> = sqlx::query_as(
        "WITH RECURSIVE path(id, name, parent_id, depth) AS ( \
             SELECT id, name, parent_id, 0 FROM drive_items WHERE id = $1 \
             UNION ALL \
             SELECT i.id, i.name, i.parent_id, p.depth + 1 \
                 FROM drive_items i JOIN path p ON i.id = p.parent_id \
         ) \
         SELECT id, name FROM path ORDER BY depth",
    )
    .bind(folder)
    .fetch_all(&mut *conn)
    .await
    .map_err(db_error)?;
    if let Some(root) = root {
        // Выше открытой папки гость ничего не видит.
        match rows.iter().position(|row| row.id == root) {
            Some(at) => rows.truncate(at + 1),
            None => rows.clear(),
        }
    }
    rows.reverse();
    Ok(rows)
}

/// Своя живая папка (`kind = 'folder'`, не в корзине); иначе `None`.
async fn live_folder(
    conn: &mut PgConnection,
    account: Uuid,
    id: Uuid,
) -> Result<Option<Uuid>, ApiError> {
    sqlx::query_scalar(
        "SELECT id FROM drive_items WHERE id = $1 AND owner_id = $2 \
         AND kind = 'folder' AND trashed_at IS NULL",
    )
    .bind(id)
    .bind(account)
    .fetch_optional(&mut *conn)
    .await
    .map_err(db_error)
}

async fn find_folder(
    conn: &mut PgConnection,
    account: Uuid,
    parent: Option<Uuid>,
    name: &str,
) -> Result<Option<Uuid>, ApiError> {
    sqlx::query_scalar(
        "SELECT id FROM drive_items WHERE owner_id = $1 AND parent_id IS NOT DISTINCT FROM $2 \
         AND name = $3 AND kind = 'folder' AND trashed_at IS NULL",
    )
    .bind(account)
    .bind(parent)
    .bind(name)
    .fetch_optional(&mut *conn)
    .await
    .map_err(db_error)
}

/// Свободное имя в папке: «имя.jpg», затем «имя (2).jpg», «(3)» — до первого свободного.
fn free_name(name: &str, taken: &mut HashSet<String>) -> String {
    if !taken.contains(name) {
        taken.insert(name.to_owned());
        return name.to_owned();
    }
    let mut nth = 2u32;
    loop {
        let candidate = numbered(name, nth);
        if !taken.contains(&candidate) {
            taken.insert(candidate.clone());
            return candidate;
        }
        nth += 1;
    }
}

/// «имя (2).jpg»: номер перед расширением, всё вместе — не длиннее 255 знаков.
fn numbered(name: &str, nth: u32) -> String {
    let suffix = format!(" ({nth})");
    let suffix_len = suffix.chars().count();
    let (stem, ext) = match name.rfind('.') {
        Some(dot) if dot > 0 && dot + 1 < name.len() => (&name[..dot], &name[dot..]),
        _ => (name, ""),
    };
    // Если расширение само не влезает с номером, номер ставим в конец всего имени.
    let (stem, ext) = if suffix_len + ext.chars().count() >= MAX_NAME {
        (name, "")
    } else {
        (stem, ext)
    };
    let room = MAX_NAME - suffix_len - ext.chars().count();
    let stem: String = stem.chars().take(room).collect();
    format!("{stem}{suffix}{ext}")
}

fn sql_error_is(error: &sqlx::Error, code: &str) -> bool {
    matches!(error, sqlx::Error::Database(db) if db.code().as_deref() == Some(code))
}

/// Гонка имени по уникальному индексу `drive_items_name_idx`.
fn unique_violation(error: &sqlx::Error) -> bool {
    sql_error_is(error, "23505")
}

/// Содержимое успело снова понадобиться: внешний ключ не пустил удалить строку.
fn foreign_key_violation(error: &sqlx::Error) -> bool {
    sql_error_is(error, "23503")
}

// ---------------------------------------------------------------- уборка

/// Что убрала одна уборка.
#[derive(Debug, Default, Clone, Copy, PartialEq, Eq)]
pub struct Cleaned {
    /// Удалённые из корзины и насовсем строки.
    pub items: u64,
    /// Брошенные и давно законченные загрузки.
    pub uploads: u64,
    /// Содержимое, на которое никто не смотрит.
    pub blobs: u64,
}

/// Раз в час: корзина старше 30 дней, забытые загрузки и содержимое, на которое никто не
/// смотрит больше суток.
pub fn spawn_cleanup(state: AppState) -> tokio::task::JoinHandle<()> {
    tokio::spawn(async move {
        let mut every = tokio::time::interval(CLEAN_EVERY);
        loop {
            // Первый тик проходит сразу: уборка нужна и после перезапуска.
            every.tick().await;
            match clean(&state).await {
                Ok(done) if done != Cleaned::default() => {
                    tracing::info!(?done, "Диск: уборка закончена")
                }
                Ok(_) => {}
                Err(error) => tracing::warn!(?error, "Диск: уборка не удалась"),
            }
        }
    })
}

/// Сама уборка: корзина старше 30 дней, загрузки старше 14 дней (через `store.cancel`),
/// законченные старше суток и содержимое, на которое не смотрит ни одна строка.
/// Одна ошибка не останавливает остальную уборку.
pub async fn clean(state: &AppState) -> Result<Cleaned, ApiError> {
    let mut conn = connection(state).await?;
    let mut done = Cleaned::default();

    // Корзина старше 30 дней удаляется насовсем.
    match sqlx::query(
        "DELETE FROM drive_items WHERE trashed_at IS NOT NULL \
         AND trashed_at < now() - make_interval(days => $1)",
    )
    .bind(TRASH_DAYS)
    .execute(&mut *conn)
    .await
    {
        Ok(result) => done.items += result.rows_affected(),
        Err(error) => tracing::warn!(%error, "Диск: уборка не смогла почистить корзину"),
    }

    // Незаконченная загрузка ждёт 14 дней: потом бросаем и её, и её байты.
    let stale: Vec<Uuid> = match sqlx::query_scalar(
        "SELECT id FROM drive_uploads WHERE state IN ('uploading', 'checking') \
         AND touched_at < now() - make_interval(days => $1)",
    )
    .bind(UPLOAD_DAYS)
    .fetch_all(&mut *conn)
    .await
    {
        Ok(ids) => ids,
        Err(error) => {
            tracing::warn!(%error, "Диск: уборка не смогла найти забытые загрузки");
            Vec::new()
        }
    };
    for id in stale {
        // Та же блокировка, что у chunk/cancel: если загрузку только что продолжили, не трогаем.
        let _guard = super::uploads::lock_upload(id).await;
        let still_stale: Option<Uuid> = match sqlx::query_scalar(
            "SELECT id FROM drive_uploads WHERE id = $1 \
             AND state IN ('uploading', 'checking') \
             AND touched_at < now() - make_interval(days => $2)",
        )
        .bind(id)
        .bind(UPLOAD_DAYS)
        .fetch_optional(&mut *conn)
        .await
        {
            Ok(found) => found,
            Err(error) => {
                tracing::warn!(%error, %id, "Диск: уборка не смогла перепроверить загрузку");
                continue;
            }
        };
        if still_stale.is_none() {
            continue;
        }
        match state.drive.store.cancel(id).await {
            Ok(()) => match sqlx::query(
                "DELETE FROM drive_uploads WHERE id = $1 \
                 AND state IN ('uploading', 'checking') \
                 AND touched_at < now() - make_interval(days => $2)",
            )
            .bind(id)
            .bind(UPLOAD_DAYS)
            .execute(&mut *conn)
            .await
            {
                Ok(result) => done.uploads += result.rows_affected(),
                Err(error) => {
                    tracing::warn!(%error, %id, "Диск: брошенная загрузка осталась в базе")
                }
            },
            Err(error) => {
                tracing::warn!(error = %error, %id, "Диск: уборка не смогла бросить загрузку")
            }
        }
    }

    // Законченные строки живут сутки: клиент мог не получить ответ.
    match sqlx::query(
        "DELETE FROM drive_uploads WHERE state IN ('done', 'failed') \
         AND touched_at < now() - make_interval(days => 1)",
    )
    .execute(&mut *conn)
    .await
    {
        Ok(result) => done.uploads += result.rows_affected(),
        Err(error) => tracing::warn!(%error, "Диск: уборка не смогла убрать законченные загрузки"),
    }

    // Без хранилища содержимое не убрать: строку и байты убираем только вместе.
    match state.drive.store.space().await {
        Ok(_) => done.blobs += clean_blobs(state, &mut conn).await,
        Err(StoreError::Offline(why)) => {
            tracing::warn!(%why, "Диск: хранилище не отвечает, содержимое не убрано")
        }
        Err(error) => {
            tracing::warn!(%error, "Диск: хранилище ответило ошибкой, содержимое не убрано")
        }
    }
    Ok(done)
}

/// Содержимое без единой строки в `drive_items` и файлы в хранилище без строки в базе.
async fn clean_blobs(state: &AppState, conn: &mut PgConnection) -> u64 {
    let mut removed = 0u64;
    let names: Vec<String> = match sqlx::query_scalar(
        "SELECT encode(b.sha256, 'hex') FROM drive_blobs b \
         WHERE NOT EXISTS (SELECT 1 FROM drive_items i WHERE i.sha256 = b.sha256)",
    )
    .fetch_all(&mut *conn)
    .await
    {
        Ok(names) => names,
        Err(error) => {
            tracing::warn!(%error, "Диск: уборка не смогла найти ненужное содержимое");
            return 0;
        }
    };
    for hex in names {
        let Ok(sha) = Sha256::from_hex(&hex) else {
            tracing::warn!(%hex, "Диск: у содержимого плохой хеш");
            continue;
        };
        match remove_blob(state, conn, sha).await {
            Ok(true) => removed += 1,
            Ok(false) => {}
            Err(BlobFail::Offline(why)) => {
                tracing::warn!(%why, "Диск: хранилище не отвечает, содержимое не убрано");
                return removed;
            }
            Err(BlobFail::Other) => {}
        }
    }

    // На хранилище могли остаться файлы без строки в базе: сервер упал между переносом
    // готового файла на место и записью в базу.
    let known: HashSet<Vec<u8>> =
        match sqlx::query_scalar::<_, Vec<u8>>("SELECT sha256 FROM drive_blobs")
            .fetch_all(&mut *conn)
            .await
        {
            Ok(list) => list.into_iter().collect(),
            Err(error) => {
                tracing::warn!(%error, "Диск: уборка не смогла прочитать содержимое из базы");
                return removed;
            }
        };
    for first in 0..=255u8 {
        let list = match state.drive.store.list(first).await {
            Ok(list) => list,
            Err(StoreError::Offline(why)) => {
                tracing::warn!(%why, "Диск: хранилище не отвечает, содержимое не убрано");
                break;
            }
            Err(error) => {
                tracing::warn!(%error, first, "Диск: хранилище не отдало список файлов");
                continue;
            }
        };
        for (sha, _) in list {
            if known.contains(sha.0.as_slice()) {
                continue;
            }
            match state.drive.store.remove(sha, FRESH).await {
                Ok(true) => removed += 1,
                Ok(false) => {}
                Err(error) => {
                    tracing::warn!(error = %error, "Диск: лишний файл в хранилище не убран")
                }
            }
        }
    }
    removed
}

enum BlobFail {
    Offline(String),
    Other,
}

/// Убрать содержимое: сначала строку в транзакции, потом байты. Свежее и нужное — не трогаем.
async fn remove_blob(
    state: &AppState,
    conn: &mut PgConnection,
    sha: Sha256,
) -> Result<bool, BlobFail> {
    let mut tx = conn.begin().await.map_err(|_| BlobFail::Other)?;
    // Внешний ключ не даст удалить строку, если файл успел снова понадобиться.
    let deleted = sqlx::query("DELETE FROM drive_blobs WHERE sha256 = $1")
        .bind(sha.0.as_slice())
        .execute(&mut *tx)
        .await;
    match deleted {
        Ok(result) if result.rows_affected() > 0 => {}
        Ok(_) => return Ok(false),
        Err(error) if foreign_key_violation(&error) => return Ok(false),
        Err(error) => {
            tracing::warn!(%error, "Диск: уборка не смогла убрать строку содержимого");
            return Err(BlobFail::Other);
        }
    }
    match state.drive.store.remove(sha, FRESH).await {
        Ok(true) => match tx.commit().await {
            Ok(()) => Ok(true),
            Err(error) => {
                tracing::warn!(%error, "Диск: уборка не смогла закрепить удаление содержимого");
                Err(BlobFail::Other)
            }
        },
        // Свежее: могла только что понадобиться новая загрузка — строку возвращаем.
        Ok(false) => Ok(false),
        Err(StoreError::Offline(why)) => Err(BlobFail::Offline(why)),
        Err(error) => {
            tracing::warn!(error = %error, "Диск: хранилище не убрало содержимое");
            Err(BlobFail::Other)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn numbered_names_keep_the_extension_and_the_limit() {
        assert_eq!(numbered("фото.jpg", 2), "фото (2).jpg");
        assert_eq!(numbered("отчёт", 3), "отчёт (3)");
        assert_eq!(numbered("архив.tar.gz", 2), "архив.tar (2).gz");
        assert_eq!(numbered("фото.", 2), "фото. (2)");
        let long = format!("{}.txt", "я".repeat(254));
        let renamed = numbered(&long, 10);
        assert_eq!(renamed.chars().count(), MAX_NAME);
        assert!(renamed.ends_with(" (10).txt"));
        let long_ext = format!("a.{}", "я".repeat(250));
        let renamed = numbered(&long_ext, 2);
        assert_eq!(renamed.chars().count(), MAX_NAME);
        assert!(renamed.ends_with(" (2)"));
    }

    #[test]
    fn free_name_goes_past_hundred() {
        let mut taken: HashSet<String> = (1..=100)
            .map(|nth| {
                if nth == 1 {
                    "фото.jpg".to_owned()
                } else {
                    format!("фото ({nth}).jpg")
                }
            })
            .collect();
        assert_eq!(free_name("фото.jpg", &mut taken), "фото (101).jpg");
        assert_eq!(free_name("фото.jpg", &mut taken), "фото (102).jpg");
        assert_eq!(free_name("новое.jpg", &mut taken), "новое.jpg");
    }

    #[test]
    fn room_is_the_smaller_of_quota_and_storage_then_promised() {
        let mut drive = Drive::local(std::path::Path::new("/tmp/qubite-room-test"));
        drive.quota = 100;
        drive.reserve = 5;
        // Предел Диска меньше хранилища: остаётся 60, из них 10 обещано загрузкам.
        assert_eq!(room_of(&drive, 40, 10, 0, 1_000), 50);
        // Хранилище меньше предела: 30 свободно минус запас 5 — 25.
        assert_eq!(room_of(&drive, 0, 0, 0, 30), 25);
        // Обещанное больше остатка — ноль, а не минус.
        assert_eq!(room_of(&drive, 90, 50, 0, 1_000), 0);
        // Место на хранилище меньше запаса — ноль.
        assert_eq!(room_of(&drive, 0, 0, 0, 3), 0);
        // Огромное место на хранилище не переполняет счёт.
        assert_eq!(room_of(&drive, 10, 0, 0, u64::MAX), 90);
        // Принятые 5 из обещанных 10 уже учтены в свободном месте хранилища: вычитаем только 5.
        assert_eq!(room_of(&drive, 90, 10, 5, 1_000), 0);
        assert_eq!(room_of(&drive, 0, 10, 5, 15), 5);
    }
}
