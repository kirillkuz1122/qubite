//! Сжатые превью для текстовых, офисных документов (Word, Excel, PowerPoint, ODF, EPUB, RTF)
//! и ZIP-архивов: без LibreOffice и тяжёлых библиотек — чистый Rust + SVG → `vipsthumbnail` WebP.
//!
//! 1. Внутри офисных ZIP сначала ищем встроенную миниатюру (`docProps/thumbnail.*`,
//!    `Thumbnails/thumbnail.*`) — если она JPEG/PNG, отдаём её прямо в `vipsthumbnail`.
//! 2. Иначе вытаскиваем первые строки текста из XML (`word/document.xml`, `ppt/slides/slide1.xml`,
//!    `xl/sharedStrings.xml`, `content.xml`, EPUB) или список файлов ZIP-архива, либо читаем
//!    начало текстового файла / кода / RTF и рисуем аккуратную карточку страницы в SVG → WebP.

use std::collections::HashMap;

/// Максимальный размер документа/архива для разбора превью (16 МБ — бережём память VPS).
pub const MAX_DOC_BYTES: u64 = 16 * 1024 * 1024;
/// Сколько байт читаем из начала текстового файла.
pub const MAX_TEXT_HEAD: u64 = 16 * 1024;
/// Предел распаковки одного XML/текста внутри ZIP (защита от zip-bomb).
const MAX_XML_UNPACK: usize = 256 * 1024;
/// Предел встроенной картинки-миниатюры внутри ZIP.
const MAX_THUMB_UNPACK: usize = 4 * 1024 * 1024;
/// Максимум записей в каталоге ZIP, которые просматриваем.
const MAX_ZIP_ENTRIES: usize = 4096;
const MAX_LINES: usize = 10;

