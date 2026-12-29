//! Папка с байтами «Диска». Ею пользуется сам сервер, когда хранилище — он же (разработка,
//! тесты), и кладовщик ([`super::keeper`]) на сервере-хранилище.
//!
//! ```text
//! uploads/<id>.part      что уже пришло
//! uploads/<id>.done      чем кончилось: ответ на потерянный запрос можно повторить
//! blobs/ab/cd/<sha256>   сами файлы, имя — хеш содержимого
//! derived/ab/cd/<sha256>.small.webp | .large.webp | .light.mp4
//! ```
//!
//! Файл появляется на своём месте целиком (переименованием) и больше не меняется.

use std::{
    collections::HashMap,
    io::{self, SeekFrom},
    ops::Range,
    path::{Path, PathBuf},
    sync::{Arc, Mutex, PoisonError},
    time::{Duration, SystemTime},
};

use axum::body::Body;
use qubite_objects::Sha256;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256 as Hasher};
use tokio::{
    fs,
    io::{AsyncReadExt, AsyncSeekExt, AsyncWriteExt},
};
use uuid::Uuid;

use super::store::{Opened, Part, Place, Space, StoreError};

/// Столько первых байт отдаёт [`Disk::finish`]: по ним видно, что это за файл.
const HEAD: usize = 512;
/// Кусок чтения с диска.
const READ: usize = 256 * 1024;
/// Забытые куски и ответы убираются через столько.
const STALE_PART: Duration = Duration::from_secs(30 * 24 * 60 * 60);
const STALE_DONE: Duration = Duration::from_secs(3 * 24 * 60 * 60);

type Result<T> = std::result::Result<T, StoreError>;

/// Принятый файл.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct Finished {
    /// Хеш содержимого, hex.
    pub sha256: String,
    pub size: u64,
    /// Первые байты, hex.
    pub head: String,
}

impl Finished {
    pub fn sha(&self) -> Result<Sha256> {
        Sha256::from_hex(&self.sha256).map_err(|error| StoreError::Broken(error.to_string()))
    }

    pub fn head(&self) -> Vec<u8> {
        hex::decode(&self.head).unwrap_or_default()
    }
}

/// Загрузка в памяти: куски одной загрузки идут по очереди, а хеш считается по дороге,
/// чтобы в конце не перечитывать файл.
#[derive(Default)]
struct Running {
    /// Докуда посчитан хеш; `None` — после перезапуска или повтора, в конце перечитаем.
    hash: Option<(u64, Hasher)>,
}

pub struct Disk {
    root: PathBuf,
    running: Mutex<HashMap<Uuid, Arc<tokio::sync::Mutex<Running>>>>,
    /// Общий замок по хешу: не даёт уборке удалить файл, который одновременно завершает загрузка.
    blobs: Mutex<HashMap<[u8; 32], Arc<tokio::sync::Mutex<()>>>>,
}

impl Disk {
    pub fn new(root: impl Into<PathBuf>) -> Self {
        Self {
            root: root.into(),
            running: Mutex::default(),
            blobs: Mutex::default(),
        }
    }

    fn part(&self, id: Uuid) -> PathBuf {
        self.root.join("uploads").join(format!("{id}.part"))
    }

    fn done(&self, id: Uuid) -> PathBuf {
        self.root.join("uploads").join(format!("{id}.done"))
    }

    fn path(&self, place: Place) -> PathBuf {
        let hex = place.sha256.to_hex();
        let (dir, end) = match place.part {
            Part::Whole => ("blobs", ""),
            Part::Small => ("derived", ".small.webp"),
            Part::Large => ("derived", ".large.webp"),
            Part::Light => ("derived", ".light.mp4"),
        };
        self.root
            .join(dir)
            .join(&hex[0..2])
            .join(&hex[2..4])
            .join(format!("{hex}{end}"))
    }

    fn slot(&self, id: Uuid) -> Arc<tokio::sync::Mutex<Running>> {
        let mut running = self.running.lock().unwrap_or_else(PoisonError::into_inner);
        running.entry(id).or_default().clone()
    }

    fn forget(&self, id: Uuid) {
        let mut running = self.running.lock().unwrap_or_else(PoisonError::into_inner);
        running.remove(&id);
    }

