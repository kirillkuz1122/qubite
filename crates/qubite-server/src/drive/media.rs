//! Превью, дата съёмки и лёгкие копии видео. Делает их отдельная служба `qubite drive-media`:
//! тяжёлая картинка или кривое видео не должны задеть сам сервер.
//!
//! Очередь — столбцы `look` и `light` в `drive_blobs`. Работают программы системы: `vips`
//! (картинки, HEIC), `ffmpeg` и `ffprobe` (видео, звук), `pdftoppm` (первая страница PDF).

use std::{
    fmt,
    fs::Metadata,
    future::{Future, poll_fn},
    path::{Path, PathBuf},
    pin::Pin,
    process::Stdio,
    sync::Mutex,
    task::Poll,
    time::{Duration, Instant, SystemTime},
};

use anyhow::{Result, anyhow, bail};
use axum::{
    body::{Body, Bytes},
    http::StatusCode,
};
use futures_util::{FutureExt, StreamExt};
use qubite_objects::Sha256;
use serde::Deserialize;
use sqlx::PgPool;
use time::{
    Date, Month, OffsetDateTime, PrimitiveDateTime, Time, UtcOffset,
    format_description::well_known::Rfc3339,
};
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    net::{TcpListener, TcpStream},
    process::{Child, Command},
};
use uuid::Uuid;

use super::{
    Drive,
    content::{WantedRange, parse_range},
    doc_preview::{self, DocPreview},
    store::{Part, Place, Store, StoreError},
};

/// Сколько программ нужно службе.
const PROGRAM_COUNT: usize = 5;
/// Программы, без которых служба не работает: место в [`Programs`] и имя в `PATH`.
const PROGRAMS: [(Program, &str); PROGRAM_COUNT] = [
    (Program::Vips, "vipsthumbnail"),
    (Program::Header, "vipsheader"),
    (Program::Ffmpeg, "ffmpeg"),
    (Program::Ffprobe, "ffprobe"),
    (Program::Pdf, "pdftoppm"),
];
/// Какие контейнеры программам можно открывать: без плейлистов, склеек и ссылок наружу.
const FORMATS: &str = "mov,mp4,m4a,3gp,3g2,mj2,matroska,webm,avi,flv,ogg,mp3,wav,flac,aac,\
mpegts,mpegtsraw,mpeg,mpegvideo,image2,image2pipe,mjpeg,png_pipe,jpeg_pipe,webp_pipe,gif,gif_pipe,\
asf,w64,ac3,aiff";
/// Пауза службы, когда работы нет или она не вышла.
const PAUSE: Duration = Duration::from_secs(5);
/// Пауза, когда на хранилище кончилось место: не крутить тяжёлую работу вхолостую.
const FULL_PAUSE: Duration = Duration::from_secs(60);
/// Как часто проверять очередь разбора, пока идёт лёгкая копия.
const LIGHT_POLL: Duration = Duration::from_millis(200);
/// Временные папки работ старше этого срока убираются при запуске и остановке службы.
const STALE_JOB: Duration = Duration::from_secs(4 * 60 * 60);
/// Попыток до `error`.
const MAX_TRIES: i32 = 3;
/// Больше этого картинку и PDF во временную папку не копируем.
const MAX_TEMP: u64 = 300 * 1024 * 1024;
/// Кусок при загрузке лёгкой копии в хранилище.
const LIGHT_CHUNK: usize = 4 * 1024 * 1024;
/// Вывод программы храним до этого размера; остальное вычитываем и выбрасываем.
const OUTPUT_LIMIT: usize = 1024 * 1024;
/// Сколько знаков причины ошибки хранит `look_error`.
const ERROR_LIMIT: usize = 500;
/// Сроки программ: картинка и PDF, кадр, ffprobe, лёгкая копия.
const TOOL_TIMEOUT: Duration = Duration::from_secs(60);
const FRAME_TIMEOUT: Duration = Duration::from_secs(120);
const PROBE_TIMEOUT: Duration = Duration::from_secs(120);
const LIGHT_TIMEOUT: Duration = Duration::from_secs(3 * 60 * 60);
/// Предел строки заголовка запроса к источнику.
const MAX_REQUEST: usize = 16 * 1024;
/// Размеры картинок: маленькая — для списка, большая — только для того, что браузер не покажет.
const SMALL_SIZE: &str = "512x512>";
const LARGE_SIZE: &str = "2560x2560>";
/// Качество и очистка метаданных у WebP.
const WEBP_OPTIONS: &str = "[Q=80,strip]";
/// Первые байты файла для опознания.
const SNIFF_LIMIT: u64 = 4096;
/// Бренды AVIF и HEIC в коробке `ftyp`.
const AVIF_BRANDS: [&[u8]; 2] = [b"avif", b"avis"];
const HEIC_BRANDS: [&[u8]; 8] = [
    b"heic", b"heix", b"hevc", b"hevx", b"heim", b"heis", b"mif1", b"msf1",
];

/// Работать, пока не остановят.
pub async fn serve(
    pool: &PgPool,
    drive: &Drive,
    stop: impl Future<Output = ()> + Send + 'static,
) -> Result<()> {
    let programs = programs()?;
    clean_stale_tmp(&drive.cache).await;
    tokio::pin!(stop);
    let mut light: Option<LightTask<'_>> = None;
    let mut pause_until: Option<Instant> = None;

    loop {
        if poll_light_ready(&mut light) {
            reap_light(&mut light, &mut pause_until);
            continue;
        }
        if let Some(until) = pause_until {
            let now = Instant::now();
            if now < until {
                tokio::select! {
                    biased;
                    _ = &mut stop => {
                        shutdown(pool, &mut light, &drive.cache).await?;
                        return Ok(());
                    }
                    _ = wait_light(&mut light) => {}
                    _ = tokio::time::sleep(until - now) => {}
                }
                continue;
            }
            pause_until = None;
        }

        if let Some(job) = take(pool, Queue::Look).await? {
            let end = {
                let run = run_look(pool, drive, &programs, job);
                tokio::pin!(run);
                loop {
                    if poll_light_ready(&mut light) {
                        reap_light(&mut light, &mut pause_until);
                    }
                    tokio::select! {
                        biased;
                        _ = &mut stop => break End::Stop,
                        result = &mut run => break End::Done(result),
                        _ = wait_light(&mut light) => {}
                    }
                }
            };
            match end {
                End::Stop => {
                    shutdown(pool, &mut light, &drive.cache).await?;
                    release(pool, &job).await?;
                    return Ok(());
                }
                End::Done(Ok(())) => {}
                End::Done(Err(error)) => {
                    tracing::warn!(%error, "превью «Диска»: работа не вышла");
                    pause_until = Some(Instant::now() + pause_after(&error));
                }
            }
            continue;
        }

        if light.is_none()
            && pause_until.is_none()
            && let Some(job) = take(pool, Queue::Light).await?
        {
            let done = Box::pin(run_light(pool, drive, &programs, job));
            light = Some(LightTask {
                job,
                done,
                result: None,
            });
            continue;
        }

        let wait = if light.is_some() { LIGHT_POLL } else { PAUSE };
        tokio::select! {
            biased;
            _ = &mut stop => {
                shutdown(pool, &mut light, &drive.cache).await?;
                return Ok(());
            }
            _ = wait_light(&mut light) => {}
            _ = tokio::time::sleep(wait) => {}
        }
    }
}

/// Взять и сделать одну работу: `true` — работа была (даже если не вышла), `false` — очередь пуста.
pub async fn work_once(pool: &PgPool, drive: &Drive) -> Result<bool> {
    let programs = programs()?;
    if let Some(job) = take(pool, Queue::Look).await? {
        run_look(pool, drive, &programs, job).await?;
        return Ok(true);
    }
    if let Some(job) = take(pool, Queue::Light).await? {
        run_light(pool, drive, &programs, job).await?;
        return Ok(true);
    }
    Ok(false)
}

/// Чем кончилась работа разбора в службе.
enum End {
    Stop,
    Done(Result<()>),
}

/// Фоновая лёгкая копия: её результат и сама работа.
struct LightTask<'a> {
    job: Job,
    done: Pin<Box<dyn Future<Output = Result<()>> + Send + 'a>>,
    result: Option<Result<()>>,
}

/// Хранилище заполнено: попытку не тратим, но ждём долго.
#[derive(Debug)]
struct StorageFull;

impl fmt::Display for StorageFull {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("хранилище «Диска» заполнено")
    }
}

impl std::error::Error for StorageFull {}

fn pause_after(error: &anyhow::Error) -> Duration {
    if error.downcast_ref::<StorageFull>().is_some() {
        FULL_PAUSE
    } else {
        PAUSE
    }
}

fn poll_light_ready(light: &mut Option<LightTask<'_>>) -> bool {
    let Some(task) = light.as_mut() else {
        return false;
    };
    if task.result.is_some() {
        return true;
    }
    match task.done.as_mut().now_or_never() {
        Some(result) => {
            task.result = Some(result);
            true
        }
        None => false,
    }
}

fn reap_light(light: &mut Option<LightTask<'_>>, pause_until: &mut Option<Instant>) {
    if let Some(task) = light.take()
        && let Some(Err(error)) = task.result
    {
        tracing::warn!(%error, "превью «Диска»: лёгкая копия не вышла");
        *pause_until = Some(Instant::now() + pause_after(&error));
    }
}

async fn wait_light(light: &mut Option<LightTask<'_>>) {
    let Some(task) = light.as_mut() else {
        std::future::pending::<()>().await;
        return;
    };
    if task.result.is_some() {
        std::future::pending::<()>().await;
        return;
    }
    let result = task.done.as_mut().await;
    task.result = Some(result);
}

/// Бросить фоновую лёгкую копию и снять с неё аренду, если она не закончилась.
async fn drop_light(pool: &PgPool, light: &mut Option<LightTask<'_>>) -> Result<()> {
    if let Some(task) = light.take() {
        let LightTask { job, done, result } = task;
        drop(done);
        if result.is_none() {
            release(pool, &job).await?;
        }
    }
    Ok(())
}

async fn shutdown(pool: &PgPool, light: &mut Option<LightTask<'_>>, cache: &Path) -> Result<()> {
    drop_light(pool, light).await?;
    clean_stale_tmp(cache).await;
    Ok(())
}

/// Убрать из `drive.cache/tmp` папки работ, брошенные убитой службой.
async fn clean_stale_tmp(cache: &Path) {
    let tmp = cache.join("tmp");
    let Ok(mut dir) = tokio::fs::read_dir(&tmp).await else {
        return;
    };
    let now = SystemTime::now();
    while let Ok(Some(entry)) = dir.next_entry().await {
        let name = entry.file_name();
        let Some(name) = name.to_str() else {
            continue;
        };
        if !name.starts_with("job-") {
            continue;
        }
        let Ok(meta) = entry.metadata().await else {
            continue;
        };
        if !meta.is_dir() {
            continue;
        }
        let age = meta
            .modified()
            .ok()
            .and_then(|at| now.duration_since(at).ok())
            .unwrap_or_default();
        if age > STALE_JOB {
            let _ = tokio::fs::remove_dir_all(entry.path()).await;
        }
    }
}

/// Каких программ нет в системе.
pub fn missing_programs(lookup: impl Fn(&str) -> Option<PathBuf>) -> Vec<&'static str> {
    PROGRAMS
        .into_iter()
        .filter(|(_, name)| lookup(name).is_none())
        .map(|(_, name)| name)
        .collect()
}

