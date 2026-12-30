import releases from './releases.json';
import type { QubiteAndroid } from './android';
import type { ShellApi } from './context';
import type { ShellSectionId } from './sections';

/** Куда перейдёт человек, когда нажмёт «Попробовать» у новинки. */
export type TryAction =
  | { kind: 'section'; section: ShellSectionId; label?: string }
  | { kind: 'command'; label?: string }
  | { kind: 'web-tour'; label?: string }
  | { kind: 'android-tour'; topic: string; label?: string }
  | { kind: 'android-drawing'; label?: string }
  | { kind: 'android-copybook'; label?: string }
  | { kind: 'android-copy'; label?: string }
  | { kind: 'android-inbox'; label?: string }
  | { kind: 'android-lab'; label?: string };

export interface ReleaseItem {
  id: string;
  /** Короткое название изменения простыми словами. */
  title: string;
  /** Понятное объяснение: что именно появилось и чем полезно. */
  summary: string;
  /** В каком разделе это живёт. */
  place: string;
  /** Где особенно заметно: везде, на планшете/телефоне или на сайте. */
  platform?: 'all' | 'android' | 'web';
  /** Действие по кнопке «Попробовать» / «Открыть». */
  tryIt?: TryAction;
}

export interface ReleaseNote {
  id: string;
  /** Номер выпуска (например «0.9» или «0.8.3»). */
  release: string;
  /** Главная тема выпуска. */
  title: string;
  /** Когда вышло. */
  date: string;
  /** Минимальная версия APK, с которой всё из выпуска есть в приложении. */
  apk: string;
  items: ReleaseItem[];
}

/**
 * История изменений Qubite: сверху свежее, ниже — предыдущие выпуски.
 * Писать простыми словами для человека, без внутренних номеров и жаргона.
 */
export const RELEASES: ReleaseNote[] = releases as ReleaseNote[];

/** Сравнение версий вида «0.2.104» и «0.2.98». Возвращает <0, 0 или >0. */
export function compareVersions(a: string, b: string): number {
  const parts = (v: string) =>
    v
      .replace(/^v/i, '')
      .split('-')[0]!
      .split('.')
      .map((n) => {
        const parsed = Number.parseInt(n, 10);
        return Number.isFinite(parsed) ? parsed : 0;
      });
  const pa = parts(a);
  const pb = parts(b);
  const len = Math.max(pa.length, pb.length);
  for (let i = 0; i < len; i++) {
    const diff = (pa[i] ?? 0) - (pb[i] ?? 0);
    if (diff !== 0) return diff;
  }
  return 0;
}

export type ReleaseBadge = 'current' | 'upcoming' | 'past';

/** Определяет статус каждого выпуска относительно установленного APK (или для веба). */
export function releaseStatuses(
  releases: ReleaseNote[],
  installedApk?: string,
): Record<string, ReleaseBadge> {
  const result: Record<string, ReleaseBadge> = {};
  if (!installedApk) {
    releases.forEach((r, i) => {
      result[r.id] = i === 0 ? 'current' : 'past';
    });
    return result;
  }
  let markedCurrent = false;
  for (const r of releases) {
    if (compareVersions(r.apk, installedApk) > 0) {
      result[r.id] = 'upcoming';
    } else if (!markedCurrent) {
      result[r.id] = 'current';
      markedCurrent = true;
    } else {
      result[r.id] = 'past';
    }
  }
  return result;
}

/** Текст на кнопке действия у пункта списка «Что нового». */
export function actionLabel(action: TryAction, inAndroid: boolean): string {
  if (action.label) {
    if (!inAndroid && action.kind === 'android-tour') return 'Открыть Рисование';
    return action.label;
  }
  switch (action.kind) {
    case 'android-tour':
      return inAndroid ? 'Попробовать' : 'Открыть Рисование';
    case 'web-tour':
      return 'Попробовать';
    default:
      return 'Открыть';
  }
}

/** Перейти туда, где живёт выбранное изменение, или сразу запустить пробу. */
export function runTryAction(
  action: TryAction,
  env: { shell: ShellApi | null; app?: QubiteAndroid | undefined },
): void {
  const { shell, app } = env;
  switch (action.kind) {
    case 'section':
      shell?.go(action.section);
      return;
    case 'command':
      shell?.write();
      return;
    case 'web-tour':
      shell?.tour();
      return;
    case 'android-tour':
      if (app?.openTour) app.openTour(action.topic);
      else if (app?.openDrawing) app.openDrawing();
      else shell?.go('ink');
      return;
    case 'android-drawing':
      if (app?.openDrawing) app.openDrawing();
      else shell?.go('ink');
      return;
    case 'android-copybook':
      if (app?.openCopybook) app.openCopybook();
      else if (app?.openDrawing) app.openDrawing();
      else shell?.go('ink');
      return;
    case 'android-copy':
      if (app?.openCopy) app.openCopy();
      else shell?.go('drive');
      return;
    case 'android-inbox':
      if (app?.openPhoneInbox) app.openPhoneInbox();
      else shell?.go('inbox');
      return;
    case 'android-lab':
      if (app?.openLab) app.openLab();
      else shell?.go('settings');
      return;
  }
}
