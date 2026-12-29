//! Отдача файлов «Диска» через настоящий HTTP-сервер: перемотка, ETag, HEAD, типы,
//! картинки из кэша и уборка кэша.

mod common;

use std::{
    net::SocketAddr,
    time::{Duration, SystemTime},
};

use common::Browser;
use qubite_auth::{Passwords, accounts::NewAccount};
use qubite_db::Database;
use qubite_objects::Sha256;
use qubite_server::{
    auth::AuthSettings,
    drive::{
        Drive,
        store::{Part, Place},
    },
};
use qubite_testkit::TestDb;
use reqwest::{Method, StatusCode, header::HeaderMap};
use uuid::Uuid;

struct Raw {
    status: StatusCode,
    headers: HeaderMap,
    body: Vec<u8>,
}

impl Raw {
    fn header(&self, name: &str) -> Option<&str> {
        self.headers.get(name).and_then(|value| value.to_str().ok())
    }
}

async fn raw_request(
    me: &Browser,
    address: SocketAddr,
    method: Method,
    path: &str,
    extra: &[(&str, &str)],
) -> Raw {
    let mut request =
        qubite_testkit::http_client().request(method, format!("http://{address}{path}"));
    let mut cookies = Vec::new();
    if let Some(session) = &me.session {
        cookies.push(format!("qubite_session={session}"));
    }
    if let Some(csrf) = &me.csrf {
        cookies.push(format!("qubite_csrf={csrf}"));
    }
    if !cookies.is_empty() {
        request = request.header("cookie", cookies.join("; "));
    }
    if let Some(account) = &me.account {
        request = request.header("x-qubite-account", account);
    }
    for (name, value) in extra {
        request = request.header(*name, *value);
    }
    let response = request.send().await.unwrap();
    let status = response.status();
    let headers = response.headers().clone();
    let body = response.bytes().await.unwrap().to_vec();
    Raw {
        status,
        headers,
        body,
    }
}

struct Setup {
    _test_db: TestDb,
    db: Database,
    address: SocketAddr,
    me: Browser,
    owner: Uuid,
    /// Та же папка с байтами и кэшем, что у запущенного сервера.
    drive: Drive,
}

impl Setup {
    async fn new() -> Self {
        let (test_db, db, address) = common::setup(AuthSettings::default()).await;
        let me = common::logged_in(address).await;
        let owner: Uuid = sqlx::query_scalar("SELECT id FROM accounts WHERE email = $1")
            .bind(common::EMAIL)
            .fetch_one(db.pool())
            .await
            .unwrap();
        let drive = Drive::local(&std::env::temp_dir().join("qubite-drive"));
        Self {
            _test_db: test_db,
            db,
            address,
            me,
            owner,
            drive,
        }
    }

    async fn request(&self, method: Method, path: &str, extra: &[(&str, &str)]) -> Raw {
        raw_request(&self.me, self.address, method, path, extra).await
    }

    async fn get(&self, path: &str, extra: &[(&str, &str)]) -> Raw {
        self.request(Method::GET, path, extra).await
    }

    /// Положить байты в хранилище: вернуть их sha256.
    async fn store(&self, bytes: &[u8]) -> Sha256 {
        let upload = Uuid::now_v7();
        self.drive
            .store
            .append(upload, 0, axum::body::Bytes::copy_from_slice(bytes))
            .await
            .unwrap();
        let done = self
            .drive
            .store
            .finish(upload, bytes.len() as u64)
            .await
            .unwrap();
        Sha256::from_hex(&done.sha256).unwrap()
    }

    async fn blob(&self, sha: Sha256, size: i64, small: bool, large: bool, light: &str) {
        sqlx::query(
            "INSERT INTO drive_blobs (sha256, size, look, small, large, light) \
             VALUES ($1, $2, 'none', $3, $4, $5) \
             ON CONFLICT (sha256) DO UPDATE SET small = EXCLUDED.small, \
                 large = EXCLUDED.large, light = EXCLUDED.light",
        )
        .bind(sha.0.to_vec())
        .bind(size)
        .bind(small)
        .bind(large)
        .bind(light)
        .execute(self.db.pool())
        .await
        .unwrap();
    }