/// Что удалось извлечь из документа для рендера в `small.webp`.
pub enum DocPreview {
    /// Встроенная картинка-миниатюра из офисного файла (JPEG/PNG).
    Image { ext: &'static str, bytes: Vec<u8> },
    /// Сгенерированная SVG-карточка страницы с текстом.
    Svg(String),
}

/// Являются ли первые байты началом ZIP-архива (включая DOCX/XLSX/PPTX/ODT/ODS/ODP/EPUB).
pub fn is_zip(head: &[u8]) -> bool {
    head.starts_with(b"PK\x03\x04") || head.starts_with(b"PK\x05\x06")
}

/// Попробовать сделать превью из байтов ZIP-файла целиком.
pub fn preview_zip(bytes: &[u8]) -> Option<DocPreview> {
    let entries = parse_zip(bytes)?;
    if entries.is_empty() {
        return None;
    }

    // 1. Встроенная миниатюра Word / PowerPoint / Excel / LibreOffice.
    // Ограничиваем и число попыток (до 2), и бюджет сжатых + распакованных байт на весь архив,
    // чтобы битые или перекрывающиеся записи ZIP не могли занять CPU/память.
    const THUMBS: &[&str] = &[
        "docprops/thumbnail.jpeg",
        "docprops/thumbnail.jpg",
        "docprops/thumbnail.png",
        "thumbnails/thumbnail.png",
        "thumbnails/thumbnail.jpeg",
        "thumbnails/thumbnail.jpg",
    ];
    let mut thumb_budget = MAX_THUMB_UNPACK;
    let mut comp_budget = MAX_THUMB_UNPACK;
    let mut thumb_tries = 0usize;
    let mut seen_offsets = std::collections::HashSet::new();
    for entry in &entries {
        if thumb_budget == 0 || comp_budget == 0 || thumb_tries >= 2 {
            break;
        }
        let low = entry.name.to_ascii_lowercase();
        if THUMBS.contains(&low.as_str())
            && entry.comp_size <= comp_budget
            && seen_offsets.insert(entry.local_offset)
        {
            thumb_tries += 1;
            comp_budget = comp_budget.saturating_sub(entry.comp_size.max(1));
            if let Some(data) = read_entry(bytes, entry, thumb_budget) {
                thumb_budget = thumb_budget.saturating_sub(data.len().max(1));
                if data.starts_with(&[0xff, 0xd8, 0xff]) {
                    return Some(DocPreview::Image {
                        ext: ".jpg",
                        bytes: data,
                    });
                }
                if data.starts_with(b"\x89PNG\r\n\x1a\n") {
                    return Some(DocPreview::Image {
                        ext: ".png",
                        bytes: data,
                    });
                }
            }
        }
    }

    let by_low: HashMap<String, usize> = entries
        .iter()
        .enumerate()
        .map(|(i, e)| (e.name.to_ascii_lowercase(), i))
        .collect();

    // 2. Word (.docx)
    if let Some(&idx) = by_low.get("word/document.xml") {
        if let Some(xml) = read_entry(bytes, &entries[idx], MAX_XML_UNPACK) {
            let text = extract_xml_text(&xml, &["w:p", "w:br", "w:tr"]);
            let lines = wrap_lines(&text, 36, MAX_LINES);
            if !lines.is_empty() {
                return Some(DocPreview::Svg(render_card_svg("DOCX", &lines, false)));
            }
        }
        return None;
    }

    // 3. PowerPoint (.pptx)
    if let Some(&idx) = by_low.get("ppt/slides/slide1.xml") {
        if let Some(xml) = read_entry(bytes, &entries[idx], MAX_XML_UNPACK) {
            let text = extract_xml_text(&xml, &["a:p", "a:br"]);
            let lines = wrap_lines(&text, 36, MAX_LINES);
            if !lines.is_empty() {
                return Some(DocPreview::Svg(render_card_svg("PPTX", &lines, false)));
            }
        }
        return None;
    }

    // 4. Excel (.xlsx): читаем реальные строки первого листа, подставляя ссылки t="s"
    // из словаря sharedStrings.xml, чтобы не терять числа, повторы и порядок столбцов.
    let sheet_idx = by_low.get("xl/worksheets/sheet1.xml").copied().or_else(|| {
        entries.iter().position(|e| {
            let low = e.name.to_ascii_lowercase();
            low.starts_with("xl/worksheets/sheet") && low.ends_with(".xml")
        })
    });
    if by_low.contains_key("xl/workbook.xml") || sheet_idx.is_some() {
        let shared = by_low
            .get("xl/sharedstrings.xml")
            .and_then(|&idx| read_entry(bytes, &entries[idx], MAX_XML_UNPACK))
            .map(|xml| extract_xlsx_shared_strings(&xml))
            .unwrap_or_default();
        let mut rows = sheet_idx
            .and_then(|idx| read_entry(bytes, &entries[idx], MAX_XML_UNPACK))
            .map(|xml| extract_xlsx_rows(&xml, &shared))
            .unwrap_or_default();
        if rows.is_empty() && !shared.is_empty() {
            for chunk in shared.iter().take(36).collect::<Vec<_>>().chunks(3) {
                rows.push(
                    chunk
                        .iter()
                        .map(|s| s.as_str())
                        .collect::<Vec<_>>()
                        .join(" · "),
                );
            }
        }
        if !rows.is_empty() {
            let lines = wrap_lines(&rows.join("\n"), 40, MAX_LINES);
            if !lines.is_empty() {
                return Some(DocPreview::Svg(render_card_svg("XLSX", &lines, true)));
            }
        }
        return None;
    }

    // 5. LibreOffice / OpenDocument (.odt, .ods, .odp)
    if let Some(&idx) = by_low.get("content.xml") {
        if let Some(xml) = read_entry(bytes, &entries[idx], MAX_XML_UNPACK) {
            let badge = by_low
                .get("mimetype")
                .and_then(|&m| read_entry(bytes, &entries[m], 256))
                .map(|raw| {
                    let s = String::from_utf8_lossy(&raw);
                    if s.contains("spreadsheet") {
                        "ODS"
                    } else if s.contains("presentation") {
                        "ODP"
                    } else {
                        "ODT"
                    }
                })
                .unwrap_or("ODT");
            let text = extract_xml_text(&xml, &["text:p", "text:h", "table:table-row"]);
            let lines = wrap_lines(&text, 36, MAX_LINES);
            if !lines.is_empty() {
                return Some(DocPreview::Svg(render_card_svg(badge, &lines, false)));
            }
        }
        return None;
    }

    // 6. EPUB
    if by_low.contains_key("meta-inf/container.xml") {
        let html_entry = entries.iter().find(|e| {
            let low = e.name.to_ascii_lowercase();
            (low.ends_with(".xhtml") || low.ends_with(".html") || low.ends_with(".htm"))
                && !low.contains("nav")
                && !low.contains("toc")
        });
        if let Some(entry) = html_entry
            && let Some(xml) = read_entry(bytes, entry, MAX_XML_UNPACK)
        {
            let text = extract_xml_text(&xml, &["p", "h1", "h2", "h3", "div", "br", "li"]);
            let lines = wrap_lines(&text, 36, MAX_LINES);
            if !lines.is_empty() {
                return Some(DocPreview::Svg(render_card_svg("EPUB", &lines, false)));
            }
        }
    }

    // 7. Обычный ZIP-архив: список первых файлов внутри.
    let files: Vec<&str> = entries
        .iter()
        .filter(|e| !e.name.ends_with('/') && !e.name.starts_with("__MACOSX/"))
        .map(|e| e.name.as_str())
        .collect();
    if files.is_empty() {
        return None;
    }
    let mut listing = Vec::with_capacity(MAX_LINES);
    listing.push(format!("Файлов в архиве: {}", files.len()));
    listing.push(String::new());
    for name in files.iter().take(MAX_LINES - 2) {
        listing.push((*name).to_owned());
    }
    let lines = wrap_lines(&listing.join("\n"), 42, MAX_LINES);
    if lines.is_empty() {
        return None;
    }
    Some(DocPreview::Svg(render_card_svg("ZIP", &lines, true)))
}

/// Попробовать сделать превью из первых байт текстового файла, кода, JSON, CSV или RTF.
pub fn preview_text(bytes: &[u8]) -> Option<DocPreview> {
    if bytes.is_empty() {
        return None;
    }
    let check_len = bytes.len().min(4096);
    if bytes[..check_len].contains(&0) {
        return None;
    }
    // Если срез оборвался посередине многобайтового UTF-8 символа — подрезаем хвост.
    let mut end = bytes.len();
    while end > 0 && std::str::from_utf8(&bytes[..end]).is_err() && bytes.len() - end < 4 {
        end -= 1;
    }
    let raw = std::str::from_utf8(&bytes[..end]).ok()?;
    let text = raw.strip_prefix('\u{feff}').unwrap_or(raw);
    if text.trim().is_empty() {
        return None;
    }
    let mut total = 0usize;
    let mut ctrl = 0usize;
    for ch in text.chars().take(2048) {
        total += 1;
        if ch.is_control() && !matches!(ch, '\n' | '\r' | '\t') {
            ctrl += 1;
        }
    }
    if total == 0 || ctrl * 50 > total {
        return None;
    }

    let trimmed = text.trim_start();
    // HLS-плейлисты не рендерим как документ — их проверяет и отклоняет ffprobe.
    if trimmed.starts_with("#EXTM3U") {
        return None;
    }
    if trimmed.starts_with("{\\rtf") {
        let plain = strip_rtf(trimmed);
        let lines = wrap_lines(&plain, 36, MAX_LINES);
        if lines.is_empty() {
            return None;
        }
        return Some(DocPreview::Svg(render_card_svg("RTF", &lines, false)));
    }

    let (badge, mono) = classify_text(trimmed);
    let max_cols = if mono { 44 } else { 38 };
    let lines = wrap_lines(text, max_cols, MAX_LINES);
    if lines.is_empty() {
        return None;
    }
    Some(DocPreview::Svg(render_card_svg(badge, &lines, mono)))
}

fn classify_text(trimmed: &str) -> (&'static str, bool) {
    let low_start: String = trimmed
        .chars()
        .take(64)
        .collect::<String>()
        .to_ascii_lowercase();
    if (trimmed.starts_with('{') || trimmed.starts_with('[')) && trimmed.contains("\":") {
        return ("JSON", true);
    }
    if low_start.starts_with("<!doctype html") || low_start.starts_with("<html") {
        return ("HTML", true);
    }
    if low_start.starts_with("<svg") {
        return ("SVG", true);
    }
    if low_start.starts_with("<?xml") {
        return ("XML", true);
    }
    if trimmed.starts_with("#!") {
        return ("SH", true);
    }
    if trimmed.starts_with("# ") || trimmed.starts_with("## ") {
        return ("MD", false);
    }
    let first_lines: Vec<&str> = trimmed.lines().take(3).collect();
    if first_lines.len() >= 2 {
        for sep in [',', ';', '\t'] {
            let counts: Vec<usize> = first_lines
                .iter()
                .map(|line| line.matches(sep).count())
                .collect();
            if counts[0] >= 2 && counts.iter().all(|&c| c == counts[0]) {
                return ("CSV", true);
            }
        }
    }
    if trimmed.contains("fn ")
        || trimmed.contains("function ")
        || trimmed.contains("import ")
        || trimmed.contains("package ")
        || trimmed.contains("def ")
        || trimmed.contains("class ")
    {
        return ("CODE", true);
    }
    ("TXT", false)
}

/// Убрать RTF-теги (`\par`, `\b`, группы `{\fonttbl ...}`) в читаемый текст.
fn strip_rtf(input: &str) -> String {
    let mut out = String::new();
    let bytes = input.as_bytes();
    let mut i = 0usize;
    let mut skip_depth: Option<usize> = None;
    let mut depth = 0usize;
    let mut codepage: u16 = 1252;
    let mut uc_skip: usize = 1;
    while i < bytes.len() && out.len() < 4096 {
        match bytes[i] {
            b'{' => {
                depth += 1;
                i += 1;
                if skip_depth.is_none() {
                    let rest = &input[i..];
                    if rest.starts_with("\\fonttbl")
                        || rest.starts_with("\\colortbl")
                        || rest.starts_with("\\stylesheet")
                        || rest.starts_with("\\info")
                        || rest.starts_with("\\pict")
                        || rest.starts_with("\\object")
                        || rest.starts_with("\\*")
                    {
                        skip_depth = Some(depth);
                    }
                }
            }
            b'}' => {
                if skip_depth == Some(depth) {
                    skip_depth = None;
                }
                depth = depth.saturating_sub(1);
                i += 1;
            }
            b'\\' => {
                i += 1;
                if i >= bytes.len() {
                    break;
                }
                let next = bytes[i];
                if matches!(next, b'\\' | b'{' | b'}') {
                    if skip_depth.is_none() {
                        out.push(next as char);
                    }
                    i += 1;
                } else if next == b'\''
                    && bytes.get(i + 1).is_some_and(u8::is_ascii_hexdigit)
                    && bytes.get(i + 2).is_some_and(u8::is_ascii_hexdigit)
                {
                    // Шестнадцатеричный символ RTF (`\'cf` в кодовой странице `\ansicpgN`).
                    if skip_depth.is_none()
                        && let Ok(byte) = u8::from_str_radix(&input[i + 1..i + 3], 16)
                        && let Some(ch) = decode_rtf_byte(byte, codepage)
                    {
                        out.push(ch);
                    }
                    i += 3;
                } else if next.is_ascii_alphabetic() {
                    let start = i;
                    while i < bytes.len() && bytes[i].is_ascii_alphabetic() {
                        i += 1;
                    }
                    let word = &input[start..i];
                    let num_start = i;
                    if i < bytes.len() && bytes[i] == b'-' {
                        i += 1;
                    }
                    while i < bytes.len() && bytes[i].is_ascii_digit() {
                        i += 1;
                    }
                    let num = &input[num_start..i];
                    if i < bytes.len() && bytes[i] == b' ' {
                        i += 1;
                    }
                    if word == "ansicpg"
                        && let Ok(cp) = num.parse::<u16>()
                    {
                        codepage = cp;
                    } else if word == "uc"
                        && let Ok(count) = num.parse::<usize>()
                    {
                        uc_skip = count.min(8);
                    } else if skip_depth.is_none() {
                        if word == "par" || word == "line" {
                            out.push('\n');
                        } else if word == "tab" {
                            out.push(' ');
                        } else if word == "u"
                            && let Ok(code) = num.parse::<i32>()
                        {
                            let adjusted = if code < 0 {
                                code.saturating_add(65536)
                            } else {
                                code
                            };
                            if let Some(ch) = u32::try_from(adjusted).ok().and_then(char::from_u32)
                            {
                                out.push(ch);
                            }
                            // После \uN в RTF идёт `uc_skip` запасных символов (`?`, `\'cf` и т.п.).
                            for _ in 0..uc_skip {
                                if i >= bytes.len() || matches!(bytes[i], b'{' | b'}') {
                                    break;
                                }
                                if bytes[i] == b'\\' {
                                    if bytes.get(i + 1) == Some(&b'\'')
                                        && bytes.get(i + 2).is_some_and(u8::is_ascii_hexdigit)
                                        && bytes.get(i + 3).is_some_and(u8::is_ascii_hexdigit)
                                    {
                                        i += 4;
                                    } else if let Some(ch) = input[i + 1..].chars().next() {
                                        i += 1 + ch.len_utf8();
                                    } else {
                                        i = bytes.len();
                                    }
                                } else if let Some(ch) = input[i..].chars().next() {
                                    i += ch.len_utf8();
                                } else {
                                    break;
                                }
                            }
                        }
                    }
                } else {
                    // Пропускаем целый UTF-8 символ после `\`, чтобы не разрезать многобайтовую границу.
                    if let Some(ch) = input[i..].chars().next() {
                        i += ch.len_utf8();
                    } else {
                        break;
                    }
                }
            }
            b'\r' | b'\n' => {
                i += 1;
            }
            _ => {
                let ch = input[i..].chars().next().unwrap_or(' ');
                if skip_depth.is_none() {
                    out.push(ch);
                }
                i += ch.len_utf8();
            }
        }
    }
    out
}

/// Декодировать один байт `\'xx` RTF по объявленной кодовой странице (`1251` — кириллица, `1252` — латиница).
fn decode_rtf_byte(byte: u8, codepage: u16) -> Option<char> {
    if byte < 0x80 {
        return Some(byte as char);
    }
    if codepage == 1251 {
        return match byte {
            0xC0..=0xFF => char::from_u32(0x0410 + u32::from(byte - 0xC0)),
            0xA8 => Some('Ё'),
            0xB8 => Some('ё'),
            0x85 => Some('…'),
            0x91 => Some('‘'),
            0x92 => Some('’'),
            0x93 => Some('“'),
            0x94 => Some('”'),
            0x95 => Some('•'),
            0x96 => Some('–'),
            0x97 => Some('—'),
            0xA0 => Some(' '),
            0xAB => Some('«'),
            0xB9 => Some('№'),
            0xBB => Some('»'),
            0xAA => Some('Є'),
            0xBA => Some('є'),
            0xAF => Some('Ї'),
            0xBF => Some('ї'),
            0xB2 => Some('І'),
            0xB3 => Some('і'),
            _ => None,
        };
    }
    match byte {
        0x80 => Some('€'),
        0x85 => Some('…'),
        0x91 => Some('‘'),
        0x92 => Some('’'),
        0x93 => Some('“'),
        0x94 => Some('”'),
        0x95 => Some('•'),
        0x96 => Some('–'),
        0x97 => Some('—'),
        0xA0 => Some(' '),
        0xA1..=0xFF => Some(char::from(byte)),
        _ => None,
    }
}

/// Прочитать словарь строк `xl/sharedStrings.xml`, сохраняя индексы `<si>` для ссылок `t="s"`.
fn extract_xlsx_shared_strings(xml: &[u8]) -> Vec<String> {
    let text = String::from_utf8_lossy(xml);
    let mut out = Vec::new();
    let mut rest = text.as_ref();
    while out.len() < 4096 {
        let Some(open) = find_tag_start(rest, "si") else {
            break;
        };
        rest = &rest[open..];
        let Some(gt) = rest.find('>') else {
            break;
        };
        let self_closing = rest[..gt].trim_end().ends_with('/');
        rest = &rest[gt + 1..];
        if self_closing {
            out.push(String::new());
            continue;
        }
        let Some(close) = find_close_tag(rest, "si") else {
            break;
        };
        let chunk = &rest[..close.0];
        let cleaned = extract_xml_text(chunk.as_bytes(), &[])
            .split_whitespace()
            .collect::<Vec<_>>()
            .join(" ");
        out.push(cleaned);
        rest = &rest[close.1..];
    }
    out
}

/// Прочитать первые строки листа `xl/worksheets/sheet*.xml`, подставляя ссылки `t="s"` из словаря.
fn extract_xlsx_rows(xml: &[u8], shared: &[String]) -> Vec<String> {
    let text = String::from_utf8_lossy(xml);
    let mut rows = Vec::new();
    let mut rest = text.as_ref();
    while rows.len() < MAX_LINES {
        let Some(open) = find_tag_start(rest, "row") else {
            break;
        };
        rest = &rest[open..];
        let Some(gt) = rest.find('>') else {
            break;
        };
        let self_closing = rest[..gt].trim_end().ends_with('/');
        rest = &rest[gt + 1..];
        if self_closing {
            continue;
        }
        let Some(close) = find_close_tag(rest, "row") else {
            break;
        };
        let mut row_xml = &rest[..close.0];
        rest = &rest[close.1..];

        let mut cells = Vec::new();
        while cells.len() < 12 {
            let Some(c_open) = find_tag_start(row_xml, "c") else {
                break;
            };
            row_xml = &row_xml[c_open..];
            let Some(c_gt) = row_xml.find('>') else {
                break;
            };
            let header = &row_xml[..c_gt];
            let c_self = header.trim_end().ends_with('/');
            row_xml = &row_xml[c_gt + 1..];
            if c_self {
                continue;
            }
            let Some(c_close) = find_close_tag(row_xml, "c") else {
                break;
            };
            let body = &row_xml[..c_close.0];
            row_xml = &row_xml[c_close.1..];

            let cell_type = xml_attr(header, "t").unwrap_or("");
            let value = if cell_type == "inlineStr" {
                extract_xml_text(body.as_bytes(), &[])
                    .split_whitespace()
                    .collect::<Vec<_>>()
                    .join(" ")
            } else if let Some(raw_v) = inner_tag_text(body, "v") {
                if cell_type == "s" {
                    raw_v
                        .trim()
                        .parse::<usize>()
                        .ok()
                        .and_then(|idx| shared.get(idx))
                        .cloned()
                        .unwrap_or_default()
                } else if cell_type == "b" {
                    if raw_v.trim() == "1" {
                        "TRUE".to_owned()
                    } else {
                        "FALSE".to_owned()
                    }
                } else {
                    raw_v.trim().to_owned()
                }
            } else {
                String::new()
            };
            if !value.is_empty() {
                cells.push(value);
            }
        }
        if !cells.is_empty() {
            rows.push(cells.join(" · "));
        }
    }
    rows
}

fn find_tag_start(haystack: &str, name: &str) -> Option<usize> {
    let mut offset = 0usize;
    while let Some(rel) = haystack[offset..].find('<') {
        let pos = offset + rel;
        let after = &haystack[pos + 1..];
        let trimmed = after.strip_prefix(name);
        if let Some(next) = trimmed {
            let boundary = next
                .chars()
                .next()
                .is_some_and(|c| c == '>' || c == '/' || c.is_ascii_whitespace());
            if boundary {
                return Some(pos);
            }
        }
        offset = pos + 1;
    }
    None
}

fn find_close_tag(haystack: &str, name: &str) -> Option<(usize, usize)> {
    let pat = format!("</{name}>");
    let pos = haystack.find(&pat)?;
    Some((pos, pos + pat.len()))
}

fn inner_tag_text(body: &str, name: &str) -> Option<String> {
    let open = find_tag_start(body, name)?;
    let rest = &body[open..];
    let gt = rest.find('>')?;
    if rest[..gt].trim_end().ends_with('/') {
        return None;
    }
    let after = &rest[gt + 1..];
    let close = find_close_tag(after, name)?;
    Some(unescape_xml(&after[..close.0]))
}

fn xml_attr<'a>(tag: &'a str, attr: &str) -> Option<&'a str> {
    let bytes = tag.as_bytes();
    let needle = attr.as_bytes();
    let mut i = 0usize;
    while i + needle.len() + 2 <= bytes.len() {
        if &bytes[i..i + needle.len()] == needle
            && (i == 0 || bytes[i - 1].is_ascii_whitespace())
            && bytes[i + needle.len()] == b'='
        {
            let quote = bytes[i + needle.len() + 1];
            if quote == b'"' || quote == b'\'' {
                let start = i + needle.len() + 2;
                let rest = &tag[start..];
                let end = rest.find(quote as char)?;
                return Some(&rest[..end]);
            }
        }
        i += 1;
    }
    None
}