fn missing_message(missing: &[&str]) -> String {
    format!(
        "Для превью «Диска» не хватает программ: {}",
        missing.join(", ")
    )
}

/// Без всех программ служба не работает: сказать, каких нет.
pub fn check_programs(lookup: impl Fn(&str) -> Option<PathBuf>) -> Result<()> {
    let missing = missing_programs(lookup);
    if !missing.is_empty() {
        bail!("{}", missing_message(&missing));
    }
    Ok(())
}

/// Найти программу по `PATH`: обычный файл с правом запуска.
pub fn lookup_in_path(name: &str) -> Option<PathBuf> {
    let path = std::env::var_os("PATH")?;
    for dir in std::env::split_paths(&path) {
        let candidate = dir.join(name);
        let Ok(meta) = std::fs::metadata(&candidate) else {
            continue;
        };
        if !meta.is_file() || !is_executable(&meta) {
            continue;
        }
        return Some(std::path::absolute(&candidate).unwrap_or(candidate));
    }
    None
}

fn is_executable(meta: &Metadata) -> bool {
    use std::os::unix::fs::PermissionsExt;
    meta.permissions().mode() & 0o111 != 0
}

/// Абсолютные пути к программам: имена из `PATH` иначе зависели бы от рабочей папки.
#[derive(Clone, Copy)]
enum Program {
    Vips,
    Header,
    Ffmpeg,
    Ffprobe,
    Pdf,
}

struct Programs {
    paths: [PathBuf; PROGRAM_COUNT],
}

impl Programs {
    fn path(&self, program: Program) -> &Path {
        &self.paths[program as usize]
    }

    fn vips(&self) -> &Path {
        self.path(Program::Vips)
    }

    fn header(&self) -> &Path {
        self.path(Program::Header)
    }

    fn ffmpeg(&self) -> &Path {
        self.path(Program::Ffmpeg)
    }

    fn ffprobe(&self) -> &Path {
        self.path(Program::Ffprobe)
    }

    fn pdftoppm(&self) -> &Path {
        self.path(Program::Pdf)
    }
}

fn programs() -> Result<Programs> {
    programs_with(lookup_in_path)
}

fn programs_with(lookup: impl Fn(&str) -> Option<PathBuf>) -> Result<Programs> {
    let mut paths: [Option<PathBuf>; PROGRAM_COUNT] = std::array::from_fn(|_| None);
    let mut missing = Vec::new();
    for (program, name) in PROGRAMS {
        match lookup(name) {
            Some(path) => paths[program as usize] = Some(path),
            None => missing.push(name),
        }
    }
    if !missing.is_empty() {
        bail!("{}", missing_message(&missing));
    }
    Ok(Programs {
        paths: paths.map(|path| path.unwrap_or_default()),
    })
}

/// Взятая работа: файл, номер попытки (аренда уже стоит в базе) и очередь.
#[derive(Clone, Copy)]
struct Job {
    sha: Sha256,
    size: u64,
    tries: i32,
    queue: Queue,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Queue {
    Look,
    Light,
}

async fn take(pool: &PgPool, queue: Queue) -> Result<Option<Job>> {
    let (select, lease) = match queue {
        Queue::Look => (
            "SELECT sha256, size FROM drive_blobs \
             WHERE look IN ('wait', 'work') AND (look_until IS NULL OR look_until <= now()) \
             ORDER BY created_at, sha256 FOR UPDATE SKIP LOCKED LIMIT 1",
            "UPDATE drive_blobs SET look = 'work', look_until = now() + interval '10 minutes', \
             look_tries = (look_tries + 1)::smallint \
             WHERE sha256 = $1 RETURNING sha256, look_tries",
        ),
        Queue::Light => (
            "SELECT sha256, size FROM drive_blobs \
             WHERE light = 'wait' AND (look_until IS NULL OR look_until <= now()) \
             ORDER BY created_at, sha256 FOR UPDATE SKIP LOCKED LIMIT 1",
            "UPDATE drive_blobs SET look_until = now() + interval '4 hours', \
             look_tries = (look_tries + 1)::smallint \
             WHERE sha256 = $1 RETURNING sha256, look_tries",
        ),
    };
    let mut tx = pool.begin().await?;
    let row = sqlx::query_as::<_, (Vec<u8>, i64)>(sqlx::AssertSqlSafe(select))
        .fetch_optional(&mut *tx)
        .await?;
    let Some((sha, size)) = row else {
        tx.rollback().await?;
        return Ok(None);
    };
    let lease = sqlx::query_as::<_, (Vec<u8>, i16)>(sqlx::AssertSqlSafe(lease))
        .bind(sha.as_slice())
        .fetch_one(&mut *tx)
        .await?;
    tx.commit().await?;
    Ok(Some(Job {
        sha: sha_of(&lease.0)?,
        size: size.max(0) as u64,
        tries: i32::from(lease.1),
        queue,
    }))
}

fn sha_of(bytes: &[u8]) -> Result<Sha256> {
    let array: [u8; 32] = bytes
        .try_into()
        .map_err(|_| anyhow!("в базе хеш не 32 байта"))?;
    Ok(Sha256(array))
}

// --- Временная папка ------------------------------------------------------------

/// Временная папка работы; убирается при любом выходе, в том числе по ошибке.
struct TempDir {
    path: PathBuf,
}

impl TempDir {
    async fn new(cache: &Path) -> std::result::Result<Self, Why> {
        let root = std::path::absolute(cache).map_err(|error| Why::Env(format!("кэш: {error}")))?;
        let id = Uuid::now_v7();
        let path = root.join("tmp").join(format!("job-{id}"));
        tokio::fs::create_dir_all(&path)
            .await
            .map_err(|error| Why::Env(format!("временная папка: {error}")))?;
        Ok(Self { path })
    }

    fn path(&self) -> &Path {
        &self.path
    }
}

impl Drop for TempDir {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.path);
        if let Some(parent) = self.path.parent() {
            // Пустую общую папку тоже убираем; не вышло — другой работе она нужна.
            let _ = std::fs::remove_dir(parent);
        }
    }
}

// --- Очередь: ошибка бывает от хранилища и от файла -----------------------------

enum Why {
    /// Файл не разбирается: тратим попытку и пишем причину.
    File(String),
    /// Сбой окружения (местный диск, временная папка): попытку не тратим, служба ждёт.
    Env(String),
    /// Хранилище временно недоступно: попытку не тратим.
    Store(StoreError),
}

impl From<StoreError> for Why {
    fn from(error: StoreError) -> Self {
        match error {
            StoreError::Offline(_) | StoreError::Full => Self::Store(error),
            other => Self::File(other.to_string()),
        }
    }
}

fn short(text: &str, limit: usize) -> String {
    let trimmed = text.trim();
    if trimmed.chars().count() <= limit {
        return trimmed.to_owned();
    }
    trimmed.chars().take(limit).collect()
}

async fn fail(pool: &PgPool, job: &Job, why: &str) -> Result<()> {
    let state = if job.tries >= MAX_TRIES {
        "error"
    } else {
        "wait"
    };
    match job.queue {
        Queue::Look => {
            sqlx::query(
                "UPDATE drive_blobs SET look = $2, look_until = NULL, look_error = $3 \
                 WHERE sha256 = $1",
            )
            .bind(job.sha.0.as_slice())
            .bind(state)
            .bind(why)
            .execute(pool)
            .await?;
        }
        Queue::Light => {
            sqlx::query("UPDATE drive_blobs SET light = $2, look_until = NULL WHERE sha256 = $1")
                .bind(job.sha.0.as_slice())
                .bind(state)
                .execute(pool)
                .await?;
        }
    }
    Ok(())
}

/// Вернуть работу в очередь без траты попытки: при сбое окружения, хранилища или остановке.
async fn release(pool: &PgPool, job: &Job) -> Result<()> {
    let sql = match job.queue {
        Queue::Look => {
            "UPDATE drive_blobs SET \
             look = CASE WHEN look = 'work' THEN 'wait' ELSE look END, \
             look_until = NULL, \
             look_tries = GREATEST(look_tries - 1, 0)::smallint WHERE sha256 = $1"
        }
        Queue::Light => {
            "UPDATE drive_blobs SET look_until = NULL, \
             look_tries = GREATEST(look_tries - 1, 0)::smallint WHERE sha256 = $1"
        }
    };
    sqlx::query(sqlx::AssertSqlSafe(sql))
        .bind(job.sha.0.as_slice())
        .execute(pool)
        .await?;
    Ok(())
}

// --- Разбор файла ---------------------------------------------------------------

/// Что файл оказался за разбор; по этому пишется строка.
enum Outcome {
    Image {
        large: bool,
        width: Option<i32>,
        height: Option<i32>,
        taken_at: Option<OffsetDateTime>,
    },
    Video {
        width: Option<i32>,
        height: Option<i32>,
        duration_ms: Option<i64>,
        taken_at: Option<OffsetDateTime>,
        /// Что поставить в `light`: `none` — браузер сыграет сам, `wait` — нужна копия.
        light: &'static str,
    },
    Audio {
        duration_ms: Option<i64>,
        taken_at: Option<OffsetDateTime>,
    },
    None,
}

async fn run_look(pool: &PgPool, drive: &Drive, programs: &Programs, job: Job) -> Result<()> {
    let outcome = match TempDir::new(&drive.cache).await {
        Ok(dir) => {
            let outcome = look_file(drive, programs, &job, dir.path()).await;
            drop(dir);
            outcome
        }
        Err(why) => Err(why),
    };
    match outcome {
        Ok(outcome) => finish_look(pool, &job, &outcome).await,
        Err(why) => failure(pool, &job, why).await,
    }
}

/// Неудача работы: файл тратит попытку и пишет причину, сбой окружения или хранилища
/// возвращает работу в очередь и поднимает ошибку, чтобы служба подождала.
async fn failure(pool: &PgPool, job: &Job, why: Why) -> Result<()> {
    let label = match job.queue {
        Queue::Look => "превью",
        Queue::Light => "лёгкая копия",
    };
    match why {
        Why::File(reason) => {
            tracing::warn!(sha = %job.sha.to_hex(), %reason, "{label}: файл не разобран");
            fail(pool, job, &short(&reason, ERROR_LIMIT)).await
        }
        Why::Env(reason) => {
            tracing::warn!(sha = %job.sha.to_hex(), %reason, "{label}: сбой окружения");
            release(pool, job).await?;
            bail!("{label}: сбой окружения: {reason}")
        }
        Why::Store(error) => {
            tracing::warn!(%error, sha = %job.sha.to_hex(), "{label}: хранилище временно недоступно");
            release(pool, job).await?;
            if matches!(error, StoreError::Full) {
                return Err(anyhow::Error::new(StorageFull));
            }
            bail!("{label}: хранилище временно недоступно: {error}")
        }
    }
}

