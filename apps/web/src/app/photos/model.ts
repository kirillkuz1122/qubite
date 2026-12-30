/** «Фото» (Этап 4, D-1253): группировка по месяцам и дням, длительность видео и подписи. */
import type { DriveItem } from '../drive/api';

const MONTH_NOM = [
  'Январь',
  'Февраль',
  'Март',
  'Апрель',
  'Май',
  'Июнь',
  'Июль',
  'Август',
  'Сентябрь',
  'Октябрь',
  'Ноябрь',
  'Декабрь',
];

const MONTH_GEN = [
  'января',
  'февраля',
  'марта',
  'апреля',
  'мая',
  'июня',
  'июля',
  'августа',
  'сентября',
  'октября',
  'ноября',
  'декабря',
];

export interface PhotoDayGroup {
  key: string;
  label: string;
  items: DriveItem[];
}

export interface PhotoMonthGroup {
  key: string;
  label: string;
  days: PhotoDayGroup[];
}

/** Дата съёмки, если есть EXIF/видео, иначе дата самого файла. */
export function photoDate(item: Pick<DriveItem, 'taken_at' | 'modified_at'>): Date {
  return new Date(item.taken_at ?? item.modified_at);
}

export function isVideo(item: Pick<DriveItem, 'mime'>): boolean {
  return item.mime.toLowerCase().startsWith('video/');
}

/** «0:42», «1:05:09»; null — длительность неизвестна. */
export function formatDuration(ms: number | null | undefined): string | null {
  if (ms == null || ms < 0 || !Number.isFinite(ms)) return null;
  const totalSec = Math.round(ms / 1000);
  const hours = Math.floor(totalSec / 3600);
  const mins = Math.floor((totalSec % 3600) / 60);
  const secs = totalSec % 60;
  const pad = (n: number) => String(n).padStart(2, '0');
  return hours > 0 ? `${hours}:${pad(mins)}:${pad(secs)}` : `${mins}:${pad(secs)}`;
}

function dayStartMs(d: Date): number {
  return new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime();
}

export function dayHeading(date: Date, now = new Date()): string {
  const diffDays = Math.round((dayStartMs(now) - dayStartMs(date)) / 86_400_000);
  if (diffDays === 0) return 'Сегодня';
  if (diffDays === 1) return 'Вчера';
  const base = `${date.getDate()} ${MONTH_GEN[date.getMonth()]}`;
  return date.getFullYear() === now.getFullYear() ? base : `${base} ${date.getFullYear()}`;
}

export function monthHeading(date: Date, now = new Date()): string {
  const name = MONTH_NOM[date.getMonth()]!;
  return date.getFullYear() === now.getFullYear() ? name : `${name} ${date.getFullYear()}`;
}

/** Разложить отсортированную ленту (новые сверху) по месяцам и дням. */
export function groupByMonthDay(items: readonly DriveItem[], now = new Date()): PhotoMonthGroup[] {
  const months: PhotoMonthGroup[] = [];
  for (const item of items) {
    const d = photoDate(item);
    const mKey = `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}`;
    const dKey = `${mKey}-${String(d.getDate()).padStart(2, '0')}`;
    let month = months.at(-1);
    if (!month || month.key !== mKey) {
      month = { key: mKey, label: monthHeading(d, now), days: [] };
      months.push(month);
    }
    let day = month.days.at(-1);
    if (!day || day.key !== dKey) {
      day = { key: dKey, label: dayHeading(d, now), items: [] };
      month.days.push(day);
    }
    day.items.push(item);
  }
  return months;
}

/** «1 снимок», «4 снимка», «12 снимков». */
export function shotCount(n: number): string {
  const abs = Math.abs(n) % 100;
  const last = abs % 10;
  if (abs >= 11 && abs <= 19) return `${n} снимков`;
  if (last === 1) return `${n} снимок`;
  if (last >= 2 && last <= 4) return `${n} снимка`;
  return `${n} снимков`;
}
