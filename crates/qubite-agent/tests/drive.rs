//! «Диск» в инструментах агента (13.8): права Policy Gate, поиск, чтение текста,
//! папки/переименование/перенос/избранное/корзина, защита от циклов и откат из ленты.

use std::{collections::HashMap, future::Future, pin::Pin};

use qubite_agent::{
    Error, Outcome, RevertOutcome, Trigger, Who, call,
    drive::{
        self, BlobReader, CREATE_FOLDER_TOOL, GET_TOOL, MOVE_TOOL, READ_TOOL, RENAME_TOOL,
        SEARCH_TOOL, STAR_TOOL, TRASH_TOOL,
    },
    revert_action, start_run, tools,
};
use qubite_auth::{Passwords, accounts::NewAccount};
use qubite_testkit::TestDb;
use serde_json::json;
use sqlx::PgPool;
use uuid::Uuid;

struct MemBlobs(HashMap<[u8; 32], Vec<u8>>);

impl BlobReader for MemBlobs {
    fn read_prefix<'a>(
        &'a self,
        sha256: [u8; 32],
        size: u64,
        max_bytes: usize,
    ) -> Pin<Box<dyn Future<Output = std::result::Result<Vec<u8>, String>> + Send + 'a>> {
        let data = self.0.get(&sha256).cloned();
        Box::pin(async move {
            let bytes = data.ok_or_else(|| "файла нет в хранилище".to_owned())?;
            let end = usize::try_from(size)
                .unwrap_or(bytes.len())
                .min(max_bytes)
                .min(bytes.len());
            Ok(bytes[..end].to_vec())
        })
    }
}

async fn person(pool: &PgPool, email: &str, modules: &[&str]) -> Uuid {
    let id = qubite_auth::accounts::create(
        pool,
        &Passwords::default(),
        NewAccount {
            email,
            display_name: "",
            password: "пароль для теста",
            email_verified: true,
        },
        None,
    )
    .await
    .unwrap()
    .id;
    for module in modules {
        sqlx::query(
            "INSERT INTO module_grants (id, account_id, module_id, can_read, can_write) \
             VALUES ($1, $2, $3, true, true)",
        )
        .bind(Uuid::now_v7())
        .bind(id)
        .bind(module)
        .execute(pool)
        .await
        .unwrap();
    }
    id
}

async fn seed_file(
    pool: &PgPool,
    owner: Uuid,
    parent: Option<Uuid>,
    name: &str,
    mime: &str,
    sha: [u8; 32],
    size: i64,
) -> Uuid {
    sqlx::query(
        "INSERT INTO drive_blobs (sha256, size, look) VALUES ($1, $2, 'done') \
         ON CONFLICT (sha256) DO NOTHING",
    )
    .bind(sha.as_slice())
    .bind(size)
    .execute(pool)
    .await
    .unwrap();
    let id = Uuid::now_v7();
    sqlx::query(
        "INSERT INTO drive_items (id, owner_id, parent_id, kind, name, sha256, size, mime) \
         VALUES ($1, $2, $3, 'file', $4, $5, $6, $7)",
    )
    .bind(id)
    .bind(owner)
    .bind(parent)
    .bind(name)
    .bind(sha.as_slice())
    .bind(size)
    .bind(mime)
    .execute(pool)
    .await
    .unwrap();
    id
}

#[tokio::test]
async fn drive_tools_require_grant_and_isolate_accounts() {
    let (test_db, db) = TestDb::migrated().await;
    let pool = db.pool();

    let no_drive = person(pool, "nodrive@example.com", &["agent"]).await;
    let run = start_run(pool, no_drive, Trigger::Manual).await.unwrap();
    let agent = Who::agent(&run);
    assert!(matches!(
        call(pool, &agent, SEARCH_TOOL, json!({}), None, None).await,
        Err(Error::Denied(_))
    ));
    assert!(matches!(
        call(
            pool,
            &agent,
            CREATE_FOLDER_TOOL,
            json!({ "name": "Папка" }),
            None,
            None
        )
        .await,
        Err(Error::Denied(_))
    ));

    let alice = person(pool, "alice-drive@example.com", &["agent", drive::MODULE]).await;
    let bob = person(pool, "bob-drive@example.com", &["agent", drive::MODULE]).await;
    let secret_file = seed_file(pool, alice, None, "Секрет.txt", "text/plain", [7u8; 32], 5).await;

    let bob_run = start_run(pool, bob, Trigger::Manual).await.unwrap();
    let bob_agent = Who::agent(&bob_run);
    let Outcome::Read(found) = call(
        pool,
        &bob_agent,
        SEARCH_TOOL,
        json!({ "query": "Секрет" }),
        None,
        None,
    )
    .await
    .unwrap() else {
        panic!("expected read outcome");
    };
    assert_eq!(found.as_array().unwrap().len(), 0);
    assert!(matches!(
        call(
            pool,
            &bob_agent,
            GET_TOOL,
            json!({ "item_id": secret_file }),
            None,
            None
        )
        .await,
        Err(Error::NotFound)
    ));
    assert!(matches!(
        call(
            pool,
            &bob_agent,
            TRASH_TOOL,
            json!({ "item_id": secret_file }),
            None,
            None
        )
        .await,
        Err(Error::NotFound)
    ));
    test_db.drop_db().await;
}