    async fn item(&self, owner: Uuid, name: &str, mime: &str, sha: Sha256, size: i64) -> Uuid {
        let id = Uuid::now_v7();
        sqlx::query(
            "INSERT INTO drive_items (id, owner_id, kind, name, sha256, size, mime) \
             VALUES ($1, $2, 'file', $3, $4, $5, $6)",
        )
        .bind(id)
        .bind(owner)
        .bind(name)
        .bind(sha.0.to_vec())
        .bind(size)
        .bind(mime)
        .execute(self.db.pool())
        .await
        .unwrap();
        id
    }

    /// Свой файл: байты в хранилище, строки в `drive_blobs` и `drive_items`.
    async fn file(&self, name: &str, mime: &str, bytes: &[u8]) -> (Uuid, Sha256) {
        let sha = self.store(bytes).await;
        self.blob(sha, bytes.len() as i64, false, false, "none")
            .await;
        let id = self
            .item(self.owner, name, mime, sha, bytes.len() as i64)
            .await;
        (id, sha)
    }
}

#[tokio::test]
async fn content_serves_ranges_and_etag() {
    let setup = Setup::new().await;
    let bytes = format!("0123456789-{}", Uuid::now_v7()).into_bytes();
    let len = bytes.len();
    let (id, sha) = setup.file("фото.jpg", "image/jpeg", &bytes).await;
    let path = format!("/api/v1/drive/items/{id}/content");
    let etag = format!("\"{}\"", sha.to_hex());
    let len_text = len.to_string();

    // Целиком, показываем на месте.
    let full = setup.get(&path, &[]).await;
    assert_eq!(full.status, StatusCode::OK);
    assert_eq!(full.body, bytes);
    assert_eq!(full.header("content-type"), Some("image/jpeg"));
    assert_eq!(full.header("content-length"), Some(len_text.as_str()));
    assert_eq!(full.header("etag"), Some(etag.as_str()));
    assert_eq!(full.header("cache-control"), Some("private, no-cache"));
    assert_eq!(full.header("accept-ranges"), Some("bytes"));
    assert_eq!(full.header("x-content-type-options"), Some("nosniff"));
    assert_eq!(
        full.header("content-security-policy"),
        Some("default-src 'none'; sandbox")
    );
    let disposition = full.header("content-disposition").unwrap();
    assert!(
        disposition.starts_with("inline; filename=\""),
        "{disposition}"
    );
    assert!(disposition.contains("filename*=UTF-8''"), "{disposition}");

    // Не изменился — 304 без тела.
    let cached = setup.get(&path, &[("if-none-match", &etag)]).await;
    assert_eq!(cached.status, StatusCode::NOT_MODIFIED);
    assert!(cached.body.is_empty());
    assert_eq!(cached.header("etag"), Some(etag.as_str()));
    assert_eq!(cached.header("cache-control"), Some("private, no-cache"));
    assert_eq!(cached.header("x-content-type-options"), Some("nosniff"));
    assert_eq!(
        cached.header("content-security-policy"),
        Some("default-src 'none'; sandbox")
    );

    // Кусок по Range.
    let part = setup.get(&path, &[("range", "bytes=2-5")]).await;
    assert_eq!(part.status, StatusCode::PARTIAL_CONTENT);
    assert_eq!(part.body, &bytes[2..6]);
    let content_range = format!("bytes 2-5/{len}");
    assert_eq!(part.header("content-range"), Some(content_range.as_str()));
    assert_eq!(part.header("content-length"), Some("4"));
    assert_eq!(part.header("etag"), Some(etag.as_str()));

    // От начала до конца и последние байты.
    let tail = setup.get(&path, &[("range", "bytes=5-")]).await;
    assert_eq!(tail.status, StatusCode::PARTIAL_CONTENT);
    assert_eq!(tail.body, &bytes[5..]);
    let last = setup.get(&path, &[("range", "bytes=-4")]).await;
    assert_eq!(last.status, StatusCode::PARTIAL_CONTENT);
    assert_eq!(last.body, &bytes[len - 4..]);
    let last_text = format!("bytes {}-{}/{len}", len - 4, len - 1);
    assert_eq!(last.header("content-range"), Some(last_text.as_str()));

    // Несколько кусков сразу — файл целиком.
    let many = setup.get(&path, &[("range", "bytes=0-1, 3-4")]).await;
    assert_eq!(many.status, StatusCode::OK);
    assert_eq!(many.body, bytes);

    // За концом — 416 с размером файла.
    let beyond_text = format!("bytes={len}-");
    let beyond = setup.get(&path, &[("range", &beyond_text)]).await;
    assert_eq!(beyond.status, StatusCode::RANGE_NOT_SATISFIABLE);
    let star_text = format!("bytes */{len}");
    assert_eq!(beyond.header("content-range"), Some(star_text.as_str()));
    assert_eq!(beyond.header("x-content-type-options"), Some("nosniff"));
    assert_eq!(
        beyond.header("content-security-policy"),
        Some("default-src 'none'; sandbox")
    );
    let error: serde_json::Value = serde_json::from_slice(&beyond.body).unwrap();
    assert_eq!(error["error"], "range");

    // If-Range с тем же ETag — кусок; с другим — файл целиком.
    let if_range = setup
        .get(&path, &[("range", "bytes=2-5"), ("if-range", &etag)])
        .await;
    assert_eq!(if_range.status, StatusCode::PARTIAL_CONTENT);
    assert_eq!(if_range.body, &bytes[2..6]);
    let stale = setup
        .get(&path, &[("range", "bytes=2-5"), ("if-range", "\"old\"")])
        .await;
    assert_eq!(stale.status, StatusCode::OK);
    assert_eq!(stale.body, bytes);

    // HEAD отвечает заголовками без тела.
    let head = setup.request(Method::HEAD, &path, &[]).await;
    assert_eq!(head.status, StatusCode::OK);
    assert!(head.body.is_empty());
    assert_eq!(head.header("content-length"), Some(len_text.as_str()));
    assert_eq!(head.header("etag"), Some(etag.as_str()));
    assert_eq!(head.header("content-type"), Some("image/jpeg"));
    let head_part = setup
        .request(Method::HEAD, &path, &[("range", "bytes=2-5")])
        .await;
    assert_eq!(head_part.status, StatusCode::PARTIAL_CONTENT);
    assert!(head_part.body.is_empty());
    assert_eq!(head_part.header("content-length"), Some("4"));
    assert_eq!(
        head_part.header("content-range"),
        Some(content_range.as_str())
    );

    // Скачать — с именем в заголовке и без показа в браузере.
    let download = setup.get(&format!("{path}?download=true"), &[]).await;
    assert_eq!(download.status, StatusCode::OK);
    assert_eq!(download.body, bytes);
    assert!(
        download
            .header("content-disposition")
            .unwrap()
            .starts_with("attachment; filename=\""),
        "{:?}",
        download.header("content-disposition")
    );
    assert_eq!(
        download.header("content-type"),
        Some("application/octet-stream")
    );
}

