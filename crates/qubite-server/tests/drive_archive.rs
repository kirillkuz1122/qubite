//! «Диск»: папка или выбранные файлы одним ZIP (T5).

mod common;

use std::{
    collections::HashMap,
    net::SocketAddr,
    path::{Path, PathBuf},
    process::Command,
};

use common::{Browser, logged_in};
use qubite_auth::{Passwords, accounts::NewAccount};
use qubite_server::auth::AuthSettings;
use reqwest::StatusCode;
use serde_json::Value;
use sha2::{Digest, Sha256};
use sqlx::PgPool;
use time::OffsetDateTime;
use uuid::Uuid;

/// Где тестовая база кладёт байты «Диска».
fn blob_path(sha: &[u8; 32]) -> PathBuf {
    let hex = hex::encode(sha);
    std::env::temp_dir()
        .join("qubite-drive")
        .join("files")
        .join("blobs")
        .join(&hex[0..2])
        .join(&hex[2..4])
        .join(&hex)
}

/// Положить байты в хранилище и вернуть их sha256.
fn put_bytes(content: &[u8]) -> [u8; 32] {
    let sha: [u8; 32] = Sha256::digest(content).into();
    let path = blob_path(&sha);
    std::fs::create_dir_all(path.parent().unwrap()).unwrap();
    std::fs::write(&path, content).unwrap();
    sha
}

fn sha_of(content: &[u8]) -> [u8; 32] {
    Sha256::digest(content).into()
}

async fn add_blob(pool: &PgPool, sha: &[u8; 32], size: i64) {
    sqlx::query("INSERT INTO drive_blobs (sha256, size) VALUES ($1, $2)")
        .bind(sha.as_slice())
        .bind(size)
        .execute(pool)
        .await
        .unwrap();
}

async fn add_item(
    pool: &PgPool,
    owner: Uuid,
    parent: Option<Uuid>,
    kind: &str,
    name: &str,
    sha: Option<&[u8; 32]>,
    size: i64,
) -> Uuid {
    let id = Uuid::now_v7();
    sqlx::query(
        "INSERT INTO drive_items (id, owner_id, parent_id, kind, name, sha256, size) \
         VALUES ($1, $2, $3, $4, $5, $6, $7)",
    )
    .bind(id)
    .bind(owner)
    .bind(parent)
    .bind(kind)
    .bind(name)
    .bind(sha.map(|bytes| bytes.as_slice()))
    .bind(size)
    .execute(pool)
    .await
    .unwrap();
    id
}

async fn add_folder(pool: &PgPool, owner: Uuid, parent: Option<Uuid>, name: &str) -> Uuid {
    add_item(pool, owner, parent, "folder", name, None, 0).await
}

/// Файл целиком: строка в базе и байты в хранилище.
async fn add_file(pool: &PgPool, owner: Uuid, parent: Uuid, name: &str, content: &[u8]) -> Uuid {
    let sha = put_bytes(content);
    let size = content.len() as i64;
    add_blob(pool, &sha, size).await;
    add_item(pool, owner, Some(parent), "file", name, Some(&sha), size).await
}

/// Файл есть в списке, а байтов в хранилище нет.
async fn add_ghost_file(pool: &PgPool, owner: Uuid, parent: Uuid, name: &str) -> Uuid {
    let content = format!("пропажа {}", Uuid::now_v7());
    let sha = sha_of(content.as_bytes());
    let size = content.len() as i64;
    add_blob(pool, &sha, size).await;
    add_item(pool, owner, Some(parent), "file", name, Some(&sha), size).await
}

fn cookies(browser: &Browser) -> String {
    format!(
        "qubite_session={}; qubite_csrf={}",
        browser.session.as_deref().unwrap_or_default(),
        browser.csrf.as_deref().unwrap_or_default()
    )
}

async fn get_archive(browser: &Browser, address: SocketAddr, ids: &[Uuid]) -> reqwest::Response {
    let list = ids
        .iter()
        .map(Uuid::to_string)
        .collect::<Vec<_>>()
        .join(",");
    qubite_testkit::http_client()
        .get(format!("http://{address}/api/v1/drive/archive?ids={list}"))
        .header("cookie", cookies(browser))
        .send()
        .await
        .unwrap()
}

/// Временный файл с архивом; после проверки удаляется.
struct TempZip(PathBuf);

