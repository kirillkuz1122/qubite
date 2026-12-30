//! «Фото» (Этап 4, D-1253): лента снимков и видео, фильтры, альбомы и строгая изоляция по owner_id.

mod common;

use common::{Browser, EMAIL, PASSWORD, setup};
use qubite_auth::{Passwords, accounts::NewAccount};
use qubite_db::Database;
use qubite_objects::Sha256;
use qubite_server::auth::AuthSettings;
use serde_json::{Value, json};
use time::OffsetDateTime;
use uuid::Uuid;

fn new_sha() -> Sha256 {
    let mut bytes = [0u8; 32];
    bytes[..16].copy_from_slice(Uuid::new_v4().as_bytes());
    bytes[16..].copy_from_slice(Uuid::new_v4().as_bytes());
    Sha256(bytes)
}

struct Media<'a> {
    parent: Option<Uuid>,
    name: &'a str,
    mime: &'a str,
    taken_at: Option<OffsetDateTime>,
    modified_at: OffsetDateTime,
    starred: bool,
    small_ready: bool,
}

async fn insert_media(db: &Database, owner: Uuid, media: Media<'_>) -> Uuid {
    let Media {
        parent,
        name,
        mime,
        taken_at,
        modified_at,
        starred,
        small_ready,
    } = media;
    let sha = new_sha();
    sqlx::query(
        "INSERT INTO drive_blobs (sha256, size, look, small, width, height, taken_at, lat, lon) \
         VALUES ($1, 1024, CASE WHEN $2 THEN 'done' ELSE 'wait' END, $2, 1600, 1200, $3, 55.75, 37.61)",
    )
    .bind(sha.0.as_slice())
    .bind(small_ready)
    .bind(taken_at)
    .execute(db.pool())
    .await
    .unwrap();

    let id = Uuid::now_v7();
    sqlx::query(
        "INSERT INTO drive_items \
             (id, owner_id, parent_id, kind, name, sha256, size, mime, starred, modified_at) \
         VALUES ($1, $2, $3, 'file', $4, $5, 1024, $6, $7, $8)",
    )
    .bind(id)
    .bind(owner)
    .bind(parent)
    .bind(name)
    .bind(sha.0.as_slice())
    .bind(mime)
    .bind(starred)
    .bind(modified_at)
    .execute(db.pool())
    .await
    .unwrap();
    id
}

async fn insert_folder(db: &Database, owner: Uuid, name: &str) -> Uuid {
    let id = Uuid::now_v7();
    sqlx::query("INSERT INTO drive_items (id, owner_id, kind, name) VALUES ($1, $2, 'folder', $3)")
        .bind(id)
        .bind(owner)
        .bind(name)
        .execute(db.pool())
        .await
        .unwrap();
    id
}

fn ids_of(body: &Value) -> Vec<String> {
    body["items"]
        .as_array()
        .unwrap()
        .iter()
        .map(|one| one["id"].as_str().unwrap().to_owned())
        .collect()
}