/// Вытащить видимый текст из XML/XHTML документа, переводя блочные теги в переносы строк.
fn extract_xml_text(xml: &[u8], break_tags: &[&str]) -> String {
    let text = String::from_utf8_lossy(xml);
    let mut out = String::new();
    let mut in_tag = false;
    let mut skip_style = false;
    let mut tag_buf = String::new();
    let mut raw_buf = String::new();

    for ch in text.chars() {
        if out.len() >= 8192 {
            break;
        }
        if ch == '<' {
            if !raw_buf.is_empty() && !skip_style {
                out.push_str(&unescape_xml(&raw_buf));
            }
            raw_buf.clear();
            tag_buf.clear();
            in_tag = true;
            continue;
        }
        if in_tag {
            if ch == '>' {
                in_tag = false;
                let tag = tag_buf.trim();
                let closing = tag.starts_with('/');
                let name = tag
                    .trim_start_matches('/')
                    .split(|c: char| c.is_whitespace() || c == '/')
                    .next()
                    .unwrap_or("")
                    .to_ascii_lowercase();
                if matches!(name.as_str(), "style" | "script" | "head") {
                    skip_style = !closing;
                } else if !skip_style {
                    if name == "w:tab" || name == "text:tab" {
                        out.push(' ');
                    } else if break_tags.iter().any(|t| *t == name)
                        && (closing || tag.ends_with('/') || name.ends_with("br"))
                        && !out.ends_with('\n')
                    {
                        out.push('\n');
                    }
                }
                tag_buf.clear();
            } else if tag_buf.len() < 128 {
                tag_buf.push(ch);
            }
        } else if !skip_style {
            if out.len() + raw_buf.len() >= 8192 {
                break;
            }
            raw_buf.push(ch);
        }
    }
    if !raw_buf.is_empty() && !skip_style {
        out.push_str(&unescape_xml(&raw_buf));
    }
    out
}