    fn blob_slot(&self, sha: Sha256) -> Arc<tokio::sync::Mutex<()>> {
        let mut blobs = self.blobs.lock().unwrap_or_else(PoisonError::into_inner);
        blobs.entry(sha.0).or_default().clone()
    }

    fn forget_blob(&self, sha: Sha256) {
        let mut blobs = self.blobs.lock().unwrap_or_else(PoisonError::into_inner);
        if blobs
            .get(&sha.0)
            .is_some_and(|lock| Arc::strong_count(lock) == 1)
        {
            blobs.remove(&sha.0);
        }
    }

    /// Сколько места на диске и сколько свободно.
    pub async fn space(&self) -> Result<Space> {
        fs::create_dir_all(&self.root).await?;
        let stat = rustix::fs::statvfs(&self.root).map_err(io::Error::from)?;
        Ok(Space {
            total: stat.f_blocks * stat.f_frsize,
            free: stat.f_bavail * stat.f_frsize,
        })
    }

    /// Сколько байт загрузки уже лежит; незнакомая — 0.
    pub async fn uploaded(&self, id: Uuid) -> Result<u64> {
        size_of(&self.part(id)).await
    }

    /// Дописать кусок с места `offset` и вернуть новый размер. Повторить тот же кусок можно
    /// сколько угодно раз: хвост после `offset` пишется заново. Дырку не оставит: если пришло
    /// меньше, чем `offset`, — [`StoreError::Gap`] с настоящим размером.
    pub async fn append(&self, id: Uuid, offset: u64, bytes: &[u8]) -> Result<u64> {
        let slot = self.slot(id);
        let mut run = slot.lock().await;
        let path = self.part(id);
        if let Some(dir) = path.parent() {
            fs::create_dir_all(dir).await?;
        }
        let mut file = fs::OpenOptions::new()
            .create(true)
            .truncate(false)
            .write(true)
            .open(&path)
            .await?;
        let size = file.metadata().await?.len();
        if offset > size {
            return Err(StoreError::Gap(size));
        }
        // Пока кусок пишется, посчитанному хешу верить нельзя: запись может оборваться.
        let hash = match run.hash.take() {
            Some((at, hash)) if at == offset => Some(hash),
            _ if offset == 0 => Some(Hasher::new()),
            _ => None,
        };
        file.set_len(offset).await?;
        file.seek(SeekFrom::Start(offset)).await?;
        file.write_all(bytes).await?;
        file.flush().await?;
        let end = offset + bytes.len() as u64;
        run.hash = hash.map(|hash| (end, hash.chain_update(bytes)));
        Ok(end)
    }

    /// Все байты пришли: посчитать хеш и положить файл на место. Если такой уже есть, второго
    /// не будет. Потерянный ответ можно спросить ещё раз. Большой файл читается минутами.
    pub async fn finish(&self, id: Uuid, size: u64) -> Result<Finished> {
        let slot = self.slot(id);
        let mut run = slot.lock().await;
        if let Ok(text) = fs::read(self.done(id)).await
            && let Ok(done) = serde_json::from_slice::<Finished>(&text)
            && fs::try_exists(self.path(Place::whole(done.sha()?))).await?
        {
            return Ok(done);
        }
        let part = self.part(id);
        let have = size_of(&part).await?;
        if have != size {
            return Err(StoreError::Gap(have));
        }
        if size == 0 {
            // Пустой файл кусками не присылают.
            self.append_empty(&part).await?;
        }
        let sha = match run.hash.take() {
            Some((at, hash)) if at == size => Sha256(hash.finalize().into()),
            _ => hash_of(&part).await?,
        };
        let mut head = Vec::with_capacity(HEAD);
        let file = fs::File::open(&part).await?;
        file.sync_all().await?;
        file.take(HEAD as u64).read_to_end(&mut head).await?;
        let done = Finished {
            sha256: sha.to_hex(),
            size,
            head: hex::encode(head),
        };
        // Сначала ответ, потом перенос: оборвись всё между ними, `.part` ещё цел и повтор
        // дойдёт до конца.
        fs::write(
            self.done(id),
            serde_json::to_vec(&done).map_err(io::Error::from)?,
        )
        .await?;
        let place = self.path(Place::whole(sha));
        let blob = self.blob_slot(sha);
        let guard = blob.lock().await;
        if fs::try_exists(&place).await? {
            // Свежая дата не даст ночной уборке удалить содержимое, которое снова понадобилось.
            touch(place).await?;
            fs::remove_file(&part).await?;
        } else {
            settle(&part, &place).await?;
        }
        drop(guard);
        drop(blob);
        self.forget_blob(sha);
        drop(run);
        self.forget(id);
        Ok(done)
    }

