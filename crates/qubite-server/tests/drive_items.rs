//! «Диск»: папки, файлы, поиск, сортировки, переезд, корзина, место и уборка через
//! настоящий HTTP-сервер.

mod common;

use std::{
    collections::HashSet,
    net::SocketAddr,
    path::{Path, PathBuf},
    time::{Duration, SystemTime},
};

use axum::Router;
use common::{Browser, EMAIL, PASSWORD};
use qubite_auth::{Passwords, accounts::NewAccount};
use qubite_db::Database;
use qubite_objects::Sha256;
use qubite_server::{
    AppState,
    auth::AuthSettings,
    drive::{Drive, items, store::Store},
};
use qubite_testkit::TestDb;
use serde_json::{Value, json};
use uuid::Uuid;

/// Сервер с тем же состоянием, что у теста: свои папка хранилища и предел места.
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

fn unique_root() -> PathBuf {
    std::env::temp_dir().join(format!("qubite-drive-items-{}", Uuid::now_v7()))
}

fn enc(text: &str) -> String {
    let mut out = String::new();
    for byte in text.bytes() {
        match byte {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => {
                out.push(char::from(byte));
            }
            _ => out.push_str(&format!("%{byte:02X}")),
        }
    }
    out
}

/// Хеш содержимого, которого нет в хранилище: тестам о нём важна только строка в базе.
fn new_sha() -> Sha256 {
    let mut bytes = [0u8; 32];
    bytes[..16].copy_from_slice(Uuid::new_v4().as_bytes());
    bytes[16..].copy_from_slice(Uuid::new_v4().as_bytes());
    Sha256(bytes)
}

async fn insert_blob_row(db: &Database, sha: &Sha256, size: i64) {
    sqlx::query("INSERT INTO drive_blobs (sha256, size) VALUES ($1, $2)")
        .bind(sha.0.as_slice())
        .bind(size)
        .execute(db.pool())
        .await
        .unwrap();
}

async fn insert_file_row(
    db: &Database,
    owner: Uuid,
    parent: Option<Uuid>,
    name: &str,
    sha: &Sha256,
    size: i64,
) -> Uuid {
    let id = Uuid::now_v7();
    sqlx::query(
        "INSERT INTO drive_items \
             (id, owner_id, parent_id, kind, name, sha256, size, mime) \
         VALUES ($1, $2, $3, 'file', $4, $5, $6, 'application/octet-stream')",
    )
    .bind(id)
    .bind(owner)
    .bind(parent)
    .bind(name)
    .bind(sha.0.as_slice())
    .bind(size)
    .execute(db.pool())
    .await
    .unwrap();
    id
}

async fn seed_file(
    db: &Database,
    owner: Uuid,
    parent: Option<Uuid>,
    name: &str,
    size: i64,
) -> (Uuid, Sha256) {
    let sha = new_sha();
    insert_blob_row(db, &sha, size).await;
    let id = insert_file_row(db, owner, parent, name, &sha, size).await;
    (id, sha)
}

async fn set_modified(db: &Database, id: Uuid, days_ago: f64) {
    sqlx::query(
        "UPDATE drive_items SET modified_at = now() - make_interval(secs => $2) WHERE id = $1",
    )
    .bind(id)
    .bind(days_ago * 86_400.0)
    .execute(db.pool())
    .await
    .unwrap();
}

async fn seed_file_at(
    db: &Database,
    owner: Uuid,
    parent: Option<Uuid>,
    name: &str,
    size: i64,
    hours_ago: f64,
) -> Uuid {
    let sha = new_sha();
    insert_blob_row(db, &sha, size).await;
    let id = insert_file_row(db, owner, parent, name, &sha, size).await;
    set_modified(db, id, hours_ago / 24.0).await;
    id
}

fn names(body: &Value) -> Vec<String> {
    body["items"]
        .as_array()
        .unwrap()
        .iter()
        .map(|item| item["name"].as_str().unwrap().to_owned())
        .collect()
}

fn ids(body: &Value) -> Vec<Uuid> {
    body["items"]
        .as_array()
        .unwrap()
        .iter()
        .map(|item| item["id"].as_str().unwrap().parse().unwrap())
        .collect()
}

struct Setup {
    _test_db: TestDb,
    db: Database,
    address: SocketAddr,
    state: AppState,
    root: PathBuf,
    me: Browser,
    owner: Uuid,
}

impl Setup {
    async fn new() -> Self {
        let root = unique_root();
        Self::with_drive(Drive::local(&root), root).await
    }

    async fn with_quota(quota: i64) -> Self {
        let root = unique_root();
        let mut drive = Drive::local(&root);
        drive.quota = quota;
        Self::with_drive(drive, root).await
    }

    async fn with_drive(drive: Drive, root: PathBuf) -> Self {
        let (test_db, db) = TestDb::migrated().await;
        qubite_auth::owner::create(db.pool(), &Passwords::default(), EMAIL, "Кирилл", PASSWORD)
            .await
            .unwrap();
        let state = AppState::with_auth(db.clone(), AuthSettings::default()).with_drive(drive);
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
            db,
            address,
            state,
            root,
            me,
            owner,
        }
    }

    async fn folder(&mut self, parent: Option<Uuid>, name: &str) -> Uuid {
        let reply = self
            .me
            .post_json(
                self.address,
                "/api/v1/drive/folders",
                json!({ "parent_id": parent, "name": name }),
            )
            .await;
        assert_eq!(reply.status, 200, "{}", reply.body);
        reply.body["id"].as_str().unwrap().parse().unwrap()
    }

    async fn list(&mut self, query: &str) -> Value {
        let path = if query.is_empty() {
            "/api/v1/drive/items".to_owned()
        } else {
            format!("/api/v1/drive/items?{query}")
        };
        let reply = self.me.get(self.address, &path).await;
        assert_eq!(reply.status, 200, "{}", reply.body);
        reply.body
    }

    async fn trash(&mut self, ids: &[Uuid]) {
        let reply = self
            .me
            .post_json(self.address, "/api/v1/drive/trash", json!({ "ids": ids }))
            .await;
        assert_eq!(reply.status, 204, "{}", reply.body);
    }
}

/// Дерево папок меняют по очереди: две вкладки не замкнут папки в кольцо и не оставят живое
/// внутри корзины.
#[tokio::test]
async fn tree_changes_take_turns() {
    let mut s = Setup::new().await;
    let mut other = s.me.clone();
    for round in 0..6 {
        let a = s.folder(None, &format!("А {round}")).await;
        let b = s.folder(None, &format!("Б {round}")).await;
        let (first, second) = tokio::join!(
            s.me.post_json(
                s.address,
                "/api/v1/drive/move",
                json!({ "ids": [a], "parent_id": b }),
            ),
            other.post_json(
                s.address,
                "/api/v1/drive/move",
                json!({ "ids": [b], "parent_id": a }),
            ),
        );
        let mut statuses = [first.status, second.status];
        statuses.sort_unstable();
        assert_eq!(statuses, [204, 400], "{} {}", first.body, second.body);

        let c = s.folder(None, &format!("В {round}")).await;
        let (trashed, made) = tokio::join!(
            s.me.post_json(s.address, "/api/v1/drive/trash", json!({ "ids": [c] })),
            other.post_json(
                s.address,
                "/api/v1/drive/folders",
                json!({ "parent_id": c, "name": "внутри" }),
            ),
        );
        assert_eq!(trashed.status, 204, "{}", trashed.body);
        assert!(
            made.status == 200 || made.status == 404,
            "{} {}",
            made.status,
            made.body
        );
    }
    let orphans: i64 = sqlx::query_scalar(
        "SELECT count(*) FROM drive_items child JOIN drive_items parent ON parent.id = child.parent_id \
         WHERE child.trashed_at IS NULL AND parent.trashed_at IS NOT NULL",
    )
    .fetch_one(s.db.pool())
    .await
    .unwrap();
    assert_eq!(orphans, 0);
    // Кольцо выпало бы из корня: видны все шесть верхних папок.
    assert_eq!(s.list("").await["items"].as_array().unwrap().len(), 6);
}

