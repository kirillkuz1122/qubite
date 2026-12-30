//! Адаптер ds-free (AI-008): бесплатный шлюз моделей на этом же сервере,
//! OpenAI-совместимый. Основной провайдер Qubite (D-1160): DeepSeek отвечает,
//! рассуждает и видит картинки, GigaChat распознаёт русскую речь.
//!
//! Чем отличается от [`crate::openrouter`]:
//! - вызов ничего не стоит, поэтому сбой сервиса и обрыв — «не ушло»: шлюз
//!   повторит сам, а не будет держать резерв за «неизвестно»; «неизвестно»
//!   остаётся, только если человек уже увидел начало ответа;
//! - модель сначала рассуждает, и рассуждение занимает место в ответе: с малым
//!   потолком ответ приходит пустым, поэтому потолок всегда [`MAX_TOKENS`];
//! - думает она дольше обычных моделей — свой предел ожидания ([`Provider::patience`]);
//! - в расходе сервис пишет условную цену — её не берём: платить не за что.

use std::time::Duration;

use base64::{Engine as _, engine::general_purpose::STANDARD};
use qubite_kernel::Secret;
use serde::Deserialize;

use crate::{
    openrouter::{error_message, messages, parse_reply, read_stream, without_url},
    provider::{BoxFuture, Delta, Provider, ProviderCall, ProviderError, ProviderReply},
    voice::{self, Heard, Spoken, SttCall, TtsCall, VoiceProvider},
};

/// ID провайдера в базе (`ai_providers.id`).
pub const PROVIDER_ID: &str = "ds_free";
/// Модель ответов: сильнейшая из бесплатных, видит картинки.
pub const CHAT_MODEL: &str = "deepseek-v4.1-flash";
/// Распознавание речи.
pub const STT_MODEL: &str = "gigachat-asr";
/// Бесплатная генерация картинок (GigaChat / Kandinsky).
pub const IMAGE_MODEL: &str = "gigachat-image";
/// Модели, которые сервер заводит сам: имя, способность, контекст.
pub const MODELS: &[(&str, &str, i32)] = &[
    (CHAT_MODEL, "text", 1_000_000),
    ("GigaChat-4-708B-A41B", "text", 128_000),
    (STT_MODEL, voice::STT, 0),
];
/// Больше модель за один ответ не пишет; рассуждение — в этом же потолке.
const MAX_TOKENS: u32 = 32_000;

#[derive(Debug, Clone)]
pub struct DsFreeConfig {
    /// `http://127.0.0.1:4000/v1`
    pub base_url: String,
    pub api_key: Secret,
    /// Сколько ждать один ответ.
    pub patience: Duration,
}

pub struct DsFree {
    client: reqwest::Client,
    config: DsFreeConfig,
}

impl DsFree {
    pub fn new(config: DsFreeConfig) -> Result<Self, String> {
        let _ = rustls::crypto::ring::default_provider().install_default();
        // Сервис стоит рядом: прокси сервера (`HTTPS_PROXY`) здесь лишний.
        let client = reqwest::Client::builder()
            .no_proxy()
            .connect_timeout(Duration::from_secs(5))
            .user_agent(concat!("qubite/", env!("CARGO_PKG_VERSION")))
            .build()
            .map_err(|error| format!("HTTP-клиент не создан: {error}"))?;
        Ok(Self { client, config })
    }

    fn post(&self, path: &str) -> reqwest::RequestBuilder {
        self.client
            .post(format!(
                "{}/{path}",
                self.config.base_url.trim_end_matches('/')
            ))
            .bearer_auth(self.config.api_key.expose())
    }

    async fn chat(
        &self,
        call: &ProviderCall,
        delta: Option<Delta>,
    ) -> Result<ProviderReply, ProviderError> {
        let mut shown = false;
        let wait = self.config.patience;
        match tokio::time::timeout(wait, self.ask(call, delta, &mut shown)).await {
            Ok(reply) => reply,
            // Начатый ответ второй раз не начинаем: его начало человек уже читает.
            Err(_) if shown => Err(ProviderError::Unknown(
                "ds-free замолчал посреди ответа".into(),
            )),
            Err(_) => Err(ProviderError::Silent(format!(
                "ds-free молчит дольше {} с",
                wait.as_secs()
            ))),
        }
    }

