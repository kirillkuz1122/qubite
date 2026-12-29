//! Живые уведомления по WebSocket, общий порядок списков (`shelf`) и ИИ-разбор тетрадей (`ink/tidy`).

mod common;

use std::{net::SocketAddr, sync::Arc, time::Duration};

use base64::{Engine, engine::general_purpose::STANDARD};
use common::{Browser, EMAIL, PASSWORD};
use futures_util::StreamExt;
use qubite_ai::{
    AiConfig, Gateway, MockProvider, MockStep,
    admin::{self, LimitScope, Metric, ModelSpec, Period, ProviderSpec},
};
use qubite_auth::Passwords;
use qubite_server::{AppState, auth::AuthSettings};
use qubite_testkit::TestDb;
use serde_json::json;
use tokio_tungstenite::tungstenite::{Message, client::IntoClientRequest, http::HeaderValue};
use uuid::Uuid;

/// Реальный сжатый пустой лист QINK v2 (0 предметов).
const EMPTY_QINK_V2: &[u8] = &[
    81, 73, 78, 75, 2, 31, 139, 8, 0, 0, 0, 0, 0, 4, 255, 155, 203, 88, 173, 148, 147, 88, 153, 90,
    84, 172, 100, 165, 16, 93, 173, 148, 153, 2, 164, 13, 117, 20, 148, 242, 18, 115, 83, 129, 76,
    165, 11, 11, 47, 236, 190, 176, 239, 194, 78, 5, 67, 37, 160, 104, 89, 102, 113, 102, 82, 14,
    72, 162, 164, 168, 52, 21, 40, 144, 95, 144, 152, 156, 89, 82, 9, 210, 164, 103, 0, 228, 231,
    228, 39, 103, 167, 130, 204, 72, 75, 204, 41, 78, 173, 141, 5, 10, 21, 151, 84, 130, 117, 84,
    3, 89, 169, 5, 64, 41, 144, 186, 220, 196, 162, 244, 204, 60, 40, 167, 36, 51, 175, 4, 198, 76,
    205, 45, 200, 73, 44, 1, 91, 173, 84, 91, 203, 0, 0, 41, 231, 225, 208, 160, 0, 0, 0,
];

const PNG: &[u8] = b"\x89PNG\r\n\x1a\nqubite";

async fn setup_with_ai(replies: Vec<String>) -> (TestDb, qubite_db::Database, SocketAddr) {
    let (test_db, db) = TestDb::migrated().await;
    let pool = db.pool();
    let owner = qubite_auth::owner::create(pool, &Passwords::default(), EMAIL, "Кирилл", PASSWORD)
        .await
        .unwrap()
        .id;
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
            id: "mock-tidy",
            provider_id: "mock",
            external_id: "mock-model",
            price_in_per_mtok: 0,
            price_out_per_mtok: 0,
            context_tokens: 100_000,
            enabled: true,
        },
    )
    .await
    .unwrap();
    admin::set_task_model(pool, &console, "default", Some("mock-tidy"))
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

    let steps = replies.into_iter().map(|text| MockStep::Reply {
        text,
        tokens_in: 120,
        tokens_out: 80,
    });
    let provider = Arc::new(MockProvider::new(MockStep::Refuse).script(steps));
    let gateway = Gateway::new(pool.clone(), AiConfig::default()).with_provider("mock", provider);

    let state = AppState::with_auth(db.clone(), AuthSettings::default()).with_ai(Arc::new(gateway));
    let app = qubite_server::router(state).into_make_service_with_connect_info::<SocketAddr>();
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let address = listener.local_addr().unwrap();
    tokio::spawn(async move {
        axum::serve(listener, app).await.unwrap();
    });
    (test_db, db, address)
}

async fn create_notebook(me: &mut Browser, address: SocketAddr, id: Uuid, title: &str) {
    let reply = me
        .post_json(
            address,
            "/api/v1/ink",
            json!({ "id": id, "title": title, "kind": "pages" }),
        )
        .await;
    assert_eq!(reply.status, 200, "{}", reply.body);
}

async fn put_page(
    me: &mut Browser,
    address: SocketAddr,
    notebook_id: Uuid,
    data: &[u8],
    text: &str,
) {
    let page_id = Uuid::now_v7();
    let reply = me
        .put_json(
            address,
            &format!("/api/v1/ink/{notebook_id}/pages/{page_id}"),
            json!({
                "base_revision": 0,
                "position": 1.0,
                "width": 1000.0,
                "height": 1414.0,
                "paper": "grid",
                "pdf_page": null,
                "data": STANDARD.encode(data),
                "preview": STANDARD.encode(PNG),
                "text": text,
            }),
        )
        .await;
    assert_eq!(reply.status, 200, "{}", reply.body);
}

