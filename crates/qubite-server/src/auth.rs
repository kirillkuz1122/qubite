//! HTTP-часть входа: cookie сессии, CSRF, маршруты `/api/auth/*`.
//!
//! Как это работает в браузере:
//! 1. `POST /api/auth/login` ставит две cookie: `qubite_session` (`HttpOnly`,
//!    её не видит JavaScript) и `qubite_csrf` (её читает сайт).
//! 2. Каждый изменяющий запрос (POST, PUT, PATCH, DELETE) с сессией должен
//!    нести заголовок `X-CSRF-Token` со значением `qubite_csrf`. Чужой сайт
//!    прочитать эту cookie не может, поэтому подделать запрос не выйдет.
//! 3. Каждый запрос сверяется с базой: отозванная сессия перестаёт работать сразу.

use std::{net::SocketAddr, sync::Arc};

use axum::{
    Json,
    extract::{ConnectInfo, FromRequestParts, Path, Request, State},
    http::{HeaderMap, HeaderValue, Method, StatusCode, header, request::Parts},
    middleware::Next,
    response::{IntoResponse, Response},
};
use qubite_auth::{
    AuthConfig, ClientInfo, IssuedSession, LoginInput, Passwords, ResolvedSession, RevokeReason,
    SessionView, sessions,
};
use serde::{Deserialize, Serialize};
use time::OffsetDateTime;
use utoipa::ToSchema;
use uuid::Uuid;

use crate::AppState;

pub const SESSION_COOKIE: &str = "qubite_session";
pub const CSRF_COOKIE: &str = "qubite_csrf";
pub const CSRF_HEADER: &str = "x-csrf-token";
/// «От чьего имени сделан запрос»: ID аккаунта, который клиент считает своим
/// (SYNC-008, D-894). Не совпал с сессией — запрос отклоняется целиком.
pub const ACCOUNT_HEADER: &str = "x-qubite-account";

/// Настройки входа на уровне HTTP.
#[derive(Clone)]
pub struct AuthSettings {
    pub config: AuthConfig,
    pub passwords: Passwords,
    /// `Domain` для cookie (например `.qubiteapp.ru`), чтобы вход был общим
    /// для всех поддоменов. Пусто — только текущий адрес.
    pub cookie_domain: Option<String>,
    /// Флаг `Secure`: cookie только по HTTPS (браузеры разрешают и `localhost`).
    pub cookie_secure: bool,
    /// Сервер за прокси (Caddy): адрес клиента — из `X-Forwarded-For`.
    pub trust_proxy: bool,
    /// Почта для писем с кодами (по умолчанию mock — письма никуда не уходят).
    pub mailer: qubite_mail::Mailer,
    /// Проверка CAPTCHA (ключи Turnstile и SmartCaptcha).
    pub captcha: qubite_captcha::Captcha,
    /// Аварийные env-переключатели — сильнее тумблеров owner (ACC-002).
    pub overrides: qubite_auth::platform::Overrides,
}

impl Default for AuthSettings {
    fn default() -> Self {
        Self {
            config: AuthConfig::default(),
            passwords: Passwords::default(),
            cookie_domain: None,
            cookie_secure: true,
            trust_proxy: false,
            mailer: qubite_mail::Mailer::mock().0,
            captcha: qubite_captcha::Captcha::new(qubite_captcha::CaptchaConfig::default()),
            overrides: qubite_auth::platform::Overrides::default(),
        }
    }
}

// ---------------------------------------------------------------- ошибки

/// Ответ с ошибкой: машиночитаемый код и понятный человеку текст.
#[derive(Debug, Serialize, ToSchema)]
pub struct ApiErrorBody {
    /// Код ошибки, например `invalid_credentials`.
    error: String,
    /// Текст для человека.
    message: String,
}

#[derive(Debug)]
pub struct ApiError {
    pub(crate) status: StatusCode,
    pub(crate) code: &'static str,
    pub(crate) message: String,
    retry_after: Option<u64>,
}

impl ApiError {
    pub(crate) fn new(status: StatusCode, code: &'static str, message: impl Into<String>) -> Self {
        Self {
            status,
            code,
            message: message.into(),
            retry_after: None,
        }
    }

    fn unauthenticated() -> Self {
        Self::new(
            StatusCode::UNAUTHORIZED,
            "unauthenticated",
            "Нужно войти в аккаунт",
        )
    }

    pub(crate) fn internal() -> Self {
        Self::new(
            StatusCode::INTERNAL_SERVER_ERROR,
            "internal",
            "Внутренняя ошибка сервера",
        )
    }

    /// То же телом ответа: когда ответ уже начат потоком и статус не сменить.
    pub(crate) fn body(self) -> ApiErrorBody {
        ApiErrorBody {
            error: self.code.into(),
            message: self.message,
        }
    }
}

impl IntoResponse for ApiError {
    fn into_response(self) -> Response {
        let mut response = (
            self.status,
            Json(ApiErrorBody {
                error: self.code.into(),
                message: self.message,
            }),
        )
            .into_response();
        if let Some(seconds) = self.retry_after {
            response
                .headers_mut()
                .insert(header::RETRY_AFTER, HeaderValue::from(seconds));
        }
        response
    }
}