    async fn ask(
        &self,
        call: &ProviderCall,
        delta: Option<Delta>,
        shown: &mut bool,
    ) -> Result<ProviderReply, ProviderError> {
        let mut body = serde_json::json!({
            "model": call.external_id,
            "messages": messages(call),
            "max_tokens": self.ceiling(call.max_output_tokens),
            "reasoning_effort": if call.quick { "none" } else { "max" },
            "stream": delta.is_some(),
        });
        if delta.is_some() {
            body["stream_options"] = serde_json::json!({ "include_usage": true });
        }
        let response = self
            .post("chat/completions")
            .json(&body)
            .send()
            .await
            .map_err(broken)?;
        let status = response.status().as_u16();
        let reply = if let (200..=299, Some(delta)) = (status, &delta) {
            match read_stream(response, delta, call, shown).await {
                Err(ProviderError::Unknown(reason)) if !*shown => {
                    return Err(ProviderError::NotSent(reason));
                }
                other => other?,
            }
        } else {
            let text = response.text().await.map_err(broken)?;
            if !(200..=299).contains(&status) {
                return Err(refused(status, &text));
            }
            match parse_reply(&text, call) {
                Err(ProviderError::Unknown(reason)) => return Err(ProviderError::NotSent(reason)),
                other => other?,
            }
        };
        if reply.text.trim().is_empty() {
            return Err(ProviderError::NotSent("модель ответила пустотой".into()));
        }
        Ok(ProviderReply {
            cost_usd: None,
            ..reply
        })
    }

    async fn hear(&self, call: &SttCall) -> Result<Heard, ProviderError> {
        // С таймкодами сервис сообщает и длину записи.
        let mut fields = vec![
            ("model", call.external_id.as_str()),
            ("response_format", "verbose_json"),
        ];
        if let Some(language) = call.language.as_deref() {
            fields.push(("language", language));
        }
        let audio = crate::mp4::streamable(&call.audio);
        let (boundary, body) = crate::elevenlabs::multipart(&fields, &audio, &call.mime);
        let response = self
            .post("audio/transcriptions")
            .header(
                "content-type",
                format!("multipart/form-data; boundary={boundary}"),
            )
            .body(body)
            .send()
            .await
            .map_err(broken)?;
        let status = response.status().as_u16();
        let text = response.text().await.map_err(broken)?;
        if !(200..=299).contains(&status) {
            return Err(refused(status, &text));
        }
        #[derive(Deserialize)]
        struct Reply {
            text: String,
            language: Option<String>,
            duration: Option<f64>,
        }
        let reply: Reply = serde_json::from_str(&text)
            .map_err(|error| ProviderError::NotSent(format!("ответ не прочитан: {error}")))?;
        Ok(Heard {
            text: reply.text.trim().to_owned(),
            language: reply.language,
            seconds: reply.duration,
        })
    }
}

/// Соединение не открылось или оборвалось: повторить можно, это бесплатно.
fn broken(error: reqwest::Error) -> ProviderError {
    ProviderError::NotSent(format!("ds-free не ответил: {}", without_url(&error)))
}

/// Ошибка в самом запросе — отказ, остальное сервис может исправить при повторе.
fn refused(status: u16, body: &str) -> ProviderError {
    match status {
        400 | 401 | 403 | 404 | 413 | 415 | 422 => {
            ProviderError::Refused(error_message(status, body))
        }
        _ => ProviderError::NotSent(error_message(status, body)),
    }
}

impl Provider for DsFree {
    fn complete<'a>(
        &'a self,
        call: &'a ProviderCall,
    ) -> BoxFuture<'a, Result<ProviderReply, ProviderError>> {
        Box::pin(self.chat(call, None))
    }

    fn stream<'a>(
        &'a self,
        call: &'a ProviderCall,
        delta: Delta,
    ) -> BoxFuture<'a, Result<ProviderReply, ProviderError>> {
        Box::pin(self.chat(call, Some(delta)))
    }

    fn patience(&self) -> Option<Duration> {
        Some(self.config.patience)
    }

    fn ceiling(&self, asked: u32) -> u32 {
        asked.max(MAX_TOKENS)
    }
}