#[tokio::test]
async fn store_size_wins_when_row_is_stale() {
    let setup = Setup::new().await;
    let bytes = format!("0123456789-{}", Uuid::now_v7()).into_bytes();
    let len = bytes.len();
    let (id, _) = setup.file("старый.jpg", "image/jpeg", &bytes).await;
    let path = format!("/api/v1/drive/items/{id}/content");

    // В строке размер больше настоящего: файл всё равно отдаётся целиком.
    sqlx::query("UPDATE drive_items SET size = $1 WHERE id = $2")
        .bind(len as i64 + 50)
        .bind(id)
        .execute(setup.db.pool())
        .await
        .unwrap();
    let full = setup.get(&path, &[]).await;
    assert_eq!(full.status, StatusCode::OK);
    assert_eq!(full.body, bytes);
    let len_text = len.to_string();
    assert_eq!(full.header("content-length"), Some(len_text.as_str()));

    // Кусок за настоящим концом — 416 с настоящим размером.
    let beyond_text = format!("bytes={}-", len + 10);
    let beyond = setup.get(&path, &[("range", &beyond_text)]).await;
    assert_eq!(beyond.status, StatusCode::RANGE_NOT_SATISFIABLE);
    let star_text = format!("bytes */{len}");
    assert_eq!(beyond.header("content-range"), Some(star_text.as_str()));

    // В строке размер меньше настоящего: Range от нуля и до конца — весь файл.
    sqlx::query("UPDATE drive_items SET size = 4 WHERE id = $1")
        .bind(id)
        .execute(setup.db.pool())
        .await
        .unwrap();
    let full = setup.get(&path, &[]).await;
    assert_eq!(full.status, StatusCode::OK);
    assert_eq!(full.body, bytes);
    let tail = setup.get(&path, &[("range", "bytes=0-")]).await;
    assert_eq!(tail.status, StatusCode::PARTIAL_CONTENT);
    assert_eq!(tail.body, bytes);
    let range_text = format!("bytes 0-{}/{len}", len - 1);
    assert_eq!(tail.header("content-range"), Some(range_text.as_str()));
}

