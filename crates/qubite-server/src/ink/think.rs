//! Задачи для модели, которая видит лист: прочитать почерк, проверить решение по шагам,
//! дать подсказку, разобрать формулу, схему, страницу учебника, пересказать урок.
//!
//! Все задачи — картинки и текст на входе, текст и иногда JSON на выходе; инструкции живут
//! только здесь. Считает и рисует устройство: модель лишь читает и объясняет.

use axum::{
    Json,
    extract::{State, rejection::JsonRejection},
};
use base64::{Engine as _, engine::general_purpose::STANDARD};
use qubite_ai::{AiRequest, Image, ListenRequest, Untrusted, voice};
use qubite_policy::UseAi;
use serde::{Deserialize, Serialize};
use serde_json::Value;
use utoipa::ToSchema;
use uuid::Uuid;

use super::{MODULE, decode, image_mime, invalid};
use crate::{
    AppState,
    auth::{ApiError, ApiErrorBody, Authenticated},
    modules::authorize,
};

/// Задача шлюза: модель выбирает owner в консоли AI, иначе — модель по умолчанию.
pub const THINK_TASK: &str = "ink.think";
const MAX_TEXT: usize = 60_000;
/// Четыре картинки по 4 МБ в base64 и текст.
pub const MAX_BODY: usize =
    qubite_ai::MAX_IMAGES * (qubite_ai::MAX_IMAGE_BYTES / 3 * 4) + 512 * 1024;
/// Минута речи в AAC — около 300 КБ; в base64 с запасом.
pub const MAX_LISTEN_BODY: usize = voice::MAX_AUDIO_BYTES / 3 * 4 + 64 * 1024;

/// Как записывать формулы: их читает и человек, и поиск.
const PLAIN_MATH: &str = "Формулы пиши обычными символами: x², v₀, √, ≤, ≠, ·, π, α, Δ, дроби \
через /, без LaTeX.";
const ONLY_JSON: &str = "Верни только JSON, без пояснений и без ограждения ```.";
/// Рамки на картинке: доли, чтобы не зависеть от размера.
const BOXES: &str = "box — [x, y, ширина, высота] в долях от ширины и высоты картинки, от 0 до 1, \
левый верхний угол — ноль; рамка плотно охватывает место.";
/// Чужой почерк: общая часть всех задач чтения.
const HAND: &str = "Ты читаешь рукопись одного человека, чаще всего школьника: русский и \
английский текст, физика, математика. Если есть картинка с образцами почерка — на ней под \
каждой его буквой подписана печатная: сверяйся с ней, прежде всего в похожих буквах (д и g, т и \
m, и и u, ш и щ, л и м, ь и ъ, а и о). Черновые варианты чтения от программы планшета — только \
подсказка, они часто ошибаются. Читай по смыслу, но ничего не добавляй от себя и не исправляй \
содержание.";

/// Что сделать. Имя — часть протокола с устройством.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Deserialize, ToSchema)]
#[serde(rename_all = "snake_case")]
pub enum InkTask {
    /// Прочитать написанное в поле: одна мысль, команда, несколько слов.
    Read,
    /// Прочитать пронумерованные строки листа.
    Lines,
    /// Переписать рукопись в Markdown.
    Markdown,
    /// Прочитать формулу для графика.
    Formula,
    /// Разобрать задачу для точного счёта с единицами.
    Calc,
    /// Проверить решение по шагам, с местами на картинке.
    Check,
    /// Одна подсказка, без решения.
    Hint,
    /// Сравнить два решения.
    Compare,
    /// Схема от руки — в узлы и стрелки.
    Diagram,
    /// Шпаргалка по конспекту.
    Sheet,
    /// Задания на странице учебника.
    Workbook,
    /// Краткий пересказ урока по расшифровке.
    Summary,
    /// Конспект по теме — его потом напишет почерк человека.
    Notes,
}