impl VoiceProvider for DsFree {
    fn transcribe<'a>(&'a self, call: &'a SttCall) -> BoxFuture<'a, Result<Heard, ProviderError>> {
        Box::pin(self.hear(call))
    }

    fn speak<'a>(&'a self, _call: &'a TtsCall) -> BoxFuture<'a, Result<Spoken, ProviderError>> {
        Box::pin(async {
            Err(ProviderError::Refused(
                "ds-free только распознаёт речь".into(),
            ))
        })
    }
}

// ---------------------------------------------------------------- веб-поиск

/// Эндпоинт веб-поиска шлюза ds-free (`POST /v1/search/multitool-search`);
/// `/v1` уже есть в `base_url`.
const SEARCH_PATH: &str = "search/multitool-search";
/// Топ-5: столько результатов просим у сервиса и столько же отдаём.
const MAX_RESULTS: usize = 5;
/// Длиннее запрос не отправляем — отказ до выхода в сеть.
const MAX_QUERY_CHARS: usize = 500;
/// Дольше этого поиск не ждём, даже если настроек терпения больше: шлюз сам
/// отпускает поиск через минуту.
const SEARCH_TIMEOUT_CAP: Duration = Duration::from_secs(60);
/// Потолок тела ответа: мусор вместо JSON не должен качать память.
const MAX_SEARCH_BODY_BYTES: usize = 1_000_000;
/// Заголовок и выдержку обрезаем, чтобы не тащить страницы целиком.
const MAX_TITLE_CHARS: usize = 200;
const MAX_EXCERPT_CHARS: usize = 400;
/// Что сказать, когда поиск не дал ни одного годного результата.
const NO_RESULTS: &str = "Ничего не найдено.";

#[derive(Debug, Deserialize)]
struct SearchReply {
    results: Vec<SearchItem>,
}

#[derive(Debug, Deserialize)]
struct SearchItem {
    #[serde(default)]
    url: Option<String>,
    #[serde(default)]
    title: Option<String>,
    #[serde(default)]
    text: Option<String>,
    #[serde(default)]
    highlights: Vec<String>,
}

/// Веб-поиск через шлюз ds-free: топ-5 результатов — заголовки, URL http(s)
/// и выдержки — одним текстом.
///
/// Ключ уходит только на `config.base_url` и только Bearer-заголовком, как у
/// chat; перенаправления не выполняются. Запрос длиннее [`MAX_QUERY_CHARS`]
/// или пустой отклоняется до отправки. Ждём не дольше `config.patience` и не
/// дольше [`SEARCH_TIMEOUT_CAP`]; тело ответа читаем не больше
/// [`MAX_SEARCH_BODY_BYTES`].
pub async fn web_search(config: &DsFreeConfig, query: &str) -> Result<String, ProviderError> {
    let query = query.trim();
    if query.is_empty() {
        return Err(ProviderError::Refused("пустой запрос поиска".into()));
    }
    if query.chars().count() > MAX_QUERY_CHARS {
        return Err(ProviderError::Refused(format!(
            "запрос поиска длиннее {MAX_QUERY_CHARS} знаков"
        )));
    }
    let wait = config.patience.min(SEARCH_TIMEOUT_CAP);
    match tokio::time::timeout(wait, search(config, query)).await {
        Ok(reply) => reply,
        Err(_) => Err(ProviderError::Silent(format!(
            "ds-free молчит дольше {} с",
            wait.as_secs()
        ))),
    }
}