#[tokio::test]
async fn folders_files_path_and_moves() {
    let mut s = Setup::new().await;
    let summer = s.folder(None, "Лето").await;
    let year = s.folder(Some(summer), "2026").await;
    let sea = s.folder(Some(year), "Море").await;

    // В одной папке двух живых тёзок нет; имя с косой чертой не годится; чужой папки нет.
    let dup =
        s.me.post_json(
            s.address,
            "/api/v1/drive/folders",
            json!({ "parent_id": null, "name": " Лето " }),
        )
        .await;
    assert_eq!(dup.status, 409, "{}", dup.body);
    assert_eq!(dup.body["error"], "exists");
    let bad =
        s.me.post_json(s.address, "/api/v1/drive/folders", json!({ "name": "а/б" }))
            .await;
    assert_eq!(bad.status, 400, "{}", bad.body);
    let missing =
        s.me.post_json(
            s.address,
            "/api/v1/drive/folders",
            json!({ "parent_id": Uuid::now_v7(), "name": "X" }),
        )
        .await;
    assert_eq!(missing.status, 404, "{}", missing.body);

    let (photo, _) = seed_file(&s.db, s.owner, Some(summer), "фото 1.jpg", 123).await;
    seed_file(&s.db, s.owner, Some(summer), "фото 2.jpg", 45).await;
    // В папку-файл создавать нельзя.
    let into_file =
        s.me.post_json(
            s.address,
            "/api/v1/drive/folders",
            json!({ "parent_id": photo, "name": "X" }),
        )
        .await;
    assert_eq!(into_file.status, 404, "{}", into_file.body);

    // Список папки: путь от корня до неё самой, папки сверху.
    let body = s.list(&format!("parent={summer}")).await;
    assert_eq!(names(&body), ["2026", "фото 1.jpg", "фото 2.jpg"]);
    assert_eq!(body["path"].as_array().unwrap().len(), 1);
    assert_eq!(body["path"][0]["id"], json!(summer));
    assert_eq!(body["path"][0]["name"], "Лето");
    assert!(body["next"].is_null());

    // Один файл: путь — только папки до него, сам файл не входит.
    let one =
        s.me.get(s.address, &format!("/api/v1/drive/items/{photo}"))
            .await;
    assert_eq!(one.status, 200, "{}", one.body);
    assert_eq!(one.body["item"]["name"], "фото 1.jpg");
    assert_eq!(one.body["path"].as_array().unwrap().len(), 1);
    assert_eq!(one.body["path"][0]["id"], json!(summer));
    // У папки путь включает её саму.
    let one_folder =
        s.me.get(s.address, &format!("/api/v1/drive/items/{sea}"))
            .await;
    let crumbs: Vec<&str> = one_folder.body["path"]
        .as_array()
        .unwrap()
        .iter()
        .map(|crumb| crumb["name"].as_str().unwrap())
        .collect();
    assert_eq!(crumbs, ["Лето", "2026", "Море"]);

    // Переименовать и звезда.
    let renamed =
        s.me.patch_json(
            s.address,
            &format!("/api/v1/drive/items/{photo}"),
            json!({ "name": "  фото 3.jpg " }),
        )
        .await;
    assert_eq!(renamed.status, 200, "{}", renamed.body);
    assert_eq!(renamed.body["name"], "фото 3.jpg");
    // Занятое имя у файла и у папки — 409.
    let clash =
        s.me.patch_json(
            s.address,
            &format!("/api/v1/drive/items/{photo}"),
            json!({ "name": "фото 2.jpg" }),
        )
        .await;
    assert_eq!(clash.status, 409, "{}", clash.body);
    let clash_folder =
        s.me.patch_json(
            s.address,
            &format!("/api/v1/drive/items/{year}"),
            json!({ "name": "фото 2.jpg" }),
        )
        .await;
    assert_eq!(clash_folder.status, 409, "{}", clash_folder.body);
    let bad_name =
        s.me.patch_json(
            s.address,
            &format!("/api/v1/drive/items/{photo}"),
            json!({ "name": "   " }),
        )
        .await;
    assert_eq!(bad_name.status, 400, "{}", bad_name.body);
    let starred =
        s.me.patch_json(
            s.address,
            &format!("/api/v1/drive/items/{photo}"),
            json!({ "starred": true }),
        )
        .await;
    assert_eq!(starred.status, 200, "{}", starred.body);
    assert_eq!(starred.body["starred"], true);
    assert_eq!(names(&s.list("view=starred").await), ["фото 3.jpg"]);
    let unstar =
        s.me.patch_json(
            s.address,
            &format!("/api/v1/drive/items/{photo}"),
            json!({ "starred": false }),
        )
        .await;
    assert_eq!(unstar.body["starred"], false);
    assert_eq!(names(&s.list("view=starred").await), Vec::<String>::new());

    // Переезд: тёзка на новом месте получает « (2)».
    let archive = s.folder(None, "Архив").await;
    let copy = s.folder(None, "Копия").await;
    let (report, _) = seed_file(&s.db, s.owner, Some(archive), "отчёт.txt", 10).await;
    seed_file(&s.db, s.owner, Some(copy), "отчёт.txt", 11).await;
    let moved =
        s.me.post_json(
            s.address,
            "/api/v1/drive/move",
            json!({ "ids": [report], "parent_id": copy }),
        )
        .await;
    assert_eq!(moved.status, 204, "{}", moved.body);
    let in_copy = s.list(&format!("parent={copy}")).await;
    let moved_item = in_copy["items"]
        .as_array()
        .unwrap()
        .iter()
        .find(|item| item["id"] == json!(report))
        .unwrap();
    assert_eq!(moved_item["name"], "отчёт (2).txt");
    assert_eq!(moved_item["parent_id"], json!(copy));
    assert_eq!(in_copy["items"].as_array().unwrap().len(), 2);

    // Папку в себя и в своих детей нельзя.
    for parent in [summer, year, sea] {
        let reply =
            s.me.post_json(
                s.address,
                "/api/v1/drive/move",
                json!({ "ids": [summer], "parent_id": parent }),
            )
            .await;
        assert_eq!(reply.status, 400, "{parent}: {}", reply.body);
    }
    // Чужого и незнакомого в переезде нет; всё или ничего.
    let unknown = Uuid::now_v7();
    let partial =
        s.me.post_json(
            s.address,
            "/api/v1/drive/move",
            json!({ "ids": [photo, unknown], "parent_id": sea }),
        )
        .await;
    assert_eq!(partial.status, 404, "{}", partial.body);
    let still =
        s.me.get(s.address, &format!("/api/v1/drive/items/{photo}"))
            .await;
    assert_eq!(still.body["item"]["parent_id"], json!(summer));
    let nowhere =
        s.me.post_json(
            s.address,
            "/api/v1/drive/move",
            json!({ "ids": [photo], "parent_id": unknown }),
        )
        .await;
    assert_eq!(nowhere.status, 404, "{}", nowhere.body);
    let empty =
        s.me.post_json(
            s.address,
            "/api/v1/drive/move",
            json!({ "ids": [], "parent_id": null }),
        )
        .await;
    assert_eq!(empty.status, 400, "{}", empty.body);
    // В корень.
    let home =
        s.me.post_json(
            s.address,
            "/api/v1/drive/move",
            json!({ "ids": [photo], "parent_id": null }),
        )
        .await;
    assert_eq!(home.status, 204, "{}", home.body);
    let one =
        s.me.get(s.address, &format!("/api/v1/drive/items/{photo}"))
            .await;
    assert_eq!(one.body["item"]["parent_id"], Value::Null);

    // В убранную в корзину папку переезжать нельзя — 404, и её список тоже 404.
    s.trash(&[copy]).await;
    let to_trash =
        s.me.post_json(
            s.address,
            "/api/v1/drive/move",
            json!({ "ids": [photo], "parent_id": copy }),
        )
        .await;
    assert_eq!(to_trash.status, 404, "{}", to_trash.body);
    let trashed_list =
        s.me.get(s.address, &format!("/api/v1/drive/items?parent={copy}"))
            .await;
    assert_eq!(trashed_list.status, 404, "{}", trashed_list.body);
}

