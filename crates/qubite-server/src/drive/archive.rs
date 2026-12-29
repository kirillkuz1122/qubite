//! Несколько файлов или папка одним ZIP. Архив пишется прямо в ответ: ни целиком в память, ни
//! на диск он не попадает. Без сжатия — фото и видео уже сжаты.

use std::{
    collections::{HashMap, HashSet},
    io,
};

use axum::{
    body::{Body, Bytes},
    extract::{Query, State},
    http::{HeaderValue, header},
    response::Response,
};
use futures_util::StreamExt;
use qubite_objects::Sha256;
use qubite_policy::Read;
use serde::Deserialize;
use time::OffsetDateTime;
use tokio::sync::mpsc;
use utoipa::IntoParams;
use uuid::Uuid;

use super::{ApiErrorBody, MODULE, db_error, invalid, not_found, store::Place, store_error};
use crate::{
    AppState,
    auth::{ApiError, Authenticated},
    modules::authorize,
};

/// Больше за раз не скачивать: длинный адрес не проходит через прокси и не влезает в логи.
const MAX_ROOTS: usize = 200;
/// Кусок, с которым архив уходит в ответ.
const FLUSH_AT: usize = 64 * 1024;
/// Сколько кусков архива может ждать в очереди.
const QUEUE: usize = 8;

const SIG_LOCAL: u32 = 0x0403_4b50;
const SIG_CENTRAL: u32 = 0x0201_4b50;
const SIG_END: u32 = 0x0605_4b50;
const SIG_ZIP64_END: u32 = 0x0606_4b50;
const SIG_ZIP64_LOCATOR: u32 = 0x0706_4b50;
const SIG_DESCRIPTOR: u32 = 0x0807_4b50;
/// Имена в UTF-8.
const FLAG_UTF8: u16 = 0x0800;
/// CRC и размеры идут после данных (data descriptor).
const FLAG_DESCRIPTOR: u16 = 0x0008;
const METHOD_STORE: u16 = 0;
const VERSION_PLAIN: u16 = 20;
const VERSION_ZIP64: u16 = 45;
/// С этого размера поле в 32 бита не помещается и нужен Zip64.
const ZIP32_MAX: u64 = 0xFFFF_FFFF;
const ZIP16_MAX: u64 = 0xFFFF;
/// Права файлов и папок в поле внешних атрибутов Unix.
const MODE_FILE: u32 = 0o100_644;
const MODE_FOLDER: u32 = 0o040_755;

#[derive(Debug, Deserialize, IntoParams)]
#[into_params(parameter_in = Query)]
pub struct ArchiveQuery {
    /// ID файлов и папок через запятую.
    pub ids: String,
}

/// Скачать выбранное одним ZIP.
#[utoipa::path(get, path = "/api/v1/drive/archive", tag = "drive", operation_id = "drive_archive", params(ArchiveQuery),
    responses(
        (status = 200, description = "Архив", content_type = "application/zip", body = Vec<u8>),
        (status = 404, description = "Чего-то из списка нет или оно чужое", body = ApiErrorBody),
        (status = 503, description = "`storage_offline`: хранилище не отвечает", body = ApiErrorBody),
    ))]
pub async fn archive(
    State(state): State<AppState>,
    session: Authenticated,
    Query(query): Query<ArchiveQuery>,
) -> Result<Response, ApiError> {
    authorize::<Read>(&state, &session, MODULE).await?;
    let mut ids = Vec::new();
    for part in query.ids.split(',') {
        let part = part.trim();
        if part.is_empty() {
            continue;
        }
        let id = Uuid::parse_str(part).map_err(|_| invalid("В списке есть неверный ID"))?;
        if !ids.contains(&id) {
            ids.push(id);
        }
    }
    if ids.is_empty() {
        return Err(invalid("Нечего скачивать"));
    }
    if ids.len() > MAX_ROOTS {
        return Err(invalid("За раз можно скачать не больше 200 файлов и папок"));
    }
    let roots: Vec<RootRow> = sqlx::query_as(
        "SELECT id, kind, name FROM drive_items \
         WHERE id = ANY($1) AND owner_id = $2 AND trashed_at IS NULL",
    )
    .bind(&ids)
    .bind(session.0.account_id)
    .fetch_all(state.db.pool())
    .await
    .map_err(db_error)?;
    if roots.len() != ids.len() {
        return Err(not_found());
    }
    let name = match (ids.as_slice(), roots.iter().find(|row| row.id == ids[0])) {
        ([_], Some(row)) if row.kind == "folder" => row.name.clone(),
        _ => format!("Диск {}", today()),
    };
    send_archive(&state, &ids, &name).await
}

#[derive(sqlx::FromRow)]
struct RootRow {
    id: Uuid,
    kind: String,
    name: String,
}

/// Сегодняшняя дата по UTC: `2026-12-27`.
fn today() -> String {
    let date = OffsetDateTime::now_utc().date();
    format!(
        "{:04}-{:02}-{:02}",
        date.year(),
        u8::from(date.month()),
        date.day()
    )
}