async fn finish_look(pool: &PgPool, job: &Job, outcome: &Outcome) -> Result<()> {
    let sha = job.sha.0.as_slice();
    match outcome {
        Outcome::Image {
            large,
            width,
            height,
            taken_at,
        } => {
            sqlx::query(
                "UPDATE drive_blobs SET look = 'done', small = true, large = $2, width = $3, \
                 height = $4, taken_at = $5, look_until = NULL, look_error = NULL \
                 WHERE sha256 = $1",
            )
            .bind(sha)
            .bind(*large)
            .bind(*width)
            .bind(*height)
            .bind(*taken_at)
            .execute(pool)
            .await?;
        }
        Outcome::Video {
            width,
            height,
            duration_ms,
            taken_at,
            light,
        } => {
            sqlx::query(
                "UPDATE drive_blobs SET look = 'done', small = true, large = false, width = $2, \
                 height = $3, duration_ms = $4, taken_at = $5, light = $6, look_until = NULL, \
                 look_error = NULL, \
                 look_tries = CASE WHEN $6 = 'wait' THEN 0::smallint ELSE look_tries END \
                 WHERE sha256 = $1",
            )
            .bind(sha)
            .bind(*width)
            .bind(*height)
            .bind(*duration_ms)
            .bind(*taken_at)
            .bind(*light)
            .execute(pool)
            .await?;
        }
        Outcome::Audio {
            duration_ms,
            taken_at,
        } => {
            sqlx::query(
                "UPDATE drive_blobs SET look = 'done', small = false, large = false, \
                 duration_ms = $2, taken_at = $3, look_until = NULL, look_error = NULL \
                 WHERE sha256 = $1",
            )
            .bind(sha)
            .bind(*duration_ms)
            .bind(*taken_at)
            .execute(pool)
            .await?;
        }
        Outcome::None => {
            sqlx::query(
                "UPDATE drive_blobs SET look = 'none', look_until = NULL, look_error = NULL \
                 WHERE sha256 = $1",
            )
            .bind(sha)
            .execute(pool)
            .await?;
        }
    }
    Ok(())
}

async fn look_file(
    drive: &Drive,
    programs: &Programs,
    job: &Job,
    work: &Path,
) -> std::result::Result<Outcome, Why> {
    let head = read_head(drive, job).await?;
    if head.is_empty() {
        return Ok(Outcome::None);
    }
    let kind = sniff(&head);
    match kind {
        Sniff::Image(image) => {
            check_temp_size(job.size)?;
            let suffix = suffix(image);
            let input = stage(drive, job, work, &format!("input{suffix}")).await?;
            image_outcome(drive, programs, job, &input, image, work).await
        }
        Sniff::Pdf => {
            check_temp_size(job.size)?;
            let input = stage(drive, job, work, "input.pdf").await?;
            pdf_outcome(drive, programs, job, &input, work).await
        }
        Sniff::Zip => {
            if job.size > doc_preview::MAX_DOC_BYTES {
                return Ok(Outcome::None);
            }
            let bytes = read_limited(drive, job, doc_preview::MAX_DOC_BYTES).await?;
            let preview = tokio::task::spawn_blocking(move || doc_preview::preview_zip(&bytes))
                .await
                .map_err(|error| Why::Env(format!("разбор документа: {error}")))?;
            match preview {
                Some(preview) => doc_outcome(drive, programs, job, preview, work).await,
                None => Ok(Outcome::None),
            }
        }
        Sniff::Media | Sniff::Unknown => {
            if kind == Sniff::Unknown && !head.contains(&0) {
                let sample = if job.size <= SNIFF_LIMIT {
                    head
                } else {
                    read_limited(drive, job, doc_preview::MAX_TEXT_HEAD).await?
                };
                if let Some(preview) = doc_preview::preview_text(&sample) {
                    return doc_outcome(drive, programs, job, preview, work).await;
                }
            }
            let probed = match probe(drive, programs, job).await {
                Ok(probed) => probed,
                Err(error) if kind == Sniff::Unknown && matches!(error, Why::File(_)) => {
                    return Ok(Outcome::None);
                }
                Err(error) => return Err(error),
            };
            if probed.still_image || !probed.has_streams() {
                return Ok(Outcome::None);
            }
            let Some(video) = &probed.video else {
                // Звук: ни картинок, ни копии — только длительность и дата.
                return Ok(Outcome::Audio {
                    duration_ms: probed.format_duration_ms,
                    taken_at: probed.taken_at,
                });
            };
            let needs_light = probed.needs_light();
            frame_and_put(drive, programs, job, work).await?;
            Ok(Outcome::Video {
                width: Some(video.width),
                height: Some(video.height),
                duration_ms: probed.duration_ms,
                taken_at: probed.taken_at,
                light: if needs_light { "wait" } else { "none" },
            })
        }
    }
}

fn check_temp_size(size: u64) -> std::result::Result<(), Why> {
    if size > MAX_TEMP {
        return Err(Why::File("файл больше 300 МБ, превью не делаем".to_owned()));
    }
    Ok(())
}

async fn read_head(drive: &Drive, job: &Job) -> std::result::Result<Vec<u8>, Why> {
    read_limited(drive, job, SNIFF_LIMIT).await
}

async fn read_limited(drive: &Drive, job: &Job, limit: u64) -> std::result::Result<Vec<u8>, Why> {
    if job.size == 0 {
        return Ok(Vec::new());
    }
    let count = job.size.min(limit);
    let opened = drive
        .store
        .open(Place::whole(job.sha), Some(0..count))
        .await?;
    let body = axum::body::to_bytes(opened.body, count as usize)
        .await
        .map_err(|_| {
            Why::Store(StoreError::Offline(
                "файл оборвался при чтении начала".to_owned(),
            ))
        })?;
    Ok(body.to_vec())
}

/// Скопировать файл во временную папку потоком: картинки и PDF больше никуда не влезают.
async fn stage(
    drive: &Drive,
    job: &Job,
    work: &Path,
    name: &str,
) -> std::result::Result<PathBuf, Why> {
    let path = work.join(name);
    let opened = drive.store.open(Place::whole(job.sha), None).await?;
    let mut file = tokio::fs::File::create(&path)
        .await
        .map_err(|error| Why::Env(format!("временный файл: {error}")))?;
    let mut stream = opened.body.into_data_stream();
    while let Some(chunk) = stream.next().await {
        let chunk = chunk.map_err(|_| {
            Why::Store(StoreError::Offline(
                "файл оборвался при копировании".to_owned(),
            ))
        })?;
        file.write_all(&chunk)
            .await
            .map_err(|error| Why::Env(format!("временный файл: {error}")))?;
    }
    file.flush()
        .await
        .map_err(|error| Why::Env(format!("временный файл: {error}")))?;
    Ok(path)
}

fn path_text(path: &Path) -> std::result::Result<String, Why> {
    path.to_str()
        .map(str::to_owned)
        .ok_or_else(|| Why::File("путь с недопустимыми знаками".to_owned()))
}

fn file_ready(path: &Path) -> bool {
    std::fs::metadata(path)
        .map(|meta| meta.len() > 0)
        .unwrap_or(false)
}

async fn put_file(
    drive: &Drive,
    sha: Sha256,
    part: Part,
    path: &Path,
) -> std::result::Result<(), Why> {
    let bytes =
        std::fs::read(path).map_err(|error| Why::Env(format!("не прочитал картинку: {error}")))?;
    if bytes.is_empty() {
        return Err(Why::File("картинка вышла пустой".to_owned()));
    }
    drive
        .store
        .put(Place { sha256: sha, part }, Bytes::from(bytes))
        .await?;
    Ok(())
}

