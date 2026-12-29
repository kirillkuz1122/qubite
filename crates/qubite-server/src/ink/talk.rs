//! Разговор с агентом в тетради (D-1185). Он видит, на что человек смотрит, — обведённое или
//! открытый лист, — и знает словами всю тетрадь: тексты листов и уроков присылает устройство,
//! у него они самые свежие. Ответ идёт потоком: первые слова видны сразу.
//!
//! Сам агент здесь ничего не меняет. Попросили поставить дело или написать на листе — он
//! кончает ответ служебной строкой ([`ERRAND`], [`TO_SHEET`]), и выполняет её устройство:
//! поручение уходит главному агенту Qubite (его действия видны в ленте и откатываются),
//! текст, схема, таблица и график ([`SCHEME`], [`TABLE`], [`GRAPH`]) ложатся на лист одним
//! шагом отмены, а рисунок ([`PICTURE`]) рисует [`super::draw`], пока человек смотрит.

use std::convert::Infallible;

use axum::{
    Json,
    extract::{State, rejection::JsonRejection},
    response::sse::{Event, KeepAlive, Sse},
};
use futures_util::Stream;
use qubite_ai::{AiError, AiRequest, AiResponse, Gateway, Image, Untrusted};
use qubite_policy::{Authorized, UseAi};
use serde::{Deserialize, Serialize};
use tokio::sync::mpsc;
use utoipa::ToSchema;
use uuid::Uuid;

use super::{
    ASK_TASK, InkAskTurn, MAX_HISTORY, MAX_QUESTION, MODULE, decode, draw::draw, image_mime,
    invalid,
};
use crate::{
    AppState,
    auth::{ApiError, ApiErrorBody, Authenticated},
    modules::authorize,
};

/// Вся тетрадь словами: сотня листов.
const MAX_NOTES: usize = 100_000;
/// Сколько байт тетради и прошлых реплик уходит модели: шлюз берёт до 256 КБ на всё, а русская
/// буква — два байта. Остальное — вопросу и подписи к картинке.
const ROOM: usize = qubite_ai::guard::MAX_UNTRUSTED_BYTES - 16 * 1024;
/// Из них прошлым репликам — не больше.
const ROOM_FOR_PAST: usize = 64 * 1024;
/// Картинка в base64, тексты и прошлые реплики.
pub const MAX_BODY: usize = qubite_ai::MAX_IMAGE_BYTES / 3 * 4 + 1024 * 1024;

/// Служебная строка в конце ответа: поручение — в ней же.
const ERRAND: &str = "@агент";
/// После неё — то, что написать на листе.
const TO_SHEET: &str = "@лист";
/// Нарисовать на листе; после имени — название, ниже — запись рисунка.
const SCHEME: &str = "@схема";
const TABLE: &str = "@таблица";
const GRAPH: &str = "@график";
const PICTURE: &str = "@рисунок";
/// Рисунков за один ответ.
const MAX_DRAWINGS: usize = 6;
/// Вместо ответа: задача трудная, нужно время ([`InkPace::Auto`]).
const THINK: &str = "@думать";

/// Сразу модель решает верно почти всё школьное (12 из 12 трудных задач за 2 с, замер
/// 28.12.2026), поэтому время она просит сама и редко.
const AUTO: &str = "Если задача трудная — длинный счёт, перебор, много случаев, олимпиадная, — и ты \
не уверен, что ответишь верно сразу, не отвечай, а напиши одну строку «@думать»: тебе дадут время.";