/// Архив из живых файлов и папок `roots` под именем `name`.zip. Права уже проверены.
pub(super) async fn send_archive(
    state: &AppState,
    roots: &[Uuid],
    name: &str,
) -> Result<Response, ApiError> {
    let rows = load_tree(state, roots).await?;
    let entries = plan(rows, roots.len())?;
    // Если хранилище лежит уже сейчас, человек должен увидеть 503, а не оборванный ZIP.
    if entries.iter().any(|item| !item.folder) {
        state.drive.store.space().await.map_err(store_error)?;
    }
    let (tx, rx) = mpsc::channel::<Result<Bytes, io::Error>>(QUEUE);
    let worker = state.clone();
    tokio::spawn(async move {
        if let Err(error) = write_archive(&worker, entries, &tx).await {
            match error {
                ArchiveError::Gone => {}
                ArchiveError::Broken { name, why } => {
                    tracing::error!(%name, %why, "Диск: архив оборван");
                    let _ = tx
                        .send(Err(io::Error::other(format!("{name}: {why}"))))
                        .await;
                }
            }
        }
    });
    let stream = futures_util::stream::unfold(rx, |mut rx| async move {
        rx.recv().await.map(|chunk| (chunk, rx))
    });
    let disposition = content_disposition(&format!("{name}.zip"));
    let mut response = Response::new(Body::from_stream(stream));
    let headers = response.headers_mut();
    headers.insert(
        header::CONTENT_TYPE,
        HeaderValue::from_static("application/zip"),
    );
    headers.insert(
        header::CONTENT_DISPOSITION,
        HeaderValue::from_str(&disposition).map_err(|_| ApiError::internal())?,
    );
    headers.insert(
        header::CACHE_CONTROL,
        HeaderValue::from_static("private, no-store"),
    );
    headers.insert(
        header::X_CONTENT_TYPE_OPTIONS,
        HeaderValue::from_static("nosniff"),
    );
    headers.insert(
        header::CONTENT_SECURITY_POLICY,
        HeaderValue::from_static("default-src 'none'; sandbox"),
    );
    Ok(response)
}

/// Строка дерева: сам выбранный элемент и всё живое внутри него.
#[derive(sqlx::FromRow)]
struct TreeRow {
    id: Uuid,
    parent_id: Option<Uuid>,
    kind: String,
    name: String,
    size: i64,
    modified_at: OffsetDateTime,
    sha256: Option<Vec<u8>>,
    root_ord: i64,
    rel_path: String,
}

/// Всё дерево выбранных элементов одним рекурсивным запросом. Пути — от выбранного. Порядок — по
/// байтам пути: папка всегда раньше своего содержимого, на каком бы языке ни сортировала база.
async fn load_tree(state: &AppState, roots: &[Uuid]) -> Result<Vec<TreeRow>, ApiError> {
    sqlx::query_as(
        "WITH RECURSIVE tree AS ( \
             SELECT i.id, i.parent_id, i.kind, i.name, i.size, i.modified_at, i.sha256, \
                 i.owner_id, \
                 r.ord AS root_ord, ''::text AS rel_path \
             FROM unnest($1::uuid[]) WITH ORDINALITY AS r(id, ord) \
             JOIN drive_items i ON i.id = r.id AND i.trashed_at IS NULL \
             UNION ALL \
             SELECT c.id, c.parent_id, c.kind, c.name, c.size, c.modified_at, c.sha256, \
                 c.owner_id, \
                 t.root_ord, \
                 CASE WHEN t.rel_path = '' THEN c.name ELSE t.rel_path || '/' || c.name END \
             FROM tree t \
             JOIN drive_items c ON c.parent_id = t.id AND c.trashed_at IS NULL \
                 AND c.owner_id = t.owner_id \
             WHERE t.kind = 'folder' \
         ) \
         SELECT id, parent_id, kind, name, size, modified_at, sha256, root_ord, rel_path \
         FROM tree ORDER BY root_ord, rel_path COLLATE \"C\"",
    )
    .bind(roots)
    .fetch_all(state.db.pool())
    .await
    .map_err(db_error)
}

/// Что положить в архив: путь внутри него и откуда брать байты.
struct Planned {
    /// У папки на конце `/`.
    name: String,
    folder: bool,
    size: u64,
    modified_at: OffsetDateTime,
    sha256: Option<Sha256>,
}

/// Пути в архиве от корня. На каждом уровне имена разные и на Windows: `a\b.txt` и `a_b.txt`, `Ёж`
/// и `ёж` распаковались бы один поверх другого, поэтому второй становится «имя (2)».
/// Выбранное, что уже лежит внутри другой выбранной папки, второй раз не кладём.
fn plan(rows: Vec<TreeRow>, root_count: usize) -> Result<Vec<Planned>, ApiError> {
    let nested: HashSet<Uuid> = rows
        .iter()
        .filter(|row| !row.rel_path.is_empty())
        .map(|row| row.id)
        .collect();
    let (skipped, kept): (Vec<&TreeRow>, Vec<&TreeRow>) = rows
        .iter()
        .filter(|row| row.rel_path.is_empty())
        .partition(|row| nested.contains(&row.id));
    // Каждый выбранный корень должен быть жив: либо в архиве, либо внутри другого выбранного.
    if kept.len() + skipped.len() != root_count {
        return Err(not_found());
    }
    let skipped: HashSet<i64> = skipped.iter().map(|row| row.root_ord).collect();
    // Путь каждой папки и занятые в ней имена; `None` — корень архива.
    let mut places: HashMap<(i64, Uuid), String> = HashMap::new();
    let mut used: HashMap<Option<(i64, Uuid)>, HashSet<String>> = HashMap::new();
    let mut entries = Vec::with_capacity(rows.len());
    // Папка идёт раньше своего содержимого: её путь — начало их путей.
    for row in rows {
        if skipped.contains(&row.root_ord) {
            continue;
        }
        let folder = row.kind == "folder";
        let within = match row.parent_id {
            Some(parent) if !row.rel_path.is_empty() => Some((row.root_ord, parent)),
            _ => None,
        };
        let name = unique_name(
            &zip_safe(&row.name),
            folder,
            used.entry(within).or_default(),
        );
        let path = match within {
            Some(place) => {
                let base = places.get(&place).ok_or_else(ApiError::internal)?;
                format!("{base}/{name}")
            }
            None => name,
        };
        if folder {
            places.insert((row.root_ord, row.id), path.clone());
        }
        let name = if folder { format!("{path}/") } else { path };
        if name.len() > usize::from(u16::MAX) {
            return Err(invalid("Слишком длинный путь в папке"));
        }
        let (size, sha256) = if folder {
            (0, None)
        } else {
            let bytes = row.sha256.ok_or_else(ApiError::internal)?;
            let sha =
                Sha256(<[u8; 32]>::try_from(bytes.as_slice()).map_err(|_| ApiError::internal())?);
            let size = u64::try_from(row.size).map_err(|_| ApiError::internal())?;
            (size, Some(sha))
        };
        entries.push(Planned {
            name,
            folder,
            size,
            modified_at: row.modified_at,
            sha256,
        });
    }
    Ok(entries)
}

