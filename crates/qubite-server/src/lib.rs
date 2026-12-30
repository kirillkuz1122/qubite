//! HTTP-слой сервера Qubite.
//!
//! `router` собирает все маршруты; его же используют интеграционные тесты,
//! поэтому тесты проверяют настоящий сервер, а не копию.

pub mod agent;
pub mod agent_memory;
pub mod agent_pace;
pub mod agent_skills;
pub mod agent_triage;
pub mod ai;
pub mod ai_console;
pub mod auth;
pub mod calendar;
pub mod changes;
mod command;
pub mod console;
pub mod deploy;
pub mod docs;
pub mod drive;
pub mod email;
pub mod english;
pub mod english_lessons;
pub mod english_verbs;
pub mod harness;
pub mod home;
pub mod inbox;
pub mod ink;
pub mod maintenance;
pub mod mindmap;
pub mod modules;
pub mod notices;
pub mod notifications;
pub mod oauth;
pub mod opportunities;
pub mod platform;
pub mod projects;
pub mod pult;
pub mod pult_recos;
pub mod pult_schedules;
pub mod registration;
pub mod routes;
pub mod shelf;
pub mod sync;
pub mod voice_key;

#[cfg(test)]
extern crate self as qubite_server;

use std::{sync::Arc, time::Duration};

use axum::{
    Json, Router,
    extract::{DefaultBodyLimit, State},
    http::StatusCode,
    middleware,
    response::IntoResponse,
    routing::{delete, get, patch, post},
};
use qubite_db::Database;
use serde::Serialize;
use tokio::sync::Semaphore;
use tower_http::trace::TraceLayer;
use utoipa::{OpenApi, ToSchema};

/// Общее состояние, доступное всем обработчикам.
#[derive(Clone)]
pub struct AppState {
    pub db: Database,
    pub auth: Arc<auth::AuthSettings>,
    /// Какие типы объектов синхронизируются (и их поля).
    pub sync: qubite_sync_server::Registry,
    /// «Есть новое» для WebSocket.
    pub changes: Arc<changes::ChangeHub>,
    /// AI-шлюз — единственная дверь к платным моделям (AI_COST_GUARD).
    pub ai: Arc<qubite_ai::Gateway>,
    /// Заглушка личного STT существует только в тестовой сборке.
    #[cfg(test)]
    pub(crate) own_key_voice: Option<Arc<dyn qubite_ai::VoiceProvider>>,
    /// Вход через Яндекс, VK, Google, Telegram.
    pub oauth: Arc<qubite_oauth::OAuth>,
    /// Каналы напоминаний: push (ключ VAPID) и Telegram (токен бота).
    pub notify: qubite_notify::deliver::Channels,
    /// Погода, курсы и новости для Главной (источники без ключей, кэш).
    pub home: Arc<qubite_home::Sources>,
    /// Общий провайдер маршрутов; в тестах выключен до явного подключения заглушки.
    pub route: Arc<dyn qubite_route::RouteProvider>,
    /// «Английский»: голос репетитора.
    pub english: Arc<qubite_english::Settings>,
    /// Файлы по хешу содержимого (файлы проектов, PROJ-001).
    pub blobs: qubite_objects::BlobStore,
    /// Общие для всех проектов слоты потоковой загрузки (SEC-002a).
    pub project_uploads: Arc<Semaphore>,
    /// «Диск» (DRIVE-001): хранилище файлов, предел места, слоты загрузки.
    pub drive: Arc<drive::Drive>,
    /// AI кнопками (AI-003): ключ шифрования, ChatGPT, ключ OpenRouter.
    pub ai_panel: Arc<ai_console::AiPanel>,
    /// «Работа агентов» (HAR-002): GitHub Issues токеном сервера.
    pub work: Arc<harness::Work>,
    /// «Пульт» (HAR-002, AOS-5): кэш PR с CI.
    pub pult: Arc<pult::Pult>,
    /// Файл, где автодеплой пишет, какая версия стоит (OPS-007).
    pub deploy_file: Arc<std::path::PathBuf>,
}

impl AppState {
    /// Состояние с настройками входа по умолчанию.
    pub fn new(db: Database) -> Self {
        Self::with_auth(db, auth::AuthSettings::default())
    }

    /// Шлюз — без провайдеров: AI выключен, пока не подключён [`Self::with_ai`].
    pub fn with_auth(db: Database, auth: auth::AuthSettings) -> Self {
        let ai = qubite_ai::Gateway::new(db.pool().clone(), qubite_ai::AiConfig::default());
        Self {
            db,
            auth: Arc::new(auth),
            sync: sync::registry(),
            changes: Arc::new(changes::ChangeHub::default()),
            ai: Arc::new(ai),
            #[cfg(test)]
            own_key_voice: None,
            oauth: Arc::new(qubite_oauth::OAuth::new(
                qubite_oauth::OAuthSettings::default(),
            )),
            notify: qubite_notify::deliver::Channels::default(),
            home: Arc::new(qubite_home::Sources::default()),
            route: Arc::new(qubite_route::OsrmNominatim::disabled()),
            english: Arc::new(qubite_english::Settings::default()),
            // В тестах — временная папка; `qubite serve` задаёт `QUBITE_DATA_DIR`.
            blobs: qubite_objects::BlobStore::new(std::env::temp_dir().join("qubite-blobs")),
            project_uploads: Arc::new(Semaphore::new(4)),
            drive: Arc::new(drive::Drive::local(
                &std::env::temp_dir().join("qubite-drive"),
            )),
            ai_panel: Arc::new(ai_console::AiPanel::default()),
            work: Arc::new(harness::Work::default()),
            pult: Arc::new(pult::Pult::default()),
            deploy_file: Arc::new(deploy::default_path()),
        }
    }

    /// Другой файл выкладки (`QUBITE_DEPLOY_FILE` читается и без этого; нужно тестам).
    pub fn with_deploy_file(mut self, path: impl Into<std::path::PathBuf>) -> Self {
        self.deploy_file = Arc::new(path.into());
        self
    }

    /// Что знают экраны AI (AI-003): ключ шифрования, ChatGPT, адаптер OpenRouter.
    pub fn with_ai_panel(mut self, panel: ai_console::AiPanel) -> Self {
        self.ai_panel = Arc::new(panel);
        self
    }

    /// GitHub для «Работы агентов» (`QUBITE_GITHUB_TOKEN`; в тестах — подставной сервер).
    pub fn with_work(mut self, settings: harness::WorkSettings) -> Self {
        self.work = Arc::new(harness::Work::new(settings));
        self
    }

    /// Где лежат файлы (`<QUBITE_DATA_DIR>/blobs`, общая папка с ботом).
    pub fn with_blobs(mut self, blobs: qubite_objects::BlobStore) -> Self {
        self.blobs = blobs;
        self
    }

    /// Хранилище «Диска» (`QUBITE_DRIVE_STORAGE_URL`); в тестах — своя папка.
    pub fn with_drive(mut self, drive: drive::Drive) -> Self {
        self.drive = Arc::new(drive);
        self
    }

    /// Источники Главной (в тестах — поддельный сервер).
    pub fn with_home(mut self, sources: qubite_home::Sources) -> Self {
        self.home = Arc::new(sources);
        self
    }

    pub fn with_route(mut self, provider: impl qubite_route::RouteProvider + 'static) -> Self {
        self.route = Arc::new(provider);
        self
    }

    pub fn with_notify(mut self, channels: qubite_notify::deliver::Channels) -> Self {
        self.notify = channels;
        self
    }

    /// Вход через провайдеров с настройками `qubite serve` (AUTH-004).
    pub fn with_oauth(mut self, settings: qubite_oauth::OAuthSettings) -> Self {
        self.oauth = Arc::new(qubite_oauth::OAuth::new(settings));
        self
    }

    /// Настройки «Английского» (`QUBITE_ELEVENLABS_VOICE_ID`).
    pub fn with_english(mut self, settings: qubite_english::Settings) -> Self {
        self.english = Arc::new(settings);
        self
    }

    /// Подключить настроенный AI-шлюз ([`ai::start`]).
    pub fn with_ai(mut self, ai: Arc<qubite_ai::Gateway>) -> Self {
        self.ai = ai;
        self
    }
}