impl From<qubite_policy::Error> for ApiError {
    fn from(error: qubite_policy::Error) -> Self {
        use qubite_policy::Error as E;
        match error {
            E::Denied(reason) => Self::new(
                StatusCode::from_u16(reason.http_status()).unwrap_or(StatusCode::FORBIDDEN),
                reason.code(),
                reason.message(),
            ),
            E::Invalid(message) => Self::new(StatusCode::BAD_REQUEST, "invalid", message),
            other => {
                tracing::error!(error = %other, "ошибка проверки прав");
                Self::internal()
            }
        }
    }
}

impl From<qubite_auth::Error> for ApiError {
    fn from(error: qubite_auth::Error) -> Self {
        use qubite_auth::Error as E;
        match error {
            E::InvalidCredentials => Self::new(
                StatusCode::UNAUTHORIZED,
                "invalid_credentials",
                "Неверная почта или пароль",
            ),
            E::TooManyAttempts { retry_after_secs } => Self {
                retry_after: Some(retry_after_secs),
                ..Self::new(
                    StatusCode::TOO_MANY_REQUESTS,
                    "too_many_attempts",
                    format!(
                        "Слишком много попыток входа. Повторите через {} мин.",
                        retry_after_secs.div_ceil(60)
                    ),
                )
            },
            E::AccountBlocked => Self::new(
                StatusCode::FORBIDDEN,
                "account_blocked",
                "Аккаунт заблокирован",
            ),
            E::EmailNotVerified => Self::new(
                StatusCode::FORBIDDEN,
                "email_not_verified",
                "Сначала подтвердите почту",
            ),
            E::Invalid(message) => Self::new(StatusCode::BAD_REQUEST, "invalid", message),
            E::LoginDisabled => Self::new(
                StatusCode::FORBIDDEN,
                "login_disabled",
                "Вход временно закрыт. Попробуйте позже",
            ),
            E::LoginMethodDisabled => Self::new(
                StatusCode::FORBIDDEN,
                "login_method_disabled",
                "Этот способ входа сейчас выключен",
            ),
            E::Maintenance(message) => crate::platform::maintenance_error(&message),
            E::EmailDisabled => Self::new(
                StatusCode::SERVICE_UNAVAILABLE,
                "email_disabled",
                "Почта сейчас не работает, поэтому регистрация недоступна. Попробуйте позже",
            ),
            E::Conflict(message) => Self::new(StatusCode::CONFLICT, "conflict", message),
            E::RegistrationClosed => Self::new(
                StatusCode::FORBIDDEN,
                "registration_closed",
                "Регистрация сейчас закрыта",
            ),
            E::InviteRequired => Self::new(
                StatusCode::BAD_REQUEST,
                "invite_required",
                "Регистрация только по приглашению",
            ),
            E::ConsentRequired => Self::new(
                StatusCode::BAD_REQUEST,
                "consent_required",
                "Чтобы создать аккаунт, примите условия и согласие на обработку данных",
            ),
            E::InvalidInvite => Self::new(
                StatusCode::BAD_REQUEST,
                "invalid_invite",
                "Приглашение не подходит: неверный код, истёк срок, уже использовано или отозвано",
            ),
            E::InvalidCode => Self::new(
                StatusCode::BAD_REQUEST,
                "invalid_code",
                "Код неверный или устарел. Запросите новое письмо",
            ),
            E::EmailTaken => Self::new(
                StatusCode::CONFLICT,
                "email_taken",
                "Аккаунт с такой почтой уже есть",
            ),
            E::NotFound => Self::new(StatusCode::NOT_FOUND, "not_found", "Не найдено"),
            E::InvalidClient => Self::new(
                StatusCode::UNAUTHORIZED,
                "invalid_client",
                "Неизвестное приложение или адрес возврата",
            ),
            E::InvalidGrant => Self::new(
                StatusCode::BAD_REQUEST,
                "invalid_grant",
                "Код или токен недействителен. Войдите заново",
            ),
            other => {
                tracing::error!(error = %other, "ошибка входа");
                Self::internal()
            }
        }
    }
}

// ---------------------------------------------------------------- cookie

pub(crate) fn cookie_value<'a>(headers: &'a HeaderMap, name: &str) -> Option<&'a str> {
    headers
        .get_all(header::COOKIE)
        .iter()
        .filter_map(|value| value.to_str().ok())
        .flat_map(|value| value.split(';'))
        .filter_map(|pair| pair.trim().split_once('='))
        .find(|(key, _)| *key == name)
        .map(|(_, value)| value)
        .filter(|value| !value.is_empty())
}

pub(crate) fn set_cookie(
    settings: &AuthSettings,
    name: &str,
    value: &str,
    max_age: i64,
    http_only: bool,
) -> HeaderValue {
    let mut cookie = format!("{name}={value}; Path=/; Max-Age={max_age}; SameSite=Lax");
    if http_only {
        cookie.push_str("; HttpOnly");
    }
    if settings.cookie_secure {
        cookie.push_str("; Secure");
    }
    if let Some(domain) = &settings.cookie_domain {
        cookie.push_str("; Domain=");
        cookie.push_str(domain);
    }
    HeaderValue::from_str(&cookie).expect("токены и домен — допустимые символы cookie")
}