// --- Картинки и PDF ------------------------------------------------------------

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Sniff {
    Image(ImageKind),
    Pdf,
    /// ZIP-архив или офисный документ (DOCX, XLSX, PPTX, ODF, EPUB).
    Zip,
    /// Известный контейнер, который разбирает ffprobe.
    Media,
    Unknown,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum ImageKind {
    Jpeg,
    Png,
    Gif,
    WebP,
    Tiff,
    /// Сырой кадр камеры: расширение нужно libvips, чтобы выбрать загрузчик RAW.
    Raw(&'static str),
    Avif,
    Heic,
}

fn sniff(bytes: &[u8]) -> Sniff {
    if let Some(kind) = image_kind(bytes) {
        return Sniff::Image(kind);
    }
    if bytes.windows(5).take(1024).any(|window| window == b"%PDF-") {
        return Sniff::Pdf;
    }
    if doc_preview::is_zip(bytes) {
        return Sniff::Zip;
    }
    if is_media(bytes) {
        return Sniff::Media;
    }
    Sniff::Unknown
}

fn image_kind(bytes: &[u8]) -> Option<ImageKind> {
    if bytes.starts_with(&[0xff, 0xd8, 0xff]) {
        return Some(ImageKind::Jpeg);
    }
    if bytes.starts_with(b"\x89PNG\r\n\x1a\n") {
        return Some(ImageKind::Png);
    }
    if bytes.starts_with(b"GIF87a") || bytes.starts_with(b"GIF89a") {
        return Some(ImageKind::Gif);
    }
    if bytes.len() >= 12 && &bytes[..4] == b"RIFF" && &bytes[8..12] == b"WEBP" {
        return Some(ImageKind::WebP);
    }
    if bytes.starts_with(b"II*\0") || bytes.starts_with(b"MM\0*") {
        return Some(tiff_kind(bytes));
    }
    if bytes.starts_with(b"IIRO")
        || bytes.starts_with(b"MMOR")
        || bytes.starts_with(b"IIRS")
        || bytes.starts_with(b"MMRS")
    {
        return Some(ImageKind::Raw(".orf"));
    }
    if bytes.starts_with(b"IIU\0") {
        return Some(ImageKind::Raw(".rw2"));
    }
    if bytes.starts_with(b"FUJIFILMCCD-RAW") {
        return Some(ImageKind::Raw(".raf"));
    }
    if bytes.starts_with(b"crx ") || (bytes.len() >= 8 && &bytes[4..8] == b"crx ") {
        return Some(ImageKind::Raw(".cr3"));
    }
    if bytes.len() >= 8 && &bytes[4..8] == b"ftyp" {
        let mut brands: Vec<&[u8]> = Vec::new();
        if let Some(major) = bytes.get(8..12) {
            brands.push(major);
        }
        let mut at = 16;
        while at + 4 <= bytes.len() {
            brands.push(&bytes[at..at + 4]);
            at += 4;
        }
        if brands.iter().any(|brand| AVIF_BRANDS.contains(brand)) {
            return Some(ImageKind::Avif);
        }
        if brands.iter().any(|brand| HEIC_BRANDS.contains(brand)) {
            return Some(ImageKind::Heic);
        }
        if brands.iter().any(|brand| *brand == b"crx ") {
            return Some(ImageKind::Raw(".cr3"));
        }
    }
    None
}

/// TIFF-подобный файл: CR2 и DNG — тоже RAW, а не обычный TIFF.
fn tiff_kind(bytes: &[u8]) -> ImageKind {
    if bytes.get(8..10).is_some_and(|sig| sig == b"CR") {
        return ImageKind::Raw(".cr2");
    }
    if has_dng_tag(bytes) {
        return ImageKind::Raw(".dng");
    }
    ImageKind::Tiff
}

/// Есть ли в IFD0 тег DNGVersion (50706).
fn has_dng_tag(bytes: &[u8]) -> bool {
    let little = match bytes.get(..4) {
        Some(b"II*\0") => true,
        Some(b"MM\0*") => false,
        _ => return false,
    };
    let read16 = |at: usize| -> Option<u16> {
        let end = at.checked_add(2)?;
        let raw: [u8; 2] = bytes.get(at..end)?.try_into().ok()?;
        Some(if little {
            u16::from_le_bytes(raw)
        } else {
            u16::from_be_bytes(raw)
        })
    };
    let read32 = |at: usize| -> Option<u32> {
        let end = at.checked_add(4)?;
        let raw: [u8; 4] = bytes.get(at..end)?.try_into().ok()?;
        Some(if little {
            u32::from_le_bytes(raw)
        } else {
            u32::from_be_bytes(raw)
        })
    };
    let Some(ifd) = read32(4).map(|value| value as usize) else {
        return false;
    };
    let Some(count) = read16(ifd) else {
        return false;
    };
    let Some(start) = ifd.checked_add(2) else {
        return false;
    };
    for index in 0..usize::from(count).min(256) {
        let Some(at) = start.checked_add(index * 12) else {
            return false;
        };
        match read16(at) {
            Some(50706) => return true,
            Some(_) => {}
            None => return false,
        }
    }
    false
}

fn is_media(bytes: &[u8]) -> bool {
    if bytes.len() >= 8 && &bytes[4..8] == b"ftyp" {
        return true;
    }
    if bytes.starts_with(&[0x1a, 0x45, 0xdf, 0xa3])
        || bytes.starts_with(b"OggS")
        || bytes.starts_with(b"fLaC")
        || bytes.starts_with(b"FLV")
        || bytes.starts_with(b"ID3")
    {
        return true;
    }
    // AVI и WAV (WebP уже отсеян как картинка).
    bytes.len() >= 12 && &bytes[..4] == b"RIFF"
}

/// Расширение временного файла: vips и pdftoppm иногда смотрят и на имя.
fn suffix(kind: ImageKind) -> &'static str {
    match kind {
        ImageKind::Jpeg => ".jpg",
        ImageKind::Png => ".png",
        ImageKind::Gif => ".gif",
        ImageKind::WebP => ".webp",
        ImageKind::Tiff => ".tif",
        ImageKind::Raw(ext) => ext,
        ImageKind::Avif => ".avif",
        ImageKind::Heic => ".heic",
    }
}

async fn image_outcome(
    drive: &Drive,
    programs: &Programs,
    job: &Job,
    input: &Path,
    kind: ImageKind,
    work: &Path,
) -> std::result::Result<Outcome, Why> {
    let header = read_header(programs, input).await?;
    let (width, height) = if header.rotated() {
        (header.height, header.width)
    } else {
        (header.width, header.height)
    };
    let small = work.join("small.webp");
    thumbnail(programs, input, &small, SMALL_SIZE).await?;
    put_file(drive, job.sha, Part::Small, &small).await?;
    let large = matches!(kind, ImageKind::Heic | ImageKind::Tiff | ImageKind::Raw(_));
    if large {
        let big = work.join("large.webp");
        thumbnail(programs, input, &big, LARGE_SIZE).await?;
        put_file(drive, job.sha, Part::Large, &big).await?;
    }
    Ok(Outcome::Image {
        large,
        width: width.and_then(|value| i32::try_from(value).ok()),
        height: height.and_then(|value| i32::try_from(value).ok()),
        taken_at: header.taken_at(),
    })
}

async fn pdf_outcome(
    drive: &Drive,
    programs: &Programs,
    job: &Job,
    input: &Path,
    work: &Path,
) -> std::result::Result<Outcome, Why> {
    let prefix = work.join("page");
    let args = vec![
        "-f".to_owned(),
        "1".to_owned(),
        "-l".to_owned(),
        "1".to_owned(),
        "-png".to_owned(),
        path_text(input)?,
        path_text(&prefix)?,
    ];
    let out = run_plain(programs.pdftoppm(), &args, TOOL_TIMEOUT).await?;
    expect_ok(&out, "pdftoppm")?;
    let page =
        find_page(work).ok_or_else(|| Why::File("pdftoppm не сделал страницу".to_owned()))?;
    let header = read_header(programs, &page).await?;
    let small = work.join("small.webp");
    thumbnail(programs, &page, &small, SMALL_SIZE).await?;
    put_file(drive, job.sha, Part::Small, &small).await?;
    let big = work.join("large.webp");
    thumbnail(programs, &page, &big, LARGE_SIZE).await?;
    put_file(drive, job.sha, Part::Large, &big).await?;
    Ok(Outcome::Image {
        large: true,
        width: header.width.and_then(|value| i32::try_from(value).ok()),
        height: header.height.and_then(|value| i32::try_from(value).ok()),
        taken_at: None,
    })
}

async fn doc_outcome(
    drive: &Drive,
    programs: &Programs,
    job: &Job,
    preview: DocPreview,
    work: &Path,
) -> std::result::Result<Outcome, Why> {
    let input = match preview {
        DocPreview::Image { ext, bytes } => {
            let path = work.join(format!("doc-thumb{ext}"));
            tokio::fs::write(&path, bytes)
                .await
                .map_err(|error| Why::Env(format!("временный файл: {error}")))?;
            path
        }
        DocPreview::Svg(svg) => {
            let path = work.join("doc-card.svg");
            tokio::fs::write(&path, svg.as_bytes())
                .await
                .map_err(|error| Why::Env(format!("временный файл: {error}")))?;
            path
        }
    };
    let small = work.join("small.webp");
    if let Err(error) = thumbnail(programs, &input, &small, SMALL_SIZE).await {
        if matches!(error, Why::File(_)) {
            return Ok(Outcome::None);
        }
        return Err(error);
    }
    put_file(drive, job.sha, Part::Small, &small).await?;
    Ok(Outcome::Image {
        large: false,
        width: None,
        height: None,
        taken_at: None,
    })
}

/// Страница от `pdftoppm` лежит под именем `page-<номер>.png`; номер бывает с нулями.
fn find_page(work: &Path) -> Option<PathBuf> {
    let dir = std::fs::read_dir(work).ok()?;
    let mut pages: Vec<PathBuf> = dir
        .flatten()
        .map(|entry| entry.path())
        .filter(|path| {
            let Some(name) = path.file_name().and_then(|name| name.to_str()) else {
                return false;
            };
            name.starts_with("page-") && name.ends_with(".png")
        })
        .collect();
    pages.sort();
    pages.into_iter().next()
}

async fn thumbnail(
    programs: &Programs,
    input: &Path,
    output: &Path,
    size: &str,
) -> std::result::Result<(), Why> {
    let output_path = path_text(output)?;
    let args = vec![
        path_text(input)?,
        "--size".to_owned(),
        size.to_owned(),
        "-o".to_owned(),
        format!("{output_path}{WEBP_OPTIONS}"),
    ];
    let out = run_plain(programs.vips(), &args, TOOL_TIMEOUT).await?;
    expect_ok(&out, "vipsthumbnail")?;
    if !file_ready(output) {
        return Err(Why::File("vipsthumbnail не сделал картинку".to_owned()));
    }
    Ok(())
}

/// Поля `vipsheader -a`: размеры, поворот, дата съёмки.
#[derive(Debug, Default)]
struct VipsHeader {
    width: Option<u32>,
    height: Option<u32>,
    orientation: Option<u32>,
    datetime: Option<String>,
    offset: Option<String>,
}

impl VipsHeader {
    fn rotated(&self) -> bool {
        matches!(self.orientation, Some(5..=8))
    }

    fn taken_at(&self) -> Option<OffsetDateTime> {
        let local = parse_exif_datetime(self.datetime.as_deref()?)?;
        let offset = self
            .offset
            .as_deref()
            .and_then(parse_offset)
            .unwrap_or_else(moscow_offset);
        Some(local.assume_offset(offset))
    }
}

async fn read_header(programs: &Programs, input: &Path) -> std::result::Result<VipsHeader, Why> {
    let args = vec!["-a".to_owned(), path_text(input)?];
    let out = run_plain(programs.header(), &args, TOOL_TIMEOUT).await?;
    let text = String::from_utf8_lossy(expect_ok(&out, "vipsheader")?);
    Ok(parse_vipsheader(&text))
}

fn first_token(value: &str) -> &str {
    value.split_whitespace().next().unwrap_or("")
}

/// Разобрать вывод `vipsheader -a`: `ключ: значение (…, тип, …)`.
fn parse_vipsheader(text: &str) -> VipsHeader {
    let mut header = VipsHeader::default();
    for line in text.lines() {
        let Some((key, value)) = line.split_once(':') else {
            continue;
        };
        let value = value.trim();
        match key.trim() {
            "width" => {
                header.width = first_token(value).parse::<u32>().ok().filter(|v| *v > 0);
            }
            "height" => {
                header.height = first_token(value).parse::<u32>().ok().filter(|v| *v > 0);
            }
            "orientation" => header.orientation = first_token(value).parse().ok(),
            "exif-ifd0-Orientation" if header.orientation.is_none() => {
                header.orientation = first_token(value).parse().ok();
            }
            "exif-ifd2-DateTimeOriginal" => {
                header.datetime = Some(value.chars().take(19).collect());
            }
            "exif-ifd2-OffsetTimeOriginal" => {
                header.offset = Some(first_token(value).to_owned());
            }
            _ => {}
        }
    }
    header
}

/// `YYYY:MM:DD HH:MM:SS` из EXIF.
fn parse_exif_datetime(text: &str) -> Option<PrimitiveDateTime> {
    let fixed: String = text.trim().chars().take(19).collect();
    if fixed.chars().count() < 19 {
        return None;
    }
    let year: i32 = fixed.get(0..4)?.parse().ok()?;
    let month: u8 = fixed.get(5..7)?.parse().ok()?;
    let day: u8 = fixed.get(8..10)?.parse().ok()?;
    let hour: u8 = fixed.get(11..13)?.parse().ok()?;
    let minute: u8 = fixed.get(14..16)?.parse().ok()?;
    let second: u8 = fixed.get(17..19)?.parse().ok()?;
    let date = Date::from_calendar_date(year, Month::try_from(month).ok()?, day).ok()?;
    let time = Time::from_hms(hour, minute, second).ok()?;
    Some(PrimitiveDateTime::new(date, time))
}

fn moscow_offset() -> UtcOffset {
    UtcOffset::from_hms(3, 0, 0).unwrap_or(UtcOffset::UTC)
}

/// Смещение пояса: `+03:00`, `-0530`, `Z`.
fn parse_offset(token: &str) -> Option<UtcOffset> {
    let token = token.trim();
    if token.is_empty() {
        return None;
    }
    if token.eq_ignore_ascii_case("z") {
        return Some(UtcOffset::UTC);
    }
    let (sign, rest) = match token.as_bytes().first()? {
        b'+' => (1i8, token.get(1..)?),
        b'-' => (-1i8, token.get(1..)?),
        _ => return None,
    };
    let digits: String = rest.chars().filter(|c| c.is_ascii_digit()).collect();
    if digits.len() != 2 && digits.len() != 4 {
        return None;
    }
    let hours: i8 = digits.get(0..2)?.parse().ok()?;
    let minutes: i8 = if digits.len() == 4 {
        digits.get(2..4)?.parse().ok()?
    } else {
        0
    };
    if hours > 23 || minutes > 59 {
        return None;
    }
    UtcOffset::from_hms(sign * hours, sign * minutes, 0).ok()
}

// --- Видео и звук --------------------------------------------------------------

/// Что ffprobe рассказал о файле.
#[derive(Debug)]
struct Probe {
    format_name: String,
    /// Длительность из `format.duration` (секунды строкой), только она.
    format_duration_ms: Option<i64>,
    /// Длительность из `format.duration`, иначе из `stream.duration`.
    duration_ms: Option<i64>,
    taken_at: Option<OffsetDateTime>,
    /// ffprobe узнал в файле картинку (`image2`, `*_pipe`).
    still_image: bool,
    video: Option<VideoInfo>,
    /// Кодеки звуковых потоков.
    audio: Vec<String>,
}

#[derive(Debug)]
struct VideoInfo {
    codec: String,
    /// Размеры уже с учётом поворота.
    width: i32,
    height: i32,
}

impl Probe {
    fn has_streams(&self) -> bool {
        self.video.is_some() || !self.audio.is_empty()
    }

    /// Нужна ли лёгкая копия: браузер сам играет только MP4/MOV с H.264 и AAC (или без звука).
    fn needs_light(&self) -> bool {
        let container = self.format_name.contains("mp4") || self.format_name.contains("mov");
        let video_h264 = self
            .video
            .as_ref()
            .is_some_and(|video| video.codec == "h264");
        let audio_aac = self.audio.iter().all(|codec| codec == "aac");
        !(container && video_h264 && audio_aac)
    }
}

fn attached_pic(stream: &RawStream) -> bool {
    stream
        .disposition
        .as_ref()
        .and_then(|disposition| disposition.attached_pic)
        .unwrap_or(0)
        != 0
}

fn rotation_of(stream: &RawStream) -> i32 {
    if let Some(list) = &stream.side_data_list
        && let Some(rotation) = list.iter().find_map(|side| side.rotation)
    {
        return rotation;
    }
    stream
        .tags
        .as_ref()
        .and_then(|tags| tags.rotate.as_deref())
        .and_then(|value| value.trim().parse().ok())
        .unwrap_or(0)
}

fn duration_ms(text: &str) -> Option<i64> {
    let seconds: f64 = text.trim().parse().ok()?;
    if !seconds.is_finite() || seconds < 0.0 {
        return None;
    }
    Some((seconds * 1000.0).round() as i64)
}

/// Время из ffprobe: `Z`, `±HH:MM`, `±HHMM`; без пояса — московское.
fn parse_media_time(text: &str) -> Option<OffsetDateTime> {
    let text = text.trim();
    if text.is_empty() {
        return None;
    }
    if let Ok(time) = OffsetDateTime::parse(text, &Rfc3339) {
        return Some(time);
    }
    let (date_text, rest) = text.split_once(['T', ' '])?;
    let date = parse_iso_date(date_text)?;
    let hms = rest.get(0..8)?;
    let hour: u8 = hms.get(0..2)?.parse().ok()?;
    let minute: u8 = hms.get(3..5)?.parse().ok()?;
    let second: u8 = hms.get(6..8)?.parse().ok()?;
    let time = Time::from_hms(hour, minute, second).ok()?;
    let tail = rest.get(8..)?;
    let tail = match tail.strip_prefix('.') {
        Some(frac) => {
            let end = frac
                .find(|c: char| !c.is_ascii_digit())
                .unwrap_or(frac.len());
            &frac[end..]
        }
        None => tail,
    };
    let tail = tail.trim();
    let offset = if tail.is_empty() {
        moscow_offset()
    } else {
        parse_offset(tail)?
    };
    Some(PrimitiveDateTime::new(date, time).assume_offset(offset))
}

fn parse_iso_date(text: &str) -> Option<Date> {
    let text = text.trim();
    let year: i32 = text.get(0..4)?.parse().ok()?;
    let month: u8 = text.get(5..7)?.parse().ok()?;
    let day: u8 = text.get(8..10)?.parse().ok()?;
    Date::from_calendar_date(year, Month::try_from(month).ok()?, day).ok()
}

/// Разобрать JSON ffprobe. `None` — не JSON или не разобрался.
fn parse_probe(text: &str) -> Option<Probe> {
    let raw: RawProbe = serde_json::from_str(text).ok()?;
    let format_name = raw
        .format
        .as_ref()
        .map(|format| format.format_name.clone())
        .unwrap_or_default();
    let format_duration_ms = raw
        .format
        .as_ref()
        .and_then(|format| format.duration.as_deref())
        .and_then(duration_ms);
    let format_time = raw
        .format
        .as_ref()
        .and_then(|format| format.tags.as_ref())
        .and_then(|tags| tags.creation_time.as_deref())
        .and_then(parse_media_time);
    let mut probe = Probe {
        still_image: format_name == "image2" || format_name.ends_with("_pipe"),
        format_name,
        format_duration_ms,
        duration_ms: None,
        taken_at: None,
        video: None,
        audio: Vec::new(),
    };
    let mut video_duration = None;
    let mut video_time = None;
    let mut first_stream_time = None;
    for stream in &raw.streams {
        if first_stream_time.is_none() {
            first_stream_time = stream
                .tags
                .as_ref()
                .and_then(|tags| tags.creation_time.as_deref())
                .and_then(parse_media_time);
        }
        match stream.codec_type.as_deref() {
            Some("video") => {
                if probe.video.is_none() && !attached_pic(stream) {
                    let (Some(width), Some(height)) = (stream.width, stream.height) else {
                        continue;
                    };
                    let rotation = rotation_of(stream);
                    let (width, height) = if rotation.abs() % 180 == 90 {
                        (height, width)
                    } else {
                        (width, height)
                    };
                    probe.video = Some(VideoInfo {
                        codec: stream.codec_name.clone().unwrap_or_default(),
                        width,
                        height,
                    });
                    video_duration = stream.duration.as_deref().and_then(duration_ms);
                    video_time = stream
                        .tags
                        .as_ref()
                        .and_then(|tags| tags.creation_time.as_deref())
                        .and_then(parse_media_time);
                }
            }
            Some("audio") => probe
                .audio
                .push(stream.codec_name.clone().unwrap_or_default()),
            _ => {}
        }
    }
    probe.duration_ms = format_duration_ms.or(video_duration);
    probe.taken_at = format_time.or(video_time).or(first_stream_time);
    Some(probe)
}

#[derive(Deserialize)]
struct RawProbe {
    #[serde(default)]
    streams: Vec<RawStream>,
    format: Option<RawFormat>,
}

#[derive(Deserialize)]
struct RawFormat {
    #[serde(default)]
    format_name: String,
    duration: Option<String>,
    tags: Option<RawTags>,
}

#[derive(Deserialize)]
struct RawStream {
    codec_type: Option<String>,
    codec_name: Option<String>,
    width: Option<i32>,
    height: Option<i32>,
    duration: Option<String>,
    disposition: Option<RawDisposition>,
    side_data_list: Option<Vec<RawSideData>>,
    tags: Option<RawTags>,
}

#[derive(Deserialize)]
struct RawDisposition {
    attached_pic: Option<i32>,
}

#[derive(Deserialize)]
struct RawSideData {
    rotation: Option<i32>,
}

#[derive(Deserialize)]
struct RawTags {
    creation_time: Option<String>,
    rotate: Option<String>,
}

async fn probe(drive: &Drive, programs: &Programs, job: &Job) -> std::result::Result<Probe, Why> {
    let source = Source::start(drive, job).await?;
    let args = vec![
        "-v".to_owned(),
        "error".to_owned(),
        "-print_format".to_owned(),
        "json".to_owned(),
        "-show_format".to_owned(),
        "-show_streams".to_owned(),
        "-protocol_whitelist".to_owned(),
        "http,tcp".to_owned(),
        "-format_whitelist".to_owned(),
        FORMATS.to_owned(),
        source.url.clone(),
    ];
    let out = run_served(programs.ffprobe(), &args, PROBE_TIMEOUT, &source).await?;
    let text = String::from_utf8_lossy(expect_ok(&out, "ffprobe")?);
    parse_probe(&text).ok_or_else(|| Why::File("ffprobe не понял файл".to_owned()))
}

// --- Запуск программ -----------------------------------------------------------

struct Output {
    success: bool,
    stdout: Vec<u8>,
    stderr: Vec<u8>,
}

fn program_name(program: &Path) -> String {
    program
        .file_name()
        .map(|name| name.to_string_lossy().into_owned())
        .unwrap_or_else(|| program.display().to_string())
}

fn spawn_program(
    program: &Path,
    args: &[String],
    proxy: Option<&str>,
) -> std::result::Result<Child, Why> {
    let name = program_name(program);
    let mut command = Command::new(program);
    command
        .args(args)
        .env_clear()
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .kill_on_drop(true);
    if let Some(proxy) = proxy {
        command.env("http_proxy", proxy).env("https_proxy", proxy);
    }
    command
        .spawn()
        .map_err(|error| Why::File(format!("{name} не запустилась: {error}")))
}

/// Дочитать поток, храня не больше `limit` байт; остальное вычитываем и выбрасываем,
/// чтобы программа не встала на полной трубе.
async fn read_limited<R: tokio::io::AsyncRead + Unpin>(
    reader: Option<R>,
    limit: usize,
) -> std::io::Result<Vec<u8>> {
    let Some(mut reader) = reader else {
        return Ok(Vec::new());
    };
    let mut kept = Vec::new();
    let mut buf = [0u8; 8192];
    loop {
        let read = reader.read(&mut buf).await?;
        if read == 0 {
            return Ok(kept);
        }
        let room = limit.saturating_sub(kept.len());
        kept.extend_from_slice(&buf[..room.min(read)]);
    }
}

async fn collect(
    mut child: Child,
    timeout: Duration,
    name: &str,
) -> std::result::Result<Output, Why> {
    let stdout = child.stdout.take();
    let stderr = child.stderr.take();
    let work = async {
        let (out, err, status) = tokio::join!(
            read_limited(stdout, OUTPUT_LIMIT),
            read_limited(stderr, OUTPUT_LIMIT),
            child.wait(),
        );
        (out, err, status)
    };
    let result = tokio::time::timeout(timeout, work).await;
    match result {
        Ok((out, err, status)) => {
            let out = out.map_err(|error| Why::File(format!("{name}: {error}")))?;
            let err = err.map_err(|error| Why::File(format!("{name}: {error}")))?;
            let status = status.map_err(|error| Why::File(format!("{name}: {error}")))?;
            Ok(Output {
                success: status.success(),
                stdout: out,
                stderr: err,
            })
        }
        Err(_) => {
            let _ = child.kill().await;
            let _ = child.wait().await;
            let secs = timeout.as_secs();
            Err(Why::File(format!("{name} не успела за {secs} с")))
        }
    }
}

fn first_line(stderr: &str) -> &str {
    stderr
        .lines()
        .map(str::trim)
        .find(|line| !line.is_empty())
        .unwrap_or("без объяснений")
}

/// Кончилось место на местном диске — это сбой окружения, а не файла.
fn disk_error(stderr: &str) -> bool {
    stderr.contains("No space left on device") || stderr.contains("Disk quota exceeded")
}

fn expect_ok<'a>(out: &'a Output, name: &str) -> std::result::Result<&'a [u8], Why> {
    if out.success {
        return Ok(&out.stdout);
    }
    let stderr = String::from_utf8_lossy(&out.stderr);
    let first = first_line(&stderr);
    if disk_error(&stderr) {
        return Err(Why::Env(format!("{name}: {first}")));
    }
    Err(Why::File(format!("{name}: {first}")))
}

