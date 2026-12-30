/**
 * Qubite Command (CMD-002): что найти по строке — разделы, настройки, быстрые действия и объекты
 * (дела, мысли во «Входящих», документы). Это ищется на устройстве, без сети и без AI; тетради
 * добавляет сервер (`finds.ts`): только он читает почерк.
 * Здесь только данные: что нашлось и что сделать при выборе; делает оболочка (`AppShell`).
 */
import { findProject, tagFrom } from '@qubite/sync-client';
import {
  matchScore,
  type ColorName,
  type CommandHit,
  type ParsedCommand,
  type ThemeChoice,
} from '@qubite/ui';
import type { Day, InboxItem } from './data';
import { SECTIONS, type ShellSectionId } from './sections';
import type { State } from './state';

/** Что записать: чипы над строкой (D-1236). Выбран чип — команда «/д» стоит в начале сама. */
export interface CommandKindChip {
  /** Команда, с которой начинается строка. */
  id: string;
  label: string;
  color: ColorName;
  /** Подсказка в пустой строке. */
  ask: string;
}
export const COMMAND_KINDS: readonly CommandKindChip[] = [
  { id: '/д ', label: 'Дело', color: 'ink', ask: 'Что сделать и когда' },
  { id: '/м ', label: 'Мысль', color: 'yellow', ask: 'Что пришло в голову' },
  { id: '/п ', label: 'Найти', color: 'sky', ask: 'Дело, документ, тетрадь, раздел' },
  { id: '/к ', label: 'Конспект', color: 'sky', ask: 'О чём конспект' },
  { id: '/з ', label: 'Дневник', color: 'orange', ask: 'Как прошёл день' },
];

/** «/д купить хлеб» → чип «Дело» и «купить хлеб»: команду человек не видит. */
export function splitKind(value: string): { kind: CommandKindChip | null; text: string } {
  const kind = COMMAND_KINDS.find((one) => value.startsWith(one.id)) ?? null;
  return { kind, text: kind ? value.slice(kind.id.length) : value };
}

/** Где искать объекты: дела недели (Planner, PLAN-001), проекты и документы. */
export type CommandData = Pick<State, 'docs'> & {
  week: Day[];
  /** проекты Planner: есть ли уже такой `#тег` */
  projects?: readonly { id: string; name: string; tag: string }[];
  /** разделы этого человека; нет — все */
  sections?: readonly ShellSectionId[];
  /** что нашёл сервер */
  found?: readonly CommandEntry[];
};

/** Что сделать, когда пункт выбран. */
export type CommandRun =
  /** открыть раздел; `obj` — показать объект на экране, `open` — сразу открыть его */
  | { type: 'go'; to: ShellSectionId; obj?: string; open?: boolean }
  /** открыть тетрадь */
  | { type: 'ink'; id: string }
  /** открыть файл или папку Диска */
  | { type: 'drive'; id: string }
  | { type: 'theme'; value: ThemeChoice }
  /** подставить текст в строку: «/д » или запрос из недавнего */
  | { type: 'fill'; text: string }
  | { type: 'history.clear' }
  /** сохранить строку как мысль (когда поиск ничего не нашёл) */
  | { type: 'save' }
  /** создать проект Planner (или открыть такой же, если уже есть) */
  | { type: 'project.new'; name: string };

export interface CommandEntry extends CommandHit {
  run: CommandRun;
  /** раздел, действие и настройка могут стать выбором по Enter; объекты — нет */
  group: 'section' | 'action' | 'setting' | 'object';
  keywords?: readonly string[];
}

const SECTION_WORDS: Record<ShellSectionId, string[]> = {
  home: ['главная', 'домой', 'сводка', 'погода', 'курсы', 'новости', 'home'],
  today: ['сегодня', 'день', 'today'],
  inbox: ['входящие', 'мысли', 'идеи', 'inbox', 'элик'],
  planner: ['планер', 'планировщик', 'дела', 'неделя', 'задачи', 'проекты', 'прото'],
  calendar: ['календарь', 'события', 'уроки', 'calendar'],
  agent: ['агент', 'лента', 'что сделал', 'откат', 'история', 'agent'],
  docs: ['доки', 'документы', 'конспекты', 'заметки', 'нейт'],
  ink: ['рисование', 'тетради', 'тетрадь', 'черновик', 'рисунок', 'планшет', 'стилус', 'ink'],
  drive: ['диск', 'файлы', 'файл', 'хранилище', 'загрузки', 'drive'],
  photos: ['фото', 'фотографии', 'снимки', 'галерея', 'альбомы', 'видео', 'photos'],
  english: ['английский', 'уроки', 'глаголы', 'разговор', 'english'],
  pult: ['пульт', 'агенты', 'сессии', 'pult'],
  settings: ['настройки', 'параметры', 'вид', 'settings', 'фоти'],
};

