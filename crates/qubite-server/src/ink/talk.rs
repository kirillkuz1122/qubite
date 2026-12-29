//! Разговор с агентом в тетради (D-1185). Он видит, на что человек смотрит, — обведённое или
//! открытый лист, — и знает словами всю тетрадь: тексты листов и уроков присылает устройство,
//! у него они самые свежие. Ответ идёт потоком: первые слова видны сразу.
//!
//! Сам агент здесь ничего не меняет. Попросили поставить дело или написать на листе — он
//! кончает ответ служебной строкой ([`ERRAND`], [`TO_SHEET`]), и выполняет её устройство:
//! поручение уходит главному агенту Qubite (его действия видны в ленте и откатываются),
//! текст ложится на лист одним шагом отмены.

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

use super::{ASK_TASK, InkAskTurn, MAX_HISTORY, MAX_QUESTION, MODULE, decode, image_mime, invalid};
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
Две вещи ты делаешь служебной строкой в конце ответа — только когда человек об этом попросил \
или согласился:\n\
- поставить дело, напомнить, запомнить что-то о нём. Одной фразой скажи, что передаёшь это \
главному агенту Qubite, и с новой строки — «@агент » и поручение одной фразой со всем нужным: \
что, когда, из какой тетради;\n\
- написать что-то на листе или в тетради. Одной фразой скажи, что пишешь, с новой строки — \
«@лист», а под ней — только то, что должно появиться: короткими строками, до 60 знаков, \
заголовок — с «# ». Ляжет это на открытый лист, под написанным.";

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
        if command(ERRAND) || command(TO_SHEET) || command(THINK) {
            break;
        }
        at += line.len();
    }
    text[..at].trim_end()
}

/// Ответ целиком: что показать и что сделать.
fn talked(text: &str, cost: i64) -> InkTalked {
    let shown = visible(text);
    let (mut errand, mut sheet, mut writing) = (None, String::new(), false);
    for line in text[shown.len()..].lines() {
        if let Some(rest) = line.trim().strip_prefix(ERRAND) {
            writing = false;
            let rest = rest.trim_matches([' ', ':', '—', '-']);
            errand = errand.or_else(|| (!rest.is_empty()).then(|| rest.to_owned()));
        } else if let Some(rest) = line.trim().strip_prefix(TO_SHEET) {
            writing = true;
            sheet.push_str(rest.trim_matches([' ', ':']));
        } else if writing {
            sheet.push('\n');
            sheet.push_str(line);
        }
    }
    let sheet = sheet.trim();
    InkTalked {
        text: shown.trim_start().to_owned(),
        errand,
        to_sheet: (!sheet.is_empty()).then(|| sheet.to_owned()),
        cost_usd_micros: cost,
    }
}

fn event(name: &str, data: &impl Serialize) -> Event {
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
/// или `error` (как обычная ошибка).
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
        let own = if auto { AUTO } else { "" };
        format!("{PROMPT}\n{own}\n{}", input.want.prompt())
    };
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
        let last = match reply {
            Ok(reply) => event("done", &talked(&reply.text, reply.cost_usd)),
            Err(error) => event("error", &ApiError::from(error).body()),
        };
        let _ = events.send(last);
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
}