#[tokio::test]
async fn trash_restore_delete_and_empty() {
    let mut s = Setup::new().await;
    let work = s.folder(None, "Работа").await;
    let reports = s.folder(Some(work), "Отчёты").await;
    let (total, _) = seed_file(&s.db, s.owner, Some(reports), "итог.txt", 100).await;
    let (draft, _) = seed_file(&s.db, s.owner, Some(work), "черновик.txt", 50).await;
    // Действующая ссылка на файл внутри папки закрывается вместе с ней.
    let link_id = Uuid::now_v7();
    sqlx::query("INSERT INTO drive_links (id, item_id, token, created_by) VALUES ($1, $2, $3, $4)")
        .bind(link_id)
        .bind(total)
        .bind(format!("t{}", Uuid::now_v7()))
        .bind(s.owner)
        .execute(s.db.pool())
        .await
        .unwrap();

    s.trash(&[work]).await;
    // В корне папки больше нет, в корзине — только то, что удалили руками.
    assert_eq!(names(&s.list("").await), Vec::<String>::new());
    assert_eq!(names(&s.list("view=trash").await), ["Работа"]);
    let revoked: Option<time::OffsetDateTime> =
        sqlx::query_scalar("SELECT revoked_at FROM drive_links WHERE id = $1")
            .bind(link_id)
            .fetch_one(s.db.pool())
            .await
            .unwrap();
    assert!(revoked.is_some());

    // Вернули — всё на месте, и вложенные тоже.
    let back =
        s.me.post_json(s.address, "/api/v1/drive/restore", json!({ "ids": [work] }))
            .await;
    assert_eq!(back.status, 204, "{}", back.body);
    assert_eq!(names(&s.list("").await), ["Работа"]);
    assert_eq!(
        names(&s.list(&format!("parent={work}")).await),
        ["Отчёты", "черновик.txt"]
    );
    assert_eq!(
        names(&s.list(&format!("parent={reports}")).await),
        ["итог.txt"]
    );
    assert_eq!(names(&s.list("view=trash").await), Vec::<String>::new());
    // Уже живое вернуть нельзя.
    let live_restore =
        s.me.post_json(s.address, "/api/v1/drive/restore", json!({ "ids": [work] }))
            .await;
    assert_eq!(live_restore.status, 404, "{}", live_restore.body);

    // Ребёнка убрали раньше родителя: при возврате родитель ещё в корзине — ребёнок в корень.
    s.trash(&[draft]).await;
    s.trash(&[work]).await;
    assert_eq!(
        names(&s.list("view=trash").await),
        ["Работа", "черновик.txt"]
    );
    let draft_back =
        s.me.post_json(
            s.address,
            "/api/v1/drive/restore",
            json!({ "ids": [draft] }),
        )
        .await;
    assert_eq!(draft_back.status, 204, "{}", draft_back.body);
    let root_now = s.list("").await;
    assert_eq!(names(&root_now), ["черновик.txt"]);
    assert_eq!(root_now["items"][0]["parent_id"], Value::Null);

    // Тёзка при возврате получает «(2)»: и у папки, и у файла с расширением.
    let twin = s.folder(None, "Дубль").await;
    s.trash(&[twin]).await;
    s.folder(None, "Дубль").await;
    let restore =
        s.me.post_json(s.address, "/api/v1/drive/restore", json!({ "ids": [twin] }))
            .await;
    assert_eq!(restore.status, 204, "{}", restore.body);
    let twins = s.list("").await;
    let restored = twins["items"]
        .as_array()
        .unwrap()
        .iter()
        .find(|item| item["id"] == json!(twin))
        .unwrap();
    assert_eq!(restored["name"], "Дубль (2)");
    assert_eq!(restored["parent_id"], Value::Null);
    assert_eq!(
        names(&twins)
            .iter()
            .filter(|name| name.starts_with("Дубль"))
            .count(),
        2
    );

    let (old_photo, _) = seed_file(&s.db, s.owner, None, "фото.jpg", 10).await;
    s.trash(&[old_photo]).await;
    seed_file(&s.db, s.owner, None, "фото.jpg", 11).await;
    let restore =
        s.me.post_json(
            s.address,
            "/api/v1/drive/restore",
            json!({ "ids": [old_photo] }),
        )
        .await;
    assert_eq!(restore.status, 204, "{}", restore.body);
    let one =
        s.me.get(s.address, &format!("/api/v1/drive/items/{old_photo}"))
            .await;
    assert_eq!(one.body["item"]["name"], "фото (2).jpg");

    // Насовсем: только из корзины.
    let live_delete =
        s.me.post_json(s.address, "/api/v1/drive/delete", json!({ "ids": [draft] }))
            .await;
    assert_eq!(live_delete.status, 404, "{}", live_delete.body);
    let unknown_delete =
        s.me.post_json(
            s.address,
            "/api/v1/drive/delete",
            json!({ "ids": [Uuid::now_v7()] }),
        )
        .await;
    assert_eq!(unknown_delete.status, 404, "{}", unknown_delete.body);
    // «Работа» всё ещё в корзине со вложенными; удаляем насовсем — пропадают все.
    let gone =
        s.me.post_json(s.address, "/api/v1/drive/delete", json!({ "ids": [work] }))
            .await;
    assert_eq!(gone.status, 204, "{}", gone.body);
    let left: i64 = sqlx::query_scalar("SELECT count(*) FROM drive_items WHERE id = ANY($1)")
        .bind(vec![work, reports, total])
        .fetch_one(s.db.pool())
        .await
        .unwrap();
    assert_eq!(left, 0);
    let restore_gone =
        s.me.post_json(
            s.address,
            "/api/v1/drive/restore",
            json!({ "ids": [total] }),
        )
        .await;
    assert_eq!(restore_gone.status, 404, "{}", restore_gone.body);

    // Очистить корзину: уходит только она, живое остаётся.
    let (old, _) = seed_file(&s.db, s.owner, None, "старое.txt", 5).await;
    s.trash(&[old]).await;
    let emptied = s.me.delete(s.address, "/api/v1/drive/trash").await;
    assert_eq!(emptied.status, 204, "{}", emptied.body);
    assert_eq!(names(&s.list("view=trash").await), Vec::<String>::new());
    let trash_left: i64 = sqlx::query_scalar(
        "SELECT count(*) FROM drive_items WHERE owner_id = $1 AND trashed_at IS NOT NULL",
    )
    .bind(s.owner)
    .fetch_one(s.db.pool())
    .await
    .unwrap();
    assert_eq!(trash_left, 0);
    assert!(names(&s.list("").await).contains(&"черновик.txt".to_owned()));
}