#[tokio::test]
async fn foreign_missing_folder_and_trash() {
    let setup = Setup::new().await;
    let bytes = format!("secret-{}", Uuid::now_v7()).into_bytes();
    let (id, _) = setup.file("письмо.txt", "text/plain", &bytes).await;
    let path = format!("/api/v1/drive/items/{id}/content");

    // Чужой файл — 404.
    let other = qubite_auth::accounts::create(
        setup.db.pool(),
        &Passwords::default(),
        NewAccount {
            email: "other@qubite.ru",
            display_name: "Другой",
            password: "пароль другой",
            email_verified: true,
        },
        None,
    )
    .await
    .unwrap();
    let foreign_bytes = format!("чужое-{}", Uuid::now_v7()).into_bytes();
    let foreign_sha = setup.store(&foreign_bytes).await;
    setup
        .blob(
            foreign_sha,
            foreign_bytes.len() as i64,
            false,
            false,
            "none",
        )
        .await;
    let foreign = setup
        .item(
            other.id,
            "чужой.bin",
            "application/octet-stream",
            foreign_sha,
            foreign_bytes.len() as i64,
        )
        .await;
    let reply = setup
        .get(&format!("/api/v1/drive/items/{foreign}/content"), &[])
        .await;
    assert_eq!(reply.status, StatusCode::NOT_FOUND);

    // Незнакомый id — 404.
    let unknown = setup
        .get(
            &format!("/api/v1/drive/items/{}/content", Uuid::now_v7()),
            &[],
        )
        .await;
    assert_eq!(unknown.status, StatusCode::NOT_FOUND);

    // Папку отдать нельзя — 404.
    let folder = Uuid::now_v7();
    sqlx::query(
        "INSERT INTO drive_items (id, owner_id, kind, name) VALUES ($1, $2, 'folder', 'Лето')",
    )
    .bind(folder)
    .bind(setup.owner)
    .execute(setup.db.pool())
    .await
    .unwrap();
    for tail in ["content", "picture", "light"] {
        let reply = setup
            .get(&format!("/api/v1/drive/items/{folder}/{tail}"), &[])
            .await;
        assert_eq!(reply.status, StatusCode::NOT_FOUND, "{tail}");
    }

    // Файл из корзины хозяину отдаётся.
    sqlx::query("UPDATE drive_items SET trashed_at = now(), trashed_with = id WHERE id = $1")
        .bind(id)
        .execute(setup.db.pool())
        .await
        .unwrap();
    let trashed = setup.get(&path, &[]).await;
    assert_eq!(trashed.status, StatusCode::OK);
    assert_eq!(trashed.body, bytes);
}

