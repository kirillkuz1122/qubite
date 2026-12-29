//! Инструменты агента для «Диска» (`drive.*`, 13.8):
//! поиск, просмотр, чтение текстовых файлов, создание папок, переименование,
//! перенос, избранное и уборка в корзину — всё с проверкой прав Policy Gate,
//! записью в ленту `/agent` и откатом в один клик.

use std::{future::Future, pin::Pin};

use qubite_policy::{ModuleId, Read};
use qubite_sync::{ObjectSnapshot, OpKind};
use serde::Deserialize;
use serde_json::{Value, json};
use sqlx::{PgConnection, PgPool};
use time::OffsetDateTime;
use uuid::Uuid;

use crate::{
    Error, Result, Who,
    timeline::{Action, Plan, Step, check_agent, execute_in, lock},
};

pub const MODULE: &str = "drive";
pub(crate) const TYPE: &str = "drive.item";
pub(crate) const FIELDS: &[&str] = &["kind", "parent_id", "starred"];

pub const SEARCH_TOOL: &str = "drive.search";
pub const GET_TOOL: &str = "drive.get";
pub const READ_TOOL: &str = "drive.read";
pub const CREATE_FOLDER_TOOL: &str = "drive.create_folder";
pub const RENAME_TOOL: &str = "drive.rename";
pub const MOVE_TOOL: &str = "drive.move";
pub const STAR_TOOL: &str = "drive.star";
pub const TRASH_TOOL: &str = "drive.trash";

const MAX_NAME: usize = 255;
const DEFAULT_READ_BYTES: usize = 16 * 1024;
const MAX_READ_BYTES: usize = 32 * 1024;
const MAX_DEPTH: usize = 64;

/// Чтение начала файла из хранилища «Диска» (диск или удалённый кладовщик).
pub trait BlobReader: Send + Sync {
    fn read_prefix<'a>(
        &'a self,
        sha256: [u8; 32],
        size: u64,
        max_bytes: usize,
    ) -> Pin<Box<dyn Future<Output = std::result::Result<Vec<u8>, String>> + Send + 'a>>;
}

pub fn is_read_tool(tool: &str) -> bool {
    matches!(tool, SEARCH_TOOL | GET_TOOL | READ_TOOL)
}

pub fn is_write_tool(tool: &str) -> bool {
    matches!(
        tool,
        CREATE_FOLDER_TOOL | RENAME_TOOL | MOVE_TOOL | STAR_TOOL | TRASH_TOOL
    )
}

fn name_of(value: &str) -> Result<String> {
    let name = value.trim();
    let bad = name.is_empty()
        || name.chars().count() > MAX_NAME
        || name == "."
        || name == ".."
        || name.contains(|c: char| c == '/' || c.is_control());
    if bad {
        return Err(Error::Invalid(
            "имя — от 1 до 255 знаков, без косой черты".into(),
        ));
    }
    Ok(name.to_owned())
}

fn escape_like(value: &str) -> String {
    let mut out = String::with_capacity(value.len());
    for ch in value.chars() {
        if matches!(ch, '\\' | '%' | '_') {
            out.push('\\');
        }
        out.push(ch);
    }
    out
}

fn rfc3339(at: OffsetDateTime) -> String {
    at.format(&time::format_description::well_known::Rfc3339)
        .unwrap_or_default()
}