#[tokio::test]
async fn search_sorts_and_pages() {
    let mut s = Setup::new().await;
    let owner = s.owner;
    let photo1 = s.folder(None, "Фото 1").await;
    let photo2 = s.folder(None, "фото 2").await;
    let photo10 = s.folder(None, "Фото 10").await;
    let archive = s.folder(None, "Архив").await;
    for (id, days) in [(photo1, 3.0), (photo2, 1.0), (photo10, 2.0), (archive, 4.0)] {
        set_modified(&s.db, id, days).await;
    }
    seed_file_at(&s.db, owner, None, "фото 1.txt", 100, 120.0).await;
    seed_file_at(&s.db, owner, None, "фото 10.txt", 300, 1.0).await;
    seed_file_at(&s.db, owner, None, "Фото 2.txt", 200, 2.0).await;
    seed_file_at(&s.db, owner, None, "Отчёт 100%.pdf", 50, 3.0).await;
    seed_file_at(&s.db, owner, None, "под_черк.md", 60, 4.0).await;
    // Убранное в корзину поиск не находит.
    let (trashed_photo, _) = seed_file(&s.db, owner, None, "фото старое.txt", 70).await;
    s.trash(&[trashed_photo]).await;

    // Имя: папки сверху, регистр не важен, числа по величине.
    let body = s.list("").await;
    assert_eq!(
        names(&body),
        [
            "Архив",
            "Фото 1",
            "фото 2",
            "Фото 10",
            "Отчёт 100%.pdf",
            "под_черк.md",
            "фото 1.txt",
            "Фото 2.txt",
            "фото 10.txt",
        ]
    );

    // По дате: папки всё равно сверху, дальше новые.
    let body = s.list("sort=modified").await;
    assert_eq!(
        names(&body),
        [
            "фото 2",
            "Фото 10",
            "Фото 1",
            "Архив",
            "фото 10.txt",
            "Фото 2.txt",
            "Отчёт 100%.pdf",
            "под_черк.md",
            "фото 1.txt",
        ]
    );

    // По размеру: папки сверху, дальше большие.
    let body = s.list("sort=size").await;
    let listed = body["items"].as_array().unwrap();
    assert!(listed.len() > 4);
    assert!(listed[..4].iter().all(|item| item["kind"] == "folder"));
    let files: Vec<&str> = listed[4..]
        .iter()
        .map(|item| item["name"].as_str().unwrap())
        .collect();
    assert_eq!(
        files,
        [
            "фото 10.txt",
            "Фото 2.txt",
            "фото 1.txt",
            "под_черк.md",
            "Отчёт 100%.pdf",
        ]
    );

    // Поиск: часть имени без учёта регистра, знаки % и _ — обычные буквы.
    let found = s.list(&format!("q={}", enc("фото"))).await;
    assert_eq!(
        names(&found),
        [
            "Фото 1",
            "фото 2",
            "Фото 10",
            "фото 1.txt",
            "Фото 2.txt",
            "фото 10.txt",
        ]
    );
    assert!(found["path"].as_array().unwrap().is_empty());
    assert_eq!(
        names(&s.list(&format!("q={}", enc("ФОТО 10"))).await),
        ["Фото 10", "фото 10.txt"]
    );
    assert_eq!(
        names(&s.list(&format!("q={}", enc("%"))).await),
        ["Отчёт 100%.pdf"]
    );
    assert_eq!(
        names(&s.list(&format!("q={}", enc("_"))).await),
        ["под_черк.md"]
    );
    assert_eq!(
        names(&s.list(&format!("q={}", enc("ПОД_ЧЕРК"))).await),
        ["под_черк.md"]
    );
    // Поиск идёт по всему Диску: view и parent ему не важны.
    assert_eq!(
        names(&s.list(&format!("view=trash&q={}", enc("фото"))).await),
        [
            "Фото 1",
            "фото 2",
            "Фото 10",
            "фото 1.txt",
            "Фото 2.txt",
            "фото 10.txt",
        ]
    );

    // 501 файл: страница 500 строк и `next`; вторая страница — остаток.
    let many = s.folder(None, "Много").await;
    sqlx::query(
        "INSERT INTO drive_blobs (sha256, size) \
         SELECT decode(md5(g::text) || md5((g + 100000)::text), 'hex'), 10 \
         FROM generate_series(1, 501) g",
    )
    .execute(s.db.pool())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO drive_items (id, owner_id, parent_id, kind, name, sha256, size, mime, modified_at) \
         SELECT gen_random_uuid(), $1, $2, 'file', 'Снимок ' || g, \
                decode(md5(g::text) || md5((g + 100000)::text), 'hex'), 10, 'image/jpeg', \
                '2026-12-01T12:00:00Z'::timestamptz \
         FROM generate_series(1, 501) g",
    )
    .bind(owner)
    .bind(many)
    .execute(s.db.pool())
    .await
    .unwrap();

    let first = s.list(&format!("parent={many}")).await;
    assert_eq!(first["items"].as_array().unwrap().len(), 500);
    assert_eq!(first["next"], 500);
    assert_eq!(first["items"][0]["name"], "Снимок 1");
    assert_eq!(first["items"][499]["name"], "Снимок 500");
    let second = s.list(&format!("parent={many}&skip=500")).await;
    assert_eq!(second["items"].as_array().unwrap().len(), 1);
    assert_eq!(second["items"][0]["name"], "Снимок 501");
    assert!(second["next"].is_null());

    // Одинаковые даты и размеры: страницы не перекрываются за счёт довеска по id.
    let first = s.list(&format!("parent={many}&sort=modified")).await;
    let second = s
        .list(&format!("parent={many}&sort=modified&skip=500"))
        .await;
    let mut seen: HashSet<Uuid> = ids(&first).into_iter().collect();
    assert_eq!(seen.len(), 500);
    for id in ids(&second) {
        assert!(seen.insert(id));
    }
    assert_eq!(seen.len(), 501);
}