/// Обратный слэш на Windows — разделитель пути; в архиве заменяем его, чтобы не выйти из папки.
fn zip_safe(name: &str) -> String {
    name.replace('\\', "_")
}

/// Имя внутри одной папки архива; тёзкам — « (2)» перед расширением. Регистр не различаем.
fn unique_name(name: &str, folder: bool, used: &mut HashSet<String>) -> String {
    if used.insert(name.to_lowercase()) {
        return name.to_owned();
    }
    let mut number = 2u32;
    loop {
        let candidate = numbered(name, folder, number);
        if used.insert(candidate.to_lowercase()) {
            return candidate;
        }
        number = number.wrapping_add(1);
    }
}

/// «имя (2)»; у файла номер перед расширением.
fn numbered(name: &str, folder: bool, number: u32) -> String {
    if !folder && let Some((stem, ext)) = split_ext(name) {
        return format!("{stem} ({number}).{ext}");
    }
    format!("{name} ({number})")
}

fn split_ext(name: &str) -> Option<(&str, &str)> {
    let dot = name.rfind('.')?;
    if dot == 0 || dot + 1 == name.len() {
        return None;
    }
    Some((&name[..dot], &name[dot + 1..]))
}

/// Запись в центральном каталоге архива.
struct CentralEntry {
    name: String,
    folder: bool,
    modified_at: OffsetDateTime,
    crc: u32,
    size: u64,
    offset: u64,
}

/// Почему перестали писать архив.
enum ArchiveError {
    /// Клиент закрыл ответ — писать больше некуда.
    Gone,
    /// Не дочитали файл: имя и причина уходят в лог.
    Broken { name: String, why: String },
}

/// Куски архива по мере готовности уходят в тело ответа.
struct Out {
    tx: mpsc::Sender<Result<Bytes, io::Error>>,
    buf: Vec<u8>,
    /// Сколько байт архива уже записано.
    offset: u64,
}

impl Out {
    async fn write(&mut self, bytes: &[u8]) -> Result<(), ArchiveError> {
        self.offset += bytes.len() as u64;
        self.buf.extend_from_slice(bytes);
        if self.buf.len() >= FLUSH_AT {
            self.send().await?;
        }
        Ok(())
    }

    async fn send(&mut self) -> Result<(), ArchiveError> {
        if self.buf.is_empty() {
            return Ok(());
        }
        let chunk = std::mem::take(&mut self.buf);
        self.tx
            .send(Ok(Bytes::from(chunk)))
            .await
            .map_err(|_| ArchiveError::Gone)
    }
}

/// Пишем заголовки и байты файлов по очереди; один кусок чтения в памяти.
async fn write_archive(
    state: &AppState,
    entries: Vec<Planned>,
    tx: &mpsc::Sender<Result<Bytes, io::Error>>,
) -> Result<(), ArchiveError> {
    let mut out = Out {
        tx: tx.clone(),
        buf: Vec::with_capacity(FLUSH_AT),
        offset: 0,
    };
    let mut directory = Vec::with_capacity(entries.len());
    for item in entries {
        let offset = out.offset;
        if item.folder {
            let header = local_header(&item.name, true, item.modified_at, 0);
            out.write(&header).await?;
            directory.push(CentralEntry {
                name: item.name,
                folder: true,
                modified_at: item.modified_at,
                crc: 0,
                size: 0,
                offset,
            });
            continue;
        }
        let Some(sha) = item.sha256 else {
            return Err(ArchiveError::Broken {
                name: item.name,
                why: "у файла нет содержимого".into(),
            });
        };
        let header = local_header(&item.name, false, item.modified_at, item.size);
        out.write(&header).await?;
        let opened = state
            .drive
            .store
            .open(Place::whole(sha), None)
            .await
            .map_err(|error| ArchiveError::Broken {
                name: item.name.clone(),
                why: error.to_string(),
            })?;
        if opened.size != item.size {
            return Err(ArchiveError::Broken {
                name: item.name,
                why: format!("в хранилище {} байт, а в списке {}", opened.size, item.size),
            });
        }
        let mut stream = opened.body.into_data_stream();
        let mut crc = 0u32;
        let mut written = 0u64;
        while let Some(chunk) = stream.next().await {
            let chunk = chunk.map_err(|error| ArchiveError::Broken {
                name: item.name.clone(),
                why: error.to_string(),
            })?;
            crc = crc32(crc, &chunk);
            written += chunk.len() as u64;
            if written > item.size {
                return Err(ArchiveError::Broken {
                    name: item.name,
                    why: "файл оказался длиннее, чем в списке".into(),
                });
            }
            out.write(&chunk).await?;
        }
        if written != item.size {
            return Err(ArchiveError::Broken {
                name: item.name,
                why: format!("пришло {written} байт из {}", item.size),
            });
        }
        let tail = data_descriptor(crc, written, written >= ZIP32_MAX);
        out.write(&tail).await?;
        directory.push(CentralEntry {
            name: item.name,
            folder: false,
            modified_at: item.modified_at,
            crc,
            size: written,
            offset,
        });
    }
    let cd_offset = out.offset;
    let mut cd_size = 0u64;
    for entry in &directory {
        let header = central_header(entry);
        cd_size += header.len() as u64;
        out.write(&header).await?;
    }
    let end = end_records(directory.len() as u64, cd_size, cd_offset);
    out.write(&end).await?;
    out.send().await?;
    Ok(())
}