async fn run_plain(
    program: &Path,
    args: &[String],
    timeout: Duration,
) -> std::result::Result<Output, Why> {
    let name = program_name(program);
    let child = spawn_program(program, args, None)?;
    collect(child, timeout, &name).await
}

/// Запустить программу, одновременно отдавая ей файл по HTTP; после выхода источник закрыт.
async fn run_served(
    program: &Path,
    args: &[String],
    timeout: Duration,
    source: &Source<'_>,
) -> std::result::Result<Output, Why> {
    let name = program_name(program);
    let child = spawn_program(program, args, Some(&source.url))?;
    let result = tokio::select! {
        result = collect(child, timeout, &name) => result,
        _ = source.serve() => Err(Why::File(format!("{name}: источник закрылся"))),
    };
    let refused = source.take_refusal();
    match (result, refused) {
        (Ok(out), Some(why)) if !out.success => Err(why),
        (Err(_), Some(why)) => Err(why),
        (other, _) => other,
    }
}

// --- HTTP-источник для ffmpeg --------------------------------------------------

/// Источник на время одной программы: отдаёт только один файл по случайному имени.
/// Живёт на заимствовании хранилища: копировать его не нужно.
struct Source<'a> {
    listener: TcpListener,
    url: String,
    path: String,
    store: &'a Store,
    sha: Sha256,
    size: u64,
    /// Первая ошибка временного сбоя хранилища: ffmpeg увидит 503, а служба — настоящую причину.
    refused: Mutex<Option<Why>>,
}