async fn search(config: &DsFreeConfig, query: &str) -> Result<String, ProviderError> {
    let _ = rustls::crypto::ring::default_provider().install_default();
    // Сервис стоит рядом: прокси сервера (`HTTPS_PROXY`) здесь лишний.
    // Перенаправления не выполняем: ключ не должен уйти на чужой адрес.
    let client = reqwest::Client::builder()
        .no_proxy()
        .connect_timeout(Duration::from_secs(5))
        .user_agent(concat!("qubite/", env!("CARGO_PKG_VERSION")))
        .redirect(reqwest::redirect::Policy::none())
        .build()
        .map_err(|error| ProviderError::Refused(format!("HTTP-клиент не создан: {error}")))?;
    let body = serde_json::json!({
        "query": query,
        "numResults": MAX_RESULTS,
    });
    let response = client
        .post(format!(
            "{}/{SEARCH_PATH}",
            config.base_url.trim_end_matches('/')
        ))
        .bearer_auth(config.api_key.expose())
        .json(&body)
        .send()
        .await
        .map_err(broken)?;
    let status = response.status().as_u16();
    let bytes = read_limited(response, MAX_SEARCH_BODY_BYTES).await?;
    let text = String::from_utf8_lossy(&bytes).into_owned();
    if (300..=399).contains(&status) {
        return Err(ProviderError::Refused(
            "ds-free перенаправил запрос поиска".into(),
        ));
    }
    if !(200..=299).contains(&status) {
        return Err(refused(status, &text));
    }
    let reply: SearchReply = serde_json::from_str(&text)
        .map_err(|error| ProviderError::NotSent(format!("ответ не прочитан: {error}")))?;
    Ok(render(&reply.results))
}

/// Прочитать тело ответа с потолком: длинное не дочитываем.
async fn read_limited(
    mut response: reqwest::Response,
    limit: usize,
) -> Result<Vec<u8>, ProviderError> {
    if response
        .content_length()
        .is_some_and(|length| length > limit as u64)
    {
        return Err(ProviderError::Unknown(
            "ответ поиска слишком большой".into(),
        ));
    }
    let mut bytes = Vec::new();
    while let Some(chunk) = response.chunk().await.map_err(|error| {
        ProviderError::Unknown(format!("ответ не дочитан: {}", without_url(&error)))
    })? {
        let left = limit.saturating_sub(bytes.len());
        if chunk.len() > left {
            return Err(ProviderError::Unknown(
                "ответ поиска слишком большой".into(),
            ));
        }
        bytes.extend_from_slice(&chunk);
    }
    Ok(bytes)
}

/// Только http(s): `javascript:`, `file:` и прочие схемы в ответ не попадают.
fn http_url(raw: &str) -> Option<String> {
    let parsed = reqwest::Url::parse(raw.trim()).ok()?;
    if !matches!(parsed.scheme(), "http" | "https") || parsed.host_str().is_none() {
        return None;
    }
    Some(parsed.to_string())
}

/// Обрезать строку до `max` знаков; если длиннее — пометить многоточием.
fn clipped(text: &str, max: usize) -> String {
    let text = text.trim();
    let mut out: String = text.chars().take(max).collect();
    if text.chars().count() > max {
        out.push('…');
    }
    out
}

/// Выдержка: сначала highlights, если их нет — текст страницы.
fn excerpt(item: &SearchItem) -> String {
    let highlights: Vec<&str> = item
        .highlights
        .iter()
        .map(|part| part.trim())
        .filter(|part| !part.is_empty())
        .collect();
    if highlights.is_empty() {
        item.text.as_deref().unwrap_or("").trim().to_owned()
    } else {
        highlights.join(" … ")
    }
}

fn render(results: &[SearchItem]) -> String {
    let mut blocks: Vec<String> = Vec::new();
    for item in results {
        let Some(url) = item.url.as_deref().and_then(http_url) else {
            continue;
        };
        if blocks.len() == MAX_RESULTS {
            break;
        }
        let title = clipped(item.title.as_deref().unwrap_or(""), MAX_TITLE_CHARS);
        let title = if title.is_empty() { url.clone() } else { title };
        let excerpt = clipped(&excerpt(item), MAX_EXCERPT_CHARS);
        let mut block = format!("{}. {}\n   {}", blocks.len() + 1, title, url);
        if !excerpt.is_empty() {
            block.push_str(&format!("\n   {excerpt}"));
        }
        blocks.push(block);
    }
    if blocks.is_empty() {
        NO_RESULTS.into()
    } else {
        blocks.join("\n\n")
    }
}

// ---------------------------------------------------------------- генерация картинок

