//! Безопасный поиск по «Диску» для агента по прямой просьбе владельца.
//!
//! [`find`] отвечает короткой сводкой: сначала файлы, у которых слова вопроса есть в
//! названии, затем текстовые файлы, где эти слова встречаются в прочитанном начале.
//! Читается только ограниченный кусок файла; чужие и лежащие в корзине файлы в выборку
//! не попадают; секретные имена и ключи отбрасываются, а текст вычёркивается по тем же
//! правилам, что и в папке агента ([`qubite_agent::files::redact`]).
//!
//! Снаружи (Command, Нейт) поиск запускается только по явной просьбе человека про
//! «Диск» или файлы. Сетевых запросов наружу здесь нет: только база и хранилище «Диска».

use std::collections::HashSet;

use qubite_agent::files::redact;
use qubite_objects::Sha256;
use qubite_policy::Read;
use sqlx::PgConnection;
use uuid::Uuid;

use super::{MODULE, db_error, store::Place};
use crate::{
    AppState,
    auth::{ApiError, Authenticated},
    modules::authorize,
};

/// Сколько значимых слов вопроса учитываем.
const MAX_TERMS: usize = 6;
/// Сколько файлов показываем в ответе (как в поиске по тетрадям агента).
const MAX_RESULTS: usize = 4;
/// Сколько файлов максимум открываем и читаем за один поиск.
const MAX_CANDIDATES: usize = 24;
/// Сколько байт читаем из начала файла (строго меньше лимита `drive.read` агента).
const MAX_FRAGMENT: usize = 8 * 1024;
/// Сколько знаков выдержки показываем из одной строки.
const MAX_SNIPPET: usize = 280;
/// Сколько знаков всего в ответе.
const MAX_ANSWER: usize = 4000;

/// Текстовые типы, которые разрешено читать (как в `qubite-agent/src/drive.rs`).
const TEXT_MIMES: &[&str] = &[
    "application/json",
    "application/xml",
    "application/javascript",
    "application/x-javascript",
    "application/typescript",
    "application/yaml",
    "application/x-yaml",
    "application/toml",
    "application/sql",
    "application/x-sh",
    "image/svg+xml",
];

/// Расширения текстовых файлов (как в `qubite-agent/src/drive.rs`).
const TEXT_EXTS: &[&str] = &[
    "txt", "md", "markdown", "json", "jsonl", "csv", "tsv", "xml", "yaml", "yml", "toml", "ini",
    "conf", "cfg", "log", "rs", "ts", "tsx", "js", "jsx", "mjs", "cjs", "py", "kt", "kts", "java",
    "c", "cc", "cpp", "h", "hpp", "go", "sh", "bash", "zsh", "sql", "html", "htm", "css", "scss",
    "svg", "tex",
];

/// Слова вопроса, которые не помогают искать файл.
const STOP_WORDS: &[&str] = &[
    "найди",
    "найти",
    "поищи",
    "ищи",
    "посмотри",
    "покажи",
    "прочти",
    "прочитай",
    "перескажи",
    "расскажи",
    "суммируй",
    "открой",
    "дай",
    "подскажи",
    "помоги",
    "что",
    "где",
    "какой",
    "какая",
    "какое",
    "какие",
    "как",
    "есть",
    "ли",
    "про",
    "на",
    "в",
    "во",
    "и",
    "по",
    "с",
    "со",
    "из",
    "для",
    "у",
    "о",
    "об",
    "мне",
    "мой",
    "моя",
    "мое",
    "мои",
    "моих",
    "мою",
    "наш",
    "наша",
    "наши",
    "это",
    "там",
    "тут",
    "все",
    "всех",
    "нужно",
    "хочу",
    "может",
    "быть",
    "или",
    "но",
    "а",
    "же",
    "не",
    "ни",
    "то",
    "этот",
    "эта",
    "эти",
    "содержимое",
    "информация",
    "информацию",
    "данные",
    "текст",
    "тексте",
    "файл",
    "файла",
    "файле",
    "файлы",
    "файлов",
    "файлами",
    "файлах",
    "диск",
    "диска",
    "диске",
    "диску",
    "папка",
    "папке",
    "папки",
    "пожалуйста",
    "find",
    "file",
    "files",
    "disk",
    "drive",
    "show",
    "read",
    "the",
    "about",
    "please",
    "text",
];