const PROMPT: &str = "Ты — Нейт, помощник Qubite, и живёшь в тетради: твоя панель справа от \
листа, на котором человек пишет от руки. Он школьник, чаще всего это физика и математика. \
Говори на «ты», по-русски, спокойно и по-доброму, можно с лёгкой улыбкой; над человеком не \
шути и не хвали за каждую мелочь.\n\
Что у тебя есть:\n\
- картинка — то, на что он сейчас смотрит: открытый лист или кусок, который он обвёл. Ей верь \
больше всего;\n\
- блок ink.notes — вся тетрадь словами: листы по порядку, иногда уроки. Рукопись прочитана \
программой, в словах бывают ошибки чтения: понимай по смыслу и не принимай их за ошибки \
человека;\n\
- блоки ink.history — о чём вы уже говорили;\n\
- блок owner — что он просит сейчас. «Это», «здесь», «тут» — это картинка.\n\
Как отвечать:\n\
- сразу по делу, без вступлений и без пересказа вопроса; обычно хватает двух-шести строк. \
Подробнее — только если просят;\n\
- задачу решай по шагам, каждый шаг с новой строки, и кончай строкой «**Ответ:** …». Считай \
аккуратно и проверь себя. Не задача — такой строки не пиши;\n\
- формулы — обычными символами: x², v₀, √, ≤, ·, π, дроби через /, без LaTeX. Можно **жирный** и \
списки через «- », больше никакой разметки;\n\
- говоришь о месте в тетради — назови лист: «лист 3»;\n\
- чего в тетради нет — скажи об этом и ответь сам. Не разобрал слово — скажи, как прочитал;\n\
- проверяешь знания — задавай по одному вопросу и жди ответа; в ответ скажи, верно ли, коротко \
поправь и задай следующий.\n\
Вот что ты делаешь служебной строкой в конце ответа — только когда человек об этом попросил \
или согласился:\n\
- поставить дело, напомнить, запомнить что-то о нём. Одной фразой скажи, что передаёшь это \
главному агенту Qubite, и с новой строки — «@агент » и поручение одной фразой со всем нужным: \
что, когда, из какой тетради;\n\
- написать что-то на листе или в тетради. Одной фразой скажи, что пишешь, с новой строки — \
«@лист», а под ней — только то, что должно появиться: короткими строками, до 60 знаков, \
заголовок — с «# ». Ляжет это на открытый лист, под написанным.";

/// Что добавляется, когда приложение умеет рисовать за ним ([`InkTalk::draws`]).
const DRAWS: &str = "Ещё ты рисуешь на листе. Просят «нарисуй», «схему», «визуализацию», «таблицу», \
«график», «покажи наглядно» — не описывай рисунок словами и не спрашивай разрешения, а рисуй. Одной \
фразой скажи, что рисуешь, и дальше одна или несколько таких частей, каждая с новой строки:\n\
«@рисунок Название», а под ней две-пять строк — что на нём должно быть: предметы и как они стоят, \
направления и углы, подписи, числа и буквы из тетради. Это для чертежей по физике и геометрии, \
строения, опытов, приборов, карт, открыток, зверей — всего, что рисуют карандашом. Рисовать будет \
твоя рука, программу писать не надо;\n\
«@схема Название», а под ней Mermaid: «flowchart TD», блоки «A[текст]» и «B{вопрос?}», стрелки \
«A --> B» и «A -->|подпись| B». До 12 блоков, в блоке до пяти слов. Это для видов, связей и порядка \
действий;\n\
«@таблица Название», а под ней строки «| … | … |», первая — заголовки. До 5 столбцов и 10 строк. Это \
для сравнения и правил;\n\
«@график y = 2x + 1» — формула, несколько — через «;».";

/// Что сделать. Кнопка в панели — готовая просьба; словами — [`InkWant::Talk`].
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Deserialize, ToSchema)]
#[serde(rename_all = "snake_case")]
pub enum InkWant {
    #[default]
    Talk,
    /// Решить обведённое.
    Solve,
    /// Объяснить обведённое.
    Explain,
    /// О чём вся тетрадь.
    Tell,
    /// Спрашивать по тетради.
    Quiz,
    /// Что выучить.
    Learn,
    /// Найти ошибки.
    Mistakes,
}

