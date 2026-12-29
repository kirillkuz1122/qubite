/** Шаги знакомства (D-1235): телефон — жесты, которые человек тут же делает сам, ПК — где что лежит. */

export interface Point {
  x: number;
  y: number;
}

/** Что сейчас на экране. */
export interface TourNow {
  section: string;
  pad: boolean;
  shade: boolean;
  command: boolean;
}

/** Что было в начале шага и что с тех пор случилось. */
export interface TourLog {
  start: TourNow;
  pad: boolean;
  shade: boolean;
  command: boolean;
  back: boolean;
}

export interface PhoneStep {
  title: string;
  text: string;
  /** Путь пальца-подсказки по экрану; одна точка — палец держит на месте. */
  path: () => Point[];
  done: (now: TourNow, log: TourLog) => boolean;
}

/** Середина элемента; нет его на экране — запасная точка. */
function middle(selector: string, spare: Point): Point {
  const box = document.querySelector(selector)?.getBoundingClientRect();
  return box?.width ? { x: box.left + box.width / 2, y: box.top + box.height / 2 } : spare;
}
const dock = (nth: number): Point =>
  middle(`.q-dock .q-navb:nth-of-type(${nth})`, { x: 40 + nth * 50, y: innerHeight - 44 });

export const PHONE: PhoneStep[] = [
  {
    title: 'Док',
    text: 'Нажми на раздел внизу. Или веди по доку пальцем: где отпустишь, тот и откроется.',
    path: () => [dock(1), dock(3)],
    done: (now, log) => now.section !== log.start.section,
  },
  {
    title: 'Разделы',
    text: 'Веди от дока вверх: там все остальные. Не отрывай палец, доведи до нужного и отпусти.',
    path: () => [
      dock(2),
      { x: dock(2).x, y: dock(2).y - 110 },
      { x: innerWidth * 0.62, y: innerHeight - 170 },
    ],
    done: (now, log) => log.pad && !now.pad,
  },
  {
    title: 'Шторка',
    text: 'Смахни страницу вниз — выйдут уведомления. Обратно вверх или мимо — спрячутся.',
    path: () => [
      { x: innerWidth / 2, y: innerHeight * 0.16 },
      { x: innerWidth / 2, y: innerHeight * 0.62 },
    ],
    done: (now, log) => log.shade && !now.shade,
  },
  {
    title: 'Назад',
    text: 'Веди от левого края вправо — вернёшься туда, где был.',
    path: () => [
      { x: 32, y: innerHeight * 0.68 },
      { x: innerWidth * 0.72, y: innerHeight * 0.68 },
    ],
    done: (_now, log) => log.back,
  },
  {
    title: 'Command',
    text: 'Оранжевая кнопка записывает всё: дело, мысль, вопрос. Нажал — пишешь, зажал — говоришь.',
    path: () => [middle('.q-dock-cmd', { x: innerWidth - 44, y: innerHeight - 44 })],
    done: (now, log) => log.command && !now.command,
  },
];

/** Что лежит в разделе — одной строкой. */
export const ABOUT: Record<string, string> = {
  home: 'День одним взглядом: сводка, дела, сроки, погода.',
  today: 'Только сегодняшние дела — что успеть до вечера.',
  inbox: 'Сюда падает всё, что записал на бегу. Элик подскажет, куда разложить.',
  planner: 'Неделя, проекты и доска с карточками.',
  calendar: 'События, уроки и дела на одной сетке.',
  agent: 'Что агент сделал и почему. Любое его дело можно откатить.',
  docs: 'Заметки и документы. Открываются и без сети.',
  ink: 'Тетради с планшета: конспекты, формулы, PDF.',
  drive: 'Свои файлы и ссылки, чтобы ими делиться.',
  english: 'Уроки, глаголы и разговор с Нейтом.',
  settings: 'Тема, голос, помощники и аккаунт.',
  pult: 'Твои агенты: кто работает, а кто ждёт ответа.',
};

export interface WideStep {
  title: string;
  text: string;
  /** Что обвести на экране. */
  at: string;
}

/** После рассказа о разделах. */
export const WIDE_STEPS: WideStep[] = [
  {
    title: 'Command',
    text: 'Ctrl K из любого места. Пиши сюда всё подряд: дело, мысль, вопрос. Qubite сам разложит, а микрофон справа запишет голосом.',
    at: '.pc-cmd',
  },
  {
    title: 'Уведомления',
    text: 'Напоминания о делах и вопросы агента. Ответить можно прямо в списке.',
    at: '.bell-side .bell-btn',
  },
  {
    title: 'Помощники',
    text: 'В каждом разделе свой: Прото ведёт дела, Элик ловит мысли, Нейт учит, Фоти бережёт личное. Лишнего можно спрятать в Настройках.',
    at: '.head-crew',
  },
  {
    title: 'Больше места',
    text: 'Меню прячется этой кнопкой, а на сенсорном экране — смахни его влево.',
    at: '.side-hide',
  },
];