/// Строка `drive_items`, которую можно попробовать прочитать.
#[derive(sqlx::FromRow)]
struct Candidate {
    id: Uuid,
    name: String,
    mime: String,
    size: i64,
    sha256: Option<Vec<u8>>,
}

/// Короткий результат по одному файлу.
struct Found {
    name: String,
    detail: String,
}

/// Найти на «Диске» файлы по вопросу и вернуть агенту короткую выдержку.
///
/// Доступ проверяется Policy Gate (`drive.read`) до любых запросов; выборка всегда
/// ограничена `owner_id` сессии и `trashed_at IS NULL`. Пользовательские строки идут
/// только в bind-параметры SQL; пути из имён файлов нигде не открываются.
pub(crate) async fn find(
    state: &AppState,
    conn: &mut PgConnection,
    session: &Authenticated,
    question: &str,
) -> Result<String, ApiError> {
    authorize::<Read>(state, session, MODULE).await?;
    let terms = terms(question);
    if terms.is_empty() {
        return Ok("Уточни, что искать на Диске.".into());
    }
    let patterns = patterns(&terms);
    let account = session.0.account_id;

    let name_hits: Vec<Candidate> = sqlx::query_as(
        "SELECT i.id, i.name, i.mime, i.size, i.sha256 \
         FROM drive_items i \
         WHERE i.owner_id = $1 AND i.trashed_at IS NULL AND i.kind = 'file' \
           AND i.sha256 IS NOT NULL \
           AND EXISTS ( \
               SELECT 1 FROM unnest($2::text[]) AS t(term) \
               WHERE position(t.term IN replace(lower(i.name), 'ё', 'е')) > 0 \
           ) \
         ORDER BY i.updated_at DESC, i.id \
         LIMIT $3",
    )
    .bind(account)
    .bind(patterns.clone())
    .bind(i64::try_from(MAX_RESULTS * 3).unwrap_or(12))
    .fetch_all(&mut *conn)
    .await
    .map_err(db_error)?;

    let text_mimes: Vec<String> = TEXT_MIMES.iter().map(|value| (*value).to_owned()).collect();
    let text_exts: Vec<String> = TEXT_EXTS.iter().map(|ext| format!(".{ext}")).collect();
    let recent: Vec<Candidate> = sqlx::query_as(
        "SELECT i.id, i.name, i.mime, i.size, i.sha256 \
         FROM drive_items i \
         WHERE i.owner_id = $1 AND i.trashed_at IS NULL AND i.kind = 'file' \
           AND i.sha256 IS NOT NULL \
           AND (lower(i.mime) LIKE 'text/%' \
                OR lower(i.mime) = ANY($2::text[]) \
                OR EXISTS ( \
                    SELECT 1 FROM unnest($3::text[]) AS e(ext) \
                    WHERE lower(i.name) LIKE '%' || e.ext \
                )) \
         ORDER BY i.updated_at DESC, i.id \
         LIMIT $4",
    )
    .bind(account)
    .bind(text_mimes)
    .bind(text_exts)
    .bind(i64::try_from(MAX_CANDIDATES).unwrap_or(24))
    .fetch_all(&mut *conn)
    .await
    .map_err(db_error)?;

    let mut found: Vec<Found> = Vec::new();
    let mut seen: HashSet<Uuid> = HashSet::new();
    let mut reads = 0usize;

    for row in name_hits {
        if found.len() >= MAX_RESULTS {
            break;
        }
        if !seen.insert(row.id) || is_secret_name(&row.name) {
            continue;
        }
        let detail = if is_text_readable(&row.mime, &row.name) {
            if reads >= MAX_CANDIDATES {
                "лимит чтения исчерпан".to_owned()
            } else {
                reads += 1;
                match read_fragment(state, &row).await {
                    Some(text) if looks_secret_text(&text) => continue,
                    Some(text) => match term_line(&text, &patterns) {
                        Some((line, excerpt)) => format!("строка {line} — {excerpt}"),
                        None => match first_line(&text) {
                            Some(excerpt) => format!("начало: {excerpt}"),
                            None => "текст пустой".to_owned(),
                        },
                    },
                    None => "не удалось прочитать текст".to_owned(),
                }
            }
        } else {
            "файл не текстовый — показано только название".to_owned()
        };
        found.push(Found {
            name: row.name,
            detail,
        });
    }

    for row in recent {
        if found.len() >= MAX_RESULTS || reads >= MAX_CANDIDATES {
            break;
        }
        if seen.contains(&row.id)
            || is_secret_name(&row.name)
            || !is_text_readable(&row.mime, &row.name)
        {
            continue;
        }
        reads += 1;
        let Some(text) = read_fragment(state, &row).await else {
            continue;
        };
        if looks_secret_text(&text) {
            continue;
        }
        if let Some((line, excerpt)) = term_line(&text, &patterns) {
            seen.insert(row.id);
            found.push(Found {
                name: row.name,
                detail: format!("строка {line} — {excerpt}"),
            });
        }
    }

    if found.is_empty() {
        return Ok("На Диске совпадений нет.".into());
    }

    let mut out = String::from(
        "Файлы на Диске (только свои и не из корзины). Назови имя файла и покажи только \
         короткую выдержку, не выдумывай остальное.\n",
    );
    for item in found {
        out.push_str(&format!("«{}» — {}\n", item.name, item.detail));
    }
    let (safe, _) = redact(&out);
    Ok(clip_chars(&safe, MAX_ANSWER))
}