impl<'a> Source<'a> {
    async fn start(drive: &'a Drive, job: &Job) -> std::result::Result<Self, Why> {
        let listener = TcpListener::bind(("127.0.0.1", 0))
            .await
            .map_err(|error| Why::Env(format!("источник: {error}")))?;
        let address = listener
            .local_addr()
            .map_err(|error| Why::Env(format!("источник: {error}")))?;
        let token = qubite_auth::random_token();
        let path = format!("/{token}");
        let url = format!("http://{address}{path}");
        Ok(Self {
            listener,
            url,
            path,
            store: &drive.store,
            sha: job.sha,
            size: job.size,
            refused: Mutex::new(None),
        })
    }

    fn take_refusal(&self) -> Option<Why> {
        self.refused
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner())
            .take()
    }

    /// Обслуживать запросы, пока не отменят (после выхода программы).
    async fn serve(&self) {
        let mut connections: Vec<Pin<Box<dyn Future<Output = ()> + Send + '_>>> = Vec::new();
        loop {
            let accept = self.listener.accept();
            tokio::pin!(accept);
            poll_fn(|cx| {
                if let Poll::Ready(accepted) = accept.as_mut().poll(cx) {
                    if let Ok((stream, _)) = accepted {
                        connections.push(Box::pin(self.connection(stream)));
                    }
                    return Poll::Ready(());
                }
                let mut index = 0;
                while index < connections.len() {
                    if connections[index].as_mut().poll(cx).is_ready() {
                        drop(connections.swap_remove(index));
                    } else {
                        index += 1;
                    }
                }
                Poll::Pending
            })
            .await;
        }
    }

    async fn connection(&self, stream: TcpStream) {
        answer_connection(
            stream,
            self.store,
            self.sha,
            self.size,
            &self.path,
            &self.url,
            &self.refused,
        )
        .await;
    }
}

struct Request {
    method: String,
    target: String,
    range: Option<String>,
}

/// Запрос принимается только на наш файл: обычным путём или абсолютным адресом
/// (так его присылает программа, когда ходит через наш источник как через прокси).
fn own_target(target: &str, path: &str, url: &str) -> bool {
    if target == url {
        return true;
    }
    let clean = target.split(['?', '#']).next().unwrap_or(target);
    clean == path
}

async fn answer_connection(
    mut stream: TcpStream,
    store: &Store,
    sha: Sha256,
    size: u64,
    path: &str,
    url: &str,
    refused: &Mutex<Option<Why>>,
) {
    let Some(request) = read_request(&mut stream).await else {
        return;
    };
    let _ = write_answer(&mut stream, store, sha, size, path, url, &request, refused).await;
    let _ = stream.shutdown().await;
}

async fn read_request(stream: &mut TcpStream) -> Option<Request> {
    let mut data = Vec::with_capacity(512);
    let mut chunk = [0u8; 512];
    loop {
        let read = stream.read(&mut chunk).await.ok()?;
        if read == 0 {
            return None;
        }
        data.extend_from_slice(&chunk[..read]);
        if data.windows(4).any(|window| window == b"\r\n\r\n") {
            break;
        }
        if data.len() > MAX_REQUEST {
            return None;
        }
    }
    let text = String::from_utf8_lossy(&data);
    let mut lines = text.split("\r\n");
    let first = lines.next()?;
    let mut parts = first.split_whitespace();
    let method = parts.next()?.to_owned();
    let target = parts.next()?.to_owned();
    let mut range = None;
    for line in lines {
        if let Some((name, value)) = line.split_once(':')
            && name.trim().eq_ignore_ascii_case("range")
        {
            range = Some(value.trim().to_owned());
        }
    }
    Some(Request {
        method,
        target,
        range,
    })
}

#[allow(clippy::too_many_arguments)]
async fn write_answer(
    socket: &mut TcpStream,
    store: &Store,
    sha: Sha256,
    size: u64,
    path: &str,
    url: &str,
    request: &Request,
    refused: &Mutex<Option<Why>>,
) -> std::io::Result<()> {
    if !own_target(&request.target, path, url) {
        return send_empty(socket, StatusCode::NOT_FOUND, &[]).await;
    }
    let head_only = match request.method.as_str() {
        "GET" => false,
        "HEAD" => true,
        _ => {
            return send_empty(
                socket,
                StatusCode::METHOD_NOT_ALLOWED,
                &[("Allow", "GET, HEAD".to_owned())],
            )
            .await;
        }
    };
    let wanted = match request.range.as_deref() {
        Some(value) => parse_range(value, size),
        None => WantedRange::Whole,
    };
    let place = Place::whole(sha);
    match wanted {
        WantedRange::Unsatisfiable => send_unsatisfiable(socket, size).await,
        WantedRange::Whole => {
            let headers = [
                ("Content-Type", "application/octet-stream".to_owned()),
                ("Content-Length", size.to_string()),
            ];
            if head_only {
                return send_headers(socket, StatusCode::OK, &headers).await;
            }
            match store.open(place, None).await {
                Ok(opened) => {
                    send_headers(socket, StatusCode::OK, &headers).await?;
                    send_body(socket, opened.body, refused).await
                }
                Err(error) => send_refusal(socket, error, refused).await,
            }
        }
        WantedRange::Part(range) => {
            let (start, end) = (range.start, range.end);
            let last = end - 1;
            let headers = [
                ("Content-Type", "application/octet-stream".to_owned()),
                ("Content-Range", format!("bytes {start}-{last}/{size}")),
                ("Content-Length", (end - start).to_string()),
            ];
            if head_only {
                return send_headers(socket, StatusCode::PARTIAL_CONTENT, &headers).await;
            }
            match store.open(place, Some(start..end)).await {
                Ok(opened) => {
                    send_headers(socket, StatusCode::PARTIAL_CONTENT, &headers).await?;
                    send_body(socket, opened.body, refused).await
                }
                Err(error) => send_refusal(socket, error, refused).await,
            }
        }
    }
}

async fn send_headers(
    socket: &mut TcpStream,
    status: StatusCode,
    headers: &[(&str, String)],
) -> std::io::Result<()> {
    let reason = status.canonical_reason().unwrap_or("");
    let code = status.as_u16();
    let mut text =
        format!("HTTP/1.1 {code} {reason}\r\nAccept-Ranges: bytes\r\nConnection: close\r\n");
    for (name, value) in headers {
        text.push_str(name);
        text.push_str(": ");
        text.push_str(value);
        text.push_str("\r\n");
    }
    text.push_str("\r\n");
    socket.write_all(text.as_bytes()).await
}

async fn send_empty(
    socket: &mut TcpStream,
    status: StatusCode,
    headers: &[(&str, String)],
) -> std::io::Result<()> {
    let mut all = headers.to_vec();
    all.push(("Content-Length", "0".to_owned()));
    send_headers(socket, status, &all).await
}

async fn send_unsatisfiable(socket: &mut TcpStream, size: u64) -> std::io::Result<()> {
    send_empty(
        socket,
        StatusCode::RANGE_NOT_SATISFIABLE,
        &[("Content-Range", format!("bytes */{size}"))],
    )
    .await
}

fn save_refusal(slot: &Mutex<Option<Why>>, why: Why) {
    let mut guard = slot.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
    if guard.is_none() {
        *guard = Some(why);
    }
}

async fn send_refusal(
    socket: &mut TcpStream,
    error: StoreError,
    refused: &Mutex<Option<Why>>,
) -> std::io::Result<()> {
    match error {
        StoreError::Range(size) => send_unsatisfiable(socket, size).await,
        StoreError::Missing => send_empty(socket, StatusCode::NOT_FOUND, &[]).await,
        StoreError::Offline(detail) => {
            save_refusal(refused, Why::Store(StoreError::Offline(detail)));
            send_empty(socket, StatusCode::SERVICE_UNAVAILABLE, &[]).await
        }
        StoreError::Full => {
            save_refusal(refused, Why::Store(StoreError::Full));
            send_empty(socket, StatusCode::SERVICE_UNAVAILABLE, &[]).await
        }
        _ => send_empty(socket, StatusCode::INTERNAL_SERVER_ERROR, &[]).await,
    }
}

async fn send_body(
    socket: &mut TcpStream,
    body: Body,
    refused: &Mutex<Option<Why>>,
) -> std::io::Result<()> {
    let mut stream = body.into_data_stream();
    while let Some(chunk) = stream.next().await {
        let chunk = chunk.map_err(|_| {
            // Отдельно от записи в сокет ffmpeg: оборвался поток от хранилища.
            save_refusal(
                refused,
                Why::Store(StoreError::Offline("тело файла оборвалось".to_owned())),
            );
            std::io::Error::other("тело файла оборвалось")
        })?;
        socket.write_all(&chunk).await?;
    }
    Ok(())
}

// --- Кадр видео ----------------------------------------------------------------

/// Кадр на первой секунде (если ролик короче — с начала) и маленькая картинка из него.
async fn frame_and_put(
    drive: &Drive,
    programs: &Programs,
    job: &Job,
    work: &Path,
) -> std::result::Result<(), Why> {
    let frame = work.join("frame.png");
    let mut last = None;
    let mut made = false;
    for seek in ["1", "0"] {
        let _ = std::fs::remove_file(&frame);
        match frame_attempt(drive, programs, job, &frame, seek).await {
            Ok(out) => {
                if file_ready(&frame) {
                    made = true;
                    break;
                }
                let stderr = String::from_utf8_lossy(&out.stderr);
                let line = stderr.lines().map(str::trim).find(|line| !line.is_empty());
                if disk_error(&stderr) {
                    return Err(Why::Env(format!(
                        "ffmpeg: {}",
                        line.unwrap_or("ошибка записи")
                    )));
                }
                last = Some(line.unwrap_or("ffmpeg не сделал кадр").to_owned());
            }
            Err(Why::Store(error)) => return Err(Why::Store(error)),
            Err(Why::Env(reason)) => return Err(Why::Env(reason)),
            Err(Why::File(reason)) => last = Some(reason),
        }
    }
    if !made {
        let why = last.unwrap_or_else(|| "ffmpeg не сделал кадр".to_owned());
        return Err(Why::File(short(
            &format!("кадр видео не вышел: {why}"),
            ERROR_LIMIT,
        )));
    }
    let small = work.join("small.webp");
    thumbnail(programs, &frame, &small, SMALL_SIZE).await?;
    put_file(drive, job.sha, Part::Small, &small).await?;
    Ok(())
}

async fn frame_attempt(
    drive: &Drive,
    programs: &Programs,
    job: &Job,
    frame: &Path,
    seek: &str,
) -> std::result::Result<Output, Why> {
    let source = Source::start(drive, job).await?;
    let args = vec![
        "-hide_banner".to_owned(),
        "-loglevel".to_owned(),
        "error".to_owned(),
        "-nostdin".to_owned(),
        "-y".to_owned(),
        "-protocol_whitelist".to_owned(),
        "http,tcp".to_owned(),
        "-format_whitelist".to_owned(),
        FORMATS.to_owned(),
        "-ss".to_owned(),
        seek.to_owned(),
        "-i".to_owned(),
        source.url.clone(),
        "-frames:v".to_owned(),
        "1".to_owned(),
        "-an".to_owned(),
        "-f".to_owned(),
        "image2".to_owned(),
        "-update".to_owned(),
        "1".to_owned(),
        path_text(frame)?,
    ];
    run_served(programs.ffmpeg(), &args, FRAME_TIMEOUT, &source).await
}

