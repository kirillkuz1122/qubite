//! Служба превью «Диска» (T7): картинки, даты съёмки, кадры и лёгкие копии видео.
//!
//! Заготовки делают настоящие ffmpeg, vips и pdftoppm. Нет программ — тесты падают
//! тем же текстом, что и служба, а не пропускаются: без них проверять нечего.

use std::{
    path::{Path, PathBuf},
    process::Command,
    time::{Duration, SystemTime},
};

use axum::body::Bytes;
use qubite_objects::Sha256;
use qubite_server::drive::{
    Drive, media,
    store::{Part, Place, StoreError},
};
use qubite_testkit::TestDb;
use sqlx::PgPool;
use uuid::Uuid;

/// Временная папка на тест; в конце убирается.
struct Temp(PathBuf);

impl Temp {
    fn new(prefix: &str) -> Self {
        Self(std::env::temp_dir().join(format!("{prefix}-{}", Uuid::now_v7())))
    }
}

impl Drop for Temp {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

/// Все пять программ на месте? Если нет — падаем тем же текстом, что и служба.
fn tools() {
    if let Err(error) = media::check_programs(media::lookup_in_path) {
        panic!("{error}");
    }
}

/// Состояние строки `drive_blobs`.
#[derive(Debug, sqlx::FromRow)]
struct Blob {
    look: String,
    look_tries: i32,
    look_error: Option<String>,
    small: bool,
    large: bool,
    light: String,
    /// Стоит ли аренда `look_until`.
    leased: bool,
    width: Option<i32>,
    height: Option<i32>,
    duration_ms: Option<i64>,
    /// Секунды Unix.
    taken_at: Option<i64>,
}

struct Setup {
    _test_db: TestDb,
    pool: PgPool,
    _root: Temp,
    drive: Drive,
    fixtures: Temp,
}

impl Setup {
    async fn new() -> Self {
        let (test_db, db) = TestDb::migrated().await;
        let pool = db.pool().clone();
        let root = Temp::new("qubite-media");
        let drive = Drive::local(&root.0);
        let fixtures = Temp::new("qubite-media-work");
        std::fs::create_dir_all(&fixtures.0).unwrap();
        Self {
            _test_db: test_db,
            pool,
            _root: root,
            drive,
            fixtures,
        }
    }

    /// Положить байты в хранилище и поставить строку `drive_blobs` в очередь разбора.
    async fn blob(&self, bytes: &[u8]) -> Sha256 {
        let upload = Uuid::now_v7();
        self.drive
            .store
            .append(upload, 0, Bytes::copy_from_slice(bytes))
            .await
            .unwrap();
        let finished = self
            .drive
            .store
            .finish(upload, bytes.len() as u64)
            .await
            .unwrap();
        let sha = finished.sha().unwrap();
        sqlx::query("INSERT INTO drive_blobs (sha256, size) VALUES ($1, $2)")
            .bind(sha.0.to_vec())
            .bind(bytes.len() as i64)
            .execute(&self.pool)
            .await
            .unwrap();
        sha
    }

    /// Взять и сделать одну работу службы; `true` — работа была.
    async fn work(&self) -> bool {
        media::work_once(&self.pool, &self.drive).await.unwrap()
    }