const SECTION_COLOR = {
  home: 'orange',
  today: 'orange',
  inbox: 'yellow',
  planner: 'ink',
  calendar: 'ink',
  agent: 'orange',
  docs: 'sky',
  ink: 'sky',
  drive: 'sky',
  photos: 'orange',
  english: 'sky',
  pult: 'orange',
  settings: 'mute',
} as const satisfies Record<ShellSectionId, ColorName>;

function sectionEntries(allowed?: readonly ShellSectionId[]): CommandEntry[] {
  return SECTIONS.filter((s) => !allowed || allowed.includes(s.id)).map((s) => ({
    id: `go-${s.id}`,
    title: s.name,
    where: 'открыть раздел',
    color: SECTION_COLOR[s.id],
    icon: s.icon,
    group: 'section',
    keywords: SECTION_WORDS[s.id],
    run: { type: 'go', to: s.id },
  }));
}

const SETTINGS: [string, string, string[]][] = [
  ['set-theme', 'Тема', ['темная', 'светлая', 'авто', 'цвет', 'ночь']],
  ['set-shape', 'Форма точки', ['круг', 'квадрат', 'скругление']],
  ['set-size', 'Размер точки', ['точки', 'крупнее', 'мельче']],
  ['set-tempo', 'Живость', ['скорость', 'анимации', 'движение']],
  ['set-lock', 'Закрепить ползунки', ['замок', 'форма', 'размер', 'живость']],
  ['set-default', 'Вид по умолчанию', ['сброс', 'вернуть', 'форма', 'размер', 'живость']],
  ['set-lite', 'Облегчённый режим', ['слабый', 'телефон', 'батарея', 'лагает', 'тормозит']],
  ['set-motion', 'Меньше движения', ['анимации', 'укачивает', 'движение']],
  ['set-helper-elik', 'Элик', ['помощник', 'помощники', 'маскот']],
  ['set-helper-proto', 'Прото', ['помощник', 'помощники', 'маскот']],
  ['set-helper-neit', 'Нейт', ['помощник', 'помощники', 'маскот']],
  ['set-helper-foti', 'Фоти', ['помощник', 'помощники', 'маскот']],
  ['set-account', 'Аккаунт', ['профиль', 'устройства', 'выйти']],
  ['set-backup', 'Экспорт и бэкапы', ['резервная', 'копия', 'бэкап', 'экспорт']],
  ['set-ai', 'AI и бюджет', ['ии', 'лимит', 'деньги', 'модели']],
];

function settingEntries(): CommandEntry[] {
  return SETTINGS.map(([obj, title, keywords]) => ({
    id: obj,
    title,
    where: 'Настройки',
    color: 'mute',
    icon: 'settings',
    group: 'setting',
    keywords,
    run: { type: 'go', to: 'settings', obj },
  }));
}

function actionEntries(): CommandEntry[] {
  const theme = (value: ThemeChoice, title: string, keywords: string[]): CommandEntry => ({
    id: `theme-${value}`,
    title,
    where: 'сменить тему',
    color: 'mute',
    icon: value === 'dark' ? 'moon' : 'today',
    group: 'action',
    keywords: ['тема', ...keywords],
    run: { type: 'theme', value },
  });
  const create = (text: string, title: string, color: ColorName): CommandEntry => ({
    id: `new-${text.trim()}`,
    title,
    where: 'написать здесь же',
    color,
    icon: 'plus',
    group: 'action',
    keywords: ['новое', 'новая', 'новый', 'создать', 'добавить'],
    run: { type: 'fill', text },
  });
  return [
    theme('dark', 'Тёмная тема', ['ночь', 'темно']),
    theme('light', 'Светлая тема', ['день', 'светло', 'бумага']),
    theme('auto', 'Тема как в системе', ['авто', 'система']),
    create('/д ', 'Новое дело', 'ink'),
    create('/м ', 'Новая мысль', 'yellow'),
    create('/к ', 'Новый конспект', 'sky'),
    create('/з ', 'Запись в дневник', 'orange'),
    {
      id: 'history-clear',
      title: 'Очистить недавнее',
      where: 'забыть историю строки на этом устройстве',
      color: 'mute',
      icon: 'trash',
      group: 'action',
      keywords: ['история', 'недавнее', 'стереть', 'забыть'],
      run: { type: 'history.clear' },
    },
  ];
}

