//! Рисовать вдвоём: сервер пересылает правки между теми, у кого открыта одна тетрадь.
//!
//! Это только скорость. Сохраняет каждый сам, обычной записью листа со слиянием по ID, —
//! поэтому потерянное сообщение ничего не портит: рисунок придёт через секунды.

use std::{
    collections::HashMap,
    sync::{
        Mutex, OnceLock,
        atomic::{AtomicU64, Ordering},
    },
};

use axum::{
    extract::{
        Path, State,
        ws::{Message, Utf8Bytes, WebSocket, WebSocketUpgrade},
    },
    http::{HeaderMap, StatusCode},
    response::Response,
};
use qubite_policy::{Read, Write};
use tokio::sync::broadcast::{self, error::RecvError};
use uuid::Uuid;

use super::{InkAccess, MODULE, connection, reach};
use crate::{
    AppState,
    auth::{ApiError, ApiErrorBody, Authenticated},
    modules::authorize,
    sync::same_origin,
};

/// Одно сообщение: пачка штрихов. Больше — придёт обычной синхронизацией.
const MAX_MESSAGE: usize = 512 * 1024;
/// Права проверяются заново раз в столько секунд.
const RECHECK_SECS: u64 = 30;

/// От кого и что. `None` — изменилось число людей.
#[derive(Clone)]
struct Note(u64, Option<Utf8Bytes>);

type Rooms = Mutex<HashMap<Uuid, broadcast::Sender<Note>>>;

fn rooms() -> &'static Rooms {
    static ROOMS: OnceLock<Rooms> = OnceLock::new();
    ROOMS.get_or_init(Rooms::default)
}

fn enter(id: Uuid) -> (broadcast::Sender<Note>, broadcast::Receiver<Note>) {
    let mut rooms = rooms().lock().expect("комнаты");
    let room = rooms
        .entry(id)
        .or_insert_with(|| broadcast::channel(256).0)
        .clone();
    let inbox = room.subscribe();
    (room, inbox)
}

fn leave(id: Uuid) {
    let mut rooms = rooms().lock().expect("комнаты");
    if rooms
        .get(&id)
        .is_some_and(|room| room.receiver_count() == 0)
    {
        rooms.remove(&id);
    }
}

/// Живая тетрадь. Сервер шлёт `{"type":"people","count":2}`, когда кто-то вошёл или вышел,
/// и пересылает остальным JSON каждого, кому можно рисовать; сам его не читает.
#[utoipa::path(get, path = "/api/v1/ink/{id}/live", tag = "ink", operation_id = "ink_live",
    params(("id" = Uuid, Path, description = "ID тетради")),
    responses(
        (status = 101, description = "Соединение открыто"),
        (status = 403, description = "Чужой сайт", body = ApiErrorBody),
        (status = 404, description = "Нет такой тетради или чужая", body = ApiErrorBody),
    ))]
pub async fn socket(
    State(state): State<AppState>,
    session: Authenticated,
    Path(id): Path<Uuid>,
    headers: HeaderMap,
    upgrade: WebSocketUpgrade,
) -> Result<Response, ApiError> {
    if session.0.kind == "web" && !same_origin(&headers) {
        return Err(ApiError::new(
            StatusCode::FORBIDDEN,
            "origin_rejected",
            "Подключение с другого сайта запрещено",
        ));
    }
    let access = access_of(&state, &session, id).await?;
    Ok(upgrade
        .max_message_size(MAX_MESSAGE)
        .on_upgrade(move |socket| run(socket, state, session, id, access)))
}

/// Что человеку можно в живой тетради прямо сейчас. Право писать в «Рисовании» забрали — он
/// остаётся зрителем: правки из этого соединения дальше не идут.
async fn access_of(
    state: &AppState,
    session: &Authenticated,
    id: Uuid,
) -> Result<InkAccess, ApiError> {
    authorize::<Read>(state, session, MODULE).await?;
    let writes = authorize::<Write>(state, session, MODULE).await.is_ok();
    let mut conn = connection(state).await?;
    let access = reach(&mut conn, session.0.account_id, id, InkAccess::View)
        .await?
        .1;
    Ok(if writes {
        access
    } else {
        access.min(InkAccess::Comment)
    })
}

async fn run(
    mut socket: WebSocket,
    state: AppState,
    session: Authenticated,
    id: Uuid,
    mut access: InkAccess,
) {
    static NEXT: AtomicU64 = AtomicU64::new(1);
    let me = NEXT.fetch_add(1, Ordering::Relaxed);
    let (room, mut inbox) = enter(id);
    let _ = room.send(Note(me, None));
    let mut recheck = tokio::time::interval(std::time::Duration::from_secs(RECHECK_SECS));
    recheck.tick().await;
    loop {
        tokio::select! {
            note = inbox.recv() => {
                let out = match note {
                    Ok(Note(_, None)) => Utf8Bytes::from(format!(
                        "{{\"type\":\"people\",\"count\":{}}}",
                        room.receiver_count()
                    )),
                    Ok(Note(from, Some(_))) if from == me => continue,
                    Ok(Note(_, Some(text))) => text,
                    // Отстали от потока: пусть заберёт лист целиком.
                    Err(RecvError::Lagged(_)) => Utf8Bytes::from_static("{\"type\":\"reload\"}"),
                    Err(RecvError::Closed) => break,
                };
                if socket.send(Message::Text(out)).await.is_err() {
                    break;
                }
            }
            incoming = socket.recv() => match incoming {
                Some(Ok(Message::Text(text))) if access >= InkAccess::Edit => {
                    let _ = room.send(Note(me, Some(text)));
                }
                Some(Ok(Message::Close(_)) | Err(_)) | None => break,
                Some(Ok(_)) => {}
            },
            _ = recheck.tick() => match access_of(&state, &session, id).await {
                Ok(fresh) => access = fresh,
                Err(_) => break,
            },
        }
    }
    drop(inbox);
    let _ = room.send(Note(me, None));
    drop(room);
    leave(id);
}
