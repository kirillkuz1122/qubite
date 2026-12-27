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

/** Имя и расширение по отдельности: длинное имя сокращается посередине, расширение видно всегда. */
export function splitName(name: string): [string, string] {
  const dot = name.lastIndexOf('.');
  return dot > 0 && name.length - dot <= 6 ? [name.slice(0, dot), name.slice(dot)] : [name, ''];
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
