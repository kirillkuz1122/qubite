//! Источники выбираются только по текущей реплике владельца. Найденный текст
//! не может инициировать второй поиск или вызвать инструмент.
use qubite_ai::Gateway;
use qubite_policy::{Authorized, ModuleId, Read, UseAi};
use sqlx::PgConnection;

use crate::{Result, Who, files::redact};

#[derive(Clone, Copy, Debug, PartialEq)]
pub enum Source {
    Web,
    Books,
    Drive,
    Releases,
}

fn has(text: &str, words: &[&str]) -> bool {
    words.iter().any(|w| text.contains(w))
}

const WEB: &[&str] = &[
    "найди в интернете",
    "поищи в интернете",
    "посмотри в интернете",
    "проверь в интернете",
    "найди в сети",
    "поищи в сети",
    "загугли",
    "в интернете найди",
    "в интернете поищи",
    "поиск в интернете",
    "поиск по интернету",
    "веб-поиск",
    "ищи в интернете",
];

fn homework(q: &str) -> bool {
    has(
        q,
        &[
            "что задали",
            "что задано",
            "какое дз",
            "какая домашк",
            "какое домашнее",
        ],
    ) || (q.contains('?')
        && (has(q, &["домашк", "домашнее задан"])
            || q.split(|c: char| !c.is_alphanumeric()).any(|w| w == "дз")))
}

pub fn source(text: &str) -> Option<Source> {
    let q = text.trim().to_lowercase();
    if WEB.iter().any(|w| q.starts_with(w)) {
        return Some(Source::Web);
    }
    if has(
        &q,
        &[
            "измени",
            "перемести",
            "переименуй",
            "в корзину",
            "создай",
            "удали",
            "запиши",
            "напомни",
            "сохрани",
        ],
    ) && !q.contains("изменилось")
        && !q.contains("изменения")
    {
        return None;
    }
    if has(
        &q,
        &["qubite", "кубит", "командной строк", "строк", "command"],
    ) && has(
        &q,
        &[
            "верси",
            "поменял",
            "изменил",
            "обновлен",
            "нового",
            "новой",
            "изменен",
        ],
    ) {
        return Some(Source::Releases);
    }
    let find = has(
        &q,
        &[
            "найди",
            "ищи",
            "поищи",
            "посмотри",
            "покажи",
            "прочти",
            "прочитай",
            "перескажи",
            "что в ",
            "где ",
            "поиск",
            "суммируй",
        ],
    );
    if homework(&q)
        || (find
            && has(
                &q,
                &["в тетрад", "по тетрад", "из тетрад", "в какой тетрад"],
            ))
    {
        return Some(Source::Books);
    }
    if find && has(&q, &["на диске", "с диска", "по диску", "файл"]) {
        return Some(Source::Drive);
    }
    None
}

fn public_query(text: &str) -> Option<String> {
    let lower = text.trim().to_lowercase();
    let query = WEB
        .iter()
        .find_map(|prefix| lower.strip_prefix(prefix))?
        .trim_start_matches([' ', ':', '—', ',']);
    if query.is_empty()
        || query.chars().count() > 240
        || query.contains(['@', '\n', '\r', '/', '\\', '='])
        || has(
            query,
            &[
                "парол",
                "ключ",
                "токен",
                "файл",
                "тетрад",
                "личн",
                "мою ",
                "мой ",
                "мои ",
                "секрет",
                "на диске",
                "телефон",
                "cookie",
                "bearer",
                "sk-",
            ],
        )
        || query.chars().filter(char::is_ascii_digit).count() >= 10
        || redact(query).1 != 0
    {
        return None;
    }
    Some(query.to_owned())
}

pub async fn web(ai: &Gateway, auth: &Authorized<UseAi>, question: &str) -> String {
    let Some(query) = public_query(question) else {
        return "Поиск не отправлен. Попроси короткий публичный запрос без личных данных.".into();
    };
    match ai.web_search(auth, &query).await {
        Some(result) if !result.trim().is_empty() => format!(
            "Интернет. Укажи ссылки на источники.\n{}",
            result.chars().take(3000).collect::<String>()
        ),
        _ => "Поиск в интернете недоступен или не дал результатов. Не придумывай ссылки.".into(),
    }
}

fn terms(q: &str) -> Vec<String> {
    let mut words: Vec<_> = q
        .split(|c: char| !c.is_alphanumeric())
        .filter(|w| {
            w.chars().count() >= 3
                && !has(
                    w,
                    &[
                        "тетрад",
                        "найди",
                        "поищи",
                        "посмотри",
                        "задал",
                        "задано",
                        "домаш",
                        "задан",
                        "покажи",
                        "прочит",
                        "какой",
                        "какая",
                        "моих",
                        "мои",
                        "мне",
                        "что",
                        "про",
                        "где",
                        "всех",
                    ],
                )
        })
        .take(6)
        .map(|w| w.chars().take(7).collect::<String>())
        .collect();
    if q.contains("физик") {
        words.extend(
            [
                "физик",
                "электрич",
                "закон ома",
                "механик",
                "оптик",
                "термодин",
            ]
            .map(str::to_owned),
        );
    }
    words
}

