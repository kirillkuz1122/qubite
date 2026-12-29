import { describe, expect, it } from 'vitest';
import { byDay, noticeLine, noticeWhen } from './notice-view';
import { keyBytes } from './push';

describe('колокольчик (PLAN-004)', () => {
  it('строка под заголовком: подробности, почему, тишина', () => {
    expect(
      noticeLine({
        body: 'в 16:00',
        why: 'сходить куда-то — за час, с запасом на дорогу',
        held: false,
      }),
    ).toBe('в 16:00 · сходить куда-то — за час, с запасом на дорогу');
    expect(noticeLine({ body: '', why: '', held: true })).toBe('пришло в тишину');
  });

  it('время — у строки, день — в заголовке, порядок прежний', () => {
    const now = new Date('2026-10-20T12:00:00');
    const at = (local: string) => ({ created_at: new Date(local).toISOString() });
    expect(noticeWhen(at('2026-10-20T09:05:00').created_at)).toBe('09:05');
    const days = byDay(
      [
        at('2026-10-20T09:05:00'),
        at('2026-10-20T00:10:00'),
        at('2026-10-19T23:50:00'),
        at('2026-10-02T10:00:00'),
      ],
      now,
    );
    expect(days.map((one) => [one.day, one.items.length])).toEqual([
      ['Сегодня', 2],
      ['Вчера', 1],
      ['2 октября', 1],
    ]);
    expect(byDay([], now)).toEqual([]);
  });

  it('ключ сервера для подписки: base64url → 65 байт', () => {
    const key =
      'BDmf-bInVoMNkA7HR8OtWUZa1pkU8tv3Bey9fGBGM1LZ6XRhKH_x5ZIGBzbS_LPPEPZcbHjj_-R7l5T6uqrpzMw';
    const bytes = keyBytes(key);
    expect(bytes.length).toBe(65);
    expect(bytes[0]).toBe(4);
  });
});