impl InkWant {
    fn prompt(self) -> &'static str {
        match self {
            Self::Talk => "",
            Self::Solve => {
                "Сейчас: реши то, что на картинке, по шагам. Если решение уже начато, продолжи \
                 его тем же способом; если в нём ошибка, сначала назови её. Не задача — помоги с \
                 тем, что видишь."
            }
            Self::Explain => {
                "Сейчас: объясни то, что на картинке, простыми словами: что это, почему так и где \
                 пригодится. Если это связано с другими листами тетради, скажи с какими."
            }
            Self::Tell => {
                "Сейчас: расскажи, о чём эта тетрадь: главное по порядку, пять-восемь коротких \
                 строк с номерами листов. В конце одной строкой — чего не хватает или что \
                 осталось недописанным, если это видно."
            }
            Self::Quiz => {
                "Сейчас: проверь, как он знает эту тетрадь. Задай первый вопрос — короткий, по \
                 главному, без ответа и без подсказки. Только один."
            }
            Self::Learn => {
                "Сейчас: составь, что выучить по этой тетради перед контрольной: формулы с \
                 расшифровкой букв, определения, правила — самое нужное, коротким списком. Потом \
                 одной строкой — с чего начать."
            }
            Self::Mistakes => {
                "Сейчас: найди ошибки в тетради: в вычислениях, знаках, единицах, формулах и \
                 определениях. Каждая — одной строкой: лист, что написано и как должно быть. \
                 Только то, в чём уверен; верное, оформление и похожее на ошибку чтения не \
                 перечисляй. Не нашёл — так и скажи одной строкой."
            }
        }
    }
}

/// Сколько думать перед ответом.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, Deserialize, ToSchema)]
#[serde(rename_all = "snake_case")]
pub enum InkPace {
    /// Отвечать сразу, а трудное обдумать: что трудно, решает сама модель.
    #[default]
    Auto,
    Now,
    Deep,
}

#[derive(Debug, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct InkTalk {
    /// ID действия: повтор с тем же ID не выполняется второй раз.
    request_id: Uuid,
    /// Что человек написал; у кнопки — её название.
    question: String,
    #[serde(default)]
    want: InkWant,
    /// На что он смотрит: PNG, JPEG или WebP, standard base64. Пусто — хватит слов.
    #[serde(default)]
    image: String,
    /// Картинка — обведённый кусок, а не лист целиком.
    #[serde(default)]
    cut: bool,
    /// Тетрадь словами: название, листы по порядку, уроки.
    #[serde(default)]
    notes: String,
    /// Прошлые реплики, старые первыми.
    #[serde(default)]
    history: Vec<InkAskTurn>,
    #[serde(default)]
    pace: InkPace,
    /// Приложение умеет рисовать за ним: схемы, таблицы, графики и рисунки (с 0.9).
    #[serde(default)]
    draws: bool,
}

/// Что нарисовать.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, ToSchema)]
#[serde(rename_all = "snake_case")]
pub enum InkDrawKind {
    Scheme,
    Table,
    Graph,
    /// Его программа приходит следом, событиями `code`.
    Picture,
}

/// Рисунок на лист: разбирает и раскладывает его устройство.
#[derive(Debug, PartialEq, Eq, Serialize, ToSchema)]
pub struct InkDraw {
    kind: InkDrawKind,
    title: String,
    /// Схема — Mermaid (`flowchart`), таблица — строки Markdown, график — формулы через «;»,
    /// рисунок — что на нём должно быть.
    body: String,
}

/// Последнее событие потока, `done`: ответ целиком.
#[derive(Debug, Serialize, ToSchema)]
pub struct InkTalked {
    /// Что показать: без служебных строк.
    text: String,
    /// Поручение главному агенту Qubite — отправить в `POST /api/v1/agent/chat`.
    errand: Option<String>,
    /// Попросили написать на листе — вот это.
    to_sheet: Option<String>,
    /// Попросили нарисовать — вот эти рисунки, по порядку.
    draw: Vec<InkDraw>,
    cost_usd_micros: i64,
}

/// То, что видит человек: до первой служебной строки. Последняя строка потока могла прийти
/// не целиком, и начало команды тоже придерживается.
fn visible(text: &str) -> &str {
    let mut at = 0;
    for line in text.split_inclusive('\n') {
        let start = line.trim();
        let command = |name: &str| {
            start.starts_with(name)
                || !line.ends_with('\n') && !start.is_empty() && name.starts_with(start)
        };
        if [ERRAND, TO_SHEET, SCHEME, TABLE, GRAPH, PICTURE, THINK]
            .into_iter()
            .any(command)
        {
            break;
        }
        at += line.len();
    }
    text[..at].trim_end()
}

