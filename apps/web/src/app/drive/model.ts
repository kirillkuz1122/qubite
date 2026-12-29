/** «Диск»: что за файл и как написать его размер. Без запросов и разметки. */
import type { IconName } from '@qubite/ui';
import type { DriveItem } from './api';

export type DriveKind = 'folder' | 'image' | 'video' | 'audio' | 'pdf' | 'text' | 'other';

export function kindOf(item: Pick<DriveItem, 'kind' | 'mime'>): DriveKind {
  if (item.kind === 'folder') return 'folder';
  const [group] = item.mime.split('/');
  if (group === 'image' || group === 'video' || group === 'audio' || group === 'text') return group;
  if (item.mime === 'application/pdf') return 'pdf';
  if (item.mime === 'application/json') return 'text';
  return 'other';
}

export const KIND_NAME: Record<DriveKind, string> = {
  folder: 'Папка',
  image: 'Картинка',
  video: 'Видео',
  audio: 'Звук',
  pdf: 'PDF',
  text: 'Текст',
  other: 'Файл',
};

const UNITS = ['Б', 'КБ', 'МБ', 'ГБ', 'ТБ'];

/** «0 Б», «512 Б», «1,4 МБ», «12 ГБ»: до десяти — с десятыми, дальше целое. */
export function sizeText(bytes: number): string {
  let value = Math.max(0, bytes);
  let unit = 0;
  while (value >= 1024 && unit < UNITS.length - 1) {
    value /= 1024;
    unit += 1;
  }
  const digits = unit > 0 && value < 9.95 ? 1 : 0;
  return `${value.toFixed(digits).replace('.', ',').replace(',0', '')} ${UNITS[unit]}`;
}

const MONTHS = ['янв', 'фев', 'мар', 'апр', 'мая', 'июн', 'июл', 'авг', 'сен', 'окт', 'ноя', 'дек'];

/** «сегодня», «вчера», «20 ноя», а прошлые годы — «20.11.2025». */
export function dayText(iso: string, now = new Date()): string {
  const at = new Date(iso);
  const start = (day: Date) => new Date(day.getFullYear(), day.getMonth(), day.getDate()).getTime();
  const ago = Math.round((start(now) - start(at)) / 86_400_000);
  if (ago === 0) return 'сегодня';
  if (ago === 1) return 'вчера';
  return at.getFullYear() === now.getFullYear()
    ? `${at.getDate()} ${MONTHS[at.getMonth()]}`
    : at.toLocaleDateString('ru');
}

/** Столько знаков входит в строку самой узкой карточки: в первой место занимает ещё и «…». */
const FIRST_LINE = 14;
const SECOND_LINE = 17;

/**
 * Имя для карточки — не больше двух строк. Перенос — после пробела, «_» или «-», если так имя
 * помещается; длинное сокращается в середине, конец и расширение остаются: «Конспект по ф…класс.pdf».
 */
export function cardName(name: string): string {
  const letters = Array.from(name);
  if (letters.length <= FIRST_LINE) return name;
  let at = FIRST_LINE;
  while (at > 0 && !' _-'.includes(letters[at - 1]!)) at -= 1;
  const long = letters.length > FIRST_LINE + SECOND_LINE;
  if (long ? at < FIRST_LINE / 2 : letters.length - at > SECOND_LINE) at = FIRST_LINE;
  let rest = letters.slice(at);
  if (rest.length > SECOND_LINE) {
    const dot = rest.lastIndexOf('.');
    const tail = (dot > 0 && rest.length - dot <= 6 ? rest.length - dot : 0) + 6;
    rest = [...rest.slice(0, SECOND_LINE - 1 - tail), '…', ...rest.slice(-tail)];
  }
  return `${letters.slice(0, at).join('').trimEnd()}\n${rest.join('').trimStart()}`;
}

/** Значок, когда картинки нет. */
export const KIND_ICON: Record<DriveKind, IconName> = {
  folder: 'folder',
  image: 'image',
  video: 'play',
  audio: 'mic',
  pdf: 'docs',
  text: 'docs',
  other: 'docs',
};