pub async fn books(conn: &mut PgConnection, who: &Who, question: &str) -> Result<String> {
    match qubite_policy::decide_in::<Read>(
        conn,
        &who.subject(),
        &ModuleId::new(crate::ink::MODULE)?,
    )
    .await
    {
        Ok(_) => (),
        Err(qubite_policy::Error::Denied(_)) => return Ok("Нет доступа к тетрадям.".into()),
        Err(e) => return Err(e.into()),
    }
    let q = question.to_lowercase();
    let words = terms(&q);
    let homework = homework(&q);
    if words.is_empty() && !homework {
        return Ok("Уточни, что искать в тетрадях.".into());
    }
    // Нумерация по всем живым листам до фильтрации. Слова OCR в lines
    // сохраняют порядок строк, даже если полнотекстовый индекс ещё не обновился.
    let rows: Vec<(String, i64, String)> = sqlx::query_as(
        "WITH pages AS (
             SELECT o.title, n.subject, o.updated_at, p.lines, p.text,
                    row_number() OVER(PARTITION BY o.id ORDER BY p.position,p.page_id) AS num
             FROM objects o JOIN ink_notebooks n ON n.object_id=o.id
             JOIN ink_pages p ON p.notebook_id=o.id
             WHERE o.owner_id=$1 AND o.type='ink.notebook' AND o.deleted_at IS NULL
               AND n.trashed_at IS NULL AND p.trashed_at IS NULL
         ), notes AS (
             SELECT *, coalesce(nullif((SELECT string_agg(row->>'t',' ' ORDER BY ord)
                FROM jsonb_array_elements(lines) WITH ORDINALITY AS l(row,ord)),''),text,'') AS body
             FROM pages
         ), hits AS (
             SELECT *, (SELECT count(*) FROM unnest($2::text[]) w WHERE
                 strpos(lower(concat_ws(' ',title,subject,body)),w)>0) AS score,
                 lower(body) ~ '(дз|д[.]з|домаш|задан|§|вз на)' AS assignment
             FROM notes
         )
         SELECT title,num,left(body,700) FROM hits WHERE body<>'' AND
             (score>0 OR ($3 AND cardinality($2)=0 AND assignment))
         ORDER BY ($3 AND assignment) DESC,score DESC,updated_at DESC,num LIMIT 4",
    )
    .bind(who.account())
    .bind(words)
    .bind(homework)
    .fetch_all(conn)
    .await?;
    if rows.is_empty() {
        return Ok("В доступных тетрадях совпадений нет.".into());
    }
    let mut out = String::from(
        "Распознанные записи. Назови тетрадь и лист. При расхождениях в номерах укажи сомнение.\n",
    );
    for (title, page, body) in rows {
        out.push_str(&format!(
            "«{}», лист {page} — {body}\n",
            title.chars().take(100).collect::<String>()
        ));
    }
    Ok(redact(&out).0)
}

pub fn releases() -> String {
    let notes: Vec<serde_json::Value> =
        serde_json::from_str(include_str!("../../../apps/web/src/app/releases.json"))
            .expect("история выпусков");
    let mut result = String::from("Опубликованные изменения Qubite по версиям, сначала свежие.\n");
    for (i, n) in notes.iter().enumerate() {
        if let Some(items) = n["items"].as_array() {
            for item in items {
                if i == 0 || item["place"] == "Command" {
                    result.push_str(&format!(
                        "{} — {}. {}\n",
                        n["release"], item["title"], item["summary"]
                    ));
                }
            }
        }
    }
    result
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn only_explicit_public_queries_leave_the_device() {
        assert_eq!(
            public_query("Найди в интернете: закон Ома").as_deref(),
            Some("закон ома")
        );
        for q in [
            "Поищи в интернете мой пароль",
            "Найди в интернете содержимое файла",
            "Не ищи в интернете адрес",
            "поищи в интернете a@b.com",
            "Что задали по физике",
        ] {
            assert!(public_query(q).is_none());
        }
    }
    #[test]
    fn sources_match_requests() {
        assert_eq!(source("Что задали по физике"), Some(Source::Books));
        assert!(
            terms("что задали по физике")
                .iter()
                .any(|w| "электричество".contains(w))
        );
        assert_eq!(source("Найди в тетрадях закон Ома"), Some(Source::Books));
        assert_eq!(
            source("что поменялось в новой версии qubite в особенности со строкой поиска"),
            Some(Source::Releases)
        );
        assert!(releases().contains("Найти"));
        assert_eq!(source("покажи файл конспект.md"), Some(Source::Drive));
        assert_eq!(source("перемести файл на диске"), None);
        assert_eq!(source("дай задачу по физике"), None);
    }
}