#[derive(OpenApi)]
#[openapi(
    info(
        title = "Qubite API",
        description = "API ядра Qubite 2.0",
        version = "0.1.0"
    ),
    paths(
        health,
        ready,
        auth::login,
        auth::logout,
        auth::whoami,
        auth::list_sessions,
        auth::revoke_session,
        auth::logout_everywhere,
        auth::device_authorize,
        auth::device_token,
        email::request_verification,
        email::verify,
        email::forgot_password,
        email::reset_password,
        platform::status,
        platform::owner_settings,
        platform::owner_update,
        maintenance::switch,
        maintenance::issue_pass,
        maintenance::pass_page,
        maintenance::redeem_pass,
        registration::info,
        registration::register,
        registration::create_invitation,
        registration::list_invitations,
        registration::revoke_invitation,
        oauth::providers,
        oauth::start_login,
        oauth::start_link,
        oauth::callback,
        oauth::telegram_login,
        oauth::telegram_link,
        oauth::identities,
        oauth::unlink,
        notifications::notification_settings,
        notifications::change_notification,
        notifications::link_code,
        modules::my_catalog,
        modules::my_module,
        modules::owner_modules,
        modules::owner_update_module,
        modules::owner_grants,
        modules::owner_set_grant,
        modules::owner_revoke_grant,
        console::confirm,
        console::list_accounts,
        console::create_account,
        console::change_account,
        console::revoke_sessions,
        console::audit_log,
        console::server_info,
        harness::work_board,
        harness::work_answer,
        command::dispatch_command,
        command::reclassify,
        inbox::command_voice,
        pult::pult_board,
        pult::pult_agent,
        pult::list_collectors,
        pult::create_collector,
        pult::delete_collector,
        pult::receive_report,
        pult_recos::list_recos,
        pult_recos::patch_reco,
        pult_recos::apply_recos,
        pult_recos::report_recos,
        pult_recos::reco_week,
        pult_recos::list_reco_batches,
        pult_recos::take_reco_batch,
        pult_schedules::list_schedules,
        pult_schedules::create_schedule,
        pult_schedules::patch_schedule,
        pult_schedules::delete_schedule,
        pult_schedules::due_schedules,
        pult_schedules::record_schedule_run,
        ai::owner_ai_models,
        ai::owner_ai_catalog,
        ai::owner_ai_update_model,
        ai::owner_ai_tasks,
        ai::owner_ai_set_task,
        ai_console::owner_overview,
        ai_console::owner_limits,
        ai_console::owner_set_limit,
        ai_console::owner_revoke_limit,
        ai_console::owner_set_unlimited,
        ai_console::owner_make_unlimited,
        ai_console::owner_set_loop_guard,
        ai_console::owner_set_key,
        ai_console::owner_remove_key,
        ai_console::owner_usage,
        ai_console::owner_calls,
        ai_console::me,
        ai_console::set_source,
        ai_console::set_my_key,
        ai_console::remove_my_key,
        ai_console::chatgpt_start,
        ai_console::chatgpt_finish,
        ai_console::chatgpt_logout,
        sync::push,
        sync::pull,
        sync::socket,
        inbox::list,
        inbox::capture,
        inbox::voice_prefs,
        inbox::set_voice_prefs,
        voice_key::get_key,
        voice_key::set_key,
        voice_key::delete_key,
        inbox::capture_voice,
        inbox::detail,
        inbox::download_audio,
        inbox::change,
        inbox::remove,
        inbox::restore,
        inbox::decide,
        agent::timeline,
        agent::action,
        agent::revert,
        agent::revert_batch,
        agent::revert_why,
        agent::fix,
        agent_memory::list_files,
        agent_memory::get_file,
        agent_memory::edit_file,
        agent_memory::create_file,
        agent_memory::download_file,
        agent_memory::fix_file,
        agent_memory::chat_list,
        agent_memory::chat_say,
        agent_memory::list_questions,
        agent_memory::answer_question,
        agent_memory::dismiss_question,
        agent_memory::schedule,
        agent_triage::triage_overview,
        agent_triage::triage_answer,
        agent_pace::get_pace,
        agent_pace::change_pace,
        agent_pace::answer_notice,
        agent_skills::list_skills,
        agent_skills::pin_skill,
        agent_skills::archive_skill,
        agent_skills::restore_skill,
        notices::list_notices,
        notices::upcoming_notices,
        notices::read_notice,
        notices::read_all_notices,
        notices::notice_presence,
        notices::notify_settings,
        notices::change_notify_settings,
        notices::push_subscribe,
        notices::push_unsubscribe,
        notices::send_test_notice,
        home::overview,
        home::get_settings,
        home::change_settings,
        home::places,
        home::locate,
        home::weather,
        home::rates,
        home::coins,
        home::search_coins,
        home::news,
        opportunities::list_opportunities,
        opportunities::refresh_opportunities,
        opportunities::interested_opportunity,
        opportunities::dismiss_opportunity,
        english::english_overview,
        english::english_start,
        english::english_finish,
        english::english_turn,
        english::english_speech,
        english::english_live,
        english::english_realtime,
        english::english_realtime_lines,
        english::english_realtime_finish,
        english::english_dictation,
        english::english_transcribe,
        english_lessons::english_home,
        english_lessons::english_placement,
        english_lessons::english_place,
        english_lessons::english_lesson,
        english_lessons::english_lesson_start,
        english_lessons::english_answer,
        english_lessons::english_replace_voice,
        english_lessons::english_run_finish,
        english_lessons::english_ask,
        english_lessons::english_adapt,
        english_lessons::english_feedback,
        english_lessons::english_settings,
        english_lessons::english_change_settings,
        english_lessons::english_phrase,
        english_verbs::english_verbs,
        english_verbs::english_verb_answer,
        english_verbs::english_verbs_recognize,
        english_verbs::english_verb_set_create,
        english_verbs::english_verb_set_delete,
        routes::task_route,
        calendar::calendar,
        calendar::create_event,
        calendar::get_event,
        calendar::patch_event,
        calendar::delete_event,
        projects::project_page,
        projects::project_feed,
        projects::upload_project_file,
        projects::download_project_file,
        projects::remove_project_file,
        projects::create_project_doc,
        projects::link_project_doc,
        projects::unlink_project_doc,
        projects::list_my_docs,
        projects::get_my_doc,
        projects::edit_my_doc,
        docs::get_y,
        docs::post_y,
        docs::link_targets,
        mindmap::suggest,
        docs::doc_backlinks,
        docs::object_backlinks,
        docs::doc_links,
        docs::list_versions,
        docs::get_version,
        docs::create_version,
        docs::rename_version,
        docs::delete_version,
        drive::items::list,
        drive::items::get,
        drive::items::tree,
        drive::items::create_folder,
        drive::items::change,
        drive::items::move_to,
        drive::items::trash,
        drive::items::restore,
        drive::items::delete,
        drive::items::empty_trash,
        drive::items::usage,
        drive::uploads::list,
        drive::uploads::start,
        drive::uploads::one,
        drive::uploads::chunk,
        drive::uploads::cancel,
        drive::content::content,
        drive::content::picture,
        drive::content::light,
        drive::archive::archive,
        drive::links::list,
        drive::links::create,
        drive::links::remove,
        drive::links::shared,
        drive::links::shared_content,
        drive::links::shared_picture,
        drive::links::shared_light,
        drive::links::shared_archive,
        drive::photos::timeline,
        drive::photos::albums_list,
        drive::photos::album_create,
        drive::photos::album_patch,
        drive::photos::album_delete,
        drive::photos::album_add,
        drive::photos::album_remove,
        ink::list,
        ink::create,
        ink::get,
        ink::change,
        ink::remove,
        ink::put_page,
        ink::get_page,
        ink::change_page,
        ink::remove_page,
        ink::preview,
        ink::cover,
        ink::put_pdf,
        ink::get_pdf,
        ink::ask,
        ink::talk::talk,
        ink::board::find,
        ink::board::fresh,
        ink::files::put,
        ink::files::get,
        ink::versions::list,
        ink::versions::get,
        ink::versions::preview,
        ink::think::think,
        ink::think::listen,
        ink::people::people,
        ink::people::create_link,
        ink::people::remove_link,
        ink::people::remove_member,
        ink::people::join,
        ink::people::comments,
        ink::people::create_comment,
        ink::people::change_comment,
        ink::people::remove_comment,
        ink::people::shared,
        ink::people::shared_preview,
        ink::people::shared_comment,
        ink::live::socket,
        ink::tidy::get,
        ink::tidy::save_settings,
        ink::tidy::run,
        ink::tidy::apply,
        ink::tidy::undo,
        ink::tidy::skip,
        shelf::get,
        shelf::put
    ),
    components(schemas(
        routes::RoutePoint,
        routes::TaskRouteRequest,
        routes::TaskRouteResponse,
        routes::TaskPlaceFields,
        Health,
        Readiness,
        auth::ApiErrorBody,
        auth::LoginRequest,
        auth::LoginResponse,
        auth::Me,
        auth::SessionItem,
        auth::RevokedCount,
        auth::DeviceAuthorizeRequest,
        auth::DeviceAuthorizeResponse,
        auth::DeviceTokenRequest,
        auth::DeviceTokenResponse,
        email::MailRequest,
        email::MailRequested,
        email::VerifyEmailRequest,
        email::ResetPasswordRequest,
        platform::LoginMethods,
        platform::PlatformStatus,
        maintenance::MaintenanceRequest,
        maintenance::MaintenanceState,
        maintenance::PassIssued,
        maintenance::PassToken,
        platform::SettingItem,
        platform::SettingChange,
        platform::SettingsPatch,
        registration::CaptchaWidget,
        registration::RegistrationInfo,
        registration::RegisterRequest,
        registration::Registered,
        registration::InvitationRequest,
        registration::InvitationCreated,
        registration::InvitationItem,
        oauth::OAuthProviderItem,
        oauth::PasswordConfirm,
        oauth::LinkStarted,
        oauth::TelegramAuth,
        oauth::TelegramLink,
        oauth::IdentityItem,
        notifications::NotificationSetting,
        notifications::NotificationChange,
        notifications::TelegramLinkCode,
        modules::ModuleFlags,
        modules::CatalogItem,
        modules::ModuleItem,
        modules::ModuleChange,
        modules::GrantItem,
        modules::GrantChange,
        console::ConfirmRequest,
        console::Confirmed,
        console::AccountItem,
        console::NewAccountRequest,
        console::AccountChange,
        console::SessionsClosed,
        console::AuditItem,
        console::ServerInfo,
        deploy::Deploy,
        deploy::Rollback,
        harness::WorkBoard,
        harness::WorkItem,
        harness::WorkLink,
        harness::WorkQuestion,
        harness::WorkUsage,
        harness::AnswerRequest,
        harness::AnswerPosted,
        command::CommandSource,
        command::CommandKind,
        command::DispatchStatus,
        command::DispatchRequest,
        command::DispatchResult,
        command::AgentTicket,
        command::ReclassifyRequest,
        inbox::CommandTranscript,
        pult::PultBoard,
        pult::PultLimits,
        pult::PultWindow,
        pult::PultCounts,
        pult::PultWaiting,
        pult::PultSpend,
        pult::PultDay,
        pult::PultTop,
        pult::PultAgent,
        pult::PultCache,
        pult::PultPr,
        pult::PultSource,
        pult::PultAgentCard,
        pult::PultEvent,
        pult::PultCollector,
        pult::NewCollector,
        pult::CollectorToken,
        pult::AgentStatus,
        pult::AgentPlace,
        pult::Ci,
        pult::Report,
        pult::ReportSource,
        pult::ReportLimits,
        pult::ReportWindow,
        pult::ReportSession,
        pult::ReportDay,
        pult::Usage,
        pult_recos::RecoArms,
        pult_recos::RecoEffort,
        pult_recos::RecoStatus,
        pult_recos::RecoDecision,
        pult_recos::RecoPatch,
        pult_recos::RecoInput,
        pult_recos::RecoReport,
        pult_recos::RecoCard,
        pult_recos::RecoCounts,
        pult_recos::PultRecos,
        pult_recos::RecoBatchStatus,
        pult_recos::RecoBatch,
        pult::RecoWeek,
        pult::RecoWeekResponse,
        pult::RecoSession,
        pult_schedules::PultSchedule,
        pult_schedules::PultSchedules,
        pult_schedules::NewSchedule,
        pult_schedules::SchedulePatch,
        pult_schedules::ScheduleRun,
        pult_schedules::ScheduleKind,
        pult_schedules::SchedulePlace,
        pult_schedules::ScheduleOutcome,
        pult_schedules::ScheduleCap,
        ai::AiModelItem,
        ai::AiCatalogItem,
        ai::AiModelChange,
        ai::DataCollectionSetting,
        ai::TaskModel,
        ai::TaskModelChange,
        ai_console::AiLimitItem,
        ai_console::AiLimitNew,
        ai_console::LoopGuardInfo,
        ai_console::ProviderKeyInfo,
        ai_console::AiOverview,
        ai_console::Toggle,
        ai_console::MakeUnlimited,
        ai_console::LoopGuardChange,
        ai_console::KeyChange,
        ai_console::UsageRow,
        ai_console::AiUsage,
        ai_console::AiCallItem,
        ai_console::MyChatGpt,
        ai_console::MyAi,
        ai_console::SourceChange,
        ai_console::ChatGptStart,
        ai_console::ChatGptFinish,
        inbox::InboxItem,
        inbox::InboxTriage,
        inbox::InboxLink,
        inbox::InboxItemDetail,
        inbox::CaptureRequest,
        inbox::VoicePrefs,
        inbox::VoiceChoice,
        voice_key::VoiceKey,
        voice_key::VoiceKeyInput,
        inbox::VoiceMethod,
        inbox::VoiceCaptureRequest,
        inbox::VoiceCaptureResponse,
        inbox::ChangeRequest,
        inbox::RevisionBody,
        inbox::DecideRequest,
        agent::AgentFieldChange,
        agent::AgentChange,
        agent::AgentActionState,
        agent::AgentRevertWhy,
        agent::AgentRevertWhyAnswer,
        agent::AgentAction,
        agent::AgentTimelinePage,
        agent::AgentConflict,
        agent::AgentRevertResult,
        agent::AgentRevertRequest,
        agent::AgentFixRequest,
        agent_memory::AgentFileInfo,
        agent_memory::AgentFileList,
        agent_memory::AgentFile,
        agent_memory::AgentFileEdit,
        agent_memory::AgentFileNew,
        agent_memory::AgentFixText,
        agent_memory::AgentMessage,
        agent_memory::AgentChat,
        agent_memory::AgentSay,
        agent_memory::AgentQuestion,
        agent_memory::AgentQuestions,
        agent_memory::AgentAnswer,
        agent_memory::AgentAnswered,
        agent_memory::AgentSlot,
        agent_memory::AgentSchedule,
        agent_triage::AgentFiled,
        agent_triage::AgentTriage,
        agent_triage::AgentTriageAnswer,
        agent_pace::AgentWindow,
        agent_pace::AgentPace,
        agent_pace::AgentPaceChange,
        agent_pace::NoticeAnswer,
        agent_pace::NoticeAnswered,
        notices::NoticeOption,
        agent_skills::AgentSkill,
        agent_skills::AgentSkillList,
        agent_skills::AgentSkillPin,
        notices::NoticeItem,
        notices::NoticeList,
        notices::ReadCount,
        notices::Presence,
        notices::PushDevice,
        notices::NotifySettings,
        notices::NotifySettingsChange,
        notices::PushKeys,
        notices::PushSubscribe,
        notices::PushUnsubscribe,
        home::HomePlace,
        home::HomeTopic,
        home::HomeSettings,
        home::HomeSettingsChange,
        home::HomePlaces,
        home::LocateRequest,
        home::HomeDigestLink,
        home::HomeDigestItem,
        home::HomeDigest,
        home::HomeFiled,
        home::HomeOverview,
        home::HomeFreshness,
        home::HomeWeatherNow,
        home::HomeWeatherDay,
        home::HomeWeather,
        home::HomeRate,
        home::HomeCurrency,
        home::HomeRates,
        home::HomeCoin,
        home::HomeCoins,
        home::HomeCoinMatch,
        home::HomeCoinSearch,
        home::HomeNewsItem,
        home::HomeNews,
        opportunities::OpportunityItem,
        opportunities::OpportunitiesList,
        opportunities::OpportunitiesRefresh,
        opportunities::OpportunityDecision,
        english::EnglishSession,
        english::EnglishMistake,
        english::EnglishMessage,
        english::EnglishVoice,
        english::EnglishTotals,
        english::EnglishOverview,
        english::EnglishStarted,
        english::EnglishFinished,
        english::EnglishSay,
        english::EnglishTurn,
        english::EnglishTurnError,
        english::EnglishLatency,
        english::EnglishEngine,
        english::EnglishRealtimeStart,
        english::EnglishRealtimeSession,
        english::EnglishRealtimeStarted,
        english::EnglishRealtimeLine,
        english::EnglishRealtimeLines,
        english::EnglishRealtimeSaved,
        english::EnglishRealtimeFinish,
        english::EnglishRealtimeFinished,
        english::EnglishDictationStart,
        english::EnglishTranscribe,
        english::EnglishTranscribed,
        english_lessons::EnglishPlace,
        english_lessons::EnglishStart,
        english_lessons::EnglishAnswer,
        english_lessons::EnglishAsk,
        english_lessons::EnglishFeedback,
        english_lessons::EnglishReplaceVoice,
        english_lessons::EnglishSettingsChange,
        english_lessons::EnglishPhrase,
        english_verbs::EnglishVerbForms,
        english_verbs::EnglishVerbAnswer,
        english_verbs::EnglishVerbRecognize,
        english_verbs::EnglishVerbItem,
        english_verbs::EnglishVerbSet,
        calendar::CalendarKind,
        calendar::CalendarItem,
        calendar::CalendarRecurrence,
        calendar::CalendarEventCreate,
        calendar::CalendarEventPatch,
        calendar::CalendarEvent,
        projects::ProjectHead,
        projects::ProjectTaskItem,
        projects::ProjectFileItem,
        projects::ProjectDocItem,
        projects::ProjectDoc,
        projects::ProjectMemory,
        projects::ProjectFeedItem,
        projects::ProjectEventItem,
        projects::ProjectPage,
        projects::ProjectFeed,
        projects::NewProjectDoc,
        projects::ProjectDocEdit,
        projects::ProjectDocList,
        docs::YExchange,
        docs::YUpdate,
        docs::YStateVector,
        docs::LinkTarget,
        docs::DocLink,
        docs::LinkTargets,
        mindmap::SuggestRequest,
        mindmap::SuggestResponse,
        docs::Backlinks,
        docs::DocLinks,
        docs::UpdateReason,
        docs::VersionName,
        docs::DocVersionItem,
        docs::DocVersion,
        docs::DocVersions,
        drive::DriveItem,
        drive::items::DriveCrumb,
        drive::items::DriveList,
        drive::items::DriveView,
        drive::items::DriveSort,
        drive::items::DriveOne,
        drive::items::DriveTreeLeaf,
        drive::items::DriveTree,
        drive::items::DriveFolderNew,
        drive::items::DriveChange,
        drive::items::DriveIds,
        drive::items::DriveMove,
        drive::items::DriveUsage,
        drive::uploads::DriveUploadNew,
        drive::uploads::DriveUploadState,
        drive::uploads::DriveUpload,
        drive::uploads::DriveUploads,
        drive::links::DriveLinkNew,
        drive::links::DriveLink,
        drive::links::DriveLinks,
        drive::links::DriveOpen,
        drive::links::DriveShared,
        drive::photos::PhotoFilter,
        drive::photos::PhotoTimeline,
        drive::photos::PhotoAlbum,
        drive::photos::PhotoAlbums,
        drive::photos::PhotoAlbumNew,
        drive::photos::PhotoAlbumPatch,
        drive::photos::PhotoAlbumIds,
        ink::InkList,
        ink::InkItem,
        ink::InkCover,
        ink::InkCreate,
        ink::InkNotebook,
        ink::InkPageInfo,
        ink::InkChange,
        ink::InkAccess,
        ink::InkHit,
        ink::InkLine,
        ink::InkPageChange,
        ink::InkPageWrite,
        ink::InkPageSaved,
        ink::InkPage,
        ink::InkAsk,
        ink::InkAskTurn,
        ink::talk::InkTalk,
        ink::talk::InkWant,
        ink::talk::InkPace,
        ink::talk::InkTalked,
        ink::talk::InkAct,
        ink::talk::InkActKind,
        ink::talk::InkStep,
        ink::InkAnswer,
        ink::board::InkBoardAsk,
        ink::board::InkBoard,
        ink::board::InkCard,
        ink::versions::InkVersion,
        ink::versions::InkVersions,
        ink::versions::InkVersionData,
        ink::think::InkTask,
        ink::think::InkThink,
        ink::think::InkThought,
        ink::think::InkListen,
        ink::think::InkHeard,
        ink::people::InkLinkNew,
        ink::people::InkLinkMade,
        ink::people::InkLinkView,
        ink::people::InkMember,
        ink::people::InkPeople,
        ink::people::InkOpen,
        ink::people::InkShared,
        ink::people::InkJoin,
        ink::people::InkJoined,
        ink::people::InkComment,
        ink::people::InkComments,
        ink::people::InkCommentNew,
        ink::people::InkCommentChange,
        ink::tidy::TidyMode,
        ink::tidy::TidySettings,
        ink::tidy::TidyKind,
        ink::tidy::TidyItem,
        ink::tidy::TidyView,
        ink::tidy::TidySettingsBody,
        ink::tidy::TidyRunResponse,
        ink::tidy::TidyApplyPick,
        ink::tidy::TidyApplyBody,
        ink::tidy::TidyApplyResponse,
        ink::tidy::TidyUndoBody,
        ink::tidy::TidyUndoResponse,
        ink::tidy::TidySkipBody,
        shelf::ShelfLayout,
        shelf::ShelfLayoutWrite
    )),
    tags(
        (name = "system", description = "Состояние сервера"),
        (name = "auth", description = "Вход, выход и сессии. Изменяющие запросы с сессией-cookie требуют заголовок `X-CSRF-Token`; приложения вместо cookie шлют `Authorization: Bearer <access_token>`."),
        (name = "modules", description = "Каталог модулей и права пользователя"),
        (name = "owner", description = "Owner Console. Для всех, кроме owner, этих адресов нет (404)"),
        (name = "sync", description = "Синхронизация устройств: пакет операций, изменения после курсора, WebSocket «есть новое»"),
        (name = "ink", description = "Рисование: тетради с планшета, картинки страниц, поиск по рукописному тексту, вопрос агенту"),
        (name = "shelf", description = "Свой порядок карточек и папок между устройствами"),
        (name = "inbox", description = "Входящие: всё, что брошено в Qubite Command, боту или записано без сети"),
        (name = "agent", description = "Агент Qubite: лента «Что сделал агент», откат и исправление, папка записей, разговор, вопросы"),
        (name = "notifications", description = "Колокольчик и каналы напоминаний: push в браузере, Telegram, тишина"),
        (name = "home", description = "Главная: сводка от AI, погода, курсы и новости (источники без ключей через сервер), настройки виджетов"),
        (name = "opportunities", description = "Олимпиады, хакатоны и соревнования из открытых источников"),
        (name = "calendar", description = "Календарь: события, дела и уроки"),
        (name = "planner", description = "Проект как папка: страница проекта, файлы, документы, лента (дела и проекты меняются синхронизацией)"),
        (name = "english", description = "Английский: разговор с AI-репетитором голосом и текстом (голос — через AI-шлюз)"),
        (name = "pult", description = "Пульт владельца: приём сводки сборщика с ПК по его токену (не сессия)"),
        (name = "ai", description = "AI и бюджет человека: свой расход и лимиты, «Подключить AI» (своя подписка ChatGPT, свой ключ)")
    )
)]
pub struct ApiDoc;