/** Дела недели, мысли и документы. Дела «сегодня» показываются на «Сегодня», остальные — в Planner. */
function objectEntries(state: CommandData, inbox: readonly InboxItem[]): CommandEntry[] {
  const out: CommandEntry[] = [];
  for (const day of state.week)
    for (const t of day.tasks)
      out.push({
        id: `task-${t.id}`,
        title: t.title,
        where: `${day.today ? 'Сегодня' : `Planner · ${day.d} ${day.n}`} · ${t.done ? 'сделано' : t.time}`,
        color: t.done ? 'faint' : t.color,
        icon: 'check',
        group: 'object',
        keywords: [t.tag ?? '', 'дело'],
        run: day.today ? { type: 'go', to: 'today', obj: t.id } : { type: 'go', to: 'planner' },
      });
  for (const it of inbox)
    out.push({
      id: `inbox-${it.id}`,
      title: it.text,
      where: `Входящие · ${it.time}`,
      color: 'yellow',
      icon: 'bulb',
      group: 'object',
      keywords: ['мысль'],
      run: { type: 'go', to: 'inbox', obj: it.id },
    });
  for (const d of state.docs)
    out.push({
      id: `doc-${d.id}`,
      title: d.name,
      where: d.when ? `Docs · ${d.when}` : 'Docs',
      color: d.tags[0]?.[0] ?? 'sky',
      icon: 'docs',
      group: 'object',
      keywords: [d.pre, ...d.tags.map(([, t]) => t)],
      run: { type: 'go', to: 'docs', obj: d.id, open: true },
    });
  return out;
}

const WEIGHT = { section: 1.25, action: 1.15, setting: 1.05, object: 1 } as const;
export const MAX_HITS = 6;

/** Найти по запросу: лучшие сверху, не больше `MAX_HITS`. */
export function findEntries(
  query: string,
  state: CommandData,
  inbox: readonly InboxItem[],
): (CommandEntry & { score: number })[] {
  const q = query.trim();
  if (q.length < 2) return [];
  const all = [
    ...sectionEntries(state.sections),
    ...actionEntries(),
    ...settingEntries(),
    ...objectEntries(state, inbox),
  ];
  const near = all
    .map((e) => ({ ...e, score: matchScore(q, e.title, e.keywords) * WEIGHT[e.group] }))
    .filter((e) => e.score > 0)
    .sort((a, b) => b.score - a.score);
  // Найденному на сервере место есть всегда: по почерку его здесь не проверить.
  const far = (state.found ?? []).map((e) => ({ ...e, score: 1 }));
  return [...near.slice(0, MAX_HITS - far.length), ...far];
}

export interface CommandView {
  /** строка «куда ляжет»; для поиска её нет — сразу найденное */
  parsed: ParsedCommand | null;
  hits: CommandEntry[];
  heading?: string | undefined;
  /** что выбрано сразу (Enter): 0 — «куда ляжет», дальше — найденное, -1 — ничего */
  active: number;
}

/**
 * Что показать под строкой. Enter по умолчанию — **сохранить** (дело, мысль, конспект…);
 * «найди …», «/п …» и вопрос — сразу первое найденное. Одно-два слова, которые точно называют
 * раздел, настройку или действие («настройки», «светлая тема»), — открыть его, а не записать мысль.
 */