    async fn append_empty(&self, part: &Path) -> Result<()> {
        if let Some(dir) = part.parent() {
            fs::create_dir_all(dir).await?;
        }
        fs::write(part, b"").await?;
        Ok(())
    }

    /// То же для производного файла (лёгкая копия видео): хеш не нужен, место известно.
    pub async fn finish_as(&self, id: Uuid, size: u64, place: Place) -> Result<()> {
        let slot = self.slot(id);
        let run = slot.lock().await;
        let part = self.part(id);
        let have = size_of(&part).await?;
        if have != size || place.part == Part::Whole {
            return Err(StoreError::Gap(have));
        }
        settle(&part, &self.path(place)).await?;
        drop(run);
        self.forget(id);
        Ok(())
    }

    /// Бросить загрузку.
    pub async fn cancel(&self, id: Uuid) -> Result<()> {
        let slot = self.slot(id);
        let run = slot.lock().await;
        for path in [self.part(id), self.done(id)] {
            missing_ok(fs::remove_file(path).await)?;
        }
        drop(run);
        self.forget(id);
        Ok(())
    }

    /// Положить маленький производный файл целиком.
    pub async fn put(&self, place: Place, bytes: &[u8]) -> Result<()> {
        if place.part == Part::Whole {
            return Err(StoreError::Broken("сам файл приходит загрузкой".into()));
        }
        let part = self.part(Uuid::now_v7());
        self.append_empty(&part).await?;
        fs::write(&part, bytes).await?;
        settle(&part, &self.path(place)).await
    }

    /// Открыть файл целиком или кусок `range` (конец не входит).
    pub async fn open(&self, place: Place, range: Option<Range<u64>>) -> Result<Opened> {
        let mut file = match fs::File::open(self.path(place)).await {
            Err(error) if error.kind() == io::ErrorKind::NotFound => {
                return Err(StoreError::Missing);
            }
            file => file?,
        };
        let size = file.metadata().await?.len();
        let range = range.unwrap_or(0..size);
        if range.start > range.end || range.end > size {
            return Err(StoreError::Range(size));
        }
        file.seek(SeekFrom::Start(range.start)).await?;
        let length = range.end - range.start;
        Ok(Opened {
            size,
            range,
            body: Body::from_stream(tokio_util::io::ReaderStream::with_capacity(
                file.take(length),
                READ,
            )),
        })
    }

    /// Убрать содержимое и всё, что из него сделано. Моложе `older` — не трогает и отвечает
    /// `false`: такой файл мог только что понадобиться новой загрузке.
    pub async fn remove(&self, sha: Sha256, older: Duration) -> Result<bool> {
        let blob = self.blob_slot(sha);
        let guard = blob.lock().await;
        let whole = self.path(Place::whole(sha));
        match fs::metadata(&whole).await {
            Err(error) if error.kind() == io::ErrorKind::NotFound => {}
            Err(error) => {
                drop(guard);
                drop(blob);
                self.forget_blob(sha);
                return Err(error.into());
            }
            Ok(meta) => {
                if meta.modified()?.elapsed().unwrap_or_default() < older {
                    drop(guard);
                    drop(blob);
                    self.forget_blob(sha);
                    return Ok(false);
                }
            }
        }
        for part in [Part::Whole, Part::Small, Part::Large, Part::Light] {
            missing_ok(fs::remove_file(self.path(Place { sha256: sha, part })).await)?;
        }
        drop(guard);
        drop(blob);
        self.forget_blob(sha);
        Ok(true)
    }

    /// Перечитать файл и сверить с его именем.
    pub async fn check(&self, sha: Sha256) -> Result<bool> {
        let path = self.path(Place::whole(sha));
        if !fs::try_exists(&path).await? {
            return Err(StoreError::Missing);
        }
        Ok(hash_of(&path).await? == sha)
    }