#[tokio::test]
async fn drive_tools_lifecycle_read_guards_and_revert() {
    let (test_db, db) = TestDb::migrated().await;
    let pool = db.pool();

    let account = person(pool, "kirill-drive@example.com", &["agent", drive::MODULE]).await;
    let run = start_run(pool, account, Trigger::Manual).await.unwrap();
    let agent = Who::agent(&run);
    let owner = Who::owner(account, None);

    // 1. Создать папку и подпапку.
    let a_create = call(
        pool,
        &agent,
        CREATE_FOLDER_TOOL,
        json!({ "name": "Учёба" }),
        Some("разобрать файлы"),
        None,
    )
    .await
    .unwrap()
    .action()
    .unwrap();
    let study_id = a_create.changes[0].object_id;

    let a_sub = call(
        pool,
        &agent,
        CREATE_FOLDER_TOOL,
        json!({ "name": "Физика", "parent_id": study_id }),
        None,
        None,
    )
    .await
    .unwrap()
    .action()
    .unwrap();
    let phys_id = a_sub.changes[0].object_id;

    // Нельзя положить родителя в его подпапку (защита от цикла).
    assert!(matches!(
        call(
            pool,
            &agent,
            MOVE_TOOL,
            json!({ "item_id": study_id, "parent_id": phys_id }),
            None,
            None
        )
        .await,
        Err(Error::Invalid(_))
    ));

    // Дубль имени в той же папке — отказ.
    assert!(matches!(
        call(
            pool,
            &agent,
            CREATE_FOLDER_TOOL,
            json!({ "name": "Физика", "parent_id": study_id }),
            None,
            None
        )
        .await,
        Err(Error::Invalid(_))
    ));

    // 2. Текстовый и бинарный файлы + чтение.
    let text_bytes = "Конспект по механике: F = m * a\nВторой закон Ньютона."
        .as_bytes()
        .to_vec();
    let text_sha = [1u8; 32];
    let photo_sha = [2u8; 32];
    let note_id = seed_file(
        pool,
        account,
        None,
        "notes_1.md",
        "text/markdown",
        text_sha,
        text_bytes.len() as i64,
    )
    .await;
    let photo_id = seed_file(
        pool,
        account,
        None,
        "photo.jpg",
        "image/jpeg",
        photo_sha,
        10,
    )
    .await;

    let mut map = HashMap::new();
    map.insert(text_sha, text_bytes.clone());
    map.insert(photo_sha, vec![0xff; 10]);
    let blobs = MemBlobs(map);

    let Outcome::Read(read_val) = tools::call_with_drive(
        pool,
        &agent,
        READ_TOOL,
        json!({ "item_id": note_id }),
        None,
        None,
        Some(&blobs),
    )
    .await
    .unwrap() else {
        panic!("expected read outcome");
    };
    assert_eq!(read_val["truncated"], false);
    assert!(
        read_val["text"]
            .as_str()
            .unwrap()
            .contains("Второй закон Ньютона")
    );

    // Картинку читать как текст нельзя.
    assert!(matches!(
        tools::call_with_drive(
            pool,
            &agent,
            READ_TOOL,
            json!({ "item_id": photo_id }),
            None,
            None,
            Some(&blobs),
        )
        .await,
        Err(Error::Invalid(_))
    ));

    // 3. Переименовать, перенести в Учёба/Физика и добавить в избранное.
    let a_rename = call(
        pool,
        &agent,
        RENAME_TOOL,
        json!({ "item_id": note_id, "name": "Механика.md" }),
        Some("понятное имя"),
        None,
    )
    .await
    .unwrap()
    .action()
    .unwrap();
    let a_move = call(
        pool,
        &agent,
        MOVE_TOOL,
        json!({ "item_id": note_id, "parent_id": phys_id }),
        None,
        None,
    )
    .await
    .unwrap()
    .action()
    .unwrap();
    let a_star = call(
        pool,
        &agent,
        STAR_TOOL,
        json!({ "item_id": note_id, "starred": true }),
        None,
        None,
    )
    .await
    .unwrap()
    .action()
    .unwrap();

    // drive.get возвращает полный путь от корня.
    let Outcome::Read(got) = call(
        pool,
        &agent,
        GET_TOOL,
        json!({ "item_id": note_id }),
        None,
        None,
    )
    .await
    .unwrap() else {
        panic!("expected read outcome");
    };
    assert_eq!(got["name"], "Механика.md");
    assert_eq!(got["starred"], true);
    let path: Vec<&str> = got["path"]
        .as_array()
        .unwrap()
        .iter()
        .map(|p| p["name"].as_str().unwrap())
        .collect();
    assert_eq!(path, vec!["Учёба", "Физика"]);

    // 4. Убрать папку «Физика» в корзину (вместе с файлом внутри) и откатить!
    let a_trash = call(
        pool,
        &agent,
        TRASH_TOOL,
        json!({ "item_id": phys_id }),
        None,
        None,
    )
    .await
    .unwrap()
    .action()
    .unwrap();
    let trashed_pair: (bool, bool) = sqlx::query_as(
        "SELECT (SELECT trashed_at IS NOT NULL FROM drive_items WHERE id = $1), \
                (SELECT trashed_at IS NOT NULL FROM drive_items WHERE id = $2)",
    )
    .bind(phys_id)
    .bind(note_id)
    .fetch_one(pool)
    .await
    .unwrap();
    assert_eq!(trashed_pair, (true, true));

    // Откат корзины возвращает и папку, и файл внутри неё.
    let outcome = revert_action(pool, &owner, a_trash.id, false)
        .await
        .unwrap();
    assert!(matches!(outcome, RevertOutcome::Reverted { .. }));
    let live_pair: (bool, bool) = sqlx::query_as(
        "SELECT (SELECT trashed_at IS NULL FROM drive_items WHERE id = $1), \
                (SELECT trashed_at IS NULL FROM drive_items WHERE id = $2)",
    )
    .bind(phys_id)
    .bind(note_id)
    .fetch_one(pool)
    .await
    .unwrap();
    assert_eq!(live_pair, (true, true));

    // Откат избранного, переноса и переименования в обратном порядке.
    assert!(matches!(
        revert_action(pool, &owner, a_star.id, false).await.unwrap(),
        RevertOutcome::Reverted { .. }
    ));
    assert!(matches!(
        revert_action(pool, &owner, a_move.id, false).await.unwrap(),
        RevertOutcome::Reverted { .. }
    ));
    assert!(matches!(
        revert_action(pool, &owner, a_rename.id, false)
            .await
            .unwrap(),
        RevertOutcome::Reverted { .. }
    ));

    let restored: (String, Option<Uuid>, bool) = sqlx::query_as(
        "SELECT name, parent_id, starred FROM drive_items WHERE id = $1 AND trashed_at IS NULL",
    )
    .bind(note_id)
    .fetch_one(pool)
    .await
    .unwrap();
    assert_eq!(restored, ("notes_1.md".to_owned(), None, false));

    // Откат создания папки «Учёба» убирает её в корзину.
    assert!(matches!(
        revert_action(pool, &owner, a_create.id, false)
            .await
            .unwrap(),
        RevertOutcome::Reverted { .. }
    ));
    let study_trashed: bool =
        sqlx::query_scalar("SELECT trashed_at IS NOT NULL FROM drive_items WHERE id = $1")
            .bind(study_id)
            .fetch_one(pool)
            .await
            .unwrap();
    assert!(study_trashed);
    test_db.drop_db().await;
}

