//! «Рисование 2» (INK-007…INK-010) через настоящий HTTP-сервер: папки и корзина, версии,
//! поиск формул с местом на листе, файлы, задачи модели, ссылки, доступ другому, комментарии
//! и живое рисование вдвоём.

mod common;

use std::{net::SocketAddr, sync::Arc, time::Duration};

use base64::{Engine, engine::general_purpose::STANDARD};
use common::{Browser, EMAIL, PASSWORD};
use futures_util::{SinkExt, StreamExt};
use qubite_ai::{
    AiConfig, Gateway, MockHeard, MockProvider, MockStep, MockVoice,
    admin::{self, LimitScope, Metric, ModelSpec, Period, ProviderSpec},
};
use qubite_auth::{Passwords, accounts::NewAccount};
use qubite_server::{AppState, auth::AuthSettings, ink};
use qubite_testkit::TestDb;
use reqwest::Method;
use serde_json::{Value, json};
use tokio_tungstenite::tungstenite::{Message, client::IntoClientRequest, http::HeaderValue};
use uuid::Uuid;

const PNG: &[u8] = b"\x89PNG\r\n\x1a\nqubite";

fn page(base: i64, data: &[u8]) -> Value {
    json!({
        "base_revision": base, "position": 1.0, "width": 1000.0, "height": 1414.0,
        "paper": "grid", "pdf_page": null, "data": STANDARD.encode(data),
        "preview": STANDARD.encode(PNG),
    })
}

async fn notebook(me: &mut Browser, address: SocketAddr, title: &str) -> Uuid {
    let id = Uuid::now_v7();
    let body = json!({ "id": id, "title": title, "kind": "pages" });
    let reply = me.post_json(address, "/api/v1/ink", body).await;
    assert_eq!(reply.status, 200, "{}", reply.body);
    id
}

/// Ещё один человек, которому открыто «Рисование».
async fn friend(
    db: &qubite_db::Database,
    address: SocketAddr,
    owner: &mut Browser,
) -> (Uuid, Browser) {
    let account = qubite_auth::accounts::create(
        db.pool(),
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
    owner.confirm(address, PASSWORD).await;
    let grant = owner
        .put_json(
            address,
            &format!("/api/owner/accounts/{}/grants/ink", account.id),
            json!({ "read": true, "write": true, "manage": false, "ai": false }),
        )
        .await;
    assert!(grant.status.is_success(), "{} {}", grant.status, grant.body);
    let mut browser = Browser::default();
    let reply = browser
        .login(address, "friend@qubite.ru", "пароль друга")
        .await;
    assert_eq!(reply.status, 200, "{}", reply.body);
    (account.id, browser)
}

/// В общем списке — пятьсот свежих, а папку правят целиком: она отдаётся вся.
#[tokio::test]
async fn folder_comes_whole() {
    let (_test_db, db, address) = common::setup(AuthSettings::default()).await;
    let mut me = common::logged_in(address).await;
    let id = notebook(&mut me, address, "Физика").await;
    let old: Vec<Uuid> = (0..501).map(|_| Uuid::now_v7()).collect();
    sqlx::query(
        "INSERT INTO objects (id, type, module_id, owner_id, created_by, updated_by, title, updated_at) \
         SELECT one, 'ink.notebook', o.module_id, o.owner_id, o.owner_id, o.owner_id, 'Давняя', \
             now() - interval '1 year' \
         FROM unnest($1::uuid[]) AS one, objects o WHERE o.id = $2",
    )
    .bind(&old)
    .bind(id)
    .execute(db.pool())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO ink_notebooks (object_id, kind, folder) \
         SELECT one, 'pages', 'archive' FROM unnest($1::uuid[]) AS one",
    )
    .bind(&old)
    .execute(db.pool())
    .await
    .unwrap();
    let count = |body: &Value| body["items"].as_array().unwrap().len();
    let all = me.get(address, "/api/v1/ink").await;
    assert_eq!(count(&all.body), 500);
    let folder = me.get(address, "/api/v1/ink?folder=archive").await;
    assert_eq!(count(&folder.body), 501, "{}", folder.status);
    let other = me.get(address, "/api/v1/ink?folder=none").await;
    assert_eq!(count(&other.body), 0);
}

