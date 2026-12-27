//! «Диск» (DRIVE-001): файлы и папки на своём хранилище, ссылки на них и превью.
//!
//! Имена, папки, права и ссылки — в базе основного сервера, сами байты — на сервере-хранилище.
//! Как это устроено целиком: docs/engineering/DRIVE.md.
//!
//! [`disk`] — папка с байтами; [`keeper`] — «кладовщик»: та же папка по HTTP на хранилище;
//! [`store`] — откуда берёт байты сервер: своя папка или кладовщик; [`items`] — файлы, папки,
//! корзина и место; [`uploads`] — загрузка кусками с продолжением; [`content`] — отдача файла и
//! картинок; [`archive`] — несколько файлов одним ZIP; [`links`] — ссылки и гость; [`media`] —
//! превью, даты съёмки и лёгкие копии видео.

// Убрать, когда всё написано: пока часть помощников ждёт своих мест.
#![allow(dead_code)]

pub mod archive;
pub mod content;
pub mod disk;
pub mod items;
pub mod keeper;
pub mod links;
pub mod media;
pub mod store;
pub mod uploads;

use std::path::{Path, PathBuf};

use axum::http::StatusCode;
use serde::Serialize;
use sqlx::{PgConnection, Postgres, pool::PoolConnection};
use time::OffsetDateTime;
use tokio::sync::Semaphore;
use utoipa::ToSchema;
use uuid::Uuid;

use crate::{
    AppState,
    auth::{ApiError, ApiErrorBody},
};
use store::{Store, StoreError};

pub const MODULE: &str = "drive";
/// Сколько дней корзина ждёт.
pub const TRASH_DAYS: i32 = 30;
/// Столько незаконченная загрузка ждёт продолжения.
pub const UPLOAD_DAYS: i32 = 14;
/// Самый большой кусок загрузки; сайт и телефон сами берут меньше, если сеть слабая.
pub const MAX_CHUNK: usize = 16 * 1024 * 1024;
/// Кусков сразу: столько памяти сервер держит под загрузки.
const CHUNKS_AT_ONCE: usize = 4;
const MAX_NAME: usize = 255;
const GIB: i64 = 1024 * 1024 * 1024;

/// «Диск» на этом сервере.
pub struct Drive {
    pub store: Store,
    /// Сколько всего могут занять файлы.
    pub quota: i64,
    /// Сколько на хранилище всегда остаётся другим: копиям, Gitea, архиву.
    pub reserve: i64,
    pub chunks: Semaphore,
    /// Маленькие картинки, которые недавно смотрели: чтобы не ходить за ними на хранилище.
    pub cache: PathBuf,
}

impl Drive {
    /// Файлы — в папке на этом же компьютере: разработка и тесты.
    pub fn local(root: &Path) -> Self {
        Self {
            store: Store::local(root.join("files")),
            quota: 650 * GIB,
            reserve: 0,
            chunks: Semaphore::new(CHUNKS_AT_ONCE),
            cache: root.join("cache"),
        }
    }
}

#[derive(clap::Args, Clone)]
pub struct DriveArgs {
    /// Адрес кладовщика на сервере-хранилище. Пусто — файлы лежат в `QUBITE_DATA_DIR/drive`.
    #[arg(long, env = "QUBITE_DRIVE_STORAGE_URL", default_value = "")]
    drive_storage_url: String,
    /// Общий секрет с кладовщиком (тот же, что у `qubite storage-agent`).
    #[arg(
        long,
        env = "QUBITE_DRIVE_STORAGE_SECRET",
        default_value = "",
        hide_env_values = true
    )]
    drive_storage_secret: String,
    /// Сколько ГБ может занять «Диск».
    #[arg(long, env = "QUBITE_DRIVE_QUOTA_GB", default_value_t = 650)]
    drive_quota_gb: u32,
    /// Сколько ГБ на хранилище «Диск» никогда не занимает.
    #[arg(long, env = "QUBITE_DRIVE_RESERVE_GB", default_value_t = 150)]
    drive_reserve_gb: u32,
}

impl DriveArgs {
    pub fn drive(&self, data_dir: &Path) -> anyhow::Result<Drive> {
        let mut drive = Drive::local(&data_dir.join("drive"));
        drive.quota = i64::from(self.drive_quota_gb) * GIB;
        let url = self.drive_storage_url.trim();
        if !url.is_empty() {
            drive.reserve = i64::from(self.drive_reserve_gb) * GIB;
            drive.store = Store::keeper(url, &self.drive_storage_secret)?;
        }
        Ok(drive)
    }
}