/// Новое уведомление (`POST /api/v1/notifications/test`) должно сразу будить `/api/v1/sync/ws`.
#[tokio::test]
async fn notification_wakes_sync_websocket() {
    let (_test_db, _db, address) = common::setup(AuthSettings::default()).await;
    let mut me = common::logged_in(address).await;

    let mut request = format!("ws://{address}/api/v1/sync/ws")
        .into_client_request()
        .unwrap();
    let session = me.session.as_deref().unwrap();
    request.headers_mut().insert(
        "cookie",
        HeaderValue::from_str(&format!("qubite_session={session}")).unwrap(),
    );
    request.headers_mut().insert(
        "origin",
        HeaderValue::from_str(&format!("http://{address}")).unwrap(),
    );

    let (mut ws, _) = tokio_tungstenite::connect_async(request).await.unwrap();
    let first = tokio::time::timeout(Duration::from_secs(5), ws.next())
        .await
        .unwrap()
        .unwrap()
        .unwrap();
    assert_eq!(first, Message::Text(r#"{"type":"ready"}"#.into()));

    // Пропускаем возможную подсказку `changed` от старта слушателя базы.
    while let Ok(Some(Ok(_))) = tokio::time::timeout(Duration::from_millis(120), ws.next()).await {}

    let sent = me
        .post_json(address, "/api/v1/notifications/test", json!({}))
        .await;
    assert_eq!(sent.status, 200, "{}", sent.body);

    let next = tokio::time::timeout(Duration::from_secs(5), ws.next())
        .await
        .unwrap()
        .unwrap()
        .unwrap();
    assert_eq!(next, Message::Text(r#"{"type":"changed"}"#.into()));
}

/// Общий порядок раздела (`GET/PUT /api/v1/shelf/{section}`): сохранение, дедупликация и LWW.
#[tokio::test]
async fn shelf_layout_last_write_wins() {
    let (_test_db, _db, address) = common::setup(AuthSettings::default()).await;
    let mut me = common::logged_in(address).await;

    // Неизвестный раздел — 400.
    let bad = me.get(address, "/api/v1/shelf/unknown").await;
    assert_eq!(bad.status, 400);

    // По умолчанию пусто.
    let empty = me.get(address, "/api/v1/shelf/ink").await;
    assert_eq!(empty.status, 200, "{}", empty.body);
    assert_eq!(empty.body["order"], json!([]));
    assert_eq!(empty.body["pinned"], json!([]));
    assert_eq!(empty.body["folders"], json!([]));

    // Сохраняем новый порядок с дубликатами — они схлопываются.
    let newer = me
        .put_json(
            address,
            "/api/v1/shelf/ink",
            json!({
                "order": ["f:Физика", "nb-1", "nb-1", "nb-2"],
                "pinned": ["nb-2"],
                "folders": ["Физика", "Химия", "Физика"],
                "updated_at": "2026-12-29T18:00:00Z",
            }),
        )
        .await;
    assert_eq!(newer.status, 200, "{}", newer.body);
    assert_eq!(newer.body["order"], json!(["f:Физика", "nb-1", "nb-2"]));
    assert_eq!(newer.body["pinned"], json!(["nb-2"]));
    assert_eq!(newer.body["folders"], json!(["Физика", "Химия"]));

    // Старое обновление проигрывает: сервер сохраняет и возвращает более свежее состояние.
    let stale = me
        .put_json(
            address,
            "/api/v1/shelf/ink",
            json!({
                "order": ["stale"],
                "pinned": [],
                "folders": [],
                "updated_at": "2026-12-29T17:00:00Z",
            }),
        )
        .await;
    assert_eq!(stale.status, 200, "{}", stale.body);
    assert_eq!(stale.body["order"], json!(["f:Физика", "nb-1", "nb-2"]));
    assert_eq!(stale.body["updated_at"], "2026-12-29T18:00:00Z");
}

/// ИИ-разбор тетрадей: авто-переименование (в ленте Агента), папки и пустышки по подтверждению,
/// правило «новая папка >= 2», пропуск и полный откат обоих пакетов.
#[tokio::test]
async fn ink_tidy_run_apply_skip_and_undo() {
    let nb_default = Uuid::now_v7();
    let nb_custom = Uuid::now_v7();
    let nb_existing_folder = Uuid::now_v7();
    let nb_empty_old = Uuid::now_v7();
    let nb_empty_fresh = Uuid::now_v7();
    let nb_service = Uuid::parse_str("a3bb189e-8bf9-3888-9912-ace4e6543002").unwrap();

    let ai_answer = json!({
        "items": [
            {
                "notebook_id": nb_default,
                "title": "Физика: закон Ома",
                "title_why": "Формула I = U / R на листе",
                "folder": "Физика",
                "folder_why": "Уже есть папка «Физика»"
            },
            {
                "notebook_id": nb_custom,
                "title": "Попытка переименовать чужое имя",
                "title_why": "Не должно сработать",
                "folder": "Редкая папка",
                "folder_why": "Только одна тетрадь — должно отброситься"
            }
        ]
    });
    let (_test_db, db, address) =
        setup_with_ai(vec![ai_answer.to_string(), ai_answer.to_string()]).await;
    let mut me = common::logged_in(address).await;

    // Существующая папка «Физика».
    create_notebook(&mut me, address, nb_existing_folder, "Кинематика").await;
    let moved = me
        .patch_json(
            address,
            &format!("/api/v1/ink/{nb_existing_folder}"),
            json!({ "folder": "Физика" }),
        )
        .await;
    assert_eq!(moved.status, 200, "{}", moved.body);

    // Тетрадь с именем по умолчанию и рукописным текстом.
    create_notebook(&mut me, address, nb_default, "Тетрадь, 29 декабря").await;
    put_page(
        &mut me,
        address,
        nb_default,
        b"non-empty-strokes",
        "Закон Ома I = U / R",
    )
    .await;

    // Тетрадь со своим названием — её переименовывать нельзя.
    create_notebook(&mut me, address, nb_custom, "Тетрадь по биологии").await;
    put_page(
        &mut me,
        address,
        nb_custom,
        b"non-empty-strokes",
        "Клетка и митоз",
    )
    .await;

    // Пустышка старше суток (должна попасть в предложения).
    create_notebook(&mut me, address, nb_empty_old, "Черновик, 27 декабря").await;
    put_page(&mut me, address, nb_empty_old, EMPTY_QINK_V2, "").await;
    sqlx::query("UPDATE objects SET updated_at = now() - interval '30 hours' WHERE id = $1")
        .bind(nb_empty_old)
        .execute(db.pool())
        .await
        .unwrap();

    // Свежая пустышка (младше суток — НЕ должна попасть в предложения).
    create_notebook(&mut me, address, nb_empty_fresh, "Черновик, 29 декабря").await;
    put_page(&mut me, address, nb_empty_fresh, EMPTY_QINK_V2, "").await;

    // Служебная тетрадь (UUID v3) — никогда не трогаем, даже если пустая и старая.
    create_notebook(&mut me, address, nb_service, "Мой почерк").await;
    sqlx::query("UPDATE objects SET updated_at = now() - interval '48 hours' WHERE id = $1")
        .bind(nb_service)
        .execute(db.pool())
        .await
        .unwrap();

    // Настройки по умолчанию.
    let initial = me.get(address, "/api/v1/ink/tidy").await;
    assert_eq!(initial.status, 200, "{}", initial.body);
    assert_eq!(initial.body["settings"]["titles"], "auto");
    assert_eq!(initial.body["settings"]["folders"], "ask");
    assert_eq!(initial.body["settings"]["empties"], "ask");
    assert_eq!(initial.body["settings"]["when_done"], true);

    // Запускаем разбор сейчас.
    let run = me
        .post_json(address, "/api/v1/ink/tidy/run", json!({}))
        .await;
    assert_eq!(run.status, 200, "{}", run.body);

    // Авто-название применилось сразу к nb_default, а к nb_custom — нет.
    assert_eq!(run.body["applied"], 1, "{}", run.body);
    let auto_batch = run.body["batch"].as_str().unwrap().to_owned();
    let nb1 = me.get(address, &format!("/api/v1/ink/{nb_default}")).await;
    assert_eq!(nb1.body["title"], "Физика: закон Ома");
    let nb2 = me.get(address, &format!("/api/v1/ink/{nb_custom}")).await;
    assert_eq!(nb2.body["title"], "Тетрадь по биологии");

    // Авто-действие записалось в ленту «Что сделал агент».
    let timeline = me.get(address, "/api/v1/agent/timeline").await;
    assert_eq!(timeline.status, 200, "{}", timeline.body);
    let timeline_str = timeline.body.to_string();
    assert!(timeline_str.contains("Физика: закон Ома"), "{timeline_str}");

    // В очереди `ask` — ровно 2 предложения: папка «Физика» для nb_default и корзина для nb_empty_old.
    // Новая папка «Редкая папка» (1 тетрадь < 2), свежая пустышка и служебная тетрадь отсеяны.
    let items = run.body["items"].as_array().unwrap();
    assert_eq!(items.len(), 2, "items={items:?}");
    let folder_item = items
        .iter()
        .find(|i| i["kind"] == "folder" && i["notebook_id"] == nb_default.to_string())
        .expect("предложение папки");
    let trash_item = items
        .iter()
        .find(|i| i["kind"] == "trash" && i["notebook_id"] == nb_empty_old.to_string())
        .expect("предложение корзины");

    // Пропускаем корзину — она исчезает и не вернётся на повторном запуске.
    let skipped = me
        .post_json(
            address,
            "/api/v1/ink/tidy/skip",
            json!({ "ids": [trash_item["id"]] }),
        )
        .await;
    assert_eq!(skipped.status, 204, "{}", skipped.body);

    // Принимаем папку, но поправляем имя папки прямо при подтверждении.
    let applied = me
        .post_json(
            address,
            "/api/v1/ink/tidy/apply",
            json!({ "items": [{ "id": folder_item["id"], "to": "Физика 9" }] }),
        )
        .await;
    assert_eq!(applied.status, 200, "{}", applied.body);
    assert_eq!(applied.body["applied"], 1);
    let manual_batch = applied.body["batch"].as_str().unwrap().to_owned();

    let nb1_after = me.get(address, &format!("/api/v1/ink/{nb_default}")).await;
    assert_eq!(nb1_after.body["folder"], "Физика 9");

    // Повторный прогон НЕ предлагает пропущенную пустышку снова.
    let run2 = me
        .post_json(address, "/api/v1/ink/tidy/run", json!({}))
        .await;
    assert_eq!(run2.status, 200, "{}", run2.body);
    let run2_items = run2.body["items"].as_array().unwrap();
    assert!(
        run2_items.is_empty(),
        "пропущенное не должно вернуться: {run2_items:?}"
    );

    // Откатываем ручной пакет (папка возвращается в пустую) и авто-пакет (название возвращается).
    let undo_manual = me
        .post_json(
            address,
            "/api/v1/ink/tidy/undo",
            json!({ "batch": manual_batch }),
        )
        .await;
    assert_eq!(undo_manual.status, 200, "{}", undo_manual.body);
    let undo_auto = me
        .post_json(
            address,
            "/api/v1/ink/tidy/undo",
            json!({ "batch": auto_batch }),
        )
        .await;
    assert_eq!(undo_auto.status, 200, "{}", undo_auto.body);

    let nb1_reverted = me.get(address, &format!("/api/v1/ink/{nb_default}")).await;
    assert_eq!(nb1_reverted.body["title"], "Тетрадь, 29 декабря");
    assert_eq!(nb1_reverted.body["folder"], "");

    // Повторный откат того же пакета — 409.
    let undo_again = me
        .post_json(
            address,
            "/api/v1/ink/tidy/undo",
            json!({ "batch": auto_batch }),
        )
        .await;
    assert_eq!(undo_again.status, 409);
}

#[tokio::test]
async fn ink_tidy_guards_stale_young_empty_and_agent_reverted() {
    let nb_auto = Uuid::now_v7();
    let nb_empty = Uuid::now_v7();
    let ai_answer = json!({
        "items": [{
            "notebook_id": nb_auto,
            "title": "Алгебра: матрицы",
            "title_why": "Матрицы на листе"
        }]
    });
    let (_test_db, db, address) = setup_with_ai(vec![
        ai_answer.to_string(),
        json!({ "items": [] }).to_string(),
    ])
    .await;
    let mut me = common::logged_in(address).await;

    // 1. Молодая пустышка (< 24 ч) не должна застрять в ink_tidy_seen.
    create_notebook(&mut me, address, nb_empty, "Черновик, 29 декабря").await;
    put_page(&mut me, address, nb_empty, EMPTY_QINK_V2, "").await;
    let run_young = me
        .post_json(address, "/api/v1/ink/tidy/run", json!({}))
        .await;
    assert_eq!(run_young.status, 200, "{}", run_young.body);
    assert!(run_young.body["items"].as_array().unwrap().is_empty());

    // Прошло 30 часов без правок тетради — повторный разбор находит пустышку.
    sqlx::query("UPDATE objects SET updated_at = now() - interval '30 hours' WHERE id = $1")
        .bind(nb_empty)
        .execute(db.pool())
        .await
        .unwrap();
    let run_old = me
        .post_json(address, "/api/v1/ink/tidy/run", json!({}))
        .await;
    assert_eq!(run_old.status, 200, "{}", run_old.body);
    let trash_id = run_old.body["items"]
        .as_array()
        .unwrap()
        .iter()
        .find(|i| i["kind"] == "trash" && i["notebook_id"] == nb_empty.to_string())
        .expect("старая пустышка должна попасть в предложения")["id"]
        .as_str()
        .unwrap()
        .to_owned();

    // 2. Человек успел заполнить пустышку — старое предложение не должно её удалить.
    put_page(&mut me, address, nb_empty, b"filled-strokes", "Конспект").await;
    let stale_apply = me
        .post_json(
            address,
            "/api/v1/ink/tidy/apply",
            json!({ "items": [{ "id": trash_id }] }),
        )
        .await;
    assert_eq!(stale_apply.status, 200, "{}", stale_apply.body);
    assert_eq!(stale_apply.body["applied"], 0);
    let still_alive = me.get(address, &format!("/api/v1/ink/{nb_empty}")).await;
    assert_eq!(still_alive.status, 200, "{}", still_alive.body);

    // 3. Автопереименование откачено через ленту Агента, потом человек дал своё имя:
    //    /ink/tidy/undo должен вернуть 409 и НЕ затереть новое имя.
    create_notebook(&mut me, address, nb_auto, "Тетрадь, 29 декабря").await;
    put_page(
        &mut me,
        address,
        nb_auto,
        b"strokes",
        "Матрицы и определитель",
    )
    .await;
    let run_auto = me
        .post_json(address, "/api/v1/ink/tidy/run", json!({}))
        .await;
    assert_eq!(run_auto.status, 200, "{}", run_auto.body);
    assert_eq!(run_auto.body["applied"], 1);
    let auto_batch = run_auto.body["batch"].as_str().unwrap().to_owned();

    let agent_revert = me
        .post_json(
            address,
            &format!("/api/v1/agent/batches/{auto_batch}/revert"),
            json!({ "force": true }),
        )
        .await;
    assert_eq!(agent_revert.status, 200, "{}", agent_revert.body);

    let renamed = me
        .patch_json(
            address,
            &format!("/api/v1/ink/{nb_auto}"),
            json!({ "title": "Своё новое имя" }),
        )
        .await;
    assert_eq!(renamed.status, 200, "{}", renamed.body);

    let tidy_undo = me
        .post_json(
            address,
            "/api/v1/ink/tidy/undo",
            json!({ "batch": auto_batch }),
        )
        .await;
    assert_eq!(tidy_undo.status, 409, "{}", tidy_undo.body);
    let kept = me.get(address, &format!("/api/v1/ink/{nb_auto}")).await;
    assert_eq!(kept.body["title"], "Своё новое имя");

    // 4. Реальное применение предложения убрать старую пустышку в корзину (проверка attachments).
    let nb_empty_trash = Uuid::now_v7();
    create_notebook(&mut me, address, nb_empty_trash, "Черновик, 20 декабря").await;
    put_page(&mut me, address, nb_empty_trash, EMPTY_QINK_V2, "").await;
    sqlx::query("UPDATE objects SET updated_at = now() - interval '30 hours' WHERE id = $1")
        .bind(nb_empty_trash)
        .execute(db.pool())
        .await
        .unwrap();
    let run_trash = me
        .post_json(address, "/api/v1/ink/tidy/run", json!({}))
        .await;
    assert_eq!(run_trash.status, 200, "{}", run_trash.body);
    let trash_item_id = run_trash.body["items"]
        .as_array()
        .unwrap()
        .iter()
        .find(|i| i["kind"] == "trash" && i["notebook_id"] == nb_empty_trash.to_string())
        .expect("предложение корзины")["id"]
        .as_str()
        .unwrap()
        .to_owned();
    let trashed = me
        .post_json(
            address,
            "/api/v1/ink/tidy/apply",
            json!({ "items": [{ "id": trash_item_id }] }),
        )
        .await;
    assert_eq!(trashed.status, 200, "{}", trashed.body);
    assert_eq!(trashed.body["applied"], 1);
}