    /// Что лежит в хранилище с хешами на этот первый байт: (хеш, размер).
    pub async fn list(&self, first: u8) -> Result<Vec<(Sha256, u64)>> {
        let mut found = Vec::new();
        let Some(mut dirs) = dir(&self.root.join("blobs").join(format!("{first:02x}"))).await?
        else {
            return Ok(found);
        };
        while let Some(second) = dirs.next_entry().await? {
            let Some(mut files) = dir(&second.path()).await? else {
                continue;
            };
            while let Some(file) = files.next_entry().await? {
                let name = file.file_name();
                if let Some(sha) = name.to_str().and_then(|name| Sha256::from_hex(name).ok()) {
                    found.push((sha, file.metadata().await?.len()));
                }
            }
        }
        found.sort_by_key(|(sha, _)| sha.0);
        Ok(found)
    }

    /// Убрать куски и ответы, про которые все забыли.
    pub async fn clean(&self) -> Result<u64> {
        let mut removed = 0;
        let Some(mut files) = dir(&self.root.join("uploads")).await? else {
            return Ok(0);
        };
        while let Some(file) = files.next_entry().await? {
            let path = file.path();
            let stale = match path.extension().and_then(|end| end.to_str()) {
                Some("part") => STALE_PART,
                Some("done") => STALE_DONE,
                _ => continue,
            };
            if file
                .metadata()
                .await?
                .modified()?
                .elapsed()
                .unwrap_or_default()
                > stale
            {
                missing_ok(fs::remove_file(path).await)?;
                removed += 1;
            }
        }
        Ok(removed)
    }
}

fn missing_ok(result: io::Result<()>) -> io::Result<()> {
    match result {
        Err(error) if error.kind() == io::ErrorKind::NotFound => Ok(()),
        other => other,
    }
}

async fn dir(path: &Path) -> Result<Option<fs::ReadDir>> {
    match fs::read_dir(path).await {
        Ok(entries) => Ok(Some(entries)),
        Err(error) if error.kind() == io::ErrorKind::NotFound => Ok(None),
        // Рядом с папками хешей лежит посторонний файл.
        Err(error) if error.kind() == io::ErrorKind::NotADirectory => Ok(None),
        Err(error) => Err(error.into()),
    }
}

async fn size_of(path: &Path) -> Result<u64> {
    match fs::metadata(path).await {
        Ok(meta) => Ok(meta.len()),
        Err(error) if error.kind() == io::ErrorKind::NotFound => Ok(0),
        Err(error) => Err(error.into()),
    }
}

/// Файл готов: на диск и на своё место.
async fn settle(from: &Path, to: &Path) -> Result<()> {
    fs::File::open(from).await?.sync_all().await?;
    if let Some(dir) = to.parent() {
        fs::create_dir_all(dir).await?;
        fs::rename(from, to).await?;
        // Само переименование тоже должно пережить выключение.
        fs::File::open(dir).await?.sync_all().await?;
    }
    Ok(())
}

async fn touch(path: PathBuf) -> Result<()> {
    let file = fs::OpenOptions::new().write(true).open(path).await?;
    file.into_std().await.set_modified(SystemTime::now())?;
    Ok(())
}