// --- Лёгкая копия --------------------------------------------------------------

async fn run_light(pool: &PgPool, drive: &Drive, programs: &Programs, job: Job) -> Result<()> {
    let result = match TempDir::new(&drive.cache).await {
        Ok(dir) => {
            let result = light_file(drive, programs, &job, dir.path()).await;
            drop(dir);
            result
        }
        Err(why) => Err(why),
    };
    match result {
        Ok(()) => {
            sqlx::query(
                "UPDATE drive_blobs SET light = 'done', look_until = NULL, look_tries = 0 \
                 WHERE sha256 = $1",
            )
            .bind(job.sha.0.as_slice())
            .execute(pool)
            .await?;
            Ok(())
        }
        Err(why) => failure(pool, &job, why).await,
    }
}

async fn light_file(
    drive: &Drive,
    programs: &Programs,
    job: &Job,
    work: &Path,
) -> std::result::Result<(), Why> {
    let output = work.join("light.mp4");
    let source = Source::start(drive, job).await?;
    let args = vec![
        "-hide_banner".to_owned(),
        "-loglevel".to_owned(),
        "error".to_owned(),
        "-nostdin".to_owned(),
        "-y".to_owned(),
        "-protocol_whitelist".to_owned(),
        "http,tcp".to_owned(),
        "-format_whitelist".to_owned(),
        FORMATS.to_owned(),
        "-i".to_owned(),
        source.url.clone(),
        "-map".to_owned(),
        "0:v:0".to_owned(),
        "-map".to_owned(),
        "0:a:0?".to_owned(),
        "-vf".to_owned(),
        "scale=w='if(gte(iw,ih),min(1280,iw),min(720,iw))':h='if(gte(iw,ih),min(720,ih),min(1280,ih))':force_original_aspect_ratio=decrease:force_divisible_by=2"
            .to_owned(),
        "-c:v".to_owned(),
        "libx264".to_owned(),
        "-preset".to_owned(),
        "veryfast".to_owned(),
        "-crf".to_owned(),
        "26".to_owned(),
        "-threads".to_owned(),
        "2".to_owned(),
        "-pix_fmt".to_owned(),
        "yuv420p".to_owned(),
        "-c:a".to_owned(),
        "aac".to_owned(),
        "-b:a".to_owned(),
        "128k".to_owned(),
        "-movflags".to_owned(),
        "+faststart".to_owned(),
        path_text(&output)?,
    ];
    let out = run_served(programs.ffmpeg(), &args, LIGHT_TIMEOUT, &source).await?;
    expect_ok(&out, "ffmpeg")?;
    let size = std::fs::metadata(&output)
        .map(|meta| meta.len())
        .map_err(|error| Why::File(format!("нет лёгкой копии: {error}")))?;
    if size == 0 {
        return Err(Why::File("лёгкая копия вышла пустой".to_owned()));
    }
    upload_light(drive, job, &output).await
}

/// Залить лёгкую копию кусками по 4 МБ в хранилище и поставить на место.
async fn upload_light(drive: &Drive, job: &Job, path: &Path) -> std::result::Result<(), Why> {
    let mut file = tokio::fs::File::open(path)
        .await
        .map_err(|error| Why::Env(format!("лёгкая копия: {error}")))?;
    let upload = Uuid::now_v7();
    let mut buf = vec![0u8; LIGHT_CHUNK];
    let mut offset = 0u64;
    let result = upload_chunks(drive, upload, &mut file, &mut buf, &mut offset).await;
    let result = match result {
        Ok(()) => drive
            .store
            .finish_as(
                upload,
                offset,
                Place {
                    sha256: job.sha,
                    part: Part::Light,
                },
            )
            .await
            .map_err(Why::from),
        Err(error) => Err(error),
    };
    match result {
        Ok(()) => Ok(()),
        Err(error) => {
            let _ = drive.store.cancel(upload).await;
            Err(error)
        }
    }
}

