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
  /* С версии 0.2 раздел «Рисование» — страница сайта, а планшет даёт ей свои тетради (D-1163). */
  /** Тетради на устройстве: {@link InkShelf} строкой JSON. */
  inkList?(): string;
  /** Открыть лист на месте: x, y, ширина и высота в единицах листа. */
  openInkAt?(id: string, page: string, x: number, y: number, w: number, h: number): void;
  /** Новая тетрадь (`pages`) или черновик (`canvas`) на этой бумаге — и сразу открыть. */
  createInk?(kind: string, paper: string): void;
  /** Выбрать PDF и сделать из него тетрадь. */
  importInk?(): void;
  renameInk?(id: string, title: string): void;
  /** В корзину; то, что уже в ней, — насовсем. */
  deleteInk?(id: string): void;
  /* С версии 0.3: папки и корзина. */
  /** Переложить в папку; пустая строка — достать из папки. */
  moveInk?(id: string, folder: string): void;
  /** Вернуть из корзины. */
  restoreInk?(id: string): void;
  /** Открыть под сайтом место для письма от руки; ответ — событие `qubite:hand` (hand.ts). */
  writeByHand?(): void;
  closeHand?(): void;
  /** Прописи «Мой почерк». */
  openCopybook?(): void;
  /** Открыть живую пробу обучения в Рисовании по ключу темы (например «ask», «pens», «sums»). */
  openTour?(topic: string): void;
  /* С версии 0.5: настройки планшета. */
  /** Что включено на этом планшете: {@link DeviceState} строкой JSON. */
  device?(): string;
  /** Присылать уведомления Qubite; Android спросит разрешение. Итог — событие `qubite:device`. */
  setNotices?(on: boolean): void;
  /** Починить уведомления: разрешение, автозапуск Xiaomi или батарея без ограничений. */
  fixNotice?(what: 'allow' | 'autostart' | 'battery'): void;
  /** Переключатель «Всегда на связи» (служба в фоне с WebSocket). */
  setLive?(on: boolean): void;
  /** Отправить пробное уведомление и замерить задержку; итог — событие `qubite:device`. */
  testNotice?(): void;
  /** Выбрать приложения, чьи уведомления попадают во «Входящие». */
  openPhoneInbox?(): void;
  /** «Для разработки» (с 0.7): показать программе свои щипки. */
  openLab?(): void;
  /** Копия телефона на Диске: что и когда копировать, вернуть файлы. */
  openCopy?(): void;
  /** Вынести раздел отдельным значком на рабочий стол. */
  pinSection?(path: string): void;
  /** Поставить виджет быстрой записи. */
  pinWidget?(): void;
  /** Есть ли новая версия приложения; ответ — событие `qubite:device`. */
  checkUpdate?(): void;
  /** Скачать новую версию и поставить; ход — теми же событиями. */
  installUpdate?(): void;
  /** Открыть файл сервера (`/api/…`) в другой программе: PDF это окно показать не умеет. */
  openFile?(path: string, name: string, type: string): void;
}

/** Диагностика уведомлений на телефоне (FRONT.md §E). */
export interface NoticeHealth {
  allowed: boolean;
  /** Приложение без ограничений батареи. */
  battery: boolean;
  autostart: 'on' | 'off' | 'unknown';
  live: 'on' | 'off' | 'waiting';
  last: string | null;
  test: number | null;
}

/** Состояние планшета для «Настройки → Планшет». */
export interface DeviceState {
  /** on — приходят, off — выключены, denied — Android запретил. */
  notices: 'on' | 'off' | 'denied';
  /** Подробности доставки уведомлений и живой связи (с 0.8.4). */
  notice?: NoticeHealth;
  /** Сколько приложений пишут во «Входящие»; доступ к уведомлениям может быть не дан. */
  phone: { apps: number; allowed: boolean };
  /** Рабочий стол умеет принимать значки и виджеты. */
  pins: boolean;
  /** Само приложение и его обновление. */
  app?: AppUpdate;
  /** Копия телефона на Диске. */
  copy?: PhoneCopyState;
}

export interface PhoneCopyState {
  going: boolean;
  part: number;
  stop: string | null;
  last: number;
}

export interface AppUpdate {
  /** Какая версия стоит. */
  version: string;
  /** Какая вышла; `null` — новее не нашлось или ещё не спрашивали. */
  latest: string | null;
  step: 'quiet' | 'asking' | 'fresh' | 'found' | 'loading' | 'installing';
  /** Доля скачанного, 0…1. */
  part: number;
  /** Скачано целиком, осталось поставить (с 0.2.50). */
  ready?: boolean;
  /** Почему не вышло. */
  problem: string | null;
}

/** Состояние планшета изменилось: человек вернулся из системного окна. */
export const DEVICE_CHANGED = 'qubite:device';

/** Тетради устройства: они здесь раньше, чем на сервере, и видны без сети. */
export interface InkShelf {
  /** Обмен с сервером: idle — всё отправлено. */
  state: 'idle' | 'busy' | 'offline' | 'signed_out' | 'error';
  /** Бумага прошлой тетради. */
  paper: string;
  items: {
    id: string;
    title: string;
    kind: 'pages' | 'canvas';
    pages: number;
    updated_at: string;
    /** Адрес обложки: её отдаёт само приложение. */
    cover: string | null;
    /** До 0.3 папок и корзины не было. */
    folder?: string;
    trashed_at?: string | null;
    /** С 0.5: своя (`owner`) или что разрешил хозяин. */
    access?: string;
  }[];
}

declare global {
  interface Window {
    QubiteAndroid?: QubiteAndroid;
    /** Приложение просит открыть раздел: значок раздела, уведомление, пункт меню рисунка. */
    qubiteGo?: (href: string) => void;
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
