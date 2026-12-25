/**
 * Мост с приложением Qubite для Android (APP-003): сайт открыт внутри него, а рисование — нативный
 * экран со стилусом. В обычном браузере моста нет, и всё это молча не делает ничего.
 * Другая сторона — `Bridge` в `apps/android/.../shell/MainActivity.kt`.
 */
export interface QubiteAndroid {
  version(): string;
  openDrawing(): void;
  openInk(id: string): void;
  /** Создать рисунок с этим ID и открыть его. */
  newInk(id: string, title: string, canvas: boolean): void;
  setTheme(dark: boolean): void;
  signedIn(account: string): void;
  /** Сохранить файл в «Загрузки»; содержимое — base64. */
  save(name: string, type: string, data: string): void;
}

declare global {
  interface Window {
    QubiteAndroid?: QubiteAndroid;
  }
}

export const androidApp = (): QubiteAndroid | undefined =>
  typeof window === 'undefined' ? undefined : window.QubiteAndroid;

/** Событие от приложения: человек вернулся с экрана рисования. */
export const DRAWING_CLOSED = 'qubite:drawing';

/** В приложении файл уходит через мост: окно приложения не умеет скачивать `blob:`. */
export function saveInApp(blob: Blob, name: string): boolean {
  const app = androidApp();
  if (!app) return false;
  const reader = new FileReader();
  reader.onload = () => app.save(name, blob.type, String(reader.result).split(',')[1] ?? '');
  reader.onerror = () => app.save('', '', '');
  reader.readAsDataURL(blob);
  return true;
}