fn is_text_readable(mime: &str, name: &str) -> bool {
    let mime = mime.trim().to_ascii_lowercase();
    if mime.starts_with("text/")
        || matches!(
            mime.as_str(),
            "application/json"
                | "application/xml"
                | "application/javascript"
                | "application/x-javascript"
                | "application/typescript"
                | "application/yaml"
                | "application/x-yaml"
                | "application/toml"
                | "application/sql"
                | "application/x-sh"
                | "image/svg+xml"
        )
    {
        return true;
    }
    let ext = name
        .rsplit_once('.')
        .map(|(_, ext)| ext.to_ascii_lowercase())
        .unwrap_or_default();
    matches!(
        ext.as_str(),
        "txt"
            | "md"
            | "markdown"
            | "json"
            | "jsonl"
            | "csv"
            | "tsv"
            | "xml"
            | "yaml"
            | "yml"
            | "toml"
            | "ini"
            | "conf"
            | "cfg"
            | "log"
            | "rs"
            | "ts"
            | "tsx"
            | "js"
            | "jsx"
            | "mjs"
            | "cjs"
            | "py"
            | "kt"
            | "kts"
            | "java"
            | "c"
            | "cc"
            | "cpp"
            | "h"
            | "hpp"
            | "go"
            | "sh"
            | "bash"
            | "zsh"
            | "sql"
            | "html"
            | "htm"
            | "css"
            | "scss"
            | "svg"
            | "tex"
    )
}

/// Блокировка дерева Диска — та же, что в `drive::items::hold_tree`.
async fn hold_tree(conn: &mut PgConnection, account: Uuid) -> Result<()> {
    sqlx::query("SELECT pg_advisory_xact_lock(hashtextextended('qubite.drive.tree:' || $1, 0))")
        .bind(account.to_string())
        .execute(conn)
        .await?;
    Ok(())
}

fn map_unique(error: sqlx::Error) -> Error {
    if let sqlx::Error::Database(ref db) = error
        && db.code().as_deref() == Some("23505")
    {
        return Error::Invalid("такое имя в этой папке уже есть".into());
    }
    Error::Db(error)
}

/// Снимок элемента `drive_items` для ленты и отката.
/// Всегда сначала берёт блокировку дерева (`qubite.drive.tree`), чтобы порядок
/// блокировок совпадал с `drive::items::move_all` и не возникал deadlock.
pub(crate) async fn snapshot(
    conn: &mut PgConnection,
    account: Uuid,
    id: Uuid,
) -> Result<Option<ObjectSnapshot>> {
    hold_tree(&mut *conn, account).await?;
    let row: Option<(String, String, Option<Uuid>, bool, bool)> = sqlx::query_as(
        "SELECT name, kind, parent_id, starred, trashed_at IS NOT NULL \
         FROM drive_items WHERE owner_id = $1 AND id = $2 FOR UPDATE",
    )
    .bind(account)
    .bind(id)
    .fetch_optional(&mut *conn)
    .await?;
    Ok(
        row.map(|(name, kind, parent_id, starred, trashed)| ObjectSnapshot {
            id,
            object_type: TYPE.into(),
            title: name,
            revision: 1,
            deleted: trashed,
            updated_at_ms: 0,
            fields: Some(json!({
                "kind": kind,
                "parent_id": parent_id,
                "starred": starred,
            })),
        }),
    )
}

pub(crate) fn step(target: ObjectSnapshot) -> Result<Step> {
    Ok(Step {
        object_id: target.id,
        kind: OpKind::Create {
            object_type: TYPE.into(),
            title: target.title.clone(),
            fields: Some(serde_json::to_value(target)?),
        },
    })
}

async fn check_parent_folder(
    conn: &mut PgConnection,
    account: Uuid,
    parent_id: Option<Uuid>,
    self_id: Uuid,
    is_folder: bool,
) -> Result<()> {
    let Some(pid) = parent_id else {
        return Ok(());
    };
    if pid == self_id {
        return Err(Error::Invalid("нельзя положить папку внутрь себя".into()));
    }
    let ok: Option<bool> = sqlx::query_scalar(
        "SELECT kind = 'folder' AND trashed_at IS NULL \
         FROM drive_items WHERE owner_id = $1 AND id = $2",
    )
    .bind(account)
    .bind(pid)
    .fetch_optional(&mut *conn)
    .await?;
    if ok != Some(true) {
        return Err(Error::NotFound);
    }
    if is_folder {
        let cycle: bool = sqlx::query_scalar(
            "WITH RECURSIVE up AS ( \
                 SELECT id, parent_id FROM drive_items WHERE owner_id = $1 AND id = $2 \
                 UNION ALL \
                 SELECT i.id, i.parent_id FROM drive_items i JOIN up u ON i.id = u.parent_id \
                 WHERE i.owner_id = $1 \
             ) SELECT EXISTS (SELECT 1 FROM up WHERE id = $3)",
        )
        .bind(account)
        .bind(pid)
        .bind(self_id)
        .fetch_one(&mut *conn)
        .await?;
        if cycle {
            return Err(Error::Invalid(
                "нельзя перенести папку внутрь её же подпапки".into(),
            ));
        }
    }
    Ok(())
}