fn max_age(expires_at: OffsetDateTime) -> i64 {
    // Округляем: срок отсчитан базой чуть раньше, чем пишется ответ.
    #[allow(clippy::cast_possible_truncation)]
    let seconds = (expires_at - OffsetDateTime::now_utc())
        .as_seconds_f64()
        .round() as i64;
    seconds.max(0)
}

pub(crate) fn session_cookies(
    settings: &AuthSettings,
    token: &str,
    csrf: &str,
    expires_at: OffsetDateTime,
) -> [HeaderValue; 2] {
    let age = max_age(expires_at);
    [
        set_cookie(settings, SESSION_COOKIE, token, age, true),
        set_cookie(settings, CSRF_COOKIE, csrf, age, false),
    ]
}

pub(crate) fn clear_cookies(settings: &AuthSettings) -> [HeaderValue; 2] {
    [
        set_cookie(settings, SESSION_COOKIE, "", 0, true),
        set_cookie(settings, CSRF_COOKIE, "", 0, false),
    ]
}

pub(crate) fn with_cookies(mut response: Response, cookies: [HeaderValue; 2]) -> Response {
    let headers = response.headers_mut();
    for cookie in cookies {
        headers.append(header::SET_COOKIE, cookie);
    }
    headers.insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
    response
}

// ---------------------------------------------------------------- сессия запроса

/// Текущая сессия запроса. Обработчик с этим аргументом без входа отвечает 401.
#[derive(Clone)]
pub struct Authenticated(pub Arc<ResolvedSession>);

impl Authenticated {
    /// Субъект для Policy Gate: этот аккаунт через эту сессию.
    pub fn subject(&self) -> qubite_policy::Subject {
        qubite_policy::Subject::account(self.0.account_id, Some(self.0.id))
    }
}

/// База не ответила при проверке сессии.
#[derive(Clone)]
struct SessionLookupFailed;

impl<S: Send + Sync> FromRequestParts<S> for Authenticated {
    type Rejection = ApiError;

    async fn from_request_parts(parts: &mut Parts, _state: &S) -> Result<Self, Self::Rejection> {
        if let Some(session) = parts.extensions.get::<Authenticated>() {
            return Ok(session.clone());
        }
        if parts.extensions.get::<SessionLookupFailed>().is_some() {
            return Err(ApiError::new(
                StatusCode::SERVICE_UNAVAILABLE,
                "unavailable",
                "Сервер временно не может проверить вход",
            ));
        }
        Err(ApiError::unauthenticated())
    }
}

/// Клиент назвал аккаунт, и это не аккаунт сессии.
///
/// В браузере cookie общие на все вкладки: вкладка, открытая под одним
/// человеком, после входа другого в соседней вкладке шлёт запросы уже с его
/// cookie. Заголовок привязывает запрос к тому, кто его готовил.
fn account_mismatch(headers: &HeaderMap, session: &ResolvedSession) -> bool {
    headers.get(ACCOUNT_HEADER).is_some_and(|value| {
        value
            .to_str()
            .ok()
            .and_then(|value| Uuid::parse_str(value.trim()).ok())
            != Some(session.account_id)
    })
}

fn account_mismatch_response() -> Response {
    ApiError::new(
        StatusCode::CONFLICT,
        "account_mismatch",
        "В этом браузере уже вошёл другой аккаунт. Обновите страницу.",
    )
    .into_response()
}

/// Запросы, которые отправляют очередь устройства (она записана раньше, чем
/// уходит), из браузера обязаны назвать аккаунт: иначе очередь одного
/// человека ушла бы от имени другого. Приложениям с токеном это не нужно —
/// токен и так выдан одному аккаунту.
pub(crate) fn require_account_header(
    session: &Authenticated,
    headers: &HeaderMap,
) -> Result<(), ApiError> {
    if session.0.kind == "web" && !headers.contains_key(ACCOUNT_HEADER) {
        return Err(ApiError::new(
            StatusCode::BAD_REQUEST,
            "account_required",
            "Приложение устарело. Обновите страницу, чтобы продолжить синхронизацию.",
        ));
    }
    Ok(())
}

fn bearer(headers: &HeaderMap) -> Option<&str> {
    headers
        .get(header::AUTHORIZATION)?
        .to_str()
        .ok()?
        .strip_prefix("Bearer ")
        .map(str::trim)
        .filter(|token| !token.is_empty())
}

fn is_unsafe(method: &Method) -> bool {
    !matches!(*method, Method::GET | Method::HEAD | Method::OPTIONS)
}

/// Подходит ли адрес запроса к домену cookie (`.qubiteapp.ru` — сам домен и поддомены).
fn host_in_domain(host: &str, domain: &str) -> bool {
    let host = host.rsplit_once(':').map_or(host, |(name, port)| {
        if port.chars().all(|c| c.is_ascii_digit()) {
            name
        } else {
            host
        }
    });
    let domain = domain.trim_start_matches('.');
    host.eq_ignore_ascii_case(domain)
        || host
            .to_ascii_lowercase()
            .ends_with(&format!(".{}", domain.to_ascii_lowercase()))
}