#[tokio::test]
async fn inline_and_attachment_types() {
    let setup = Setup::new().await;

    // HTML и SVG — только скачать.
    for (name, mime, bytes) in [
        (
            "страница.html",
            "text/html",
            b"<html><script>alert(1)</script></html>".as_slice(),
        ),
        (
            "рисунок.svg",
            "image/svg+xml",
            b"<svg xmlns=\"http://www.w3.org/2000/svg\"><script>alert(1)</script></svg>".as_slice(),
        ),
    ] {
        let (id, _) = setup.file(name, mime, bytes).await;
        let reply = setup
            .get(&format!("/api/v1/drive/items/{id}/content"), &[])
            .await;
        assert_eq!(reply.status, StatusCode::OK);
        assert_eq!(
            reply.header("content-type"),
            Some("application/octet-stream"),
            "{mime}"
        );
        let disposition = reply.header("content-disposition").unwrap();
        assert!(
            disposition.starts_with("attachment; "),
            "{mime}: {disposition}"
        );
        assert_eq!(reply.header("x-content-type-options"), Some("nosniff"));
        assert_eq!(
            reply.header("content-security-policy"),
            Some("default-src 'none'; sandbox")
        );
    }

    // PDF показываем, но без sandbox: иначе просмотрщик не работает.
    let (pdf, pdf_sha) = setup
        .file("документ.pdf", "application/pdf", b"%PDF-1.7 ...")
        .await;
    let reply = setup
        .get(&format!("/api/v1/drive/items/{pdf}/content"), &[])
        .await;
    assert_eq!(reply.header("content-type"), Some("application/pdf"));
    assert_eq!(
        reply.header("content-security-policy"),
        Some("default-src 'none'")
    );
    assert!(
        reply
            .header("content-disposition")
            .unwrap()
            .starts_with("inline; ")
    );
    assert_eq!(reply.header("x-content-type-options"), Some("nosniff"));

    // 304 обновляет заголовки сохранённого ответа: CSP тот же, без sandbox.
    let pdf_etag = format!("\"{}\"", pdf_sha.to_hex());
    let cached = setup
        .get(
            &format!("/api/v1/drive/items/{pdf}/content"),
            &[("if-none-match", &pdf_etag)],
        )
        .await;
    assert_eq!(cached.status, StatusCode::NOT_MODIFIED);
    assert!(cached.body.is_empty());
    assert_eq!(cached.header("etag"), Some(pdf_etag.as_str()));
    assert_eq!(
        cached.header("content-security-policy"),
        Some("default-src 'none'")
    );
    assert_eq!(cached.header("x-content-type-options"), Some("nosniff"));

    // Текст — как обычный текст в UTF-8.
    let (text, _) = setup
        .file("заметка.txt", "text/plain", "Привет".as_bytes())
        .await;
    let reply = setup
        .get(&format!("/api/v1/drive/items/{text}/content"), &[])
        .await;
    assert_eq!(
        reply.header("content-type"),
        Some("text/plain; charset=utf-8")
    );
    assert!(
        reply
            .header("content-disposition")
            .unwrap()
            .starts_with("inline; ")
    );

    // Звук и видео — на месте.
    for (name, mime, bytes) in [
        ("песня.mp3", "audio/mpeg", b"ID3".as_slice()),
        ("клип.mp4", "video/mp4", b"ftyp".as_slice()),
    ] {
        let (id, _) = setup.file(name, mime, bytes).await;
        let reply = setup
            .get(&format!("/api/v1/drive/items/{id}/content"), &[])
            .await;
        assert_eq!(reply.header("content-type"), Some(mime), "{mime}");
        assert!(
            reply
                .header("content-disposition")
                .unwrap()
                .starts_with("inline; "),
            "{mime}"
        );
    }

    // Имя с кавычками и точкой с запятой не ломает заголовок.
    let (odd, _) = setup
        .file("Отчёт; \"итог\".pdf", "application/pdf", b"%PDF-1.7")
        .await;
    let reply = setup
        .get(
            &format!("/api/v1/drive/items/{odd}/content?download=true"),
            &[],
        )
        .await;
    let disposition = reply.header("content-disposition").unwrap().to_owned();
    assert!(
        disposition.starts_with("attachment; filename=\""),
        "{disposition}"
    );
    assert!(disposition.contains("filename*=UTF-8''"), "{disposition}");
    assert!(disposition.contains("%D0%9E"), "{disposition}");
    assert!(disposition.contains("%3B%20%22"), "{disposition}");
    assert!(!disposition.contains('\r') && !disposition.contains('\n'));
}