#[tokio::test]
async fn revoked_agent_grant_blocks_drive_reads() {
    let (test_db, db) = TestDb::migrated().await;
    let pool = db.pool();

    // Во время разговора отзывают грант «agent», оставляя «drive» — чтение Диска должно отказать.
    let user = person(pool, "no-agent@test.local", &["agent", drive::MODULE]).await;
    let run = start_run(pool, user, Trigger::Manual).await.unwrap();
    let sha = [9u8; 32];
    let file_id = seed_file(pool, user, None, "secret.txt", "text/plain", sha, 6).await;
    let mut blobs = HashMap::new();
    blobs.insert(sha, b"secret".to_vec());
    let blobs = MemBlobs(blobs);

    sqlx::query("DELETE FROM module_grants WHERE account_id = $1 AND module_id = 'agent'")
        .bind(user)
        .execute(pool)
        .await
        .unwrap();

    let who = Who::agent(&run);
    for (tool, args) in [
        (SEARCH_TOOL, json!({ "query": "secret" })),
        (GET_TOOL, json!({ "item_id": file_id })),
        (READ_TOOL, json!({ "item_id": file_id })),
    ] {
        let mut conn = pool.acquire().await.unwrap();
        let err = drive::read(&mut conn, &who, tool, args, Some(&blobs))
            .await
            .unwrap_err();
        assert!(
            matches!(err, Error::Denied(_)),
            "{tool}: ожидался отказ по agent grant, получили {err:?}"
        );
    }

    test_db.drop_db().await;
}
