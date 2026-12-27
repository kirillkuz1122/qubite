//! Запись с телефона кладёт оглавление MP4 (`moov`) в конец файла, а распознаватель речи читает
//! поток с начала и без оглавления звука не находит. Переставляем его вперёд, звук не трогаем.

use std::borrow::Cow;

/// Где в оглавлении лежат адреса кусков звука.
const WAY: [&[u8; 4]; 5] = [b"moov", b"trak", b"mdia", b"minf", b"stbl"];

struct Atom {
    kind: [u8; 4],
    start: usize,
    /// Где кончается заголовок.
    body: usize,
    end: usize,
}

/// Оглавление — в начало. Не MP4, уже на месте или файл повреждён — отдаём как есть.
pub(crate) fn streamable(bytes: &[u8]) -> Cow<'_, [u8]> {
    reordered(bytes).map_or(Cow::Borrowed(bytes), Cow::Owned)
}

fn reordered(bytes: &[u8]) -> Option<Vec<u8>> {
    let all = atoms(bytes)?;
    let place = |kind: &[u8; 4]| all.iter().find(|atom| atom.kind == *kind);
    let (index, sound) = (place(b"moov")?, place(b"mdat")?);
    if index.start < sound.start {
        return None;
    }
    let mut moved = bytes[index.start..index.end].to_vec();
    let shift = moved.len() as u64;
    move_chunks(&mut moved, &WAY, shift)?;
    let mut out = Vec::with_capacity(bytes.len());
    out.extend_from_slice(&bytes[..sound.start]);
    out.extend_from_slice(&moved);
    out.extend_from_slice(&bytes[sound.start..index.start]);
    out.extend_from_slice(&bytes[index.end..]);
    Some(out)
}

/// Адреса кусков считаются от начала файла: прибавить, насколько звук отъехал.
fn move_chunks(bytes: &mut [u8], way: &[&[u8; 4]], shift: u64) -> Option<()> {
    for atom in atoms(bytes)? {
        let body = &mut bytes[atom.body..atom.end];
        match way.split_first() {
            Some((next, rest)) if atom.kind == **next => move_chunks(body, rest, shift)?,
            Some(_) => {}
            // После версии, флагов и числа записей идут сами адреса.
            None if atom.kind == *b"stco" => {
                let shift = u32::try_from(shift).ok()?;
                for at in body.get_mut(8..)?.as_chunks_mut().0 {
                    *at = u32::from_be_bytes(*at).checked_add(shift)?.to_be_bytes();
                }
            }
            None if atom.kind == *b"co64" => {
                for at in body.get_mut(8..)?.as_chunks_mut().0 {
                    *at = u64::from_be_bytes(*at).checked_add(shift)?.to_be_bytes();
                }
            }
            None => {}
        }
    }
    Some(())
}

fn atoms(bytes: &[u8]) -> Option<Vec<Atom>> {
    let mut found = Vec::new();
    let mut start = 0;
    while start < bytes.len() {
        let short = u32::from_be_bytes(bytes.get(start..start + 4)?.try_into().ok()?);
        let kind = bytes.get(start + 4..start + 8)?.try_into().ok()?;
        let (head, size) = match short {
            0 => (8, bytes.len() - start),
            1 => {
                let long = bytes.get(start + 8..start + 16)?.try_into().ok()?;
                (16, usize::try_from(u64::from_be_bytes(long)).ok()?)
            }
            _ => (8, usize::try_from(short).ok()?),
        };
        let end = start.checked_add(size)?;
        if size < head || end > bytes.len() {
            return None;
        }
        found.push(Atom {
            kind,
            start,
            body: start + head,
            end,
        });
        start = end;
    }
    Some(found)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn atom(kind: &[u8; 4], body: &[u8]) -> Vec<u8> {
        let size = u32::try_from(body.len() + 8).unwrap();
        [&size.to_be_bytes()[..], kind, body].concat()
    }

    fn index(table: Vec<u8>) -> Vec<u8> {
        WAY.iter().rev().fold(table, |body, kind| atom(kind, &body))
    }

    fn position(bytes: &[u8], what: &[u8]) -> usize {
        bytes
            .windows(what.len())
            .position(|part| part == what)
            .unwrap()
    }

    #[test]
    fn index_moves_ahead_and_still_points_at_the_sound() {
        let head = atom(b"ftyp", b"M4A ");
        let at = u32::try_from(head.len() + 8).unwrap();
        let sound = atom(b"mdat", b"first-second");
        let table: Vec<u8> = [0, 2, at, at + 6]
            .iter()
            .flat_map(|n: &u32| n.to_be_bytes())
            .collect();
        let file = [head.clone(), sound.clone(), index(atom(b"stco", &table))].concat();

        let ready = streamable(&file);
        assert_eq!(ready.len(), file.len());
        assert!(position(&ready, b"moov") < position(&ready, b"mdat"));
        let entries = position(&ready, b"stco") + 12;
        for (n, what) in [b"first-", b"second"].iter().enumerate() {
            let place = &ready[entries + n * 4..entries + n * 4 + 4];
            let place = u32::from_be_bytes(place.try_into().unwrap()) as usize;
            assert_eq!(&ready[place..place + 6], *what);
        }
        // Уже на месте — второй раз ничего не двигаем.
        assert!(matches!(streamable(&ready), Cow::Borrowed(_)));

        let long: Vec<u8> = [&[0, 0, 0, 0, 0, 0, 0, 1][..], &u64::from(at).to_be_bytes()].concat();
        let file = [head, sound, index(atom(b"co64", &long))].concat();
        let ready = streamable(&file);
        let entry = position(&ready, b"co64") + 12;
        let place = u64::from_be_bytes(ready[entry..entry + 8].try_into().unwrap());
        assert_eq!(&ready[usize::try_from(place).unwrap()..][..5], b"first");
    }

    #[test]
    fn other_and_broken_files_stay_as_they_are() {
        for bytes in [
            &b"OggS\0\0\0"[..],
            b"\x1aE\xdf\xa3webm",
            b"",
            b"\0\0\0\x08moov",
            b"\0\0\0\x08mdat\0\0\xff\xffmoov",
        ] {
            assert!(matches!(streamable(bytes), Cow::Borrowed(_)), "{bytes:?}");
        }
    }
}