/// D-288: `QUBITE_SESSION_COOKIE_DOMAIN` не подходит к адресу запроса (например,
/// `.qubiteapp.ru` из серверного `.env`, а сайт открыт на localhost) — браузер такую
/// cookie выбросил бы, и вход «не сохранялся» бы после обновления страницы. Тогда
/// домен у cookie не ставим: она остаётся у того адреса, с которого пришёл запрос.
pub async fn cookie_domain_layer(
    State(state): State<AppState>,
    request: Request,
    next: Next,
) -> Response {
    let Some(domain) = state.auth.cookie_domain.clone() else {
        return next.run(request).await;
    };
    let host = request
        .headers()
        .get(header::HOST)
        .and_then(|value| value.to_str().ok())
        .unwrap_or_default()
        .to_owned();
    let mut response = next.run(request).await;
    if host.is_empty() || host_in_domain(&host, &domain) {
        return response;
    }
    let suffix = format!("; Domain={domain}");
    let headers = response.headers_mut();
    let cookies: Vec<HeaderValue> = headers
        .get_all(header::SET_COOKIE)
        .iter()
        .cloned()
        .collect();
    if cookies.is_empty() {
        return response;
    }
    static WARNED: std::sync::Once = std::sync::Once::new();
    WARNED.call_once(|| {
        tracing::warn!(
            %domain, %host,
            "QUBITE_SESSION_COOKIE_DOMAIN не подходит к адресу сайта — cookie ставятся без домена \
             (для localhost эту настройку не задают)"
        );
    });
    headers.remove(header::SET_COOKIE);
    for cookie in cookies {
        let fixed = cookie.to_str().map(|c| c.replace(&suffix, "")).ok();
        match fixed.and_then(|c| HeaderValue::from_str(&c).ok()) {
            Some(value) => headers.append(header::SET_COOKIE, value),
            None => headers.append(header::SET_COOKIE, cookie),
        };
    }
    response
}

/// Слой перед всеми маршрутами: находит сессию по cookie, проверяет CSRF у
/// изменяющих запросов, продлевает срок cookie, стирает cookie мёртвой сессии.
pub async fn session_layer(
    State(state): State<AppState>,
    mut request: Request,
    next: Next,
) -> Response {
    let settings = &state.auth;
    // Приложения: `Authorization: Bearer <access>`. Cookie у них нет, поэтому
    // и CSRF не нужен; cookie в таком запросе не смотрим.
    if let Some(access) = bearer(request.headers()).map(str::to_owned) {
        match sessions::resolve_device(state.db.pool(), &settings.config, &access).await {
            Ok(Some(session)) => {
                if account_mismatch(request.headers(), &session) {
                    return account_mismatch_response();
                }
                request
                    .extensions_mut()
                    .insert(Authenticated(Arc::new(session)));
            }
            Ok(None) => {}
            Err(error) => {
                tracing::warn!(%error, "проверка токена устройства: база недоступна");
                request.extensions_mut().insert(SessionLookupFailed);
            }
        }
        return next.run(request).await;
    }
    let Some(token) = cookie_value(request.headers(), SESSION_COOKIE).map(str::to_owned) else {
        return next.run(request).await;
    };

    let mut refresh = None;
    match sessions::resolve(state.db.pool(), &settings.config, &token).await {
        Ok(Some(session)) => {
            let csrf_cookie = cookie_value(request.headers(), CSRF_COOKIE).map(str::to_owned);
            // Вход по паролю и обмен кода приложения CSRF не требуют: они не
            // пользуются cookie, а запрос с чужого сайта не может отправить
            // JSON без CORS.
            let exempt = matches!(
                request.uri().path(),
                "/api/auth/login"
                    | "/api/auth/device/token"
                    | "/api/auth/oauth/telegram/login"
                    | "/api/maintenance/pass"
            );
            if is_unsafe(request.method()) && !exempt {
                let header_ok = request
                    .headers()
                    .get(CSRF_HEADER)
                    .and_then(|value| value.to_str().ok())
                    .is_some_and(|value| session.csrf_matches(value));
                if !header_ok {
                    return ApiError::new(
                        StatusCode::FORBIDDEN,
                        "csrf_failed",
                        "Запрос отклонён: нет или неверный CSRF-токен. Обновите страницу.",
                    )
                    .into_response();
                }
            }
            if account_mismatch(request.headers(), &session) {
                return account_mismatch_response();
            }
            if session.extended
                && let Some(csrf) = csrf_cookie.filter(|csrf| session.csrf_matches(csrf))
            {
                refresh = Some(session_cookies(settings, &token, &csrf, session.expires_at));
            }
            request
                .extensions_mut()
                .insert(Authenticated(Arc::new(session)));
        }
        Ok(None) => {
            let response = next.run(request).await;
            return if response.headers().contains_key(header::SET_COOKIE) {
                response
            } else {
                with_cookies(response, clear_cookies(settings))
            };
        }
        Err(error) => {
            tracing::warn!(%error, "проверка сессии: база недоступна");
            request.extensions_mut().insert(SessionLookupFailed);
        }
    }

    let response = next.run(request).await;
    match refresh {
        // Обработчик сам поставил cookie (выход, новый вход) — не мешаем.
        Some(cookies) if !response.headers().contains_key(header::SET_COOKIE) => {
            with_cookies(response, cookies)
        }
        _ => response,
    }
}