#[tokio::test]
async fn empty_file_returns_ok_without_content_range() {
    let setup = Setup::new().await;
    let (id, _) = setup.file("пусто.txt", "text/plain", b"").await;
    let reply = setup
        .get(&format!("/api/v1/drive/items/{id}/content"), &[])
        .await;
    assert_eq!(reply.status, StatusCode::OK);
    assert!(reply.body.is_empty());
    assert_eq!(reply.header("content-length"), Some("0"));
    assert_eq!(reply.header("content-range"), None);
}

#[tokio::test]
async fn small_picture_comes_from_cache() {
    let setup = Setup::new().await;
    let original = format!("jpeg-{}", Uuid::now_v7()).into_bytes();
    let (id, sha) = setup.file("фото.jpg", "image/jpeg", &original).await;
    let webp = format!("RIFF....WEBP-{}", Uuid::now_v7()).into_bytes();
    let place = Place {
        sha256: sha,
        part: Part::Small,
    };
    setup
        .drive
        .store
        .put(place, axum::body::Bytes::copy_from_slice(&webp))
        .await
        .unwrap();
    setup
        .blob(sha, original.len() as i64, true, false, "none")
        .await;

    let path = format!("/api/v1/drive/items/{id}/picture?v=1");
    let first = setup.get(&path, &[]).await;
    assert_eq!(
        first.status,
        StatusCode::OK,
        "{}",
        String::from_utf8_lossy(&first.body)
    );
    assert_eq!(first.body, webp);
    assert_eq!(first.header("content-type"), Some("image/webp"));
    let etag = format!("\"{}-small\"", sha.to_hex());
    assert_eq!(first.header("etag"), Some(etag.as_str()));
    assert_eq!(
        first.header("cache-control"),
        Some("private, max-age=31536000, immutable")
    );
    assert_eq!(first.header("x-content-type-options"), Some("nosniff"));
    assert_eq!(
        first.header("content-security-policy"),
        Some("default-src 'none'; sandbox")
    );

    // Картинка легла в кэш: <кэш>/<два hex>/<sha>.webp.
    let hex = sha.to_hex();
    let cache = setup
        .drive
        .cache
        .join(&hex[..2])
        .join(format!("{hex}.webp"));
    assert_eq!(std::fs::read(&cache).unwrap(), webp);

    // В хранилище картинку подменили — отдаётся прежняя из кэша.
    setup
        .drive
        .store
        .put(place, axum::body::Bytes::from_static(b"broken-small"))
        .await
        .unwrap();
    let second = setup.get(&path, &[]).await;
    assert_eq!(second.status, StatusCode::OK);
    assert_eq!(second.body, webp);

    // Файла в хранилище нет совсем — кэш всё ещё отвечает.
    setup.drive.store.remove(sha, Duration::ZERO).await.unwrap();
    let third = setup
        .get(&format!("/api/v1/drive/items/{id}/picture"), &[])
        .await;
    assert_eq!(third.status, StatusCode::OK);
    assert_eq!(third.body, webp);
    assert_eq!(third.header("cache-control"), Some("private, no-cache"));

    // If-None-Match — 304.
    let cached = setup.get(&path, &[("if-none-match", &etag)]).await;
    assert_eq!(cached.status, StatusCode::NOT_MODIFIED);
    assert!(cached.body.is_empty());
    assert_eq!(cached.header("etag"), Some(etag.as_str()));

    // Большая картинка — из хранилища, со своим ETag.
    let big = format!("large-webp-{}", Uuid::now_v7()).into_bytes();
    setup
        .drive
        .store
        .put(
            Place {
                sha256: sha,
                part: Part::Large,
            },
            axum::body::Bytes::copy_from_slice(&big),
        )
        .await
        .unwrap();
    setup
        .blob(sha, original.len() as i64, true, true, "none")
        .await;
    let large = setup
        .get(&format!("/api/v1/drive/items/{id}/picture?large=true"), &[])
        .await;
    assert_eq!(large.status, StatusCode::OK);
    assert_eq!(large.body, big);
    assert_eq!(large.header("content-type"), Some("image/webp"));
    let large_etag = format!("\"{}-large\"", sha.to_hex());
    assert_eq!(large.header("etag"), Some(large_etag.as_str()));
    assert_eq!(large.header("cache-control"), Some("private, no-cache"));
    let large_v = setup
        .get(
            &format!("/api/v1/drive/items/{id}/picture?large=true&v=7"),
            &[],
        )
        .await;
    assert_eq!(large_v.status, StatusCode::OK);
    assert_eq!(
        large_v.header("cache-control"),
        Some("private, max-age=31536000, immutable")
    );

    // Пока картинки нет — 404.
    let raw = format!("raw-{}", Uuid::now_v7()).into_bytes();
    let (idle, _) = setup.file("сырое.heic", "image/heic", &raw).await;
    let small_missing = setup
        .get(&format!("/api/v1/drive/items/{idle}/picture"), &[])
        .await;
    assert_eq!(small_missing.status, StatusCode::NOT_FOUND);
    let large_missing = setup
        .get(
            &format!("/api/v1/drive/items/{idle}/picture?large=true"),
            &[],
        )
        .await;
    assert_eq!(large_missing.status, StatusCode::NOT_FOUND);
}