// ---------------------------------------------------------------- формат ZIP

fn push_u16(out: &mut Vec<u8>, value: u16) {
    out.extend_from_slice(&value.to_le_bytes());
}

fn push_u32(out: &mut Vec<u8>, value: u32) {
    out.extend_from_slice(&value.to_le_bytes());
}

fn push_u64(out: &mut Vec<u8>, value: u64) {
    out.extend_from_slice(&value.to_le_bytes());
}

/// Дата и время файла в виде DOS: год отсчитывается от 1980-го, секунды — через две.
fn dos_datetime(at: OffsetDateTime) -> (u16, u16) {
    let year = at.year().clamp(1980, 2107);
    let date =
        ((year - 1980) as u16) << 9 | u16::from(u8::from(at.month())) << 5 | u16::from(at.day());
    let time =
        u16::from(at.hour()) << 11 | u16::from(at.minute()) << 5 | u16::from(at.second()) >> 1;
    (time, date)
}

/// Поле 0x5455: время изменения файла по Unix.
fn unix_time_extra(at: OffsetDateTime) -> [u8; 9] {
    let mtime = at.unix_timestamp().clamp(0, i64::from(u32::MAX)) as u32;
    let mut extra = [0u8; 9];
    extra[0..2].copy_from_slice(&0x5455u16.to_le_bytes());
    extra[2..4].copy_from_slice(&5u16.to_le_bytes());
    extra[4] = 1;
    extra[5..9].copy_from_slice(&mtime.to_le_bytes());
    extra
}

/// Заголовок файла перед его байтами. У файлов CRC и размеры идут в хвосте.
fn local_header(
    name: &str,
    folder: bool,
    modified_at: OffsetDateTime,
    declared_size: u64,
) -> Vec<u8> {
    let zip64 = !folder && declared_size >= ZIP32_MAX;
    let flags = FLAG_UTF8 | if folder { 0 } else { FLAG_DESCRIPTOR };
    let (time, date) = dos_datetime(modified_at);
    let mut extra = Vec::with_capacity(29);
    extra.extend_from_slice(&unix_time_extra(modified_at));
    if zip64 {
        extra.extend_from_slice(&1u16.to_le_bytes());
        extra.extend_from_slice(&16u16.to_le_bytes());
        extra.extend_from_slice(&declared_size.to_le_bytes());
        extra.extend_from_slice(&declared_size.to_le_bytes());
    }
    let name = name.as_bytes();
    let mut out = Vec::with_capacity(30 + name.len() + extra.len());
    push_u32(&mut out, SIG_LOCAL);
    push_u16(&mut out, if zip64 { VERSION_ZIP64 } else { VERSION_PLAIN });
    push_u16(&mut out, flags);
    push_u16(&mut out, METHOD_STORE);
    push_u16(&mut out, time);
    push_u16(&mut out, date);
    push_u32(&mut out, 0);
    let size32 = if zip64 { u32::MAX } else { 0 };
    push_u32(&mut out, size32);
    push_u32(&mut out, size32);
    push_u16(&mut out, name.len() as u16);
    push_u16(&mut out, extra.len() as u16);
    out.extend_from_slice(name);
    out.extend_from_slice(&extra);
    out
}

/// Хвост файла: CRC и настоящие размеры.
fn data_descriptor(crc: u32, size: u64, zip64: bool) -> Vec<u8> {
    let mut out = Vec::with_capacity(if zip64 { 24 } else { 16 });
    push_u32(&mut out, SIG_DESCRIPTOR);
    push_u32(&mut out, crc);
    if zip64 {
        push_u64(&mut out, size);
        push_u64(&mut out, size);
    } else {
        push_u32(&mut out, size as u32);
        push_u32(&mut out, size as u32);
    }
    out
}