/// Собрать все маршруты сервера.
pub fn router(state: AppState) -> Router {
    router_with(state, Router::new())
}

/// Все маршруты сервера плюс `extra` (маршруты модулей; в тестах — проверочные).
/// `extra` проходит те же слои: сессия, CSRF, таймаут.
pub fn router_with(state: AppState, extra: Router<AppState>) -> Router {
    console::mark_started();
    let limits = Limits::new(state.ai.call_timeout());
    Router::new()
        .route("/api/v1/planner/tasks/{id}/route", post(routes::task_route))
        .route("/api/health", get(health))
        .route("/api/ready", get(ready))
        .route("/api/openapi.json", get(openapi))
        .route("/api/auth/login", post(auth::login))
        .route("/api/auth/logout", post(auth::logout))
        .route("/api/auth/me", get(auth::whoami))
        .route("/api/auth/sessions", get(auth::list_sessions))
        .route("/api/auth/sessions/{id}", delete(auth::revoke_session))
        .route("/api/auth/logout-everywhere", post(auth::logout_everywhere))
        .route("/api/auth/device/authorize", post(auth::device_authorize))
        .route("/api/auth/device/token", post(auth::device_token))
        .route(
            "/api/auth/email/verify/request",
            post(email::request_verification),
        )
        .route("/api/auth/email/verify", post(email::verify))
        .route("/api/auth/password/forgot", post(email::forgot_password))
        .route("/api/auth/password/reset", post(email::reset_password))
        .route("/api/platform/status", get(platform::status))
        .route("/api/owner/maintenance", post(maintenance::switch))
        .route("/api/owner/maintenance/pass", post(maintenance::issue_pass))
        .route(
            "/api/maintenance/pass",
            get(maintenance::pass_page).post(maintenance::redeem_pass),
        )
        .route(
            "/api/owner/platform",
            get(platform::owner_settings).patch(platform::owner_update),
        )
        .route("/api/auth/registration", get(registration::info))
        .route("/api/auth/register", post(registration::register))
        .route(
            "/api/owner/invitations",
            get(registration::list_invitations).post(registration::create_invitation),
        )
        .route(
            "/api/owner/invitations/{id}",
            delete(registration::revoke_invitation),
        )
        .route("/api/auth/oauth/providers", get(oauth::providers))
        .route("/api/auth/oauth/identities", get(oauth::identities))
        .route(
            "/api/auth/oauth/identities/{provider}/unlink",
            post(oauth::unlink),
        )
        .route(
            "/api/auth/oauth/telegram/login",
            post(oauth::telegram_login),
        )
        .route("/api/auth/oauth/telegram/link", post(oauth::telegram_link))
        .route("/api/auth/oauth/{provider}/login", get(oauth::start_login))
        .route("/api/auth/oauth/{provider}/link", post(oauth::start_link))
        .route("/api/auth/oauth/{provider}/callback", get(oauth::callback))
        .route("/api/modules", get(modules::my_catalog))
        .route("/api/modules/{id}", get(modules::my_module))
        .route("/api/owner/modules", get(modules::owner_modules))
        .route(
            "/api/owner/modules/{id}",
            patch(modules::owner_update_module),
        )
        .route(
            "/api/owner/accounts",
            get(console::list_accounts).post(console::create_account),
        )
        .route("/api/owner/accounts/{id}", patch(console::change_account))
        .route(
            "/api/owner/accounts/{id}/sessions/revoke",
            post(console::revoke_sessions),
        )
        .route("/api/owner/confirm", post(console::confirm))
        .route("/api/owner/audit", get(console::audit_log))
        .route("/api/owner/server", get(console::server_info))
        .route("/api/owner/work", get(harness::work_board))
        .route(
            "/api/owner/work/questions/{number}/answer",
            post(harness::work_answer),
        )
        .route(
            "/api/command/voice",
            post(inbox::command_voice).layer(DefaultBodyLimit::max(
                qubite_ai::voice::MAX_AUDIO_BYTES.div_ceil(3) * 4 + 128 * 1024,
            )),
        )
        .route("/api/command/dispatch", post(command::dispatch_command))
        .route(
            "/api/command/dispatch/{id}/reclassify",
            post(command::reclassify),
        )
        .route("/api/owner/pult", get(pult::pult_board))
        .route("/api/owner/pult/agents/{key}", get(pult::pult_agent))
        .route(
            "/api/owner/pult/collectors",
            get(pult::list_collectors).post(pult::create_collector),
        )
        .route(
            "/api/owner/pult/collectors/{id}",
            axum::routing::delete(pult::delete_collector),
        )
        .route(
            "/api/pult/report",
            post(pult::receive_report).layer(DefaultBodyLimit::max(512 * 1024)),
        )
        .route("/api/pult/recos", get(pult_recos::list_recos))
        .route("/api/pult/recos/{id}", patch(pult_recos::patch_reco))
        .route("/api/pult/recos/apply", post(pult_recos::apply_recos))
        .route(
            "/api/pult/recos/report",
            post(pult_recos::report_recos).layer(DefaultBodyLimit::max(128 * 1024)),
        )
        .route("/api/pult/recos/week", get(pult_recos::reco_week))
        .route(
            "/api/pult/recos/batches",
            get(pult_recos::list_reco_batches),
        )
        .route(
            "/api/pult/recos/batches/{id}/taken",
            post(pult_recos::take_reco_batch),
        )
        .route(
            "/api/pult/schedules",
            get(pult_schedules::list_schedules).post(pult_schedules::create_schedule),
        )
        .route(
            "/api/pult/schedules/{id}",
            patch(pult_schedules::patch_schedule).delete(pult_schedules::delete_schedule),
        )
        .route(
            "/api/pult/schedules/due",
            get(pult_schedules::due_schedules),
        )
        .route(
            "/api/pult/schedules/runs",
            post(pult_schedules::record_schedule_run).layer(DefaultBodyLimit::max(16 * 1024)),
        )
        .route(
            "/api/owner/accounts/{account_id}/grants",
            get(modules::owner_grants),
        )
        .route(
            "/api/owner/accounts/{account_id}/grants/{module_id}",
            axum::routing::put(modules::owner_set_grant).delete(modules::owner_revoke_grant),
        )
        .route(
            "/api/owner/notifications",
            get(notifications::notification_settings),
        )
        .route(
            "/api/owner/notifications/{kind}",
            axum::routing::put(notifications::change_notification),
        )
        .route("/api/v1/telegram/link-code", post(notifications::link_code))
        .route("/api/owner/ai/models", get(ai::owner_ai_models))
        .route(
            "/api/owner/ai/models/{*id}",
            patch(ai::owner_ai_update_model),
        )
        .route("/api/owner/ai/catalog", get(ai::owner_ai_catalog))
        .route("/api/owner/ai/tasks", get(ai::owner_ai_tasks))
        .route(
            "/api/owner/ai/tasks/{task}",
            axum::routing::put(ai::owner_ai_set_task),
        )
        .route("/api/owner/ai/overview", get(ai_console::owner_overview))
        .route(
            "/api/owner/ai/limits",
            get(ai_console::owner_limits).post(ai_console::owner_set_limit),
        )
        .route(
            "/api/owner/ai/limits/{id}",
            delete(ai_console::owner_revoke_limit),
        )
        .route(
            "/api/owner/ai/owner-unlimited",
            axum::routing::put(ai_console::owner_set_unlimited),
        )
        .route(
            "/api/owner/ai/unlimited",
            post(ai_console::owner_make_unlimited),
        )
        .route(
            "/api/owner/ai/loop-guard",
            axum::routing::put(ai_console::owner_set_loop_guard),
        )
        .route(
            "/api/owner/ai/keys/openrouter",
            axum::routing::put(ai_console::owner_set_key).delete(ai_console::owner_remove_key),
        )
        .route("/api/owner/ai/usage", get(ai_console::owner_usage))
        .route("/api/owner/ai/calls", get(ai_console::owner_calls))
        .route("/api/ai/me", get(ai_console::me))
        .route(
            "/api/ai/me/source",
            axum::routing::put(ai_console::set_source),
        )
        .route(
            "/api/ai/me/key",
            axum::routing::put(ai_console::set_my_key).delete(ai_console::remove_my_key),
        )
        .route("/api/ai/me/chatgpt/start", post(ai_console::chatgpt_start))
        .route(
            "/api/ai/me/chatgpt/finish",
            post(ai_console::chatgpt_finish),
        )
        .route("/api/ai/me/chatgpt", delete(ai_console::chatgpt_logout))
        .route("/api/v1/sync/push", post(sync::push))
        .route("/api/v1/sync/pull", get(sync::pull))
        .route("/api/v1/sync/ws", get(sync::socket))
        .route("/api/v1/inbox", get(inbox::list).post(inbox::capture))
        .route(
            "/api/v1/voice/prefs",
            get(inbox::voice_prefs).put(inbox::set_voice_prefs),
        )
        .route(
            "/api/v1/voice/key",
            get(voice_key::get_key)
                .put(voice_key::set_key)
                .delete(voice_key::delete_key)
                .layer(DefaultBodyLimit::max(16 * 1024)),
        )
        .route(
            "/api/v1/inbox/voice",
            post(inbox::capture_voice).layer(DefaultBodyLimit::max(2 * 1024 * 1024)),
        )
        .route(
            "/api/v1/inbox/{id}",
            get(inbox::detail)
                .patch(inbox::change)
                .delete(inbox::remove),
        )
        .route("/api/v1/inbox/{id}/audio", get(inbox::download_audio))
        .route("/api/v1/inbox/{id}/restore", post(inbox::restore))
        .route("/api/v1/inbox/{id}/decide", post(inbox::decide))
        .route("/api/v1/agent/timeline", get(agent::timeline))
        .route("/api/v1/agent/actions/{id}", get(agent::action))
        .route("/api/v1/agent/actions/{id}/revert", post(agent::revert))
        .route("/api/v1/agent/actions/{id}/fix", post(agent::fix))
        .route(
            "/api/v1/agent/batches/{id}/revert",
            post(agent::revert_batch),
        )
        .route("/api/v1/agent/batches/{id}/why", post(agent::revert_why))
        .route(
            "/api/v1/agent/files",
            get(agent_memory::list_files).post(agent_memory::create_file),
        )
        .route(
            "/api/v1/agent/files/{id}",
            get(agent_memory::get_file).put(agent_memory::edit_file),
        )
        .route(
            "/api/v1/agent/files/{id}/download",
            get(agent_memory::download_file),
        )
        .route("/api/v1/agent/files/{id}/fix", post(agent_memory::fix_file))
        .route(
            "/api/v1/agent/chat",
            get(agent_memory::chat_list).post(agent_memory::chat_say),
        )
        .route("/api/v1/agent/questions", get(agent_memory::list_questions))
        .route(
            "/api/v1/agent/questions/{id}/answer",
            post(agent_memory::answer_question),
        )
        .route(
            "/api/v1/agent/questions/{id}/dismiss",
            post(agent_memory::dismiss_question),
        )
        .route("/api/v1/agent/schedule", get(agent_memory::schedule))
        .route("/api/v1/agent/triage", get(agent_triage::triage_overview))
        .route(
            "/api/v1/agent/triage/{id}/answer",
            post(agent_triage::triage_answer),
        )
        .route(
            "/api/v1/agent/pace",
            get(agent_pace::get_pace).patch(agent_pace::change_pace),
        )
        .route(
            "/api/v1/notifications/{id}/answer",
            post(agent_pace::answer_notice),
        )
        .route("/api/v1/agent/skills", get(agent_skills::list_skills))
        .route(
            "/api/v1/agent/skills/{id}/pin",
            post(agent_skills::pin_skill),
        )
        .route(
            "/api/v1/agent/skills/{id}/archive",
            post(agent_skills::archive_skill),
        )
        .route(
            "/api/v1/agent/skills/{id}/restore",
            post(agent_skills::restore_skill),
        )
        .route("/api/v1/notifications", get(notices::list_notices))
        .route(
            "/api/v1/notifications/upcoming",
            get(notices::upcoming_notices),
        )
        .route(
            "/api/v1/notifications/{id}/read",
            post(notices::read_notice),
        )
        .route(
            "/api/v1/notifications/read-all",
            post(notices::read_all_notices),
        )
        .route(
            "/api/v1/notifications/presence",
            post(notices::notice_presence),
        )
        .route(
            "/api/v1/notifications/settings",
            get(notices::notify_settings).patch(notices::change_notify_settings),
        )
        .route("/api/v1/notifications/push", post(notices::push_subscribe))
        .route(
            "/api/v1/notifications/push/remove",
            post(notices::push_unsubscribe),
        )
        .route(
            "/api/v1/notifications/test",
            post(notices::send_test_notice),
        )
        .route("/api/v1/home", get(home::overview))
        .route(
            "/api/v1/home/settings",
            get(home::get_settings).patch(home::change_settings),
        )
        .route("/api/v1/home/places", get(home::places))
        .route("/api/v1/home/locate", post(home::locate))
        .route("/api/v1/home/weather", get(home::weather))
        .route("/api/v1/home/rates", get(home::rates))
        .route("/api/v1/home/coins", get(home::coins))
        .route("/api/v1/home/coins/search", get(home::search_coins))
        .route("/api/v1/home/news", get(home::news))
        .route(
            "/api/v1/opportunities",
            get(opportunities::list_opportunities),
        )
        .route(
            "/api/v1/opportunities/{id}/interested",
            post(opportunities::interested_opportunity),
        )
        .route(
            "/api/v1/opportunities/{id}/dismiss",
            post(opportunities::dismiss_opportunity),
        )
        .route(
            "/api/v1/opportunities/refresh",
            post(opportunities::refresh_opportunities),
        )
        .route("/api/v1/english", get(english::english_overview))
        .route("/api/v1/english/live", get(english::english_live))
        .route("/api/v1/english/session", post(english::english_start))
        .route("/api/v1/english/realtime", post(english::english_realtime))
        .route(
            "/api/v1/english/realtime/{id}/lines",
            post(english::english_realtime_lines),
        )
        .route(
            "/api/v1/english/realtime/{id}/finish",
            post(english::english_realtime_finish),
        )
        .route(
            "/api/v1/english/dictation",
            post(english::english_dictation),
        )
        .route(
            "/api/v1/english/transcribe",
            post(english::english_transcribe).layer(DefaultBodyLimit::max(2 * 1024 * 1024)),
        )
        .route(
            "/api/v1/english/session/finish",
            post(english::english_finish),
        )
        // Запись голоса в base64 — до 1,6 МБ: тело больше обычного лимита.
        .route(
            "/api/v1/english/turn",
            post(english::english_turn).layer(DefaultBodyLimit::max(2 * 1024 * 1024)),
        )
        .route(
            "/api/v1/english/messages/{id}/speech",
            post(english::english_speech),
        )
        .route("/api/v1/english/home", get(english_lessons::english_home))
        .route(
            "/api/v1/english/placement",
            get(english_lessons::english_placement).post(english_lessons::english_place),
        )
        .route(
            "/api/v1/english/lessons/{id}",
            get(english_lessons::english_lesson),
        )
        .route(
            "/api/v1/english/lessons/{id}/start",
            post(english_lessons::english_lesson_start),
        )
        .route(
            "/api/v1/english/lessons/{id}/ask",
            post(english_lessons::english_ask),
        )
        // Ответ голосом — запись в base64, как у хода разговора.
        .route(
            "/api/v1/english/runs/{id}/answer",
            post(english_lessons::english_answer).layer(DefaultBodyLimit::max(2 * 1024 * 1024)),
        )
        .route(
            "/api/v1/english/runs/{id}/replace-voice",
            post(english_lessons::english_replace_voice),
        )
        .route(
            "/api/v1/english/runs/{id}/finish",
            post(english_lessons::english_run_finish),
        )
        .route(
            "/api/v1/english/runs/{id}/feedback",
            post(english_lessons::english_feedback),
        )
        .route(
            "/api/v1/english/program/adapt",
            post(english_lessons::english_adapt),
        )
        .route(
            "/api/v1/english/settings",
            get(english_lessons::english_settings).patch(english_lessons::english_change_settings),
        )
        .route(
            "/api/v1/english/phrase",
            post(english_lessons::english_phrase),
        )
        .route("/api/v1/english/verbs", get(english_verbs::english_verbs))
        // Ответ на глагол — пара коротких строк: тело до 4 КБ.
        .route(
            "/api/v1/english/verbs/answer",
            post(english_verbs::english_verb_answer).layer(DefaultBodyLimit::max(4 * 1024)),
        )
        // Фото — в base64: картинка до 4 МБ.
        .route(
            "/api/v1/english/verbs/recognize",
            post(english_verbs::english_verbs_recognize)
                .layer(DefaultBodyLimit::max(6 * 1024 * 1024)),
        )
        .route(
            "/api/v1/english/verbs/sets",
            post(english_verbs::english_verb_set_create).layer(DefaultBodyLimit::max(32 * 1024)),
        )
        .route(
            "/api/v1/english/verbs/sets/{id}",
            delete(english_verbs::english_verb_set_delete),
        )
        .route("/api/calendar", get(calendar::calendar))
        .route("/api/calendar/events", post(calendar::create_event))
        .route(
            "/api/calendar/events/{id}",
            get(calendar::get_event)
                .patch(calendar::patch_event)
                .delete(calendar::delete_event),
        )
        .route("/api/v1/projects/{id}", get(projects::project_page))
        .route("/api/v1/projects/{id}/feed", get(projects::project_feed))
        // Файл проекта — до 25 МБ (D-473). Для Body лимит дополнительно
        // проверяется при чтении в folder::add_file (DefaultBodyLimit — для экстракторов).
        .route(
            "/api/v1/projects/{id}/files",
            post(projects::upload_project_file).layer(DefaultBodyLimit::max(
                qubite_planner::folder::MAX_FILE_BYTES + 1024,
            )),
        )
        .route(
            "/api/v1/projects/{id}/files/{name}",
            get(projects::download_project_file).delete(projects::remove_project_file),
        )
        .route(
            "/api/v1/projects/{id}/docs",
            post(projects::create_project_doc),
        )
        .route(
            "/api/v1/projects/{id}/docs/{doc}",
            post(projects::link_project_doc).delete(projects::unlink_project_doc),
        )
        .route("/api/v1/docs", get(projects::list_my_docs))
        .route("/api/v1/docs/link-targets", get(docs::link_targets))
        .route("/api/v1/docs/mindmap/suggest", post(mindmap::suggest))
        .route("/api/v1/docs/{id}/backlinks", get(docs::doc_backlinks))
        .route(
            "/api/v1/objects/{id}/backlinks",
            get(docs::object_backlinks),
        )
        .route("/api/v1/docs/{id}/links", get(docs::doc_links))
        .route(
            "/api/v1/docs/{id}/versions",
            get(docs::list_versions).post(docs::create_version),
        )
        .route(
            "/api/v1/docs/{id}/versions/{vid}",
            get(docs::get_version)
                .patch(docs::rename_version)
                .delete(docs::delete_version),
        )
        .route("/api/v1/docs/{id}/y", get(docs::get_y).post(docs::post_y))
        .route(
            "/api/v1/docs/{id}",
            get(projects::get_my_doc).put(projects::edit_my_doc),
        )
        .route("/api/v1/drive/items", get(drive::items::list))
        .route("/api/v1/drive/tree/{id}", get(drive::items::tree))
        .route(
            "/api/v1/drive/items/{id}",
            get(drive::items::get).patch(drive::items::change),
        )
        .route(
            "/api/v1/drive/items/{id}/content",
            get(drive::content::content),
        )
        .route(
            "/api/v1/drive/items/{id}/picture",
            get(drive::content::picture),
        )
        .route("/api/v1/drive/items/{id}/light", get(drive::content::light))
        .route("/api/v1/drive/items/{id}/links", post(drive::links::create))
        .route("/api/v1/drive/folders", post(drive::items::create_folder))
        .route("/api/v1/drive/move", post(drive::items::move_to))
        .route(
            "/api/v1/drive/trash",
            post(drive::items::trash).delete(drive::items::empty_trash),
        )
        .route("/api/v1/drive/restore", post(drive::items::restore))
        .route("/api/v1/drive/delete", post(drive::items::delete))
        .route("/api/v1/drive/usage", get(drive::items::usage))
        .route("/api/v1/drive/archive", get(drive::archive::archive))
        .route(
            "/api/v1/drive/uploads",
            get(drive::uploads::list).post(drive::uploads::start),
        )
        .route(
            "/api/v1/drive/uploads/{id}",
            get(drive::uploads::one)
                .put(drive::uploads::chunk)
                .delete(drive::uploads::cancel)
                .layer(DefaultBodyLimit::max(drive::MAX_CHUNK)),
        )
        .route("/api/v1/drive/links", get(drive::links::list))
        .route("/api/v1/drive/links/{id}", delete(drive::links::remove))
        .route("/api/drive-link/{token}", post(drive::links::shared))
        .route(
            "/api/drive-link/{token}/items/{id}/content",
            get(drive::links::shared_content),
        )
        .route(
            "/api/drive-link/{token}/items/{id}/picture",
            get(drive::links::shared_picture),
        )
        .route(
            "/api/drive-link/{token}/items/{id}/light",
            get(drive::links::shared_light),
        )
        .route(
            "/api/drive-link/{token}/archive",
            get(drive::links::shared_archive),
        )
        .route("/api/v1/photos/timeline", get(drive::photos::timeline))
        .route(
            "/api/v1/photos/albums",
            get(drive::photos::albums_list).post(drive::photos::album_create),
        )
        .route(
            "/api/v1/photos/albums/{id}",
            patch(drive::photos::album_patch).delete(drive::photos::album_delete),
        )
        .route(
            "/api/v1/photos/albums/{id}/items",
            post(drive::photos::album_add),
        )
        .route(
            "/api/v1/photos/albums/{id}/remove",
            post(drive::photos::album_remove),
        )
        .route("/api/v1/shelf/{section}", get(shelf::get).put(shelf::put))
        .route("/api/v1/ink", get(ink::list).post(ink::create))
        .route(
            "/api/v1/ink/tidy",
            get(ink::tidy::get).put(ink::tidy::save_settings),
        )
        .route("/api/v1/ink/tidy/run", post(ink::tidy::run))
        .route("/api/v1/ink/tidy/apply", post(ink::tidy::apply))
        .route("/api/v1/ink/tidy/undo", post(ink::tidy::undo))
        .route("/api/v1/ink/tidy/skip", post(ink::tidy::skip))
        .route(
            "/api/v1/ink/ask",
            post(ink::ask).layer(DefaultBodyLimit::max(ink::MAX_ASK_BODY)),
        )
        .route(
            "/api/v1/ink/talk",
            post(ink::talk::talk).layer(DefaultBodyLimit::max(ink::talk::MAX_BODY)),
        )
        .route(
            "/api/v1/ink/{id}",
            get(ink::get).patch(ink::change).delete(ink::remove),
        )
        .route(
            "/api/v1/ink/think",
            post(ink::think::think).layer(DefaultBodyLimit::max(ink::think::MAX_BODY)),
        )
        .route(
            "/api/v1/ink/listen",
            post(ink::think::listen).layer(DefaultBodyLimit::max(ink::think::MAX_LISTEN_BODY)),
        )
        .route("/api/v1/ink/image", post(ink::think::image))
        .route("/api/v1/ink/join", post(ink::people::join))
        .route(
            "/api/v1/ink/board",
            get(ink::board::find).post(ink::board::fresh),
        )
        .route(
            "/api/v1/ink/{id}/pages/{page}",
            get(ink::get_page)
                .put(ink::put_page)
                .patch(ink::change_page)
                .delete(ink::remove_page)
                .layer(DefaultBodyLimit::max(ink::MAX_PAGE_BODY)),
        )
        .route(
            "/api/v1/ink/{id}/pages/{page}/versions",
            get(ink::versions::list),
        )
        .route(
            "/api/v1/ink/{id}/pages/{page}/versions/{revision}",
            get(ink::versions::get),
        )
        .route(
            "/api/v1/ink/{id}/pages/{page}/versions/{revision}/preview",
            get(ink::versions::preview),
        )
        .route(
            "/api/v1/ink/{id}/files/{name}",
            get(ink::files::get)
                .put(ink::files::put)
                .layer(DefaultBodyLimit::max(ink::files::MAX_FILE)),
        )
        .route("/api/v1/ink/{id}/people", get(ink::people::people))
        .route("/api/v1/ink/{id}/links", post(ink::people::create_link))
        .route(
            "/api/v1/ink/{id}/links/{link}",
            delete(ink::people::remove_link),
        )
        .route(
            "/api/v1/ink/{id}/members/{account}",
            delete(ink::people::remove_member),
        )
        .route(
            "/api/v1/ink/{id}/comments",
            get(ink::people::comments).post(ink::people::create_comment),
        )
        .route(
            "/api/v1/ink/{id}/comments/{comment}",
            patch(ink::people::change_comment).delete(ink::people::remove_comment),
        )
        .route("/api/v1/ink/{id}/live", get(ink::live::socket))
        .route("/api/ink-link/{token}", post(ink::people::shared))
        .route(
            "/api/ink-link/{token}/pages/{page}/preview",
            get(ink::people::shared_preview),
        )
        .route(
            "/api/ink-link/{token}/comments",
            post(ink::people::shared_comment),
        )
        .route("/api/v1/ink/{id}/pages/{page}/preview", get(ink::preview))
        .route("/api/v1/ink/{id}/cover", get(ink::cover))
        .route(
            "/api/v1/ink/{id}/pdf",
            get(ink::get_pdf)
                .put(ink::put_pdf)
                .layer(DefaultBodyLimit::max(ink::MAX_PDF)),
        )
        .merge(extra)
        // Слои выполняются снизу вверх: сначала сессия, потом техработы
        // (им нужно знать, owner ли пришёл).
        .layer(middleware::from_fn_with_state(
            state.clone(),
            platform::maintenance_layer,
        ))
        .layer(middleware::from_fn_with_state(
            state.clone(),
            auth::session_layer,
        ))
        .layer(middleware::from_fn_with_state(
            state.clone(),
            notifications::errors_layer,
        ))
        .layer(middleware::from_fn_with_state(
            state.clone(),
            auth::cookie_domain_layer,
        ))
        .with_state(state)
        .layer(middleware::map_response(security_headers))
        .layer(middleware::from_fn(move |request, next| {
            request_timeout(limits, request, next)
        }))
        .layer(TraceLayer::new_for_http())
}