async fn check_name_free(
    conn: &mut PgConnection,
    account: Uuid,
    parent_id: Option<Uuid>,
    name: &str,
    except_id: Option<Uuid>,
) -> Result<()> {
    let taken: bool = sqlx::query_scalar(
        "SELECT EXISTS ( \
             SELECT 1 FROM drive_items \
             WHERE owner_id = $1 AND parent_id IS NOT DISTINCT FROM $2 \
               AND name = $3 AND trashed_at IS NULL \
               AND ($4::uuid IS NULL OR id <> $4) \
         )",
    )
    .bind(account)
    .bind(parent_id)
    .bind(name)
    .bind(except_id)
    .fetch_one(conn)
    .await?;
    if taken {
        return Err(Error::Invalid("такое имя в этой папке уже есть".into()));
    }
    Ok(())
}

/// Применить целевой снимок элемента Диска (и при создании/правке, и при откате).
pub(crate) async fn apply(
    conn: &mut PgConnection,
    account: Uuid,
    target: &ObjectSnapshot,
    exists: bool,
) -> Result<()> {
    hold_tree(&mut *conn, account).await?;
    let name = name_of(&target.title)?;
    let fields = target.fields.as_ref().ok_or(Error::NotFound)?;
    let kind = fields["kind"].as_str().unwrap_or("folder");
    let parent_id: Option<Uuid> = match fields.get("parent_id") {
        None | Some(Value::Null) => None,
        Some(value) => Some(
            serde_json::from_value(value.clone())
                .map_err(|error| Error::Invalid(format!("неверный parent_id: {error}")))?,
        ),
    };
    let starred = fields["starred"].as_bool().unwrap_or(false);

    if !exists {
        if target.deleted {
            return Ok(());
        }
        if kind != "folder" {
            return Err(Error::Invalid("агент может создавать только папки".into()));
        }
        check_parent_folder(&mut *conn, account, parent_id, target.id, true).await?;
        check_name_free(&mut *conn, account, parent_id, &name, None).await?;
        sqlx::query(
            "INSERT INTO drive_items (id, owner_id, parent_id, kind, name, starred) \
             VALUES ($1, $2, $3, 'folder', $4, $5)",
        )
        .bind(target.id)
        .bind(account)
        .bind(parent_id)
        .bind(&name)
        .bind(starred)
        .execute(&mut *conn)
        .await
        .map_err(map_unique)?;
        return Ok(());
    }

    let was_trashed: bool = sqlx::query_scalar(
        "SELECT trashed_at IS NOT NULL FROM drive_items WHERE owner_id = $1 AND id = $2",
    )
    .bind(account)
    .bind(target.id)
    .fetch_one(&mut *conn)
    .await?;

    if target.deleted && !was_trashed {
        // Убираем в корзину элемент и всё живое под ним с тем же trashed_with.
        sqlx::query(
            "WITH RECURSIVE under AS ( \
                 SELECT id FROM drive_items \
                 WHERE owner_id = $1 AND id = $2 AND trashed_at IS NULL \
                 UNION ALL \
                 SELECT i.id FROM drive_items i JOIN under u ON i.parent_id = u.id \
                 WHERE i.owner_id = $1 AND i.trashed_at IS NULL \
             ) \
             UPDATE drive_items i \
             SET trashed_at = now(), trashed_with = $2, updated_at = now() \
             FROM under u WHERE i.id = u.id AND i.trashed_at IS NULL",
        )
        .bind(account)
        .bind(target.id)
        .execute(&mut *conn)
        .await?;
        return Ok(());
    }

    if !target.deleted && was_trashed {
        check_parent_folder(&mut *conn, account, parent_id, target.id, kind == "folder").await?;
        check_name_free(&mut *conn, account, parent_id, &name, Some(target.id)).await?;
        sqlx::query(
            "UPDATE drive_items \
             SET parent_id = $3, name = $4, starred = $5, \
                 trashed_at = NULL, trashed_with = NULL, updated_at = now() \
             WHERE owner_id = $1 AND id = $2",
        )
        .bind(account)
        .bind(target.id)
        .bind(parent_id)
        .bind(&name)
        .bind(starred)
        .execute(&mut *conn)
        .await
        .map_err(map_unique)?;
        sqlx::query(
            "UPDATE drive_items \
             SET trashed_at = NULL, trashed_with = NULL, updated_at = now() \
             WHERE owner_id = $1 AND trashed_with = $2 AND id <> $2",
        )
        .bind(account)
        .bind(target.id)
        .execute(&mut *conn)
        .await
        .map_err(map_unique)?;
        return Ok(());
    }

    if !target.deleted {
        check_parent_folder(&mut *conn, account, parent_id, target.id, kind == "folder").await?;
        check_name_free(&mut *conn, account, parent_id, &name, Some(target.id)).await?;
        sqlx::query(
            "UPDATE drive_items \
             SET parent_id = $3, name = $4, starred = $5, updated_at = now() \
             WHERE owner_id = $1 AND id = $2 AND trashed_at IS NULL",
        )
        .bind(account)
        .bind(target.id)
        .bind(parent_id)
        .bind(&name)
        .bind(starred)
        .execute(&mut *conn)
        .await
        .map_err(map_unique)?;
    }
    Ok(())
}