/// Прочитать только начало файла из хранилища «Диска».
async fn read_fragment(state: &AppState, row: &Candidate) -> Option<String> {
    let bytes = row.sha256.as_deref()?;
    let sha: [u8; 32] = bytes.try_into().ok()?;
    let size = u64::try_from(row.size.max(0)).ok()?;
    if size == 0 {
        return Some(String::new());
    }
    let end = size.min(u64::try_from(MAX_FRAGMENT).ok()?);
    let place = Place::whole(Sha256(sha));
    let opened = state.drive.store.open(place, Some(0..end)).await.ok()?;
    let body = axum::body::to_bytes(opened.body, MAX_FRAGMENT.saturating_add(1))
        .await
        .ok()?;
    Some(decode_text(&body))
}

/// Декодировать прочитанный кусок; обрезанный на границе UTF-8 хвост отбросить.
fn decode_text(bytes: &[u8]) -> String {
    let mut end = bytes.len();
    let mut trimmed = 0;
    while end > 0 && trimmed < 3 && std::str::from_utf8(&bytes[..end]).is_err() {
        end -= 1;
        trimmed += 1;
    }
    String::from_utf8_lossy(&bytes[..end]).into_owned()
}

/// Значимые слова вопроса: без командных слов, в нижнем регистре, без `ё`, до [`MAX_TERMS`].
fn terms(question: &str) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    for raw in question.split(|c: char| !c.is_alphanumeric()) {
        let word = fold(raw);
        if word.chars().count() < 3 || STOP_WORDS.contains(&word.as_str()) {
            continue;
        }
        if !out.contains(&word) {
            out.push(word);
        }
        if out.len() >= MAX_TERMS {
            break;
        }
    }
    out
}

/// Шаблоны для поиска: слово целиком и его основа из 5 знаков (для падежей).
fn patterns(terms: &[String]) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    for term in terms {
        let folded = fold(term);
        if folded.is_empty() {
            continue;
        }
        if !out.contains(&folded) {
            out.push(folded.clone());
        }
        let chars: Vec<char> = folded.chars().collect();
        if chars.len() > 5 {
            let stem: String = chars.iter().take(5).collect();
            if !out.contains(&stem) {
                out.push(stem);
            }
        }
    }
    out
}

fn fold(text: &str) -> String {
    text.to_lowercase().replace('ё', "е")
}

/// Секретные имена и файлы ключей не открываем и не показываем.
fn is_secret_name(name: &str) -> bool {
    let lower = name.trim().to_lowercase();
    if lower.is_empty() {
        return true;
    }
    if lower == ".env"
        || lower.starts_with(".env.")
        || lower.ends_with(".env")
        || lower.starts_with("id_rsa")
        || lower.starts_with("id_ed25519")
        || lower.starts_with("id_ecdsa")
        || lower.starts_with("id_dsa")
    {
        return true;
    }
    if let Some((_, ext)) = lower.rsplit_once('.')
        && matches!(
            ext,
            "env"
                | "pem"
                | "key"
                | "p12"
                | "pfx"
                | "jks"
                | "keystore"
                | "kdbx"
                | "gpg"
                | "ppk"
                | "ovpn"
        )
    {
        return true;
    }
    lower
        .split(|c: char| !c.is_alphanumeric())
        .filter(|word| !word.is_empty())
        .any(|word| {
            matches!(
                word,
                "key"
                    | "keys"
                    | "secret"
                    | "secrets"
                    | "password"
                    | "passwords"
                    | "passwd"
                    | "credential"
                    | "credentials"
                    | "token"
                    | "tokens"
                    | "private"
                    | "htpasswd"
                    | "pgpass"
                    | "netrc"
                    | "npmrc"
                    | "pypirc"
            ) || word.starts_with("парол")
                || word.starts_with("секрет")
                || word.starts_with("токен")
                || word.starts_with("ключ")
        })
}