    async fn row(&self, sha: Sha256) -> Blob {
        sqlx::query_as::<_, Blob>(
            "SELECT look, look_tries::int AS look_tries, look_error, small, large, light, \
             look_until IS NOT NULL AS leased, width, height, duration_ms, \
             EXTRACT(EPOCH FROM taken_at)::bigint AS taken_at \
             FROM drive_blobs WHERE sha256 = $1",
        )
        .bind(sha.0.to_vec())
        .fetch_one(&self.pool)
        .await
        .unwrap()
    }
}

async fn part_bytes(drive: &Drive, sha: Sha256, part: Part) -> Vec<u8> {
    let opened = drive
        .store
        .open(Place { sha256: sha, part }, None)
        .await
        .unwrap_or_else(|error| panic!("части {part:?} нет: {error}"));
    axum::body::to_bytes(opened.body, usize::MAX)
        .await
        .unwrap()
        .to_vec()
}

async fn part_missing(drive: &Drive, sha: Sha256, part: Part) -> bool {
    matches!(
        drive.store.open(Place { sha256: sha, part }, None).await,
        Err(StoreError::Missing)
    )
}

fn assert_webp(bytes: &[u8], what: &str) {
    assert!(bytes.len() >= 12, "{what}: слишком мало байт");
    assert_eq!(&bytes[..4], b"RIFF".as_slice(), "{what}: не RIFF");
    assert_eq!(&bytes[8..12], b"WEBP".as_slice(), "{what}: не WEBP");
}

/// Временная папка службы после работы пуста.
fn assert_cache_tmp_empty(drive: &Drive) {
    let tmp = drive.cache.join("tmp");
    let entries: Vec<_> = match std::fs::read_dir(&tmp) {
        Ok(dir) => dir
            .map(|entry| entry.unwrap().file_name().to_string_lossy().into_owned())
            .collect(),
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => Vec::new(),
        Err(error) => panic!("{}: {error}", tmp.display()),
    };
    assert!(entries.is_empty(), "временная папка не пуста: {entries:?}");
}

/// Запустить программу без оболочки; при ошибке — её текст.
fn run(mut command: Command, what: &str) -> Vec<u8> {
    let output = command
        .output()
        .unwrap_or_else(|error| panic!("{what}: программа не запустилась: {error}"));
    assert!(
        output.status.success(),
        "{what}: {}{}",
        String::from_utf8_lossy(&output.stdout),
        String::from_utf8_lossy(&output.stderr)
    );
    output.stdout
}

/// PNG или JPEG (по расширению имени) через ffmpeg.
fn make_image(work: &Path, name: &str, width: u32, height: u32) -> Vec<u8> {
    let path = work.join(name);
    let source = format!("testsrc=size={width}x{height}");
    let mut command = Command::new("ffmpeg");
    command.args([
        "-hide_banner",
        "-loglevel",
        "error",
        "-y",
        "-f",
        "lavfi",
        "-i",
        &source,
        "-frames:v",
        "1",
    ]);
    command.arg(&path);
    run(command, "ffmpeg картинка");
    std::fs::read(&path).unwrap()
}

/// HEIC из PNG: `vips copy`, а если сборка так не умеет — `vips heifsave`.
fn make_heic(work: &Path, png: &[u8], name: &str) -> Vec<u8> {
    let input = work.join("heic-source.png");
    std::fs::write(&input, png).unwrap();
    let output = work.join(name);
    let mut copy = Command::new("vips");
    copy.arg("copy").arg(&input).arg(&output);
    let first = copy
        .output()
        .unwrap_or_else(|error| panic!("vips не запустился: {error}"));
    if !first.status.success() {
        let mut save = Command::new("vips");
        save.arg("heifsave").arg(&input).arg(&output);
        let second = save
            .output()
            .unwrap_or_else(|error| panic!("vips не запустился: {error}"));
        assert!(
            second.status.success(),
            "vips не сделал HEIC: copy: {}; heifsave: {}",
            String::from_utf8_lossy(&first.stderr),
            String::from_utf8_lossy(&second.stderr)
        );
    }
    std::fs::read(&output).unwrap()
}

fn tiff_entry(out: &mut Vec<u8>, tag: u16, kind: u16, count: u32, value: u32) {
    out.extend_from_slice(&tag.to_le_bytes());
    out.extend_from_slice(&kind.to_le_bytes());
    out.extend_from_slice(&count.to_le_bytes());
    out.extend_from_slice(&value.to_le_bytes());
}

/// Вставить в JPEG после SOI сегмент APP1 с EXIF: Orientation=6 (поворот на 90°),
/// DateTimeOriginal=2023:07:15 14:30:00 и, если задано, OffsetTimeOriginal.
fn with_exif(jpeg: &[u8], offset: Option<&str>) -> Vec<u8> {
    assert!(jpeg.starts_with(&[0xff, 0xd8]), "не JPEG");
    const IFD0: u32 = 8;
    let exif_ifd: u32 = IFD0 + 2 + 2 * 12 + 4;
    let entries: u32 = if offset.is_some() { 2 } else { 1 };
    let date_at: u32 = exif_ifd + 2 + entries * 12 + 4;
    let offset_at: u32 = date_at + 20;
    let mut tiff = Vec::new();
    tiff.extend_from_slice(b"II\x2a\x00");
    tiff.extend_from_slice(&IFD0.to_le_bytes());
    // IFD0: поворот и ссылка на ExifIFD.
    tiff.extend_from_slice(&2u16.to_le_bytes());
    tiff_entry(&mut tiff, 0x0112, 3, 1, 6);
    tiff_entry(&mut tiff, 0x8769, 4, 1, exif_ifd);
    tiff.extend_from_slice(&0u32.to_le_bytes());
    // ExifIFD: дата съёмки и смещение часового пояса.
    tiff.extend_from_slice(&(entries as u16).to_le_bytes());
    tiff_entry(&mut tiff, 0x9003, 2, 20, date_at);
    if offset.is_some() {
        tiff_entry(&mut tiff, 0x9011, 2, 7, offset_at);
    }
    tiff.extend_from_slice(&0u32.to_le_bytes());
    tiff.extend_from_slice(b"2023:07:15 14:30:00\0");
    let expected = if let Some(offset) = offset {
        tiff.extend_from_slice(offset.as_bytes());
        tiff.push(0);
        offset_at + offset.len() as u32 + 1
    } else {
        offset_at
    };
    assert_eq!(tiff.len() as u32, expected);

    let payload = 6 + tiff.len();
    let mut out = Vec::with_capacity(jpeg.len() + 4 + payload);
    out.extend_from_slice(&jpeg[..2]);
    out.extend_from_slice(&[0xff, 0xe1]);
    out.extend_from_slice(&((payload + 2) as u16).to_be_bytes());
    out.extend_from_slice(b"Exif\0\0");
    out.extend_from_slice(&tiff);
    out.extend_from_slice(&jpeg[2..]);
    out
}

/// Минимальный одностраничный PDF 200x100 единиц.
fn minimal_pdf() -> Vec<u8> {
    let stream = "0.2 0.4 0.8 rg 10 10 180 80 re f\n";
    let objects = [
        "<< /Type /Catalog /Pages 2 0 R >>".to_owned(),
        "<< /Type /Pages /Kids [3 0 R] /Count 1 >>".to_owned(),
        "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 200 100] \
         /Resources << >> /Contents 4 0 R >>"
            .to_owned(),
        format!("<< /Length {} >>\nstream\n{stream}endstream", stream.len()),
    ];
    let mut pdf = b"%PDF-1.4\n".to_vec();
    let mut offsets = Vec::with_capacity(objects.len());
    for (index, body) in objects.iter().enumerate() {
        offsets.push(pdf.len());
        pdf.extend_from_slice(format!("{} 0 obj\n{body}\nendobj\n", index + 1).as_bytes());
    }
    let xref = pdf.len();
    pdf.extend_from_slice(format!("xref\n0 {}\n", objects.len() + 1).as_bytes());
    pdf.extend_from_slice(b"0000000000 65535 f \n");
    for offset in offsets {
        pdf.extend_from_slice(format!("{offset:010} 00000 n \n").as_bytes());
    }
    pdf.extend_from_slice(
        format!(
            "trailer\n<< /Size {} /Root 1 0 R >>\nstartxref\n{xref}\n%%EOF\n",
            objects.len() + 1
        )
        .as_bytes(),
    );
    pdf
}

/// Ролик testsrc 320x240, 10 кадров в секунду; звук и дата съёмки — по желанию.
fn make_video(
    work: &Path,
    name: &str,
    codec: &str,
    seconds: &str,
    sound: bool,
    creation_time: Option<&str>,
) -> Vec<u8> {
    make_video_sized(work, name, codec, seconds, sound, creation_time, "320x240")
}

/// То же, но с выбранным размером кадра.
fn make_video_sized(
    work: &Path,
    name: &str,
    codec: &str,
    seconds: &str,
    sound: bool,
    creation_time: Option<&str>,
    size: &str,
) -> Vec<u8> {
    let path = work.join(name);
    let picture = format!("testsrc=size={size}:rate=10:duration={seconds}");
    let mut command = Command::new("ffmpeg");
    command.args(["-hide_banner", "-loglevel", "error", "-y"]);
    command.args(["-f", "lavfi", "-i", &picture]);
    if sound {
        let tone = format!("sine=frequency=440:duration={seconds}");
        command.args(["-f", "lavfi", "-i", &tone]);
    }
    command.args(["-c:v", codec, "-pix_fmt", "yuv420p"]);
    if sound {
        command.args(["-c:a", "aac", "-shortest"]);
    }
    if let Some(value) = creation_time {
        let tag = format!("creation_time={value}");
        command.args(["-metadata", &tag]);
    }
    command.arg(&path);
    run(command, "ffmpeg видео");
    std::fs::read(&path).unwrap()
}

fn make_wav(work: &Path, name: &str, seconds: &str) -> Vec<u8> {
    let path = work.join(name);
    let tone = format!("sine=frequency=440:duration={seconds}");
    let mut command = Command::new("ffmpeg");
    command.args(["-hide_banner", "-loglevel", "error", "-y"]);
    command.args(["-f", "lavfi", "-i", &tone, "-c:a", "pcm_s16le"]);
    command.arg(&path);
    run(command, "ffmpeg звук");
    std::fs::read(&path).unwrap()
}

/// Поля файла по ffprobe.
fn probe(path: &Path) -> serde_json::Value {
    let mut command = Command::new("ffprobe");
    command.args([
        "-v",
        "error",
        "-print_format",
        "json",
        "-show_streams",
        "-show_format",
    ]);
    command.arg(path);
    serde_json::from_slice(&run(command, "ffprobe")).unwrap()
}

/// Поля файла по `vipsheader -a`: строки `ключ: значение`.
fn vips_header(path: &Path) -> String {
    let output = Command::new("vipsheader")
        .arg("-a")
        .arg(path)
        .output()
        .expect("vipsheader не запустился");
    assert!(
        output.status.success(),
        "vipsheader: {}",
        String::from_utf8_lossy(&output.stderr)
    );
    String::from_utf8_lossy(&output.stdout).into_owned()
}

#[tokio::test]
async fn images_get_small_and_large_where_needed() {
    tools();
    let setup = Setup::new().await;
    let work = &setup.fixtures.0;

    let png = make_image(work, "picture.png", 640, 320);
    let png_sha = setup.blob(&png).await;

    let jpeg = with_exif(&make_image(work, "photo.jpg", 160, 80), Some("+05:00"));
    let jpeg_sha = setup.blob(&jpeg).await;

    let plain_jpeg = with_exif(&make_image(work, "plain.jpg", 120, 60), None);
    let plain_jpeg_sha = setup.blob(&plain_jpeg).await;

    let heic = make_heic(work, &png, "photo.heic");
    let heic_sha = setup.blob(&heic).await;

    let pdf = minimal_pdf();
    let pdf_sha = setup.blob(&pdf).await;

    for _ in 0..5 {
        assert!(setup.work().await, "в очереди должна быть работа");
    }

    // PNG: только маленькая картинка, размеры как у файла.
    let row = setup.row(png_sha).await;
    assert_eq!(row.look, "done");
    assert_eq!(row.look_error, None);
    assert!(row.small);
    assert!(!row.large);
    assert_eq!(row.width, Some(640));
    assert_eq!(row.height, Some(320));
    assert_eq!(row.taken_at, None);
    assert_webp(
        &part_bytes(&setup.drive, png_sha, Part::Small).await,
        "PNG small",
    );
    assert!(part_missing(&setup.drive, png_sha, Part::Large).await);

    // JPEG: повёрнут по EXIF (80x160), смещение +05:00 разобрано, а не подменено московским.
    let row = setup.row(jpeg_sha).await;
    assert_eq!(row.look, "done");
    assert_eq!(row.look_error, None);
    assert!(row.small);
    assert!(!row.large);
    assert_eq!(row.width, Some(80));
    assert_eq!(row.height, Some(160));
    assert_eq!(row.taken_at, Some(1689413400));
    let small = part_bytes(&setup.drive, jpeg_sha, Part::Small).await;
    assert_webp(&small, "JPEG small");
    let small_path = work.join("jpeg-small.webp");
    std::fs::write(&small_path, &small).unwrap();
    let header = vips_header(&small_path);
    assert!(
        header.lines().any(|line| line.trim() == "width: 80"),
        "поворот не применён: {header}"
    );
    assert!(
        header.lines().any(|line| line.trim() == "height: 160"),
        "поворот не применён: {header}"
    );
    assert!(part_missing(&setup.drive, jpeg_sha, Part::Large).await);

    // JPEG без OffsetTimeOriginal: время считается московским (+03:00).
    let row = setup.row(plain_jpeg_sha).await;
    assert_eq!(row.look, "done");
    assert_eq!(row.look_error, None);
    assert_eq!(row.width, Some(60));
    assert_eq!(row.height, Some(120));
    assert_eq!(row.taken_at, Some(1689420600));
    assert_webp(
        &part_bytes(&setup.drive, plain_jpeg_sha, Part::Small).await,
        "JPEG без пояса",
    );

    // HEIC браузер сам не покажет: нужны и small, и large.
    let row = setup.row(heic_sha).await;
    assert_eq!(row.look, "done");
    assert_eq!(row.look_error, None);
    assert!(row.small);
    assert!(row.large);
    assert_eq!(row.width, Some(640));
    assert_eq!(row.height, Some(320));
    assert_webp(
        &part_bytes(&setup.drive, heic_sha, Part::Small).await,
        "HEIC small",
    );
    assert_webp(
        &part_bytes(&setup.drive, heic_sha, Part::Large).await,
        "HEIC large",
    );

    // PDF: первая страница в обеих картинках, размеры страницы известны.
    let row = setup.row(pdf_sha).await;
    assert_eq!(row.look, "done");
    assert_eq!(row.look_error, None);
    assert!(row.small);
    assert!(row.large);
    assert!(row.width.unwrap() > 0, "{:?}", row.width);
    assert!(row.height.unwrap() > 0, "{:?}", row.height);
    assert_webp(
        &part_bytes(&setup.drive, pdf_sha, Part::Small).await,
        "PDF small",
    );
    assert_webp(
        &part_bytes(&setup.drive, pdf_sha, Part::Large).await,
        "PDF large",
    );

    assert_cache_tmp_empty(&setup.drive);
}

#[tokio::test]
async fn h264_video_needs_no_light_copy() {
    tools();
    let setup = Setup::new().await;
    let work = &setup.fixtures.0;

    let clip = make_video(
        work,
        "clip.mp4",
        "libx264",
        "2",
        true,
        Some("2024-05-01T12:34:56Z"),
    );
    let sha = setup.blob(&clip).await;
    assert!(setup.work().await);
    let row = setup.row(sha).await;
    assert_eq!(row.look, "done");
    assert_eq!(row.look_error, None);
    assert!(row.small);
    assert!(!row.large);
    assert_eq!(row.light, "none");
    assert_eq!(row.width, Some(320));
    assert_eq!(row.height, Some(240));
    let duration = row.duration_ms.expect("длительность видео");
    assert!((duration - 2000).abs() <= 200, "длительность {duration}");
    assert_eq!(row.taken_at, Some(1714566896));
    assert_webp(
        &part_bytes(&setup.drive, sha, Part::Small).await,
        "кадр видео",
    );

    // H.264 без звука браузер тоже играет сам.
    let silent = make_video(work, "silent.mp4", "libx264", "1", false, None);
    let silent_sha = setup.blob(&silent).await;
    assert!(setup.work().await);
    let row = setup.row(silent_sha).await;
    assert_eq!(row.look, "done");
    assert!(row.small);
    assert_eq!(row.light, "none");
    assert_webp(
        &part_bytes(&setup.drive, silent_sha, Part::Small).await,
        "кадр видео без звука",
    );
}

#[tokio::test]
async fn other_video_gets_light_copy() {
    tools();
    let setup = Setup::new().await;
    let work = &setup.fixtures.0;

    let clip = make_video(work, "old.mp4", "mpeg4", "2", true, None);
    let sha = setup.blob(&clip).await;

    assert!(setup.work().await);
    let row = setup.row(sha).await;
    assert_eq!(row.look, "done");
    assert_eq!(row.look_error, None);
    assert!(row.small);
    assert_eq!(row.light, "wait");
    assert_webp(
        &part_bytes(&setup.drive, sha, Part::Small).await,
        "кадр видео",
    );

    assert!(setup.work().await);
    let row = setup.row(sha).await;
    assert_eq!(row.look, "done");
    assert_eq!(row.light, "done");

    // Лёгкая копия — MP4 с H.264 и AAC, не больше 1280x720.
    let light = part_bytes(&setup.drive, sha, Part::Light).await;
    let light_path = work.join("light-check.mp4");
    std::fs::write(&light_path, &light).unwrap();
    let info = probe(&light_path);
    let streams = info["streams"].as_array().expect("потоки ffprobe");
    let video = streams
        .iter()
        .find(|stream| stream["codec_type"] == "video")
        .expect("в копии нет потока видео");
    assert_eq!(video["codec_name"], "h264");
    let width = video["width"].as_i64().unwrap();
    let height = video["height"].as_i64().unwrap();
    assert!(width > 0 && width <= 1280, "ширина лёгкой копии {width}");
    assert!(height > 0 && height <= 720, "высота лёгкой копии {height}");
    let audio = streams
        .iter()
        .find(|stream| stream["codec_type"] == "audio")
        .expect("в копии нет потока звука");
    assert_eq!(audio["codec_name"], "aac");
    let container = &info["format"];
    let format_name = container["format_name"].as_str().unwrap();
    assert!(format_name.contains("mp4"), "контейнер {format_name}");
    let duration: f64 = container["duration"].as_str().unwrap().parse().unwrap();
    assert!(
        (duration - 2.0).abs() <= 0.5,
        "длительность лёгкой копии {duration}"
    );

    assert!(!setup.work().await, "очередь пуста");
}

#[tokio::test]
async fn audio_gets_duration_only() {
    tools();
    let setup = Setup::new().await;
    let wav = make_wav(&setup.fixtures.0, "note.wav", "1.5");
    let sha = setup.blob(&wav).await;

    assert!(setup.work().await);
    let row = setup.row(sha).await;
    assert_eq!(row.look, "done");
    assert_eq!(row.look_error, None);
    assert!(!row.small);
    assert!(!row.large);
    assert_eq!(row.light, "none");
    let duration = row.duration_ms.expect("длительность звука");
    assert!((duration - 1500).abs() <= 150, "длительность {duration}");
    assert!(part_missing(&setup.drive, sha, Part::Small).await);
    assert!(part_missing(&setup.drive, sha, Part::Light).await);
}

#[tokio::test]
async fn broken_file_errors_after_three_tries() {
    tools();
    let setup = Setup::new().await;

    let mut broken = vec![0xff, 0xd8, 0xff, 0xe0];
    broken.extend_from_slice(format!("мусор {}", Uuid::now_v7()).as_bytes());
    let sha = setup.blob(&broken).await;

    setup.work().await;
    let row = setup.row(sha).await;
    assert_eq!(row.look, "wait");
    assert_eq!(row.look_tries, 1);
    assert!(!row.small);

    setup.work().await;
    let row = setup.row(sha).await;
    assert_eq!(row.look, "wait");
    assert_eq!(row.look_tries, 2);
    assert!(!row.small);

    setup.work().await;
    let row = setup.row(sha).await;
    assert_eq!(row.look, "error");
    assert_eq!(row.look_tries, 3);
    let message = row.look_error.expect("причина ошибки");
    assert!(!message.is_empty());
    assert!(!row.small);

    assert!(!setup.work().await, "после ошибки работа не берётся");

    // Служба жива: следующий нормальный файл обрабатывается.
    let png = make_image(&setup.fixtures.0, "ok.png", 320, 200);
    let ok_sha = setup.blob(&png).await;
    assert!(setup.work().await);
    let row = setup.row(ok_sha).await;
    assert_eq!(row.look, "done");
    assert!(row.small);
    assert_webp(
        &part_bytes(&setup.drive, ok_sha, Part::Small).await,
        "small после ошибки",
    );
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn parallel_work_takes_different_jobs() {
    tools();
    let setup = Setup::new().await;
    let work = &setup.fixtures.0;
    let first_png = make_image(work, "a.png", 160, 120);
    let second_png = make_image(work, "b.png", 200, 150);
    let a = setup.blob(&first_png).await;
    let b = setup.blob(&second_png).await;

    let (first, second) = tokio::join!(
        media::work_once(&setup.pool, &setup.drive),
        media::work_once(&setup.pool, &setup.drive),
    );
    assert!(first.unwrap(), "первая служба без работы");
    assert!(second.unwrap(), "вторая служба без работы");

    for (sha, width, height) in [(a, 160, 120), (b, 200, 150)] {
        let row = setup.row(sha).await;
        assert_eq!(row.look, "done");
        assert_eq!(row.width, Some(width));
        assert_eq!(row.height, Some(height));
        assert!(row.small);
        assert_webp(&part_bytes(&setup.drive, sha, Part::Small).await, "small");
    }
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn parallel_work_with_single_job() {
    tools();
    let setup = Setup::new().await;
    let png = make_image(&setup.fixtures.0, "one.png", 180, 90);
    let sha = setup.blob(&png).await;

    let (first, second) = tokio::join!(
        media::work_once(&setup.pool, &setup.drive),
        media::work_once(&setup.pool, &setup.drive),
    );
    let taken = [first.unwrap(), second.unwrap()];
    assert_eq!(
        taken.iter().filter(|took| **took).count(),
        1,
        "работу должен взять ровно один: {taken:?}"
    );
    let row = setup.row(sha).await;
    assert_eq!(row.look, "done");
    assert!(row.small);
    assert_webp(&part_bytes(&setup.drive, sha, Part::Small).await, "small");
}

#[tokio::test]
async fn abandoned_lease_is_taken_again() {
    tools();
    let setup = Setup::new().await;
    let png = make_image(&setup.fixtures.0, "lease.png", 96, 64);
    let sha = setup.blob(&png).await;

    sqlx::query(
        "UPDATE drive_blobs SET look = 'work', look_until = now() + interval '10 minutes' \
         WHERE sha256 = $1",
    )
    .bind(sha.0.to_vec())
    .execute(&setup.pool)
    .await
    .unwrap();
    assert!(!setup.work().await, "живую аренду брать нельзя");
    let row = setup.row(sha).await;
    assert_eq!(row.look, "work");
    assert_eq!(row.look_tries, 0);
    assert!(!row.small);

    sqlx::query(
        "UPDATE drive_blobs SET look_until = now() - interval '1 minute' WHERE sha256 = $1",
    )
    .bind(sha.0.to_vec())
    .execute(&setup.pool)
    .await
    .unwrap();
    assert!(setup.work().await, "брошенную аренду нужно взять снова");
    let row = setup.row(sha).await;
    assert_eq!(row.look, "done");
    assert!(row.small);
    assert_webp(&part_bytes(&setup.drive, sha, Part::Small).await, "small");
}

#[tokio::test]
async fn portrait_video_keeps_tall_frame_in_light_copy() {
    tools();
    let setup = Setup::new().await;
    let work = &setup.fixtures.0;
    let clip = make_video_sized(work, "portrait.mp4", "mpeg4", "1", false, None, "1080x1920");
    let sha = setup.blob(&clip).await;

    assert!(setup.work().await);
    let row = setup.row(sha).await;
    assert_eq!(row.look, "done", "{:?}", row.look_error);
    assert_eq!(row.light, "wait");
    assert_eq!((row.width, row.height), (Some(1080), Some(1920)));
    assert_webp(
        &part_bytes(&setup.drive, sha, Part::Small).await,
        "кадр портретного видео",
    );

    assert!(setup.work().await);
    let row = setup.row(sha).await;
    assert_eq!(row.light, "done");
    let light = part_bytes(&setup.drive, sha, Part::Light).await;
    let light_path = work.join("portrait-light.mp4");
    std::fs::write(&light_path, &light).unwrap();
    let info = probe(&light_path);
    let streams = info["streams"].as_array().expect("потоки ffprobe");
    let video = streams
        .iter()
        .find(|stream| stream["codec_type"] == "video")
        .expect("в копии нет потока видео");
    assert_eq!(video["codec_name"], "h264");
    assert_eq!(
        (video["width"].as_i64(), video["height"].as_i64()),
        (Some(720), Some(1280)),
        "портретное видео должно вписываться в 720x1280"
    );
}

#[tokio::test]
async fn common_formats_still_get_frame_and_light_copy() {
    tools();
    let setup = Setup::new().await;
    let work = &setup.fixtures.0;
    let cases = [
        ("movie.mp4", "mpeg4"),
        ("movie.mov", "mpeg4"),
        ("movie.webm", "libvpx"),
        ("movie.avi", "mpeg4"),
        ("movie.ts", "mpeg2video"),
    ];
    for (index, (name, codec)) in cases.into_iter().enumerate() {
        let clip = make_video(work, name, codec, "1", false, None);
        let sha = setup.blob(&clip).await;

        assert!(setup.work().await, "{name}: нет работы разбора");
        let row = setup.row(sha).await;
        assert_eq!(row.look, "done", "{name}: {:?}", row.look_error);
        assert!(row.small, "{name}: нет кадра");
        assert_eq!(row.light, "wait", "{name}: должна быть лёгкая копия");
        assert_webp(
            &part_bytes(&setup.drive, sha, Part::Small).await,
            &format!("{name} small"),
        );

        assert!(setup.work().await, "{name}: нет работы лёгкой копии");
        let row = setup.row(sha).await;
        assert_eq!(row.light, "done", "{name}: лёгкая копия не вышла");
        let light = part_bytes(&setup.drive, sha, Part::Light).await;
        let light_path = work.join(format!("light-{index}.mp4"));
        std::fs::write(&light_path, &light).unwrap();
        let info = probe(&light_path);
        let streams = info["streams"].as_array().expect("потоки ffprobe");
        let video = streams
            .iter()
            .find(|stream| stream["codec_type"] == "video")
            .expect("в копии нет потока видео");
        assert_eq!(video["codec_name"], "h264", "{name}: не H.264");
    }
    assert!(!setup.work().await, "очередь пуста");
}

#[tokio::test]
async fn playlist_does_not_reach_other_addresses() {
    tools();
    let setup = Setup::new().await;
    let listener = tokio::net::TcpListener::bind(("127.0.0.1", 0))
        .await
        .unwrap();
    let address = listener.local_addr().unwrap();
    let playlist = format!(
        "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:10\n#EXTINF:10,\n\
         http://{address}/INTERNAL-SECRET.ts\n#EXT-X-ENDLIST\n"
    );
    let sha = setup.blob(playlist.as_bytes()).await;

    assert!(setup.work().await);
    let row = setup.row(sha).await;
    assert!(
        row.look == "none" || row.look == "error",
        "плейлист не должен разбираться как видео: {} {:?}",
        row.look,
        row.look_error
    );
    let hit = tokio::time::timeout(Duration::from_millis(200), listener.accept()).await;
    assert!(hit.is_err(), "служба сходила по ссылке из плейлиста");
}

#[tokio::test]
async fn environment_error_does_not_spend_tries() {
    tools();
    let mut setup = Setup::new().await;
    let png = make_image(&setup.fixtures.0, "env.png", 160, 120);
    let sha = setup.blob(&png).await;
    let cache = setup.drive.cache.clone();
    let blocker = setup.fixtures.0.join("not-a-dir");
    std::fs::write(&blocker, b"x").unwrap();
    setup.drive.cache = blocker;

    for _ in 0..4 {
        let error = media::work_once(&setup.pool, &setup.drive)
            .await
            .expect_err("сбой временной папки должен быть ошибкой окружения");
        let text = error.to_string();
        assert!(text.contains("сбой окружения"), "{text}");
        let row = setup.row(sha).await;
        assert_eq!(row.look, "wait", "работа должна вернуться в очередь");
        assert_eq!(row.look_tries, 0, "попытка не должна тратиться");
        assert_eq!(row.look_error, None);
    }

    setup.drive.cache = cache;
    assert!(setup.work().await);
    let row = setup.row(sha).await;
    assert_eq!(row.look, "done");
    assert!(row.small);
    assert_webp(&part_bytes(&setup.drive, sha, Part::Small).await, "small");
}

#[tokio::test]
async fn stale_temp_dirs_are_cleaned_on_serve_start() {
    tools();
    let setup = Setup::new().await;
    let tmp = setup.drive.cache.join("tmp");
    let old = tmp.join(format!("job-{}", Uuid::now_v7()));
    std::fs::create_dir_all(&old).unwrap();
    std::fs::write(old.join("light.mp4"), vec![0u8; 1024]).unwrap();
    let old_at = SystemTime::now() - Duration::from_secs(5 * 60 * 60);
    std::fs::File::open(&old)
        .unwrap()
        .set_modified(old_at)
        .unwrap();
    let fresh = tmp.join(format!("job-{}", Uuid::now_v7()));
    std::fs::create_dir_all(&fresh).unwrap();
    std::fs::write(fresh.join("light.mp4"), b"x").unwrap();

    media::serve(&setup.pool, &setup.drive, std::future::ready(()))
        .await
        .unwrap();
    assert!(!old.exists(), "старая временная папка не убрана");
    assert!(fresh.exists(), "свежую работу трогать нельзя");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn serve_does_not_block_look_on_light_and_releases_lease_on_stop() {
    tools();
    let setup = Setup::new().await;
    let work = &setup.fixtures.0;
    let clip = make_video_sized(work, "long.mp4", "mpeg4", "20", false, None, "1280x720");
    let video_sha = setup.blob(&clip).await;

    let (stop_tx, stop_rx) = tokio::sync::oneshot::channel::<()>();
    let serve = media::serve(&setup.pool, &setup.drive, async move {
        let _ = stop_rx.await;
    });
    let script = async {
        let deadline = tokio::time::Instant::now() + Duration::from_secs(15);
        loop {
            let row = setup.row(video_sha).await;
            assert_ne!(
                row.light, "done",
                "лёгкая копия успела закончиться до проверки"
            );
            if row.look == "done" && row.leased && row.light == "wait" {
                break;
            }
            assert!(
                tokio::time::Instant::now() < deadline,
                "лёгкая копия не началась: look={} light={} leased={}",
                row.look,
                row.light,
                row.leased
            );
            tokio::time::sleep(Duration::from_millis(5)).await;
        }

        let png = make_image(work, "during-light.png", 320, 200);
        let png_sha = setup.blob(&png).await;
        let deadline = tokio::time::Instant::now() + Duration::from_secs(2);
        loop {
            let row = setup.row(png_sha).await;
            if row.look == "done" {
                assert!(row.small);
                break;
            }
            assert!(
                tokio::time::Instant::now() < deadline,
                "фото ждёт конца перекодирования: look={} light={}",
                row.look,
                setup.row(video_sha).await.light
            );
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
        let video = setup.row(video_sha).await;
        assert_eq!(video.light, "wait", "перекодирование ещё идёт");
        stop_tx.send(()).unwrap();
    };
    let (served, ()) = tokio::join!(serve, script);
    served.unwrap();

    let row = setup.row(video_sha).await;
    assert_eq!(row.light, "wait", "после остановки копия ждёт службу");
    assert_eq!(
        row.look_tries, 0,
        "попытка за прерванную работу не тратится"
    );
    assert!(!row.leased, "аренда после остановки должна быть снята");
    assert_webp(
        &part_bytes(&setup.drive, video_sha, Part::Small).await,
        "кадр видео",
    );
    assert_cache_tmp_empty(&setup.drive);
}

#[test]
fn missing_programs_are_named() {
    let error = media::check_programs(|_| None).unwrap_err().to_string();
    let missing = media::missing_programs(|_| None);
    for name in [
        "vipsthumbnail",
        "vipsheader",
        "ffmpeg",
        "ffprobe",
        "pdftoppm",
    ] {
        assert!(missing.contains(&name), "в списке нет {name}: {missing:?}");
        assert!(error.contains(name), "в ошибке нет {name}: {error}");
    }
    assert_eq!(missing.len(), 5, "{missing:?}");

    let partial =
        media::missing_programs(|name| (name == "ffmpeg").then_some(PathBuf::from("ffmpeg")));
    assert!(!partial.contains(&"ffmpeg"), "{partial:?}");
    assert_eq!(partial.len(), 4, "{partial:?}");

    media::check_programs(|name| Some(PathBuf::from(name))).unwrap();

    let short = media::check_programs(|name| (name != "ffprobe").then_some(PathBuf::from(name)));
    let message = short.unwrap_err().to_string();
    assert!(message.contains("ffprobe"), "{message}");
}

/// Собрать минимальный валидный ZIP (метод Store) для проверки превью DOCX и архивов.
fn build_stored_zip(entries: &[(&str, &[u8])]) -> Vec<u8> {
    let mut out = Vec::new();
    let mut central = Vec::new();
    for (name, data) in entries {
        let offset = u32::try_from(out.len()).unwrap();
        let name_bytes = name.as_bytes();
        let name_len = u16::try_from(name_bytes.len()).unwrap();
        let size = u32::try_from(data.len()).unwrap();

        out.extend_from_slice(b"PK\x03\x04");
        out.extend_from_slice(&20u16.to_le_bytes());
        out.extend_from_slice(&0u16.to_le_bytes());
        out.extend_from_slice(&0u16.to_le_bytes());
        out.extend_from_slice(&0u16.to_le_bytes());
        out.extend_from_slice(&0u16.to_le_bytes());
        out.extend_from_slice(&0u32.to_le_bytes());
        out.extend_from_slice(&size.to_le_bytes());
        out.extend_from_slice(&size.to_le_bytes());
        out.extend_from_slice(&name_len.to_le_bytes());
        out.extend_from_slice(&0u16.to_le_bytes());
        out.extend_from_slice(name_bytes);
        out.extend_from_slice(data);

        central.extend_from_slice(b"PK\x01\x02");
        central.extend_from_slice(&20u16.to_le_bytes());
        central.extend_from_slice(&20u16.to_le_bytes());
        central.extend_from_slice(&0u16.to_le_bytes());
        central.extend_from_slice(&0u16.to_le_bytes());
        central.extend_from_slice(&0u16.to_le_bytes());
        central.extend_from_slice(&0u16.to_le_bytes());
        central.extend_from_slice(&0u32.to_le_bytes());
        central.extend_from_slice(&size.to_le_bytes());
        central.extend_from_slice(&size.to_le_bytes());
        central.extend_from_slice(&name_len.to_le_bytes());
        central.extend_from_slice(&0u16.to_le_bytes());
        central.extend_from_slice(&0u16.to_le_bytes());
        central.extend_from_slice(&0u16.to_le_bytes());
        central.extend_from_slice(&0u16.to_le_bytes());
        central.extend_from_slice(&0u32.to_le_bytes());
        central.extend_from_slice(&offset.to_le_bytes());
        central.extend_from_slice(name_bytes);
    }
    let cd_offset = u32::try_from(out.len()).unwrap();
    let cd_size = u32::try_from(central.len()).unwrap();
    let count = u16::try_from(entries.len()).unwrap();
    out.extend_from_slice(&central);
    out.extend_from_slice(b"PK\x05\x06");
    out.extend_from_slice(&0u16.to_le_bytes());
    out.extend_from_slice(&0u16.to_le_bytes());
    out.extend_from_slice(&count.to_le_bytes());
    out.extend_from_slice(&count.to_le_bytes());
    out.extend_from_slice(&cd_size.to_le_bytes());
    out.extend_from_slice(&cd_offset.to_le_bytes());
    out.extend_from_slice(&0u16.to_le_bytes());
    out
}

#[tokio::test]
async fn text_office_and_zip_get_small_previews() {
    tools();
    let setup = Setup::new().await;

    let text_sha = setup
        .blob(
            format!(
                "# Конспект {}\nПервая строка текста для карточки превью.\nВторая строка.",
                Uuid::now_v7()
            )
            .as_bytes(),
        )
        .await;
    let docx_xml = format!(
        r#"<?xml version="1.0" encoding="UTF-8"?><w:document><w:body><w:p><w:r><w:t>Отчёт {}</w:t></w:r></w:p><w:p><w:r><w:t>Итоги месяца и план работ</w:t></w:r></w:p></w:body></w:document>"#,
        Uuid::now_v7()
    );
    let docx = build_stored_zip(&[("word/document.xml", docx_xml.as_bytes())]);
    let docx_sha = setup.blob(&docx).await;
    let archive = build_stored_zip(&[("docs/readme.txt", b"hello"), ("images/cover.png", b"data")]);
    let zip_sha = setup.blob(&archive).await;
    let binary = [
        b"\x00\x01\x02\x03\x7f\xfe\xff\x00".as_slice(),
        Uuid::now_v7().as_bytes(),
    ]
    .concat();
    let bin_sha = setup.blob(&binary).await;

    for _ in 0..4 {
        assert!(setup.work().await);
    }

    for (label, sha) in [("текст", text_sha), ("DOCX", docx_sha), ("ZIP", zip_sha)] {
        let row = setup.row(sha).await;
        assert_eq!(row.look, "done", "{label}: {:?}", row.look_error);
        assert!(row.small, "{label} без small");
        assert!(!row.large, "{label} не должен делать large");
        assert_webp(&part_bytes(&setup.drive, sha, Part::Small).await, label);
    }

    let bin_row = setup.row(bin_sha).await;
    assert_eq!(bin_row.look, "none");
    assert!(!bin_row.small);
    assert!(part_missing(&setup.drive, bin_sha, Part::Small).await);
}
