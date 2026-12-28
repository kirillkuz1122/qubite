//! Файлы тетради: вставленные фотографии, звук урока, свои шаблоны листов.
//!
//! Имя даёт устройство — `<uuid>.<тип>`, и под этим именем файл уже не меняется: новая
//! картинка — новое имя. Поэтому повтор безвреден, а кэш вечный.

use axum::{
    body::{Body, Bytes},
    extract::{Path, State},
    http::{StatusCode, header},
    response::{IntoResponse, Response},
};
use qubite_objects::objects;
use qubite_policy::{Read, Write};
use sqlx::Connection;
use uuid::Uuid;

use super::{
    InkAccess, MODULE, connection, db_error, image_mime, invalid, not_found, object_error, reach,
    reach_locked,
};
use crate::{
    AppState,
    auth::{ApiError, ApiErrorBody, Authenticated},
    modules::authorize,
};

pub const MAX_FILE: usize = 40 * 1024 * 1024;
/// Файлов в одной тетради.
const MAX_FILES: usize = 2_000;

/// Тип файла по имени. Картинку проверяем и по первым байтам: её показывает сайт.
fn mime_of(name: &str, head: &[u8]) -> Result<&'static str, ApiError> {
    let bad = || invalid("Имя файла — <uuid>.jpg, png, webp, pdf, m4a или json");
    let (id, kind) = name.split_once('.').ok_or_else(bad)?;
    // Только каноничный вид: одно имя — один файл.
    if Uuid::parse_str(id).ok().map(|id| id.to_string()).as_deref() != Some(id) {
        return Err(bad());
    }
    let expected = match kind {
        "jpg" => "image/jpeg",
        "png" => "image/png",
        "webp" => "image/webp",
        "pdf" => "application/pdf",
        "m4a" => "audio/mp4",
        "json" => "application/json",
        _ => return Err(bad()),
    };
    let fits = head.is_empty()
        || match kind {
            "jpg" | "png" | "webp" => image_mime(head) == Some(expected),
            "pdf" => head.starts_with(b"%PDF-"),
            "m4a" => head.len() > 8 && &head[4..8] == b"ftyp",
            _ => true,
        };
    if fits {
        Ok(expected)
    } else {
        Err(invalid("Содержимое файла не того типа, что в имени"))
    }
}

/// Прислать файл тетради. Второй раз тот же файл не пишется.
#[utoipa::path(put, path = "/api/v1/ink/{id}/files/{name}", tag = "ink", operation_id = "ink_put_file",
    params(("id" = Uuid, Path, description = "ID тетради"), ("name" = String, Path, description = "`<uuid>.jpg`, png, webp, pdf, m4a или json")),
    request_body(content = Vec<u8>, content_type = "application/octet-stream"),
    responses(
        (status = 204, description = "Сохранён"),
        (status = 400, description = "Неверное имя или содержимое", body = ApiErrorBody),
        (status = 404, description = "Нет такой тетради или чужая", body = ApiErrorBody),
    ))]
pub async fn put(
    State(state): State<AppState>,
    session: Authenticated,
    Path((id, name)): Path<(Uuid, String)>,
    body: Bytes,
) -> Result<StatusCode, ApiError> {
    authorize::<Write>(&state, &session, MODULE).await?;
    if body.is_empty() {
        return Err(invalid("Файл пустой"));
    }
    let mime = mime_of(&name, &body)?;
    let account = session.0.account_id;
    let mut conn = connection(&state).await?;
    reach(&mut conn, account, id, InkAccess::Edit).await?;
    let blob = state
        .blobs
        .put(&mut conn, std::io::Cursor::new(body), mime)
        .await
        .map_err(object_error)?;
    let mut tx = conn.begin().await.map_err(db_error)?;
    let object = reach_locked(&mut tx, account, id, InkAccess::Edit).await?;
    let attached = qubite_objects::files::attachments(&mut tx, id)
        .await
        .map_err(object_error)?;
    // Повтор потерявшегося ответа — успех, сколько бы файлов уже ни было.
    if attached.iter().any(|file| file.name == name) {
        return Ok(StatusCode::NO_CONTENT);
    }
    if attached.len() >= MAX_FILES {
        return Err(invalid("В тетради не больше 2000 файлов"));
    }
    qubite_objects::files::attach(&mut tx, id, &blob, &name, account)
        .await
        .map_err(object_error)?;
    // Другие устройства узнают о новом уроке или расшифровке по версии тетради.
    objects::bump(&mut tx, id, object.revision, account, &["files"])
        .await
        .map_err(object_error)?;
    tx.commit().await.map_err(db_error)?;
    Ok(StatusCode::NO_CONTENT)
}

/// Скачать файл тетради.
#[utoipa::path(get, path = "/api/v1/ink/{id}/files/{name}", tag = "ink", operation_id = "ink_get_file",
    params(("id" = Uuid, Path, description = "ID тетради"), ("name" = String, Path, description = "Имя файла")),
    responses(
        (status = 200, description = "Содержимое", content_type = "application/octet-stream", body = Vec<u8>),
        (status = 404, description = "Файла нет или тетрадь чужая", body = ApiErrorBody),
    ))]
pub async fn get(
    State(state): State<AppState>,
    session: Authenticated,
    Path((id, name)): Path<(Uuid, String)>,
) -> Result<Response, ApiError> {
    authorize::<Read>(&state, &session, MODULE).await?;
    let mime = mime_of(&name, &[])?;
    let file = {
        let mut conn = connection(&state).await?;
        reach(&mut conn, session.0.account_id, id, InkAccess::View).await?;
        qubite_objects::files::attachments(&mut conn, id)
            .await
            .map_err(object_error)?
            .into_iter()
            .find(|file| file.name == name)
            .ok_or_else(not_found)?
    };
    let content = state.blobs.open(file.sha256).await.map_err(|error| {
        tracing::error!(%error, "Рисование: файл пропал с диска");
        not_found()
    })?;
    Ok((
        [
            (header::CONTENT_TYPE, mime.to_owned()),
            (header::CONTENT_LENGTH, file.size.to_string()),
            (
                header::CACHE_CONTROL,
                "private, max-age=31536000, immutable".to_owned(),
            ),
            // Файл из тетради не должен выполняться как страница нашего сайта.
            (
                header::CONTENT_SECURITY_POLICY,
                "default-src 'none'; sandbox".to_owned(),
            ),
        ],
        Body::from_stream(tokio_util::io::ReaderStream::new(content)),
    )
        .into_response())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn name_and_content_must_agree() {
        let name = |kind: &str| format!("0190a000-0000-7000-8000-000000000001.{kind}");
        assert_eq!(
            mime_of(&name("jpg"), &[0xff, 0xd8, 0xff, 0]).unwrap(),
            "image/jpeg"
        );
        assert_eq!(
            mime_of(&name("m4a"), b"\0\0\0\x20ftypM4A ").unwrap(),
            "audio/mp4"
        );
        assert!(mime_of(&name("png"), b"<svg onload=alert(1)>").is_err());
        assert!(mime_of(&name("html"), b"").is_err());
        assert!(mime_of("source.pdf", b"%PDF-").is_err());
        assert!(mime_of("../0190a000.jpg", b"").is_err());
        assert!(
            mime_of(&name("jpg").to_uppercase().replace("JPG", "jpg"), b"").is_err(),
            "то же имя другими буквами — уже второй файл"
        );
    }
}