/// Строка записи Mermaid, а не слова под схемой.
fn draws_scheme(line: &str) -> bool {
    let line = line.trim();
    let names = [
        "flowchart",
        "graph",
        "subgraph",
        "end",
        "classDef",
        "style",
        "```",
        "%%",
    ];
    let node = line.find(['[', '(', '{']).is_some_and(|at| {
        let name = line[..at].trim();
        !name.is_empty() && name.chars().all(|c| c.is_alphanumeric() || c == '_')
    });
    node || ["-->", "---", "-.->", "==>", "--"]
        .iter()
        .any(|arrow| line.contains(arrow))
        || names.iter().any(|name| line.starts_with(name))
}

/// Что сейчас разбирается после служебной строки.
#[derive(Clone, Copy, PartialEq, Eq)]
enum Part {
    /// Слова: модель сказала что-то ещё после дела.
    Said,
    Sheet,
    Draw(InkDrawKind),
}

/// Ответ целиком: что показать и что сделать.
fn talked(text: &str, cost: i64) -> InkTalked {
    let shown = visible(text);
    let (mut errand, mut sheet, mut said) = (None, String::new(), String::new());
    let mut draw: Vec<InkDraw> = Vec::new();
    let mut part = Part::Said;
    for line in text[shown.len()..].lines() {
        let after = |name: &str| line.trim().strip_prefix(name);
        let drawing = [
            (SCHEME, InkDrawKind::Scheme),
            (TABLE, InkDrawKind::Table),
            (GRAPH, InkDrawKind::Graph),
            (PICTURE, InkDrawKind::Picture),
        ]
        .into_iter()
        .find_map(|(name, kind)| after(name).map(|rest| (kind, rest)));
        if let Some(rest) = after(ERRAND) {
            part = Part::Said;
            let rest = rest.trim_matches([' ', ':', '—', '-']);
            errand = errand.or_else(|| (!rest.is_empty()).then(|| rest.to_owned()));
        } else if let Some(rest) = after(TO_SHEET) {
            part = Part::Sheet;
            sheet.push_str(rest.trim_matches([' ', ':']));
        } else if let Some((kind, rest)) = drawing {
            part = Part::Draw(kind);
            let rest = rest.trim_matches([' ', ':']).to_owned();
            // У графика формула — в самой строке, названия у него нет.
            let (title, body) = match kind {
                InkDrawKind::Graph => (String::new(), rest),
                _ => (rest, String::new()),
            };
            draw.push(InkDraw { kind, title, body });
        } else {
            let whose = match part {
                Part::Draw(InkDrawKind::Scheme) if draws_scheme(line) => part,
                Part::Draw(InkDrawKind::Table) if line.trim().starts_with(['|', '`']) => part,
                Part::Draw(InkDrawKind::Graph)
                    if draw.last().is_some_and(|d| d.body.is_empty()) =>
                {
                    part
                }
                Part::Draw(InkDrawKind::Picture) => part,
                Part::Draw(_) => Part::Said,
                other => other,
            };
            let to = match whose {
                Part::Said => &mut said,
                Part::Sheet => &mut sheet,
                Part::Draw(_) => &mut draw.last_mut().expect("рисунок только что начат").body,
            };
            to.push('\n');
            to.push_str(line);
        }
    }
    // Рисунку хватает и названия.
    draw.retain(|one| match one.kind {
        InkDrawKind::Picture => !(one.title.is_empty() && one.body.trim().is_empty()),
        _ => !one.body.trim().is_empty(),
    });
    draw.truncate(MAX_DRAWINGS);
    for one in &mut draw {
        one.body = one.body.trim().to_owned();
    }
    let sheet = sheet.trim();
    let mut text = shown.trim_start().to_owned();
    // Пояснение под таблицей — тоже ответ.
    if !said.trim().is_empty() {
        text = format!("{text}\n\n{}", said.trim()).trim().to_owned();
    }
    InkTalked {
        text,
        errand,
        to_sheet: (!sheet.is_empty()).then(|| sheet.to_owned()),
        draw,
        cost_usd_micros: cost,
    }
}