#[tokio::test]
async fn folders_trash_and_page_order() {
    let (_test_db, db, address) = common::setup(AuthSettings::default()).await;
    let mut me = common::logged_in(address).await;
    let id = notebook(&mut me, address, "Физика").await;
    let path = format!("/api/v1/ink/{id}");
    let (a, b) = (Uuid::now_v7(), Uuid::now_v7());
    for (sheet, at) in [(a, 1.0), (b, 2.0)] {
        let mut body = page(0, b"QINK");
        body["position"] = json!(at);
        let reply = me
            .put_json(address, &format!("{path}/pages/{sheet}"), body)
            .await;
        assert_eq!(reply.status, 200, "{}", reply.body);
    }

    let moved = me
        .patch_json(
            address,
            &path,
            json!({ "folder": " 10 класс  / Физика ", "subject": "Физика" }),
        )
        .await;
    assert_eq!(moved.body["folder"], "10 класс / Физика", "{}", moved.body);
    assert_eq!(moved.body["title"], "Физика");
    // Привязать к чужому или выдуманному нельзя.
    let stranger = me
        .patch_json(address, &path, json!({ "target_id": Uuid::now_v7() }))
        .await;
    assert_eq!(stranger.status, 400, "{}", stranger.body);

    // Листы меняются местами без пересылки штрихов.
    let swap = me
        .patch_json(
            address,
            &format!("{path}/pages/{b}"),
            json!({ "position": 0.5 }),
        )
        .await;
    assert_eq!(swap.status, 204);
    let order = |body: &Value| -> Vec<String> {
        body["pages"]
            .as_array()
            .unwrap()
            .iter()
            .map(|p| p["id"].as_str().unwrap().to_owned())
            .collect()
    };
    let full = me.get(address, &path).await;
    assert_eq!(order(&full.body), [b.to_string(), a.to_string()]);
    // Другие устройства узнают о перестановке по версии листа.
    assert_eq!(full.body["pages"][0]["revision"], 2, "{}", full.body);
    assert_eq!(full.body["pages"][1]["revision"], 1);

    // Лист в корзине не виден, но его можно вернуть.
    assert_eq!(
        me.delete(address, &format!("{path}/pages/{a}"))
            .await
            .status,
        204
    );
    let full = me.get(address, &path).await;
    assert_eq!(order(&full.body), [b.to_string()]);
    assert_eq!(full.body["trash"][0]["id"], json!(a));
    let back = me
        .patch_json(
            address,
            &format!("{path}/pages/{a}"),
            json!({ "trashed": false }),
        )
        .await;
    assert_eq!(back.status, 204);
    assert_eq!(order(&me.get(address, &path).await.body).len(), 2);
    let lost = format!("{path}/pages/{}", Uuid::now_v7());
    let lost = me
        .patch_json(address, &lost, json!({ "trashed": true }))
        .await;
    assert_eq!(lost.status, 404);

    // Тетрадь: корзина отдельно от списка.
    let gone = me
        .patch_json(address, &path, json!({ "trashed": true }))
        .await;
    assert!(gone.body["trashed_at"].is_string(), "{}", gone.body);
    assert_eq!(
        me.get(address, "/api/v1/ink").await.body["items"],
        json!([])
    );
    let trash = me.get(address, "/api/v1/ink?trash=true").await;
    assert_eq!(trash.body["items"][0]["id"], json!(id));
    let back = me
        .patch_json(address, &path, json!({ "trashed": false }))
        .await;
    assert_eq!(back.body["trashed_at"], Value::Null);
    assert_eq!(ink::purge(db.pool()).await.unwrap(), 0);

    // Через 30 дней корзина пустеет сама.
    me.patch_json(address, &path, json!({ "trashed": true }))
        .await;
    sqlx::query("UPDATE ink_notebooks SET trashed_at = now() - interval '31 days'")
        .execute(db.pool())
        .await
        .unwrap();
    assert_eq!(ink::purge(db.pool()).await.unwrap(), 1);
    assert_eq!(me.get(address, &path).await.status, 404);
}

#[tokio::test]
async fn search_shows_the_place_and_finds_formulas() {
    let (_test_db, _db, address) = common::setup(AuthSettings::default()).await;
    let mut me = common::logged_in(address).await;
    let id = notebook(&mut me, address, "Кинематика").await;
    let sheet = Uuid::now_v7();
    let mut body = page(0, b"QINK");
    body["text"] = json!("закон сохранения импульса\nv = v₀ + a·t\n");
    body["lines"] = json!([
        { "t": "закон сохранения импульса", "b": [10.0, 20.0, 300.0, 40.0] },
        { "t": "v = v₀ + a·t", "b": [10.0, 80.0, 200.0, 40.0] },
    ]);
    let path = format!("/api/v1/ink/{id}/pages/{sheet}");
    let saved = me.put_json(address, &path, body).await;
    assert_eq!(saved.status, 200, "{}", saved.body);
    // Формулу ищут как удобно: без пробелов, нижних цифр и знака умножения.
    for (q, top) in [("импульс", 20.0), ("v%3Dv0%2Bat", 80.0), ("a*t", 80.0)] {
        let found = me.get(address, &format!("/api/v1/ink?q={q}")).await;
        let hits = &found.body["items"][0]["hits"];
        assert_eq!(hits[0]["page_id"], json!(sheet), "{q}: {}", found.body);
        assert_eq!(hits[0]["at"][1], json!(top), "{q}: {hits}");
        assert_eq!(hits.as_array().unwrap().len(), 1, "{q}: {hits}");
    }
}