fn unescape_xml(input: &str) -> String {
    if !input.contains('&') {
        return input.to_owned();
    }
    let mut out = String::with_capacity(input.len());
    let mut rest = input;
    while let Some(pos) = rest.find('&') {
        out.push_str(&rest[..pos]);
        rest = &rest[pos + 1..];
        let prefix = &rest.as_bytes()[..rest.len().min(13)];
        if let Some(semi) = prefix.iter().position(|&b| b == b';') {
            let entity = &rest[..semi];
            let decoded = match entity {
                "amp" => Some('&'),
                "lt" => Some('<'),
                "gt" => Some('>'),
                "quot" => Some('"'),
                "apos" => Some('\''),
                "nbsp" => Some(' '),
                s if s.starts_with("#x") || s.starts_with("#X") => u32::from_str_radix(&s[2..], 16)
                    .ok()
                    .and_then(char::from_u32),
                s if s.starts_with('#') => s[1..].parse::<u32>().ok().and_then(char::from_u32),
                _ => None,
            };
            if let Some(ch) = decoded {
                out.push(ch);
                rest = &rest[semi + 1..];
                continue;
            }
        }
        out.push('&');
    }
    out.push_str(rest);
    out
}

fn wrap_lines(text: &str, max_cols: usize, max_lines: usize) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    let mut blank_run = 0usize;
    for raw_line in text.lines() {
        if out.len() >= max_lines {
            break;
        }
        let cleaned: String = raw_line
            .replace('\t', "  ")
            .chars()
            .filter(|c| !c.is_control())
            .collect();
        let trimmed = cleaned.trim_end();
        if trimmed.trim().is_empty() {
            if !out.is_empty() && blank_run == 0 {
                out.push(String::new());
                blank_run = 1;
            }
            continue;
        }
        blank_run = 0;
        // Разбиваем длинную строку по словам (или по символам, если слово длиннее колонки).
        let mut current = String::new();
        let mut current_len = 0usize;
        for token in trimmed.split_inclusive(' ') {
            let t_len = token.chars().count();
            if current_len > 0 && current_len + t_len > max_cols {
                out.push(current.trim_end().to_owned());
                if out.len() >= max_lines {
                    break;
                }
                current.clear();
                current_len = 0;
            }
            if t_len > max_cols {
                for ch in token.chars() {
                    if current_len >= max_cols {
                        out.push(current.clone());
                        if out.len() >= max_lines {
                            break;
                        }
                        current.clear();
                        current_len = 0;
                    }
                    current.push(ch);
                    current_len += 1;
                }
            } else {
                current.push_str(token);
                current_len += t_len;
            }
            if out.len() >= max_lines {
                break;
            }
        }
        if !current.trim().is_empty() && out.len() < max_lines {
            out.push(current.trim_end().to_owned());
        }
    }
    while out.last().is_some_and(|l| l.is_empty()) {
        out.pop();
    }
    out
}