/// Сколько сервер ждёт ответа на обычный запрос.
const REQUEST_TIMEOUT: Duration = Duration::from_secs(30);
/// Загрузка файла проекта (до 25 МБ) на медленной сети идёт дольше 30 секунд:
/// с телефона на 1 Мбит/с — больше трёх минут.
const UPLOAD_TIMEOUT: Duration = Duration::from_secs(5 * 60);

/// Загрузка файла проекта (`POST /api/v1/projects/{id}/files`), исходного PDF тетради
/// (`PUT /api/v1/ink/{id}/pdf`), страницы со штрихами или куска файла «Диска»: по слабой сети
/// это дольше 30 секунд.
fn is_file_upload(method: &axum::http::Method, path: &str) -> bool {
    let one = |prefix: &str, suffix: &str| {
        path.strip_prefix(prefix)
            .and_then(|rest| rest.strip_suffix(suffix))
            .is_some_and(|id| !id.is_empty() && !id.contains('/'))
    };
    (method == axum::http::Method::POST && one("/api/v1/projects/", "/files"))
        || (method == axum::http::Method::PUT
            && (one("/api/v1/ink/", "/pdf")
                || one("/api/v1/drive/uploads/", "")
                || path
                    .strip_prefix("/api/v1/ink/")
                    .is_some_and(|rest| rest.contains("/pages/") || rest.contains("/files/"))))
}