impl InkTask {
    fn prompt(self) -> String {
        match self {
            Self::Read => format!(
                "{HAND} На первой картинке — то, что он сейчас написал в поле ввода. Верни ровно \
                 этот текст: без кавычек, пояснений и переносов строк, с обычными пробелами и \
                 знаками препинания, как написано. {PLAIN_MATH} Если на картинке ничего не \
                 написано, верни пустую строку."
            ),
            Self::Lines => format!(
                "{HAND} На первой картинке — строки его листа, слева от каждой печатный номер. \
                 {PLAIN_MATH} {ONLY_JSON} Вид: {{\"lines\":[{{\"n\":1,\"t\":\"текст строки\"}}]}}. \
                 По одной записи на каждый номер, номер в текст не включай; строку, где не слова \
                 и не формулы, а рисунок, верни с пустым t."
            ),
            Self::Markdown => format!(
                "{HAND} Перепиши рукопись с картинки в Markdown: заголовки (#), списки, таблицы, \
                 выделение — там, где они видны в рукописи. Формулы — в $…$ и $$…$$ на LaTeX. \
                 Рисунок или схему отметь строкой «*[рисунок: что на нём]*». Верни только \
                 Markdown, без вступления и без ограждения ```."
            ),
            Self::Formula => format!(
                "{HAND} Прочитай формулу. {ONLY_JSON} Вид: {{\"text\":\"как написано\",\
                 \"calc\":\"y = a*x^2 + b\",\"params\":[{{\"name\":\"a\",\"value\":1}}],\
                 \"x\":\"x\",\"from\":-10,\"to\":10}}. calc — запись для калькулятора: только \
                 + - * / ^ ( ), функции sqrt cbrt sin cos tan asin acos atan ln log exp abs, \
                 константы pi и e, умножение всегда знаком *, десятичная точка. Слева — y, x, r \
                 или неявная запись вида x^2 + y^2 = 25. Физическую формулу приведи к функции \
                 одной величины: x — та, от которой график, остальные — в params с разумными \
                 числами. from и to — на каком отрезке смотреть. Несколько формул — массив таких \
                 записей в поле \"all\"."
            ),
            Self::Calc => format!(
                "{HAND} На картинке — условие задачи или вычисление. Считать не нужно: точно \
                 посчитает программа. Составь ей план. {ONLY_JSON} Вид: {{\"given\":[{{\"name\":\"m\",\
                 \"value\":\"0.2\",\"unit\":\"кг\",\"about\":\"масса\"}}],\"steps\":[{{\"name\":\"F\",\
                 \"expr\":\"m*g\",\"unit\":\"Н\",\"why\":\"второй закон Ньютона\"}}],\
                 \"answer\":\"F\"}}. Имена — латиницей с цифрами (v0, t1), без пробелов; числа — с \
                 десятичной точкой; единицы — кг, г, м, см, км, с, мин, ч, Н, Дж, Вт, Па, Кл, В, \
                 А, Ом, К, °C, моль, рад, °, м/с, м/с^2, кг/м^3 и подобные, без единицы — пустая \
                 строка. Нужные константы (g = 9.8 м/с^2 и другие) тоже внеси в given. В expr \
                 только + - * / ^ ( ), sqrt sin cos tan asin acos atan ln log exp abs и имена, \
                 введённые раньше. Простое вычисление без условия — один шаг."
            ),
            Self::Check => format!(
                "{HAND} Проверь решение на картинке по шагам: каждую строку, знак, число, \
                 единицу и логику; пересчитай всё сам. {PLAIN_MATH} {ONLY_JSON} Вид: \
                 {{\"steps\":[{{\"t\":\"строка, как написана\",\
                 \"box\":[0.1,0.2,0.5,0.08],\"ok\":true,\"note\":\"\"}}],\
                 \"summary\":\"итог в одной-двух фразах\"}}. {BOXES} Шаги — по порядку, как \
                 записаны. У верного шага note пустой; у неверного — коротко, что не так и как \
                 должно быть. Ошибку, которая только тянется из прошлого шага, отмечай ok: true и \
                 в note пиши «дальше из-за ошибки выше»."
            ),
            Self::Hint => format!(
                "{HAND} Человек решает задачу на картинке и застрял. Посмотри, до какого места он \
                 дошёл верно, и дай ровно одну подсказку к следующему шагу: наводящий вопрос или \
                 нужный закон. Решение, ответ и сами вычисления не показывай. Если уже есть ошибка \
                 — подскажи, куда посмотреть, но не исправляй за него. {PLAIN_MATH} Одна-три фразы \
                 простым языком, на «ты»."
            ),
            Self::Compare => format!(
                "{HAND} На первой картинке — первое решение, на второй — второе решение той же \
                 задачи. Сравни их. {PLAIN_MATH} {ONLY_JSON} Вид: {{\"changes\":[{{\"was\":\"…\",\
                 \"now\":\"…\",\"kind\":\"better\",\"boxA\":[0,0,0.1,0.1],\"boxB\":[0,0,0.1,0.1],\
                 \"why\":\"…\"}}],\"verdict\":\"какое верное и почему\"}}. kind — better, worse или \
                 other. {BOXES} boxA — на первой картинке, boxB — на второй; нет такого места — \
                 null."
            ),
            Self::Diagram => format!(
                "{HAND} На картинке — схема от руки: блоки, стрелки, подписи. {ONLY_JSON} Вид: \
                 {{\"nodes\":[{{\"id\":\"1\",\"text\":\"Старт\",\"shape\":\"rect\",\
                 \"box\":[0.1,0.1,0.2,0.1]}}],\"edges\":[{{\"from\":\"1\",\"to\":\"2\",\"text\":\"\",\
                 \"arrow\":true}}]}}. shape — rect, round, diamond, circle или text (подпись без \
                 рамки). {BOXES} Сохрани взаимное расположение блоков."
            ),
            Self::Sheet => format!(
                "{HAND} Сделай по этому конспекту шпаргалку: только то, что нужно вспомнить на \
                 контрольной — формулы с расшифровкой букв, определения, правила, порядок \
                 решения. {PLAIN_MATH} {ONLY_JSON} Вид: {{\"title\":\"тема\",\"blocks\":[{{\
                 \"head\":\"раздел\",\"lines\":[\"F = m·a — сила, Н\"]}}]}}. Строки короткие, до 60 \
                 знаков, без повторов."
            ),
            Self::Workbook => format!(
                "На картинке — страница учебника или задачника. Найди на ней задания, которые \
                 надо выполнять письменно. {PLAIN_MATH} {ONLY_JSON} Вид: {{\"tasks\":[{{\"n\":\
                 \"12.3\",\"text\":\"условие полностью\",\"box\":[0.1,0.2,0.8,0.1],\"space\":\
                 \"medium\"}}]}}. {BOXES} space — сколько места нужно для решения: small (пара \
                 строк), medium (треть листа), large (целый лист). Теория и примеры с решением — \
                 не задания; нет заданий — пустой список."
            ),
            Self::Summary => format!(
                "Перед тобой расшифровка урока, распознанная с диктофона: в ней бывают ошибки \
                 распознавания, повторы и посторонние разговоры. Сделай краткий пересказ для \
                 ученика. {PLAIN_MATH} {ONLY_JSON} Вид: {{\"title\":\"тема урока\",\"main\":[\
                 \"главная мысль\"],\"terms\":[{{\"word\":\"термин\",\"about\":\"что это\"}}],\
                 \"homework\":\"что задали или пусто\",\"questions\":[\"что могут спросить\"]}}. \
                 Только то, что действительно прозвучало. Номера заданий в homework пиши с «№»: \
                 «№ 5», «№ 12». Не расслышал номер или не уверен — не выдумывай, напиши как \
                 услышал или оставь homework пустым."
            ),
            Self::Notes => format!(
                "Составь конспект по теме или материалу человека — его потом запишут от руки в \
                 тетрадь. Коротко, как пишут на уроке: определения, формулы, правила, один-два \
                 примера. {PLAIN_MATH} {ONLY_JSON} Вид: {{\"title\":\"тема\",\"lines\":[{{\
                 \"kind\":\"text\",\"t\":\"строка\"}}]}}. kind — head (подзаголовок), text, formula \
                 (отдельной строкой) или list. Строка — до 70 знаков. Не больше 40 строк, если не \
                 просили подробнее."
            ),
        }
    }