fn escape_svg(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    for ch in text.chars() {
        match ch {
            '&' => out.push_str("&amp;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            '"' => out.push_str("&quot;"),
            '\'' => out.push_str("&apos;"),
            c if c.is_control() => {}
            c => out.push(c),
        }
    }
    out
}

/// Нарисовать аккуратную мини-страницу документа в SVG (`512×384`, 4:3 под карточку Диска),
/// готовую для `vipsthumbnail`.
pub fn render_card_svg(badge: &str, lines: &[String], mono: bool) -> String {
    let font_family = if mono {
        "DejaVu Sans Mono, monospace"
    } else {
        "DejaVu Sans, sans-serif"
    };
    let font_size = if mono { 15 } else { 17 };
    let line_step = if mono { 26 } else { 28 };

    let mut body = String::with_capacity(2048);
    body.push_str(
        "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"512\" height=\"384\" viewBox=\"0 0 512 384\">\
         <defs>\
           <linearGradient id=\"fade\" x1=\"0\" y1=\"0\" x2=\"0\" y2=\"1\">\
             <stop offset=\"0%\" stop-color=\"#f8f7f4\" stop-opacity=\"0\"/>\
             <stop offset=\"100%\" stop-color=\"#f8f7f4\" stop-opacity=\"1\"/>\
           </linearGradient>\
         </defs>\
         <rect width=\"512\" height=\"384\" fill=\"#f8f7f4\"/>\
         <rect x=\"1\" y=\"1\" width=\"510\" height=\"382\" fill=\"none\" stroke=\"#e2ded5\" stroke-width=\"2\"/>\
         <rect x=\"2\" y=\"2\" width=\"508\" height=\"52\" fill=\"#f0ede6\"/>\
         <line x1=\"2\" y1=\"54\" x2=\"510\" y2=\"54\" stroke=\"#e2ded5\" stroke-width=\"1\"/>\
         <circle cx=\"30\" cy=\"28\" r=\"6\" fill=\"#ff6a2b\"/>",
    );
    body.push_str(&format!(
        "<text x=\"48\" y=\"34\" font-family=\"DejaVu Sans Mono, monospace\" font-size=\"17\" font-weight=\"700\" fill=\"#3a352f\" letter-spacing=\"1.5\">{}</text>",
        escape_svg(badge)
    ));

    let mut y = 86usize;
    for line in lines.iter().take(MAX_LINES) {
        if !line.is_empty() {
            body.push_str(&format!(
                "<text x=\"26\" y=\"{y}\" font-family=\"{font_family}\" font-size=\"{font_size}\" fill=\"#22201d\" xml:space=\"preserve\">{}</text>",
                escape_svg(line)
            ));
        }
        y += line_step;
        if y > 366 {
            break;
        }
    }
    body.push_str(
        "<rect x=\"2\" y=\"308\" width=\"508\" height=\"74\" fill=\"url(#fade)\"/></svg>",
    );
    body
}

// ---------------------------------------------------------------- разбор ZIP + DEFLATE

struct ZipEntry {
    name: String,
    method: u16,
    comp_size: usize,
    local_offset: usize,
}

fn le_u16(bytes: &[u8], at: usize) -> Option<u16> {
    let slice: [u8; 2] = bytes.get(at..at + 2)?.try_into().ok()?;
    Some(u16::from_le_bytes(slice))
}

fn le_u32(bytes: &[u8], at: usize) -> Option<u32> {
    let slice: [u8; 4] = bytes.get(at..at + 4)?.try_into().ok()?;
    Some(u32::from_le_bytes(slice))
}

fn parse_zip(bytes: &[u8]) -> Option<Vec<ZipEntry>> {
    if bytes.len() < 22 {
        return None;
    }
    let search_start = bytes.len().saturating_sub(65_557);
    let mut eocd = None;
    let mut pos = bytes.len() - 22;
    loop {
        if bytes.get(pos..pos + 4) == Some(b"PK\x05\x06") {
            let comment_len = usize::from(le_u16(bytes, pos + 20)?);
            if pos + 22 + comment_len == bytes.len() {
                eocd = Some(pos);
                break;
            }
        }
        if pos == search_start {
            break;
        }
        pos -= 1;
    }
    let eocd = eocd?;
    let total = usize::from(le_u16(bytes, eocd + 10)?).min(MAX_ZIP_ENTRIES);
    let cd_size = usize::try_from(le_u32(bytes, eocd + 12)?).ok()?;
    let cd_offset = usize::try_from(le_u32(bytes, eocd + 16)?).ok()?;
    if cd_offset.checked_add(cd_size)? > eocd {
        return None;
    }

    let mut entries = Vec::with_capacity(total.min(64));
    let mut at = cd_offset;
    let cd_end = cd_offset + cd_size;
    while entries.len() < total && at + 46 <= cd_end {
        if bytes.get(at..at + 4) != Some(b"PK\x01\x02") {
            break;
        }
        let method = le_u16(bytes, at + 10)?;
        let comp_size = usize::try_from(le_u32(bytes, at + 20)?).ok()?;
        let name_len = usize::from(le_u16(bytes, at + 28)?);
        let extra_len = usize::from(le_u16(bytes, at + 30)?);
        let comment_len = usize::from(le_u16(bytes, at + 32)?);
        let local_offset = usize::try_from(le_u32(bytes, at + 42)?).ok()?;
        let name_end = at.checked_add(46)?.checked_add(name_len)?;
        if name_end > cd_end {
            break;
        }
        let name = String::from_utf8_lossy(&bytes[at + 46..name_end]).into_owned();
        entries.push(ZipEntry {
            name,
            method,
            comp_size,
            local_offset,
        });
        at = name_end.checked_add(extra_len)?.checked_add(comment_len)?;
    }
    Some(entries)
}

fn read_entry(bytes: &[u8], entry: &ZipEntry, limit: usize) -> Option<Vec<u8>> {
    let lo = entry.local_offset;
    if lo.checked_add(4).and_then(|end| bytes.get(lo..end)) != Some(b"PK\x03\x04") {
        return None;
    }
    let name_len = usize::from(le_u16(bytes, lo + 26)?);
    let extra_len = usize::from(le_u16(bytes, lo + 28)?);
    let data_start = lo
        .checked_add(30)?
        .checked_add(name_len)?
        .checked_add(extra_len)?;
    let data_end = data_start.checked_add(entry.comp_size)?;
    let compressed = bytes.get(data_start..data_end)?;
    match entry.method {
        0 => Some(compressed[..compressed.len().min(limit)].to_vec()),
        8 => inflate_raw_prefix(compressed, limit),
        _ => None,
    }
}

/// Распаковка сырого потока DEFLATE (RFC 1951) с жёстким пределом `limit` байт и числа блоков.
fn inflate_raw_prefix(data: &[u8], limit: usize) -> Option<Vec<u8>> {
    const MAX_DEFLATE_BLOCKS: usize = 4096;
    let mut reader = BitReader::new(data);
    let mut out = Vec::with_capacity(limit.min(8192));
    let mut blocks = 0usize;

    loop {
        blocks += 1;
        if blocks > MAX_DEFLATE_BLOCKS {
            return None;
        }
        let bfinal = reader.read_bits(1)?;
        let btype = reader.read_bits(2)?;
        match btype {
            0 => {
                reader.align_byte();
                let len = reader.read_u16()? as usize;
                let nlen = reader.read_u16()? as usize;
                if (len ^ 0xffff) != nlen {
                    return None;
                }
                for _ in 0..len {
                    out.push(reader.read_u8()?);
                    if out.len() >= limit {
                        return Some(out);
                    }
                }
            }
            1 => {
                let mut lit_lens = [0u8; 288];
                lit_lens[..144].fill(8);
                lit_lens[144..256].fill(9);
                lit_lens[256..280].fill(7);
                lit_lens[280..288].fill(8);
                let dist_lens = [5u8; 32];
                let lit_tree = HuffTree::build(&lit_lens)?;
                let dist_tree = HuffTree::build(&dist_lens)?;
                decode_huffman(&mut reader, &lit_tree, &dist_tree, &mut out, limit)?;
            }
            2 => {
                let hlit = reader.read_bits(5)? as usize + 257;
                let hdist = reader.read_bits(5)? as usize + 1;
                let hclen = reader.read_bits(4)? as usize + 4;
                if hlit > 286 || hdist > 30 {
                    return None;
                }
                const CL_ORDER: [usize; 19] = [
                    16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15,
                ];
                let mut cl_lens = [0u8; 19];
                for &idx in CL_ORDER.iter().take(hclen) {
                    cl_lens[idx] = reader.read_bits(3)? as u8;
                }
                let cl_tree = HuffTree::build(&cl_lens)?;
                let total = hlit + hdist;
                let mut all_lens = Vec::with_capacity(total);
                while all_lens.len() < total {
                    let sym = cl_tree.decode(&mut reader)?;
                    match sym {
                        0..=15 => all_lens.push(sym as u8),
                        16 => {
                            let prev = *all_lens.last()?;
                            let rep = reader.read_bits(2)? as usize + 3;
                            for _ in 0..rep {
                                if all_lens.len() >= total {
                                    return None;
                                }
                                all_lens.push(prev);
                            }
                        }
                        17 => {
                            let rep = reader.read_bits(3)? as usize + 3;
                            for _ in 0..rep {
                                if all_lens.len() >= total {
                                    return None;
                                }
                                all_lens.push(0);
                            }
                        }
                        18 => {
                            let rep = reader.read_bits(7)? as usize + 11;
                            for _ in 0..rep {
                                if all_lens.len() >= total {
                                    return None;
                                }
                                all_lens.push(0);
                            }
                        }
                        _ => return None,
                    }
                }
                let lit_tree = HuffTree::build(&all_lens[..hlit])?;
                let dist_tree = HuffTree::build(&all_lens[hlit..])?;
                decode_huffman(&mut reader, &lit_tree, &dist_tree, &mut out, limit)?;
            }
            _ => return None,
        }
        if bfinal == 1 || out.len() >= limit {
            break;
        }
    }
    Some(out)
}

struct BitReader<'a> {
    data: &'a [u8],
    pos: usize,
    buf: u32,
    bits: u32,
}