pub(crate) fn client_info(
    settings: &AuthSettings,
    headers: &HeaderMap,
    peer: Option<SocketAddr>,
) -> ClientInfo {
    let forwarded = settings
        .trust_proxy
        .then(|| headers.get("x-forwarded-for")?.to_str().ok())
        .flatten()
        // Последний адрес в цепочке добавил наш прокси — ему и верим.
        .and_then(|value| value.rsplit(',').next())
        .map(|ip| ip.trim().to_owned())
        .filter(|ip| !ip.is_empty());
    ClientInfo {
        ip: forwarded
            .or_else(|| peer.map(|peer| peer.ip().to_string()))
            .unwrap_or_default(),
        user_agent: headers
            .get(header::USER_AGENT)
            .and_then(|value| value.to_str().ok())
            .unwrap_or_default()
            .to_owned(),
    }
}

// ---------------------------------------------------------------- маршруты

#[derive(Debug, Deserialize, ToSchema)]
pub struct LoginRequest {
    /// Почта аккаунта; регистр не важен.
    email: String,
    /// Пароль. Не логируется и не сохраняется.
    password: String,
    /// Токен виджета CAPTCHA — нужен после нескольких неудачных попыток
    /// (ответ `captcha_required`); виджет — в `GET /api/platform/status`.
    captcha_token: Option<String>,
}

/// Кто вошёл.
#[derive(Debug, Serialize, ToSchema)]
pub struct Me {
    id: Uuid,
    email: String,
    display_name: String,
    /// Owner платформы (видит Owner Console).
    is_owner: bool,
    /// ID текущей сессии.
    session_id: Uuid,
    /// Когда сессия истечёт, если ей не пользоваться.
    #[serde(with = "time::serde::rfc3339")]
    #[schema(value_type = String, format = DateTime)]
    session_expires_at: OffsetDateTime,
}

#[derive(Debug, Serialize, ToSchema)]
pub struct LoginResponse {
    account: Me,
    /// CSRF-токен; то же значение лежит в cookie `qubite_csrf`.
    csrf_token: String,
}

impl LoginResponse {
    pub(crate) fn new(account: Me, csrf_token: String) -> Self {
        Self {
            account,
            csrf_token,
        }
    }
}

/// Сессия в списке «Мои сессии».
#[derive(Debug, Serialize, ToSchema)]
pub struct SessionItem {
    id: Uuid,
    /// `web` или `device`.
    kind: String,
    /// Имя устройства (для приложений).
    device_name: String,
    user_agent: String,
    ip: String,
    #[serde(with = "time::serde::rfc3339")]
    #[schema(value_type = String, format = DateTime)]
    created_at: OffsetDateTime,
    #[serde(with = "time::serde::rfc3339")]
    #[schema(value_type = String, format = DateTime)]
    last_seen_at: OffsetDateTime,
    #[serde(with = "time::serde::rfc3339")]
    #[schema(value_type = String, format = DateTime)]
    expires_at: OffsetDateTime,
    /// Это сессия, с которой сделан запрос.
    current: bool,
}

#[derive(Debug, Serialize, ToSchema)]
pub struct RevokedCount {
    /// Сколько сессий закрыто.
    pub(crate) revoked: u64,
}

pub(crate) fn me(session: &ResolvedSession) -> Me {
    Me {
        id: session.account_id,
        email: session.email.clone(),
        display_name: session.display_name.clone(),
        is_owner: session.is_owner,
        session_id: session.id,
        session_expires_at: session.expires_at,
    }
}

/// Войти по почте и паролю.
#[utoipa::path(post, path = "/api/auth/login", tag = "auth", request_body = LoginRequest,
    responses(
        (status = 200, description = "Вход выполнен; ставятся cookie `qubite_session` и `qubite_csrf`", body = LoginResponse),
        (status = 400, description = "`captcha_failed`: CAPTCHA не пройдена", body = ApiErrorBody),
        (status = 401, description = "Неверная почта или пароль; `captcha_required` — после нескольких неудач нужна CAPTCHA", body = ApiErrorBody),
        (status = 403, description = "Аккаунт заблокирован или почта не подтверждена", body = ApiErrorBody),
        (status = 429, description = "Слишком много попыток; заголовок `Retry-After` — через сколько секунд", body = ApiErrorBody),
        (status = 503, description = "`captcha_unavailable`: сервис CAPTCHA не отвечает", body = ApiErrorBody)
    ))]