    /// Отвечает JSON, а не текстом для человека.
    fn structured(self) -> bool {
        !matches!(self, Self::Read | Self::Markdown | Self::Hint)
    }

    /// Без картинки не имеет смысла.
    fn needs_picture(self) -> bool {
        !matches!(self, Self::Summary | Self::Notes | Self::Sheet)
    }
}

#[derive(Debug, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct InkThink {
    /// ID действия: повтор с тем же ID не выполняется второй раз.
    request_id: Uuid,
    task: InkTask,
    /// PNG, JPEG или WebP, standard base64, до четырёх по 4 МБ.
    #[serde(default)]
    images: Vec<String>,
    /// Последняя картинка — образцы почерка (прописи).
    #[serde(default)]
    hand: bool,
    /// Черновые варианты чтения, вопрос, расшифровка — что нужно задаче.
    #[serde(default)]
    text: String,
    /// Подумать дольше. Без этого — сразу: чтение и проверка от раздумий лучше не становятся
    /// (замеры — docs/engineering/INK_FORMAT.md), а человек ждёт.
    #[serde(default)]
    deep: bool,
}

#[derive(Debug, Serialize, ToSchema)]
pub struct InkThought {
    /// Ответ словами; у задач с JSON — как пришло.
    text: String,
    /// Разобранный JSON; `null` — задача текстовая или ответ не разобран.
    #[schema(value_type = Option<Object>)]
    data: Option<Value>,
    cost_usd_micros: i64,
}