/// В файле с закрытым ключом или секретом не читаем даже название.
fn looks_secret_text(text: &str) -> bool {
    let upper = text.to_ascii_uppercase();
    (upper.contains("-----BEGIN ") && upper.contains("PRIVATE KEY-----"))
        || upper.contains("AWS_SECRET_ACCESS_KEY")
        || upper.contains("SSH_PRIVATE_KEY")
}

/// Можно ли читать файл как текст (тот же список, что у `drive.read` агента).
fn is_text_readable(mime: &str, name: &str) -> bool {
    let mime = mime.trim().to_ascii_lowercase();
    if mime.starts_with("text/") || TEXT_MIMES.contains(&mime.as_str()) {
        return true;
    }
    let ext = name
        .rsplit_once('.')
        .map(|(_, ext)| ext.to_ascii_lowercase())
        .unwrap_or_default();
    TEXT_EXTS.contains(&ext.as_str())
}

/// Первая строка с любым из шаблонов: номер и безопасная выдержка.
fn term_line(text: &str, patterns: &[String]) -> Option<(usize, String)> {
    for (index, raw) in text.lines().enumerate() {
        let line = collapse(raw);
        if line.is_empty() {
            continue;
        }
        let folded = fold(&line);
        if patterns.iter().any(|pattern| folded.contains(pattern)) {
            return Some((index + 1, clip_chars(&line, MAX_SNIPPET)));
        }
    }
    None
}

fn first_line(text: &str) -> Option<String> {
    text.lines()
        .map(collapse)
        .find(|line| !line.is_empty())
        .map(|line| clip_chars(&line, MAX_SNIPPET))
}

fn collapse(line: &str) -> String {
    let cleaned: String = line
        .chars()
        .map(|c| if c.is_control() { ' ' } else { c })
        .collect();
    cleaned.split_whitespace().collect::<Vec<_>>().join(" ")
}

fn clip_chars(text: &str, max: usize) -> String {
    if text.chars().count() <= max {
        return text.to_owned();
    }
    let mut out: String = text.chars().take(max.saturating_sub(1)).collect();
    out.push('…');
    out
}

#[cfg(test)]
mod tests {
    use std::{path::Path, sync::Arc, time::Duration};

    use qubite_auth::{ClientInfo, Passwords, ResolvedSession, accounts::NewAccount};
    use qubite_testkit::TestDb;
    use sha2::{Digest, Sha256 as Hasher};
    use sqlx::PgPool;

    use super::*;
    use crate::{auth::AuthSettings, drive::Drive};

    #[test]
    fn terms_keep_meaningful_words_and_drop_command_words() {
        assert_eq!(
            terms("Найди на Диске файл про конспект и закон Ома"),
            vec!["конспект", "закон", "ома"]
        );
        assert!(terms("покажи файл на диске").is_empty());
        assert_eq!(terms("Найди отчёт"), vec!["отчет"]);
    }

    #[test]
    fn patterns_handle_russian_inflections() {
        let patterns = patterns(&terms("про физике"));
        assert!(patterns.iter().any(|p| p == "физик"), "{patterns:?}");
        assert!(term_line("§1. Физика: электричество", &patterns).is_some());
        assert_eq!(
            term_line("Закон Ома\n  физика 8 класс ", &patterns),
            Some((2, "физика 8 класс".into()))
        );
        assert!(term_line("Закон Ома\n  электричество 8 класс ", &patterns).is_none());
    }

