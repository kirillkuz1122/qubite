/** Все разделы Qubite: оболочка, строка Command и знакомство берут их отсюда. */
import type { CompanionKind, IconName } from '@qubite/ui';
import { SECTIONS as BASE, type SectionId } from './data';

export type ShellSectionId =
  SectionId | 'calendar' | 'drive' | 'english' | 'ink' | 'photos' | 'pult';

export interface ShellSection {
  id: ShellSectionId;
  path: string;
  name: string;
  /** Заголовок из точек. */
  title: string;
  icon: IconName;
  /** Чей это раздел. */
  who: CompanionKind;
}

const CALENDAR: ShellSection = {
  id: 'calendar',
  path: '/calendar',
  name: 'Календарь',
  title: 'КАЛЕНДАРЬ',
  icon: 'calendar',
  who: 'proto',
};
/* «Рисование» (INK-005): в приложении — экран со стилусом, на сайте — просмотр и поиск */
const INK: ShellSection = {
  id: 'ink',
  path: '/ink',
  name: 'Рисование',
  title: 'РИСОВАНИЕ',
  icon: 'ink',
  who: 'neit',
};
/* «Диск» (DRIVE-001): файлы на своём хранилище и ссылки на них */
const DRIVE: ShellSection = {
  id: 'drive',
  path: '/drive',
  name: 'Диск',
  title: 'ДИСК',
  icon: 'drive',
  who: 'neit',
};
/* «Фото» (Этап 4, D-1253): лента снимков и альбомы поверх Диска */
const PHOTOS: ShellSection = {
  id: 'photos',
  path: '/photos',
  name: 'Фото',
  title: 'ФОТО',
  icon: 'image',
  who: 'neit',
};
/* «Английский» — отдельный модуль, а не вкладка Агента (DS-013, находка 22, D-914) */
const ENGLISH: ShellSection = {
  id: 'english',
  path: '/english',
  name: 'Английский',
  title: 'АНГЛИЙСКИЙ',
  icon: 'learn',
  who: 'neit',
};
/* «Пульт» агентов (HAR-002, AOS-5) — модуль только для владельца (D-949) */
const PULT: ShellSection = {
  id: 'pult',
  path: '/pult',
  name: 'Пульт',
  title: 'ПУЛЬТ',
  icon: 'pult',
  who: 'proto',
};

/** Кто стоит следом за основным разделом. */
const AFTER: Partial<Record<SectionId, ShellSection[]>> = {
  planner: [CALENDAR],
  docs: [INK, DRIVE, PHOTOS, ENGLISH],
};

export const SECTIONS: ShellSection[] = [
  ...BASE.flatMap((section) => [section, ...(AFTER[section.id] ?? [])]),
  PULT,
];