async fn upload_chunks(
    drive: &Drive,
    upload: Uuid,
    file: &mut tokio::fs::File,
    buf: &mut [u8],
    offset: &mut u64,
) -> std::result::Result<(), Why> {
    loop {
        let read = file
            .read(buf)
            .await
            .map_err(|error| Why::Env(format!("лёгкая копия: {error}")))?;
        if read == 0 {
            return Ok(());
        }
        *offset = drive
            .store
            .append(upload, *offset, Bytes::copy_from_slice(&buf[..read]))
            .await?;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sniff_by_first_bytes() {
        assert_eq!(
            sniff(&[0xff, 0xd8, 0xff, 0xe0]),
            Sniff::Image(ImageKind::Jpeg)
        );
        assert_eq!(
            sniff(b"\x89PNG\r\n\x1a\n...."),
            Sniff::Image(ImageKind::Png)
        );
        assert_eq!(sniff(b"GIF89a"), Sniff::Image(ImageKind::Gif));
        assert_eq!(
            sniff(b"RIFF\0\0\0\0WEBPVP8 "),
            Sniff::Image(ImageKind::WebP)
        );
        assert_eq!(sniff(b"MM\0*rest"), Sniff::Image(ImageKind::Tiff));
        assert_eq!(sniff(b"IIRO"), Sniff::Image(ImageKind::Raw(".orf")));
        assert_eq!(sniff(b"IIU\0"), Sniff::Image(ImageKind::Raw(".rw2")));
        assert_eq!(
            sniff(b"FUJIFILMCCD-RAW "),
            Sniff::Image(ImageKind::Raw(".raf"))
        );
        assert_eq!(
            sniff(b"\0\0\0\x18crx "),
            Sniff::Image(ImageKind::Raw(".cr3"))
        );
        let mut cr2 = b"II*\0\x10\0\0\0CR\x02\0".to_vec();
        cr2.extend_from_slice(&[0u8; 16]);
        assert_eq!(sniff(&cr2), Sniff::Image(ImageKind::Raw(".cr2")));
        let mut dng = b"II*\0\x08\0\0\0".to_vec();
        dng.extend_from_slice(&1u16.to_le_bytes());
        dng.extend_from_slice(&50706u16.to_le_bytes());
        dng.extend_from_slice(&[1, 0, 0, 0, 4, 1, 0, 0, 0]);
        dng.extend_from_slice(&0u32.to_le_bytes());
        assert_eq!(sniff(&dng), Sniff::Image(ImageKind::Raw(".dng")));
        let mut heic = vec![0, 0, 0, 24];
        heic.extend_from_slice(b"ftypheic\0\0\0\0mif1heic");
        assert_eq!(sniff(&heic), Sniff::Image(ImageKind::Heic));
        let mut avif = vec![0, 0, 0, 24];
        avif.extend_from_slice(b"ftypavif\0\0\0\0mif1avif");
        assert_eq!(sniff(&avif), Sniff::Image(ImageKind::Avif));
        let mut heic_compat = vec![0, 0, 0, 24];
        heic_compat.extend_from_slice(b"ftypmif1\0\0\0\0heicmif1");
        assert_eq!(sniff(&heic_compat), Sniff::Image(ImageKind::Heic));
        let mut cr3 = vec![0, 0, 0, 24];
        cr3.extend_from_slice(b"ftypcrx \0\0\0\0crx ");
        assert_eq!(sniff(&cr3), Sniff::Image(ImageKind::Raw(".cr3")));
        let mut mp4 = vec![0, 0, 0, 24];
        mp4.extend_from_slice(b"ftypisom\0\0\0\0isom");
        assert_eq!(sniff(&mp4), Sniff::Media);
        assert_eq!(sniff(b"\x1a\x45\xdf\xa3"), Sniff::Media);
        assert_eq!(sniff(b"RIFF\0\0\0\0WAVEfmt "), Sniff::Media);
        assert_eq!(sniff(b"OggS"), Sniff::Media);
        assert_eq!(sniff(b"fLaC"), Sniff::Media);
        assert_eq!(sniff(b"FLV\x01"), Sniff::Media);
        assert_eq!(sniff(b"ID3\x04"), Sniff::Media);
        assert_eq!(sniff(b"%PDF-1.7\n"), Sniff::Pdf);
        let mut late = vec![b' '; 900];
        late.extend_from_slice(b"%PDF-1.4");
        assert_eq!(sniff(&late), Sniff::Pdf);
        let mut too_late = vec![b' '; 1100];
        too_late.extend_from_slice(b"%PDF-1.4");
        assert_eq!(sniff(&too_late), Sniff::Unknown);
        assert_eq!(sniff(b"PK\x03\x04rest"), Sniff::Zip);
        assert_eq!(sniff(b"hello world"), Sniff::Unknown);
    }

    #[test]
    fn vipsheader_parses_sizes_rotation_and_date() {
        let text = "\
width: 160
height: 80
orientation: 6 (6, int, 1 connected)
exif-ifd2-DateTimeOriginal: 2023:07:15 14:30:00 (20, ASCII, 20 components, 20 bytes)
exif-ifd2-OffsetTimeOriginal: +03:00 (6, ASCII, 7 components, 7 bytes)
";
        let header = parse_vipsheader(text);
        assert_eq!(header.width, Some(160));
        assert_eq!(header.height, Some(80));
        assert!(header.rotated());
        assert_eq!(
            header.taken_at().unwrap().unix_timestamp(),
            1689420600,
            "дата с московским смещением"
        );
    }

    #[test]
    fn vipsheader_orientation_fallback_and_plain_rotation() {
        let header = parse_vipsheader("width: 10\nheight: 20\nexif-ifd0-Orientation: 3\n");
        assert_eq!(header.orientation, Some(3));
        assert!(!header.rotated());
        let header = parse_vipsheader("width: 10\nheight: 20\nexif-ifd0-Orientation: 8\n");
        assert!(header.rotated());
        assert!(header.taken_at().is_none());
    }

    #[test]
    fn exif_dates_and_offsets() {
        let moscow = VipsHeader {
            datetime: Some("2023:07:15 14:30:00".to_owned()),
            ..VipsHeader::default()
        };
        assert_eq!(moscow.taken_at().unwrap().unix_timestamp(), 1689420600);

        let plus_five = VipsHeader {
            datetime: Some("2023:07:15 14:30:00".to_owned()),
            offset: Some("+05:00".to_owned()),
            ..VipsHeader::default()
        };
        assert_eq!(
            plus_five.taken_at().unwrap().unix_timestamp(),
            1689420600 - 7200
        );

        assert!(parse_exif_datetime("мусор").is_none());
        assert_eq!(
            parse_offset("+03:00"),
            Some(UtcOffset::from_hms(3, 0, 0).unwrap())
        );
        assert_eq!(
            parse_offset("-0530"),
            Some(UtcOffset::from_hms(-5, -30, 0).unwrap())
        );
        assert_eq!(parse_offset("Z"), Some(UtcOffset::UTC));
        assert_eq!(parse_offset("не пояс"), None);
    }

    #[test]
    fn media_time_formats() {
        assert_eq!(
            parse_media_time("2024-05-01T12:34:56.000000Z")
                .unwrap()
                .unix_timestamp(),
            1714566896
        );
        assert_eq!(
            parse_media_time("2024-05-01T15:34:56+0300")
                .unwrap()
                .unix_timestamp(),
            1714566896
        );
        assert_eq!(
            parse_media_time("2024-05-01 15:34:56")
                .unwrap()
                .unix_timestamp(),
            1714566896
        );
        assert!(parse_media_time("N/A").is_none());
        assert!(parse_media_time("").is_none());
    }

    #[test]
    fn range_parsing() {
        assert_eq!(parse_range("bytes=0-9", 100), WantedRange::Part(0..10));
        assert_eq!(parse_range("bytes=10-", 100), WantedRange::Part(10..100));
        assert_eq!(parse_range("bytes=-5", 100), WantedRange::Part(95..100));
        assert_eq!(parse_range("bytes=0-200", 100), WantedRange::Part(0..100));
        assert_eq!(parse_range("bytes=0-9,20-29", 100), WantedRange::Whole);
        assert_eq!(parse_range("items=0-1", 100), WantedRange::Whole);
        assert_eq!(parse_range("bytes=5-2", 100), WantedRange::Unsatisfiable);
        assert_eq!(parse_range("bytes=abc", 100), WantedRange::Unsatisfiable);
        assert_eq!(
            parse_range("bytes=200-300", 100),
            WantedRange::Unsatisfiable
        );
        assert_eq!(parse_range("bytes=-0", 100), WantedRange::Unsatisfiable);
        assert_eq!(parse_range("bytes=0-", 0), WantedRange::Unsatisfiable);
    }

    #[test]
    fn probe_h264_aac_plays_without_copy() {
        let json = r#"{
            "streams": [
                {"codec_type": "video", "codec_name": "h264", "width": 320, "height": 240,
                 "duration": "2.000000", "disposition": {"attached_pic": 0},
                 "tags": {"creation_time": "2024-05-01T12:34:56.000000Z"}},
                {"codec_type": "audio", "codec_name": "aac", "duration": "2.000000"}
            ],
            "format": {"format_name": "mov,mp4,m4a,3gp,3g2,mj2", "duration": "2.000000"}
        }"#;
        let probe = parse_probe(json).unwrap();
        let video = probe.video.as_ref().unwrap();
        assert_eq!(video.codec, "h264");
        assert_eq!((video.width, video.height), (320, 240));
        assert!(!probe.needs_light());
        assert_eq!(probe.duration_ms, Some(2000));
        assert_eq!(probe.format_duration_ms, Some(2000));
        assert_eq!(probe.taken_at.unwrap().unix_timestamp(), 1714566896);
    }

    #[test]
    fn probe_hevc_needs_copy() {
        let json = r#"{
            "streams": [{"codec_type": "video", "codec_name": "hevc", "width": 1920, "height": 1080}],
            "format": {"format_name": "mp4", "duration": "10.0"}
        }"#;
        assert!(parse_probe(json).unwrap().needs_light());

        let silent = r#"{
            "streams": [{"codec_type": "video", "codec_name": "h264", "width": 10, "height": 10}],
            "format": {"format_name": "mov,mp4,m4a,3gp,3g2,mj2"}
        }"#;
        assert!(!parse_probe(silent).unwrap().needs_light());

        let mp3 = r#"{
            "streams": [
                {"codec_type": "video", "codec_name": "h264", "width": 10, "height": 10},
                {"codec_type": "audio", "codec_name": "mp3"}
            ],
            "format": {"format_name": "mov,mp4,m4a,3gp,3g2,mj2"}
        }"#;
        assert!(parse_probe(mp3).unwrap().needs_light());
    }

    #[test]
    fn probe_rotation_swaps_sides() {
        let json = r#"{
            "streams": [{"codec_type": "video", "codec_name": "h264", "width": 1920, "height": 1080,
                         "side_data_list": [{"side_data_type": "Display Matrix", "rotation": -90}],
                         "disposition": {"attached_pic": 0}}],
            "format": {"format_name": "mp4"}
        }"#;
        let probe = parse_probe(json).unwrap();
        let video = probe.video.as_ref().unwrap();
        assert_eq!((video.width, video.height), (1080, 1920));

        let rotate_tag = r#"{
            "streams": [{"codec_type": "video", "codec_name": "h264", "width": 1920, "height": 1080,
                         "tags": {"rotate": "90"}}],
            "format": {"format_name": "mp4"}
        }"#;
        let probe = parse_probe(rotate_tag).unwrap();
        let video = probe.video.as_ref().unwrap();
        assert_eq!((video.width, video.height), (1080, 1920));
    }

    #[test]
    fn probe_cover_is_not_video() {
        let json = r#"{
            "streams": [
                {"codec_type": "video", "codec_name": "mjpeg", "width": 200, "height": 200,
                 "disposition": {"attached_pic": 1}},
                {"codec_type": "audio", "codec_name": "mp3"}
            ],
            "format": {"format_name": "mp3", "duration": "3.5"}
        }"#;
        let probe = parse_probe(json).unwrap();
        assert!(probe.video.is_none());
        assert_eq!(probe.audio, vec!["mp3".to_owned()]);
        assert_eq!(probe.format_duration_ms, Some(3500));
        assert!(probe.has_streams());
    }

    #[test]
    fn probe_image2_is_still_image() {
        let json = r#"{
            "streams": [{"codec_type": "video", "codec_name": "png", "width": 10, "height": 10}],
            "format": {"format_name": "image2"}
        }"#;
        let probe = parse_probe(json).unwrap();
        assert!(probe.still_image);
    }

    #[test]
    fn probe_duration_falls_back_to_stream() {
        let json = r#"{
            "streams": [{"codec_type": "video", "codec_name": "h264", "width": 10, "height": 10,
                         "duration": "4.25"}],
            "format": {"format_name": "mp4"}
        }"#;
        let probe = parse_probe(json).unwrap();
        assert_eq!(probe.format_duration_ms, None);
        assert_eq!(probe.duration_ms, Some(4250));
    }

    #[test]
    fn missing_programs_text() {
        let names: Vec<&str> = PROGRAMS.into_iter().map(|(_, name)| name).collect();
        let missing = missing_programs(|_| None);
        assert_eq!(missing, names);
        let error = check_programs(|_| None).unwrap_err().to_string();
        assert!(
            error.starts_with("Для превью «Диска» не хватает программ: "),
            "{error}"
        );
        for name in &names {
            assert!(error.contains(name), "{name} нет в тексте: {error}");
        }
        let same = programs_with(|_| None).err().unwrap().to_string();
        assert_eq!(
            error, same,
            "служба и проверка называют программы одинаково"
        );
        check_programs(|name| Some(PathBuf::from(name))).unwrap();
        let programs = programs_with(|name| Some(PathBuf::from(name))).unwrap();
        assert_eq!(programs.vips(), Path::new("vipsthumbnail"));
        assert_eq!(programs.header(), Path::new("vipsheader"));
        assert_eq!(programs.ffmpeg(), Path::new("ffmpeg"));
        assert_eq!(programs.ffprobe(), Path::new("ffprobe"));
        assert_eq!(programs.pdftoppm(), Path::new("pdftoppm"));
        let one =
            check_programs(|name| (name != "ffprobe").then_some(PathBuf::from(name))).unwrap_err();
        let text = one.to_string();
        assert!(text.contains("ffprobe"), "{text}");
        assert!(!text.contains("ffmpeg"), "{text}");
    }

    #[test]
    fn proxy_accepts_only_own_file() {
        let path = "/tok";
        let url = "http://127.0.0.1:1234/tok";
        assert!(own_target("/tok", path, url));
        assert!(own_target("http://127.0.0.1:1234/tok", path, url));
        assert!(!own_target("http://127.0.0.1:9999/secret.ts", path, url));
        assert!(!own_target("http://127.0.0.1:1234/other", path, url));
        assert!(!own_target("http://127.0.0.1:1234/tok?x=1", path, url));
        assert!(!own_target("https://example.com/tok", path, url));
        assert!(!own_target("/other", path, url));
    }

    #[test]
    fn full_storage_pauses_longer() {
        let full = anyhow::Error::new(StorageFull);
        assert_eq!(pause_after(&full), FULL_PAUSE);
        let other = anyhow!("другая беда");
        assert_eq!(pause_after(&other), PAUSE);
        assert!(disk_error(
            "av_interleaved_write_frame(): No space left on device"
        ));
        assert!(!disk_error("Invalid data found when processing input"));
    }

    #[tokio::test]
    async fn release_returns_both_queues_without_spending_try() {
        let (_test_db, db) = qubite_testkit::TestDb::migrated().await;
        let pool = db.pool().clone();
        let sha = [7u8; 32];
        sqlx::query(
            "INSERT INTO drive_blobs (sha256, size, look, light, look_tries, look_until) \
             VALUES ($1, 10, 'work', 'wait', 2, now() + interval '4 hours')",
        )
        .bind(sha.to_vec())
        .execute(&pool)
        .await
        .unwrap();

        let look = Job {
            sha: Sha256(sha),
            size: 10,
            tries: 2,
            queue: Queue::Look,
        };
        release(&pool, &look).await.unwrap();
        let row: (String, i32, bool, String) = sqlx::query_as(
            "SELECT look, look_tries::int, look_until IS NOT NULL, light \
             FROM drive_blobs WHERE sha256 = $1",
        )
        .bind(sha.to_vec())
        .fetch_one(&pool)
        .await
        .unwrap();
        assert_eq!(row, ("wait".to_owned(), 1, false, "wait".to_owned()));

        sqlx::query(
            "UPDATE drive_blobs SET look = 'done', light = 'wait', look_tries = 2, \
             look_until = now() + interval '4 hours' WHERE sha256 = $1",
        )
        .bind(sha.to_vec())
        .execute(&pool)
        .await
        .unwrap();
        let light = Job {
            sha: Sha256(sha),
            size: 10,
            tries: 2,
            queue: Queue::Light,
        };
        release(&pool, &light).await.unwrap();
        let row: (String, i32, bool, String) = sqlx::query_as(
            "SELECT look, look_tries::int, look_until IS NOT NULL, light \
             FROM drive_blobs WHERE sha256 = $1",
        )
        .bind(sha.to_vec())
        .fetch_one(&pool)
        .await
        .unwrap();
        assert_eq!(row, ("done".to_owned(), 1, false, "wait".to_owned()));
    }

    #[tokio::test]
    async fn source_refuses_foreign_proxy_target() {
        use tokio::{
            io::{AsyncReadExt, AsyncWriteExt},
            net::{TcpListener, TcpStream},
        };
        let listener = TcpListener::bind(("127.0.0.1", 0)).await.unwrap();
        let address = listener.local_addr().unwrap();
        let client = tokio::spawn(async move {
            let mut stream = TcpStream::connect(address).await.unwrap();
            stream
                .write_all(b"GET http://127.0.0.1:9/secret.ts HTTP/1.1\r\nHost: x\r\n\r\n")
                .await
                .unwrap();
            let mut answer = Vec::new();
            stream.read_to_end(&mut answer).await.unwrap();
            answer
        });
        let (stream, _) = listener.accept().await.unwrap();
        let store = Store::local(PathBuf::from("/nonexistent"));
        let refused = Mutex::new(None);
        answer_connection(
            stream,
            &store,
            Sha256([0; 32]),
            10,
            "/tok",
            "http://127.0.0.1:1/tok",
            &refused,
        )
        .await;
        let answer = client.await.unwrap();
        let text = String::from_utf8_lossy(&answer);
        assert!(text.starts_with("HTTP/1.1 404"), "{text}");
    }
}
