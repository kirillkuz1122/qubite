//! Адаптер ds-free (AI-008) на поддельном сервере: ответы, картинки, поток,
//! повторы, запасная модель и распознавание речи. В сеть не ходим.

use std::{sync::Arc, time::Duration};

use qubite_ai::{
    AiConfig, AiError, AiRequest, Gateway, Image, ListenRequest, MICROS_PER_USD, MockProvider,
    MockStep, Provider, ProviderCall, ProviderError, Untrusted,
    admin::{self, LimitScope, Metric, Period},
    catalog,
    ds_free::{self, DsFree, DsFreeConfig},
};
use qubite_kernel::Secret;
use qubite_policy::{Authorized, Flags, ModuleId, ModulePatch, Subject, UseAi};
use qubite_testkit::{
    TestDb,
    fake_http::{self, Action, FakeHttp},
};
use uuid::Uuid;

const KEY: &str = "ds-free-test-key";
const MODEL: &str = "ds_free:deepseek-v4.1-flash";

fn adapter(base_url: String) -> Arc<DsFree> {
    patient(base_url, Duration::from_secs(5))
}

fn patient(base_url: String, patience: Duration) -> Arc<DsFree> {
    Arc::new(
        DsFree::new(DsFreeConfig {
            base_url,
            api_key: Secret::new(KEY),
            patience,
        })
        .unwrap(),
    )
}

fn call(images: Vec<Image>) -> ProviderCall {
    ProviderCall {
        external_id: ds_free::CHAT_MODEL.into(),
        messages: vec![qubite_ai::ChatMessage {
            role: qubite_ai::Role::User,
            content: "Реши".into(),
        }],
        images,
        max_output_tokens: 500,
        input_tokens_estimate: 10,
        routing: qubite_ai::Routing::default(),
        account_id: Uuid::now_v7(),
        api_key: None,
        quick: false,
    }
}

fn answer(text: &str) -> Action {
    // Условная цена есть и у бесплатного сервиса — брать её нельзя.
    Action::Respond(
        200,
        serde_json::json!({
            "choices": [{ "message": { "content": text } }],
            "usage": { "prompt_tokens": 40, "completion_tokens": 900, "cost": 0.0005 },
        })
        .to_string(),
    )
}

fn stream(lines: &[&str]) -> Action {
    let body = lines.iter().map(|l| format!("data: {l}\n\n")).collect();
    Action::Reply(
        200,
        vec![("content-type", "text/event-stream".into())],
        body,
    )
}

#[tokio::test]
async fn asks_with_full_reasoning_and_ignores_nominal_price() {
    let fake = FakeHttp::start([], answer("12 м/с")).await;
    let image = Image {
        mime: "image/png".into(),
        data: b"PNG".to_vec(),
    };
    let reply = adapter(fake.base_url())
        .complete(&call(vec![image]))
        .await
        .unwrap();
    assert_eq!((reply.text.as_str(), reply.cost_usd), ("12 м/с", None));
    let sent = &fake.received()[0];
    assert_eq!(sent.line, "POST /api/v1/chat/completions HTTP/1.1");
    assert_eq!(
        sent.header("authorization"),
        Some(&*format!("Bearer {KEY}"))
    );
    let body: serde_json::Value = serde_json::from_str(&sent.body).unwrap();
    assert_eq!(body["reasoning_effort"], "max");
    assert_eq!(body["max_tokens"], 32_000, "рассуждение не съедает ответ");
    assert_eq!(
        body["messages"][0]["content"][1]["image_url"]["url"],
        "data:image/png;base64,UE5H"
    );
}

#[tokio::test]
async fn quick_answer_skips_reasoning() {
    let fake = FakeHttp::start([], answer("12 м/с")).await;
    let quick = ProviderCall {
        quick: true,
        ..call(vec![])
    };
    adapter(fake.base_url()).complete(&quick).await.unwrap();
    let body: serde_json::Value = serde_json::from_str(&fake.received()[0].body).unwrap();
    assert_eq!(body["reasoning_effort"], "none");
}

#[tokio::test]
async fn failures_before_the_answer_can_be_repeated() {
    let refused = |action| async move {
        let fake = FakeHttp::start([], action).await;
        adapter(fake.base_url())
            .complete(&call(vec![]))
            .await
            .unwrap_err()
    };
    for action in [
        Action::Respond(503, "{}".into()),
        Action::Respond(500, "{}".into()),
        Action::Close,
        answer(" "),
        Action::Respond(200, "не json".into()),
    ] {
        let error = refused(action.clone()).await;
        assert!(
            matches!(error, ProviderError::NotSent(_)),
            "{action:?}: {error}"
        );
    }
    let error = refused(Action::Respond(401, "{}".into())).await;
    assert!(matches!(error, ProviderError::Refused(_)), "{error}");
    let error = adapter(fake_http::closed_port_url().await)
        .complete(&call(vec![]))
        .await
        .unwrap_err();
    assert!(matches!(error, ProviderError::NotSent(_)), "{error}");
}