/// Запись центрального каталога.
fn central_header(entry: &CentralEntry) -> Vec<u8> {
    let size64 = !entry.folder && entry.size >= ZIP32_MAX;
    let offset64 = entry.offset >= ZIP32_MAX;
    let zip64 = size64 || offset64;
    let flags = FLAG_UTF8 | if entry.folder { 0 } else { FLAG_DESCRIPTOR };
    let (time, date) = dos_datetime(entry.modified_at);
    let mut extra = Vec::with_capacity(33);
    extra.extend_from_slice(&unix_time_extra(entry.modified_at));
    if zip64 {
        let mut fields = Vec::with_capacity(24);
        if size64 {
            fields.extend_from_slice(&entry.size.to_le_bytes());
            fields.extend_from_slice(&entry.size.to_le_bytes());
        }
        if offset64 {
            fields.extend_from_slice(&entry.offset.to_le_bytes());
        }
        extra.extend_from_slice(&1u16.to_le_bytes());
        extra.extend_from_slice(&(fields.len() as u16).to_le_bytes());
        extra.extend_from_slice(&fields);
    }
    let mode = if entry.folder { MODE_FOLDER } else { MODE_FILE };
    let external = (mode << 16) | if entry.folder { 0x10 } else { 0 };
    let version = if zip64 { VERSION_ZIP64 } else { VERSION_PLAIN };
    let name = entry.name.as_bytes();
    let mut out = Vec::with_capacity(46 + name.len() + extra.len());
    push_u32(&mut out, SIG_CENTRAL);
    push_u16(&mut out, (3u16 << 8) | version);
    push_u16(&mut out, version);
    push_u16(&mut out, flags);
    push_u16(&mut out, METHOD_STORE);
    push_u16(&mut out, time);
    push_u16(&mut out, date);
    push_u32(&mut out, entry.crc);
    let size32 = if size64 { u32::MAX } else { entry.size as u32 };
    push_u32(&mut out, size32);
    push_u32(&mut out, size32);
    push_u16(&mut out, name.len() as u16);
    push_u16(&mut out, extra.len() as u16);
    push_u16(&mut out, 0);
    push_u16(&mut out, 0);
    push_u16(&mut out, 0);
    push_u32(&mut out, external);
    push_u32(
        &mut out,
        if offset64 {
            u32::MAX
        } else {
            entry.offset as u32
        },
    );
    out.extend_from_slice(name);
    out.extend_from_slice(&extra);
    out
}

/// Конец архива: обычный, а если файл или архив велик — ещё и Zip64.
fn end_records(count: u64, cd_size: u64, cd_offset: u64) -> Vec<u8> {
    let zip64 = count > ZIP16_MAX || cd_size >= ZIP32_MAX || cd_offset >= ZIP32_MAX;
    let mut out = Vec::with_capacity(if zip64 { 98 } else { 22 });
    if zip64 {
        push_u32(&mut out, SIG_ZIP64_END);
        push_u64(&mut out, 44);
        push_u16(&mut out, (3u16 << 8) | VERSION_ZIP64);
        push_u16(&mut out, VERSION_ZIP64);
        push_u32(&mut out, 0);
        push_u32(&mut out, 0);
        push_u64(&mut out, count);
        push_u64(&mut out, count);
        push_u64(&mut out, cd_size);
        push_u64(&mut out, cd_offset);
        push_u32(&mut out, SIG_ZIP64_LOCATOR);
        push_u32(&mut out, 0);
        push_u64(&mut out, cd_offset + cd_size);
        push_u32(&mut out, 1);
    }
    push_u32(&mut out, SIG_END);
    push_u16(&mut out, 0);
    push_u16(&mut out, 0);
    push_u16(&mut out, count.min(ZIP16_MAX) as u16);
    push_u16(&mut out, count.min(ZIP16_MAX) as u16);
    push_u32(&mut out, cd_size.min(ZIP32_MAX) as u32);
    push_u32(&mut out, cd_offset.min(ZIP32_MAX) as u32);
    push_u16(&mut out, 0);
    out
}

// ---------------------------------------------------------------- CRC-32

/// Восемь таблиц CRC-32 (IEEE) для счёта по 8 байт за раз: многочлен 0xEDB88320, при сборке.
const CRC_TABLES: [[u32; 256]; 8] = crc_tables();

const fn crc_tables() -> [[u32; 256]; 8] {
    let mut tables = [[0u32; 256]; 8];
    let mut i = 0;
    while i < 256 {
        let mut c = i as u32;
        let mut k = 0;
        while k < 8 {
            c = if c & 1 != 0 {
                0xEDB8_8320 ^ (c >> 1)
            } else {
                c >> 1
            };
            k += 1;
        }
        tables[0][i] = c;
        i += 1;
    }
    let mut table = 1;
    while table < 8 {
        let mut i = 0;
        while i < 256 {
            let prev = tables[table - 1][i];
            tables[table][i] = tables[0][(prev & 0xFF) as usize] ^ (prev >> 8);
            i += 1;
        }
        table += 1;
    }
    tables
}

/// CRC-32 куска; `crc` — от предыдущих кусков, у первого 0.
fn crc32(mut crc: u32, bytes: &[u8]) -> u32 {
    crc = !crc;
    let (chunks, tail) = bytes.as_chunks::<8>();
    for chunk in chunks {
        let low = u32::from_le_bytes([chunk[0], chunk[1], chunk[2], chunk[3]]) ^ crc;
        let high = u32::from_le_bytes([chunk[4], chunk[5], chunk[6], chunk[7]]);
        crc = CRC_TABLES[7][(low & 0xFF) as usize]
            ^ CRC_TABLES[6][((low >> 8) & 0xFF) as usize]
            ^ CRC_TABLES[5][((low >> 16) & 0xFF) as usize]
            ^ CRC_TABLES[4][(low >> 24) as usize]
            ^ CRC_TABLES[3][(high & 0xFF) as usize]
            ^ CRC_TABLES[2][((high >> 8) & 0xFF) as usize]
            ^ CRC_TABLES[1][((high >> 16) & 0xFF) as usize]
            ^ CRC_TABLES[0][(high >> 24) as usize];
    }
    for &byte in tail {
        let index = ((crc ^ u32::from(byte)) & 0xFF) as usize;
        crc = CRC_TABLES[0][index] ^ (crc >> 8);
    }
    !crc
}

