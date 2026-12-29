//! Откуда сервер берёт байты «Диска»: своя папка ([`Disk`]) или кладовщик на
//! сервере-хранилище ([`Client`]). Остальной код разницы не видит.

use std::{fmt, io, ops::Range, path::PathBuf, time::Duration};

use axum::body::{Body, Bytes};
use qubite_objects::Sha256;
use serde::{Deserialize, Serialize};
use uuid::Uuid;

use super::{
    disk::{Disk, Finished},
    keeper::Client,
};

/// Что из файла нужно.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum Part {
    /// Сам файл.
    Whole,
    /// Картинка до 512 px, WebP.
    Small,
    /// Картинка до 2560 px, WebP: для того, что браузер сам не покажет.
    Large,
    /// Видео до 720p, MP4 (H.264 и AAC).
    Light,
}

impl Part {
    pub const ALL: [Self; 4] = [Self::Whole, Self::Small, Self::Large, Self::Light];

    /// Имя в адресах кладовщика.
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Whole => "whole",
            Self::Small => "small",
            Self::Large => "large",
            Self::Light => "light",
        }
    }

    pub fn of(value: &str) -> Option<Self> {
        Self::ALL.into_iter().find(|part| part.as_str() == value)
    }
}

/// Файл в хранилище.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct Place {
    pub sha256: Sha256,
    pub part: Part,
}

impl Place {
    pub fn whole(sha256: Sha256) -> Self {
        Self {
            sha256,
            part: Part::Whole,
        }
    }
}

/// Место на диске хранилища, байты.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub struct Space {
    pub total: u64,
    pub free: u64,
}

/// Открытый файл: `range` из `size` байт.
pub struct Opened {
    /// Размер всего файла.
    pub size: u64,
    /// Что внутри `body`; конец не входит.
    pub range: Range<u64>,
    pub body: Body,
}

#[derive(Debug)]
pub enum StoreError {
    /// Хранилище не отвечает; файлы при этом целы.
    Offline(String),
    /// Такого файла нет.
    Missing,
    /// Кусок не с того места или пришло не всё: столько байт уже лежит.
    Gap(u64),
    /// Такого куска в файле нет; столько в нём байт.
    Range(u64),
    /// Кончилось место.
    Full,
    /// Всё остальное.
    Broken(String),
}

impl fmt::Display for StoreError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Offline(why) => write!(f, "хранилище не отвечает: {why}"),
            Self::Missing => write!(f, "файла нет в хранилище"),
            Self::Gap(size) => write!(f, "в загрузке {size} байт"),
            Self::Range(size) => write!(f, "в файле {size} байт"),
            Self::Full => write!(f, "кончилось место"),
            Self::Broken(why) => write!(f, "{why}"),
        }
    }
}

impl std::error::Error for StoreError {}

impl From<io::Error> for StoreError {
    fn from(error: io::Error) -> Self {
        match error.kind() {
            io::ErrorKind::StorageFull | io::ErrorKind::QuotaExceeded => Self::Full,
            _ => Self::Broken(error.to_string()),
        }
    }
}

type Result<T> = std::result::Result<T, StoreError>;

pub enum Store {
    Disk(Disk),
    Keeper(Client),
}

impl Store {
    pub fn local(root: PathBuf) -> Self {
        Self::Disk(Disk::new(root))
    }

    pub fn keeper(url: &str, secret: &str) -> anyhow::Result<Self> {
        Ok(Self::Keeper(Client::new(url, secret)?))
    }

    /// Сколько места на диске хранилища. Заодно — отвечает ли оно.
    pub async fn space(&self) -> Result<Space> {
        match self {
            Self::Disk(disk) => disk.space().await,
            Self::Keeper(keeper) => keeper.space().await,
        }
    }

    /// Сколько байт загрузки уже лежит; незнакомая — 0.
    pub async fn uploaded(&self, id: Uuid) -> Result<u64> {
        match self {
            Self::Disk(disk) => disk.uploaded(id).await,
            Self::Keeper(keeper) => keeper.uploaded(id).await,
        }
    }

    /// Дописать кусок с места `offset`, вернуть новый размер ([`Disk::append`]).
    pub async fn append(&self, id: Uuid, offset: u64, bytes: Bytes) -> Result<u64> {
        match self {
            Self::Disk(disk) => disk.append(id, offset, &bytes).await,
            Self::Keeper(keeper) => keeper.append(id, offset, bytes).await,
        }
    }

    /// Посчитать хеш и положить файл на место ([`Disk::finish`]). Большой — минутами.
    pub async fn finish(&self, id: Uuid, size: u64) -> Result<Finished> {
        match self {
            Self::Disk(disk) => disk.finish(id, size).await,
            Self::Keeper(keeper) => keeper.finish(id, size).await,
        }
    }

    /// Загруженное — производный файл ([`Disk::finish_as`]).
    pub async fn finish_as(&self, id: Uuid, size: u64, place: Place) -> Result<()> {
        match self {
            Self::Disk(disk) => disk.finish_as(id, size, place).await,
            Self::Keeper(keeper) => keeper.finish_as(id, size, place).await,
        }
    }

    /// Бросить загрузку.
    pub async fn cancel(&self, id: Uuid) -> Result<()> {
        match self {
            Self::Disk(disk) => disk.cancel(id).await,
            Self::Keeper(keeper) => keeper.cancel(id).await,
        }
    }

    /// Положить маленький производный файл целиком.
    pub async fn put(&self, place: Place, bytes: Bytes) -> Result<()> {
        match self {
            Self::Disk(disk) => disk.put(place, &bytes).await,
            Self::Keeper(keeper) => keeper.put(place, bytes).await,
        }
    }

    /// Открыть файл целиком или кусок (конец не входит).
    pub async fn open(&self, place: Place, range: Option<Range<u64>>) -> Result<Opened> {
        match self {
            Self::Disk(disk) => disk.open(place, range).await,
            Self::Keeper(keeper) => keeper.open(place, range).await,
        }
    }

    /// Прочитать файл в память; больше `max` — ошибка.
    pub async fn read(&self, place: Place, max: usize) -> Result<Bytes> {
        let opened = self.open(place, None).await?;
        axum::body::to_bytes(opened.body, max)
            .await
            .map_err(|error| StoreError::Broken(error.to_string()))
    }

    /// Убрать содержимое и всё, что из него сделано; моложе `older` — оставить и ответить
    /// `false` ([`Disk::remove`]).
    pub async fn remove(&self, sha: Sha256, older: Duration) -> Result<bool> {
        match self {
            Self::Disk(disk) => disk.remove(sha, older).await,
            Self::Keeper(keeper) => keeper.remove(sha, older).await,
        }
    }

    /// Перечитать файл и сверить с его именем.
    pub async fn check(&self, sha: Sha256) -> Result<bool> {
        match self {
            Self::Disk(disk) => disk.check(sha).await,
            Self::Keeper(keeper) => keeper.check(sha).await,
        }
    }

    /// Что лежит с хешами на этот первый байт: (хеш, размер).
    pub async fn list(&self, first: u8) -> Result<Vec<(Sha256, u64)>> {
        match self {
            Self::Disk(disk) => disk.list(first).await,
            Self::Keeper(keeper) => keeper.list(first).await,
        }
    }
}