/// Запас сверх предела одного AI-вызова: разбор ответа, запись результата в базу.
const AI_MARGIN: Duration = Duration::from_secs(30);

/// Пределы времени на запрос.
#[derive(Clone, Copy, Debug)]
struct Limits {
    /// обычный запрос
    plain: Duration,
    /// загрузка файла проекта
    upload: Duration,
    /// запрос, который ждёт ответа модели
    ai: Duration,
}

impl Limits {
    /// `ai_call` — предел одного AI-вызова в шлюзе (`QUBITE_AI_TIMEOUT_SECS`). Запрос ждёт
    /// дольше него, иначе ответ модели между 30-й и 60-й секундой некому было бы вернуть.
    /// При 60 с это 90 с — меньше 100 с, после которых соединение рвёт Cloudflare.
    fn new(ai_call: Duration) -> Self {
        Self {
            plain: REQUEST_TIMEOUT,
            upload: UPLOAD_TIMEOUT,
            ai: (ai_call + AI_MARGIN).max(REQUEST_TIMEOUT),
        }
    }
}

/// Запросы, обработчик которых прямо в себе ждёт ответа модели: реплика репетитора, урок,
/// разбор мысли, разговор с агентом, проба модели в Console. Только `POST` — чтение быстрое.
const AI_PATHS: [&str; 12] = [
    "/api/command/",
    "/api/v1/english/",
    "/api/v1/agent/",
    "/api/v1/inbox",
    "/api/owner/ai/",
    "/api/ai/",
    // «Предложить подузлы» mind map (D-1008): ждёт модель, как остальные AI-вызовы.
    "/api/v1/docs/mindmap/suggest",
    // Рисование: вопрос про обведённое, чтение почерка, расшифровка урока, разбор порядка.
    "/api/v1/ink/ask",
    "/api/v1/ink/think",
    "/api/v1/ink/listen",
    "/api/v1/ink/image",
    "/api/v1/ink/tidy/run",
];