// ---------------------------------------------------------------- чтение

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct SearchArgs {
    #[serde(default)]
    query: String,
    parent_id: Option<Uuid>,
    kind: Option<String>,
    starred: Option<bool>,
    limit: Option<i64>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct ItemRef {
    item_id: Uuid,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct ReadArgs {
    item_id: Uuid,
    max_bytes: Option<usize>,
}

#[derive(sqlx::FromRow)]
struct ItemRow {
    id: Uuid,
    parent_id: Option<Uuid>,
    kind: String,
    name: String,
    size: i64,
    mime: String,
    starred: bool,
    modified_at: OffsetDateTime,
    created_at: OffsetDateTime,
}

#[derive(sqlx::FromRow)]
struct ReadRow {
    kind: String,
    name: String,
    size: i64,
    mime: String,
    sha256: Option<Vec<u8>>,
}

fn item_json(row: &ItemRow) -> Value {
    json!({
        "id": row.id,
        "parent_id": row.parent_id,
        "kind": row.kind,
        "name": row.name,
        "size": row.size,
        "mime": row.mime,
        "starred": row.starred,
        "modified_at": rfc3339(row.modified_at),
        "created_at": rfc3339(row.created_at),
    })
}

async fn breadcrumb(
    conn: &mut PgConnection,
    account: Uuid,
    mut cur: Option<Uuid>,
) -> Result<Vec<Value>> {
    let mut path = Vec::new();
    let mut seen = std::collections::HashSet::new();
    while let Some(id) = cur {
        if path.len() >= MAX_DEPTH || !seen.insert(id) {
            break;
        }
        let row: Option<(String, Option<Uuid>)> = sqlx::query_as(
            "SELECT name, parent_id FROM drive_items \
             WHERE owner_id = $1 AND id = $2 AND trashed_at IS NULL",
        )
        .bind(account)
        .bind(id)
        .fetch_optional(&mut *conn)
        .await?;
        let Some((name, parent_id)) = row else {
            break;
        };
        path.push(json!({ "id": id, "name": name }));
        cur = parent_id;
    }
    path.reverse();
    Ok(path)
}

/// Инструменты чтения Диска: `drive.search`, `drive.get`, `drive.read`.
pub async fn read(
    conn: &mut PgConnection,
    who: &Who,
    tool: &str,
    arguments: Value,
    blobs: Option<&dyn BlobReader>,
) -> Result<Value> {
    check_agent(&mut *conn, who).await?;
    let subject = who.subject();
    let module = ModuleId::new(MODULE).map_err(|error| Error::Invalid(error.to_string()))?;
    qubite_policy::decide_in::<Read>(&mut *conn, &subject, &module).await?;
    let account = who.account();

    match tool {
        SEARCH_TOOL => {
            let SearchArgs {
                query,
                parent_id,
                kind,
                starred,
                limit,
            } = serde_json::from_value(arguments)
                .map_err(|error| Error::Invalid(format!("{tool}: {error}")))?;
            if let Some(ref k) = kind
                && k != "folder"
                && k != "file"
            {
                return Err(Error::Invalid("kind должен быть folder или file".into()));
            }
            let limit = limit.unwrap_or(40).clamp(1, 100);
            let q = query.trim();
            let pattern = if q.is_empty() {
                None
            } else {
                Some(format!("%{}%", escape_like(q)))
            };
            let rows: Vec<ItemRow> = sqlx::query_as(
                "SELECT id, parent_id, kind, name, size, mime, starred, modified_at, created_at \
                 FROM drive_items \
                 WHERE owner_id = $1 AND trashed_at IS NULL \
                   AND ($2::text IS NULL OR name ILIKE $2 ESCAPE '\\') \
                   AND ($3::uuid IS NULL OR parent_id = $3) \
                   AND ($4::text IS NULL OR kind = $4) \
                   AND ($5::bool IS NULL OR starred = $5) \
                 ORDER BY (kind = 'folder') DESC, updated_at DESC, id \
                 LIMIT $6",
            )
            .bind(account)
            .bind(&pattern)
            .bind(parent_id)
            .bind(&kind)
            .bind(starred)
            .bind(limit)
            .fetch_all(&mut *conn)
            .await?;
            Ok(Value::Array(rows.iter().map(item_json).collect()))
        }
        GET_TOOL => {
            let ItemRef { item_id } = serde_json::from_value(arguments)
                .map_err(|error| Error::Invalid(format!("{tool}: {error}")))?;
            let row: ItemRow = sqlx::query_as(
                "SELECT id, parent_id, kind, name, size, mime, starred, modified_at, created_at \
                 FROM drive_items \
                 WHERE owner_id = $1 AND id = $2 AND trashed_at IS NULL",
            )
            .bind(account)
            .bind(item_id)
            .fetch_optional(&mut *conn)
            .await?
            .ok_or(Error::NotFound)?;
            let path = breadcrumb(&mut *conn, account, row.parent_id).await?;
            let mut out = item_json(&row);
            out["path"] = Value::Array(path);
            if row.kind == "folder" {
                let total: i64 = sqlx::query_scalar(
                    "SELECT count(*) FROM drive_items \
                     WHERE owner_id = $1 AND parent_id = $2 AND trashed_at IS NULL",
                )
                .bind(account)
                .bind(row.id)
                .fetch_one(&mut *conn)
                .await?;
                let children: Vec<ItemRow> = sqlx::query_as(
                    "SELECT id, parent_id, kind, name, size, mime, starred, modified_at, created_at \
                     FROM drive_items \
                     WHERE owner_id = $1 AND parent_id = $2 AND trashed_at IS NULL \
                     ORDER BY (kind = 'folder') DESC, lower(name), id \
                     LIMIT 100",
                )
                .bind(account)
                .bind(row.id)
                .fetch_all(&mut *conn)
                .await?;
                out["total_children"] = json!(total);
                out["children"] = Value::Array(children.iter().map(item_json).collect());
            }
            Ok(out)
        }
        READ_TOOL => {
            let ReadArgs { item_id, max_bytes } = serde_json::from_value(arguments)
                .map_err(|error| Error::Invalid(format!("{tool}: {error}")))?;
            let row: Option<ReadRow> = sqlx::query_as(
                "SELECT kind, name, size, mime, sha256 \
                 FROM drive_items \
                 WHERE owner_id = $1 AND id = $2 AND trashed_at IS NULL",
            )
            .bind(account)
            .bind(item_id)
            .fetch_optional(&mut *conn)
            .await?;
            let Some(ReadRow {
                kind,
                name,
                size,
                mime,
                sha256: sha_bytes,
            }) = row
            else {
                return Err(Error::NotFound);
            };
            if kind != "file" {
                return Err(Error::Invalid(
                    "это папка, а не файл — открой её через drive.get".into(),
                ));
            }
            if !is_text_readable(&mime, &name) {
                return Err(Error::Invalid(
                    "файл не текстовый (можно читать .txt, .md, .json, .csv и код)".into(),
                ));
            }
            let Some(reader) = blobs else {
                return Err(Error::Invalid("хранилище Диска не подключено".into()));
            };
            let sha: [u8; 32] = sha_bytes
                .as_deref()
                .and_then(|bytes| bytes.try_into().ok())
                .ok_or_else(|| Error::Invalid("у файла нет контрольной суммы".into()))?;
            let cap = max_bytes
                .unwrap_or(DEFAULT_READ_BYTES)
                .clamp(256, MAX_READ_BYTES);
            let file_size = u64::try_from(size.max(0)).unwrap_or(0);
            let bytes = if file_size == 0 {
                Vec::new()
            } else {
                reader
                    .read_prefix(sha, file_size, cap)
                    .await
                    .map_err(|error| {
                        Error::Invalid(format!("не удалось прочитать файл: {error}"))
                    })?
            };
            let truncated = file_size > u64::try_from(bytes.len()).unwrap_or(u64::MAX);
            // Если срез оборвался посередине UTF-8 символа — аккуратно подрезаем хвост.
            let mut end = bytes.len();
            if truncated {
                while end > 0
                    && std::str::from_utf8(&bytes[..end]).is_err()
                    && bytes.len() - end < 4
                {
                    end -= 1;
                }
            }
            let text = String::from_utf8_lossy(&bytes[..end]).into_owned();
            Ok(json!({
                "id": item_id,
                "name": name,
                "mime": mime,
                "size": size,
                "truncated": truncated,
                "text": text,
            }))
        }
        other => Err(Error::Invalid(format!("нет инструмента чтения {other}"))),
    }
}

// ---------------------------------------------------------------- запись

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct CreateFolderArgs {
    name: String,
    parent_id: Option<Uuid>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct RenameArgs {
    item_id: Uuid,
    name: String,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct MoveArgs {
    item_id: Uuid,
    parent_id: Option<Uuid>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct StarArgs {
    item_id: Uuid,
    starred: bool,
}

/// Инструменты изменения Диска с записью в ленту `/agent` и откатом.
pub async fn write(
    pool: &PgPool,
    who: &Who,
    tool: &str,
    arguments: Value,
    reason: Option<&str>,
    batch: Option<Uuid>,
) -> Result<Action> {
    let mut tx = pool.begin().await?;
    lock(&mut tx, who.account()).await?;
    check_agent(&mut tx, who).await?;

    let account = who.account();
    let (summary, target) = match tool {
        CREATE_FOLDER_TOOL => {
            let CreateFolderArgs { name, parent_id } = serde_json::from_value(arguments)
                .map_err(|error| Error::Invalid(format!("{tool}: {error}")))?;
            let name = name_of(&name)?;
            let id = Uuid::now_v7();
            let snap = ObjectSnapshot {
                id,
                object_type: TYPE.into(),
                title: name.clone(),
                revision: 1,
                deleted: false,
                updated_at_ms: 0,
                fields: Some(json!({
                    "kind": "folder",
                    "parent_id": parent_id,
                    "starred": false,
                })),
            };
            (format!("Создал папку «{name}» на Диске"), snap)
        }
        RENAME_TOOL => {
            let RenameArgs { item_id, name } = serde_json::from_value(arguments)
                .map_err(|error| Error::Invalid(format!("{tool}: {error}")))?;
            let name = name_of(&name)?;
            let mut snap = snapshot(&mut tx, account, item_id)
                .await?
                .filter(|s| !s.deleted)
                .ok_or(Error::NotFound)?;
            let old = snap.title.clone();
            snap.title = name.clone();
            (format!("Переименовал «{old}» → «{name}» на Диске"), snap)
        }
        MOVE_TOOL => {
            let MoveArgs { item_id, parent_id } = serde_json::from_value(arguments)
                .map_err(|error| Error::Invalid(format!("{tool}: {error}")))?;
            let mut snap = snapshot(&mut tx, account, item_id)
                .await?
                .filter(|s| !s.deleted)
                .ok_or(Error::NotFound)?;
            let where_to = match parent_id {
                None => "в корень Диска".to_owned(),
                Some(pid) => {
                    let folder_name: Option<String> = sqlx::query_scalar(
                        "SELECT name FROM drive_items \
                         WHERE owner_id = $1 AND id = $2 AND kind = 'folder' AND trashed_at IS NULL",
                    )
                    .bind(account)
                    .bind(pid)
                    .fetch_optional(&mut *tx)
                    .await?;
                    let folder_name = folder_name.ok_or(Error::NotFound)?;
                    format!("в папку «{folder_name}»")
                }
            };
            snap.fields.as_mut().ok_or(Error::NotFound)?["parent_id"] = json!(parent_id);
            let title = snap.title.clone();
            (format!("Перенёс «{title}» {where_to}"), snap)
        }
        STAR_TOOL => {
            let StarArgs { item_id, starred } = serde_json::from_value(arguments)
                .map_err(|error| Error::Invalid(format!("{tool}: {error}")))?;
            let mut snap = snapshot(&mut tx, account, item_id)
                .await?
                .filter(|s| !s.deleted)
                .ok_or(Error::NotFound)?;
            snap.fields.as_mut().ok_or(Error::NotFound)?["starred"] = json!(starred);
            let title = snap.title.clone();
            let summary = if starred {
                format!("Добавил «{title}» в избранное Диска")
            } else {
                format!("Убрал «{title}» из избранного Диска")
            };
            (summary, snap)
        }
        TRASH_TOOL => {
            let ItemRef { item_id } = serde_json::from_value(arguments)
                .map_err(|error| Error::Invalid(format!("{tool}: {error}")))?;
            let mut snap = snapshot(&mut tx, account, item_id)
                .await?
                .filter(|s| !s.deleted)
                .ok_or(Error::NotFound)?;
            snap.deleted = true;
            let title = snap.title.clone();
            (format!("Убрал «{title}» в корзину Диска"), snap)
        }
        other => return Err(Error::Invalid(format!("нет инструмента записи {other}"))),
    };

    let plan = Plan {
        tool: tool.to_owned(),
        summary,
        reason: reason.map(str::to_owned),
        batch: batch.unwrap_or_else(Uuid::now_v7),
        reverts: None,
        corrects: None,
        steps: vec![step(target)?],
    };
    let action = execute_in(&mut tx, who, plan).await?;
    tx.commit().await?;
    Ok(action)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn text_readability_matches_expected_types() {
        assert!(is_text_readable("text/plain", "a.bin"));
        assert!(is_text_readable("application/json", "data"));
        assert!(is_text_readable("application/octet-stream", "notes.md"));
        assert!(is_text_readable("", "main.rs"));
        assert!(!is_text_readable("image/jpeg", "photo.jpg"));
        assert!(!is_text_readable("application/pdf", "book.pdf"));
        assert!(!is_text_readable("video/mp4", "clip.mp4"));
    }

    #[test]
    fn escape_like_escapes_wildcards() {
        assert_eq!(escape_like("a_b%c\\d"), r"a\_b\%c\\d");
    }
}
