//! «Рисование» (INK-005) через настоящий HTTP-сервер: страницы, конфликт, картинки,
//! поиск по рукописному тексту, PDF, чужой аккаунт и вопрос агенту.

mod common;

use std::{net::SocketAddr, sync::Arc};

use base64::{Engine, engine::general_purpose::STANDARD};
use common::{Browser, EMAIL, PASSWORD};
use qubite_ai::{
    AiConfig, Gateway, MockProvider, MockStep,
    admin::{self, LimitScope, Metric, ModelSpec, Period, ProviderSpec},
};
use qubite_auth::Passwords;
use qubite_server::{AppState, auth::AuthSettings};
use qubite_testkit::TestDb;
use serde_json::{Value, json};
use sqlx::PgPool;
use uuid::Uuid;

/// Подпись PNG и немного «содержимого»: серверу важны только первые байты.
const PNG: &[u8] = b"\x89PNG\r\n\x1a\nqubite";

fn page(base: i64, text: &str) -> Value {
    json!({
        "base_revision": base, "position": 1.0, "width": 1000.0, "height": 1414.0,
        "paper": "grid", "pdf_page": null, "data": STANDARD.encode(b"QINK"),
        "preview": STANDARD.encode(PNG), "text": text,
    })
}

async fn notebook(me: &mut Browser, address: SocketAddr, title: &str) -> Uuid {
    let id = Uuid::now_v7();
    let body = json!({ "id": id, "title": title, "kind": "pages" });
    let reply = me.post_json(address, "/api/v1/ink", body.clone()).await;
    assert_eq!(reply.status, 200, "{}", reply.body);
    // Повтор после обрыва связи не создаёт вторую тетрадь.
    assert_eq!(me.post_json(address, "/api/v1/ink", body).await.status, 200);
    id
}

#[tokio::test]
async fn pages_are_saved_found_and_never_silently_overwritten() {
    let (_test_db, _db, address) = common::setup(AuthSettings::default()).await;
    let mut me = common::logged_in(address).await;
    let id = notebook(&mut me, address, "Физика").await;
    let sheet = Uuid::now_v7();
    let path = format!("/api/v1/ink/{id}/pages/{sheet}");

    let saved = me
        .put_json(address, &path, page(0, "закон сохранения импульса"))
        .await;
    assert_eq!(saved.status, 200, "{}", saved.body);
    assert_eq!(saved.body["revision"], 1);

    // Вторая запись от той же версии — чужая правка, её нельзя затереть.
    let stale = me.put_json(address, &path, page(0, "другое")).await;
    assert_eq!(stale.status, 409);
    assert_eq!(stale.body["error"], "conflict");

    // Без картинки и текста прежние остаются.
    let mut again = page(1, "");
    again["preview"] = Value::Null;
    again["text"] = Value::Null;
    let saved = me.put_json(address, &path, again).await;
    assert_eq!(saved.body["revision"], 2, "{}", saved.body);

    let full = me.get(address, &path).await;
    assert_eq!(full.body["data"], STANDARD.encode(b"QINK"));
    assert_eq!(full.body["revision"], 2);

    let picture = me.get(address, &format!("{path}/preview")).await;
    assert_eq!(picture.status, 200);
    assert_eq!(picture.headers["content-type"], "image/png");
    assert_eq!(picture.headers["etag"], format!("\"{sheet}-2\""));
    let cover = me.get(address, &format!("/api/v1/ink/{id}/cover")).await;
    assert_eq!(cover.status, 200);
    assert_eq!(cover.headers["etag"], picture.headers["etag"]);

    // Поиск: по рукописному тексту в другой форме слова и по названию.
    for q in ["импульс", "физик"] {
        let found = me.get(address, &format!("/api/v1/ink?q={q}")).await;
        assert_eq!(
            found.body["items"][0]["id"],
            json!(id),
            "{q}: {}",
            found.body
        );
        assert_eq!(found.body["items"][0]["cover"]["page_id"], json!(sheet));
    }
    let none = me.get(address, "/api/v1/ink?q=химия").await;
    assert_eq!(none.body["items"], json!([]));

    // Плохие данные.
    for (field, value) in [
        ("paper", json!("wood")),
        ("width", json!(0)),
        ("preview", json!(STANDARD.encode(b"<svg/>"))),
        ("data", json!("не base64")),
    ] {
        let mut bad = page(2, "");
        bad[field] = value;
        assert_eq!(
            me.put_json(address, &path, bad).await.status,
            400,
            "{field}"
        );
    }

    assert_eq!(me.delete(address, &path).await.status, 204);
    assert_eq!(me.delete(address, &path).await.status, 204);
    let empty = me.get(address, &format!("/api/v1/ink/{id}")).await;
    assert_eq!(empty.body["pages"], json!([]));
}