fn waits_for_ai(method: &axum::http::Method, path: &str) -> bool {
    method == axum::http::Method::POST && AI_PATHS.iter().any(|prefix| path.starts_with(prefix))
}

/// Предел времени на запрос: дольше — ответ 408. Одновременных загрузок файлов
/// не больше четырёх ([`AppState::project_uploads`]), поэтому долгий предел для них
/// не даёт занять сервер.
///
/// Запрос к AI идёт отдельной задачей: если человек закрыл страницу или вышло время, задача
/// всё равно доходит до конца — вызов получает настоящий итог, резерв денег закрывается,
/// реплика сохраняется. Раньше отмена запроса бросала вызов в состоянии «отправляется»,
/// и восстановление помечало его «неизвестно» с удержанным резервом (ревью 12.11, №10).
async fn request_timeout(
    limits: Limits,
    request: axum::extract::Request,
    next: middleware::Next,
) -> axum::response::Response {
    let method = request.method();
    let path = request.uri().path();
    if waits_for_ai(method, path) {
        let work = tokio::spawn(next.run(request));
        return match tokio::time::timeout(limits.ai, work).await {
            Ok(Ok(response)) => response,
            Ok(Err(_)) => StatusCode::INTERNAL_SERVER_ERROR.into_response(),
            Err(_) => StatusCode::REQUEST_TIMEOUT.into_response(),
        };
    }
    let limit = if is_file_upload(method, path) {
        limits.upload
    } else {
        limits.plain
    };
    match tokio::time::timeout(limit, next.run(request)).await {
        Ok(response) => response,
        Err(_) => StatusCode::REQUEST_TIMEOUT.into_response(),
    }
}