impl TempZip {
    fn new(bytes: &[u8]) -> Self {
        let path = std::env::temp_dir().join(format!("qubite-archive-{}.zip", Uuid::now_v7()));
        std::fs::write(&path, bytes).unwrap();
        Self(path)
    }
}

impl Drop for TempZip {
    fn drop(&mut self) {
        let _ = std::fs::remove_file(&self.0);
    }
}

/// Проверить архив программой `python3 -m zipfile`.
fn check_zip_tool(path: &Path) {
    let output = Command::new("python3")
        .args(["-m", "zipfile", "-t"])
        .arg(path)
        .output()
        .expect("python3 не запустился");
    assert!(
        output.status.success(),
        "python3 -m zipfile -t: {}{}",
        String::from_utf8_lossy(&output.stdout),
        String::from_utf8_lossy(&output.stderr)
    );
}

/// Прочитать архив Python'ом и вернуть пары «имя → содержимое».
fn inspect_zip(path: &Path) -> HashMap<String, Vec<u8>> {
    let script = r#"
import json, sys, zipfile
with zipfile.ZipFile(sys.argv[1]) as z:
    bad = z.testzip()
    if bad is not None:
        raise SystemExit("плохой файл: " + bad)
    out = [[name, z.read(name).hex()] for name in z.namelist()]
print(json.dumps(out))
"#;
    let output = Command::new("python3")
        .arg("-c")
        .arg(script)
        .arg(path)
        .output()
        .expect("python3 не запустился");
    assert!(
        output.status.success(),
        "python3 zipfile: {}",
        String::from_utf8_lossy(&output.stderr)
    );
    let value: Value = serde_json::from_slice(&output.stdout).unwrap();
    let pairs = value.as_array().unwrap();
    let mut files = HashMap::new();
    for pair in pairs {
        let name = pair[0].as_str().unwrap().to_owned();
        let bytes = hex::decode(pair[1].as_str().unwrap()).unwrap();
        assert!(files.insert(name.clone(), bytes).is_none(), "тёзка {name}");
    }
    files
}

fn encode_filename(name: &str) -> String {
    name.bytes()
        .map(|byte| {
            if byte.is_ascii_alphanumeric() || matches!(byte, b'-' | b'.' | b'_') {
                char::from(byte).to_string()
            } else {
                format!("%{byte:02X}")
            }
        })
        .collect()
}

fn today_disk_name() -> String {
    let date = OffsetDateTime::now_utc().date();
    format!(
        "Диск {:04}-{:02}-{:02}.zip",
        date.year(),
        u8::from(date.month()),
        date.day()
    )
}

#[tokio::test]
async fn folder_archive_is_a_valid_zip() {
    let (_test_db, db, address) = common::setup(AuthSettings::default()).await;
    let me = logged_in(address).await;
    let owner = Uuid::parse_str(me.account.as_deref().unwrap()).unwrap();
    let pool = db.pool();

    let summer = add_folder(pool, owner, None, "Лето").await;
    let year = add_folder(pool, owner, Some(summer), "2026").await;
    add_folder(pool, owner, Some(summer), "Пустая").await;
    let mut photo = Uuid::now_v7().to_string().into_bytes();
    photo.extend_from_slice(&[0, 1, 2, 3, 255, 254]);
    add_file(pool, owner, year, "фото.jpg", &photo).await;
    let report = format!("Отчёт за {}", Uuid::now_v7()).into_bytes();
    add_file(pool, owner, summer, "Отчёт.txt", &report).await;
    add_file(pool, owner, summer, "пусто.txt", b"").await;

    let response = get_archive(&me, address, &[summer]).await;
    assert_eq!(response.status(), StatusCode::OK);
    let disposition = response
        .headers()
        .get("content-disposition")
        .unwrap()
        .to_str()
        .unwrap()
        .to_owned();
    assert!(
        disposition.contains("filename*=UTF-8''%D0%9B%D0%B5%D1%82%D0%BE.zip"),
        "{disposition}"
    );
    assert!(
        disposition.contains("filename=\"archive.zip\""),
        "{disposition}"
    );
    assert_eq!(
        response.headers().get("content-type").unwrap(),
        "application/zip"
    );
    assert_eq!(
        response.headers().get("x-content-type-options").unwrap(),
        "nosniff"
    );
    let bytes = response.bytes().await.unwrap();
    let zip = TempZip::new(&bytes);
    check_zip_tool(&zip.0);
    let files = inspect_zip(&zip.0);

    let mut expected = HashMap::new();
    expected.insert("Лето/".to_owned(), Vec::new());
    expected.insert("Лето/2026/".to_owned(), Vec::new());
    expected.insert("Лето/2026/фото.jpg".to_owned(), photo);
    expected.insert("Лето/Пустая/".to_owned(), Vec::new());
    expected.insert("Лето/Отчёт.txt".to_owned(), report);
    expected.insert("Лето/пусто.txt".to_owned(), Vec::new());
    assert_eq!(files, expected);
}