impl<'a> BitReader<'a> {
    fn new(data: &'a [u8]) -> Self {
        Self {
            data,
            pos: 0,
            buf: 0,
            bits: 0,
        }
    }

    fn read_bits(&mut self, n: u32) -> Option<u32> {
        while self.bits < n {
            let b = *self.data.get(self.pos)?;
            self.pos += 1;
            self.buf |= (b as u32) << self.bits;
            self.bits += 8;
        }
        let val = self.buf & ((1u32 << n) - 1);
        self.buf >>= n;
        self.bits -= n;
        Some(val)
    }

    fn align_byte(&mut self) {
        let drop = self.bits & 7;
        self.buf >>= drop;
        self.bits -= drop;
    }

    fn read_u8(&mut self) -> Option<u8> {
        self.read_bits(8).map(|v| v as u8)
    }

    fn read_u16(&mut self) -> Option<u16> {
        let lo = self.read_u8()? as u16;
        let hi = self.read_u8()? as u16;
        Some(lo | (hi << 8))
    }
}

struct HuffTree {
    counts: [u16; 16],
    symbols: Vec<u16>,
}

impl HuffTree {
    fn build(lens: &[u8]) -> Option<Self> {
        let mut counts = [0u16; 16];
        for &l in lens {
            if l as usize >= 16 {
                return None;
            }
            if l > 0 {
                counts[l as usize] += 1;
            }
        }
        let mut offsets = [0u16; 16];
        let mut sum = 0u16;
        for bits in 1..16 {
            offsets[bits] = sum;
            sum = sum.checked_add(counts[bits])?;
        }
        let mut symbols = vec![0u16; sum as usize];
        for (sym, &l) in lens.iter().enumerate() {
            if l > 0 {
                let idx = offsets[l as usize] as usize;
                symbols[idx] = sym as u16;
                offsets[l as usize] += 1;
            }
        }
        Some(Self { counts, symbols })
    }