/// Заголовки безопасности на каждый ответ (SEC-001, D-545): браузер не угадывает
/// тип содержимого (`nosniff`), ответы сервера не встраиваются в чужие сайты
/// (защита от «невидимой кнопки»), адрес запроса не уходит другим сайтам.
/// Свои заголовки обработчика (например, `Content-Security-Policy` у файла
/// проекта) не перезаписываются.
async fn security_headers(mut response: axum::response::Response) -> axum::response::Response {
    use axum::http::{HeaderValue, header};
    let headers = response.headers_mut();
    for (name, value) in [
        (header::X_CONTENT_TYPE_OPTIONS, "nosniff"),
        (header::X_FRAME_OPTIONS, "SAMEORIGIN"),
        (header::REFERRER_POLICY, "same-origin"),
    ] {
        headers
            .entry(name)
            .or_insert(HeaderValue::from_static(value));
    }
    response
}

#[derive(Debug, Serialize, ToSchema)]
pub struct Health {
    /// Всегда `ok`, если процесс отвечает.
    status: &'static str,
    /// Версия Qubite.
    version: &'static str,
    /// Коммит, время выкладки, откат (OPS-007).
    deploy: deploy::Deploy,
}

/// Жив ли процесс сервера. Не обращается к базе.
#[utoipa::path(get, path = "/api/health", tag = "system",
    responses((status = 200, description = "Сервер отвечает", body = Health)))]