#[tokio::test]
async fn selected_roots_are_numbered_and_named_by_date() {
    let (_test_db, db, address) = common::setup(AuthSettings::default()).await;
    let me = logged_in(address).await;
    let owner = Uuid::parse_str(me.account.as_deref().unwrap()).unwrap();
    let pool = db.pool();

    let first_folder = add_folder(pool, owner, None, "Первая").await;
    let second_folder = add_folder(pool, owner, None, "Вторая").await;
    let first = format!("первый {}", Uuid::now_v7()).into_bytes();
    let second = format!("второй {}", Uuid::now_v7()).into_bytes();
    let a = add_file(pool, owner, first_folder, "отчёт.txt", &first).await;
    let b = add_file(pool, owner, second_folder, "отчёт.txt", &second).await;

    let response = get_archive(&me, address, &[a, b]).await;
    assert_eq!(response.status(), StatusCode::OK);
    let disposition = response
        .headers()
        .get("content-disposition")
        .unwrap()
        .to_str()
        .unwrap()
        .to_owned();
    let expected_name = today_disk_name();
    assert!(
        disposition.contains(&format!(
            "filename*=UTF-8''{}",
            encode_filename(&expected_name)
        )),
        "{disposition} vs {expected_name}"
    );
    let bytes = response.bytes().await.unwrap();
    let zip = TempZip::new(&bytes);
    check_zip_tool(&zip.0);
    let files = inspect_zip(&zip.0);
    let mut expected = HashMap::new();
    expected.insert("отчёт.txt".to_owned(), first);
    expected.insert("отчёт (2).txt".to_owned(), second.clone());
    assert_eq!(files, expected);

    // Один файл — тоже архив «Диск дата.zip», а не имя файла.
    let response = get_archive(&me, address, &[b]).await;
    assert_eq!(response.status(), StatusCode::OK);
    let disposition = response
        .headers()
        .get("content-disposition")
        .unwrap()
        .to_str()
        .unwrap()
        .to_owned();
    assert!(
        disposition.contains(&format!(
            "filename*=UTF-8''{}",
            encode_filename(&expected_name)
        )),
        "{disposition}"
    );
    let bytes = response.bytes().await.unwrap();
    let zip = TempZip::new(&bytes);
    let files = inspect_zip(&zip.0);
    let mut expected = HashMap::new();
    expected.insert("отчёт.txt".to_owned(), second);
    assert_eq!(files, expected);
}

