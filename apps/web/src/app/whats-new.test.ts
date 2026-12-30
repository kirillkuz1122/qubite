import { describe, expect, it, vi } from 'vitest';
import type { QubiteAndroid } from './android';
import type { ShellApi } from './context';
import { RELEASES, actionLabel, compareVersions, releaseStatuses, runTryAction } from './whats-new';

describe('whats-new', () => {
  it('сравнивает номера версий APK по частям, а не строкой', () => {
    expect(compareVersions('0.2.104', '0.2.98')).toBeGreaterThan(0);
    expect(compareVersions('0.2.104', '0.2.104')).toBe(0);
    expect(compareVersions('0.2.104', '0.2.105')).toBeLessThan(0);
    expect(compareVersions('v0.2.105-full', '0.2.105')).toBe(0);
  });

  it('помечает установленную, будущую и прошлые версии для приложения', () => {
    const map = releaseStatuses(RELEASES, '0.2.104');
    expect(map['r-0-9-2']).toBe('upcoming');
    expect(map['r-0-9-1']).toBe('upcoming');
    expect(map['r-0-9']).toBe('current');
    expect(map['r-0-8-3']).toBe('past');
    expect(map['r-0-8']).toBe('past');
  });

  it('на сайте помечает самую свежую версию актуальной, остальные — прошлыми', () => {
    const map = releaseStatuses(RELEASES);
    expect(map[RELEASES[0]!.id]).toBe('current');
    for (const r of RELEASES.slice(1)) {
      expect(map[r.id]).toBe('past');
    }
  });

  it('переходит в нужный раздел или пробу на устройстве и аккуратно работает в браузере', () => {
    const shell = {
      go: vi.fn(),
      write: vi.fn(),
      tour: vi.fn(),
      cheer: vi.fn(),
      fly: vi.fn(),
      wide: true,
    } satisfies ShellApi;
    const app = {
      openTour: vi.fn(),
      openDrawing: vi.fn(),
      openCopybook: vi.fn(),
      openCopy: vi.fn(),
      openPhoneInbox: vi.fn(),
    } as unknown as QubiteAndroid;

    runTryAction({ kind: 'android-tour', topic: 'ask' }, { shell, app });
    expect(app.openTour).toHaveBeenCalledWith('ask');

    // В старом APK без openTour открывает Рисование
    runTryAction(
      { kind: 'android-tour', topic: 'pens' },
      { shell, app: { openDrawing: app.openDrawing } as unknown as QubiteAndroid },
    );
    expect(app.openDrawing).toHaveBeenCalled();

    // В браузере переходит на раздел /ink
    runTryAction({ kind: 'android-tour', topic: 'pens' }, { shell });
    expect(shell.go).toHaveBeenCalledWith('ink');

    runTryAction({ kind: 'section', section: 'drive' }, { shell });
    expect(shell.go).toHaveBeenCalledWith('drive');

    runTryAction({ kind: 'command' }, { shell });
    expect(shell.write).toHaveBeenCalled();

    runTryAction({ kind: 'web-tour' }, { shell });
    expect(shell.tour).toHaveBeenCalled();

    runTryAction({ kind: 'android-copy' }, { shell, app });
    expect(app.openCopy).toHaveBeenCalled();

    expect(actionLabel({ kind: 'android-tour', topic: 'ask', label: 'Попробовать' }, true)).toBe(
      'Попробовать',
    );
    expect(actionLabel({ kind: 'android-tour', topic: 'ask', label: 'Попробовать' }, false)).toBe(
      'Открыть Рисование',
    );
  });
});
