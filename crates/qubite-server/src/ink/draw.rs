//! Художник Нейта (D-1227). Рисунок — это программа на JavaScript: модель сама считает точки и
//! углы, а планшет выполняет её строка за строкой, и линии появляются, пока она ещё пишется.
//! На листе это обычные штрихи и заливки: их стирают, двигают и перекрашивают.
//!
//! Лучше всех рисует GPT по подписке ChatGPT (сравнение 29.12.2026: у него сходятся и силы на
//! наклонной плоскости, и кот). Нет входа или кончился лимит — рисует модель по умолчанию.

use axum::response::sse::Event;
use qubite_ai::{AiError, AiRequest, Image, Untrusted};
use qubite_policy::{Authorized, UseAi};
use serde_json::json;
use tokio::sync::mpsc;
use uuid::Uuid;

use super::talk::event;
use crate::AppState;

/// Для этой задачи владелец может выбрать модель сам.
pub const DRAW_TASK: &str = "ink.draw";
/// Кто рисует, пока он не выбрал.
const BEST: &str = "chatgpt:gpt-6.3-astra";

const PROMPT: &str = "Ты рисуешь в тетради школьника пером. Рисунок — это программа на JavaScript: \
без пояснений и без ```. Каждая инструкция — на своей строке: её выполняют сразу, и рисунок \
появляется, пока ты пишешь.\n\
Холст: ширина 1000, y вниз, высота от 300 до 1000. Первая строка — size(высота);\n\
Точка — [x, y]. Есть функции:\n\
line(a, b, o) отрезок; poly([a, b, c], o) ломаная, с o.closed замкнутая; curve([a, b, c, …], o) \
плавная линия через точки, с o.closed замкнутая;\n\
circle(c, r, o); ellipse(c, rx, ry, o); rect([x, y], w, h, o); arc(c, r, от, до, o) дуга, углы в \
градусах, 0 — вправо, 90 — вверх;\n\
arrow(a, b, o) стрелка от a к b; angle(вершина, a, b, \"α\", o) дуга угла с подписью;\n\
text(p, \"слова\", o) подпись, p — её середина; label(p, \"слова\", \"right|left|up|down\", o) \
подпись сбоку от точки p; callout(p, q, \"слова\", o) выноска: линия от места p к подписи в q;\n\
at(p, угол, длина) точка от p под углом в градусах, 0 — вправо, 90 — вверх; mid(a, b) середина; \
along(a, b, t) точка на отрезке, t от 0 до 1; dist(a, b) длина; dir(a, b) угол направления в \
градусах.\n\
o — необязательно: {color, width, fill, dash, closed, size}. color и fill — ink, blue, orange, \
green, red, yellow, gray, строкой; width: 4 обычная, 6 главная, 2.5 тонкая; fill бледная сама; size \
подписи 34, заголовка 46, не меньше 26.\n\
Правила: важные точки сначала посчитай и назови (const), дальше стройся от них — концы линий \
тогда сходятся точно. Углы и направления бери из смысла задачи и считай через at и dir: физика, \
геометрия и химия должны быть верными. Сначала крупное, потом детали, потом подписи — в том \
порядке, в каком рисует человек. Подписи короткие, на языке задачи, не налезают на линии и друг \
на друга и не ближе 20 к краю. Живое и предметы рисуй через curve с 6–14 точками. Инструкций — от \
8 до 50. Нет ни окна, ни сети, ни времени: только эти функции и Math.";

/// Нарисовать [`brief`]: события `draw` (начал), `code` (кусок программы), `drawn` (закончил).
/// [`n`] — который по счёту рисунок в ответе.
pub(super) async fn draw(
    state: &AppState,
    auth: &Authorized<UseAi>,
    talk: Uuid,
    n: usize,
    (title, brief, question): (&str, &str, &str),
    images: &[Image],
    events: &mpsc::UnboundedSender<Event>,
) {
    let _ = events.send(event("draw", &json!({ "n": n, "title": title })));
    let error = match paint(
        state,
        auth,
        talk,
        n,
        (title, brief, question),
        images,
        events,
    )
    .await
    {
        Ok(()) => None,
        Err(error) => {
            tracing::warn!(%error, "Нейт не нарисовал");
            Some(error.to_string())
        }
    };
    let _ = events.send(event("drawn", &json!({ "n": n, "error": error })));
}

async fn paint(
    state: &AppState,
    auth: &Authorized<UseAi>,
    talk: Uuid,
    n: usize,
    (title, brief, question): (&str, &str, &str),
    images: &[Image],
    events: &mpsc::UnboundedSender<Event>,
) -> Result<(), AiError> {
    let usual = state.ai.model_for("default").await?;
    let chosen = match state.ai.configured_model_for(DRAW_TASK).await {
        Ok(model) => model,
        Err(AiError::NoModelForTask(_)) => BEST.to_owned(),
        Err(error) => return Err(error),
    };
    let mut hands = vec![chosen, usual];
    hands.dedup();
    let last = hands.len() - 1;
    for (turn, model) in hands.into_iter().enumerate() {
        let request = AiRequest {
            request_id: format!("ink.draw:{talk}:{n}:{turn}"),
            model,
            prompt: PROMPT.to_owned(),
            untrusted: vec![
                Untrusted::new("owner", question),
                Untrusted::new("ink.brief", format!("{title}\n{brief}")),
            ],
            input_tokens: 0,
            max_output_tokens: 8_000,
            job_id: None,
            quick: true,
        };
        let (delta, mut parts) = mpsc::unbounded_channel::<String>();
        let work = state.ai.look_stream(auth, request, images, delta);
        tokio::pin!(work);
        let mut begun = false;
        let reply = loop {
            tokio::select! {
                biased;
                Some(part) = parts.recv() => {
                    begun = true;
                    let _ = events.send(event("code", &json!({ "n": n, "t": part })));
                }
                reply = &mut work => break reply,
            }
        };
        match reply {
            Ok(_) => return Ok(()),
            // Не начал — рисует следующий; а начатый рисунок остаётся таким, каким успел стать.
            Err(error) if !begun && turn < last => {
                tracing::info!(%error, "художник занят, рисует запасной");
            }
            Err(error) => return Err(error),
        }
    }
    unreachable!("последний художник либо рисует, либо отвечает ошибкой")
}