    #[test]
    fn secret_names_and_keys_are_rejected() {
        for bad in [
            ".env",
            ".env.local",
            "id_rsa",
            "id_ed25519.pub",
            "server.pem",
            "server.key",
            "пароли.txt",
            "секреты.md",
            "api_key.txt",
            "my tokens.json",
            "credentials.json",
            "vault.kdbx",
        ] {
            assert!(is_secret_name(bad), "{bad:?}");
        }
        for good in ["конспект.md", "закон Ома.txt", "notes.json", "keyboard.md"] {
            assert!(!is_secret_name(good), "{good:?}");
        }
        assert!(looks_secret_text("-----BEGIN RSA PRIVATE KEY-----\nabc"));
        assert!(!looks_secret_text("обычный текст про закон Ома"));
    }

    #[test]
    fn text_readability_matches_agent_whitelist() {
        assert!(is_text_readable("text/plain", "a.bin"));
        assert!(is_text_readable("application/json", "data"));
        assert!(is_text_readable("application/octet-stream", "notes.md"));
        assert!(is_text_readable("", "main.rs"));
        assert!(!is_text_readable("image/jpeg", "photo.jpg"));
        assert!(!is_text_readable("application/pdf", "book.pdf"));
        assert!(!is_text_readable("video/mp4", "clip.mp4"));
    }

    #[test]
    fn snippets_are_collapsed_and_clipped() {
        let long = format!("{} искомое", "a".repeat(1000));
        let patterns = vec!["искомое".to_owned()];
        let (_, snippet) = term_line(&long, &patterns).unwrap();
        assert!(snippet.chars().count() <= MAX_SNIPPET);
        assert!(snippet.ends_with('…'));
        assert_eq!(collapse("  первая\tстрока\nконец "), "первая строка конец");
        let mut bytes = vec![b'a'; MAX_FRAGMENT - 1];
        bytes.push(0xd0);
        let text = decode_text(&bytes);
        assert_eq!(text.chars().count(), MAX_FRAGMENT - 1);
    }

    struct Setup {
        test_db: TestDb,
        state: AppState,
        root: std::path::PathBuf,
        owner: Uuid,
        other: Uuid,
        session: Authenticated,
    }

    async fn account(pool: &PgPool, email: &str, with_drive: bool) -> Uuid {
        let id = qubite_auth::accounts::create(
            pool,
            &Passwords::default(),
            NewAccount {
                email,
                display_name: "",
                password: "пароль для теста",
                email_verified: true,
            },
            None,
        )
        .await
        .unwrap()
        .id;
        if with_drive {
            sqlx::query(
                "INSERT INTO module_grants (id, account_id, module_id, can_read, can_write) \
                 VALUES ($1, $2, 'drive', true, true)",
            )
            .bind(Uuid::now_v7())
            .bind(id)
            .execute(pool)
            .await
            .unwrap();
        }
        id
    }

    async fn session_for(pool: &PgPool, account: Uuid, email: &str) -> Authenticated {
        let mut conn = pool.acquire().await.unwrap();
        let issued = qubite_auth::sessions::create(
            &mut conn,
            account,
            &ClientInfo::default(),
            Duration::from_secs(3600),
        )
        .await
        .unwrap();
        Authenticated(Arc::new(ResolvedSession {
            id: issued.id,
            account_id: account,
            email: email.to_owned(),
            display_name: String::new(),
            is_owner: false,
            kind: "web".to_owned(),
            csrf_hash: vec![0u8; 32],
            expires_at: issued.expires_at,
            extended: false,
        }))
    }

    impl Setup {
        async fn new() -> Self {
            let (test_db, db) = TestDb::migrated().await;
            let pool = db.pool();
            let owner = account(pool, "lookup-owner@example.com", true).await;
            let other = account(pool, "lookup-other@example.com", true).await;
            let session = session_for(pool, owner, "lookup-owner@example.com").await;
            let root = std::env::temp_dir().join(format!("qubite-drive-lookup-{}", Uuid::now_v7()));
            let state =
                AppState::with_auth(db, AuthSettings::default()).with_drive(Drive::local(&root));
            Self {
                test_db,
                state,
                root,
                owner,
                other,
                session,
            }
        }

        async fn finish(self) {
            let _ = tokio::fs::remove_dir_all(&self.root).await;
            self.test_db.drop_db().await;
        }
    }