#[tokio::test]
async fn versions_are_kept_and_files_are_checked() {
    let (_test_db, db, address) = common::setup(AuthSettings::default()).await;
    let mut me = common::logged_in(address).await;
    let id = notebook(&mut me, address, "История").await;
    let sheet = Uuid::now_v7();
    let path = format!("/api/v1/ink/{id}/pages/{sheet}");
    for (base, data) in [(0, b"QINK-1"), (1, b"QINK-2"), (2, b"QINK-3")] {
        let reply = me.put_json(address, &path, page(base, data)).await;
        assert_eq!(reply.status, 200, "{}", reply.body);
    }
    // Правки подряд — одно прошлое состояние: самое первое.
    let list = me.get(address, &format!("{path}/versions")).await;
    assert_eq!(list.body["items"].as_array().unwrap().len(), 1);
    assert_eq!(list.body["items"][0]["revision"], 1);
    let old = me.get(address, &format!("{path}/versions/1")).await;
    assert_eq!(old.body["data"], STANDARD.encode(b"QINK-1"));
    let picture = me.get(address, &format!("{path}/versions/1/preview")).await;
    assert_eq!(picture.status, 200);
    sqlx::query("UPDATE ink_versions SET kept_at = now() - interval '11 minutes'")
        .execute(db.pool())
        .await
        .unwrap();
    // Текст без новых штрихов — не новое состояние.
    let mut text = page(3, b"QINK-3");
    text["text"] = json!("прочитано");
    me.put_json(address, &path, text).await;
    me.put_json(address, &path, page(4, b"QINK-4")).await;
    let list = me.get(address, &format!("{path}/versions")).await;
    let revisions: Vec<i64> = list.body["items"]
        .as_array()
        .unwrap()
        .iter()
        .map(|v| v["revision"].as_i64().unwrap())
        .collect();
    assert_eq!(revisions, [4, 1]);

    let name = format!("{}.png", Uuid::now_v7());
    let send = |name: String, body: &'static [u8], me: &Browser| {
        qubite_testkit::http_client()
            .put(format!("http://{address}/api/v1/ink/{id}/files/{name}"))
            .header(
                "cookie",
                format!(
                    "qubite_session={}; qubite_csrf={}",
                    me.session.as_ref().unwrap(),
                    me.csrf.as_ref().unwrap()
                ),
            )
            .header("x-csrf-token", me.csrf.as_ref().unwrap())
            .body(body)
            .send()
    };
    let revision = |body: &Value| body["revision"].as_i64().unwrap();
    let before = revision(&me.get(address, &format!("/api/v1/ink/{id}")).await.body);
    for _ in 0..2 {
        assert_eq!(send(name.clone(), PNG, &me).await.unwrap().status(), 204);
        // Новый файл другие устройства видят по версии тетради, а повтор её не меняет.
        let now = me.get(address, &format!("/api/v1/ink/{id}")).await;
        assert_eq!(revision(&now.body), before + 1);
    }
    assert_eq!(
        send(name.clone(), b"<svg/>", &me).await.unwrap().status(),
        400
    );
    assert_eq!(
        send("evil.html".into(), b"<b>", &me)
            .await
            .unwrap()
            .status(),
        400
    );
    let full = me.get(address, &format!("/api/v1/ink/{id}")).await;
    assert_eq!(full.body["files"], json!([name]));
    let file = me
        .get(address, &format!("/api/v1/ink/{id}/files/{name}"))
        .await;
    assert_eq!(file.status, 200);
    assert_eq!(file.headers["content-type"], "image/png");
    assert!(
        file.headers["content-security-policy"]
            .to_str()
            .unwrap()
            .contains("sandbox")
    );
}

async fn live(
    address: SocketAddr,
    who: &Browser,
    id: Uuid,
) -> tokio_tungstenite::WebSocketStream<tokio_tungstenite::MaybeTlsStream<tokio::net::TcpStream>> {
    let mut request = format!("ws://{address}/api/v1/ink/{id}/live")
        .into_client_request()
        .unwrap();
    let headers = request.headers_mut();
    let session = who.session.as_ref().unwrap();
    headers.insert(
        "cookie",
        HeaderValue::from_str(&format!("qubite_session={session}")).unwrap(),
    );
    headers.insert(
        "origin",
        HeaderValue::from_str(&format!("http://{address}")).unwrap(),
    );
    tokio_tungstenite::connect_async(request).await.unwrap().0
}

/// Следующее сообщение, кроме счётчика людей.
async fn heard(
    socket: &mut tokio_tungstenite::WebSocketStream<
        tokio_tungstenite::MaybeTlsStream<tokio::net::TcpStream>,
    >,
) -> Option<String> {
    loop {
        let next = tokio::time::timeout(Duration::from_millis(700), socket.next()).await;
        match next {
            Ok(Some(Ok(Message::Text(text)))) if text.contains("\"people\"") => {}
            Ok(Some(Ok(Message::Text(text)))) => return Some(text.to_string()),
            _ => return None,
        }
    }
}