#[tokio::test]
async fn strangers_and_grants() {
    let mut s = Setup::new().await;
    let address = s.address;
    let owner = s.owner;
    let folder = s.folder(None, "Личное").await;
    let (secret, _) = seed_file(&s.db, owner, Some(folder), "секрет.txt", 42).await;
    let (trashed_secret, _) = seed_file(&s.db, owner, None, "в корзине.txt", 43).await;
    s.trash(&[trashed_secret]).await;

    // Без гранта модуль закрыт — 403 на любое действие.
    qubite_auth::accounts::create(
        s.db.pool(),
        &Passwords::default(),
        NewAccount {
            email: "stranger@qubite.ru",
            display_name: "Гость",
            password: "чужой пароль",
            email_verified: true,
        },
        None,
    )
    .await
    .unwrap();
    let mut no_grant = Browser::default();
    let reply = no_grant
        .login(address, "stranger@qubite.ru", "чужой пароль")
        .await;
    assert_eq!(reply.status, 200, "{:?}", reply.body);
    assert_eq!(
        no_grant.get(address, "/api/v1/drive/items").await.status,
        403
    );
    assert_eq!(
        no_grant.get(address, "/api/v1/drive/usage").await.status,
        403
    );
    let reply = no_grant
        .post_json(address, "/api/v1/drive/folders", json!({ "name": "Моя" }))
        .await;
    assert_eq!(reply.status, 403, "{}", reply.body);

    // Друг с грантом: своё можно, чужое и незнакомое — 404.
    let friend = qubite_auth::accounts::create(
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
            address,
            &format!("/api/owner/accounts/{}/grants/drive", friend.id),
            json!({ "read": true, "write": true, "manage": false, "ai": false }),
        )
        .await;
    assert!(grant.status.is_success(), "{} {}", grant.status, grant.body);
    let mut other = Browser::default();
    let reply = other
        .login(address, "friend@qubite.ru", "пароль друга")
        .await;
    assert_eq!(reply.status, 200, "{:?}", reply.body);
    assert_eq!(other.get(address, "/api/v1/drive/items").await.status, 200);

    let unknown = Uuid::now_v7();
    let checks = [
        (
            other
                .get(address, &format!("/api/v1/drive/items/{secret}"))
                .await,
            "get",
        ),
        (
            other
                .get(address, &format!("/api/v1/drive/items/{unknown}"))
                .await,
            "unknown get",
        ),
        (
            other
                .get(address, &format!("/api/v1/drive/items?parent={folder}"))
                .await,
            "parent",
        ),
        (
            other
                .get(address, &format!("/api/v1/drive/items?parent={unknown}"))
                .await,
            "unknown parent",
        ),
    ];
    for (reply, what) in checks {
        assert_eq!(reply.status, 404, "{what}: {}", reply.body);
    }
    let patches = [
        (
            format!("/api/v1/drive/items/{secret}"),
            json!({ "name": "моё" }),
        ),
        (
            format!("/api/v1/drive/items/{unknown}"),
            json!({ "starred": true }),
        ),
    ];
    for (path, body) in patches {
        let reply = other.patch_json(address, &path, body).await;
        assert_eq!(reply.status, 404, "{path}: {}", reply.body);
    }
    let posts = [
        ("/api/v1/drive/trash", json!({ "ids": [secret] })),
        ("/api/v1/drive/trash", json!({ "ids": [unknown] })),
        ("/api/v1/drive/restore", json!({ "ids": [trashed_secret] })),
        ("/api/v1/drive/delete", json!({ "ids": [trashed_secret] })),
        (
            "/api/v1/drive/move",
            json!({ "ids": [secret], "parent_id": null }),
        ),
        (
            "/api/v1/drive/folders",
            json!({ "parent_id": folder, "name": "Чужая" }),
        ),
    ];
    for (path, body) in posts {
        let reply = other.post_json(address, path, body).await;
        assert_eq!(reply.status, 404, "{path}: {}", reply.body);
    }

    // Свой файл не переезжает, если рядом чужой id: всё или ничего.
    let reply = other
        .post_json(address, "/api/v1/drive/folders", json!({ "name": "Моя" }))
        .await;
    assert_eq!(reply.status, 200, "{}", reply.body);
    let friend_folder: Uuid = reply.body["id"].as_str().unwrap().parse().unwrap();
    let (own_file, _) = seed_file(&s.db, friend.id, None, "свой.txt", 5).await;
    let mixed = other
        .post_json(
            address,
            "/api/v1/drive/move",
            json!({ "ids": [own_file, secret], "parent_id": friend_folder }),
        )
        .await;
    assert_eq!(mixed.status, 404, "{}", mixed.body);
    let still = other
        .get(address, &format!("/api/v1/drive/items/{own_file}"))
        .await;
    assert_eq!(still.body["item"]["parent_id"], Value::Null);
    // Чужое не находится поиском.
    let found = other
        .get(address, &format!("/api/v1/drive/items?q={}", enc("секрет")))
        .await;
    assert_eq!(names(&found.body), Vec::<String>::new());

    // Право только на чтение: список можно, менять — нельзя.
    let reader = qubite_auth::accounts::create(
        s.db.pool(),
        &Passwords::default(),
        NewAccount {
            email: "reader@qubite.ru",
            display_name: "Читатель",
            password: "пароль читателя",
            email_verified: true,
        },
        None,
    )
    .await
    .unwrap();
    let grant =
        s.me.put_json(
            address,
            &format!("/api/owner/accounts/{}/grants/drive", reader.id),
            json!({ "read": true, "write": false, "manage": false, "ai": false }),
        )
        .await;
    assert!(grant.status.is_success(), "{} {}", grant.status, grant.body);
    let mut view_only = Browser::default();
    let reply = view_only
        .login(address, "reader@qubite.ru", "пароль читателя")
        .await;
    assert_eq!(reply.status, 200, "{:?}", reply.body);
    assert_eq!(
        view_only.get(address, "/api/v1/drive/items").await.status,
        200
    );
    let reply = view_only
        .post_json(
            address,
            "/api/v1/drive/folders",
            json!({ "name": "Нельзя" }),
        )
        .await;
    assert_eq!(reply.status, 403, "{}", reply.body);
}

#[tokio::test]
async fn usage_counts_unique_content() {
    let mut s = Setup::with_quota(1000).await;
    let owner = s.owner;
    // Одинаковое содержимое считается один раз; живое и корзина — раздельно.
    let shared = new_sha();
    insert_blob_row(&s.db, &shared, 100).await;
    insert_file_row(&s.db, owner, None, "первый.txt", &shared, 100).await;
    insert_file_row(&s.db, owner, None, "второй.txt", &shared, 100).await;

    let with_trash = new_sha();
    insert_blob_row(&s.db, &with_trash, 200).await;
    insert_file_row(&s.db, owner, None, "живой.txt", &with_trash, 200).await;
    let trashed_twin = insert_file_row(&s.db, owner, None, "в корзине.txt", &with_trash, 200).await;
    s.trash(&[trashed_twin]).await;

    let only_trash = new_sha();
    insert_blob_row(&s.db, &only_trash, 300).await;
    let only_trash_item =
        insert_file_row(&s.db, owner, None, "только в корзине.txt", &only_trash, 300).await;
    s.trash(&[only_trash_item]).await;

    // Строка содержимого без единого файла место не занимает.
    insert_blob_row(&s.db, &new_sha(), 50).await;

    let usage = s.me.get(s.address, "/api/v1/drive/usage").await;
    assert_eq!(usage.status, 200, "{}", usage.body);
    assert_eq!(usage.body["used"], 300, "{}", usage.body);
    assert_eq!(usage.body["trash"], 300, "{}", usage.body);
    assert_eq!(usage.body["quota"], 1000);
    assert_eq!(usage.body["free"], 400);
    assert_eq!(usage.body["online"], true);
    assert_eq!(usage.body["second_copy"], false);

    let gone =
        s.me.post_json(
            s.address,
            "/api/v1/drive/delete",
            json!({ "ids": [only_trash_item] }),
        )
        .await;
    assert_eq!(gone.status, 204, "{}", gone.body);
    let usage = s.me.get(s.address, "/api/v1/drive/usage").await;
    assert_eq!(usage.body["used"], 300);
    assert_eq!(usage.body["trash"], 0);
    assert_eq!(usage.body["free"], 700);
}

#[tokio::test]
async fn usage_is_not_an_error_when_storage_is_silent() {
    let root = unique_root();
    let mut drive = Drive::local(&root);
    drive.quota = 1000;
    // Закрытый порт: кладовщик молчит.
    drive.store = Store::keeper("http://127.0.0.1:1", &"s".repeat(32)).unwrap();
    let mut s = Setup::with_drive(drive, root).await;
    let owner = s.owner;
    let live = new_sha();
    insert_blob_row(&s.db, &live, 100).await;
    insert_file_row(&s.db, owner, None, "живой.txt", &live, 100).await;
    let trashed = new_sha();
    insert_blob_row(&s.db, &trashed, 200).await;
    let trashed_item = insert_file_row(&s.db, owner, None, "в корзине.txt", &trashed, 200).await;
    s.trash(&[trashed_item]).await;

    let usage = s.me.get(s.address, "/api/v1/drive/usage").await;
    assert_eq!(usage.status, 200, "{}", usage.body);
    assert_eq!(usage.body["online"], false);
    assert_eq!(usage.body["used"], 100);
    assert_eq!(usage.body["trash"], 200);
    assert_eq!(usage.body["quota"], 1000);
    assert_eq!(usage.body["free"], 0);
    assert_eq!(usage.body["second_copy"], false);
}