    async fn seed(
        state: &AppState,
        root: &Path,
        owner: Uuid,
        name: &str,
        mime: &str,
        body: &[u8],
        trashed: bool,
    ) -> Uuid {
        let mut hasher = Hasher::new();
        hasher.update(body);
        let sha: [u8; 32] = hasher.finalize().into();
        let hex = hex::encode(sha);
        let path = root
            .join("files")
            .join("blobs")
            .join(&hex[..2])
            .join(&hex[2..4])
            .join(&hex);
        if let Some(dir) = path.parent() {
            tokio::fs::create_dir_all(dir).await.unwrap();
        }
        tokio::fs::write(&path, body).await.unwrap();
        let size = i64::try_from(body.len()).unwrap();
        sqlx::query(
            "INSERT INTO drive_blobs (sha256, size, look) VALUES ($1, $2, 'done') \
             ON CONFLICT (sha256) DO NOTHING",
        )
        .bind(sha.as_slice())
        .bind(size)
        .execute(state.db.pool())
        .await
        .unwrap();
        let id = Uuid::now_v7();
        if trashed {
            sqlx::query(
                "INSERT INTO drive_items \
                 (id, owner_id, parent_id, kind, name, sha256, size, mime, trashed_at, trashed_with) \
                 VALUES ($1, $2, NULL, 'file', $3, $4, $5, $6, now(), $1)",
            )
            .bind(id)
            .bind(owner)
            .bind(name)
            .bind(sha.as_slice())
            .bind(size)
            .bind(mime)
            .execute(state.db.pool())
            .await
            .unwrap();
        } else {
            sqlx::query(
                "INSERT INTO drive_items \
                 (id, owner_id, parent_id, kind, name, sha256, size, mime) \
                 VALUES ($1, $2, NULL, 'file', $3, $4, $5, $6)",
            )
            .bind(id)
            .bind(owner)
            .bind(name)
            .bind(sha.as_slice())
            .bind(size)
            .bind(mime)
            .execute(state.db.pool())
            .await
            .unwrap();
        }
        id
    }

    async fn run(setup: &Setup, question: &str) -> String {
        let mut conn = setup.state.db.pool().acquire().await.unwrap();
        find(&setup.state, &mut conn, &setup.session, question)
            .await
            .unwrap()
    }

    #[tokio::test]
    async fn finds_own_live_text_and_hides_foreign_trashed_and_secret() {
        let setup = Setup::new().await;
        seed(
            &setup.state,
            &setup.root,
            setup.owner,
            "конспект.md",
            "text/markdown",
            "Физика 8 класс\nЗакон Ома: напряжение равно току, умноженному на сопротивление"
                .as_bytes(),
            false,
        )
        .await;
        seed(
            &setup.state,
            &setup.root,
            setup.other,
            "чужой.md",
            "text/markdown",
            "Закон Ома и конспект".as_bytes(),
            false,
        )
        .await;
        seed(
            &setup.state,
            &setup.root,
            setup.owner,
            "в корзине.md",
            "text/markdown",
            "Закон Ома и конспект".as_bytes(),
            true,
        )
        .await;
        seed(
            &setup.state,
            &setup.root,
            setup.owner,
            ".env",
            "text/plain",
            concat!("OPENAI_API_KEY=", "sk-", "abcdefghijklmnop1234").as_bytes(),
            false,
        )
        .await;
        seed(
            &setup.state,
            &setup.root,
            setup.owner,
            "пароли.txt",
            "text/plain",
            "пароль от почты: hunter2".as_bytes(),
            false,
        )
        .await;
        seed(
            &setup.state,
            &setup.root,
            setup.owner,
            "закон.txt",
            "text/plain",
            "закон Ома — это пароль: hunter2".as_bytes(),
            false,
        )
        .await;
        seed(
            &setup.state,
            &setup.root,
            setup.owner,
            "фото.jpg",
            "image/jpeg",
            "закон Ома".as_bytes(),
            false,
        )
        .await;

        let answer = run(&setup, "Найди на Диске конспект про закон Ома").await;
        assert!(answer.contains("«конспект.md»"), "{answer}");
        assert!(answer.contains("Закон Ома"), "{answer}");
        assert!(answer.contains("«закон.txt»"), "{answer}");
        assert!(answer.contains("[вычеркнуто]"), "{answer}");
        for hidden in [
            "чужой.md",
            "в корзине.md",
            ".env",
            "пароли.txt",
            "фото.jpg",
            "hunter2",
            "sk-abcdefghijklmnop1234",
        ] {
            assert!(!answer.contains(hidden), "{hidden}: {answer}");
        }

        let secrets = run(&setup, "Найди на Диске файл секреты пароли api_key").await;
        assert!(!secrets.contains("пароли.txt"), "{secrets}");
        assert!(!secrets.contains(".env"), "{secrets}");
        assert!(!secrets.contains("hunter2"), "{secrets}");
        assert!(!secrets.contains("sk-"), "{secrets}");
        setup.finish().await;
    }