/// JSON из ответа модели: иногда она всё же пишет вокруг пару слов или ограждение.
fn json_of(text: &str) -> Option<Value> {
    let start = text.find(['{', '['])?;
    let end = text.rfind(['}', ']'])?;
    serde_json::from_str(text.get(start..=end)?).ok()
}

/// Задача модели про лист: чтение почерка, проверка, подсказка, разбор.
#[utoipa::path(post, path = "/api/v1/ink/think", tag = "ink", operation_id = "ink_think", request_body = InkThink,
    responses(
        (status = 200, description = "Ответ", body = InkThought),
        (status = 400, description = "Нет картинки или слишком длинный текст", body = ApiErrorBody),
        (status = 403, description = "Нет доступа к Рисованию или AI", body = ApiErrorBody),
        (status = 409, description = "Бюджет AI исчерпан, повтор или нет модели", body = ApiErrorBody),
    ))]
pub async fn think(
    State(state): State<AppState>,
    session: Authenticated,
    input: Result<Json<InkThink>, JsonRejection>,
) -> Result<Json<InkThought>, ApiError> {
    let auth = authorize::<UseAi>(&state, &session, MODULE).await?;
    let Json(input) = input.map_err(|_| invalid("Нужны request_id и task"))?;
    if input.text.chars().count() > MAX_TEXT || input.images.len() > qubite_ai::MAX_IMAGES {
        return Err(invalid("Текст — до 60 000 знаков, картинок — до четырёх"));
    }
    let own = input.images.len() - usize::from(input.hand && !input.images.is_empty());
    if own == 0 && input.task.needs_picture() {
        return Err(invalid("Нужна картинка"));
    }
    if own == 0 && input.text.trim().is_empty() {
        return Err(invalid("Нужен текст или картинка"));
    }
    let images = input
        .images
        .iter()
        .map(|image| {
            let data = decode(image, qubite_ai::MAX_IMAGE_BYTES, "Картинка")?;
            let mime =
                image_mime(&data).ok_or_else(|| invalid("Картинка — только WebP, PNG или JPEG"))?;
            Ok(Image {
                mime: mime.to_owned(),
                data,
            })
        })
        .collect::<Result<Vec<_>, ApiError>>()?;
    let mut untrusted = Vec::new();
    if input.hand {
        untrusted.push(Untrusted::new(
            "ink.hand",
            "Последняя картинка — образцы почерка этого человека.".to_owned(),
        ));
    }
    if !input.text.trim().is_empty() {
        untrusted.push(Untrusted::new("ink.text", input.text.trim().to_owned()));
    }
    if untrusted.is_empty() {
        untrusted.push(Untrusted::new("ink.text", "Смотри картинку.".to_owned()));
    }
    let request = AiRequest {
        request_id: format!("ink.think:{}", input.request_id),
        model: state.ai.model_for(THINK_TASK).await?,
        prompt: input.task.prompt(),
        untrusted,
        input_tokens: 0,
        max_output_tokens: 8_000,
        job_id: None,
        quick: !input.deep,
    };
    let reply = if images.is_empty() {
        state.ai.complete(&auth, request).await?
    } else {
        state.ai.look(&auth, request, &images).await?
    };
    let text = reply.text.trim().to_owned();
    let data = input.task.structured().then(|| json_of(&text)).flatten();
    if input.task.structured() && data.is_none() {
        tracing::warn!(task = ?input.task, "Рисование: модель ответила не JSON");
    }
    Ok(Json(InkThought {
        text,
        data,
        cost_usd_micros: reply.cost_usd,
    }))
}