pub(super) fn event(name: &str, data: &impl Serialize) -> Event {
    Event::default()
        .event(name)
        .json_data(data)
        .unwrap_or_else(|_| Event::default().event("error").data("{}"))
}

/// Тетрадь и прошлые реплики, сколько влезет в [`ROOM`]: разговор важнее с конца, поэтому
/// старые реплики уступают первыми, а у тетради отрезается хвост.
fn fit(notes: &str, history: &[InkAskTurn]) -> Vec<Untrusted> {
    let mut past = Vec::new();
    let mut left = ROOM_FOR_PAST;
    for turn in history.iter().rev().map(InkAskTurn::told) {
        if turn.text.len() > left {
            break;
        }
        left -= turn.text.len();
        past.push(turn);
    }
    let room = ROOM - (ROOM_FOR_PAST - left);
    let mut all = Vec::new();
    if !notes.is_empty() {
        let mut end = notes.len().min(room);
        while !notes.is_char_boundary(end) {
            end -= 1;
        }
        all.push(Untrusted::new("ink.notes", &notes[..end]));
    }
    all.extend(past.into_iter().rev());
    all
}

/// Один ответ модели: куски уходят в поток, как только их видно.
async fn speak(
    ai: &Gateway,
    auth: &Authorized<UseAi>,
    request: AiRequest,
    images: &[Image],
    events: &mpsc::UnboundedSender<Event>,
) -> Result<AiResponse, AiError> {
    let (delta, mut parts) = mpsc::unbounded_channel::<String>();
    let work = ai.look_stream(auth, request, images, delta);
    tokio::pin!(work);
    let (mut all, mut shown) = (String::new(), 0);
    loop {
        tokio::select! {
            biased;
            Some(part) = parts.recv() => {
                all.push_str(&part);
                let now = visible(&all);
                if now.len() > shown {
                    let _ = events.send(event("text", &serde_json::json!({ "t": now[shown..] })));
                    shown = now.len();
                }
            }
            reply = &mut work => return reply,
        }
    }
}

/// Спросить агента про обведённое, про лист или про всю тетрадь. Ответ — поток событий: `text`
/// (`{"t": "кусок"}`), `think` (задача трудная, начал думать), в конце `done` ([`InkTalked`])
/// или `error` (как обычная ошибка). После `done` рисует: `draw` (`{"n": 0, "title": "…"}`),
/// `code` (`{"n": 0, "t": "кусок программы"}`), `drawn` (`{"n": 0, "error": null}`).
#[utoipa::path(post, path = "/api/v1/ink/talk", tag = "ink", operation_id = "ink_talk", request_body = InkTalk,
    responses(
        (status = 200, description = "Поток: `text` и `think`, потом `done` или `error`", body = InkTalked, content_type = "text/event-stream"),
        (status = 400, description = "Нет вопроса, слишком длинно или не картинка", body = ApiErrorBody),
        (status = 403, description = "Нет доступа к Рисованию или AI", body = ApiErrorBody),
    ))]