async fn health(State(state): State<AppState>) -> Json<Health> {
    Json(Health {
        status: "ok",
        version: qubite_kernel::VERSION,
        deploy: deploy::load(&state.deploy_file).await,
    })
}

#[derive(Debug, Serialize, ToSchema)]
pub struct Readiness {
    /// `ready` или `not_ready`.
    status: &'static str,
    /// `ok` или `unavailable`.
    database: &'static str,
    /// Номер последней применённой миграции.
    schema_version: Option<i64>,
    /// Версия Qubite.
    version: &'static str,
    /// Коммит, время выкладки, откат (OPS-007).
    deploy: deploy::Deploy,
}

/// Готов ли сервер обслуживать запросы: отвечает ли база и применены ли миграции.
#[utoipa::path(get, path = "/api/ready", tag = "system",
    responses(
        (status = 200, description = "Готов", body = Readiness),
        (status = 503, description = "База недоступна или схема не создана", body = Readiness)
    ))]
async fn ready(State(state): State<AppState>) -> impl IntoResponse {
    let version = qubite_kernel::VERSION;
    let deploy = deploy::load(&state.deploy_file).await;
    match state.db.schema_version().await {
        Ok(Some(schema)) => (
            StatusCode::OK,
            Json(Readiness {
                status: "ready",
                database: "ok",
                schema_version: Some(schema),
                version,
                deploy,
            }),
        ),
        Ok(None) => (
            StatusCode::SERVICE_UNAVAILABLE,
            Json(Readiness {
                status: "not_ready",
                database: "ok",
                schema_version: None,
                version,
                deploy,
            }),
        ),
        Err(error) => {
            tracing::warn!(%error, "проверка готовности: база недоступна");
            (
                StatusCode::SERVICE_UNAVAILABLE,
                Json(Readiness {
                    status: "not_ready",
                    database: "unavailable",
                    schema_version: None,
                    version,
                    deploy,
                }),
            )
        }
    }
}

async fn openapi() -> Json<utoipa::openapi::OpenApi> {
    Json(ApiDoc::openapi())
}

/// Описание API в виде отформатированного JSON (для `qubite openapi`).
pub fn openapi_json() -> String {
    ApiDoc::openapi()
        .to_pretty_json()
        .expect("описание API всегда сериализуется")
}

#[cfg(test)]
mod timeout_tests {
    use super::{Limits, is_file_upload, request_timeout, waits_for_ai};
    use axum::{
        Router,
        http::{Method, StatusCode},
        middleware,
        routing::post,
    };
    use std::{
        sync::{
            Arc,
            atomic::{AtomicU32, Ordering},
        },
        time::Duration,
    };

    #[test]
    fn ai_request_outlives_one_ai_call() {
        // по умолчанию AI-вызов ждёт 60 с — запрос к нему ждёт дольше, но меньше 100 с Cloudflare
        let limits = Limits::new(Duration::from_secs(60));
        assert_eq!(limits.ai, Duration::from_secs(90));
        assert!(limits.ai > Duration::from_secs(60));
        assert_eq!(limits.plain, Duration::from_secs(30));
        // короткий AI-предел не делает AI-запрос короче обычного
        assert_eq!(
            Limits::new(Duration::from_secs(1)).ai,
            limits.plain.max(Duration::from_secs(31))
        );
    }

    #[test]
    fn only_posts_to_ai_modules_wait_for_ai() {
        assert!(waits_for_ai(&Method::POST, "/api/v1/english/turn"));
        assert!(waits_for_ai(&Method::POST, "/api/v1/english/lessons/a/ask"));
        assert!(waits_for_ai(&Method::POST, "/api/v1/agent/chat"));
        assert!(waits_for_ai(&Method::POST, "/api/v1/inbox"));
        assert!(waits_for_ai(&Method::POST, "/api/v1/inbox/voice"));
        assert!(waits_for_ai(&Method::POST, "/api/v1/docs/mindmap/suggest"));
        assert!(waits_for_ai(&Method::POST, "/api/v1/ink/ask"));
        assert!(!waits_for_ai(&Method::POST, "/api/v1/docs/abc/y"));
        assert!(!waits_for_ai(&Method::GET, "/api/v1/english/turn"));
        assert!(!waits_for_ai(&Method::POST, "/api/v1/sync/push"));
        assert!(!waits_for_ai(&Method::POST, "/api/auth/login"));
    }

    /// Сервер с медленным обработчиком: обычный предел 50 мс, AI — 400 мс.
    async fn slow_server(work: Duration, done: Arc<AtomicU32>) -> String {
        let limits = Limits {
            plain: Duration::from_millis(50),
            upload: Duration::from_millis(50),
            ai: Duration::from_millis(400),
        };
        let slow = move || {
            let done = done.clone();
            async move {
                tokio::time::sleep(work).await;
                done.fetch_add(1, Ordering::SeqCst);
                "ok"
            }
        };
        let app = Router::new()
            .route("/api/v1/english/turn", post(slow.clone()))
            .route("/api/v1/planner/slow", post(slow))
            .layer(middleware::from_fn(move |request, next| {
                request_timeout(limits, request, next)
            }));
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let address = listener.local_addr().unwrap();
        tokio::spawn(async move { axum::serve(listener, app).await.unwrap() });
        format!("http://{address}")
    }

    #[tokio::test]
    async fn ai_request_gets_answer_after_plain_limit() {
        let done = Arc::new(AtomicU32::new(0));
        let base = slow_server(Duration::from_millis(150), done.clone()).await;
        let http = qubite_testkit::http_client();
        // ответ модели пришёл позже обычного предела — запрос к AI его дождался
        let ai = http
            .post(format!("{base}/api/v1/english/turn"))
            .send()
            .await
            .unwrap();
        assert_eq!(ai.status(), StatusCode::OK);
        // обычный запрос за то же время обрывается
        let plain = http
            .post(format!("{base}/api/v1/planner/slow"))
            .send()
            .await
            .unwrap();
        assert_eq!(plain.status(), StatusCode::REQUEST_TIMEOUT);
        assert_eq!(done.load(Ordering::SeqCst), 1);
    }

    #[tokio::test]
    async fn ai_work_finishes_even_when_request_gave_up() {
        let done = Arc::new(AtomicU32::new(0));
        let base = slow_server(Duration::from_millis(700), done.clone()).await;
        let late = qubite_testkit::http_client()
            .post(format!("{base}/api/v1/english/turn"))
            .send()
            .await
            .unwrap();
        assert_eq!(late.status(), StatusCode::REQUEST_TIMEOUT);
        assert_eq!(done.load(Ordering::SeqCst), 0);
        // запрос уже получил 408, а работа дошла до конца: итог вызова записан
        tokio::time::sleep(Duration::from_millis(600)).await;
        assert_eq!(done.load(Ordering::SeqCst), 1);
    }

    #[test]
    fn only_project_file_upload_gets_long_timeout() {
        let id = "01a1c6d7-412d-73ea-ad99-107b57c9494a";
        assert!(is_file_upload(
            &Method::POST,
            &format!("/api/v1/projects/{id}/files")
        ));
        assert!(!is_file_upload(
            &Method::GET,
            &format!("/api/v1/projects/{id}/files")
        ));
        // Кусок файла «Диска».
        let upload = format!("/api/v1/drive/uploads/{id}");
        assert!(is_file_upload(&Method::PUT, &upload));
        assert!(!is_file_upload(&Method::GET, &upload));
        assert!(!is_file_upload(
            &Method::POST,
            &format!("/api/v1/projects/{id}/files/a.txt")
        ));
        assert!(is_file_upload(&Method::PUT, "/api/v1/ink/1/pdf"));
        assert!(is_file_upload(&Method::PUT, "/api/v1/ink/1/pages/2"));
        assert!(!is_file_upload(&Method::GET, "/api/v1/ink/1/pdf"));
        assert!(!is_file_upload(&Method::POST, "/api/v1/projects//files"));
        assert!(!is_file_upload(&Method::POST, "/api/v1/projects/a/b/files"));
        assert!(!is_file_upload(&Method::POST, "/api/v1/inbox/voice"));
    }
}