#[tokio::test]
async fn stream_shows_text_and_hides_reasoning() {
    let fake = FakeHttp::start(
        [
            stream(&[
                r#"{"choices":[{"delta":{"reasoning_content":"думаю"}}]}"#,
                r#"{"choices":[{"delta":{"content":"Две "}}]}"#,
                r#"{"choices":[{"delta":{"content":"силы"}}]}"#,
                r#"{"choices":[],"usage":{"prompt_tokens":5,"completion_tokens":7,"cost":0.1}}"#,
                "[DONE]",
            ]),
            // Оборвался, пока думал: человек ничего не увидел — можно повторить.
            stream(&[r#"{"choices":[{"delta":{"reasoning_content":"думаю"}}]}"#]),
            // Оборвался посреди ответа: повтор показал бы начало дважды.
            stream(&[r#"{"choices":[{"delta":{"content":"Две "}}]}"#]),
        ],
        Action::Close,
    )
    .await;
    let provider = adapter(fake.base_url());
    let (tx, mut rx) = tokio::sync::mpsc::unbounded_channel();
    let reply = provider.stream(&call(vec![]), tx.clone()).await.unwrap();
    assert_eq!((reply.text.as_str(), reply.tokens_out), ("Две силы", 7));
    assert_eq!(reply.cost_usd, None);
    assert_eq!(
        rx.recv().await.unwrap() + &rx.recv().await.unwrap(),
        "Две силы"
    );
    let error = provider.stream(&call(vec![]), tx.clone()).await;
    assert!(matches!(error, Err(ProviderError::NotSent(_))), "{error:?}");
    let error = provider.stream(&call(vec![]), tx).await;
    assert!(matches!(error, Err(ProviderError::Unknown(_))), "{error:?}");
}

/// Владелец с бюджетом, модели ds-free и бесплатная запасная `mock-spare`.
async fn ready(pool: &sqlx::PgPool) -> (Uuid, Authorized<UseAi>) {
    let owner = qubite_auth::owner::create(
        pool,
        &qubite_auth::Passwords::default(),
        "owner@qubite.ru",
        "",
        "пароль владельца",
    )
    .await
    .unwrap()
    .id;
    let console = qubite_policy::decide_owner(pool, &Subject::account(owner, None))
        .await
        .unwrap();
    let docs = ModuleId::new("docs").unwrap();
    let ready = ModulePatch {
        installed: Some(true),
        readiness: Some("stable".into()),
        ..ModulePatch::default()
    };
    qubite_policy::catalog::update(pool, &console, &docs, ready)
        .await
        .unwrap();
    let flags = Flags {
        read: true,
        ai: true,
        ..Flags::NONE
    };
    qubite_policy::grants::set(pool, &console, owner, &docs, flags, None)
        .await
        .unwrap();
    admin::set_limit(
        pool,
        &console,
        &LimitScope::User(owner),
        Period::Day,
        Metric::Usd,
        MICROS_PER_USD,
    )
    .await
    .unwrap();
    let auth = qubite_policy::decide::<UseAi>(pool, &Subject::account(owner, None), &docs)
        .await
        .unwrap();

    catalog::ensure_provider(pool, ds_free::PROVIDER_ID, "local", "", true)
        .await
        .unwrap();
    catalog::ensure_ds_free(pool).await.unwrap();
    catalog::ensure_ds_free(pool).await.unwrap(); // второй запуск ничего не ломает
    let listens: String =
        sqlx::query_scalar("SELECT model_id FROM ai_model_defaults WHERE task = 'voice.stt'")
            .fetch_one(pool)
            .await
            .unwrap();
    assert_eq!(
        listens, "ds_free:gigachat-asr",
        "речь — тоже через свой сервис"
    );
    assert_eq!(
        catalog::split_model_id(MODEL),
        ("ds_free", "deepseek-v4.1-flash")
    );
    catalog::ensure_provider(pool, "mock", "mock", "", true)
        .await
        .unwrap();
    sqlx::query(
        "INSERT INTO ai_models (id, provider_id, external_id, price_in_per_mtok, price_out_per_mtok, enabled) \
         VALUES ('mock-spare', 'mock', 'spare', 0, 0, true)",
    )
    .execute(pool)
    .await
    .unwrap();
    (owner, auth)
}

fn request(id: &str) -> AiRequest {
    AiRequest {
        request_id: id.into(),
        model: MODEL.into(),
        prompt: "Разбери мысль".into(),
        untrusted: vec![Untrusted::new("inbox", format!("молоко {id}"))],
        input_tokens: 0,
        max_output_tokens: 100,
        job_id: None,
        quick: false,
    }
}

#[tokio::test]
async fn silent_model_gives_way_to_the_spare() {
    let (test_db, db) = TestDb::migrated().await;
    let pool = db.pool();
    let (owner, auth) = ready(pool).await;
    let fake = FakeHttp::start([], Action::Hang).await;
    let gateway = |spare: MockStep| {
        Gateway::new(pool.clone(), AiConfig::default())
            .with_provider(
                ds_free::PROVIDER_ID,
                patient(fake.base_url(), Duration::from_millis(200)),
            )
            .with_provider("mock", Arc::new(MockProvider::new(spare)))
            .with_spare("mock-spare")
    };
    let answers = || MockStep::Reply {
        text: "Запасной ответ".into(),
        tokens_in: 1,
        tokens_out: 1,
    };
    let reply = gateway(answers())
        .complete(&auth, request("one"))
        .await
        .unwrap();
    assert_eq!(reply.text, "Запасной ответ");
    assert_eq!(fake.received().len(), 1, "молчащую второй раз не ждём");
    let (status, code): (String, String) =
        sqlx::query_as("SELECT status, error_code FROM ai_calls WHERE request_id = 'one'")
            .fetch_one(pool)
            .await
            .unwrap();
    assert_eq!(
        (status.as_str(), code.as_str()),
        ("failed_not_sent", "timeout")
    );

    // Ответ запасной потерялся по дороге — это отдельная новость, а не «модель недоступна».
    let lost = gateway(MockStep::DropAfterSend)
        .complete(&auth, request("two"))
        .await;
    assert!(
        matches!(lost, Err(AiError::ResultUnknown { .. })),
        "{lost:?}"
    );

    // Просят сто токенов, а рассуждающая модель может выдать тысячи: резерв считает их все.
    let console = qubite_policy::decide_owner(pool, &Subject::account(owner, None))
        .await
        .unwrap();
    admin::set_limit(
        pool,
        &console,
        &LimitScope::User(owner),
        Period::Day,
        Metric::Tokens,
        20_000,
    )
    .await
    .unwrap();
    let tight = gateway(answers()).complete(&auth, request("three")).await;
    assert!(
        matches!(tight, Err(AiError::BudgetExhausted { .. })),
        "{tight:?}"
    );
    db.close().await;
    test_db.drop_db().await;
}

#[tokio::test]
async fn gateway_retries_then_asks_the_spare_and_hears_speech() {
    let (test_db, db) = TestDb::migrated().await;
    let pool = db.pool();
    let (_, auth) = ready(pool).await;
    let busy = || Action::Respond(503, "{}".into());
    let heard = Action::Respond(
        200,
        r#"{"text":" купить молоко ","language":"ru","duration":2.4}"#.into(),
    );
    let fake = FakeHttp::start([busy(), answer("Готово"), busy(), busy(), heard], busy()).await;
    let provider = adapter(fake.base_url());
    let spare = Arc::new(MockProvider::new(MockStep::Reply {
        text: "Запасной ответ".into(),
        tokens_in: 1,
        tokens_out: 1,
    }));
    let config = AiConfig {
        timeout: Duration::from_millis(500),
        retry_delays: vec![Duration::from_millis(10)],
        ..AiConfig::default()
    };
    let gateway = Gateway::new(pool.clone(), config)
        .with_provider(ds_free::PROVIDER_ID, provider.clone())
        .with_voice(ds_free::PROVIDER_ID, provider)
        .with_provider("mock", spare.clone())
        .with_spare("mock-spare");
    assert_eq!(
        gateway.call_timeout(),
        Duration::from_millis(5_000 + 2_000 + 500),
        "HTTP ждёт самую терпеливую модель, а за ней — запасную"
    );

    // Занят → повтор → ответ. Условная цена не списана, и модель не заблокирована.
    let reply = gateway.complete(&auth, request("one")).await.unwrap();
    assert_eq!((reply.text.as_str(), reply.cost_usd), ("Готово", 0));
    // Не ответил и на повтор — отвечает запасная.
    let reply = gateway.complete(&auth, request("two")).await.unwrap();
    assert_eq!((reply.text.as_str(), spare.calls()), ("Запасной ответ", 1));

    let transcript = gateway
        .transcribe(
            &auth,
            ListenRequest {
                request_id: "voice".into(),
                model: "ds_free:gigachat-asr".into(),
                audio: b"OPUS".to_vec(),
                mime: "audio/webm".into(),
                language: Some("ru".into()),
                duration_ms: 1_500,
            },
        )
        .await
        .unwrap();
    assert_eq!(
        (transcript.text.as_str(), transcript.seconds),
        ("купить молоко", 3)
    );
    let sent = fake.received().pop().unwrap();
    assert_eq!(sent.line, "POST /api/v1/audio/transcriptions HTTP/1.1");
    assert!(sent.body.contains("gigachat-asr") && sent.body.contains("verbose_json"));

    // Речь распознаёт только речевая модель: текстовую ей не подсунуть.
    let mut wrong = request("three");
    wrong.model = "ds_free:gigachat-asr".into();
    assert!(matches!(
        gateway.complete(&auth, wrong).await,
        Err(AiError::ModelNotAllowed)
    ));
    db.close().await;
    test_db.drop_db().await;
}

// ---------------------------------------------------------------- веб-поиск

fn search_config(base_url: String) -> DsFreeConfig {
    DsFreeConfig {
        base_url,
        api_key: Secret::new(KEY),
        patience: Duration::from_secs(5),
    }
}

fn result(url: &str, title: &str, text: &str, highlights: &[&str]) -> serde_json::Value {
    serde_json::json!({
        "id": "item",
        "url": url,
        "title": title,
        "text": text,
        "highlights": highlights,
        "publishedDate": null,
    })
}

fn search_reply(results: Vec<serde_json::Value>) -> String {
    serde_json::json!({
        "requestId": "req-1",
        "resolvedSearchType": "auto",
        "searchTime": 0.4,
        "results": results,
    })
    .to_string()
}

#[tokio::test]
async fn web_search_asks_with_bearer_and_formats_results() {
    let reply = search_reply(vec![
        result(
            "https://example.com/page",
            "Заголовок страницы",
            "Текст страницы",
            &["Первая выдержка", "Вторая"],
        ),
        result(
            "https://another.dev/article",
            "Другой заголовок",
            "Другой текст",
            &[],
        ),
    ]);
    let fake = FakeHttp::start([], Action::Respond(200, reply)).await;
    let text = ds_free::web_search(&search_config(fake.base_url()), "  магазин молока  ")
        .await
        .unwrap();
    let sent = &fake.received()[0];
    assert_eq!(sent.line, "POST /api/v1/search/multitool-search HTTP/1.1");
    assert_eq!(
        sent.header("authorization"),
        Some(&*format!("Bearer {KEY}"))
    );
    let body: serde_json::Value = serde_json::from_str(&sent.body).unwrap();
    assert_eq!(body["query"], "магазин молока");
    assert_eq!(body["numResults"], 5);
    assert!(text.contains("1. Заголовок страницы"), "{text}");
    assert!(text.contains("https://example.com/page"), "{text}");
    assert!(
        text.contains("Первая выдержка … Вторая"),
        "выдержки из highlights: {text}"
    );
    assert!(text.contains("2. Другой заголовок"), "{text}");
    assert!(
        text.contains("Другой текст") && !text.contains("Текст страницы"),
        "без highlights берётся text: {text}"
    );
}

#[tokio::test]
async fn web_search_keeps_top_five_and_only_http_links() {
    let mut results = vec![
        result("javascript:alert(1)", "Плохая ссылка", "скрипт", &[]),
        result("file:///etc/passwd", "Файл", "файл", &[]),
        result("ftp://example.com/file", "ФТП", "файл", &[]),
    ];
    for index in 0..7 {
        results.push(result(
            &format!("https://example.com/{index}"),
            &format!("Заголовок {index}"),
            &format!("Текст {index}"),
            &[],
        ));
    }
    let fake = FakeHttp::start([], Action::Respond(200, search_reply(results))).await;
    let text = ds_free::web_search(&search_config(fake.base_url()), "вопрос")
        .await
        .unwrap();
    assert!(text.contains("1. Заголовок 0"), "{text}");
    assert!(text.contains("5. Заголовок 4"), "{text}");
    assert!(!text.contains("Заголовок 5"), "не больше пяти: {text}");
    assert!(
        !text.contains("Плохая ссылка") && !text.contains("javascript:"),
        "{text}"
    );
    assert!(!text.contains("Файл") && !text.contains("ФТП"), "{text}");
    assert_eq!(text.split("\n\n").count(), 5, "{text}");
}

#[tokio::test]
async fn web_search_says_when_nothing_usable_was_found() {
    let reply = search_reply(vec![
        result("javascript:alert(1)", "XSS", "", &[]),
        result("", "Пустая ссылка", "", &[]),
    ]);
    let fake = FakeHttp::start([], Action::Respond(200, reply)).await;
    let text = ds_free::web_search(&search_config(fake.base_url()), "вопрос")
        .await
        .unwrap();
    assert_eq!(text, "Ничего не найдено.");
}

#[tokio::test]
async fn web_search_rejects_bad_queries_before_asking() {
    let fake = FakeHttp::start([], Action::Respond(200, "{}".into())).await;
    let config = search_config(fake.base_url());
    for bad in ["   ".to_string(), "а".repeat(501)] {
        let error = ds_free::web_search(&config, &bad).await.unwrap_err();
        assert!(matches!(error, ProviderError::Refused(_)), "{error}");
    }
    assert!(fake.received().is_empty(), "запрос в сеть не ушёл");
}

#[tokio::test]
async fn web_search_does_not_follow_redirects() {
    let fake = FakeHttp::start(
        [],
        Action::Reply(
            302,
            vec![("location", "/api/v1/search/multitool-search".into())],
            String::new(),
        ),
    )
    .await;
    let error = ds_free::web_search(&search_config(fake.base_url()), "вопрос")
        .await
        .unwrap_err();
    assert!(matches!(error, ProviderError::Refused(_)), "{error}");
    assert_eq!(fake.received().len(), 1, "перенаправление не выполняем");
}

#[tokio::test]
async fn web_search_maps_service_errors_and_broken_connections() {
    let bad_key = FakeHttp::start(
        [],
        Action::Respond(401, r#"{"error":{"message":"bad key"}}"#.into()),
    )
    .await;
    let error = ds_free::web_search(&search_config(bad_key.base_url()), "вопрос")
        .await
        .unwrap_err();
    assert!(matches!(error, ProviderError::Refused(_)), "{error}");
    assert!(error.to_string().contains("bad key"), "{error}");

    let busy = FakeHttp::start([], Action::Respond(500, "{}".into())).await;
    let error = ds_free::web_search(&search_config(busy.base_url()), "вопрос")
        .await
        .unwrap_err();
    assert!(matches!(error, ProviderError::NotSent(_)), "{error}");

    let garbage = FakeHttp::start([], Action::Respond(200, "не json".into())).await;
    let error = ds_free::web_search(&search_config(garbage.base_url()), "вопрос")
        .await
        .unwrap_err();
    assert!(matches!(error, ProviderError::NotSent(_)), "{error}");

    let error = ds_free::web_search(&search_config(fake_http::closed_port_url().await), "вопрос")
        .await
        .unwrap_err();
    assert!(matches!(error, ProviderError::NotSent(_)), "{error}");
}

#[tokio::test]
async fn web_search_gives_up_after_the_timeout() {
    let fake = FakeHttp::start([], Action::Hang).await;
    let mut config = search_config(fake.base_url());
    config.patience = Duration::from_millis(100);
    let error = ds_free::web_search(&config, "вопрос").await.unwrap_err();
    assert!(matches!(error, ProviderError::Silent(_)), "{error}");
}

#[tokio::test]
async fn web_search_refuses_a_huge_body() {
    let fake = FakeHttp::start([], Action::Respond(200, "x".repeat(1_100_000))).await;
    let error = ds_free::web_search(&search_config(fake.base_url()), "вопрос")
        .await
        .unwrap_err();
    assert!(matches!(error, ProviderError::Unknown(_)), "{error}");
    assert!(error.to_string().contains("слишком большой"), "{error}");
}

#[tokio::test]
async fn web_search_clips_long_title_and_excerpt() {
    let title = "т".repeat(300);
    let text = "в".repeat(600);
    let reply = search_reply(vec![result("https://example.com/long", &title, &text, &[])]);
    let fake = FakeHttp::start([], Action::Respond(200, reply)).await;
    let out = ds_free::web_search(&search_config(fake.base_url()), "вопрос")
        .await
        .unwrap();
    assert!(out.contains("т".repeat(200).as_str()), "{out}");
    assert!(!out.contains("т".repeat(201).as_str()), "{out}");
    assert!(out.contains("в".repeat(400).as_str()), "{out}");
    assert!(!out.contains("в".repeat(401).as_str()), "{out}");
    assert!(out.contains("…"), "{out}");
}