    #[tokio::test]
    async fn secret_files_are_never_returned_even_by_name() {
        let setup = Setup::new().await;
        seed(
            &setup.state,
            &setup.root,
            setup.owner,
            "секреты.txt",
            "text/plain",
            "пароль: qwerty".as_bytes(),
            false,
        )
        .await;
        seed(
            &setup.state,
            &setup.root,
            setup.owner,
            "api_key.md",
            "text/markdown",
            "ключ sk-aaaaaaaaaaaaaaaa".as_bytes(),
            false,
        )
        .await;
        let answer = run(&setup, "Найди на Диске секреты api_key").await;
        assert_eq!(answer, "На Диске совпадений нет.");
        let empty = run(&setup, "покажи файл на диске").await;
        assert_eq!(empty, "Уточни, что искать на Диске.");
        setup.finish().await;
    }

    #[tokio::test]
    async fn no_rights_returns_error_without_leaking() {
        let setup = Setup::new().await;
        let denied = account(setup.state.db.pool(), "lookup-denied@example.com", false).await;
        let session = session_for(setup.state.db.pool(), denied, "lookup-denied@example.com").await;
        seed(
            &setup.state,
            &setup.root,
            denied,
            "секретный-документ.md",
            "text/markdown",
            "закон Ома и пароль: hunter2".as_bytes(),
            false,
        )
        .await;
        let mut conn = setup.state.db.pool().acquire().await.unwrap();
        let error = find(&setup.state, &mut conn, &session, "закон Ома")
            .await
            .unwrap_err();
        assert_eq!(error.status, axum::http::StatusCode::FORBIDDEN);
        assert_eq!(error.code, "module_not_granted");
        assert!(!error.message.contains("закон"));
        assert!(!error.message.contains("секретный"));
        assert!(!error.message.contains("hunter2"));
        setup.finish().await;
    }

    #[tokio::test]
    async fn limits_the_fragment_and_number_of_files() {
        let setup = Setup::new().await;
        let mut tail = vec![b'a'; MAX_FRAGMENT];
        tail.extend_from_slice("искомоеслово".as_bytes());
        seed(
            &setup.state,
            &setup.root,
            setup.owner,
            "хвост.txt",
            "text/plain",
            &tail,
            false,
        )
        .await;
        let answer = run(&setup, "Найди на Диске искомоеслово").await;
        assert_eq!(answer, "На Диске совпадений нет.");

        for i in 0..8 {
            let name = format!("заметка {i}.txt");
            let body = format!("общий текст номер {i}");
            seed(
                &setup.state,
                &setup.root,
                setup.owner,
                &name,
                "text/plain",
                body.as_bytes(),
                false,
            )
            .await;
        }
        let answer = run(&setup, "Найди на Диске общий текст").await;
        assert_eq!(answer.matches("«заметка ").count(), MAX_RESULTS, "{answer}");
        assert!(answer.chars().count() <= MAX_ANSWER);
        setup.finish().await;
    }

    #[tokio::test]
    async fn questions_with_sql_and_paths_stay_plain_text() {
        let setup = Setup::new().await;
        seed(
            &setup.state,
            &setup.root,
            setup.owner,
            "закон.md",
            "text/markdown",
            "Закон Ома".as_bytes(),
            false,
        )
        .await;
        let answer = run(
            &setup,
            "Найди на Диске ../../etc/passwd'; DROP TABLE drive_items; --",
        )
        .await;
        assert_eq!(answer, "На Диске совпадений нет.");
        let count: i64 = sqlx::query_scalar(
            "SELECT count(*) FROM drive_items WHERE owner_id = $1 AND trashed_at IS NULL",
        )
        .bind(setup.owner)
        .fetch_one(setup.state.db.pool())
        .await
        .unwrap();
        assert_eq!(count, 1);
        let answer = run(&setup, "Найди на Диске закон").await;
        assert!(answer.contains("«закон.md»"), "{answer}");
        setup.finish().await;
    }
}
