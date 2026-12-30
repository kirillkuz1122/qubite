import { describe, expect, it } from 'vitest';
import { backupSummary, lastCopyText, type PhotoCopyState } from './backup';

const copy = (over: Partial<PhotoCopyState> = {}): PhotoCopyState => ({
  going: false,
  part: 0,
  stop: null,
  last: 0,
  auto: true,
  allowed: true,
  mobile: false,
  wait: false,
  failed: 0,
  fresh: 0,
  ...over,
});

const now = new Date(2026, 11, 30, 15, 0).getTime();

describe('резервная копия телефона', () => {
  it('пишет время последней копии по-русски', () => {
    expect(lastCopyText(0, now)).toBeNull();
    expect(lastCopyText(Number.NaN, now)).toBeNull();
    expect(lastCopyText(new Date(2026, 11, 30, 14, 20).getTime(), now)).toBe('сегодня в 14:20');
    expect(lastCopyText(new Date(2026, 11, 29, 9, 5).getTime(), now)).toBe('вчера в 09:05');
    expect(lastCopyText(new Date(2026, 10, 30, 12, 0).getTime(), now)).toBe('30 ноября в 12:00');
    expect(lastCopyText(new Date(2025, 10, 30, 12, 0).getTime(), now)).toBe(
      '30 ноября 2025 в 12:00',
    );
  });

  it('зовёт включить на устройстве, пока копия выключена', () => {
    const view = backupSummary(copy({ auto: false, allowed: false }), now);
    expect(view).toMatchObject({
      kind: 'off',
      tone: 'info',
      action: 'Включить',
      canDisable: false,
    });
    expect(view.detail).toContain('Включите на телефоне');
  });

  it('просит доступ, если Android его забрал', () => {
    const view = backupSummary(copy({ allowed: false }), now);
    expect(view).toMatchObject({
      kind: 'needs_access',
      tone: 'warn',
      action: 'Разрешить',
      canDisable: true,
    });
  });

  it('показывает ход копирования и остановку', () => {
    expect(backupSummary(copy({ going: true, part: 0.42 }), now)).toMatchObject({
      kind: 'copying',
      detail: 'Скопировано 42%',
      action: 'Настройки',
    });
    expect(backupSummary(copy({ going: true, part: 0 }), now).detail).toBe(
      'Смотрю, что нового на телефоне',
    );
    expect(
      backupSummary(copy({ stop: 'Нет связи с Диском. Продолжу сам', wait: true }), now),
    ).toMatchObject({
      kind: 'waiting',
      tone: 'warn',
      title: 'Жду связь с Диском',
      detail: 'Нет связи с Диском. Продолжу сам',
    });
    expect(backupSummary(copy({ stop: 'Войдите в Qubite' }), now)).toMatchObject({
      kind: 'stopped',
      tone: 'bad',
      title: 'Резервная копия остановилась',
      detail: 'Войдите в Qubite',
    });
  });

  it('рассказывает, когда всё скопировано', () => {
    const view = backupSummary(
      copy({
        last: new Date(2026, 11, 30, 14, 20).getTime(),
        failed: 2,
      }),
      now,
    );
    expect(view).toMatchObject({
      kind: 'on',
      tone: 'ok',
      title: 'Резервная копия включена',
      action: 'Настройки',
      canDisable: true,
    });
    expect(view.detail).toContain('сегодня в 14:20');
    expect(view.detail).toContain('не удалось файлов: 2');
  });
});