fn blob_path(root: &Path, sha: &Sha256) -> PathBuf {
    let hex = sha.to_hex();
    root.join("files")
        .join("blobs")
        .join(&hex[0..2])
        .join(&hex[2..4])
        .join(hex)
}

fn age_file(path: &Path, days: u64) {
    let file = std::fs::OpenOptions::new().write(true).open(path).unwrap();
    let when = SystemTime::now() - Duration::from_secs(days * 24 * 60 * 60);
    file.set_modified(when).unwrap();
}

async fn store_bytes(drive: &Drive, bytes: &[u8]) -> Sha256 {
    let upload = Uuid::now_v7();
    drive
        .store
        .append(upload, 0, axum::body::Bytes::copy_from_slice(bytes))
        .await
        .unwrap();
    let done = drive
        .store
        .finish(upload, bytes.len() as u64)
        .await
        .unwrap();
    Sha256::from_hex(&done.sha256).unwrap()
}

struct UploadSeed<'a> {
    name: &'a str,
    size: i64,
    received: i64,
    state: &'a str,
    days_ago: i32,
}

async fn insert_upload(db: &Database, id: Uuid, owner: Uuid, seed: UploadSeed<'_>) {
    sqlx::query(
        "INSERT INTO drive_uploads \
             (id, owner_id, name, size, modified_at, received, state, created_at, touched_at) \
         VALUES ($1, $2, $3, $4, now(), $5, $6, \
                 now() - make_interval(days => $7), now() - make_interval(days => $7))",
    )
    .bind(id)
    .bind(owner)
    .bind(seed.name)
    .bind(seed.size)
    .bind(seed.received)
    .bind(seed.state)
    .bind(seed.days_ago)
    .execute(db.pool())
    .await
    .unwrap();
}

#[tokio::test]
async fn cleanup_removes_only_unused_content() {
    let mut s = Setup::new().await;
    let root = s.root.clone();
    let owner = s.owner;
    let store = Drive::local(&root);

    // A: файл удалили насовсем — содержимое ещё лежит в базе и хранилище.
    let sha_a = store_bytes(&store, format!("мёртвый {}", Uuid::now_v7()).as_bytes()).await;
    insert_blob_row(&s.db, &sha_a, 30).await;
    let item_a = insert_file_row(&s.db, owner, None, "удалённый.txt", &sha_a, 30).await;
    s.trash(&[item_a]).await;
    let gone =
        s.me.post_json(
            s.address,
            "/api/v1/drive/delete",
            json!({ "ids": [item_a] }),
        )
        .await;
    assert_eq!(gone.status, 204, "{}", gone.body);
    age_file(&blob_path(&root, &sha_a), 2);

    // B: на то же содержимое смотрит второй файл — оно нужное.
    let bytes_b = format!("общий {}", Uuid::now_v7()).into_bytes();
    let sha_b = store_bytes(&store, &bytes_b).await;
    insert_blob_row(&s.db, &sha_b, bytes_b.len() as i64).await;
    let item_b1 = insert_file_row(
        &s.db,
        owner,
        None,
        "общий 1.txt",
        &sha_b,
        bytes_b.len() as i64,
    )
    .await;
    insert_file_row(
        &s.db,
        owner,
        None,
        "общий 2.txt",
        &sha_b,
        bytes_b.len() as i64,
    )
    .await;
    s.trash(&[item_b1]).await;
    let gone =
        s.me.post_json(
            s.address,
            "/api/v1/drive/delete",
            json!({ "ids": [item_b1] }),
        )
        .await;
    assert_eq!(gone.status, 204, "{}", gone.body);
    age_file(&blob_path(&root, &sha_b), 2);

    // C: содержимое свежей корзины тоже нужное.
    let sha_c = store_bytes(&store, format!("в корзине {}", Uuid::now_v7()).as_bytes()).await;
    insert_blob_row(&s.db, &sha_c, 25).await;
    let item_c = insert_file_row(&s.db, owner, None, "в корзине.txt", &sha_c, 25).await;
    s.trash(&[item_c]).await;
    age_file(&blob_path(&root, &sha_c), 2);

    // D: корзина старше 30 дней уходит вместе с содержимым.
    let bytes_d = format!("старая корзина {}", Uuid::now_v7()).into_bytes();
    let sha_d = store_bytes(&store, &bytes_d).await;
    insert_blob_row(&s.db, &sha_d, bytes_d.len() as i64).await;
    let item_d = insert_file_row(
        &s.db,
        owner,
        None,
        "давно в корзине.txt",
        &sha_d,
        bytes_d.len() as i64,
    )
    .await;
    s.trash(&[item_d]).await;
    sqlx::query("UPDATE drive_items SET trashed_at = now() - interval '31 days' WHERE id = $1")
        .bind(item_d)
        .execute(s.db.pool())
        .await
        .unwrap();
    age_file(&blob_path(&root, &sha_d), 2);

    // E: файл в хранилище без строки в базе (сервер упал после переноса) — старый уходит,
    // свежий ещё сутки защищён: новую загрузку могут повторить.
    let sha_e = store_bytes(&store, format!("сирота {}", Uuid::now_v7()).as_bytes()).await;
    age_file(&blob_path(&root, &sha_e), 2);
    let sha_fresh = store_bytes(
        &store,
        format!("свежая сирота {}", Uuid::now_v7()).as_bytes(),
    )
    .await;

    // Загрузки: старая незаконченная бросается через хранилище; свежие остаются.
    let stale_upload = Uuid::now_v7();
    store
        .store
        .append(stale_upload, 0, axum::body::Bytes::from_static(b"started"))
        .await
        .unwrap();
    insert_upload(
        &s.db,
        stale_upload,
        owner,
        UploadSeed {
            name: "старое видео.mp4",
            size: 1000,
            received: 4,
            state: "uploading",
            days_ago: 15,
        },
    )
    .await;
    let fresh_upload = Uuid::now_v7();
    store
        .store
        .append(fresh_upload, 0, axum::body::Bytes::from_static(b"fresh"))
        .await
        .unwrap();
    insert_upload(
        &s.db,
        fresh_upload,
        owner,
        UploadSeed {
            name: "новое видео.mp4",
            size: 1000,
            received: 3,
            state: "uploading",
            days_ago: 0,
        },
    )
    .await;
    let old_done = Uuid::now_v7();
    insert_upload(
        &s.db,
        old_done,
        owner,
        UploadSeed {
            name: "готовое.jpg",
            size: 10,
            received: 10,
            state: "done",
            days_ago: 2,
        },
    )
    .await;
    let fresh_done = Uuid::now_v7();
    insert_upload(
        &s.db,
        fresh_done,
        owner,
        UploadSeed {
            name: "только что.jpg",
            size: 10,
            received: 10,
            state: "done",
            days_ago: 0,
        },
    )
    .await;

    let report = items::clean(&s.state).await.unwrap();
    assert_eq!(report.items, 1, "{report:?}");
    assert_eq!(report.uploads, 2, "{report:?}");
    assert_eq!(report.blobs, 3, "{report:?}");

    // Содержимое A и D ушло из базы и хранилища; B и C на месте.
    let left: HashSet<Vec<u8>> = sqlx::query_scalar("SELECT sha256 FROM drive_blobs")
        .fetch_all(s.db.pool())
        .await
        .unwrap()
        .into_iter()
        .collect();
    assert_eq!(left, HashSet::from([sha_b.0.to_vec(), sha_c.0.to_vec()]));
    assert!(!blob_path(&root, &sha_a).exists());
    assert!(blob_path(&root, &sha_b).exists());
    assert!(blob_path(&root, &sha_c).exists());
    assert!(!blob_path(&root, &sha_d).exists());
    assert!(!blob_path(&root, &sha_e).exists());
    assert!(blob_path(&root, &sha_fresh).exists());

    let items_left: Vec<Uuid> = sqlx::query_scalar("SELECT id FROM drive_items")
        .fetch_all(s.db.pool())
        .await
        .unwrap();
    assert_eq!(items_left.len(), 2);
    assert!(items_left.contains(&item_c));

    // Старая незаконченная загрузка брошена в хранилище, строки подчищены.
    assert_eq!(store.store.uploaded(stale_upload).await.unwrap(), 0);
    assert!(store.store.uploaded(fresh_upload).await.unwrap() > 0);
    let uploads: Vec<Uuid> = sqlx::query_scalar("SELECT id FROM drive_uploads")
        .fetch_all(s.db.pool())
        .await
        .unwrap();
    assert_eq!(uploads.len(), 2);
    assert!(uploads.contains(&fresh_upload));
    assert!(uploads.contains(&fresh_done));

    // Повторная уборка ничего не находит.
    let again = items::clean(&s.state).await.unwrap();
    assert_eq!(again, items::Cleaned::default());
}

