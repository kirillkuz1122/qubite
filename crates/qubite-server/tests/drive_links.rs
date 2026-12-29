//! «Диск»: ссылки на файлы и папки и гость по ним через настоящий HTTP-сервер (T6).

mod common;

use std::{
    collections::HashMap,
    net::SocketAddr,
    path::{Path, PathBuf},
    process::Command,
};

use axum::Router;
use common::{Browser, EMAIL, PASSWORD};
use qubite_auth::{Passwords, accounts::NewAccount};
use qubite_db::Database;
use qubite_objects::Sha256;
use qubite_server::{
    AppState,
    auth::AuthSettings,
    drive::{
        Drive,
        store::{Part, Place},
    },
};
use qubite_testkit::TestDb;
use reqwest::{StatusCode, header::HeaderMap};
use serde_json::{Value, json};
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

/// HTTP-запрос без входа: гость по ссылке.
async fn guest_request(
    method: reqwest::Method,
    address: SocketAddr,
    path: &str,
    extra: &[(&str, &str)],
) -> Raw {
    let mut request =
        qubite_testkit::http_client().request(method, format!("http://{address}{path}"));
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

async fn guest_get(address: SocketAddr, path: &str, extra: &[(&str, &str)]) -> Raw {
    guest_request(reqwest::Method::GET, address, path, extra).await
}

/// HEAD-запрос без входа: проверка «есть ли», а не скачивание.
async fn guest_head(address: SocketAddr, path: &str, extra: &[(&str, &str)]) -> Raw {
    guest_request(reqwest::Method::HEAD, address, path, extra).await
}

async fn open(address: SocketAddr, token: &str, body: Value) -> common::Reply {
    Browser::default()
        .post_json(address, &format!("/api/drive-link/{token}"), body)
        .await
}

fn link_id(link: &Value) -> Uuid {
    Uuid::parse_str(link["id"].as_str().unwrap()).unwrap()
}

fn link_token(link: &Value) -> String {
    link["token"].as_str().unwrap().to_owned()
}

fn unique_root() -> PathBuf {
    std::env::temp_dir().join(format!("qubite-drive-links-{}", Uuid::now_v7()))
}

struct Temp(PathBuf);

impl Drop for Temp {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

async fn spawn_state(state: AppState) -> SocketAddr {
    let app = qubite_server::router_with(state, Router::new())
        .into_make_service_with_connect_info::<SocketAddr>();
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let address = listener.local_addr().unwrap();
    tokio::spawn(async move {
        axum::serve(listener, app).await.unwrap();
    });
    address
}

struct Setup {
    _test_db: TestDb,
    _temp: Temp,
    db: Database,
    state: AppState,
    address: SocketAddr,
    me: Browser,
    owner: Uuid,
}

impl Setup {
    async fn new() -> Self {
        let root = unique_root();
        let temp = Temp(root.clone());
        let (test_db, db) = TestDb::migrated().await;
        qubite_auth::owner::create(db.pool(), &Passwords::default(), EMAIL, "Кирилл", PASSWORD)
            .await
            .unwrap();
        let state = AppState::with_auth(db.clone(), AuthSettings::default())
            .with_drive(Drive::local(&root));
        let address = spawn_state(state.clone()).await;
        let mut me = Browser::default();
        let reply = me.login(address, EMAIL, PASSWORD).await;
        assert_eq!(reply.status, 200, "{:?}", reply.body);
        me.confirm(address, PASSWORD).await;
        let owner: Uuid = sqlx::query_scalar("SELECT id FROM accounts WHERE email = $1")
            .bind(EMAIL)
            .fetch_one(db.pool())
            .await
            .unwrap();
        Self {
            _test_db: test_db,
            _temp: temp,
            db,
            state,
            address,
            me,
            owner,
        }
    }

    async fn store_bytes(&self, bytes: &[u8]) -> Sha256 {
        let upload = Uuid::now_v7();
        self.state
            .drive
            .store
            .append(upload, 0, axum::body::Bytes::copy_from_slice(bytes))
            .await
            .unwrap();
        let done = self
            .state
            .drive
            .store
            .finish(upload, bytes.len() as u64)
            .await
            .unwrap();
        Sha256::from_hex(&done.sha256).unwrap()
    }

    async fn folder(&self, parent: Option<Uuid>, name: &str) -> Uuid {
        let id = Uuid::now_v7();
        sqlx::query(
            "INSERT INTO drive_items (id, owner_id, parent_id, kind, name) \
             VALUES ($1, $2, $3, 'folder', $4)",
        )
        .bind(id)
        .bind(self.owner)
        .bind(parent)
        .bind(name)
        .execute(self.db.pool())
        .await
        .unwrap();
        id
    }

    async fn file(
        &self,
        parent: Option<Uuid>,
        name: &str,
        mime: &str,
        bytes: &[u8],
    ) -> (Uuid, Sha256) {
        let sha = self.store_bytes(bytes).await;
        sqlx::query("INSERT INTO drive_blobs (sha256, size, look) VALUES ($1, $2, 'none')")
            .bind(sha.0.to_vec())
            .bind(bytes.len() as i64)
            .execute(self.db.pool())
            .await
            .unwrap();
        let id = Uuid::now_v7();
        sqlx::query(
            "INSERT INTO drive_items \
                 (id, owner_id, parent_id, kind, name, sha256, size, mime) \
             VALUES ($1, $2, $3, 'file', $4, $5, $6, $7)",
        )
        .bind(id)
        .bind(self.owner)
        .bind(parent)
        .bind(name)
        .bind(sha.0.to_vec())
        .bind(bytes.len() as i64)
        .bind(mime)
        .execute(self.db.pool())
        .await
        .unwrap();
        (id, sha)
    }

    async fn put_part(&self, sha: Sha256, part: Part, bytes: &[u8]) {
        self.state
            .drive
            .store
            .put(
                Place { sha256: sha, part },
                axum::body::Bytes::copy_from_slice(bytes),
            )
            .await
            .unwrap();
    }

    async fn mark_blob(&self, sha: Sha256, small: bool, large: bool, light: &str) {
        sqlx::query("UPDATE drive_blobs SET small = $2, large = $3, light = $4 WHERE sha256 = $1")
            .bind(sha.0.to_vec())
            .bind(small)
            .bind(large)
            .bind(light)
            .execute(self.db.pool())
            .await
            .unwrap();
    }

    async fn make_link(&mut self, item: Uuid, body: Value) -> Value {
        let reply = self
            .me
            .post_json(
                self.address,
                &format!("/api/v1/drive/items/{item}/links"),
                body,
            )
            .await;
        assert_eq!(reply.status, 200, "{}", reply.body);
        reply.body
    }

    async fn counts(&self, link: Uuid) -> (i64, i64) {
        sqlx::query_as("SELECT opened, downloads FROM drive_links WHERE id = $1")
            .bind(link)
            .fetch_one(self.db.pool())
            .await
            .unwrap()
    }

    async fn trash(&mut self, ids: &[Uuid]) {
        let reply = self
            .me
            .post_json(self.address, "/api/v1/drive/trash", json!({ "ids": ids }))
            .await;
        assert_eq!(reply.status, 204, "{}", reply.body);
    }
}

#[tokio::test]
async fn owner_makes_lists_and_closes_links() {
    let mut s = Setup::new().await;
    let folder = s.folder(None, "Лето").await;
    let (file, _) = s
        .file(Some(folder), "фото.jpg", "image/jpeg", b"jpeg-content")
        .await;

    // Неверный пароль, срок и незнакомый файл.
    let links_path = format!("/api/v1/drive/items/{file}/links");
    let short =
        s.me.post_json(s.address, &links_path, json!({ "password": "123" }))
            .await;
    assert_eq!(short.status, 400, "{}", short.body);
    let long =
        s.me.post_json(
            s.address,
            &links_path,
            json!({ "password": "я".repeat(101) }),
        )
        .await;
    assert_eq!(long.status, 400, "{}", long.body);
    for days in [0, 366] {
        let bad =
            s.me.post_json(s.address, &links_path, json!({ "days": days }))
                .await;
        assert_eq!(bad.status, 400, "{}", bad.body);
    }
    let missing =
        s.me.post_json(
            s.address,
            &format!("/api/v1/drive/items/{}/links", Uuid::now_v7()),
            json!({}),
        )
        .await;
    assert_eq!(missing.status, 404, "{}", missing.body);

    // Пароль, срок; токен хранится как есть — хозяин может скопировать ссылку ещё раз.
    let first = s
        .make_link(file, json!({ "password": "тайна", "days": 7 }))
        .await;
    assert_eq!(first["item_id"], json!(file));
    assert_eq!(first["name"], "фото.jpg");
    assert_eq!(first["kind"], "file");
    assert_eq!(first["has_password"], true);
    assert_eq!(first["opened"], 0);
    assert_eq!(first["downloads"], 0);
    assert!(first["expires_at"].is_string());
    assert!(first["used_at"].is_null());
    let token = link_token(&first);
    assert!(!token.is_empty());
    let stored: String = sqlx::query_scalar("SELECT token FROM drive_links WHERE id = $1")
        .bind(link_id(&first))
        .fetch_one(s.db.pool())
        .await
        .unwrap();
    assert_eq!(stored, token);

    let second = s.make_link(folder, json!({})).await;
    assert_eq!(second["has_password"], false);
    assert!(second["expires_at"].is_null());
    assert_eq!(second["kind"], "folder");
    assert_eq!(second["name"], "Лето");

    // В списке новые сверху; фильтр по файлу и папке.
    let all = s.me.get(s.address, "/api/v1/drive/links").await;
    assert_eq!(all.status, 200, "{}", all.body);
    let items = all.body["items"].as_array().unwrap();
    assert_eq!(items.len(), 2);
    assert_eq!(items[0]["id"], second["id"]);
    assert_eq!(items[1]["id"], first["id"]);
    let only_file =
        s.me.get(s.address, &format!("/api/v1/drive/links?item={file}"))
            .await;
    assert_eq!(only_file.body["items"].as_array().unwrap().len(), 1);
    assert_eq!(only_file.body["items"][0]["id"], first["id"]);
    let only_folder =
        s.me.get(s.address, &format!("/api/v1/drive/links?item={folder}"))
            .await;
    assert_eq!(only_folder.body["items"].as_array().unwrap().len(), 1);
    assert_eq!(only_folder.body["items"][0]["id"], second["id"]);

    // На один файл или папку не больше 20 действующих ссылок; закрытая место освобождает.
    for _ in 0..19 {
        s.make_link(folder, json!({})).await;
    }
    let extra =
        s.me.post_json(
            s.address,
            &format!("/api/v1/drive/items/{folder}/links"),
            json!({}),
        )
        .await;
    assert_eq!(extra.status, 400, "{}", extra.body);
    let second_id = link_id(&second);
    let closed =
        s.me.delete(s.address, &format!("/api/v1/drive/links/{second_id}"))
            .await;
    assert_eq!(closed.status, 204, "{}", closed.body);
    let again =
        s.me.delete(s.address, &format!("/api/v1/drive/links/{second_id}"))
            .await;
    assert_eq!(again.status, 404, "{}", again.body);
    assert_eq!(again.body["error"], "not_found");
    assert_eq!(again.body["message"], "Ссылка уже закрыта или её нет");
    let unknown =
        s.me.delete(
            s.address,
            &format!("/api/v1/drive/links/{}", Uuid::now_v7()),
        )
        .await;
    assert_eq!(unknown.status, 404, "{}", unknown.body);
    assert_eq!(unknown.body["message"], "Ссылка уже закрыта или её нет");
    s.make_link(folder, json!({})).await;
    // Закрытая ссылка гостю не работает.
    let gone = open(s.address, &link_token(&second), json!({})).await;
    assert_eq!(gone.status, 404, "{}", gone.body);
    assert_eq!(gone.body["error"], "not_found");

    // Чужой не видит и не закрывает чужие ссылки.
    let stranger = qubite_auth::accounts::create(
        s.db.pool(),
        &Passwords::default(),
        NewAccount {
            email: "friend@qubite.ru",
            display_name: "Лёша",
            password: "пароль друга",
            email_verified: true,
        },
        None,
    )
    .await
    .unwrap();
    let grant =
        s.me.put_json(
            s.address,
            &format!("/api/owner/accounts/{}/grants/drive", stranger.id),
            json!({ "read": true, "write": true, "manage": false, "ai": false }),
        )
        .await;
    assert!(grant.status.is_success(), "{} {}", grant.status, grant.body);
    let mut other = Browser::default();
    let reply = other
        .login(s.address, "friend@qubite.ru", "пароль друга")
        .await;
    assert_eq!(reply.status, 200, "{:?}", reply.body);
    let foreign_create = other
        .post_json(
            s.address,
            &format!("/api/v1/drive/items/{folder}/links"),
            json!({}),
        )
        .await;
    assert_eq!(foreign_create.status, 404, "{}", foreign_create.body);
    let foreign_list = other.get(s.address, "/api/v1/drive/links").await;
    assert_eq!(foreign_list.body["items"].as_array().unwrap().len(), 0);
    let foreign_close = other
        .delete(
            s.address,
            &format!("/api/v1/drive/links/{}", link_id(&first)),
        )
        .await;
    assert_eq!(foreign_close.status, 404, "{}", foreign_close.body);
    // Ссылка на файл жива: без пароля её не открыть.
    assert_eq!(open(s.address, &token, json!({})).await.status, 403);

    // Файл в корзине: ссылка перестала работать, новую не сделать.
    s.trash(&[file]).await;
    let trashed_open = open(s.address, &token, json!({})).await;
    assert_eq!(trashed_open.status, 404, "{}", trashed_open.body);
    let into_trash = s.me.post_json(s.address, &links_path, json!({})).await;
    assert_eq!(into_trash.status, 404, "{}", into_trash.body);
    let file_links =
        s.me.get(s.address, &format!("/api/v1/drive/links?item={file}"))
            .await;
    assert_eq!(file_links.body["items"].as_array().unwrap().len(), 0);
}

#[tokio::test]
async fn guest_opens_file_link_with_counters_and_media() {
    let mut s = Setup::new().await;
    let above = s.folder(None, "Диск").await;
    let folder = s.folder(Some(above), "Лето").await;
    let content = format!("jpeg-{}", Uuid::now_v7()).into_bytes();
    let (file, sha) = s
        .file(Some(folder), "фото.jpg", "image/jpeg", &content)
        .await;
    sqlx::query("UPDATE drive_items SET starred = true WHERE id = $1")
        .bind(file)
        .execute(s.db.pool())
        .await
        .unwrap();
    let link = s.make_link(file, json!({})).await;
    let id = link_id(&link);
    let token = link_token(&link);

    // Без входа: только сам файл, без звёздочки, ссылок и папки выше.
    let opened = open(s.address, &token, json!({})).await;
    assert_eq!(opened.status, 200, "{}", opened.body);
    assert_eq!(opened.body["item"]["id"], json!(file));
    assert_eq!(opened.body["item"]["name"], "фото.jpg");
    assert_eq!(opened.body["item"]["kind"], "file");
    assert_eq!(opened.body["item"]["parent_id"], Value::Null);
    assert_eq!(opened.body["item"]["starred"], false);
    assert_eq!(opened.body["item"]["shared"], false);
    assert_eq!(opened.body["path"], json!([]));
    assert_eq!(opened.body["items"], json!([]));
    assert!(opened.body["next"].is_null());
    let pass = opened.body["pass"].as_str().unwrap();
    assert_eq!(pass.len(), 64);
    assert!(pass.chars().all(|c| c.is_ascii_hexdigit()));
    assert!(opened.body["expires_at"].is_null());
    assert_eq!(s.counts(id).await, (1, 0));
    let used: bool =
        sqlx::query_scalar("SELECT used_at IS NOT NULL FROM drive_links WHERE id = $1")
            .bind(id)
            .fetch_one(s.db.pool())
            .await
            .unwrap();
    assert!(used);

    // Просмотр на месте — скачиванием не считается.
    let content_path = format!("/api/drive-link/{token}/items/{file}/content");
    let inline = guest_get(s.address, &content_path, &[]).await;
    assert_eq!(inline.status, StatusCode::OK);
    assert_eq!(inline.body, content);
    assert_eq!(inline.header("content-type"), Some("image/jpeg"));
    assert!(
        inline
            .header("content-disposition")
            .unwrap()
            .starts_with("inline; ")
    );
    assert_eq!(
        inline.header("content-security-policy"),
        Some("default-src 'none'; sandbox")
    );
    assert_eq!(s.counts(id).await, (1, 0));

    // Картинка и лёгкая копия видео.
    let webp = format!("RIFF....WEBP-{}", Uuid::now_v7()).into_bytes();
    s.put_part(sha, Part::Small, &webp).await;
    s.mark_blob(sha, true, false, "none").await;
    let picture = guest_get(
        s.address,
        &format!("/api/drive-link/{token}/items/{file}/picture"),
        &[],
    )
    .await;
    assert_eq!(picture.status, StatusCode::OK);
    assert_eq!(picture.body, webp);
    assert_eq!(picture.header("content-type"), Some("image/webp"));
    assert_eq!(picture.header("cache-control"), Some("private, no-cache"));
    let small_etag = format!("\"{}-small\"", sha.to_hex());
    assert_eq!(picture.header("etag"), Some(small_etag.as_str()));
    // С версией в адресе браузер может хранить картинку вечно.
    let versioned = guest_get(
        s.address,
        &format!("/api/drive-link/{token}/items/{file}/picture?v=1"),
        &[],
    )
    .await;
    assert_eq!(versioned.status, StatusCode::OK);
    assert_eq!(versioned.body, webp);
    assert_eq!(
        versioned.header("cache-control"),
        Some("private, max-age=31536000, immutable")
    );
    assert_eq!(s.counts(id).await, (1, 0));

    let mp4 = format!("FMP4-{}", Uuid::now_v7()).into_bytes();
    s.put_part(sha, Part::Light, &mp4).await;
    s.mark_blob(sha, true, false, "done").await;
    let light_path = format!("/api/drive-link/{token}/items/{file}/light");
    let light = guest_get(s.address, &light_path, &[]).await;
    assert_eq!(light.status, StatusCode::OK);
    assert_eq!(light.body, mp4);
    assert_eq!(light.header("content-type"), Some("video/mp4"));
    let piece = guest_get(s.address, &light_path, &[("range", "bytes=1-4")]).await;
    assert_eq!(piece.status, StatusCode::PARTIAL_CONTENT);
    assert_eq!(piece.body, &mp4[1..5]);
    assert_eq!(s.counts(id).await, (1, 0));

    // Скачивание считается один раз; докачка с середины — не новое скачивание.
    let dl = guest_get(s.address, &format!("{content_path}?download=true"), &[]).await;
    assert_eq!(dl.status, StatusCode::OK);
    assert_eq!(dl.body, content);
    assert!(
        dl.header("content-disposition")
            .unwrap()
            .starts_with("attachment; ")
    );
    let etag = dl.header("etag").unwrap().to_owned();
    assert_eq!(s.counts(id).await, (1, 1));
    let resume = guest_get(
        s.address,
        &format!("{content_path}?download=true"),
        &[("range", "bytes=5-")],
    )
    .await;
    assert_eq!(resume.status, StatusCode::PARTIAL_CONTENT);
    assert_eq!(resume.body, &content[5..]);
    assert_eq!(s.counts(id).await, (1, 1));
    let from_start = guest_get(
        s.address,
        &format!("{content_path}?download=true"),
        &[("range", "bytes=0-3")],
    )
    .await;
    assert_eq!(from_start.status, StatusCode::PARTIAL_CONTENT);
    assert_eq!(from_start.body, &content[..4]);
    assert_eq!(s.counts(id).await, (1, 2));
    let cached = guest_get(
        s.address,
        &format!("{content_path}?download=true"),
        &[("if-none-match", &etag)],
    )
    .await;
    assert_eq!(cached.status, StatusCode::NOT_MODIFIED);
    assert_eq!(s.counts(id).await, (1, 2));
    let view = guest_get(s.address, &content_path, &[]).await;
    assert_eq!(view.status, StatusCode::OK);
    assert_eq!(s.counts(id).await, (1, 2));

    // Файл вне открытого, папка вместо файла, чужой id и чужой токен — 404.
    let (outside, _) = s.file(None, "чужое.txt", "text/plain", b"outside").await;
    let denied = guest_get(
        s.address,
        &format!("/api/drive-link/{token}/items/{outside}/content"),
        &[],
    )
    .await;
    assert_eq!(denied.status, StatusCode::NOT_FOUND);
    let folder_content = guest_get(
        s.address,
        &format!("/api/drive-link/{token}/items/{folder}/content"),
        &[],
    )
    .await;
    assert_eq!(folder_content.status, StatusCode::NOT_FOUND);
    let bad_id = guest_get(
        s.address,
        &format!("/api/drive-link/{token}/items/не-id/content"),
        &[],
    )
    .await;
    assert_eq!(bad_id.status, StatusCode::NOT_FOUND);
    let unknown_link = guest_get(
        s.address,
        &format!("/api/drive-link/нет/items/{file}/content"),
        &[],
    )
    .await;
    assert_eq!(unknown_link.status, StatusCode::NOT_FOUND);
}

#[tokio::test]
async fn guest_browses_folder_and_stays_inside() {
    let mut s = Setup::new().await;
    let above = s.folder(None, "Диск").await;
    let summer = s.folder(Some(above), "Лето").await;
    let year = s.folder(Some(summer), "2026").await;
    let sea = s.folder(Some(year), "Море").await;
    let empty = s.folder(Some(summer), "Пустая").await;
    let outside = s.folder(Some(above), "Личное").await;
    let (photo, _) = s
        .file(Some(summer), "фото.jpg", "image/jpeg", b"jpeg-bytes")
        .await;
    let (note, _) = s
        .file(Some(summer), "заметка.txt", "text/plain", b"note-bytes")
        .await;
    let deep_bytes = format!("deep-{}", Uuid::now_v7()).into_bytes();
    let (deep, deep_sha) = s
        .file(Some(sea), "глубоко.txt", "text/plain", &deep_bytes)
        .await;
    let (secret, _) = s
        .file(Some(outside), "секрет.txt", "text/plain", b"secret")
        .await;
    sqlx::query("UPDATE drive_items SET starred = true WHERE id = $1")
        .bind(photo)
        .execute(s.db.pool())
        .await
        .unwrap();
    let webp = format!("RIFF....WEBP-{}", Uuid::now_v7()).into_bytes();
    s.put_part(deep_sha, Part::Small, &webp).await;
    s.mark_blob(deep_sha, true, false, "none").await;

    let link = s.make_link(summer, json!({})).await;
    let id = link_id(&link);
    let token = link_token(&link);

    let opened = open(s.address, &token, json!({})).await;
    assert_eq!(opened.status, 200, "{}", opened.body);
    assert_eq!(opened.body["item"]["id"], json!(summer));
    assert_eq!(opened.body["item"]["kind"], "folder");
    assert_eq!(opened.body["item"]["parent_id"], Value::Null);
    assert_eq!(opened.body["item"]["starred"], false);
    assert_eq!(opened.body["item"]["shared"], false);
    assert_eq!(
        opened.body["path"],
        json!([{ "id": summer, "name": "Лето" }])
    );
    let items = opened.body["items"].as_array().unwrap();
    assert_eq!(items.len(), 4);
    let folders: Vec<&str> = items
        .iter()
        .filter(|item| item["kind"] == "folder")
        .map(|item| item["name"].as_str().unwrap())
        .collect();
    let files: Vec<&str> = items
        .iter()
        .filter(|item| item["kind"] == "file")
        .map(|item| item["name"].as_str().unwrap())
        .collect();
    assert_eq!(folders.len(), 2);
    assert!(
        folders.contains(&"2026") && folders.contains(&"Пустая"),
        "{folders:?}"
    );
    assert_eq!(files.len(), 2);
    assert!(
        files.contains(&"заметка.txt") && files.contains(&"фото.jpg"),
        "{files:?}"
    );
    for item in items {
        assert_eq!(item["parent_id"], json!(summer));
        assert_eq!(item["starred"], false);
        assert_eq!(item["shared"], false);
    }
    assert!(opened.body["next"].is_null());
    assert_eq!(s.counts(id).await, (1, 0));
    let pass = opened.body["pass"].as_str().unwrap().to_owned();
    assert_eq!(pass.len(), 64);

    // Страница и подпапка с пропуском — не открытие: ни счётчик, ни дата «когда открывали» не меняются.
    sqlx::query("UPDATE drive_links SET used_at = '2020-01-01 00:00:00+00' WHERE id = $1")
        .bind(id)
        .execute(s.db.pool())
        .await
        .unwrap();

    // Вложенная папка: путь от открытой по ссылке, без её родителя.
    let nested = open(s.address, &token, json!({ "pass": pass, "folder": year })).await;
    assert_eq!(nested.status, 200, "{}", nested.body);
    assert_eq!(nested.body["item"]["id"], json!(summer));
    let crumbs: Vec<&str> = nested.body["path"]
        .as_array()
        .unwrap()
        .iter()
        .map(|crumb| crumb["name"].as_str().unwrap())
        .collect();
    assert_eq!(crumbs, ["Лето", "2026"]);
    let year_items = nested.body["items"].as_array().unwrap();
    assert_eq!(year_items.len(), 1);
    assert_eq!(year_items[0]["id"], json!(sea));
    assert_eq!(year_items[0]["parent_id"], json!(year));
    assert_eq!(year_items[0]["starred"], false);
    assert_eq!(year_items[0]["shared"], false);
    assert_eq!(s.counts(id).await, (1, 0));

    let deep_open = open(s.address, &token, json!({ "pass": pass, "folder": sea })).await;
    assert_eq!(deep_open.status, 200, "{}", deep_open.body);
    let crumbs: Vec<&str> = deep_open.body["path"]
        .as_array()
        .unwrap()
        .iter()
        .map(|crumb| crumb["name"].as_str().unwrap())
        .collect();
    assert_eq!(crumbs, ["Лето", "2026", "Море"]);
    let sea_items = deep_open.body["items"].as_array().unwrap();
    assert_eq!(sea_items.len(), 1);
    assert_eq!(sea_items[0]["id"], json!(deep));
    assert_eq!(sea_items[0]["parent_id"], json!(sea));

    // Файл внутри вложенной папки открывается; картинка тоже.
    let deep_content = guest_get(
        s.address,
        &format!("/api/drive-link/{token}/items/{deep}/content"),
        &[],
    )
    .await;
    assert_eq!(deep_content.status, StatusCode::OK);
    assert_eq!(deep_content.body, deep_bytes);
    let deep_picture = guest_get(
        s.address,
        &format!("/api/drive-link/{token}/items/{deep}/picture"),
        &[],
    )
    .await;
    assert_eq!(deep_picture.status, StatusCode::OK);
    assert_eq!(deep_picture.body, webp);
    assert_eq!(s.counts(id).await, (1, 0));

    // Листание дальше с пропуском — не новое открытие.
    let page = open(s.address, &token, json!({ "pass": pass, "skip": 500 })).await;
    assert_eq!(page.status, 200, "{}", page.body);
    assert_eq!(page.body["items"], json!([]));
    assert!(page.body["next"].is_null());
    assert_eq!(s.counts(id).await, (1, 0));
    let untouched: bool = sqlx::query_scalar(
        "SELECT used_at = '2020-01-01 00:00:00+00'::timestamptz FROM drive_links WHERE id = $1",
    )
    .bind(id)
    .fetch_one(s.db.pool())
    .await
    .unwrap();
    assert!(untouched, "страница и подпапка сдвинули used_at");

    // Пустая вложенная папка: путь тот же, содержимого нет.
    let empty_open = open(s.address, &token, json!({ "pass": pass, "folder": empty })).await;
    assert_eq!(empty_open.status, 200, "{}", empty_open.body);
    assert_eq!(empty_open.body["items"], json!([]));
    assert!(empty_open.body["next"].is_null());
    let crumbs: Vec<&str> = empty_open.body["path"]
        .as_array()
        .unwrap()
        .iter()
        .map(|crumb| crumb["name"].as_str().unwrap())
        .collect();
    assert_eq!(crumbs, ["Лето", "Пустая"]);

    // Папка выше открытой, посторонняя, файл вместо папки, незнакомая — 404.
    for hidden in [above, outside, Uuid::now_v7()] {
        let reply = open(s.address, &token, json!({ "pass": pass, "folder": hidden })).await;
        assert_eq!(reply.status, 404, "{hidden}: {}", reply.body);
    }
    let as_folder = open(s.address, &token, json!({ "pass": pass, "folder": note })).await;
    assert_eq!(as_folder.status, 404, "{}", as_folder.body);
    let secret_content = guest_get(
        s.address,
        &format!("/api/drive-link/{token}/items/{secret}/content"),
        &[],
    )
    .await;
    assert_eq!(secret_content.status, StatusCode::NOT_FOUND);
    let parent_content = guest_get(
        s.address,
        &format!("/api/drive-link/{token}/items/{summer}/content"),
        &[],
    )
    .await;
    assert_eq!(parent_content.status, StatusCode::NOT_FOUND);

    // Ссылка на вложенную папку не показывает то, что выше неё.
    let year_link = s.make_link(year, json!({})).await;
    let year_token = link_token(&year_link);
    let opened_year = open(s.address, &year_token, json!({})).await;
    assert_eq!(opened_year.status, 200, "{}", opened_year.body);
    assert_eq!(opened_year.body["item"]["id"], json!(year));
    assert_eq!(opened_year.body["item"]["parent_id"], Value::Null);
    assert_eq!(
        opened_year.body["path"],
        json!([{ "id": year, "name": "2026" }])
    );
    let above_hidden = open(s.address, &year_token, json!({ "folder": summer })).await;
    assert_eq!(above_hidden.status, 404, "{}", above_hidden.body);
    let above_content = guest_get(
        s.address,
        &format!("/api/drive-link/{year_token}/items/{note}/content"),
        &[],
    )
    .await;
    assert_eq!(above_content.status, StatusCode::NOT_FOUND);
}

#[tokio::test]
async fn guest_pages_stay_ordered_and_count_once() {
    let mut s = Setup::new().await;
    let folder = s.folder(None, "Пачка").await;
    sqlx::query(
        "INSERT INTO drive_items (id, owner_id, parent_id, kind, name) \
         SELECT gen_random_uuid(), $1, $2, 'folder', 'папка ' || lpad(g::text, 3, '0') \
         FROM generate_series(1, 501) g",
    )
    .bind(s.owner)
    .bind(folder)
    .execute(s.db.pool())
    .await
    .unwrap();
    let exact = s.folder(None, "Ровно").await;
    sqlx::query(
        "INSERT INTO drive_items (id, owner_id, parent_id, kind, name) \
         SELECT gen_random_uuid(), $1, $2, 'folder', 'лист ' || lpad(g::text, 3, '0') \
         FROM generate_series(1, 500) g",
    )
    .bind(s.owner)
    .bind(exact)
    .execute(s.db.pool())
    .await
    .unwrap();
    let link = s.make_link(folder, json!({})).await;
    let id = link_id(&link);
    let token = link_token(&link);

    let first = open(s.address, &token, json!({})).await;
    assert_eq!(first.status, 200, "{}", first.body);
    assert_eq!(first.body["items"].as_array().unwrap().len(), 500);
    assert_eq!(first.body["next"], 500);
    assert_eq!(s.counts(id).await, (1, 0));
    let pass = first.body["pass"].as_str().unwrap().to_owned();

    let second = open(s.address, &token, json!({ "pass": pass, "skip": 500 })).await;
    assert_eq!(second.status, 200, "{}", second.body);
    let rest = second.body["items"].as_array().unwrap();
    assert_eq!(rest.len(), 1);
    assert!(second.body["next"].is_null());
    assert_eq!(rest[0]["parent_id"], json!(folder));
    assert_eq!(rest[0]["starred"], false);
    assert_eq!(rest[0]["shared"], false);
    // Вторая страница — не новое открытие.
    assert_eq!(s.counts(id).await, (1, 0));

    // Ровно страница строк: продолжения нет.
    let exact_link = s.make_link(exact, json!({})).await;
    let exact_open = open(s.address, &link_token(&exact_link), json!({})).await;
    assert_eq!(exact_open.status, 200, "{}", exact_open.body);
    assert_eq!(exact_open.body["items"].as_array().unwrap().len(), 500);
    assert!(exact_open.body["next"].is_null());
}

#[tokio::test]
async fn passwordless_link_pass_counts_open_once() {
    let mut s = Setup::new().await;
    let root = s.folder(None, "Корень").await;
    let first = s.folder(Some(root), "Первая").await;
    let second = s.folder(Some(root), "Вторая").await;
    let link = s.make_link(root, json!({})).await;
    let id = link_id(&link);
    let token = link_token(&link);

    // Гость пришёл сразу в подпапку без пропуска — это первое открытие.
    let direct = open(s.address, &token, json!({ "folder": first })).await;
    assert_eq!(direct.status, 200, "{}", direct.body);
    let pass = direct.body["pass"].as_str().unwrap().to_owned();
    assert_eq!(pass.len(), 64);
    assert!(pass.chars().all(|c| c.is_ascii_hexdigit()));
    assert_eq!(s.counts(id).await, (1, 0));

    // С полученным пропуском другая подпапка и вторая страница — не открытие.
    let elsewhere = open(s.address, &token, json!({ "pass": pass, "folder": second })).await;
    assert_eq!(elsewhere.status, 200, "{}", elsewhere.body);
    assert_eq!(elsewhere.body["pass"], pass);
    let page = open(s.address, &token, json!({ "pass": pass, "skip": 500 })).await;
    assert_eq!(page.status, 200, "{}", page.body);
    assert_eq!(s.counts(id).await, (1, 0));

    // Ссылка без пароля: любой пропуск открывает и открытием не считается.
    let any_pass = open(s.address, &token, json!({ "pass": "любой" })).await;
    assert_eq!(any_pass.status, 200, "{}", any_pass.body);
    assert_eq!(s.counts(id).await, (1, 0));

    // Новый заход без пропуска — второе открытие.
    let again = open(s.address, &token, json!({})).await;
    assert_eq!(again.status, 200, "{}", again.body);
    assert_eq!(again.body["pass"], pass);
    assert_eq!(s.counts(id).await, (2, 0));
}

/// Временный файл с архивом; после проверки удаляется.
struct TempZip(PathBuf);

impl TempZip {
    fn new(bytes: &[u8]) -> Self {
        let path = std::env::temp_dir().join(format!("qubite-drive-zip-{}.zip", Uuid::now_v7()));
        std::fs::write(&path, bytes).unwrap();
        Self(path)
    }
}

impl Drop for TempZip {
    fn drop(&mut self) {
        let _ = std::fs::remove_file(&self.0);
    }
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

#[tokio::test]
async fn guest_archive_is_a_valid_zip() {
    let mut s = Setup::new().await;
    let summer = s.folder(None, "Лето").await;
    let year = s.folder(Some(summer), "2026").await;
    let outside = s.folder(None, "Личное").await;
    let photo = format!("photo-{}", Uuid::now_v7()).into_bytes();
    let report = format!("report-{}", Uuid::now_v7()).into_bytes();
    s.file(Some(year), "фото.jpg", "image/jpeg", &photo).await;
    s.file(Some(summer), "Отчёт.txt", "text/plain", &report)
        .await;
    let (foreign, _) = s
        .file(Some(outside), "секрет.txt", "text/plain", b"secret")
        .await;
    let (single, _) = s.file(None, "один.txt", "text/plain", b"one").await;
    let link = s.make_link(summer, json!({})).await;
    let id = link_id(&link);
    let token = link_token(&link);

    // Вся открытая папка: имена в UTF-8, вложенные папки и файлы целы.
    let response = guest_get(s.address, &format!("/api/drive-link/{token}/archive"), &[]).await;
    assert_eq!(response.status, StatusCode::OK);
    assert_eq!(response.header("content-type"), Some("application/zip"));
    let disposition = response.header("content-disposition").unwrap().to_owned();
    assert!(
        disposition.contains("filename*=UTF-8''%D0%9B%D0%B5%D1%82%D0%BE.zip"),
        "{disposition}"
    );
    let zip = TempZip::new(&response.body);
    let mut expected = HashMap::new();
    expected.insert("Лето/".to_owned(), Vec::new());
    expected.insert("Лето/2026/".to_owned(), Vec::new());
    expected.insert("Лето/2026/фото.jpg".to_owned(), photo.clone());
    expected.insert("Лето/Отчёт.txt".to_owned(), report.clone());
    assert_eq!(inspect_zip(&zip.0), expected);
    assert_eq!(s.counts(id).await, (0, 1));

    // Вложенная папка отдельным архивом.
    let nested = guest_get(
        s.address,
        &format!("/api/drive-link/{token}/archive?folder={year}"),
        &[],
    )
    .await;
    assert_eq!(nested.status, StatusCode::OK);
    let zip = TempZip::new(&nested.body);
    let mut expected = HashMap::new();
    expected.insert("2026/".to_owned(), Vec::new());
    expected.insert("2026/фото.jpg".to_owned(), photo);
    assert_eq!(inspect_zip(&zip.0), expected);
    assert_eq!(s.counts(id).await, (0, 2));

    // Посторонняя папка, файл вместо папки, чужая ссылка и ссылка на файл — 404.
    let foreign_folder = guest_get(
        s.address,
        &format!("/api/drive-link/{token}/archive?folder={outside}"),
        &[],
    )
    .await;
    assert_eq!(foreign_folder.status, StatusCode::NOT_FOUND);
    let file_folder = guest_get(
        s.address,
        &format!("/api/drive-link/{token}/archive?folder={foreign}"),
        &[],
    )
    .await;
    assert_eq!(file_folder.status, StatusCode::NOT_FOUND);
    let unknown = guest_get(s.address, "/api/drive-link/нет/archive", &[]).await;
    assert_eq!(unknown.status, StatusCode::NOT_FOUND);
    let file_link = s.make_link(single, json!({})).await;
    let file_archive = guest_get(
        s.address,
        &format!("/api/drive-link/{}/archive", link_token(&file_link)),
        &[],
    )
    .await;
    assert_eq!(file_archive.status, StatusCode::NOT_FOUND);

    // Убранная в корзину вложенная папка в архив не попадает.
    s.trash(&[year]).await;
    let after_trash = guest_get(s.address, &format!("/api/drive-link/{token}/archive"), &[]).await;
    assert_eq!(after_trash.status, StatusCode::OK);
    let zip = TempZip::new(&after_trash.body);
    let files = inspect_zip(&zip.0);
    assert!(files.contains_key("Лето/Отчёт.txt"), "{:?}", files.keys());
    assert!(
        !files.keys().any(|name| name.contains("2026")),
        "{:?}",
        files.keys()
    );
}

#[tokio::test]
async fn password_pass_and_too_many_tries() {
    let mut s = Setup::new().await;
    let folder = s.folder(None, "Тайна").await;
    let inner = s.folder(Some(folder), "Внутри").await;
    let content = format!("secret-{}", Uuid::now_v7()).into_bytes();
    let (file, sha) = s
        .file(Some(inner), "документ.txt", "text/plain", &content)
        .await;
    let webp = format!("RIFF....WEBP-{}", Uuid::now_v7()).into_bytes();
    s.put_part(sha, Part::Small, &webp).await;
    s.mark_blob(sha, true, false, "none").await;

    let link = s
        .make_link(folder, json!({ "password": "верный пароль", "days": 30 }))
        .await;
    let id = link_id(&link);
    let token = link_token(&link);

    // Без пароля — 403, с неверным — 403, с верным — пропуск.
    let locked = open(s.address, &token, json!({})).await;
    assert_eq!(locked.status, 403, "{}", locked.body);
    assert_eq!(locked.body["error"], "password_needed");
    let wrong = open(s.address, &token, json!({ "password": "мимо" })).await;
    assert_eq!(wrong.status, 403, "{}", wrong.body);
    assert_eq!(wrong.body["error"], "password_needed");
    assert_eq!(s.counts(id).await, (0, 0));
    let opened = open(s.address, &token, json!({ "password": "верный пароль" })).await;
    assert_eq!(opened.status, 200, "{}", opened.body);
    let pass = opened.body["pass"].as_str().unwrap().to_owned();
    assert_eq!(pass.len(), 64);
    assert!(opened.body["expires_at"].is_string());
    assert_eq!(opened.body["item"]["id"], json!(folder));
    assert_eq!(s.counts(id).await, (1, 0));

    // Пропуск заменяет пароль; страницы и подпапка открытие не крутят.
    let again = open(s.address, &token, json!({ "pass": pass })).await;
    assert_eq!(again.status, 200, "{}", again.body);
    assert_eq!(again.body["pass"], pass);
    let nested = open(s.address, &token, json!({ "pass": pass, "folder": inner })).await;
    assert_eq!(nested.status, 200, "{}", nested.body);
    assert_eq!(nested.body["items"].as_array().unwrap().len(), 1);
    let page = open(s.address, &token, json!({ "pass": pass, "skip": 500 })).await;
    assert_eq!(page.status, 200, "{}", page.body);
    assert_eq!(s.counts(id).await, (1, 0));

    // Открыли ссылку с паролем сразу на вложенную папку — это первое открытие.
    let direct = s
        .make_link(folder, json!({ "password": "прямой пароль" }))
        .await;
    let direct_id = link_id(&direct);
    let direct_token = link_token(&direct);
    let wrong_direct = open(
        s.address,
        &direct_token,
        json!({ "password": "мимо", "folder": inner }),
    )
    .await;
    assert_eq!(wrong_direct.status, 403, "{}", wrong_direct.body);
    assert_eq!(s.counts(direct_id).await, (0, 0));
    let direct_open = open(
        s.address,
        &direct_token,
        json!({ "password": "прямой пароль", "folder": inner }),
    )
    .await;
    assert_eq!(direct_open.status, 200, "{}", direct_open.body);
    let direct_pass = direct_open.body["pass"].as_str().unwrap().to_owned();
    assert_eq!(direct_open.body["items"].as_array().unwrap().len(), 1);
    assert_eq!(s.counts(direct_id).await, (1, 0));
    // Возврат в корень и листание с пропуском открытие не крутят.
    let to_root = open(s.address, &direct_token, json!({ "pass": direct_pass })).await;
    assert_eq!(to_root.status, 200, "{}", to_root.body);
    let again_in_folder = open(
        s.address,
        &direct_token,
        json!({ "pass": direct_pass, "folder": inner }),
    )
    .await;
    assert_eq!(again_in_folder.status, 200, "{}", again_in_folder.body);
    let again_page = open(
        s.address,
        &direct_token,
        json!({ "pass": direct_pass, "folder": inner, "skip": 500 }),
    )
    .await;
    assert_eq!(again_page.status, 200, "{}", again_page.body);
    assert_eq!(s.counts(direct_id).await, (1, 0));

    // Адреса файлов: без пропуска и с чужим — 403, с пропуском — работают.
    let content_path = format!("/api/drive-link/{token}/items/{file}/content");
    let picture_path = format!("/api/drive-link/{token}/items/{file}/picture");
    let archive_path = format!("/api/drive-link/{token}/archive");
    for path in [
        content_path.as_str(),
        picture_path.as_str(),
        archive_path.as_str(),
    ] {
        let denied = guest_get(s.address, path, &[]).await;
        assert_eq!(denied.status, StatusCode::FORBIDDEN, "{path}");
        let bad_pass = guest_get(s.address, &format!("{path}?pass=wrong"), &[]).await;
        assert_eq!(bad_pass.status, StatusCode::FORBIDDEN, "{path}");
    }
    let given = guest_get(s.address, &format!("{content_path}?pass={pass}"), &[]).await;
    assert_eq!(given.status, StatusCode::OK);
    assert_eq!(given.body, content);
    let picture = guest_get(s.address, &format!("{picture_path}?pass={pass}"), &[]).await;
    assert_eq!(picture.status, StatusCode::OK);
    assert_eq!(picture.body, webp);
    let archive = guest_get(s.address, &format!("{archive_path}?pass={pass}"), &[]).await;
    assert_eq!(archive.status, StatusCode::OK);
    assert_eq!(archive.header("content-type"), Some("application/zip"));
    // Скачивание по ссылке с пропуском считается.
    let download = guest_get(
        s.address,
        &format!("{content_path}?download=true&pass={pass}"),
        &[],
    )
    .await;
    assert_eq!(download.status, StatusCode::OK);
    assert_eq!(s.counts(id).await, (1, 2));

    // Пропуск одной ссылки не подходит к другой.
    let second = s
        .make_link(file, json!({ "password": "другой пароль" }))
        .await;
    let second_token = link_token(&second);
    let other_content = format!("/api/drive-link/{second_token}/items/{file}/content");
    let crossed = guest_get(s.address, &format!("{other_content}?pass={pass}"), &[]).await;
    assert_eq!(crossed.status, StatusCode::FORBIDDEN);

    // 10 ошибок пароля за 10 минут — дальше 429.
    let guarded = s.make_link(file, json!({ "password": "секрет" })).await;
    let guarded_token = link_token(&guarded);
    let mut guest = Browser::default();
    let open_path = format!("/api/drive-link/{guarded_token}");
    for _ in 0..10 {
        let missed = guest
            .post_json(s.address, &open_path, json!({ "password": "мимо" }))
            .await;
        assert_eq!(missed.status, 403, "{}", missed.body);
    }
    let late = guest
        .post_json(s.address, &open_path, json!({ "password": "секрет" }))
        .await;
    assert_eq!(late.status, 429, "{}", late.body);
    assert_eq!(late.body["error"], "too_many");
}

#[tokio::test]
async fn closed_expired_and_trashed_links_give_404() {
    let mut s = Setup::new().await;
    let folder = s.folder(None, "Папка").await;
    let nested = s.folder(Some(folder), "Вложенная").await;
    let (inside_file, _) = s
        .file(Some(nested), "внутри.txt", "text/plain", b"inside")
        .await;
    let (root_file, _) = s.file(None, "файл.txt", "text/plain", b"root").await;

    // Закрытая ссылка.
    let closed_link = s.make_link(root_file, json!({})).await;
    let closed_token = link_token(&closed_link);
    assert_eq!(open(s.address, &closed_token, json!({})).await.status, 200);
    let close =
        s.me.delete(
            s.address,
            &format!("/api/v1/drive/links/{}", link_id(&closed_link)),
        )
        .await;
    assert_eq!(close.status, 204, "{}", close.body);
    assert_eq!(open(s.address, &closed_token, json!({})).await.status, 404);
    let content = guest_get(
        s.address,
        &format!("/api/drive-link/{closed_token}/items/{root_file}/content"),
        &[],
    )
    .await;
    assert_eq!(content.status, StatusCode::NOT_FOUND);

    // Вышел срок.
    let expired_link = s.make_link(root_file, json!({ "days": 1 })).await;
    let expired_token = link_token(&expired_link);
    assert_eq!(open(s.address, &expired_token, json!({})).await.status, 200);
    sqlx::query("UPDATE drive_links SET expires_at = now() - interval '1 minute' WHERE id = $1")
        .bind(link_id(&expired_link))
        .execute(s.db.pool())
        .await
        .unwrap();
    assert_eq!(open(s.address, &expired_token, json!({})).await.status, 404);
    let expired_content = guest_get(
        s.address,
        &format!("/api/drive-link/{expired_token}/items/{root_file}/content"),
        &[],
    )
    .await;
    assert_eq!(expired_content.status, StatusCode::NOT_FOUND);

    // Файл убрали в корзину — ссылка на него и на папку с ним перестала работать.
    let trashed_link = s.make_link(root_file, json!({})).await;
    s.trash(&[root_file]).await;
    let trashed_open = open(s.address, &link_token(&trashed_link), json!({})).await;
    assert_eq!(trashed_open.status, 404, "{}", trashed_open.body);
    let trashed_content = guest_get(
        s.address,
        &format!(
            "/api/drive-link/{}/items/{root_file}/content",
            link_token(&trashed_link)
        ),
        &[],
    )
    .await;
    assert_eq!(trashed_content.status, StatusCode::NOT_FOUND);

    let folder_link = s.make_link(folder, json!({})).await;
    let child_link = s.make_link(inside_file, json!({})).await;
    let folder_token = link_token(&folder_link);
    let child_token = link_token(&child_link);
    // Пока живы — работают.
    assert_eq!(open(s.address, &folder_token, json!({})).await.status, 200);
    assert_eq!(open(s.address, &child_token, json!({})).await.status, 200);
    // Убрали вложенный файл — он пропал из списка и не открывается, папка жива.
    s.trash(&[inside_file]).await;
    let shown = open(s.address, &folder_token, json!({})).await;
    assert_eq!(shown.status, 200, "{}", shown.body);
    assert_eq!(shown.body["items"][0]["name"], "Вложенная");
    let nested_open = open(s.address, &folder_token, json!({ "folder": nested })).await;
    assert_eq!(nested_open.status, 200, "{}", nested_open.body);
    assert_eq!(nested_open.body["items"], json!([]));
    assert_eq!(
        guest_get(
            s.address,
            &format!("/api/drive-link/{folder_token}/items/{inside_file}/content"),
            &[],
        )
        .await
        .status,
        StatusCode::NOT_FOUND
    );
    assert_eq!(open(s.address, &child_token, json!({})).await.status, 404);

    // Убрали папку — ссылки на неё и на всё внутри перестали работать.
    s.trash(&[folder]).await;
    assert_eq!(open(s.address, &folder_token, json!({})).await.status, 404);

    // Незнакомый и слишком длинный токен.
    assert_eq!(open(s.address, "нет-такой", json!({})).await.status, 404);
    let long_token = "a".repeat(201);
    assert_eq!(open(s.address, &long_token, json!({})).await.status, 404);
}

#[tokio::test]
async fn head_requests_do_not_count_downloads() {
    let mut s = Setup::new().await;
    let folder = s.folder(None, "Папка").await;
    let content = format!("head-{}", Uuid::now_v7()).into_bytes();
    let (file, _) = s
        .file(Some(folder), "файл.txt", "text/plain", &content)
        .await;
    let file_link = s.make_link(file, json!({})).await;
    let file_id = link_id(&file_link);
    let file_token = link_token(&file_link);
    let folder_link = s.make_link(folder, json!({})).await;
    let folder_id = link_id(&folder_link);
    let folder_token = link_token(&folder_link);

    // HEAD у скачивания файла — не скачивание.
    let content_path = format!("/api/drive-link/{file_token}/items/{file}/content?download=true");
    let head = guest_head(s.address, &content_path, &[]).await;
    assert_eq!(head.status, StatusCode::OK);
    assert_eq!(s.counts(file_id).await, (0, 0));
    let full = guest_get(s.address, &content_path, &[]).await;
    assert_eq!(full.status, StatusCode::OK);
    assert_eq!(full.body, content);
    assert_eq!(s.counts(file_id).await, (0, 1));
    let again = guest_head(s.address, &content_path, &[]).await;
    assert_eq!(again.status, StatusCode::OK);
    assert_eq!(s.counts(file_id).await, (0, 1));

    // HEAD у архива — не скачивание.
    let archive_path = format!("/api/drive-link/{folder_token}/archive");
    let head = guest_head(s.address, &archive_path, &[]).await;
    assert_eq!(head.status, StatusCode::OK);
    assert_eq!(s.counts(folder_id).await, (0, 0));
    let zip = guest_get(s.address, &archive_path, &[]).await;
    assert_eq!(zip.status, StatusCode::OK);
    assert_eq!(zip.header("content-type"), Some("application/zip"));
    assert_eq!(s.counts(folder_id).await, (0, 1));
    let again = guest_head(s.address, &archive_path, &[]).await;
    assert_eq!(again.status, StatusCode::OK);
    assert_eq!(s.counts(folder_id).await, (0, 1));
}

#[tokio::test]
async fn parallel_wrong_passwords_respect_limit() {
    let mut s = Setup::new().await;
    let (file, _) = s.file(None, "файл.txt", "text/plain", b"parallel").await;
    let link = s
        .make_link(file, json!({ "password": "верный пароль" }))
        .await;
    let id = link_id(&link);
    let token = link_token(&link);
    let url = format!("http://{}/api/drive-link/{token}", s.address);

    // 20 одновременных неверных паролей: проходят ровно 10, остальные сразу 429.
    let mut tasks = Vec::new();
    for _ in 0..20 {
        let url = url.clone();
        tasks.push(tokio::spawn(async move {
            let response = qubite_testkit::http_client()
                .post(&url)
                .json(&json!({ "password": "мимо" }))
                .send()
                .await
                .unwrap();
            let status = response.status();
            let body: Value = response.json().await.unwrap();
            (status, body)
        }));
    }
    let mut forbidden = 0;
    let mut limited = 0;
    for task in tasks {
        let (status, body) = task.await.unwrap();
        match status {
            StatusCode::FORBIDDEN => forbidden += 1,
            StatusCode::TOO_MANY_REQUESTS => {
                assert_eq!(body["error"], "too_many");
                limited += 1;
            }
            other => panic!("неожиданный ответ: {other} {body}"),
        }
    }
    assert_eq!(forbidden, 10, "неверных паролей прошло: {forbidden}");
    assert_eq!(limited, 10, "лишних отказов: {limited}");
    assert_eq!(s.counts(id).await, (0, 0));
    let late = open(s.address, &token, json!({ "password": "верный пароль" })).await;
    assert_eq!(late.status, 429, "{}", late.body);

    // Верный пароль возвращает занятую попытку: 10-я ошибка ещё проверяется, 11-я — 429.
    let checked = s.make_link(file, json!({ "password": "ещё пароль" })).await;
    let checked_token = link_token(&checked);
    for _ in 0..9 {
        let missed = open(s.address, &checked_token, json!({ "password": "мимо" })).await;
        assert_eq!(missed.status, 403, "{}", missed.body);
    }
    let right = open(
        s.address,
        &checked_token,
        json!({ "password": "ещё пароль" }),
    )
    .await;
    assert_eq!(right.status, 200, "{}", right.body);
    let tenth = open(s.address, &checked_token, json!({ "password": "мимо" })).await;
    assert_eq!(tenth.status, 403, "{}", tenth.body);
    let eleventh = open(s.address, &checked_token, json!({ "password": "мимо" })).await;
    assert_eq!(eleventh.status, 429, "{}", eleventh.body);
}

#[tokio::test]
async fn broken_counter_does_not_block_open_or_download() {
    let mut s = Setup::new().await;
    let content = format!("hello-{}", Uuid::now_v7()).into_bytes();
    let (file, _) = s.file(None, "файл.txt", "text/plain", &content).await;
    let link = s.make_link(file, json!({})).await;
    let token = link_token(&link);
    // Любая запись счётчика падает — ответ всё равно должен дойти.
    sqlx::query(
        "CREATE FUNCTION no_counters() RETURNS trigger AS $$ \
         BEGIN RAISE EXCEPTION 'счётчик сломан'; END $$ LANGUAGE plpgsql",
    )
    .execute(s.db.pool())
    .await
    .unwrap();
    sqlx::query(
        "CREATE TRIGGER no_counters BEFORE UPDATE ON drive_links \
         FOR EACH ROW EXECUTE FUNCTION no_counters()",
    )
    .execute(s.db.pool())
    .await
    .unwrap();

    let opened = open(s.address, &token, json!({})).await;
    assert_eq!(opened.status, 200, "{}", opened.body);
    assert_eq!(opened.body["item"]["id"], json!(file));
    let downloaded = guest_get(
        s.address,
        &format!("/api/drive-link/{token}/items/{file}/content?download=true"),
        &[],
    )
    .await;
    assert_eq!(downloaded.status, StatusCode::OK);
    assert_eq!(downloaded.body, content);
}