/// Файл или папка.
#[derive(Debug, Clone, Serialize, ToSchema, sqlx::FromRow)]
pub struct DriveItem {
    pub id: Uuid,
    /// Папка, в которой лежит; нет — корень Диска. Гостю по ссылке — в пределах ссылки.
    pub parent_id: Option<Uuid>,
    /// `folder` или `file`.
    pub kind: String,
    pub name: String,
    /// Байтов; у папки — 0.
    pub size: i64,
    /// У папки пусто.
    pub mime: String,
    pub starred: bool,
    /// Дата самого файла, а не загрузки.
    #[serde(with = "time::serde::rfc3339")]
    pub modified_at: OffsetDateTime,
    #[serde(with = "time::serde::rfc3339")]
    pub created_at: OffsetDateTime,
    #[serde(with = "time::serde::rfc3339::option")]
    pub trashed_at: Option<OffsetDateTime>,
    /// Есть действующая ссылка. Гостю — всегда нет.
    pub shared: bool,
    /// Маленькая картинка: `ready` — есть, `wait` — готовится, `none` — не будет.
    pub preview: String,
    /// Есть большая картинка: показывать её, а не сам файл (HEIC, RAW, TIFF, PDF).
    pub large: bool,
    /// Лёгкая копия видео: `none` — не нужна, `wait` — готовится, `ready` — играть её.
    pub light: String,
    pub width: Option<i32>,
    pub height: Option<i32>,
    pub duration_ms: Option<i64>,
    /// Когда снято.
    #[serde(with = "time::serde::rfc3339::option")]
    pub taken_at: Option<OffsetDateTime>,
}

/// Столбцы [`DriveItem`] для запроса из [`FROM_ITEMS`].
const ITEM: &str = "i.id, i.parent_id, i.kind, i.name, i.size, i.mime, i.starred, i.modified_at, \
    i.created_at, i.trashed_at, \
    EXISTS (SELECT 1 FROM drive_links l WHERE l.item_id = i.id AND l.revoked_at IS NULL \
        AND (l.expires_at IS NULL OR l.expires_at > now())) AS shared, \
    CASE WHEN b.small THEN 'ready' WHEN b.look IN ('wait', 'work') THEN 'wait' ELSE 'none' END \
        AS preview, \
    coalesce(b.large, false) AS large, \
    CASE b.light WHEN 'done' THEN 'ready' WHEN 'wait' THEN 'wait' ELSE 'none' END AS light, \
    b.width, b.height, b.duration_ms, b.taken_at";
const FROM_ITEMS: &str = "drive_items i LEFT JOIN drive_blobs b ON b.sha256 = i.sha256";

fn invalid(message: &str) -> ApiError {
    ApiError::new(StatusCode::BAD_REQUEST, "invalid", message)
}

fn not_found() -> ApiError {
    ApiError::new(
        StatusCode::NOT_FOUND,
        "not_found",
        "Такого файла или папки нет",
    )
}

fn db_error(error: sqlx::Error) -> ApiError {
    tracing::error!(%error, "Диск: база недоступна");
    ApiError::internal()
}

/// Что сказать человеку, когда не вышло с хранилищем.
fn store_error(error: StoreError) -> ApiError {
    match error {
        StoreError::Missing => {
            tracing::error!("Диск: файла нет в хранилище");
            ApiError::new(
                StatusCode::NOT_FOUND,
                "lost",
                "Файл есть в списке, но не нашёлся в хранилище",
            )
        }
        StoreError::Full => no_space(),
        StoreError::Offline(why) => {
            tracing::warn!(why, "Диск: хранилище не отвечает");
            ApiError::new(
                StatusCode::SERVICE_UNAVAILABLE,
                "storage_offline",
                "Хранилище не отвечает. Файлы целы, попробуйте чуть позже",
            )
        }
        other => {
            tracing::error!(error = %other, "Диск: ошибка хранилища");
            ApiError::internal()
        }
    }
}

fn no_space() -> ApiError {
    ApiError::new(
        StatusCode::INSUFFICIENT_STORAGE,
        "no_space",
        "На Диске не хватает места",
    )
}

fn soon() -> ApiError {
    ApiError::new(StatusCode::NOT_IMPLEMENTED, "soon", "Скоро будет")
}

async fn connection(state: &AppState) -> Result<PoolConnection<Postgres>, ApiError> {
    state.db.pool().acquire().await.map_err(db_error)
}

/// Свой файл или папка, живые или в корзине; чужое и незнакомое — 404.
async fn own(conn: &mut PgConnection, account: Uuid, id: Uuid) -> Result<DriveItem, ApiError> {
    sqlx::query_as(sqlx::AssertSqlSafe(format!(
        "SELECT {ITEM} FROM {FROM_ITEMS} WHERE i.id = $1 AND i.owner_id = $2"
    )))
    .bind(id)
    .bind(account)
    .fetch_optional(&mut *conn)
    .await
    .map_err(db_error)?
    .ok_or_else(not_found)
}

/// Имя файла или папки: без пробелов по краям, косой черты и управляющих знаков.
fn name_of(value: &str) -> Result<String, ApiError> {
    let name = value.trim();
    let bad = name.is_empty()
        || name.chars().count() > MAX_NAME
        || name == "."
        || name == ".."
        || name.contains(|c: char| c == '/' || c.is_control());
    if bad {
        return Err(invalid("Имя — от 1 до 255 знаков, без косой черты"));
    }
    Ok(name.to_owned())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn names_stay_inside_the_folder() {
        assert_eq!(name_of("  Отчёт 1.pdf ").unwrap(), "Отчёт 1.pdf");
        for bad in ["", "  ", ".", "..", "а/б", "а\nб", &"я".repeat(256)] {
            assert!(name_of(bad).is_err(), "{bad:?}");
        }
    }
}