#[tokio::test]
async fn foreign_trash_and_bad_ids() {
    let (_test_db, db, address) = common::setup(AuthSettings::default()).await;
    let me = logged_in(address).await;
    let owner = Uuid::parse_str(me.account.as_deref().unwrap()).unwrap();
    let pool = db.pool();

    let other = qubite_auth::accounts::create(
        pool,
        &Passwords::default(),
        NewAccount {
            email: "other@qubite.ru",
            display_name: "Другой",
            password: "пароль другого",
            email_verified: true,
        },
        None,
    )
    .await
    .unwrap();
    let foreign = add_folder(pool, other.id, None, "Чужое").await;
    let own = add_folder(pool, owner, None, "Своё").await;

    // Чужое и незнакомое — 404.
    let response = get_archive(&me, address, &[foreign]).await;
    assert_eq!(response.status(), StatusCode::NOT_FOUND);
    let response = get_archive(&me, address, &[own, foreign]).await;
    assert_eq!(response.status(), StatusCode::NOT_FOUND);
    let response = get_archive(&me, address, &[Uuid::now_v7()]).await;
    assert_eq!(response.status(), StatusCode::NOT_FOUND);

    // Без входа — 401.
    let response = qubite_testkit::http_client()
        .get(format!("http://{address}/api/v1/drive/archive?ids={own}"))
        .send()
        .await
        .unwrap();
    assert_eq!(response.status(), StatusCode::UNAUTHORIZED);

    // Пусто, мусор и слишком длинный список — 400.
    for query in [
        "ids=".to_owned(),
        "ids=abc".to_owned(),
        format!(
            "ids={}",
            (0..201)
                .map(|_| Uuid::now_v7().to_string())
                .collect::<Vec<_>>()
                .join(",")
        ),
    ] {
        let response = qubite_testkit::http_client()
            .get(format!("http://{address}/api/v1/drive/archive?{query}"))
            .header("cookie", cookies(&me))
            .send()
            .await
            .unwrap();
        assert_eq!(response.status(), StatusCode::BAD_REQUEST, "{query}");
    }

    // Корзина в архив не попадает: ни удалённый файл, ни удалённая папка с содержимым.
    let live = add_folder(pool, owner, None, "Живое").await;
    let visible = format!("видно {}", Uuid::now_v7()).into_bytes();
    add_file(pool, owner, live, "видно.txt", &visible).await;
    let hidden_content = format!("скрыто {}", Uuid::now_v7()).into_bytes();
    let hidden = add_file(pool, owner, live, "скрыто.txt", &hidden_content).await;
    sqlx::query("UPDATE drive_items SET trashed_at = now(), trashed_with = id WHERE id = $1")
        .bind(hidden)
        .execute(pool)
        .await
        .unwrap();
    let gone_folder = add_folder(pool, owner, Some(live), "Удалённая").await;
    let inside = format!("внутри {}", Uuid::now_v7()).into_bytes();
    let gone_file = add_file(pool, owner, gone_folder, "внутри.txt", &inside).await;
    sqlx::query("UPDATE drive_items SET trashed_at = now(), trashed_with = id WHERE id = $1")
        .bind(gone_folder)
        .execute(pool)
        .await
        .unwrap();
    sqlx::query("UPDATE drive_items SET trashed_at = now(), trashed_with = $2 WHERE id = $1")
        .bind(gone_file)
        .bind(gone_folder)
        .execute(pool)
        .await
        .unwrap();

    let response = get_archive(&me, address, &[live]).await;
    assert_eq!(response.status(), StatusCode::OK);
    let bytes = response.bytes().await.unwrap();
    let zip = TempZip::new(&bytes);
    check_zip_tool(&zip.0);
    let files = inspect_zip(&zip.0);
    let mut expected = HashMap::new();
    expected.insert("Живое/".to_owned(), Vec::new());
    expected.insert("Живое/видно.txt".to_owned(), visible);
    assert_eq!(files, expected);

    // Сама удалённая папка в корне — 404.
    let response = get_archive(&me, address, &[gone_folder]).await;
    assert_eq!(response.status(), StatusCode::NOT_FOUND);
}

#[tokio::test]
async fn broken_source_aborts_response() {
    let (_test_db, db, address) = common::setup(AuthSettings::default()).await;
    let me = logged_in(address).await;
    let owner = Uuid::parse_str(me.account.as_deref().unwrap()).unwrap();
    let pool = db.pool();

    let folder = add_folder(pool, owner, None, "Битое").await;
    // Первый файл на месте и большой настолько, чтобы часть архива уже ушла в ответ: он
    // заметно больше очереди и буфера записи, поэтому ошибка второго файла появляется
    // только после того, как первые куски отправились клиенту.
    let mut big = vec![0u8; 2 * 1024 * 1024];
    big[..16].copy_from_slice(Uuid::now_v7().as_bytes());
    add_file(pool, owner, folder, "целый.bin", &big).await;
    // Второй есть в списке, но его байтов в хранилище нет. Имя выбрано так, чтобы он шёл
    // после «целого.bin» и в байтовой, и в русской сортировке: обрыв случится уже после
    // отправленных кусков архива.
    add_ghost_file(pool, owner, folder, "япропавший.bin").await;

    let mut response = get_archive(&me, address, &[folder]).await;
    assert_eq!(response.status(), StatusCode::OK);
    let mut sent = Vec::new();
    let mut broken = false;
    loop {
        match response.chunk().await {
            Ok(Some(chunk)) => sent.extend_from_slice(&chunk),
            Ok(None) => break,
            Err(_) => {
                broken = true;
                break;
            }
        }
    }
    assert!(broken, "ответ должен оборваться, а не закончиться штатно");
    assert!(
        sent.len() >= 64 * 1024,
        "до обрыва должна успеть прийти часть архива, а пришло {} байт",
        sent.len()
    );
    assert!(
        sent.windows("целый.bin".len())
            .any(|window| window == "целый.bin".as_bytes()),
        "в отправленной части нет заголовка целого файла"
    );
}
