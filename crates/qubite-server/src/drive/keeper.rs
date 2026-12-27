//! «Кладовщик»: папка с байтами ([`Disk`]) по HTTP. Сервер — `qubite storage-agent` на
//! хранилище, слушает только сам себя; до него основной сервер дотягивается через
//! SSH-туннель. Клиент — [`Client`]. Адреса и ответы: docs/engineering/DRIVE.md §3.

use std::{ops::Range, path::PathBuf, time::Duration};

use axum::body::Bytes;
use qubite_objects::Sha256;
use uuid::Uuid;

use super::{
    disk::Finished,
    store::{Opened, Place, Space, StoreError},
};

/// Версия договора. Сервер и кладовщик ставятся по отдельности: разошлись — кладовщик
/// отвечает 426, а сервер говорит «хранилище не отвечает».
pub const PROTOCOL: &str = "1";

type Result<T> = std::result::Result<T, StoreError>;

#[derive(clap::Args)]
pub struct KeeperArgs {
    /// Где слушать. Наружу не открывать: сюда ходят через SSH-туннель.
    #[arg(long, env = "QUBITE_STORAGE_BIND", default_value = "127.0.0.1:9290")]
    bind: std::net::SocketAddr,
    /// Папка «Диска» на хранилище.
    #[arg(long, env = "QUBITE_STORAGE_ROOT")]
    root: PathBuf,
    /// Общий секрет с основным сервером, не короче 32 знаков.
    #[arg(long, env = "QUBITE_STORAGE_SECRET", hide_env_values = true)]
    secret: String,
}

/// Работать, пока не остановят.
pub async fn serve(
    _args: KeeperArgs,
    _stop: impl Future<Output = ()> + Send + 'static,
) -> anyhow::Result<()> {
    anyhow::bail!("ещё не написано")
}

/// Кладовщик по адресу туннеля.
pub struct Client {
    _url: String,
}

fn soon() -> StoreError {
    StoreError::Offline("ещё не написано".into())
}

impl Client {
    pub fn new(url: &str, _secret: &str) -> anyhow::Result<Self> {
        Ok(Self {
            _url: url.to_owned(),
        })
    }

    pub async fn space(&self) -> Result<Space> {
        Err(soon())
    }

    pub async fn uploaded(&self, _id: Uuid) -> Result<u64> {
        Err(soon())
    }

    pub async fn append(&self, _id: Uuid, _offset: u64, _bytes: Bytes) -> Result<u64> {
        Err(soon())
    }

    pub async fn finish(&self, _id: Uuid, _size: u64) -> Result<Finished> {
        Err(soon())
    }

    pub async fn finish_as(&self, _id: Uuid, _size: u64, _place: Place) -> Result<()> {
        Err(soon())
    }

    pub async fn cancel(&self, _id: Uuid) -> Result<()> {
        Err(soon())
    }

    pub async fn put(&self, _place: Place, _bytes: Bytes) -> Result<()> {
        Err(soon())
    }

    pub async fn open(&self, _place: Place, _range: Option<Range<u64>>) -> Result<Opened> {
        Err(soon())
    }

    pub async fn remove(&self, _sha: Sha256, _older: Duration) -> Result<bool> {
        Err(soon())
    }

    pub async fn check(&self, _sha: Sha256) -> Result<bool> {
        Err(soon())
    }

    pub async fn list(&self, _first: u8) -> Result<Vec<(Sha256, u64)>> {
        Err(soon())
    }
}
