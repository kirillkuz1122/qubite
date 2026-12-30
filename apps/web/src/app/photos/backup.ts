/** Состояние резервной копии телефона для раздела «Фото»: поля из `Copier.brief` в Android. */
import type { PhoneCopyState } from '../android';

/** То, что приложение присылает сверх `PhoneCopyState` из `android.ts`; старые версии этих полей не шлют. */
export interface PhotoCopyState extends PhoneCopyState {
  /** Автоматическая копия новых фото и видео включена на устройстве. */
  auto?: boolean;
  /** Android дал доступ к файлам телефона. */
  allowed?: boolean;
  /** Можно копировать по мобильной сети. */
  mobile?: boolean;
  /** Заход остановился, но сам продолжится, когда появится связь. */
  wait?: boolean;
  /** Не удалось за последний заход. */
  failed?: number;
  /** Скопировано нового за последний заход. */
  fresh?: number;
}

export type BackupKind = 'off' | 'needs_access' | 'copying' | 'waiting' | 'stopped' | 'on';
export type BackupTone = 'info' | 'ok' | 'warn' | 'bad';

export interface BackupSummary {
  kind: BackupKind;
  tone: BackupTone;
  title: string;
  detail: string;
  /** Надпись на главной кнопке карточки: ведёт в настройки копии на устройстве. */
  action: string;
  /** Можно ли выключить автокопию прямо из «Фото». */
  canDisable: boolean;
}

/** «сегодня в 14:20», «вчера в 09:05», «30 декабря в 14:20». */
export function lastCopyText(last: number, now = Date.now()): string | null {
  if (!Number.isFinite(last) || last <= 0) return null;
  const date = new Date(last);
  const today = new Date(now);
  const sameDay = (a: Date, b: Date) =>
    a.getFullYear() === b.getFullYear() &&
    a.getMonth() === b.getMonth() &&
    a.getDate() === b.getDate();
  const time = `${String(date.getHours()).padStart(2, '0')}:${String(date.getMinutes()).padStart(2, '0')}`;
  if (sameDay(date, today)) return `сегодня в ${time}`;
  const yesterday = new Date(today.getFullYear(), today.getMonth(), today.getDate() - 1);
  if (sameDay(date, yesterday)) return `вчера в ${time}`;
  const day = date.toLocaleDateString('ru-RU', { day: 'numeric', month: 'long' });
  return date.getFullYear() === today.getFullYear()
    ? `${day} в ${time}`
    : `${day} ${date.getFullYear()} в ${time}`;
}

/** Что показать в карточке «Фото»: состояние фоновой копии простыми словами. */
export function backupSummary(copy: PhotoCopyState, now = Date.now()): BackupSummary {
  const last = lastCopyText(copy.last, now);
  if (!copy.auto) {
    return {
      kind: 'off',
      tone: 'info',
      title: 'Резервная копия выключена',
      detail: last
        ? `Последняя копия: ${last}. Включите на телефоне, чтобы новые фото и видео копировались сами.`
        : 'Новые фото и видео с камеры будут копироваться на Диск сами. Включите на телефоне и разрешите доступ к файлам.',
      action: 'Включить',
      canDisable: false,
    };
  }
  if (copy.allowed === false) {
    return {
      kind: 'needs_access',
      tone: 'warn',
      title: 'Нужен доступ к файлам',
      detail: 'Android не даёт читать новые фото и видео. Разрешите доступ в настройках копии.',
      action: 'Разрешить',
      canDisable: true,
    };
  }
  if (copy.going) {
    const percent = Math.round(Math.min(Math.max(copy.part, 0), 1) * 100);
    return {
      kind: 'copying',
      tone: 'info',
      title: 'Копирую фото и видео на Диск',
      detail: percent > 0 ? `Скопировано ${percent}%` : 'Смотрю, что нового на телефоне',
      action: 'Настройки',
      canDisable: true,
    };
  }
  if (copy.stop) {
    const wait = copy.wait === true;
    return {
      kind: wait ? 'waiting' : 'stopped',
      tone: wait ? 'warn' : 'bad',
      title: wait ? 'Жду связь с Диском' : 'Резервная копия остановилась',
      detail: copy.stop,
      action: 'Настройки',
      canDisable: true,
    };
  }
  const parts = ['Новые фото и видео с камеры копируются на Диск'];
  if (last) parts.push(`последняя копия: ${last}`);
  if ((copy.failed ?? 0) > 0) parts.push(`не удалось файлов: ${copy.failed}`);
  return {
    kind: 'on',
    tone: 'ok',
    title: 'Резервная копия включена',
    detail: `${parts.join(' · ')}.`,
    action: 'Настройки',
    canDisable: true,
  };
}