#[tokio::test]
async fn rename_and_delete() {
    let (_test_db, _db, address) = common::setup(AuthSettings::default()).await;
    let mut me = common::logged_in(address).await;
    let id = notebook(&mut me, address, "Черновик").await;
    let path = format!("/api/v1/ink/{id}");
    let renamed = me
        .patch_json(address, &path, json!({ "title": " Алгебра \n 9 " }))
        .await;
    assert_eq!(renamed.body["title"], "Алгебра 9", "{}", renamed.body);
    assert_eq!(
        me.patch_json(address, &path, json!({ "title": " " }))
            .await
            .status,
        400
    );
    assert_eq!(me.delete(address, &path).await.status, 204);
    assert_eq!(me.delete(address, &path).await.status, 204);
    assert_eq!(me.get(address, &path).await.status, 404);
    // Удалённая тетрадь не воскресает от запоздалого создания.
    let late = me
        .post_json(
            address,
            "/api/v1/ink",
            json!({ "id": id, "title": "Черновик", "kind": "pages" }),
        )
        .await;
    assert_eq!(late.status, 409);
}

#[tokio::test]
async fn guest_and_unknown_notebook_get_nothing() {
    let (_test_db, _db, address) = common::setup(AuthSettings::default()).await;
    let mut me = common::logged_in(address).await;
    let id = notebook(&mut me, address, "Личное").await;
    let mut guest = Browser::default();
    assert_eq!(
        guest
            .get(address, &format!("/api/v1/ink/{id}"))
            .await
            .status,
        401
    );
    let other = Uuid::now_v7();
    assert_eq!(
        me.get(address, &format!("/api/v1/ink/{other}"))
            .await
            .status,
        404
    );
    assert_eq!(
        me.put_json(
            address,
            &format!("/api/v1/ink/{other}/pages/{other}"),
            page(0, "")
        )
        .await
        .status,
        404
    );
}

async fn gateway(pool: &PgPool, owner: Uuid, steps: Vec<MockStep>) -> Gateway {
    let console = qubite_policy::decide_owner(pool, &qubite_policy::Subject::account(owner, None))
        .await
        .unwrap();
    admin::upsert_provider(
        pool,
        &console,
        ProviderSpec {
            id: "mock",
            kind: "mock",
            base_url: "",
            enabled: true,
        },
    )
    .await
    .unwrap();
    admin::upsert_model(
        pool,
        &console,
        ModelSpec {
            id: "mock-eyes",
            provider_id: "mock",
            external_id: "mock-model",
            price_in_per_mtok: 0,
            price_out_per_mtok: 1_000_000,
            context_tokens: 100_000,
            enabled: true,
        },
    )
    .await
    .unwrap();
    admin::set_task_model(
        pool,
        &console,
        qubite_server::ink::ASK_TASK,
        Some("mock-eyes"),
    )
    .await
    .unwrap();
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
    let model = Arc::new(MockProvider::new(MockStep::Refuse).script(steps));
    Gateway::new(pool.clone(), AiConfig::default()).with_provider("mock", model)
}

#[tokio::test]
async fn agent_answers_about_the_circled_piece() {
    let (_test_db, db) = TestDb::migrated().await;
    let owner =
        qubite_auth::owner::create(db.pool(), &Passwords::default(), EMAIL, "Кирилл", PASSWORD)
            .await
            .unwrap()
            .id;
    let gateway = gateway(
        db.pool(),
        owner,
        vec![MockStep::Reply {
            text: "  p = mv = 6 кг·м/с\n".into(),
            tokens_in: 2_100,
            tokens_out: 30,
        }],
    )
    .await;
    let app = qubite_server::router(
        AppState::with_auth(db.clone(), AuthSettings::default()).with_ai(Arc::new(gateway)),
    )
    .into_make_service_with_connect_info::<SocketAddr>();
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let address = listener.local_addr().unwrap();
    tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
    let mut me = Browser::default();
    assert_eq!(me.login(address, EMAIL, PASSWORD).await.status, 200);

    let body = json!({
        "request_id": Uuid::now_v7(), "image": STANDARD.encode(PNG),
        "question": "Найди импульс",
    });
    let reply = me.post_json(address, "/api/v1/ink/ask", body.clone()).await;
    assert_eq!(reply.status, 200, "{}", reply.body);
    assert_eq!(reply.body["answer"], "p = mv = 6 кг·м/с");
    // Повтор того же действия не списывается второй раз.
    assert_ne!(
        me.post_json(address, "/api/v1/ink/ask", body).await.status,
        200
    );
    let bad = json!({ "request_id": Uuid::now_v7(), "image": STANDARD.encode(b"GIF89a") });
    assert_eq!(
        me.post_json(address, "/api/v1/ink/ask", bad).await.status,
        400
    );
}