// ---------------------------------------------------------------- заголовок ответа

/// Имя архива при скачивании: запасное латинское и русское по RFC 5987.
fn content_disposition(file_name: &str) -> String {
    format!(
        "attachment; filename=\"archive.zip\"; filename*=UTF-8''{}",
        crate::agent_memory::encode_filename(file_name)
    )
}

#[cfg(test)]
mod tests {
    use time::{Date, Month, Time};

    use super::*;

    fn at() -> OffsetDateTime {
        Date::from_calendar_date(2026, Month::December, 27)
            .unwrap()
            .with_time(Time::from_hms(14, 8, 44).unwrap())
            .assume_utc()
    }

    fn u16_at(bytes: &[u8], at: usize) -> u16 {
        u16::from_le_bytes([bytes[at], bytes[at + 1]])
    }

    fn u32_at(bytes: &[u8], at: usize) -> u32 {
        u32::from_le_bytes(bytes[at..at + 4].try_into().unwrap())
    }

    fn u64_at(bytes: &[u8], at: usize) -> u64 {
        u64::from_le_bytes(bytes[at..at + 8].try_into().unwrap())
    }

    #[test]
    fn crc32_matches_known_values() {
        assert_eq!(crc32(0, b""), 0);
        assert_eq!(crc32(0, b"123456789"), 0xCBF4_3926);
        assert_eq!(crc32(0, b"hello"), 0x3610_A686);
        assert_eq!(crc32(0, b"hello world"), 0x0D4A_1185);
        assert_eq!(crc32(0, &[0u8; 4]), 0x2144_DF1C);
        assert_eq!(crc32(0, &[0u8; 32]), 0x190A_55AD);
        assert_eq!(crc32(crc32(0, b"1234"), b"56789"), 0xCBF4_3926);
        assert_eq!(crc32(0, b"12345678"), 0x9AE0_DAAF);
        assert_eq!(crc32(0, b"1234567890abcdef"), 0x5CA3_2739);
        assert_eq!(crc32(crc32(0, b"12345678"), b"90abcdef"), 0x5CA3_2739);
        assert_eq!(crc32(0, b"abcdefghabcdefghabcdefgh"), 0x2F5A_0A67);
        assert_eq!(crc32(0, &[b'a'; 17]), 0x1EC1_4E70);
    }

    #[test]
    fn dos_date_and_unix_extra() {
        let (time, date) = dos_datetime(at());
        assert_eq!(time, 0x7116);
        assert_eq!(date, 0x5D9B);
        assert_eq!(date >> 9, 46);
        let extra = unix_time_extra(at());
        assert_eq!(&extra[0..2], &0x5455u16.to_le_bytes());
        assert_eq!(&extra[2..4], &5u16.to_le_bytes());
        assert_eq!(extra[4], 1);
        assert_eq!(
            u32_at(&extra, 5),
            u32::try_from(at().unix_timestamp()).unwrap()
        );
    }

    #[test]
    fn small_file_uses_data_descriptor_and_utf8() {
        let header = local_header("фото.jpg", false, at(), 123);
        assert_eq!(u32_at(&header, 0), SIG_LOCAL);
        assert_eq!(u16_at(&header, 4), 20);
        assert_eq!(u16_at(&header, 6), 0x0808);
        assert_eq!(u16_at(&header, 8), 0);
        assert_eq!(u16_at(&header, 10), 0x7116);
        assert_eq!(u16_at(&header, 12), 0x5D9B);
        assert_eq!(u32_at(&header, 14), 0);
        assert_eq!(u32_at(&header, 18), 0);
        assert_eq!(u32_at(&header, 22), 0);
        let name_len = usize::from(u16_at(&header, 26));
        assert_eq!(name_len, "фото.jpg".len());
        assert_eq!(u16_at(&header, 28), 9);
        assert_eq!(&header[30..30 + name_len], "фото.jpg".as_bytes());
        assert_eq!(&header[30 + name_len..], &unix_time_extra(at()));
        let tail = data_descriptor(0x1234_5678, 123, false);
        assert_eq!(tail.len(), 16);
        assert_eq!(u32_at(&tail, 0), SIG_DESCRIPTOR);
        assert_eq!(u32_at(&tail, 4), 0x1234_5678);
        assert_eq!(u32_at(&tail, 8), 123);
        assert_eq!(u32_at(&tail, 12), 123);
        assert_eq!(data_descriptor(0x1234_5678, 123, true).len(), 24);
        // Папке хвост не нужен: CRC и размеры нулевые.
        let folder = local_header("Лето/", true, at(), 0);
        assert_eq!(u16_at(&folder, 6), FLAG_UTF8);
        assert_eq!(u32_at(&folder, 18), 0);
    }