#[tokio::test]
async fn timeline_filters_sorting_and_no_gps_leak() {
    let (_guard, db, address) = setup(AuthSettings::default()).await;
    let mut owner_b = Browser::default();
    let login = owner_b.login(address, EMAIL, PASSWORD).await;
    assert_eq!(login.status, 200);
    let owner_id = Uuid::parse_str(owner_b.account.as_deref().unwrap()).unwrap();

    let t1 = OffsetDateTime::from_unix_timestamp(1_765_000_000).unwrap();
    let t2 = OffsetDateTime::from_unix_timestamp(1_765_100_000).unwrap();
    let t3 = OffsetDateTime::from_unix_timestamp(1_765_200_000).unwrap();
    let t4 = OffsetDateTime::from_unix_timestamp(1_765_300_000).unwrap();

    let screenshots_dir = insert_folder(&db, owner_id, "Screenshots").await;

    // Фото с ранним modified_at, но самым свежим taken_at — должно быть первым в ленте.
    let cam_newest = insert_media(
        &db,
        owner_id,
        Media {
            parent: None,
            name: "IMG_2026.jpg",
            mime: "image/jpeg",
            taken_at: Some(t4),
            modified_at: t1,
            starred: true,
            small_ready: true,
        },
    )
    .await;
    let screen_by_name = insert_media(
        &db,
        owner_id,
        Media {
            parent: None,
            name: "Screenshot_20261229.png",
            mime: "image/png",
            taken_at: None,
            modified_at: t3,
            starred: false,
            small_ready: true,
        },
    )
    .await;
    let screen_by_folder = insert_media(
        &db,
        owner_id,
        Media {
            parent: Some(screenshots_dir),
            name: "pic_01.png",
            mime: "image/png",
            taken_at: None,
            modified_at: t2,
            starred: false,
            small_ready: true,
        },
    )
    .await;
    let video_clip = insert_media(
        &db,
        owner_id,
        Media {
            parent: None,
            name: "VID_001.mp4",
            mime: "video/mp4",
            taken_at: Some(t1),
            modified_at: t1,
            starred: false,
            small_ready: false,
        },
    )
    .await;
    // PDF и удалённое фото в ленту не попадают.
    let _pdf = insert_media(
        &db,
        owner_id,
        Media {
            parent: None,
            name: "report.pdf",
            mime: "application/pdf",
            taken_at: None,
            modified_at: t4,
            starred: true,
            small_ready: true,
        },
    )
    .await;
    let trashed = insert_media(
        &db,
        owner_id,
        Media {
            parent: None,
            name: "old.jpg",
            mime: "image/jpeg",
            taken_at: Some(t4),
            modified_at: t4,
            starred: true,
            small_ready: true,
        },
    )
    .await;
    sqlx::query("UPDATE drive_items SET trashed_at = now(), trashed_with = id WHERE id = $1")
        .bind(trashed)
        .execute(db.pool())
        .await
        .unwrap();

    // Все: 4 медиафайла строго по COALESCE(taken_at, modified_at) DESC.
    let all = owner_b.get(address, "/api/v1/photos/timeline").await;
    assert_eq!(all.status, 200, "{:?}", all.body);
    assert_eq!(all.body["total"], 4);
    assert!(all.body["next"].is_null());
    assert_eq!(
        ids_of(&all.body),
        vec![
            cam_newest.to_string(),
            screen_by_name.to_string(),
            screen_by_folder.to_string(),
            video_clip.to_string(),
        ]
    );
    // Координаты GPS не попадают в ответ ленты.
    assert!(all.body["items"][0].get("lat").is_none());
    assert!(all.body["items"][0].get("lon").is_none());

    // Пагинация.
    let page1 = owner_b
        .get(address, "/api/v1/photos/timeline?limit=2&skip=0")
        .await;
    assert_eq!(page1.status, 200);
    assert_eq!(page1.body["next"], 2);
    assert_eq!(ids_of(&page1.body).len(), 2);
    let page2 = owner_b
        .get(address, "/api/v1/photos/timeline?limit=2&skip=2")
        .await;
    assert_eq!(page2.status, 200);
    assert!(page2.body["next"].is_null());
    assert_eq!(ids_of(&page2.body).len(), 2);

    // Фильтры.
    let camera = owner_b
        .get(address, "/api/v1/photos/timeline?filter=camera")
        .await;
    assert_eq!(
        ids_of(&camera.body),
        vec![cam_newest.to_string(), video_clip.to_string()]
    );

    let screens = owner_b
        .get(address, "/api/v1/photos/timeline?filter=screenshots")
        .await;
    assert_eq!(
        ids_of(&screens.body),
        vec![screen_by_name.to_string(), screen_by_folder.to_string()]
    );

    let videos = owner_b
        .get(address, "/api/v1/photos/timeline?filter=videos")
        .await;
    assert_eq!(ids_of(&videos.body), vec![video_clip.to_string()]);

    let starred = owner_b
        .get(address, "/api/v1/photos/timeline?filter=starred")
        .await;
    assert_eq!(ids_of(&starred.body), vec![cam_newest.to_string()]);
}