    fn decode(&self, reader: &mut BitReader<'_>) -> Option<u16> {
        let mut code = 0i32;
        let mut first = 0i32;
        let mut index = 0i32;
        for len in 1..16 {
            code |= reader.read_bits(1)? as i32;
            let count = self.counts[len] as i32;
            if code - count < first {
                let slot = usize::try_from(index + (code - first)).ok()?;
                return self.symbols.get(slot).copied();
            }
            index += count;
            first = (first + count) << 1;
            code <<= 1;
        }
        None
    }
}

fn decode_huffman(
    reader: &mut BitReader<'_>,
    lit_tree: &HuffTree,
    dist_tree: &HuffTree,
    out: &mut Vec<u8>,
    limit: usize,
) -> Option<()> {
    const LEN_BASE: [u16; 29] = [
        3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 19, 23, 27, 31, 35, 43, 51, 59, 67, 83, 99, 115,
        131, 163, 195, 227, 258,
    ];
    const LEN_EXTRA: [u32; 29] = [
        0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 0,
    ];
    const DIST_BASE: [u16; 30] = [
        1, 2, 3, 4, 5, 7, 9, 13, 17, 25, 33, 49, 65, 97, 129, 193, 257, 385, 513, 769, 1025, 1537,
        2049, 3073, 4097, 6145, 8193, 12289, 16385, 24577,
    ];
    const DIST_EXTRA: [u32; 30] = [
        0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 8, 9, 9, 10, 10, 11, 11, 12, 12,
        13, 13,
    ];

    loop {
        let sym = lit_tree.decode(reader)?;
        match sym {
            0..=255 => {
                out.push(sym as u8);
                if out.len() >= limit {
                    return Some(());
                }
            }
            256 => return Some(()),
            257..=285 => {
                let idx = (sym - 257) as usize;
                let len = LEN_BASE[idx] as usize + reader.read_bits(LEN_EXTRA[idx])? as usize;
                let dsym = dist_tree.decode(reader)? as usize;
                if dsym >= DIST_BASE.len() {
                    return None;
                }
                let dist = DIST_BASE[dsym] as usize + reader.read_bits(DIST_EXTRA[dsym])? as usize;
                if dist == 0 || dist > out.len() {
                    return None;
                }
                for _ in 0..len {
                    let b = out[out.len() - dist];
                    out.push(b);
                    if out.len() >= limit {
                        return Some(());
                    }
                }
            }
            _ => return None,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn stored_zip(files: &[(&str, &[u8])]) -> Vec<u8> {
        let mut out = Vec::new();
        let mut cd = Vec::new();
        for (name, data) in files {
            let offset = out.len() as u32;
            let n = name.as_bytes();
            let sz = data.len() as u32;
            out.extend_from_slice(b"PK\x03\x04");
            out.extend_from_slice(&20u16.to_le_bytes());
            out.extend_from_slice(&0u16.to_le_bytes());
            out.extend_from_slice(&0u16.to_le_bytes());
            out.extend_from_slice(&0u16.to_le_bytes());
            out.extend_from_slice(&0u16.to_le_bytes());
            out.extend_from_slice(&0u32.to_le_bytes());
            out.extend_from_slice(&sz.to_le_bytes());
            out.extend_from_slice(&sz.to_le_bytes());
            out.extend_from_slice(&(n.len() as u16).to_le_bytes());
            out.extend_from_slice(&0u16.to_le_bytes());
            out.extend_from_slice(n);
            out.extend_from_slice(data);

            cd.extend_from_slice(b"PK\x01\x02");
            cd.extend_from_slice(&20u16.to_le_bytes());
            cd.extend_from_slice(&20u16.to_le_bytes());
            cd.extend_from_slice(&0u16.to_le_bytes());
            cd.extend_from_slice(&0u16.to_le_bytes());
            cd.extend_from_slice(&0u16.to_le_bytes());
            cd.extend_from_slice(&0u16.to_le_bytes());
            cd.extend_from_slice(&0u32.to_le_bytes());
            cd.extend_from_slice(&sz.to_le_bytes());
            cd.extend_from_slice(&sz.to_le_bytes());
            cd.extend_from_slice(&(n.len() as u16).to_le_bytes());
            cd.extend_from_slice(&0u16.to_le_bytes());
            cd.extend_from_slice(&0u16.to_le_bytes());
            cd.extend_from_slice(&0u16.to_le_bytes());
            cd.extend_from_slice(&0u16.to_le_bytes());
            cd.extend_from_slice(&0u32.to_le_bytes());
            cd.extend_from_slice(&offset.to_le_bytes());
            cd.extend_from_slice(n);
        }
        let cd_offset = out.len() as u32;
        let cd_size = cd.len() as u32;
        let count = files.len() as u16;
        out.extend_from_slice(&cd);
        out.extend_from_slice(b"PK\x05\x06");
        out.extend_from_slice(&0u16.to_le_bytes());
        out.extend_from_slice(&0u16.to_le_bytes());
        out.extend_from_slice(&count.to_le_bytes());
        out.extend_from_slice(&count.to_le_bytes());
        out.extend_from_slice(&cd_size.to_le_bytes());
        out.extend_from_slice(&cd_offset.to_le_bytes());
        out.extend_from_slice(&0u16.to_le_bytes());
        out
    }

    #[test]
    fn renders_text_json_rtf_and_rejects_binary() {
        let Some(DocPreview::Svg(svg)) =
            preview_text("Привет, Диск!\nВторая строка <tag>".as_bytes())
        else {
            panic!("expected svg");
        };
        assert!(svg.contains(">TXT<"));
        assert!(svg.contains("Привет, Диск!"));
        assert!(svg.contains("&lt;tag&gt;"));

        let Some(DocPreview::Svg(json_svg)) = preview_text(br#"{"name": "qubite", "ok": true}"#)
        else {
            panic!("expected json svg");
        };
        assert!(json_svg.contains(">JSON<"));

        let Some(DocPreview::Svg(rtf_svg)) =
            preview_text(br"{\rtf1\ansi {\fonttbl{\f0 Arial;}}Hello\par World}")
        else {
            panic!("expected rtf svg");
        };
        assert!(rtf_svg.contains(">RTF<"));
        assert!(rtf_svg.contains("Hello"));

        // Многобайтовый UTF-8 символ сразу после `\` в RTF не должен вызывать panic.
        let Some(DocPreview::Svg(rtf_utf8)) = preview_text("{\\rtf1 \\💥 Привет}".as_bytes())
        else {
            panic!("expected utf8-safe rtf svg");
        };
        assert!(rtf_utf8.contains("Привет"));

        // Кириллица в RTF через Windows-1251 `\'xx` декодируется в читаемый текст.
        let Some(DocPreview::Svg(rtf_cp1251)) =
            preview_text(br"{\rtf1\ansi\ansicpg1251 \'cf\'f0\'e8\'e2\'e5\'f2}")
        else {
            panic!("expected cp1251 rtf svg");
        };
        assert!(rtf_cp1251.contains(">RTF<"));
        assert!(rtf_cp1251.contains("Привет"));

        // Запасные `\'xx` после `\uN` пропускаются по `\ucN` и не удваивают буквы.
        let Some(DocPreview::Svg(rtf_unicode)) = preview_text(
            br"{\rtf1\ansi\ansicpg1251 \u1055\'cf\u1088\'f0\u1080\'e8\u1074\'e2\u1077\'e5\u1090\'f2}",
        ) else {
            panic!("expected unicode rtf svg");
        };
        assert!(rtf_unicode.contains(">Привет<"), "{rtf_unicode}");

        // Встроенная картинка `{\pict ...}` пропускается и не вытесняет текст документа.
        let rtf_with_pict = format!(
            "{{\\rtf1\\ansi {{\\pict\\pngblip {}}}Visible document body}}",
            "89504e47".repeat(600)
        );
        let Some(DocPreview::Svg(rtf_body)) = preview_text(rtf_with_pict.as_bytes()) else {
            panic!("expected rtf body after pict");
        };
        assert!(rtf_body.contains("Visible document body"));
        assert!(!rtf_body.contains("89504e47"));

        assert!(preview_text(b"\x00\x01\x02\x03binary").is_none());
    }

    #[test]
    fn extracts_docx_xlsx_zip_and_embedded_thumbnail() {
        let docx = stored_zip(&[(
            "word/document.xml",
            "<w:document><w:body><w:p><w:r><w:t>Отчёт за декабрь &amp; итоги</w:t></w:r></w:p></w:body></w:document>"
                .as_bytes(),
        )]);
        let Some(DocPreview::Svg(svg)) = preview_zip(&docx) else {
            panic!("expected docx svg");
        };
        assert!(svg.contains(">DOCX<"));
        assert!(svg.contains("Отчёт за декабрь &amp; итоги"));

        let with_thumb = stored_zip(&[
            (
                "docProps/thumbnail.jpeg",
                &[0xff, 0xd8, 0xff, 0xe0, 1, 2, 3],
            ),
            ("word/document.xml", b"<w:p><w:t>text</w:t></w:p>"),
        ]);
        let Some(DocPreview::Image { ext, bytes }) = preview_zip(&with_thumb) else {
            panic!("expected embedded jpeg thumbnail");
        };
        assert_eq!(ext, ".jpg");
        assert_eq!(bytes.len(), 7);

        let xlsx = stored_zip(&[
            ("xl/workbook.xml", b"<workbook/>"),
            (
                "xl/sharedStrings.xml",
                "<sst><si><t>Revenue</t></si><si><t>Январь</t></si></sst>".as_bytes(),
            ),
            (
                "xl/worksheets/sheet1.xml",
                "<worksheet><sheetData>\
                 <row r=\"1\"><c r=\"A1\" t=\"s\"><v>0</v></c><c r=\"B1\"><v>1200</v></c></row>\
                 <row r=\"2\"><c r=\"A2\" t=\"s\"><v>1</v></c><c r=\"B2\"><v>3500</v></c></row>\
                 </sheetData></worksheet>"
                    .as_bytes(),
            ),
        ]);
        let Some(DocPreview::Svg(x_svg)) = preview_zip(&xlsx) else {
            panic!("expected xlsx svg");
        };
        assert!(x_svg.contains(">XLSX<"));
        assert!(x_svg.contains("Revenue · 1200"));
        assert!(x_svg.contains("Январь · 3500"));

        // Повторяющиеся битые миниатюры в ZIP не должны мешать извлечь текст и тратить лишний бюджет.
        let mut many_thumbs: Vec<(&str, &[u8])> =
            vec![("docProps/thumbnail.jpg", b"not-a-jpeg"); 12];
        many_thumbs.push((
            "word/document.xml",
            "<w:p><w:r><w:t>После битых миниатюр</w:t></w:r></w:p>".as_bytes(),
        ));
        let bogus_thumb_docx = stored_zip(&many_thumbs);
        let Some(DocPreview::Svg(after_thumb)) = preview_zip(&bogus_thumb_docx) else {
            panic!("expected docx fallback after invalid thumbnails");
        };
        assert!(after_thumb.contains("После битых миниатюр"));

        let plain = stored_zip(&[("notes/plan.txt", b"hi"), ("photos/a.jpg", b"123")]);
        let Some(DocPreview::Svg(z_svg)) = preview_zip(&plain) else {
            panic!("expected zip svg");
        };
        assert!(z_svg.contains(">ZIP<"));
        assert!(z_svg.contains("notes/plan.txt"));

        // Настоящий сжатый DEFLATE DOCX (метод 8, динамический Хаффман + повторы).
        const DEFLATED_DOCX: &[u8] = &[
            80, 75, 3, 4, 20, 0, 0, 0, 8, 0, 176, 132, 157, 93, 246, 176, 139, 249, 186, 0, 0, 0,
            46, 1, 0, 0, 17, 0, 0, 0, 119, 111, 114, 100, 47, 100, 111, 99, 117, 109, 101, 110,
            116, 46, 120, 109, 108, 149, 80, 59, 10, 194, 80, 16, 188, 202, 30, 64, 76, 31, 66, 64,
            48, 86, 150, 130, 189, 198, 82, 19, 66, 68, 236, 162, 177, 83, 176, 201, 65, 66, 52,
            146, 159, 241, 10, 179, 87, 240, 36, 238, 70, 4, 11, 27, 139, 55, 187, 243, 152, 157,
            29, 214, 218, 152, 174, 55, 95, 47, 23, 171, 208, 182, 54, 230, 204, 115, 183, 90, 125,
            133, 64, 33, 180, 145, 160, 197, 69, 94, 134, 150, 35, 66, 202, 17, 114, 220, 113, 229,
            35, 161, 32, 60, 132, 23, 168, 69, 112, 235, 254, 11, 62, 19, 42, 146, 46, 71, 195,
            177, 101, 168, 137, 98, 208, 161, 255, 143, 255, 51, 74, 116, 65, 44, 180, 226, 61, 33,
            227, 189, 138, 68, 92, 246, 222, 155, 117, 44, 151, 90, 33, 37, 222, 73, 132, 84, 36,
            26, 97, 232, 140, 198, 131, 137, 35, 51, 212, 25, 166, 168, 249, 36, 62, 45, 26, 226,
            131, 208, 82, 50, 231, 52, 245, 2, 183, 255, 35, 163, 241, 57, 134, 241, 117, 161, 23,
            80, 75, 1, 2, 20, 3, 20, 0, 0, 0, 8, 0, 176, 132, 157, 93, 246, 176, 139, 249, 186, 0,
            0, 0, 46, 1, 0, 0, 17, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 128, 1, 0, 0, 0, 0, 119, 111,
            114, 100, 47, 100, 111, 99, 117, 109, 101, 110, 116, 46, 120, 109, 108, 80, 75, 5, 6,
            0, 0, 0, 0, 1, 0, 1, 0, 63, 0, 0, 0, 233, 0, 0, 0, 0, 0,
        ];
        let Some(DocPreview::Svg(deflated_svg)) = preview_zip(DEFLATED_DOCX) else {
            panic!("expected deflated docx svg");
        };
        assert!(deflated_svg.contains(">DOCX<"));
        assert!(deflated_svg.contains("Договор аренды"));
        assert!(deflated_svg.contains("DEFLATE"));
    }
}