const IMAGE_PATH: &str = "images/generations";
const MAX_IMAGE_PROMPT_CHARS: usize = 1_000;
const IMAGE_TIMEOUT_CAP: Duration = Duration::from_secs(120);
const MAX_IMAGE_BODY_BYTES: usize = 16 * 1024 * 1024;

#[derive(Debug, Deserialize)]
struct ImageReply {
    data: Vec<ImageItem>,
}

#[derive(Debug, Deserialize)]
struct ImageItem {
    #[serde(default)]
    b64_json: Option<String>,
}

/// Сгенерировать картинку (JPEG) через бесплатный шлюз `ds-free` (`gigachat-image`).
pub async fn generate_image(config: &DsFreeConfig, prompt: &str) -> Result<Vec<u8>, ProviderError> {
    let prompt = prompt.trim();
    if prompt.is_empty() {
        return Err(ProviderError::Refused("пустое описание картинки".into()));
    }
    if prompt.chars().count() > MAX_IMAGE_PROMPT_CHARS {
        return Err(ProviderError::Refused(format!(
            "описание картинки длиннее {MAX_IMAGE_PROMPT_CHARS} знаков"
        )));
    }
    let wait = IMAGE_TIMEOUT_CAP;
    match tokio::time::timeout(wait, request_image(config, prompt)).await {
        Ok(reply) => reply,
        Err(_) => Err(ProviderError::Silent(format!(
            "ds-free рисует дольше {} с",
            wait.as_secs()
        ))),
    }
}

async fn request_image(config: &DsFreeConfig, prompt: &str) -> Result<Vec<u8>, ProviderError> {
    let _ = rustls::crypto::ring::default_provider().install_default();
    let client = reqwest::Client::builder()
        .no_proxy()
        .connect_timeout(Duration::from_secs(5))
        .user_agent(concat!("qubite/", env!("CARGO_PKG_VERSION")))
        .redirect(reqwest::redirect::Policy::none())
        .build()
        .map_err(|error| ProviderError::Refused(format!("HTTP-клиент не создан: {error}")))?;
    let body = serde_json::json!({
        "model": IMAGE_MODEL,
        "prompt": prompt,
        "n": 1,
        "response_format": "b64_json",
    });
    let response = client
        .post(format!(
            "{}/{IMAGE_PATH}",
            config.base_url.trim_end_matches('/')
        ))
        .bearer_auth(config.api_key.expose())
        .json(&body)
        .send()
        .await
        .map_err(broken)?;
    let status = response.status().as_u16();
    let bytes = read_limited(response, MAX_IMAGE_BODY_BYTES).await?;
    let text = String::from_utf8_lossy(&bytes).into_owned();
    if (300..=399).contains(&status) {
        return Err(ProviderError::Refused(
            "ds-free перенаправил запрос картинки".into(),
        ));
    }
    if !(200..=299).contains(&status) {
        return Err(refused(status, &text));
    }
    let reply: ImageReply = serde_json::from_str(&text)
        .map_err(|error| ProviderError::NotSent(format!("ответ не прочитан: {error}")))?;
    let b64 = reply
        .data
        .into_iter()
        .find_map(|item| item.b64_json)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| ProviderError::NotSent("ds-free не вернул картинку".into()))?;
    STANDARD
        .decode(b64.trim())
        .map_err(|error| ProviderError::NotSent(format!("картинка не декодируется: {error}")))
}

#[cfg(test)]
mod image_tests {
    use super::*;

    fn cfg() -> DsFreeConfig {
        DsFreeConfig {
            base_url: "http://127.0.0.1:4000/v1".into(),
            api_key: Secret::new("test-key".into()),
            patience: Duration::from_secs(10),
        }
    }

    #[tokio::test]
    async fn empty_image_prompt_rejected_before_network() {
        assert!(matches!(
            generate_image(&cfg(), "   ").await,
            Err(ProviderError::Refused(_))
        ));
    }

    #[tokio::test]
    async fn long_image_prompt_rejected_before_network() {
        let too_long = "а".repeat(MAX_IMAGE_PROMPT_CHARS + 1);
        assert!(matches!(
            generate_image(&cfg(), &too_long).await,
            Err(ProviderError::Refused(_))
        ));
    }
}