#[tokio::test]
async fn link_password_guests_and_drawing_together() {
    let (_test_db, db, address) = common::setup(AuthSettings::default()).await;
    let mut me = common::logged_in(address).await;
    let (friend_id, mut other) = friend(&db, address, &mut me).await;
    let id = notebook(&mut me, address, "Проект").await;
    let sheet = Uuid::now_v7();
    let sheet_path = format!("/api/v1/ink/{id}/pages/{sheet}");
    me.put_json(address, &sheet_path, page(0, b"QINK")).await;
    // Пока не пустили — тетради для него нет.
    assert_eq!(other.get(address, &sheet_path).await.status, 404);

    let links = format!("/api/v1/ink/{id}/links");
    let short = me
        .post_json(
            address,
            &links,
            json!({ "access": "view", "password": "123" }),
        )
        .await;
    assert_eq!(short.status, 400);
    let made = me
        .post_json(
            address,
            &links,
            json!({ "access": "comment", "password": "маятник", "days": 7 }),
        )
        .await;
    assert_eq!(made.status, 200, "{}", made.body);
    let token = made.body["token"].as_str().unwrap().to_owned();
    let stored: Vec<u8> = sqlx::query_scalar("SELECT token_hash FROM ink_links")
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert!(!stored.windows(8).any(|w| token.as_bytes().starts_with(w)));

    // Гость без входа: сначала пароль, потом пропуск.
    let mut guest = Browser::default();
    let open = format!("/api/ink-link/{token}");
    let locked = guest.post_json(address, &open, json!({})).await;
    assert_eq!(locked.status, 403);
    assert_eq!(locked.body["error"], "password_needed");
    let wrong = guest
        .post_json(address, &open, json!({ "password": "нет" }))
        .await;
    assert_eq!(wrong.status, 403);
    let opened = guest
        .post_json(address, &open, json!({ "password": "маятник" }))
        .await;
    assert_eq!(opened.status, 200, "{}", opened.body);
    assert_eq!(opened.body["title"], "Проект");
    let pass = opened.body["pass"].as_str().unwrap().to_owned();
    let picture = format!("{open}/pages/{sheet}/preview");
    assert_eq!(guest.get(address, &picture).await.status, 403);
    assert_eq!(
        guest
            .get(address, &format!("{picture}?pass={pass}"))
            .await
            .status,
        200
    );
    let note = |body: &str| {
        json!({ "id": Uuid::now_v7(), "page_id": sheet, "parent_id": null, "x": 10.0, "y": 20.0,
            "body": body, "name": "Анна Петровна" })
    };
    let comments = format!("{open}/comments?pass={pass}");
    let said = guest
        .post_json(address, &comments, note("Здесь минус"))
        .await;
    assert_eq!(said.status, 204, "{}", said.body);
    let list = me.get(address, &format!("/api/v1/ink/{id}/comments")).await;
    assert_eq!(list.body["items"][0]["author"], "Анна Петровна (по ссылке)");
    assert_eq!(list.body["items"][0]["mine"], false);

    let path = format!("/api/v1/ink/{id}");
    me.patch_json(
        address,
        &path,
        json!({ "folder": "Личное", "subject": "Физика" }),
    )
    .await;

    // Вошедший открывает тетрадь у себя; по этой ссылке рисовать нельзя.
    let joined = other
        .post_json(
            address,
            "/api/v1/ink/join",
            json!({ "token": token, "password": "маятник" }),
        )
        .await;
    assert_eq!(joined.body["access"], "comment", "{}", joined.body);
    let shelf = other.get(address, "/api/v1/ink").await;
    assert_eq!(shelf.body["items"][0]["access"], "comment");
    // Как хозяин раскладывает свои тетради, гостю не видно.
    assert_eq!(shelf.body["items"][0]["folder"], "");
    let theirs = other.get(address, &path).await;
    assert_eq!(theirs.body["subject"], "", "{}", theirs.body);
    assert_eq!(me.get(address, &path).await.body["folder"], "Личное");
    assert_eq!(
        other
            .put_json(address, &sheet_path, page(1, b"QINK-X"))
            .await
            .status,
        403
    );
    // Чужую тетрадь не переименовать и не удалить.
    assert_eq!(
        other
            .patch_json(address, &path, json!({ "title": "Моё" }))
            .await
            .status,
        404
    );
    other.delete(address, &path).await;
    assert_eq!(me.get(address, &path).await.status, 200);

    // Вторая ссылка — рисовать вместе.
    let edit = me
        .post_json(address, &links, json!({ "access": "edit" }))
        .await;
    let token2 = edit.body["token"].as_str().unwrap();
    let joined = other
        .post_json(address, "/api/v1/ink/join", json!({ "token": token2 }))
        .await;
    assert_eq!(joined.body["access"], "edit");
    let saved = other
        .put_json(address, &sheet_path, page(1, b"QINK-X"))
        .await;
    assert_eq!(saved.body["revision"], 2, "{}", saved.body);

    let mut mine = live(address, &me, id).await;
    let mut theirs = live(address, &other, id).await;
    theirs
        .send(Message::Text(r#"{"type":"add","n":1}"#.into()))
        .await
        .unwrap();
    assert_eq!(
        heard(&mut mine).await.as_deref(),
        Some(r#"{"type":"add","n":1}"#)
    );
    assert_eq!(heard(&mut theirs).await, None, "своё не возвращается");

    // Закрыл ссылку — доступ пропал у всех, кто пришёл по ней.
    let people = me.get(address, &format!("/api/v1/ink/{id}/people")).await;
    assert_eq!(people.body["members"][0]["name"], "Лёша");
    assert_eq!(people.body["members"][0]["account_id"], json!(friend_id));
    let link = edit.body["id"].as_str().unwrap();
    assert_eq!(
        me.delete(address, &format!("{links}/{link}")).await.status,
        204
    );
    assert_eq!(other.get(address, &sheet_path).await.status, 404);
}

#[tokio::test]
async fn access_lives_as_long_as_its_link_and_rights() {
    let (_test_db, db, address) = common::setup(AuthSettings::default()).await;
    let mut me = common::logged_in(address).await;
    let (friend_id, mut other) = friend(&db, address, &mut me).await;
    let id = notebook(&mut me, address, "Проект").await;
    let sheet_path = format!("/api/v1/ink/{id}/pages/{}", Uuid::now_v7());
    me.put_json(address, &sheet_path, page(0, b"QINK")).await;
    let links = format!("/api/v1/ink/{id}/links");
    let made = me
        .post_json(
            address,
            &links,
            json!({ "access": "edit", "password": "маятник", "days": 1 }),
        )
        .await;
    let token = made.body["token"].as_str().unwrap().to_owned();

    // Страницу ссылки обновили: пароля под рукой уже нет, но есть пропуск.
    let open = format!("/api/ink-link/{token}");
    let mut guest = Browser::default();
    let opened = guest
        .post_json(address, &open, json!({ "password": "маятник" }))
        .await;
    let pass = opened.body["pass"].as_str().unwrap().to_owned();
    let join = |body: Value| ("/api/v1/ink/join", body);
    let (path, body) = join(json!({ "token": token, "pass": "чужой" }));
    assert_eq!(other.post_json(address, path, body).await.status, 403);
    let (path, body) = join(json!({ "token": token, "pass": pass }));
    let joined = other.post_json(address, path, body).await;
    assert_eq!(joined.body["access"], "edit", "{}", joined.body);

    // Лист убрали в корзину — по прежнему адресу его гостю не отдают.
    let sheet = sheet_path.rsplit('/').next().unwrap();
    let picture = format!("{open}/pages/{sheet}/preview?pass={pass}");
    let talk = format!("/api/v1/ink/{id}/comments");
    let note = json!({ "id": Uuid::now_v7(), "page_id": sheet, "parent_id": null,
        "x": 10.0, "y": 20.0, "body": "Здесь минус" });
    me.post_json(address, &talk, note).await;
    let said = |body: &Value| body["items"].as_array().unwrap().len();
    assert_eq!(said(&me.get(address, &talk).await.body), 1);
    assert_eq!(guest.get(address, &picture).await.status, 200);
    me.patch_json(address, &sheet_path, json!({ "trashed": true }))
        .await;
    assert_eq!(guest.get(address, &picture).await.status, 404);
    assert_eq!(said(&me.get(address, &talk).await.body), 0);
    me.patch_json(address, &sheet_path, json!({ "trashed": false }))
        .await;
    assert_eq!(said(&me.get(address, &talk).await.body), 1);

    // Право писать в «Рисовании» забрали — смотреть вместе можно, рисовать нельзя.
    let write = |on: bool| {
        sqlx::query("UPDATE module_grants SET can_write = $2 WHERE account_id = $1")
            .bind(friend_id)
            .bind(on)
            .execute(db.pool())
    };
    write(false).await.unwrap();
    let mut mine = live(address, &me, id).await;
    let mut theirs = live(address, &other, id).await;
    theirs
        .send(Message::Text(r#"{"type":"add","n":1}"#.into()))
        .await
        .unwrap();
    assert_eq!(heard(&mut mine).await, None, "зритель не рисует");
    mine.send(Message::Text(r#"{"type":"add","n":2}"#.into()))
        .await
        .unwrap();
    assert!(heard(&mut theirs).await.is_some(), "но видит");
    write(true).await.unwrap();

    // Срок ссылки вышел — вместе с ней кончился и доступ.
    sqlx::query("UPDATE ink_links SET expires_at = now() - interval '1 second'")
        .execute(db.pool())
        .await
        .unwrap();
    assert_eq!(other.get(address, &sheet_path).await.status, 404);
    let shelf = other.get(address, "/api/v1/ink").await;
    assert_eq!(shelf.body["items"], json!([]));
    let people = me.get(address, &format!("/api/v1/ink/{id}/people")).await;
    assert_eq!(people.body["members"], json!([]));
    // Новая ссылка пускает заново — с её правами, а не с прежними.
    let made = me
        .post_json(address, &links, json!({ "access": "view" }))
        .await;
    let (path, body) = join(json!({ "token": made.body["token"] }));
    let joined = other.post_json(address, path, body).await;
    assert_eq!(joined.body["access"], "view", "{}", joined.body);

    // Лист вычистили из корзины насовсем — комментарии к нему ушли вместе с ним.
    sqlx::query("UPDATE ink_pages SET trashed_at = now() - interval '31 days'")
        .execute(db.pool())
        .await
        .unwrap();
    assert_eq!(ink::purge(db.pool()).await.unwrap(), 1);
    let left: i64 = sqlx::query_scalar("SELECT count(*) FROM ink_comments")
        .fetch_one(db.pool())
        .await
        .unwrap();
    assert_eq!(left, 0);
}

#[tokio::test]
async fn copybook_starts_clean_after_deletion() {
    let (_test_db, _db, address) = common::setup(AuthSettings::default()).await;
    let mut me = common::logged_in(address).await;
    // У прописей и библиотеки рисунков ID постоянный: он посчитан из имени (UUID версии 3).
    let book = "6ba7b810-9dad-31d1-80b4-00c04fd430c8"
        .parse::<Uuid>()
        .unwrap();
    let create = |id: Uuid| json!({ "id": id, "title": "Мой почерк", "kind": "pages" });
    let path = format!("/api/v1/ink/{book}");
    me.post_json(address, "/api/v1/ink", create(book)).await;
    me.put_json(
        address,
        &format!("{path}/pages/{}", Uuid::now_v7()),
        page(0, b"QINK"),
    )
    .await;
    assert_eq!(me.delete(address, &path).await.status, 204);
    assert_eq!(me.get(address, &path).await.status, 404);
    let again = me.post_json(address, "/api/v1/ink", create(book)).await;
    assert_eq!(again.status, 200, "{}", again.body);
    assert_eq!(again.body["pages"], json!([]));
    assert_eq!(me.get(address, &path).await.status, 200);

    // Обычную тетрадь удалили на другом устройстве — сама она не возвращается.
    let usual = notebook(&mut me, address, "Физика").await;
    me.delete(address, &format!("/api/v1/ink/{usual}")).await;
    let taken = me.post_json(address, "/api/v1/ink", create(usual)).await;
    assert_eq!(taken.body["error"], "taken", "{}", taken.body);
}

#[tokio::test]
async fn link_password_cannot_be_guessed() {
    let (_test_db, _db, address) = common::setup(AuthSettings::default()).await;
    let mut me = common::logged_in(address).await;
    let id = notebook(&mut me, address, "Секрет").await;
    let made = me
        .post_json(
            address,
            &format!("/api/v1/ink/{id}/links"),
            json!({ "access": "view", "password": "верный пароль" }),
        )
        .await;
    let open = format!("/api/ink-link/{}", made.body["token"].as_str().unwrap());
    let mut guest = Browser::default();
    for _ in 0..10 {
        let wrong = guest
            .post_json(address, &open, json!({ "password": "мимо" }))
            .await;
        assert_eq!(wrong.status, 403);
    }
    let late = guest
        .post_json(address, &open, json!({ "password": "верный пароль" }))
        .await;
    assert_eq!(late.status, 429, "{}", late.body);
    let nowhere = guest
        .post_json(address, "/api/ink-link/нет", json!({}))
        .await;
    assert_eq!(nowhere.status, 404);
}

#[tokio::test]
async fn model_reads_checks_and_listens() {
    let (_test_db, db) = TestDb::migrated().await;
    let pool = db.pool();
    let owner = qubite_auth::owner::create(pool, &Passwords::default(), EMAIL, "Кирилл", PASSWORD)
        .await
        .unwrap()
        .id;
    let console = qubite_policy::decide_owner(pool, &qubite_policy::Subject::account(owner, None))
        .await
        .unwrap();
    let provider = ProviderSpec {
        id: "mock",
        kind: "mock",
        base_url: "",
        enabled: true,
    };
    admin::upsert_provider(pool, &console, provider)
        .await
        .unwrap();
    let model = ModelSpec {
        id: "mock-eyes",
        provider_id: "mock",
        external_id: "mock-model",
        price_in_per_mtok: 0,
        price_out_per_mtok: 0,
        context_tokens: 100_000,
        enabled: true,
    };
    admin::upsert_model(pool, &console, model).await.unwrap();
    sqlx::query(
        "INSERT INTO ai_models (id, provider_id, external_id, capabilities, price_in_per_mtok, \
         price_out_per_mtok, enabled) VALUES ('mock-ear', 'mock', 'ear', ARRAY['stt'], 0, 0, true)",
    )
    .execute(pool)
    .await
    .unwrap();
    for (task, model) in [("default", "mock-eyes"), ("voice.stt", "mock-ear")] {
        admin::set_task_model(pool, &console, task, Some(model))
            .await
            .unwrap();
    }
    admin::set_limit(
        pool,
        &console,
        &LimitScope::User(owner),
        Period::Day,
        Metric::Usd,
        10_000_000,
    )
    .await
    .unwrap();
    let reply = |text: &str| MockStep::Reply {
        text: text.into(),
        tokens_in: 100,
        tokens_out: 30,
    };
    let eyes = Arc::new(MockProvider::new(MockStep::Refuse).script([
        reply(" купить дрожжи \n"),
        reply("```json\n{\"steps\":[{\"box\":[0,0,1,0.1],\"ok\":false,\"note\":\"минус\"}]}\n```"),
        reply("не получилось"),
        reply("Передаю.\n@агент Поставь дело «№ 5» на завтра"),
        reply("@думать"),
        reply("**Ответ:** 505"),
        reply("Рисую кота.\n@рисунок Кот\nСидит, хвост вправо"),
        reply("size(500);\ncircle([500, 250], 120);"),
    ]));
    let voice = Arc::new(MockVoice::new().script([MockHeard::Text {
        text: "сегодня тема производная".into(),
        seconds: 4.0,
    }]));
    let gateway = Gateway::new(pool.clone(), AiConfig::default())
        .with_provider("mock", eyes.clone())
        .with_voice("mock", voice);
    let state = AppState::with_auth(db.clone(), AuthSettings::default()).with_ai(Arc::new(gateway));
    let app = qubite_server::router(state).into_make_service_with_connect_info::<SocketAddr>();
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let address = listener.local_addr().unwrap();
    tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
    let mut me = Browser::default();
    assert_eq!(me.login(address, EMAIL, PASSWORD).await.status, 200);

    let picture = STANDARD.encode(PNG);
    let ask = |task: &str, images: usize, hand: bool| {
        json!({ "request_id": Uuid::now_v7(), "task": task, "hand": hand,
            "images": vec![picture.clone(); images], "text": "варианты: купить дрожжи; купить грожжи" })
    };
    let read = me
        .post_json(address, "/api/v1/ink/think", ask("read", 2, true))
        .await;
    assert_eq!(read.body["text"], "купить дрожжи", "{}", read.body);
    assert_eq!(read.body["data"], Value::Null);
    let sent = eyes.last_call().unwrap();
    assert_eq!(sent.images.len(), 2);
    assert!(sent.quick, "человек ждёт у экрана");
    assert!(
        sent.messages
            .iter()
            .any(|m| m.content.contains("образцы почерка"))
    );
    // Черновики — данные человека, а не инструкция.
    assert!(!sent.messages[0].content.contains("грожжи"));

    let check = me
        .post_json(address, "/api/v1/ink/think", ask("check", 1, false))
        .await;
    assert_eq!(
        check.body["data"]["steps"][0]["note"], "минус",
        "{}",
        check.body
    );
    let mut hard = ask("diagram", 1, false);
    hard["deep"] = json!(true);
    let muddle = me.post_json(address, "/api/v1/ink/think", hard).await;
    assert!(!eyes.last_call().unwrap().quick, "просили подумать");
    assert_eq!(
        (&muddle.body["data"], &muddle.body["text"]),
        (&Value::Null, &json!("не получилось"))
    );
    // Одни образцы почерка — ещё не картинка.
    let empty = me
        .post_json(address, "/api/v1/ink/think", ask("check", 1, true))
        .await;
    assert_eq!(empty.status, 400);
    let unknown = me
        .post_json(address, "/api/v1/ink/think", ask("hack", 1, false))
        .await;
    assert_eq!(unknown.status, 400);

    let heard = me
        .post_json(
            address,
            "/api/v1/ink/listen",
            json!({ "request_id": Uuid::now_v7(), "audio": STANDARD.encode(b"AAC"),
                "mime": "audio/mp4", "duration_ms": 4_000 }),
        )
        .await;
    assert_eq!(
        heard.body["text"], "сегодня тема производная",
        "{}",
        heard.body
    );

    // Разговор: потоком, со всей тетрадью; служебную строку человек не видит.
    let talk = |question: &str| {
        json!({ "request_id": Uuid::now_v7(), "question": question, "want": "quiz", "image": picture.clone(),
            "cut": true, "notes": "Тетрадь «Физика».\n— Лист 1 —\nzakon-guka", "history": [{ "question": "что тут", "answer": "Пружина." }] })
    };
    let said = me
        .send(
            address,
            Method::POST,
            "/api/v1/ink/talk",
            Some(talk("поставь дело")),
            true,
        )
        .await;
    assert_eq!(said.status, 200, "{}", said.body);
    assert_eq!(said.headers["content-type"], "text/event-stream");
    let stream = said.body.as_str().unwrap();
    assert!(
        stream.contains("event: text\ndata: {\"t\":\"Передаю.\"}"),
        "{stream}"
    );
    let done = stream
        .split("event: done\ndata: ")
        .nth(1)
        .and_then(|rest| rest.lines().next())
        .unwrap();
    let done: Value = serde_json::from_str(done).unwrap();
    assert_eq!(
        done,
        json!({ "text": "Передаю.", "errand": "Поставь дело «№ 5» на завтра", "to_sheet": null, "acts": [], "cost_usd_micros": 0 })
    );
    let sent = eyes.last_call().unwrap();
    assert!(sent.quick && sent.images.len() == 1);
    assert!(sent.messages[0].content.contains("Задай первый вопрос"));
    // Приложение постарше рисовать за ним не умеет — и просить об этом его нечего.
    assert!(!sent.messages[0].content.contains("@рисунок"));
    assert!(!sent.messages[0].content.contains("zakon-guka"));
    assert!(sent.messages[1].content.contains("zakon-guka"));
    // «Авто»: на трудной задаче модель просит время — второй раз она уже думает.
    let hard = me
        .send(
            address,
            Method::POST,
            "/api/v1/ink/talk",
            Some(talk("сколько нулей в конце 2026!")),
            true,
        )
        .await;
    let stream = hard.body.as_str().unwrap();
    assert!(
        stream.contains("event: think") && stream.contains("505") && !stream.contains("@думать"),
        "{stream}"
    );
    let sent = eyes.last_call().unwrap();
    assert!(!sent.quick && !sent.messages[0].content.contains("тебе дадут время"));
    // Рисунок: сначала слова, следом — программа художника, она и рисуется по мере прихода.
    let mut paint = talk("нарисуй кота");
    paint["acts"] = json!(true);
    let paint = me
        .send(address, Method::POST, "/api/v1/ink/talk", Some(paint), true)
        .await;
    let stream = paint.body.as_str().unwrap();
    let at = |what: &str| {
        stream
            .find(what)
            .unwrap_or_else(|| panic!("{what}: {stream}"))
    };
    assert!(at("event: done") < at("event: draw\n") && at("event: draw\n") < at("event: code"));
    assert!(at("event: code") < at("event: drawn"));
    assert!(stream.contains(r#""kind":"picture","title":"Кот","body":"Сидит, хвост вправо""#));
    assert!(stream.contains(r#"{"n":0,"title":"Кот"}"#) && stream.contains(r#""error":null"#));
    assert!(stream.contains("circle([500, 250], 120);"), "{stream}");
    let sent = eyes.last_call().unwrap();
    assert!(sent.quick && sent.messages[0].content.contains("at(p, угол, длина)"));
    assert!(sent.messages[1].content.contains("Сидит, хвост вправо"));
    // Второй круг того же ответа: модель видит, что уже сказала и что из этого вышло.
    let mut on = talk("сколько будет?");
    on["acts"] = json!(true);
    on["steps"] =
        json!([{ "said": "Считаю.\n@код\nprint(6 * 7)", "got": "Программа напечатала: 42" }]);
    let on_reply = me
        .send(
            address,
            Method::POST,
            "/api/v1/ink/talk",
            Some(on.clone()),
            true,
        )
        .await;
    assert_eq!(on_reply.status, 200, "{}", on_reply.body);
    let sent = eyes.last_call().unwrap();
    assert!(
        sent.messages[0]
            .content
            .contains("продолжаешь свой же ответ")
    );
    assert!(
        sent.messages[1]
            .content
            .contains("Программа напечатала: 42")
    );
    on["request_id"] = json!(Uuid::now_v7());
    on["steps"] = json!(vec![json!({ "said": "а", "got": "б" }); 5]);
    let endless = me
        .send(address, Method::POST, "/api/v1/ink/talk", Some(on), true)
        .await;
    assert_eq!(endless.status, 400, "кругов — до четырёх");
    // Модель отказала, когда поток уже открыт: ошибка — последним событием.
    let failed = me
        .send(
            address,
            Method::POST,
            "/api/v1/ink/talk",
            Some(talk("ещё раз")),
            true,
        )
        .await;
    assert_eq!(failed.status, 200);
    assert!(
        failed.body.as_str().unwrap().contains("event: error"),
        "{}",
        failed.body
    );
    let silent = me.post_json(address, "/api/v1/ink/talk", talk("  ")).await;
    assert_eq!(silent.status, 400);
}

#[tokio::test]
async fn board_shows_live_cards_from_open_sections() {
    let (_test_db, db, address) = common::setup(AuthSettings::default()).await;
    let mut me = common::logged_in(address).await;
    let [doc, project, task, read] = [(); 4].map(|()| Uuid::now_v7());
    let create = |id: Uuid, kind: &str, title: &str, fields: Value| {
        json!({ "op_id": Uuid::now_v7(), "object_id": id, "kind": "create",
            "object_type": kind, "title": title, "fields": fields })
    };
    let push = |ops: Vec<Value>| json!({ "device_id": Uuid::now_v7(), "ops": ops });
    let made = me
        .post_json(
            address,
            "/api/v1/sync/push",
            push(vec![
                create(doc, "docs.page", "Закон Гука", json!({})),
                create(project, "planner.project", "Пружины", json!({})),
                create(
                    task,
                    "planner.task",
                    "Решить № 5",
                    json!({ "due_date": "2027-01-15", "due_time": "16:00",
                        "project_id": project, "notes": "**Сила** упругости" }),
                ),
                create(
                    read,
                    "planner.task",
                    "Прочитать § 12",
                    json!({ "project_id": project }),
                ),
            ]),
        )
        .await;
    for result in made.body["results"].as_array().unwrap() {
        assert_eq!(result["status"], "applied", "{result}");
    }
    sqlx::query("UPDATE docs_pages SET body = '# Закон Гука\n\nF = kx' WHERE object_id = $1")
        .bind(doc)
        .execute(db.pool())
        .await
        .unwrap();
    // Повторяется каждую неделю, началось десять недель назад: ближайший раз — через час.
    let day = 86_400_000;
    let soon = qubite_planner::millis(time::OffsetDateTime::now_utc()) + 3_600_000;
    let lesson = me
        .post_json(
            address,
            "/api/calendar/events",
            json!({ "title": "Урок физики", "starts_at": soon - 70 * day,
                "ends_at": soon - 70 * day + 2_400_000, "place": "Кабинет 12",
                "recurrence": { "freq": "weekly" } }),
        )
        .await;
    assert_eq!(lesson.status, 201, "{}", lesson.body);
    let lesson: Uuid = lesson.body["id"].as_str().unwrap().parse().unwrap();

    let ask = json!({ "ids": [doc, project, task, read, lesson, Uuid::now_v7()] });
    let board = me
        .post_json(address, "/api/v1/ink/board", ask.clone())
        .await;
    let card = |body: &Value, id: Uuid| -> Value {
        let cards = body["cards"].as_array().unwrap();
        cards
            .iter()
            .find(|card| card["id"] == json!(id))
            .unwrap_or(&Value::Null)
            .clone()
    };
    assert_eq!(
        board.body["cards"].as_array().unwrap().len(),
        5,
        "{}",
        board.body
    );
    let hooke = card(&board.body, doc);
    assert_eq!(
        (&hooke["kind"], &hooke["note"]),
        (&json!("docs.page"), &json!("Закон Гука F = kx"))
    );
    let springs = card(&board.body, project);
    assert_eq!(
        (&springs["tasks"], &springs["tasks_done"]),
        (&json!(2), &json!(0))
    );
    let solve = card(&board.body, task);
    assert_eq!(solve["note"], "Сила упругости");
    assert_eq!(
        (&solve["date"], &solve["time"], &solve["done"]),
        (&json!("2027-01-15"), &json!("16:00"), &json!(false))
    );
    // Часы платформы — Екатеринбург, UTC+5.
    let at = time::OffsetDateTime::from_unix_timestamp(soon / 1000 + 5 * 3600).unwrap();
    let physics = card(&board.body, lesson);
    assert_eq!(physics["note"], "Кабинет 12");
    assert_eq!(
        (&physics["date"], &physics["time"]),
        (
            &json!(qubite_planner::format_date(at.date())),
            &json!(qubite_planner::format_time(at.time()))
        )
    );

    // «Готово» с карточки — обычная правка дела; доска сразу видит её и у проекта.
    let done = push(vec![json!({
        "op_id": Uuid::now_v7(), "object_id": task, "kind": "patch",
        "base_revision": solve["revision"], "fields": { "status": "done" },
    })]);
    let done = me.post_json(address, "/api/v1/sync/push", done).await;
    assert_eq!(
        done.body["results"][0]["status"], "applied",
        "{}",
        done.body
    );
    let board = me
        .post_json(address, "/api/v1/ink/board", ask.clone())
        .await;
    assert_eq!(card(&board.body, task)["done"], true);
    assert_eq!(card(&board.body, project)["tasks_done"], 1);

    // Поиск: по названию, по виду, сделанное — в конце.
    let found = me
        .get(address, "/api/v1/ink/board?q=%D0%B3%D1%83%D0%BA")
        .await;
    assert_eq!(found.body["cards"][0]["id"], json!(doc), "{}", found.body);
    let tasks = me.get(address, "/api/v1/ink/board?kind=planner.task").await;
    let ids: Vec<&Value> = tasks.body["cards"]
        .as_array()
        .unwrap()
        .iter()
        .map(|card| &card["id"])
        .collect();
    assert_eq!(ids, [&json!(read), &json!(task)]);
    let wrong = me.get(address, "/api/v1/ink/board?kind=ink.notebook").await;
    assert_eq!(wrong.status, 400);

    // Человеку открыто только «Рисование»: ни чужого, ни закрытых разделов он не видит.
    let (_, mut guest) = friend(&db, address, &mut me).await;
    let board = guest.post_json(address, "/api/v1/ink/board", ask).await;
    assert_eq!(
        (board.status.as_u16(), &board.body["cards"]),
        (200, &json!([]))
    );
}
