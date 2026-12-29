//! Действия агента с тетрадями «Рисования» (`ink.notebook`):
//! переименование, раскладка по папкам и уборка пустышек в корзину.
//!
//! Идёт через общий движок синхронизации и ленту агента ([`crate::timeline`]),
//! поэтому каждое автоматическое действие видно в «Что сделал агент» с причиной
//! и откатывается одной кнопкой.

use qubite_objects::Object;
use qubite_sync::OpKind;
use qubite_sync_server::{BoxFuture, FieldsError, TypeFields};
use serde::Deserialize;
use serde_json::{Map, Value, json};
use sqlx::{PgConnection, PgPool};
use uuid::Uuid;

use crate::{
    Result, Who,
    timeline::{Action, Plan, Step, execute_in, lock},
};

/// Тип объекта тетради — совпадает с `ink::NOTEBOOK`.
pub const NOTEBOOK_TYPE: &str = "ink.notebook";
pub const MODULE: &str = "ink";

/// Поля тетради, которые меняет и откатывает агент.
pub const FIELDS: &[&str] = &["folder", "trashed"];

pub const RENAME_TOOL: &str = "ink.tidy_title";
pub const FOLDER_TOOL: &str = "ink.tidy_folder";
pub const TRASH_TOOL: &str = "ink.tidy_trash";

fn bad(message: impl Into<String>) -> FieldsError {
    FieldsError::Invalid(message.into())
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct PatchFields {
    folder: Option<String>,
    trashed: Option<bool>,
}

/// Обработчик полей `ink.notebook` для ленты и отката агента.
pub struct InkFieldsHandler;

impl TypeFields for InkFieldsHandler {
    fn object_type(&self) -> &'static str {
        NOTEBOOK_TYPE
    }

    fn create<'a>(
        &'a self,
        _conn: &'a mut PgConnection,
        _object: &'a Object,
        _fields: Option<&'a Value>,
    ) -> BoxFuture<'a, std::result::Result<(), FieldsError>> {
        Box::pin(async move { Err(bad("агент не создаёт тетради")) })
    }

    fn patch<'a>(
        &'a self,
        conn: &'a mut PgConnection,
        object: &'a Object,
        fields: &'a Value,
    ) -> BoxFuture<'a, std::result::Result<Vec<String>, FieldsError>> {
        Box::pin(async move {
            let patch: PatchFields = serde_json::from_value(fields.clone())
                .map_err(|error| bad(format!("поля тетради: {error}")))?;
            let folder = patch
                .folder
                .map(|value| {
                    let clean = value
                        .replace('\0', "")
                        .split_whitespace()
                        .collect::<Vec<_>>()
                        .join(" ");
                    if clean.chars().count() > 200 {
                        return Err(bad("папка — до 200 знаков"));
                    }
                    Ok(clean)
                })
                .transpose()?;
            let mut changed = Vec::new();
            if let Some(folder) = folder {
                sqlx::query("UPDATE ink_notebooks SET folder = $2 WHERE object_id = $1")
                    .bind(object.id)
                    .bind(&folder)
                    .execute(&mut *conn)
                    .await?;
                changed.push("folder".to_owned());
            }
            if let Some(trashed) = patch.trashed {
                sqlx::query(
                    "UPDATE ink_notebooks \
                     SET trashed_at = CASE WHEN $2 THEN coalesce(trashed_at, now()) ELSE NULL END \
                     WHERE object_id = $1",
                )
                .bind(object.id)
                .bind(trashed)
                .execute(&mut *conn)
                .await?;
                changed.push("trashed".to_owned());
            }
            Ok(changed)
        })
    }

    fn read<'a>(
        &'a self,
        conn: &'a mut PgConnection,
        object_id: Uuid,
    ) -> BoxFuture<'a, std::result::Result<Option<Value>, FieldsError>> {
        Box::pin(async move {
            let row: Option<(String, bool)> = sqlx::query_as(
                "SELECT folder, trashed_at IS NOT NULL FROM ink_notebooks WHERE object_id = $1",
            )
            .bind(object_id)
            .fetch_optional(&mut *conn)
            .await?;
            Ok(row.map(|(folder, trashed)| json!({ "folder": folder, "trashed": trashed })))
        })
    }
}

/// Что именно делает один шаг разбора тетради.
#[derive(Debug, Clone)]
pub enum TidyOp {
    Title(String),
    Folder(String),
    Trash,
}

/// Выполнить шаг разбора тетради и записать его в ленту «Что сделал агент».
pub async fn apply_step_in(
    conn: &mut PgConnection,
    who: &Who,
    batch: Uuid,
    notebook_id: Uuid,
    op: TidyOp,
    summary: String,
    reason: String,
) -> Result<Action> {
    let (tool, kind) = match op {
        TidyOp::Title(title) => (RENAME_TOOL, OpKind::SetTitle { title }),
        TidyOp::Folder(folder) => {
            let mut fields = Map::new();
            fields.insert("folder".into(), Value::String(folder));
            (
                FOLDER_TOOL,
                OpKind::Patch {
                    fields: Value::Object(fields),
                },
            )
        }
        TidyOp::Trash => {
            let mut fields = Map::new();
            fields.insert("trashed".into(), Value::Bool(true));
            (
                TRASH_TOOL,
                OpKind::Patch {
                    fields: Value::Object(fields),
                },
            )
        }
    };
    let plan = Plan {
        tool: tool.to_owned(),
        summary,
        reason: Some(reason),
        batch,
        reverts: None,
        corrects: None,
        steps: vec![Step {
            object_id: notebook_id,
            kind,
        }],
    };
    execute_in(conn, who, plan).await
}

/// Удобная обёртка с блокировкой ленты для отдельного шага.
pub async fn apply_step(
    pool: &PgPool,
    who: &Who,
    batch: Uuid,
    notebook_id: Uuid,
    op: TidyOp,
    summary: String,
    reason: String,
) -> Result<Action> {
    let mut tx = pool.begin().await?;
    lock(&mut tx, who.account()).await?;
    let action = apply_step_in(&mut tx, who, batch, notebook_id, op, summary, reason).await?;
    tx.commit().await?;
    Ok(action)
}