#[tokio::test]
async fn move_keeps_the_selected_file_already_in_the_folder() {
    let mut s = Setup::new().await;
    let old = s.folder(None, "Старое").await;
    let new = s.folder(None, "Новое").await;
    let (from_old, _) = seed_file(&s.db, s.owner, Some(old), "фото.jpg", 1).await;
    let (in_new, _) = seed_file(&s.db, s.owner, Some(new), "фото.jpg", 2).await;

    let reply =
        s.me.post_json(
            s.address,
            "/api/v1/drive/move",
            json!({ "ids": [from_old, in_new], "parent_id": new }),
        )
        .await;
    assert_eq!(reply.status, 204, "{}", reply.body);
    let kept =
        s.me.get(s.address, &format!("/api/v1/drive/items/{in_new}"))
            .await;
    assert_eq!(kept.body["item"]["name"], "фото.jpg");
    assert_eq!(kept.body["item"]["parent_id"], json!(new));
    let moved =
        s.me.get(s.address, &format!("/api/v1/drive/items/{from_old}"))
            .await;
    assert_eq!(moved.body["item"]["name"], "фото (2).jpg");
    assert_eq!(moved.body["item"]["parent_id"], json!(new));

    // Тот же результат, когда из другой папки приходит файл с меньшим id.
    let first = s.folder(None, "Первый").await;
    let second = s.folder(None, "Второй").await;
    let (from_second, _) = seed_file(&s.db, s.owner, Some(second), "кадр.jpg", 3).await;
    let (in_first, _) = seed_file(&s.db, s.owner, Some(first), "кадр.jpg", 4).await;
    let reply =
        s.me.post_json(
            s.address,
            "/api/v1/drive/move",
            json!({ "ids": [from_second, in_first], "parent_id": first }),
        )
        .await;
    assert_eq!(reply.status, 204, "{}", reply.body);
    let kept =
        s.me.get(s.address, &format!("/api/v1/drive/items/{in_first}"))
            .await;
    assert_eq!(kept.body["item"]["name"], "кадр.jpg");
    let moved =
        s.me.get(s.address, &format!("/api/v1/drive/items/{from_second}"))
            .await;
    assert_eq!(moved.body["item"]["name"], "кадр (2).jpg");
}

#[tokio::test]
async fn numbered_names_go_past_hundred() {
    let mut s = Setup::new().await;
    let owner = s.owner;
    let full = s.folder(None, "Сто тёзок").await;
    sqlx::query(
        "INSERT INTO drive_blobs (sha256, size) \
         SELECT decode(md5('a' || g::text) || md5('b' || g::text), 'hex'), 5 \
         FROM generate_series(1, 100) g",
    )
    .execute(s.db.pool())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO drive_items (id, owner_id, parent_id, kind, name, sha256, size, mime) \
         SELECT gen_random_uuid(), $1, $2, 'file', \
                CASE WHEN g = 1 THEN 'фото.jpg' ELSE 'фото (' || g || ').jpg' END, \
                decode(md5('a' || g::text) || md5('b' || g::text), 'hex'), 5, 'image/jpeg' \
         FROM generate_series(1, 100) g",
    )
    .bind(owner)
    .bind(full)
    .execute(s.db.pool())
    .await
    .unwrap();
    let other = s.folder(None, "Откуда").await;
    let (photo, _) = seed_file(&s.db, owner, Some(other), "фото.jpg", 7).await;
    let reply =
        s.me.post_json(
            s.address,
            "/api/v1/drive/move",
            json!({ "ids": [photo], "parent_id": full }),
        )
        .await;
    assert_eq!(reply.status, 204, "{}", reply.body);
    let moved =
        s.me.get(s.address, &format!("/api/v1/drive/items/{photo}"))
            .await;
    assert_eq!(moved.body["item"]["name"], "фото (101).jpg");

    // Возврат из корзины тоже нумерует дальше сотни.
    sqlx::query(
        "INSERT INTO drive_blobs (sha256, size) \
         SELECT decode(md5('c' || g::text) || md5('d' || g::text), 'hex'), 5 \
         FROM generate_series(1, 100) g",
    )
    .execute(s.db.pool())
    .await
    .unwrap();
    sqlx::query(
        "INSERT INTO drive_items (id, owner_id, parent_id, kind, name, sha256, size, mime) \
         SELECT gen_random_uuid(), $1, NULL, 'file', \
                CASE WHEN g = 1 THEN 'снимок.jpg' ELSE 'снимок (' || g || ').jpg' END, \
                decode(md5('c' || g::text) || md5('d' || g::text), 'hex'), 5, 'image/jpeg' \
         FROM generate_series(1, 100) g",
    )
    .bind(owner)
    .execute(s.db.pool())
    .await
    .unwrap();
    let original: Uuid = sqlx::query_scalar(
        "SELECT id FROM drive_items \
         WHERE owner_id = $1 AND parent_id IS NULL AND name = 'снимок.jpg'",
    )
    .bind(owner)
    .fetch_one(s.db.pool())
    .await
    .unwrap();
    s.trash(&[original]).await;
    seed_file(&s.db, owner, None, "снимок.jpg", 9).await;
    let reply =
        s.me.post_json(
            s.address,
            "/api/v1/drive/restore",
            json!({ "ids": [original] }),
        )
        .await;
    assert_eq!(reply.status, 204, "{}", reply.body);
    let back =
        s.me.get(s.address, &format!("/api/v1/drive/items/{original}"))
            .await;
    assert_eq!(back.body["item"]["name"], "снимок (101).jpg");
}