#[tokio::test]
async fn albums_crud_and_owner_isolation() {
    let (_guard, db, address) = setup(AuthSettings::default()).await;
    let mut alice = common::logged_in(address).await;
    let alice_id = Uuid::parse_str(alice.account.as_deref().unwrap()).unwrap();

    // Второй аккаунт с грантом на «Диск» для проверки строгой изоляции по owner_id.
    let other_email = "bob@qubite.ru";
    let other_pass = "другой пароль 123";
    let bob_acc = qubite_auth::accounts::create(
        db.pool(),
        &Passwords::default(),
        NewAccount {
            email: other_email,
            display_name: "Боб",
            password: other_pass,
            email_verified: true,
        },
        None,
    )
    .await
    .unwrap();
    let mut bob = Browser::default();
    assert_eq!(
        bob.login(address, other_email, other_pass).await.status,
        200
    );
    // Без гранта модуль закрыт (403).
    assert_eq!(
        bob.get(address, "/api/v1/photos/timeline").await.status,
        403
    );
    let grant = alice
        .put_json(
            address,
            &format!("/api/owner/accounts/{}/grants/drive", bob_acc.id),
            json!({ "read": true, "write": true, "manage": false, "ai": false }),
        )
        .await;
    assert!(grant.status.is_success(), "{} {}", grant.status, grant.body);
    let bob_id = bob_acc.id;

    let t1 = OffsetDateTime::from_unix_timestamp(1_765_000_000).unwrap();
    let t2 = OffsetDateTime::from_unix_timestamp(1_765_100_000).unwrap();
    let p1 = insert_media(
        &db,
        alice_id,
        Media {
            parent: None,
            name: "a1.jpg",
            mime: "image/jpeg",
            taken_at: Some(t1),
            modified_at: t1,
            starred: false,
            small_ready: true,
        },
    )
    .await;
    let p2 = insert_media(
        &db,
        alice_id,
        Media {
            parent: None,
            name: "a2.jpg",
            mime: "image/jpeg",
            taken_at: Some(t2),
            modified_at: t2,
            starred: false,
            small_ready: true,
        },
    )
    .await;
    let bob_photo = insert_media(
        &db,
        bob_id,
        Media {
            parent: None,
            name: "b1.jpg",
            mime: "image/jpeg",
            taken_at: Some(t2),
            modified_at: t2,
            starred: false,
            small_ready: true,
        },
    )
    .await;

    // Создаём альбом: чужое фото bob_photo молча игнорируется.
    let created = alice
        .post_json(
            address,
            "/api/v1/photos/albums",
            json!({ "title": "Поездка", "item_ids": [p1, bob_photo] }),
        )
        .await;
    assert_eq!(created.status, 201, "{:?}", created.body);
    let album_id = created.body["id"].as_str().unwrap().to_owned();
    assert_eq!(created.body["title"], "Поездка");
    assert_eq!(created.body["count"], 1);
    assert_eq!(created.body["cover_item_id"], p1.to_string());
    assert_eq!(created.body["cover_preview"], "ready");

    // Добавляем второе фото, меняем название и обложку.
    let added = alice
        .post_json(
            address,
            &format!("/api/v1/photos/albums/{album_id}/items"),
            json!({ "ids": [p2] }),
        )
        .await;
    assert_eq!(added.status, 200);
    assert_eq!(added.body["count"], 2);
    assert_eq!(added.body["cover_item_id"], p2.to_string());

    let patched = alice
        .patch_json(
            address,
            &format!("/api/v1/photos/albums/{album_id}"),
            json!({ "title": "Лето 2026", "cover_item_id": p1 }),
        )
        .await;
    assert_eq!(patched.status, 200);
    assert_eq!(patched.body["title"], "Лето 2026");
    assert_eq!(patched.body["cover_item_id"], p1.to_string());

    // Боб не видит, не меняет и не удаляет альбом Алисы.
    assert_eq!(
        bob.get(
            address,
            &format!("/api/v1/photos/timeline?album={album_id}")
        )
        .await
        .status,
        404
    );
    assert_eq!(
        bob.patch_json(
            address,
            &format!("/api/v1/photos/albums/{album_id}"),
            json!({ "title": "Взлом" }),
        )
        .await
        .status,
        404
    );
    assert_eq!(
        bob.delete(address, &format!("/api/v1/photos/albums/{album_id}"))
            .await
            .status,
        404
    );

    // Убираем фото p1 (обложку) из альбома — обложка переходит на p2, а сам файл на Диске цел.
    let removed = alice
        .post_json(
            address,
            &format!("/api/v1/photos/albums/{album_id}/remove"),
            json!({ "ids": [p1] }),
        )
        .await;
    assert_eq!(removed.status, 200);
    assert_eq!(removed.body["count"], 1);
    assert_eq!(removed.body["cover_item_id"], p2.to_string());

    // Удаляем альбом — оба фото на Диске остаются живыми.
    let deleted = alice
        .delete(address, &format!("/api/v1/photos/albums/{album_id}"))
        .await;
    assert_eq!(deleted.status, 204);
    let after = alice.get(address, "/api/v1/photos/timeline").await;
    assert_eq!(after.body["total"], 2);
}
