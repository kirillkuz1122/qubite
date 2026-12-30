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
export const RELEASES: ReleaseNote[] = [
  {
    id: 'r-0-9-1',
    release: '0.9.1',
    title: 'Живая расшифровка уроков и удобная панель',
    date: '30 декабря 2026',
    apk: '0.2.105',
    items: [
      {
        id: 'tinyasr-lessons',
        title: 'Расшифровка уроков прямо на ходу и без интернета',
        summary:
          'Включаете запись урока в тетради — речь сразу превращается в текст прямо на устройстве (офлайн-модель Telegram), а Нейт тут же видит, о чём идёт урок, и отвечает по контексту.',
        place: 'Рисование · Урок',
        platform: 'android',
        tryIt: { kind: 'android-drawing', label: 'Открыть тетрадь' },
      },
      {
        id: 'compact-selection',
        title: 'Компактная панель выделенного в один ряд',
        summary:
          'Вместо двух перегруженных строк осталась одна аккуратная полоса: большая кнопка «Нейт» раскрывает «Реши / Проверь / Подскажи / Объясни» нажатием или зажатием, цвета свёрнуты в одну кнопку, а «Оставить фигурой» стало значком.',
        place: 'Рисование',
        platform: 'android',
        tryIt: { kind: 'android-tour', topic: 'ask', label: 'Попробовать' },
      },
      {
        id: 'whats-new-history',
        title: 'История версий «Что нового» с кнопкой «Попробовать»',
        summary:
          'Нажмите на версию в Настройках — откроется понятный список изменений по текущей и прошлым версиям, и каждую новинку можно сразу открыть на месте.',
        place: 'Настройки',
        platform: 'all',
      },
    ],
  },
  {
    id: 'r-0-9',
    release: '0.9',
    title: 'Нейт рисует сам, Копия телефона и превью всех файлов',
    date: '29–30 декабря 2026',
    apk: '0.2.104',
    items: [
      {
        id: 'neit-draws',
        title: 'Нейт рисует прямо на листе',
        summary:
          'Попросите Нейта нарисовать схему, чертёж, график или таблицу — стилус плавно выводит линии и подписи на глазах, а весь результат отменяется одним касанием.',
        place: 'Рисование · Нейт',
        platform: 'android',
        tryIt: { kind: 'android-drawing', label: 'Открыть Рисование' },
      },
      {
        id: 'phone-copy',
        title: 'Автокопия телефона на ваш Диск',
        summary:
          'Фото, видео, загрузки, документы, диктофон и контакты сами копируются на Диск по Wi-Fi с продолжением после обрыва — при смене телефона всё легко вернуть обратно.',
        place: 'Диск · Телефон',
        platform: 'android',
        tryIt: { kind: 'android-copy', label: 'Открыть копию' },
      },
      {
        id: 'drive-doc-previews',
        title: 'Сжатые превью для Word, Excel, презентаций, текста и ZIP',
        summary:
          'Документы, таблицы, код, книги и архивы показывают аккуратные превью прямо в списке и сетке Диска — видно содержимое файла ещё до скачивания.',
        place: 'Диск',
        platform: 'all',
        tryIt: { kind: 'section', section: 'drive', label: 'Открыть Диск' },
      },
      {
        id: 'live-start-notices',
        title: 'Мгновенный запуск и живые уведомления',
        summary:
          'Вместо чёрного экрана приложение сразу открывает живую заставку, быстрее подгружает сайт и держит постоянную связь для напоминаний и сообщений агента.',
        place: 'Приложение',
        platform: 'android',
        tryIt: { kind: 'section', section: 'today', label: 'На Сегодня' },
      },
    ],
  },
  {
    id: 'r-0-8-3',
    release: '0.8.3',
    title: 'Временный ластик, порядок в меню «…» и быстрый счёт',
    date: '29 декабря 2026',
    apk: '0.2.98',
    items: [
      {
        id: 'hold-eraser',
        title: 'Временный ластик по зажатию пальца',
        summary:
          'Зажмите палец на листе, пока рисуете — включится ластик; убрали палец и перо — снова вернулась ручка. Настраивается в «Кнопка пера и жесты».',
        place: 'Рисование',
        platform: 'android',
        tryIt: { kind: 'android-tour', topic: 'pick', label: 'Попробовать' },
      },
      {
        id: 'clean-more-menu',
        title: 'Переработанное меню «…» в тетради',
        summary:
          'Настройки бумаги, жестов, экспорта и обучения разложены по коротким понятным группам вместо одного длинного списка.',
        place: 'Рисование',
        platform: 'android',
        tryIt: { kind: 'android-drawing', label: 'Открыть тетрадь' },
      },
      {
        id: 'fast-math-palette',
        title: 'Быстрый счёт на листе и палитра всегда на месте',
        summary:
          'Примеры со знаком «=» распознаются и пересчитываются быстрее, а палитра цветов остаётся под рукой при переключении инструментов, чтобы удобно заливать фигуры.',
        place: 'Рисование',
        platform: 'android',
        tryIt: { kind: 'android-tour', topic: 'sums', label: 'Попробовать' },
      },
    ],
  },
  {
    id: 'r-0-8',
    release: '0.8',
    title: 'Qubite Диск, лёгкое управление на телефоне и кисти зажатием',
    date: '29 декабря 2026',
    apk: '0.2.94',
    items: [
      {
        id: 'qubite-drive',
        title: 'Qubite Диск: свои файлы, папки и ссылки с паролем',
        summary:
          'Личное хранилище на 1 ТБ: загрузка больших файлов и папок с продолжением после обрыва, поиск, корзина и гостевые ссылки с паролем и сроком действия.',
        place: 'Диск',
        platform: 'all',
        tryIt: { kind: 'section', section: 'drive', label: 'Открыть Диск' },
      },
      {
        id: 'mobile-ease',
        title: 'Шторка уведомлений, свой док и панель разделов',
        summary:
          'На телефоне потяните сверху для шторки уведомлений, зажмите нижний док, чтобы собрать свои разделы, или потяните вверх — все разделы сразу под пальцем.',
        place: 'Телефон и сайт',
        platform: 'all',
        tryIt: { kind: 'web-tour', label: 'Пройти знакомство' },
      },
      {
        id: 'hold-voice-command',
        title: 'Голосовая запись по зажатию оранжевой кнопки и новый Command',
        summary:
          'Зажмите оранжевую кнопку внизу, не раскрывая меню — сразу пойдёт запись голоса; отпустили — отправилось, увели палец в сторону — отмена. В строке Command появились быстрые чипы «Дело», «Мысль» и «Найти».',
        place: 'Command',
        platform: 'all',
        tryIt: { kind: 'command', label: 'Открыть Command' },
      },
      {
        id: 'brushes-hold-drag',
        title: 'Кисти за одной кнопкой и заливка перетаскиванием цвета',
        summary:
          'Зажмите кнопку кисти и ведите к ручке, маркеру или карандашу без отрыва пальца. А чтобы залить фигуру, просто перетащите кружок цвета с палитры внутрь контура.',
        place: 'Рисование',
        platform: 'android',
        tryIt: { kind: 'android-tour', topic: 'pens', label: 'Попробовать' },
      },
    ],
  },
  {
    id: 'r-0-6',
    release: '0.6–0.7',
    title: 'Калькулятор на листе, обучение почерку и живые пробы',
    date: '28 декабря 2026',
    apk: '0.2.45',
    items: [
      {
        id: 'sheet-calc',
        title: 'Калькулятор прямо на листе',
        summary:
          'Напишите пример и «=» — ответ допишется рядом оранжевым вашим почерком. Поправите число — ответ пересчитается сам, а «x = 5» запомнится для строк ниже.',
        place: 'Рисование',
        platform: 'android',
        tryIt: { kind: 'android-tour', topic: 'sums', label: 'Попробовать' },
      },
      {
        id: 'my-handwriting',
        title: 'Почерк учится сам по вашим конспектам',
        summary:
          'Заполните прописи или просто ведите конспекты — программа запоминает ваши буквы, чтобы Нейт и калькулятор писали вашей рукой.',
        place: 'Рисование · Мой почерк',
        platform: 'android',
        tryIt: { kind: 'android-copybook', label: 'Открыть прописи' },
      },
      {
        id: 'interactive-tour',
        title: 'Живое обучение жестам с кнопкой «Попробовать»',
        summary:
          'У каждой кнопки и жеста в Рисовании есть наглядная анимация и пробный лист, который сам подсказывает шаг и радуется, когда получилось.',
        place: 'Рисование · Обучение',
        platform: 'android',
        tryIt: { kind: 'android-tour', topic: 'write', label: 'Попробовать' },
      },
    ],
  },
  {
    id: 'r-0-4',
    release: '0.4–0.5',
    title: 'Запись уроков, общая доска, виджет и правка готовых линий',
    date: '27 декабря 2026',
    apk: '0.2.30',
    items: [
      {
        id: 'lesson-audio-sync',
        title: 'Звук урока привязан к вашим записям',
        summary:
          'Записывайте объяснение преподавателя прямо в тетради: потом достаточно коснуться слова в конспекте, чтобы услышать, что говорили в тот момент.',
        place: 'Рисование · Урок',
        platform: 'android',
        tryIt: { kind: 'android-drawing', label: 'Открыть тетрадь' },
      },
      {
        id: 'reline-after',
        title: 'Толщину и плавность можно менять уже после рисования',
        summary:
          'Обведите готовую линию и нажмите «Линия» — можно поправить толщину, стабилизацию и нажим без перерисовывания.',
        place: 'Рисование',
        platform: 'android',
        tryIt: { kind: 'android-tour', topic: 'line', label: 'Попробовать' },
      },
      {
        id: 'phone-inbox-widgets',
        title: 'Чужие уведомления во «Входящие» и значки разделов',
        summary:
          'Важные уведомления выбранных приложений автоматически складываются во «Входящие», а любой раздел Qubite можно вынести отдельным значком на рабочий стол.',
        place: 'Телефон и планшет',
        platform: 'android',
        tryIt: { kind: 'android-inbox', label: 'Настроить' },
      },
    ],
  },
];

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