#[tokio::test]
async fn restore_returns_parents_before_children() {
    let mut s = Setup::new().await;
    let work = s.folder(None, "Работа").await;
    let reports = s.folder(Some(work), "Отчёты").await;
    let (_total, _) = seed_file(&s.db, s.owner, Some(reports), "итог.txt", 10).await;
    // Сначала дочернюю папку, потом родительскую.
    s.trash(&[reports]).await;
    s.trash(&[work]).await;
    assert_eq!(names(&s.list("view=trash").await), ["Отчёты", "Работа"]);
    // Сайт шлёт id в порядке списка: дочерняя раньше родительской.
    let reply =
        s.me.post_json(
            s.address,
            "/api/v1/drive/restore",
            json!({ "ids": [reports, work] }),
        )
        .await;
    assert_eq!(reply.status, 204, "{}", reply.body);
    assert_eq!(names(&s.list("").await), ["Работа"]);
    let inside_work = s.list(&format!("parent={work}")).await;
    assert_eq!(names(&inside_work), ["Отчёты"]);
    assert_eq!(inside_work["items"][0]["parent_id"], json!(work));
    let inside_reports = s.list(&format!("parent={reports}")).await;
    assert_eq!(names(&inside_reports), ["итог.txt"]);
    assert_eq!(inside_reports["items"][0]["parent_id"], json!(reports));
    assert_eq!(names(&s.list("view=trash").await), Vec::<String>::new());

    // Файл убрали в корзину раньше папки: при возврате обоих он ложится внутрь папки.
    let (early, _) = seed_file(&s.db, s.owner, Some(reports), "ранний.txt", 5).await;
    s.trash(&[early]).await;
    s.trash(&[work]).await;
    let reply =
        s.me.post_json(
            s.address,
            "/api/v1/drive/restore",
            json!({ "ids": [early, work] }),
        )
        .await;
    assert_eq!(reply.status, 204, "{}", reply.body);
    let one =
        s.me.get(s.address, &format!("/api/v1/drive/items/{early}"))
            .await;
    assert_eq!(one.body["item"]["parent_id"], json!(reports));
    assert_eq!(
        names(&s.list(&format!("parent={reports}")).await),
        ["итог.txt", "ранний.txt"]
    );
    assert_eq!(names(&s.list("view=trash").await), Vec::<String>::new());
}

#[tokio::test]
async fn bulk_trash_move_and_restore() {
    let mut s = Setup::new().await;
    let work = s.folder(None, "Работа").await;
    let docs = s.folder(Some(work), "Документы").await;
    let (a, _) = seed_file(&s.db, s.owner, Some(work), "a.txt", 1).await;
    let (b, _) = seed_file(&s.db, s.owner, Some(docs), "b.txt", 1).await;
    // Выбрали вложенную папку раньше родителя: в корзине один верхний корень.
    let reply =
        s.me.post_json(
            s.address,
            "/api/v1/drive/trash",
            json!({ "ids": [docs, a, work] }),
        )
        .await;
    assert_eq!(reply.status, 204, "{}", reply.body);
    assert_eq!(names(&s.list("view=trash").await), ["Работа"]);
    let trashed: Vec<(Uuid, Uuid)> =
        sqlx::query_as("SELECT id, trashed_with FROM drive_items WHERE id = ANY($1)")
            .bind(vec![work, docs, a, b])
            .fetch_all(s.db.pool())
            .await
            .unwrap();
    assert_eq!(trashed.len(), 4);
    assert!(trashed.iter().all(|(_, root)| *root == work), "{trashed:?}");
    let reply =
        s.me.post_json(s.address, "/api/v1/drive/restore", json!({ "ids": [work] }))
            .await;
    assert_eq!(reply.status, 204, "{}", reply.body);
    assert_eq!(names(&s.list("").await), ["Работа"]);
    assert_eq!(
        names(&s.list(&format!("parent={work}")).await),
        ["Документы", "a.txt"]
    );
    assert_eq!(names(&s.list(&format!("parent={docs}")).await), ["b.txt"]);

    // Пакетный переезд тёзок из трёх папок в одну: имена 1, (2), (3).
    let target = s.folder(None, "Цель").await;
    let mut moved_ids = Vec::new();
    for n in 0..3 {
        let from = s.folder(None, &format!("Источник {n}")).await;
        let (id, _) = seed_file(&s.db, s.owner, Some(from), "кадр.jpg", 10 + n).await;
        moved_ids.push(id);
    }
    let reply =
        s.me.post_json(
            s.address,
            "/api/v1/drive/move",
            json!({ "ids": moved_ids, "parent_id": target }),
        )
        .await;
    assert_eq!(reply.status, 204, "{}", reply.body);
    let mut got = HashSet::new();
    for id in &moved_ids {
        let one =
            s.me.get(s.address, &format!("/api/v1/drive/items/{id}"))
                .await;
        assert_eq!(one.body["item"]["parent_id"], json!(target));
        got.insert(one.body["item"]["name"].as_str().unwrap().to_owned());
    }
    assert_eq!(
        got,
        HashSet::from([
            "кадр.jpg".to_owned(),
            "кадр (2).jpg".to_owned(),
            "кадр (3).jpg".to_owned(),
        ])
    );

    // Пакетный возврат нескольких отдельно удалённых файлов.
    let (f1, _) = seed_file(&s.db, s.owner, None, "один.txt", 1).await;
    let (f2, _) = seed_file(&s.db, s.owner, Some(docs), "два.txt", 1).await;
    let (f3, _) = seed_file(&s.db, s.owner, None, "три.txt", 1).await;
    s.trash(&[f1, f2, f3]).await;
    let reply =
        s.me.post_json(
            s.address,
            "/api/v1/drive/restore",
            json!({ "ids": [f1, f2, f3] }),
        )
        .await;
    assert_eq!(reply.status, 204, "{}", reply.body);
    let one =
        s.me.get(s.address, &format!("/api/v1/drive/items/{f1}"))
            .await;
    assert_eq!(one.body["item"]["parent_id"], Value::Null);
    let two =
        s.me.get(s.address, &format!("/api/v1/drive/items/{f2}"))
            .await;
    assert_eq!(two.body["item"]["parent_id"], json!(docs));
    let three =
        s.me.get(s.address, &format!("/api/v1/drive/items/{f3}"))
            .await;
    assert_eq!(three.body["item"]["parent_id"], Value::Null);
}

#[tokio::test]
async fn bad_requests_say_what_is_missing_in_russian() {
    let mut s = Setup::new().await;
    let folder = s.folder(None, "Папка").await;
    let patch =
        s.me.patch_json(
            s.address,
            &format!("/api/v1/drive/items/{folder}"),
            json!({ "unknown": 1 }),
        )
        .await;
    assert_eq!(patch.status, 400, "{}", patch.body);
    assert_eq!(patch.body["message"], "Нужно новое имя или звёздочка");
    let checks = [
        ("/api/v1/drive/move", "Не выбрано, что переложить"),
        ("/api/v1/drive/trash", "Не выбрано, что убрать в корзину"),
        ("/api/v1/drive/restore", "Не выбрано, что вернуть"),
        ("/api/v1/drive/delete", "Не выбрано, что удалить"),
    ];
    for (path, message) in checks {
        let reply = s.me.post_json(s.address, path, json!({})).await;
        assert_eq!(reply.status, 400, "{path}: {}", reply.body);
        assert_eq!(reply.body["message"], message, "{path}: {}", reply.body);
    }
}

#[tokio::test]
async fn recent_shows_newest_first() {
    let mut s = Setup::new().await;
    let owner = s.owner;
    s.folder(None, "Папка").await;
    let (old, _) = seed_file(&s.db, owner, None, "старый.txt", 30).await;
    let (mid, _) = seed_file(&s.db, owner, None, "средний.txt", 20).await;
    let (new, _) = seed_file(&s.db, owner, None, "новый.txt", 10).await;
    for (id, days) in [(old, 3), (mid, 2), (new, 1)] {
        sqlx::query(
            "UPDATE drive_items SET created_at = now() - make_interval(days => $2) WHERE id = $1",
        )
        .bind(id)
        .bind(days)
        .execute(s.db.pool())
        .await
        .unwrap();
    }
    // По умолчанию «Недавние» идут новыми сверху, а не по имени.
    assert_eq!(
        names(&s.list("view=recent").await),
        ["новый.txt", "средний.txt", "старый.txt"]
    );
    assert_eq!(
        names(&s.list("view=recent&sort=name").await),
        ["новый.txt", "средний.txt", "старый.txt"]
    );
    // Явная сортировка по размеру работает и здесь.
    assert_eq!(
        names(&s.list("view=recent&sort=size").await),
        ["старый.txt", "средний.txt", "новый.txt"]
    );
}