/// Кусок записи урока.
#[derive(Debug, Deserialize, ToSchema)]
#[serde(deny_unknown_fields)]
pub struct InkListen {
    request_id: Uuid,
    /// Звук, standard base64: до двух минут, до 1,2 МБ.
    audio: String,
    /// `audio/mp4`, `audio/webm`, `audio/ogg`, `audio/wav`…
    mime: String,
    duration_ms: u64,
}

#[derive(Debug, Serialize, ToSchema)]
pub struct InkHeard {
    text: String,
    cost_usd_micros: i64,
}

/// Расшифровать кусок записи.
#[utoipa::path(post, path = "/api/v1/ink/listen", tag = "ink", operation_id = "ink_listen", request_body = InkListen,
    responses(
        (status = 200, description = "Что сказали", body = InkHeard),
        (status = 400, description = "Пустая или слишком длинная запись", body = ApiErrorBody),
        (status = 403, description = "Нет доступа к Рисованию или AI", body = ApiErrorBody),
        (status = 409, description = "Бюджет AI исчерпан, повтор или нет модели", body = ApiErrorBody),
    ))]
pub async fn listen(
    State(state): State<AppState>,
    session: Authenticated,
    input: Result<Json<InkListen>, JsonRejection>,
) -> Result<Json<InkHeard>, ApiError> {
    let auth = authorize::<UseAi>(&state, &session, MODULE).await?;
    let Json(input) = input.map_err(|_| invalid("Нужны request_id, audio, mime и duration_ms"))?;
    let audio = decode(&input.audio, voice::MAX_AUDIO_BYTES, "Звук")?;
    let heard = state
        .ai
        .transcribe(
            &auth,
            ListenRequest {
                request_id: format!("ink.listen:{}", input.request_id),
                model: state.ai.model_for(voice::STT_TASK).await?,
                audio,
                mime: input.mime,
                language: Some("ru".into()),
                duration_ms: input.duration_ms,
            },
        )
        .await?;
    Ok(Json(InkHeard {
        text: heard.text,
        cost_usd_micros: heard.cost_usd,
    }))
}

/// Запрос бесплатной генерации картинки для вставки на лист (`ds-free` / `gigachat-image`).
#[derive(Debug, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct InkImage {
    #[allow(dead_code)]
    request_id: Uuid,
    prompt: String,
}

#[derive(Debug, Serialize)]
pub struct InkGenerated {
    image: String,
    mime: String,
}

/// Сгенерировать картинку по описанию через бесплатный `ds-free` (`gigachat-image`).
pub async fn image(
    State(state): State<AppState>,
    session: Authenticated,
    input: Result<Json<InkImage>, JsonRejection>,
) -> Result<Json<InkGenerated>, ApiError> {
    let auth = authorize::<UseAi>(&state, &session, MODULE).await?;
    let Json(input) = input.map_err(|_| invalid("Нужны request_id и prompt"))?;
    let bytes = state.ai.generate_image(&auth, &input.prompt).await?;
    let mime = image_mime(&bytes).unwrap_or("image/jpeg").to_owned();
    Ok(Json(InkGenerated {
        image: STANDARD.encode(bytes),
        mime,
    }))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn json_is_found_inside_an_answer() {
        assert_eq!(json_of("```json\n{\"a\":1}\n```").unwrap()["a"], 1);
        assert_eq!(json_of("Вот: [1, 2]").unwrap()[1], 2);
        assert!(json_of("нет").is_none());
        assert!(json_of("} {").is_none());
    }

    #[test]
    fn prompts_show_valid_examples() {
        for task in [
            InkTask::Lines,
            InkTask::Formula,
            InkTask::Calc,
            InkTask::Check,
            InkTask::Compare,
            InkTask::Diagram,
            InkTask::Sheet,
            InkTask::Workbook,
            InkTask::Summary,
            InkTask::Notes,
        ] {
            assert!(task.structured());
            let prompt = task.prompt();
            let from = prompt.find("Вид: ").expect("пример") + "Вид: ".len();
            let example = &prompt[from..];
            // Пример в инструкции — настоящий JSON: первая запись читается целиком.
            let mut stream = serde_json::Deserializer::from_str(example).into_iter::<Value>();
            assert!(
                matches!(stream.next(), Some(Ok(Value::Object(_)))),
                "{task:?}: {example}"
            );
        }
        assert!(!InkTask::Read.structured() && !InkTask::Summary.needs_picture());
    }
}