/// Хеш файла. Считается в отдельном потоке: на десятках гигабайт это минуты.
async fn hash_of(path: &Path) -> Result<Sha256> {
    let path = path.to_owned();
    let sha = tokio::task::spawn_blocking(move || -> io::Result<Sha256> {
        let mut file = std::fs::File::open(path)?;
        let mut hash = Hasher::new();
        let mut buffer = vec![0; READ];
        loop {
            let read = io::Read::read(&mut file, &mut buffer)?;
            if read == 0 {
                return Ok(Sha256(hash.finalize().into()));
            }
            hash.update(&buffer[..read]);
        }
    })
    .await
    .map_err(|error| StoreError::Broken(error.to_string()))??;
    Ok(sha)
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Своя папка на каждый тест; в конце убирается.
    struct Temp(PathBuf);

    impl Temp {
        fn new() -> (Self, Disk) {
            let path = std::env::temp_dir().join(format!("qubite-disk-{}", Uuid::now_v7()));
            (Self(path.clone()), Disk::new(path))
        }
    }

    impl Drop for Temp {
        fn drop(&mut self) {
            let _ = std::fs::remove_dir_all(&self.0);
        }
    }

    async fn read(disk: &Disk, place: Place, range: Option<Range<u64>>) -> Vec<u8> {
        let opened = disk.open(place, range).await.unwrap();
        axum::body::to_bytes(opened.body, usize::MAX)
            .await
            .unwrap()
            .to_vec()
    }

    #[tokio::test]
    async fn chunks_may_repeat_but_never_leave_a_gap() {
        let (_dir, disk) = Temp::new();
        let id = Uuid::now_v7();
        assert_eq!(disk.uploaded(id).await.unwrap(), 0);
        assert_eq!(disk.append(id, 0, b"hello ").await.unwrap(), 6);
        assert_eq!(disk.append(id, 6, b"wor").await.unwrap(), 9);
        // Ответ потерялся — тот же кусок ещё раз, теперь длиннее.
        assert_eq!(disk.append(id, 6, b"world").await.unwrap(), 11);
        assert!(matches!(
            disk.append(id, 20, b"!").await,
            Err(StoreError::Gap(11))
        ));
        assert!(matches!(
            disk.finish(id, 12).await,
            Err(StoreError::Gap(11))
        ));

        let done = disk.finish(id, 11).await.unwrap();
        let sha = Sha256(Hasher::digest(b"hello world").into());
        assert_eq!(done.sha().unwrap(), sha);
        assert_eq!(done.head(), b"hello world");
        // Ответ потерялся — спросили ещё раз.
        assert_eq!(disk.finish(id, 11).await.unwrap(), done);
        assert_eq!(read(&disk, Place::whole(sha), None).await, b"hello world");
        assert_eq!(read(&disk, Place::whole(sha), Some(6..9)).await, b"wor");
        assert!(matches!(
            disk.open(Place::whole(sha), Some(6..12)).await,
            Err(StoreError::Range(11))
        ));
        assert!(disk.check(sha).await.unwrap());
        assert_eq!(disk.list(sha.0[0]).await.unwrap(), [(sha, 11)]);
    }

    #[tokio::test]
    async fn restart_in_the_middle_does_not_spoil_the_hash() {
        let (dir, disk) = Temp::new();
        let id = Uuid::now_v7();
        disk.append(id, 0, b"first ").await.unwrap();
        let again = Disk::new(&dir.0);
        assert_eq!(again.uploaded(id).await.unwrap(), 6);
        again.append(id, 6, b"second").await.unwrap();
        let done = again.finish(id, 12).await.unwrap();
        assert_eq!(
            done.sha().unwrap(),
            Sha256(Hasher::digest(b"first second").into())
        );
    }

    #[tokio::test]
    async fn same_content_is_kept_once_and_not_removed_while_fresh() {
        let (_dir, disk) = Temp::new();
        let (a, b) = (Uuid::now_v7(), Uuid::now_v7());
        for id in [a, b] {
            disk.append(id, 0, b"photo").await.unwrap();
        }
        let first = disk.finish(a, 5).await.unwrap();
        assert_eq!(disk.finish(b, 5).await.unwrap(), first);
        let sha = first.sha().unwrap();
        disk.put(
            Place {
                sha256: sha,
                part: Part::Small,
            },
            b"small",
        )
        .await
        .unwrap();
        assert!(!disk.remove(sha, Duration::from_secs(60)).await.unwrap());
        assert!(disk.remove(sha, Duration::ZERO).await.unwrap());
        for part in [Part::Whole, Part::Small] {
            assert!(matches!(
                disk.open(Place { sha256: sha, part }, None).await,
                Err(StoreError::Missing)
            ));
        }
        // Удалить ещё раз — не ошибка.
        assert!(disk.remove(sha, Duration::ZERO).await.unwrap());
    }

    #[tokio::test]
    async fn empty_file_and_cancelled_upload() {
        let (_dir, disk) = Temp::new();
        let done = disk.finish(Uuid::now_v7(), 0).await.unwrap();
        assert_eq!(done.size, 0);
        let place = Place::whole(done.sha().unwrap());
        assert_eq!(read(&disk, place, None).await, b"");

        let id = Uuid::now_v7();
        disk.append(id, 0, b"abc").await.unwrap();
        disk.cancel(id).await.unwrap();
        assert_eq!(disk.uploaded(id).await.unwrap(), 0);
        disk.cancel(id).await.unwrap();
    }
}
