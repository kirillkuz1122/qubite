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