    #[test]
    fn zip64_headers_for_big_file_and_big_archive() {
        // Поддельный источник: файл больше 4 ГБ, а на диске его нет.
        let big = 4 * 1024 * 1024 * 1024u64 + 1;
        let local = local_header("video.mp4", false, at(), big);
        assert_eq!(u16_at(&local, 4), VERSION_ZIP64);
        assert_eq!(u16_at(&local, 6), 0x0808);
        assert_eq!(u32_at(&local, 18), u32::MAX);
        assert_eq!(u32_at(&local, 22), u32::MAX);
        let name_len = usize::from(u16_at(&local, 26));
        assert_eq!(u16_at(&local, 28), 9 + 4 + 16);
        let extra = &local[30 + name_len..];
        let zip64 = &extra[9..];
        assert_eq!(u16_at(zip64, 0), 1);
        assert_eq!(u16_at(zip64, 2), 16);
        assert_eq!(u64_at(zip64, 4), big);
        assert_eq!(u64_at(zip64, 12), big);
        let tail = data_descriptor(0xABCD_EF01, big, true);
        assert_eq!(tail.len(), 24);
        assert_eq!(u32_at(&tail, 0), SIG_DESCRIPTOR);
        assert_eq!(u32_at(&tail, 4), 0xABCD_EF01);
        assert_eq!(u64_at(&tail, 8), big);
        assert_eq!(u64_at(&tail, 16), big);

        // Запись каталога: размеры и смещение в Zip64-полях.
        let central = central_header(&CentralEntry {
            name: "video.mp4".into(),
            folder: false,
            modified_at: at(),
            crc: 0xABCD_EF01,
            size: big,
            offset: 0,
        });
        assert_eq!(u32_at(&central, 0), SIG_CENTRAL);
        assert_eq!(u16_at(&central, 4), (3u16 << 8) | VERSION_ZIP64);
        assert_eq!(u16_at(&central, 6), VERSION_ZIP64);
        assert_eq!(u16_at(&central, 8), 0x0808);
        assert_eq!(u32_at(&central, 16), 0xABCD_EF01);
        assert_eq!(u32_at(&central, 20), u32::MAX);
        assert_eq!(u32_at(&central, 24), u32::MAX);
        assert_eq!(u16_at(&central, 28), "video.mp4".len() as u16);
        assert_eq!(u16_at(&central, 30), 9 + 4 + 16);
        assert_eq!(u32_at(&central, 42), 0);
        let extra = &central[46 + "video.mp4".len()..];
        let zip64 = &extra[9..];
        assert_eq!(u16_at(zip64, 0), 1);
        assert_eq!(u16_at(zip64, 2), 16);
        assert_eq!(u64_at(zip64, 4), big);
        assert_eq!(u64_at(zip64, 12), big);

        let offset_name = "поздний.txt";
        let offset = central_header(&CentralEntry {
            name: offset_name.into(),
            folder: false,
            modified_at: at(),
            crc: 7,
            size: 10,
            offset: big,
        });
        assert_eq!(u16_at(&offset, 6), VERSION_ZIP64);
        assert_eq!(u32_at(&offset, 20), 10);
        assert_eq!(u32_at(&offset, 24), 10);
        assert_eq!(u32_at(&offset, 42), u32::MAX);
        assert_eq!(u16_at(&offset, 30), 9 + 4 + 8);
        let extra = &offset[46 + offset_name.len()..];
        let zip64 = &extra[9..];
        assert_eq!(u16_at(zip64, 0), 1);
        assert_eq!(u16_at(zip64, 2), 8);
        assert_eq!(u64_at(zip64, 4), big);

        // Конец архива: много записей или большой каталог → Zip64.
        let many = end_records(70_000, 100, 50);
        assert_eq!(u32_at(&many, 0), SIG_ZIP64_END);
        assert_eq!(u64_at(&many, 4), 44);
        assert_eq!(u16_at(&many, 12), (3u16 << 8) | VERSION_ZIP64);
        assert_eq!(u16_at(&many, 14), VERSION_ZIP64);
        assert_eq!(u64_at(&many, 24), 70_000);
        assert_eq!(u64_at(&many, 32), 70_000);
        assert_eq!(u64_at(&many, 40), 100);
        assert_eq!(u64_at(&many, 48), 50);
        let locator = &many[56..];
        assert_eq!(u32_at(locator, 0), SIG_ZIP64_LOCATOR);
        assert_eq!(u64_at(locator, 8), 150);
        assert_eq!(u32_at(locator, 16), 1);
        let end = &many[76..];
        assert_eq!(u32_at(end, 0), SIG_END);
        assert_eq!(u16_at(end, 8), 0xFFFF);
        assert_eq!(u16_at(end, 10), 0xFFFF);
        assert_eq!(u32_at(end, 12), 100);
        assert_eq!(u32_at(end, 16), 50);

        let large = end_records(3, 4 * 1024 * 1024 * 1024 + 10, big + 20);
        assert_eq!(u32_at(&large, 0), SIG_ZIP64_END);
        assert_eq!(u64_at(&large, 40), 4 * 1024 * 1024 * 1024 + 10);
        assert_eq!(u64_at(&large, 48), big + 20);
        let end = &large[76..];
        assert_eq!(u32_at(end, 0), SIG_END);
        assert_eq!(u16_at(end, 8), 3);
        assert_eq!(u32_at(end, 12), u32::MAX);
        assert_eq!(u32_at(end, 16), u32::MAX);

        let small = end_records(3, 100, 50);
        assert_eq!(small.len(), 22);
        assert_eq!(u32_at(&small, 0), SIG_END);
        assert_eq!(u16_at(&small, 8), 3);
        assert_eq!(u32_at(&small, 12), 100);
        assert_eq!(u32_at(&small, 16), 50);
    }