export function commandView(
  value: string,
  parsed: ParsedCommand | null,
  state: CommandData,
  inbox: readonly InboxItem[],
  history: readonly string[],
): CommandView {
  if (!parsed) {
    const hits = history.slice(0, 5).map<CommandEntry>((line, i) => {
      const { kind, text } = splitKind(line);
      return {
        id: `recent-${i}`,
        title: text,
        where: '',
        color: kind?.color ?? 'faint',
        icon: 'history',
        group: 'object',
        run: { type: 'fill', text: line },
      };
    });
    return { parsed: null, hits, heading: 'Недавнее', active: -1 };
  }
  // «новый проект Алгебра», «/проект Алгебра» — создать проект прямо из строки
  const project = /^\s*(?:\/проект|\/project|(?:новый|создать|создай)\s+проект)\s+(.+?)\s*$/i.exec(
    value,
  )?.[1];
  if (project) {
    const tag = tagFrom(project);
    const existing = findProject([...(state.projects ?? [])], tag);
    const name = project.replace(/^#/, '');
    const hit: CommandEntry = {
      id: 'project-new',
      title: existing ? `Открыть проект «${existing.name}»` : `Создать проект «${name}»`,
      where: existing
        ? 'такой проект уже есть — Planner'
        : `Planner — новый проект, дела в него: #${tag}`,
      color: 'ink',
      icon: 'planner',
      group: 'action',
      run: { type: 'project.new', name },
    };
    return { parsed: null, hits: [hit], heading: 'Проект', active: 0 };
  }
  if (parsed.kind === 'search') {
    const hits = findEntries(parsed.text, state, inbox);
    if (!hits.length)
      hits.push({
        id: 'nothing',
        title: parsed.text ? `«${parsed.text}» не нашлось` : 'Что найти?',
        where: parsed.text ? 'сохранить как мысль во «Входящие»' : 'напиши, что ищешь',
        color: 'faint',
        icon: 'search',
        group: 'object',
        run: { type: 'save' },
        score: 0,
      });
    return { parsed: null, hits, heading: 'Найдено', active: 0 };
  }
  const hits = findEntries(parsed.text || value, state, inbox);
  // `#тег` дела, а такого проекта ещё нет — сказать заранее: он создастся вместе с делом
  const tag = parsed.kind === 'task' ? parsed.parse.project : null;
  if (tag && state.projects && !findProject([...state.projects], tag))
    hits.unshift({
      id: 'project-new',
      title: `Новый проект «${tag.charAt(0).toUpperCase()}${tag.slice(1).replace(/_/g, ' ')}»`,
      where: 'создастся вместе с делом; или создай только проект',
      color: 'ink',
      icon: 'planner',
      group: 'action',
      score: 0,
      run: { type: 'project.new', name: tag.replace(/_/g, ' ') },
    });
  const top = hits[0];
  const short = value.trim().split(/\s+/).length <= 2;
  const exact =
    parsed.kind === 'thought' && short && top && top.group !== 'object' && top.score >= 2.5;
  return { parsed, hits, heading: hits.length ? 'Ещё нашлось' : undefined, active: exact ? 1 : 0 };
}

/* ---------- недавнее: последние строки, только на этом устройстве ---------- */

const HISTORY_KEY = 'qubite.command.history.v1';
const HISTORY_MAX = 20;

export function loadHistory(): string[] {
  try {
    const v: unknown = JSON.parse(localStorage.getItem(HISTORY_KEY) ?? '[]');
    return Array.isArray(v) ? v.filter((x): x is string => typeof x === 'string') : [];
  } catch {
    return [];
  }
}

/**
 * Запомнить строку. Дневник не запоминается: он личный (Life — видишь только ты),
 * а недавнее видно любому, кто откроет строку на этом устройстве.
 */
export function remember(history: readonly string[], text: string, kind: ParsedCommand['kind']) {
  const t = text.trim();
  if (!t || kind === 'journal') return [...history];
  const next = [t, ...history.filter((h) => h !== t)].slice(0, HISTORY_MAX);
  saveHistory(next);
  return next;
}

export function saveHistory(list: readonly string[]) {
  try {
    if (list.length) localStorage.setItem(HISTORY_KEY, JSON.stringify(list));
    else localStorage.removeItem(HISTORY_KEY);
  } catch {
    // приватное окно или запрет хранилища — недавнее просто не сохранится
  }
}