pub async fn login(
    State(state): State<AppState>,
    peer: Option<axum::extract::Extension<ConnectInfo<SocketAddr>>>,
    headers: HeaderMap,
    Json(body): Json<LoginRequest>,
) -> Result<Response, ApiError> {
    // Login CSRF (SEC-002): вход, начатый с чужого сайта, не принимаем.
    if !login_origin_ok(&headers) {
        return Err(ApiError::new(
            StatusCode::FORBIDDEN,
            "origin_mismatch",
            "Запрос отклонён: вход можно начать только со страницы Qubite.",
        ));
    }
    let settings = &state.auth;
    let client = client_info(settings, &headers, peer.map(|peer| peer.0.0));
    let platform = crate::platform::effective(&state).await?;
    let captcha_passed = login_captcha(
        &state,
        &platform,
        &body.email,
        &client.ip,
        body.captcha_token.as_deref(),
    )
    .await?;
    let issued: IssuedSession = qubite_auth::login(
        state.db.pool(),
        &settings.passwords,
        &settings.config,
        LoginInput {
            email: body.email,
            password: body.password,
            client,
            platform,
            captcha_passed,
        },
    )
    .await?;
    let session = sessions::resolve(state.db.pool(), &settings.config, &issued.token)
        .await?
        .ok_or_else(ApiError::internal)?;
    let cookies = session_cookies(
        settings,
        &issued.token,
        &issued.csrf_token,
        issued.expires_at,
    );
    let response = Json(LoginResponse {
        account: me(&session),
        csrf_token: issued.csrf_token,
    })
    .into_response();
    Ok(with_cookies(response, cookies))
}

/// `Origin` у входа: если браузер его прислал, он должен совпасть с `Host`.
/// Без `Origin` (curl, нативные клиенты) вход разрешён — это не браузерная
/// подделка с чужого сайта.
fn login_origin_ok(headers: &HeaderMap) -> bool {
    !headers.contains_key(header::ORIGIN) || crate::sync::same_origin(headers)
}

/// CAPTCHA на входе (D-189): после нескольких неудач по почте или с IP вход
/// без пройденной CAPTCHA не проверяется. Действует, только если CAPTCHA
/// включена (тумблер, env) и у провайдера есть ключи. `true` — пройдена.
async fn login_captcha(
    state: &AppState,
    platform: &qubite_auth::platform::Effective,
    email: &str,
    ip: &str,
    token: Option<&str>,
) -> Result<bool, ApiError> {
    let Some(provider) = crate::registration::captcha_provider(platform)
        .filter(|provider| state.auth.captcha.site_key(*provider).is_some())
    else {
        return Ok(false);
    };
    let token = token.map(str::trim).unwrap_or_default();
    if token.is_empty() {
        let needed =
            qubite_auth::login::needs_captcha(state.db.pool(), &state.auth.config, email, ip)
                .await?;
        return if needed {
            Err(ApiError::new(
                StatusCode::UNAUTHORIZED,
                "captcha_required",
                "Много неудачных попыток — подтвердите, что вы не робот",
            ))
        } else {
            Ok(false)
        };
    }
    match state.auth.captcha.verify(provider, token, ip).await {
        Ok(true) => Ok(true),
        Ok(false) => Err(ApiError::new(
            StatusCode::BAD_REQUEST,
            "captcha_failed",
            "Не получилось проверить, что вы не робот. Попробуйте ещё раз",
        )),
        Err(error) => {
            tracing::warn!(%error, "CAPTCHA на входе недоступна");
            Err(ApiError::new(
                StatusCode::SERVICE_UNAVAILABLE,
                "captcha_unavailable",
                "Проверка «не робот» сейчас не работает. Попробуйте позже",
            ))
        }
    }
}

/// Выйти: закрыть текущую сессию.
#[utoipa::path(post, path = "/api/auth/logout", tag = "auth",
    responses(
        (status = 204, description = "Сессия закрыта, cookie стёрты"),
        (status = 401, description = "Не выполнен вход", body = ApiErrorBody),
        (status = 403, description = "Нет или неверный CSRF-токен", body = ApiErrorBody)
    ))]
pub async fn logout(
    State(state): State<AppState>,
    Authenticated(session): Authenticated,
) -> Result<Response, ApiError> {
    sessions::revoke(
        state.db.pool(),
        session.account_id,
        session.id,
        RevokeReason::Logout,
    )
    .await?;
    Ok(with_cookies(
        StatusCode::NO_CONTENT.into_response(),
        clear_cookies(&state.auth),
    ))
}

/// Кто вошёл.
#[utoipa::path(get, path = "/api/auth/me", tag = "auth",
    responses(
        (status = 200, description = "Текущий аккаунт и сессия", body = Me),
        (status = 401, description = "Не выполнен вход", body = ApiErrorBody)
    ))]
pub async fn whoami(Authenticated(session): Authenticated) -> Json<Me> {
    Json(me(&session))
}

/// Мои открытые сессии, свежие сверху.
#[utoipa::path(get, path = "/api/auth/sessions", tag = "auth",
    responses(
        (status = 200, description = "Открытые сессии аккаунта", body = Vec<SessionItem>),
        (status = 401, description = "Не выполнен вход", body = ApiErrorBody)
    ))]