    #[test]
    fn duplicate_names_get_a_number() {
        let mut used = HashSet::new();
        assert_eq!(unique_name("фото.jpg", false, &mut used), "фото.jpg");
        assert_eq!(unique_name("фото.jpg", false, &mut used), "фото (2).jpg");
        assert_eq!(unique_name("фото.jpg", false, &mut used), "фото (3).jpg");
        assert_eq!(unique_name("Лето", true, &mut used), "Лето");
        assert_eq!(unique_name("Лето", true, &mut used), "Лето (2)");
        assert_eq!(unique_name(".env", false, &mut used), ".env");
        assert_eq!(unique_name(".env", false, &mut used), ".env (2)");
    }

    /// `within` — папка, в которой лежит; у выбранного корня её в архиве нет.
    fn tree_row(
        id: Uuid,
        within: Option<Uuid>,
        kind: &str,
        name: &str,
        root_ord: i64,
        rel_path: &str,
    ) -> TreeRow {
        let file = kind == "file";
        TreeRow {
            id,
            parent_id: within,
            kind: kind.into(),
            name: name.into(),
            size: if file { 5 } else { 0 },
            modified_at: at(),
            sha256: if file { Some(vec![7u8; 32]) } else { None },
            root_ord,
            rel_path: rel_path.into(),
        }
    }

    #[test]
    fn nested_selected_root_is_not_written_twice() {
        let folder = Uuid::now_v7();
        let sub = Uuid::now_v7();
        let file = Uuid::now_v7();
        let rows = vec![
            tree_row(folder, None, "folder", "Лето", 1, ""),
            tree_row(sub, Some(folder), "folder", "2026", 1, "2026"),
            tree_row(file, Some(sub), "file", "фото.jpg", 1, "2026/фото.jpg"),
            tree_row(sub, Some(folder), "folder", "2026", 2, ""),
            tree_row(file, Some(sub), "file", "фото.jpg", 2, "фото.jpg"),
        ];
        let entries = plan(rows, 2).unwrap();
        let names: Vec<_> = entries.iter().map(|entry| entry.name.as_str()).collect();
        assert_eq!(names, ["Лето/", "Лето/2026/", "Лето/2026/фото.jpg"]);
    }

    #[test]
    fn backslash_does_not_escape_archive() {
        let folder = Uuid::now_v7();
        let rows = vec![
            tree_row(folder, None, "folder", "Лето", 1, ""),
            tree_row(
                Uuid::now_v7(),
                Some(folder),
                "file",
                r"..\..\зло.bat",
                1,
                r"..\..\зло.bat",
            ),
        ];
        let entries = plan(rows, 1).unwrap();
        assert_eq!(entries[1].name, "Лето/.._.._зло.bat");
        assert!(!entries.iter().any(|entry| entry.name.contains('\\')));
    }

    /// Имена, разные на Диске, в архиве могли бы совпасть: `\` заменён, а Windows не различает регистр.
    #[test]
    fn names_stay_unique_inside_every_folder() {
        let id = Uuid::now_v7;
        let (top, slash, plain) = (id(), id(), id());
        let rows = vec![
            tree_row(top, None, "folder", "Учёба", 1, ""),
            tree_row(slash, Some(top), "folder", r"а\б", 1, r"а\б"),
            tree_row(id(), Some(slash), "file", "1.txt", 1, r"а\б/1.txt"),
            tree_row(plain, Some(top), "folder", "а_б", 1, "а_б"),
            tree_row(id(), Some(plain), "file", "1.txt", 1, "а_б/1.txt"),
            tree_row(id(), Some(plain), "file", r"в\г.txt", 1, r"а_б/в\г.txt"),
            tree_row(id(), Some(plain), "file", "в_г.txt", 1, "а_б/в_г.txt"),
            tree_row(id(), Some(top), "file", "Ёж.jpg", 1, "Ёж.jpg"),
            tree_row(id(), Some(top), "file", "ёж.jpg", 1, "ёж.jpg"),
        ];
        let names: Vec<_> = plan(rows, 1)
            .unwrap()
            .into_iter()
            .map(|entry| entry.name)
            .collect();
        assert_eq!(
            names,
            [
                "Учёба/",
                "Учёба/а_б/",
                "Учёба/а_б/1.txt",
                "Учёба/а_б (2)/",
                "Учёба/а_б (2)/1.txt",
                "Учёба/а_б (2)/в_г.txt",
                "Учёба/а_б (2)/в_г (2).txt",
                "Учёба/Ёж.jpg",
                "Учёба/ёж (2).jpg",
            ]
        );
    }

    #[test]
    fn disposition_has_utf8_name_and_latin_fallback() {
        assert_eq!(
            content_disposition("Лето.zip"),
            "attachment; filename=\"archive.zip\"; filename*=UTF-8''%D0%9B%D0%B5%D1%82%D0%BE.zip"
        );
        // Кавычки, точка с запятой и перевод строки не попадают в заголовок как есть.
        let safe = content_disposition("а\"б;в\n.zip");
        assert!(safe.contains("filename*=UTF-8''%D0%B0%22%D0%B1%3B%D0%B2%0A.zip"));
        assert!(safe.is_ascii());
    }
}