#[tokio::test]
async fn broken_picture_cache_is_replaced_from_store() {
    let setup = Setup::new().await;
    let original = format!("jpeg-{}", Uuid::now_v7()).into_bytes();
    let (id, sha) = setup.file("фото.jpg", "image/jpeg", &original).await;
    let webp = format!("RIFF....WEBP-{}", Uuid::now_v7()).into_bytes();
    let place = Place {
        sha256: sha,
        part: Part::Small,
    };
    setup
        .drive
        .store
        .put(place, axum::body::Bytes::copy_from_slice(&webp))
        .await
        .unwrap();
    setup
        .blob(sha, original.len() as i64, true, false, "none")
        .await;
    let hex = sha.to_hex();
    let cache = setup
        .drive
        .cache
        .join(&hex[..2])
        .join(format!("{hex}.webp"));
    std::fs::create_dir_all(cache.parent().unwrap()).unwrap();
    let path = format!("/api/v1/drive/items/{id}/picture");
    for broken in [&b""[..], &b"short"[..], &b"RIFF....NOPE"[..]] {
        std::fs::write(&cache, broken).unwrap();
        let reply = setup.get(&path, &[]).await;
        assert_eq!(reply.status, StatusCode::OK);
        assert_eq!(reply.body, webp, "битый кэш заменён из хранилища");
        assert_eq!(std::fs::read(&cache).unwrap(), webp);
    }
}

#[tokio::test]
async fn light_copy_and_ranges() {
    let setup = Setup::new().await;
    let original = format!("mov-{}", Uuid::now_v7()).into_bytes();
    let (id, sha) = setup.file("клип.mov", "video/quicktime", &original).await;
    let path = format!("/api/v1/drive/items/{id}/light");

    // Копии ещё нет или она готовится — 404.
    let absent = setup.get(&path, &[]).await;
    assert_eq!(absent.status, StatusCode::NOT_FOUND);
    setup
        .blob(sha, original.len() as i64, false, false, "wait")
        .await;
    let waiting = setup.get(&path, &[]).await;
    assert_eq!(waiting.status, StatusCode::NOT_FOUND);

    let mp4 = format!("FMP4-{}", Uuid::now_v7()).into_bytes();
    setup
        .drive
        .store
        .put(
            Place {
                sha256: sha,
                part: Part::Light,
            },
            axum::body::Bytes::copy_from_slice(&mp4),
        )
        .await
        .unwrap();
    setup
        .blob(sha, original.len() as i64, false, false, "done")
        .await;

    let full = setup.get(&path, &[]).await;
    assert_eq!(full.status, StatusCode::OK);
    assert_eq!(full.body, mp4);
    assert_eq!(full.header("content-type"), Some("video/mp4"));
    let etag = format!("\"{}-light\"", sha.to_hex());
    assert_eq!(full.header("etag"), Some(etag.as_str()));

    let part = setup.get(&path, &[("range", "bytes=1-4")]).await;
    assert_eq!(part.status, StatusCode::PARTIAL_CONTENT);
    assert_eq!(part.body, &mp4[1..5]);
    let content_range = format!("bytes 1-4/{}", mp4.len());
    assert_eq!(part.header("content-range"), Some(content_range.as_str()));

    let head = setup.request(Method::HEAD, &path, &[]).await;
    assert_eq!(head.status, StatusCode::OK);
    assert!(head.body.is_empty());
    let len_text = mp4.len().to_string();
    assert_eq!(head.header("content-length"), Some(len_text.as_str()));
}