pub async fn list_sessions(
    State(state): State<AppState>,
    Authenticated(session): Authenticated,
) -> Result<Json<Vec<SessionItem>>, ApiError> {
    let items = sessions::list(state.db.pool(), session.account_id)
        .await?
        .into_iter()
        .map(|view: SessionView| SessionItem {
            current: view.id == session.id,
            id: view.id,
            kind: view.kind,
            device_name: view.device_name,
            user_agent: view.user_agent,
            ip: view.ip,
            created_at: view.created_at,
            last_seen_at: view.last_seen_at,
            expires_at: view.expires_at,
        })
        .collect();
    Ok(Json(items))
}

/// Закрыть одну свою сессию (например, на потерянном устройстве).
#[utoipa::path(delete, path = "/api/auth/sessions/{id}", tag = "auth",
    params(
        ("id" = Uuid, Path, description = "ID сессии")
    ),
    responses(
        (status = 204, description = "Сессия закрыта"),
        (status = 401, description = "Не выполнен вход", body = ApiErrorBody),
        (status = 403, description = "Нет или неверный CSRF-токен", body = ApiErrorBody),
        (status = 404, description = "Нет такой открытой сессии у этого аккаунта", body = ApiErrorBody)
    ))]
pub async fn revoke_session(
    State(state): State<AppState>,
    Authenticated(session): Authenticated,
    Path(id): Path<Uuid>,
) -> Result<Response, ApiError> {
    let revoked = sessions::revoke(
        state.db.pool(),
        session.account_id,
        id,
        RevokeReason::Revoked,
    )
    .await?;
    if !revoked {
        return Err(qubite_auth::Error::NotFound.into());
    }
    let response = StatusCode::NO_CONTENT.into_response();
    Ok(if id == session.id {
        with_cookies(response, clear_cookies(&state.auth))
    } else {
        response
    })
}

/// «Выйти везде»: закрыть все сессии аккаунта, включая текущую.
#[utoipa::path(post, path = "/api/auth/logout-everywhere", tag = "auth",
    responses(
        (status = 200, description = "Все сессии закрыты, cookie стёрты", body = RevokedCount),
        (status = 401, description = "Не выполнен вход", body = ApiErrorBody),
        (status = 403, description = "Нет или неверный CSRF-токен", body = ApiErrorBody)
    ))]
pub async fn logout_everywhere(
    State(state): State<AppState>,
    Authenticated(session): Authenticated,
) -> Result<Response, ApiError> {
    let revoked = sessions::revoke_all(state.db.pool(), session.account_id).await?;
    Ok(with_cookies(
        Json(RevokedCount { revoked }).into_response(),
        clear_cookies(&state.auth),
    ))
}

// ---------------------------------------------------------------- вход приложений

#[derive(Debug, Deserialize, ToSchema)]
pub struct DeviceAuthorizeRequest {
    /// `qubite-desktop` или `qubite-android`.
    client_id: String,
    /// `qubite://auth/callback` (desktop — ещё `http://127.0.0.1:<порт>/callback`).
    redirect_uri: String,
    /// `BASE64URL(SHA256(code_verifier))`, 43 символа.
    code_challenge: String,
    /// Только `S256`.
    code_challenge_method: String,
    /// Случайная строка приложения; вернётся в адресе без изменений.
    state: String,
    /// Как назвать устройство в списке сессий.
    #[serde(default)]
    device_name: String,
}

#[derive(Debug, Serialize, ToSchema)]
pub struct DeviceAuthorizeResponse {
    /// Куда отправить браузер: адрес приложения с `code` и `state`.
    redirect_to: String,
}

/// Тело запроса токенов. `grant_type`: `authorization_code` (нужны `code`,
/// `code_verifier`, `redirect_uri`) или `refresh_token` (нужен `refresh_token`).
#[derive(Debug, Deserialize, ToSchema)]
pub struct DeviceTokenRequest {
    grant_type: String,
    client_id: String,
    code: Option<String>,
    code_verifier: Option<String>,
    redirect_uri: Option<String>,
    refresh_token: Option<String>,
}

#[derive(Debug, Serialize, ToSchema)]
pub struct DeviceTokenResponse {
    /// Всегда `Bearer`.
    token_type: &'static str,
    /// Для заголовка `Authorization: Bearer …`; живёт `expires_in` секунд.
    access_token: String,
    expires_in: u64,
    /// Одноразовый: при обновлении выдаётся новый. Хранить в защищённом хранилище ОС.
    refresh_token: String,
    /// ID сессии устройства (видна в списке сессий).
    session_id: Uuid,
}

/// Разрешить приложению вход (из браузера, где человек уже вошёл). Возвращает
/// адрес возврата в приложение с одноразовым кодом на 5 минут.
#[utoipa::path(post, path = "/api/auth/device/authorize", tag = "auth", request_body = DeviceAuthorizeRequest,
    responses(
        (status = 200, description = "Вход разрешён", body = DeviceAuthorizeResponse),
        (status = 400, description = "Неверный запрос (например, не S256)", body = ApiErrorBody),
        (status = 401, description = "Не выполнен вход в браузере или неизвестное приложение", body = ApiErrorBody),
        (status = 403, description = "Нет или неверный CSRF-токен", body = ApiErrorBody)
    ))]