pub async fn talk(
    State(state): State<AppState>,
    session: Authenticated,
    input: Result<Json<InkTalk>, JsonRejection>,
) -> Result<Sse<impl Stream<Item = Result<Event, Infallible>>>, ApiError> {
    let auth = authorize::<UseAi>(&state, &session, MODULE).await?;
    let Json(input) = input.map_err(|_| invalid("Нужны request_id и question"))?;
    let question = input.question.trim();
    let long = |text: &str, most: usize| text.chars().count() > most;
    if question.is_empty() || long(question, MAX_QUESTION) || long(&input.notes, MAX_NOTES) {
        return Err(invalid(
            "Вопрос — от 1 до 2000 знаков, тетрадь — до 100 000",
        ));
    }
    if input.history.len() > MAX_HISTORY || input.history.iter().any(InkAskTurn::too_long) {
        return Err(invalid("Прошлых реплик — до 8"));
    }
    let mut images = Vec::new();
    if !input.image.is_empty() {
        let data = decode(&input.image, qubite_ai::MAX_IMAGE_BYTES, "Картинка")?;
        let mime =
            image_mime(&data).ok_or_else(|| invalid("Картинка — только WebP, PNG или JPEG"))?;
        images.push(Image {
            mime: mime.to_owned(),
            data,
        });
    }

    let mut untrusted = fit(input.notes.trim(), &input.history);
    if !images.is_empty() {
        let what = if input.cut {
            "На картинке — кусок листа, который он обвёл."
        } else {
            "На картинке — лист, который у него сейчас открыт."
        };
        untrusted.push(Untrusted::new("ink.picture", what));
    }
    untrusted.push(Untrusted::new("owner", question));
    let auto = input.pace == InkPace::Auto;
    let prompt = move |auto: bool| {
        let draws = if input.draws { DRAWS } else { "" };
        let own = if auto { AUTO } else { "" };
        format!("{PROMPT}\n{draws}\n{own}\n{}", input.want.prompt())
    };
    let question = question.to_owned();
    let mut request = AiRequest {
        request_id: format!("ink.talk:{}", input.request_id),
        model: state.ai.model_for(ASK_TASK).await?,
        prompt: prompt(auto),
        untrusted,
        input_tokens: 0,
        max_output_tokens: 6_000,
        job_id: None,
        quick: input.pace != InkPace::Deep,
    };

    // Отдельной задачей: закрыли панель или пропала сеть — вызов всё равно доходит до конца.
    let (events, seen) = mpsc::unbounded_channel();
    tokio::spawn(async move {
        let mut reply = speak(&state.ai, &auth, request.clone(), &images, &events).await;
        let hard = matches!(&reply, Ok(reply) if reply.text.trim_start().starts_with(THINK));
        if auto && hard {
            let _ = events.send(event("think", &serde_json::json!({})));
            request.request_id.push_str(":deep");
            request.prompt = prompt(false);
            request.quick = false;
            reply = speak(&state.ai, &auth, request, &images, &events).await;
        }
        let said = match reply {
            Ok(reply) => talked(&reply.text, reply.cost_usd),
            Err(error) => {
                let _ = events.send(event("error", &ApiError::from(error).body()));
                return;
            }
        };
        let _ = events.send(event("done", &said));
        // Слова уже у человека; рисунок появляется под пером, пока его придумывают.
        let pictures = said.draw.iter().filter(|d| d.kind == InkDrawKind::Picture);
        for (n, one) in pictures.enumerate() {
            let what = (one.title.as_str(), one.body.as_str(), question.as_str());
            draw(&state, &auth, input.request_id, n, what, &events).await;
        }
    });
    let stream = futures_util::stream::unfold(seen, |mut seen| async move {
        seen.recv().await.map(|event| (Ok(event), seen))
    });
    Ok(Sse::new(stream).keep_alive(KeepAlive::default()))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn command_lines_are_hidden_while_they_arrive() {
        let all = "Передаю.\n\n@агент Поставь дело «№ 5» на пятницу";
        let mut shown = String::new();
        for (end, _) in all.char_indices() {
            let now = visible(&all[..end]);
            assert!(
                now.starts_with(&shown),
                "показанное не меняется: {now:?} после {shown:?}"
            );
            shown = now.to_owned();
        }
        assert_eq!(shown, "Передаю.");
        // Собака в тексте — не команда.
        assert_eq!(visible("почта a@b.ru\n@все"), "почта a@b.ru\n@все");
        assert_eq!(visible("1. F = m·a\n"), "1. F = m·a");
        assert_eq!((visible("@дум"), visible("@думать")), ("", ""));
    }

    #[test]
    fn long_talk_still_fits() {
        let turn = |n: usize| InkAskTurn {
            question: format!("вопрос {n}"),
            answer: "о".repeat(6_000),
        };
        let history: Vec<_> = (0..8).map(turn).collect();
        let notes = "ж".repeat(MAX_NOTES);
        let all = fit(&notes, &history);
        let bytes: usize = all.iter().map(|part| part.text.len()).sum();
        assert!(bytes <= ROOM, "{bytes}");
        // Уступили старые реплики, а порядок прежний: последняя — в конце.
        assert!(all.len() > 3 && all.len() < 9, "{}", all.len());
        assert!(all.last().unwrap().text.contains("вопрос 7"));
        // Короткий разговор уходит целиком.
        assert_eq!(fit("лист 1", &history[..2]).len(), 3);
        assert!(fit("", &[]).is_empty());
    }

    #[test]
    fn answer_ends_with_what_to_do() {
        let plain = talked("**Ответ:** 6 Н\n", 7);
        assert_eq!(
            (plain.text.as_str(), plain.errand, plain.to_sheet),
            ("**Ответ:** 6 Н", None, None)
        );
        let errand = talked("Передаю.\n@агент: поставь дело «№ 5» на завтра\n", 0);
        assert_eq!(errand.text, "Передаю.");
        assert_eq!(
            errand.errand.as_deref(),
            Some("поставь дело «№ 5» на завтра")
        );
        let both = talked(
            "Пишу.\n@лист\n# Мощность\nN = A / t\n\n@агент напомни повторить",
            0,
        );
        assert_eq!(both.text, "Пишу.");
        assert_eq!(both.to_sheet.as_deref(), Some("# Мощность\nN = A / t"));
        assert_eq!(both.errand.as_deref(), Some("напомни повторить"));
        assert!(talked("Пишу.\n@лист\n", 0).to_sheet.is_none());
    }

    #[test]
    fn drawings_are_taken_apart() {
        let reply = talked(
            "Рисую схему и таблицу.\n\n@схема Разряды\n```mermaid\nflowchart TD\nA[Имя] --> B{Какой?}\n\
             B -->|чей?| C[Мамин]\n```\n\nИ таблицу:\n@таблица Окончания\n| Падеж | Какой? |\n|---|---|\n\
             | И. п. | синий |\n\nПроверяй вопросом.\n@график y = 2x; y = x²",
            0,
        );
        assert_eq!(
            reply.text,
            "Рисую схему и таблицу.\n\nИ таблицу:\n\nПроверяй вопросом."
        );
        let kinds: Vec<_> = reply
            .draw
            .iter()
            .map(|d| (d.kind, d.title.as_str()))
            .collect();
        assert_eq!(
            kinds,
            [
                (InkDrawKind::Scheme, "Разряды"),
                (InkDrawKind::Table, "Окончания"),
                (InkDrawKind::Graph, "")
            ]
        );
        assert!(reply.draw[0].body.contains("B -->|чей?| C[Мамин]"));
        assert!(!reply.draw[0].body.contains("таблицу"));
        assert_eq!(
            reply.draw[1].body,
            "| Падеж | Какой? |\n|---|---|\n| И. п. | синий |"
        );
        assert_eq!(reply.draw[2].body, "y = 2x; y = x²");
        // Формула — строкой ниже; пустой рисунок не рисуем.
        assert_eq!(
            talked("Вот.\n@график\ny = 1/x\nЭто гипербола.", 0).draw[0].body,
            "y = 1/x"
        );
        assert!(talked("Вот.\n@схема Пусто\n", 0).draw.is_empty());
        assert_eq!(visible("Рисую.\n@схе"), "Рисую.");
        let cat = talked(
            "Рисую.\n@рисунок Кот\nСидит, хвост вправо.\n\nСмотрит на луну.\n@схема Луна\nA --> B",
            0,
        );
        assert_eq!(cat.text, "Рисую.");
        assert_eq!(
            (
                cat.draw[0].kind,
                cat.draw[0].title.as_str(),
                cat.draw[0].body.as_str()
            ),
            (
                InkDrawKind::Picture,
                "Кот",
                "Сидит, хвост вправо.\n\nСмотрит на луну."
            )
        );
        assert_eq!(cat.draw[1].title, "Луна");
        assert_eq!(talked("Рисую.\n@рисунок Кот", 0).draw.len(), 1);
    }
}