#[tokio::test]
async fn trim_cache_keeps_the_limit() {
    let dir = std::env::temp_dir().join(format!("qubite-trim-{}", Uuid::now_v7()));
    let hex = dir.join("ab");
    std::fs::create_dir_all(&hex).unwrap();
    let name = |tail: &str| format!("ab{}{tail}.webp", "0".repeat(62 - tail.len()));
    let old = hex.join(name("01"));
    let mid = hex.join(name("02"));
    let fresh = hex.join(name("03"));
    for path in [&old, &mid, &fresh] {
        std::fs::write(path, vec![0u8; 100]).unwrap();
    }
    // Чужие файлы рядом: в предел не входят и уборкой не трогаются.
    let other = dir.join("tmp");
    std::fs::create_dir_all(&other).unwrap();
    std::fs::write(other.join("video.tmp"), vec![0u8; 5000]).unwrap();
    std::fs::write(hex.join("notwebp.tmp"), vec![0u8; 5000]).unwrap();
    std::fs::write(dir.join("readme.txt"), vec![0u8; 5000]).unwrap();
    let strange = dir.join("zz");
    std::fs::create_dir_all(&strange).unwrap();
    std::fs::write(strange.join(name("04")), vec![0u8; 5000]).unwrap();
    // Короткое имя `.webp` в нашей папке — не наша картинка, не считаем и не трогаем.
    std::fs::write(hex.join("01.webp"), vec![0u8; 5000]).unwrap();

    let now = SystemTime::now();
    let set = |path: &std::path::Path, ago: u64| {
        let file = std::fs::OpenOptions::new().write(true).open(path).unwrap();
        file.set_modified(now - Duration::from_secs(ago)).unwrap();
    };
    set(&old, 300);
    set(&mid, 200);
    set(&fresh, 100);
    set(&hex.join("notwebp.tmp"), 999);

    // 300 байт картинок при пределе 200: уходит самая старая.
    qubite_server::drive::content::trim_cache(&dir, 200).await;
    assert!(!old.exists(), "самая старая убрана");
    assert!(mid.exists() && fresh.exists(), "свежие остались");
    assert!(hex.join("notwebp.tmp").exists());
    assert!(other.join("video.tmp").exists());
    assert!(dir.join("readme.txt").exists());
    assert!(strange.join(name("04")).exists());
    assert!(hex.join("01.webp").exists());

    // Брошенные временные файлы записи: давний убираем, свежий не трогаем.
    let stale_tmp = hex.join(format!(".{}.tmp", Uuid::now_v7()));
    let fresh_tmp = hex.join(format!(".{}.tmp", Uuid::now_v7()));
    std::fs::write(&stale_tmp, vec![0u8; 100]).unwrap();
    std::fs::write(&fresh_tmp, vec![0u8; 100]).unwrap();
    set(&stale_tmp, 7200);
    set(&fresh_tmp, 10);

    // Всё влезает — картинки не трогаем, но давний временный файл убираем.
    qubite_server::drive::content::trim_cache(&dir, 10_000).await;
    assert!(mid.exists() && fresh.exists());
    assert!(!stale_tmp.exists(), "давний временный файл убран");
    assert!(fresh_tmp.exists(), "свежий временный файл ещё нужен");

    // Предел 0 — убирает оставшиеся картинки, чужое не трогает.
    qubite_server::drive::content::trim_cache(&dir, 0).await;
    assert!(!mid.exists() && !fresh.exists());
    assert!(fresh_tmp.exists());
    assert!(other.join("video.tmp").exists());
    assert!(strange.join(name("04")).exists());
    assert!(hex.join("01.webp").exists());
    let _ = std::fs::remove_dir_all(&dir);
}
