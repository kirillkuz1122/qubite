/** Подписи колокольчика (PLAN-004). */
import type { components } from '@qubite/api-client';

type NoticeItem = components['schemas']['NoticeItem'];

const TIME = new Intl.DateTimeFormat('ru-RU', { hour: '2-digit', minute: '2-digit' });

/** «15:45»; день стоит в заголовке ([`byDay`]). */
export const noticeWhen = (iso: string) => TIME.format(new Date(iso));

/** Строка под заголовком: «в 16:00 · сходить куда-то — за час, с запасом на дорогу». */
export function noticeLine(n: Pick<NoticeItem, 'body' | 'why' | 'held'>): string {
  return [n.body, n.why, n.held && 'пришло в тишину'].filter(Boolean).join(' · ');
}

const DAY = new Intl.DateTimeFormat('ru-RU', { day: 'numeric', month: 'long' });

/** Уведомления по дням, в том порядке, в каком пришли: «Сегодня», «Вчера», «27 декабря». */
export function byDay<T extends { created_at: string }>(
  items: T[],
  now = new Date(),
): { day: string; items: T[] }[] {
  const yesterday = new Date(now.getFullYear(), now.getMonth(), now.getDate() - 1).toDateString();
  const days: { day: string; items: T[] }[] = [];
  for (const item of items) {
    const at = new Date(item.created_at);
    const date = at.toDateString();
    const day =
      date === now.toDateString() ? 'Сегодня' : date === yesterday ? 'Вчера' : DAY.format(at);
    const last = days.at(-1);
    if (last?.day === day) last.items.push(item);
    else days.push({ day, items: [item] });
  }
  return days;
}