pub async fn device_authorize(
    State(state): State<AppState>,
    Authenticated(session): Authenticated,
    Json(body): Json<DeviceAuthorizeRequest>,
) -> Result<Response, ApiError> {
    if body.state.is_empty()
        || body.state.len() > 200
        || !body
            .state
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, '-' | '.' | '_' | '~'))
    {
        return Err(ApiError::new(
            StatusCode::BAD_REQUEST,
            "invalid",
            "state: от 1 до 200 символов A-Z a-z 0-9 - . _ ~",
        ));
    }
    // Вход приложения — тоже новый вход: тумблер «вход выключен» (ACC-002).
    if !crate::platform::effective(&state)
        .await?
        .login_allowed(session.is_owner)
    {
        return Err(qubite_auth::Error::LoginDisabled.into());
    }
    let redirect_uri = body.redirect_uri.clone();
    let code = qubite_auth::devices::authorize(
        state.db.pool(),
        &session,
        qubite_auth::devices::AuthorizeInput {
            client_id: body.client_id,
            redirect_uri: body.redirect_uri,
            code_challenge: body.code_challenge,
            code_challenge_method: body.code_challenge_method,
            device_name: body.device_name,
        },
    )
    .await?;
    let response = Json(DeviceAuthorizeResponse {
        redirect_to: format!("{redirect_uri}?code={code}&state={}", body.state),
    })
    .into_response();
    Ok(no_store(response))
}

/// Получить или обновить токены устройства (OAuth 2.0, PKCE).
#[utoipa::path(post, path = "/api/auth/device/token", tag = "auth", request_body = DeviceTokenRequest,
    responses(
        (status = 200, description = "Токены устройства", body = DeviceTokenResponse),
        (status = 400, description = "`invalid_grant` — код или refresh-токен недействителен", body = ApiErrorBody),
        (status = 401, description = "`invalid_client` — неизвестное приложение", body = ApiErrorBody)
    ))]
pub async fn device_token(
    State(state): State<AppState>,
    peer: Option<axum::extract::Extension<ConnectInfo<SocketAddr>>>,
    headers: HeaderMap,
    Json(body): Json<DeviceTokenRequest>,
) -> Response {
    // Ответ с токенами и ошибки — без кэша (RFC 6749 §5.1).
    no_store(
        device_token_inner(state, peer, headers, body)
            .await
            .unwrap_or_else(IntoResponse::into_response),
    )
}

async fn device_token_inner(
    state: AppState,
    peer: Option<axum::extract::Extension<ConnectInfo<SocketAddr>>>,
    headers: HeaderMap,
    body: DeviceTokenRequest,
) -> Result<Response, ApiError> {
    let settings = &state.auth;
    let missing = |field: &str| {
        ApiError::new(
            StatusCode::BAD_REQUEST,
            "invalid",
            format!("нет поля {field}"),
        )
    };
    let tokens = match body.grant_type.as_str() {
        "authorization_code" => {
            let client = client_info(settings, &headers, peer.map(|peer| peer.0.0));
            qubite_auth::devices::exchange_code(
                state.db.pool(),
                &settings.config,
                &body.client_id,
                body.redirect_uri
                    .as_deref()
                    .ok_or_else(|| missing("redirect_uri"))?,
                body.code.as_deref().ok_or_else(|| missing("code"))?,
                body.code_verifier
                    .as_deref()
                    .ok_or_else(|| missing("code_verifier"))?,
                &client,
            )
            .await?
        }
        "refresh_token" => {
            qubite_auth::devices::refresh(
                state.db.pool(),
                &settings.config,
                &body.client_id,
                body.refresh_token
                    .as_deref()
                    .ok_or_else(|| missing("refresh_token"))?,
            )
            .await?
        }
        _ => {
            return Err(ApiError::new(
                StatusCode::BAD_REQUEST,
                "unsupported_grant_type",
                "grant_type: authorization_code или refresh_token",
            ));
        }
    };
    let response = Json(DeviceTokenResponse {
        token_type: "Bearer",
        access_token: tokens.access_token,
        expires_in: tokens.access_expires_in.as_secs(),
        refresh_token: tokens.refresh_token,
        session_id: tokens.session_id,
    })
    .into_response();
    Ok(response)
}

fn no_store(mut response: Response) -> Response {
    response
        .headers_mut()
        .insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
    response
}

#[cfg(test)]
mod cookie_domain_tests {
    use super::host_in_domain;

    #[test]
    fn host_matches_domain_and_subdomains_only() {
        assert!(host_in_domain("qubiteapp.ru", ".qubiteapp.ru"));
        assert!(host_in_domain("auth.qubiteapp.ru:443", ".qubiteapp.ru"));
        assert!(host_in_domain("Auth.QubiteApp.ru", "qubiteapp.ru"));
        assert!(!host_in_domain("localhost:5173", ".qubiteapp.ru"));
        assert!(!host_in_domain("127.0.0.1:8080", ".qubiteapp.ru"));
        assert!(!host_in_domain("evilqubiteapp.ru", ".qubiteapp.ru"));
    }
}
