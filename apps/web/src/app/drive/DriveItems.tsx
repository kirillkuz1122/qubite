/** Сетка или список файлов и папок Диска. Без запросов: годится и для гостя по ссылке. */
import { Button, DotIcon, Menu, type MenuItem } from '@qubite/ui';
import {
  memo,
  useEffect,
  useLayoutEffect,
  useMemo,
  useRef,
  useState,
  type DragEvent,
  type KeyboardEvent,
  type MouseEvent,
  type PointerEvent,
  type ReactNode,
} from 'react';
import type { DriveItem, DriveSource } from './api';
import { KIND_ICON, cardName, dayText, kindOf, sizeText } from './model';
import './items.css';

export interface DriveItemsProps {
  items: DriveItem[];
  source: DriveSource;
  layout: 'grid' | 'list';
  selected?: ReadonlySet<string>;
  onOpen: (item: DriveItem) => void;
  onSelect?: (id: string) => void;
  onMenu?: (item: DriveItem) => MenuItem[];
}

/** Свой вид при перетаскивании: чужой текст и файлы из системы сюда не подходят. */
const DRAG_TYPE = 'application/x-qubite-drive-ids';

/** Долгое нажатие выделяет карточку, а не открывает её. */
const HOLD_MS = 400;
/** Сдвиг пальца дальше этого — прокрутка, а не долгое нажатие. */
const MOVE_PX = 8;
const NO_IDS: string[] = [];
const NO_MENU: MenuItem[] = [];
/** Маленький список рисуем целиком: окно ему не нужно. */
const WINDOW_ALL = 60;
/** Пока ряды не измерены, показываем столько карточек (и столько же в jsdom). */
const WINDOW_START = 40;
/** Запас над и под экраном, чтобы прокрутка не показывала пустоту. */
const WINDOW_BUFFER = 800;

type Layout = 'grid' | 'list';

interface GridWindow {
  from: number;
  to: number;
  cols: number;
  rowH: number;
  /** Какой вид измерен: после смены вида старые ряды к новому не применить. */
  layout: Layout | null;
  /** Карточка с фокусом вне окна: держим её в разметке отдельно, чтобы не раздувать окно. */
  pinned: number | null;
}

interface Measured {
  cols: number;
  rowH: number;
  cardH: number;
  rows: number;
  rect: { top: number; bottom: number };
}

const EMPTY_WINDOW: GridWindow = {
  from: 0,
  to: 0,
  cols: 0,
  rowH: 0,
  layout: null,
  pinned: null,
};

const carriesDrag = (data: DataTransfer | null): boolean =>
  !!data && Array.from(data.types).includes(DRAG_TYPE);

/**
 * Меню «Ещё» собирает пункты только при открытии: у папки на тысячу файлов нельзя
 * создавать тысячи массивов с замыканиями на каждой отрисовке.
 */
function MoreMenu({ item, onMenu }: { item: DriveItem; onMenu: (item: DriveItem) => MenuItem[] }) {
  const [menu, setMenu] = useState<{ item: DriveItem; items: MenuItem[] } | null>(null);
  const arm = () => {
    if (!menu || menu.item !== item) setMenu({ item, items: onMenu(item) });
  };
  return (
    <span
      className="drive-more"
      onPointerDownCapture={arm}
      onKeyDownCapture={arm}
      onClickCapture={arm}
    >
      <Menu
        variant="quiet"
        label={`Ещё: ${item.name}`}
        items={menu?.item === item ? menu.items : NO_MENU}
      />
    </span>
  );
}

const Item = memo(function Item({
  item,
  index,
  pinned,
  source,
  isSelected,
  dragIds,
  onOpen,
  onSelect,
  onMenu,
}: {
  item: DriveItem;
  index: number;
  pinned: boolean;
  source: DriveSource;
  isSelected: boolean;
  dragIds: string[] | null;
  onOpen: (item: DriveItem) => void;
  onSelect?: ((id: string) => void) | undefined;
  onMenu?: ((item: DriveItem) => MenuItem[]) | undefined;
}) {
  const kind = kindOf(item);
  // Строками имя видно целиком, а карточке длинное сокращаем: виды меняются без новой отрисовки.
  const short = useMemo(() => cardName(item.name), [item.name]);
  // У папки картинки не бывает: лишний запрос за превью ей не нужен.
  const pic = kind === 'folder' ? null : source.picture(item);
  // Картинка не пришла (хранилище не отвечает) — показываем точечный значок типа.
  const [broken, setBroken] = useState<string | null>(null);
  const shown = pic !== null && pic !== broken ? pic : null;
  const date = useMemo(() => dayText(item.modified_at), [item.modified_at]);
  const hold = useRef<number | null>(null);
  const start = useRef<{ x: number; y: number } | null>(null);
  const swallow = useRef(false);
  const [over, setOver] = useState(false);
  const canDrop = item.kind === 'folder';

  const stopHold = () => {
    if (hold.current !== null) {
      window.clearTimeout(hold.current);
      hold.current = null;
    }
    start.current = null;
  };
  useEffect(
    () => () => {
      if (hold.current !== null) window.clearTimeout(hold.current);
    },
    [],
  );

  const down = (e: PointerEvent<HTMLButtonElement>) => {
    // Новое касание сбрасывает прошлую пометку: она относилась только к своему щелчку.
    swallow.current = false;
    if (!onSelect || e.button > 0) return;
    stopHold();
    start.current = { x: e.clientX, y: e.clientY };
    hold.current = window.setTimeout(() => {
      hold.current = null;
      start.current = null;
      swallow.current = true;
      onSelect(item.id);
    }, HOLD_MS);
  };
  const move = (e: PointerEvent<HTMLButtonElement>) => {
    const from = start.current;
    if (from && Math.hypot(e.clientX - from.x, e.clientY - from.y) > MOVE_PX) stopHold();
  };
  const up = () => stopHold();

  const click = (e: MouseEvent<HTMLButtonElement>) => {
    if (swallow.current) {
      swallow.current = false;
      e.preventDefault();
      return;
    }
    if (onSelect && (e.ctrlKey || e.metaKey || e.shiftKey)) {
      e.preventDefault();
      onSelect(item.id);
      return;
    }
    onOpen(item);
  };
  const key = (e: KeyboardEvent<HTMLButtonElement>) => {
    if (e.key === ' ' || e.key === 'Spacebar') {
      if (onSelect) {
        e.preventDefault();
        onSelect(item.id);
      }
      return;
    }
    if (e.key !== 'Enter') return;
    // Иначе браузер сам нажмёт кнопку и откроет файл дважды.
    e.preventDefault();
    if (onSelect && (e.ctrlKey || e.metaKey || e.shiftKey)) onSelect(item.id);
    else onOpen(item);
  };
  const dragStart = (e: DragEvent<HTMLButtonElement>) => {
    if (!onSelect) return;
    stopHold();
    swallow.current = true;
    e.dataTransfer.effectAllowed = 'move';
    e.dataTransfer.setData(DRAG_TYPE, JSON.stringify(dragIds ?? [item.id]));
    // Firefox без текстовой метки не начинает перетаскивание.
    e.dataTransfer.setData('text/plain', item.name);
  };
  const dragOver = (e: DragEvent<HTMLButtonElement>) => {
    if (!canDrop || !carriesDrag(e.dataTransfer)) return;
    e.preventDefault();
    e.dataTransfer.dropEffect = 'move';
    if (!over) setOver(true);
  };
  const dragLeave = () => {
    if (over) setOver(false);
  };
  const drop = () => {
    // Само перекладывание делает экран: событие всплывает к нему.
    if (over) setOver(false);
  };

  return (
    <li
      className={[
        'drive-item',
        pinned && 'drive-pinned',
        isSelected && 'is-selected',
        over && 'is-drop',
      ]
        .filter(Boolean)
        .join(' ')}
      data-drive-id={item.id}
      data-drive-index={index}
      data-kind={kind}
    >
      <Button
        variant="quiet"
        className="drive-card"
        draggable={!!onSelect}
        onClick={click}
        onPointerDown={down}
        onPointerMove={move}
        onPointerUp={up}
        onPointerCancel={up}
        onKeyDown={key}
        onDragStart={dragStart}
        onDragOver={dragOver}
        onDragLeave={dragLeave}
        onDrop={drop}
      >
        <span className="drive-pic">
          {shown ? (
            <img
              className="drive-thumb"
              src={shown}
              alt=""
              loading="lazy"
              draggable={false}
              onError={() => setBroken(shown)}
            />
          ) : (
            <span className="drive-glyph">
              <DotIcon name={KIND_ICON[kind]} />
            </span>
          )}
        </span>
        <span className="drive-info">
          <span className="drive-name" title={item.name} data-short={short}>
            <span>{item.name}</span>
          </span>
          <span className="drive-meta">
            {kind !== 'folder' && <span className="drive-size">{sizeText(item.size)}</span>}
            <span className="drive-date">{date}</span>
          </span>
        </span>
        {(item.starred || item.shared) && (
          <span className="drive-marks">
            {item.starred && (
              <span
                className="drive-star"
                title="Со звёздочкой"
                role="img"
                aria-label="Со звёздочкой"
              >
                <DotIcon name="star" size={14} />
              </span>
            )}
            {item.shared && (
              <span
                className="drive-link-badge"
                title="Есть ссылка"
                role="img"
                aria-label="Есть ссылка"
              >
                <DotIcon name="link" size={14} />
              </span>
            )}
          </span>
        )}
      </Button>
      {onMenu && <MoreMenu item={item} onMenu={onMenu} />}
    </li>
  );
});

/** Колонки, высота ряда и место списка: без общей высоты карточек окно бы прыгало. */
function measureRows(ul: HTMLUListElement, count: number, layout: Layout): Measured | null {
  const style = getComputedStyle(ul);
  const cols =
    layout === 'list'
      ? 1
      : Math.max(1, style.gridTemplateColumns.split(' ').filter((part) => part.length > 0).length);
  const gap = Number.parseFloat(style.rowGap) || 0;
  // Карточка с фокусом вынесена из потока: по ней высоту ряда не измерить.
  const first = Array.from(ul.children).find(
    (el) => el instanceof HTMLElement && !el.classList.contains('drive-pinned'),
  );
  const cardH = first instanceof HTMLElement ? first.getBoundingClientRect().height : 0;
  const rowH = cardH + gap;
  if (!(rowH > 0)) return null;
  const box = ul.getBoundingClientRect();
  return {
    cols,
    rowH,
    cardH,
    rows: Math.ceil(count / cols),
    rect: { top: box.top, bottom: box.bottom },
  };
}

/** Какие ряды рисовать и куда вернуть прокрутку после смены вида. */
function rowWindow(measured: Measured): {
  win: Pick<GridWindow, 'from' | 'to' | 'cols' | 'rowH'>;
  anchor: { index: number; offset: number };
} {
  const { cols, rowH, rows, rect } = measured;
  const top = Math.max(0, rect.top) - WINDOW_BUFFER;
  const bottom = Math.min(window.innerHeight, rect.bottom) + WINDOW_BUFFER;
  let from = Math.floor((top - rect.top) / rowH);
  let to = Math.ceil((bottom - rect.top) / rowH);
  from = Math.max(0, Math.min(rows, from));
  to = Math.max(0, Math.min(rows, to));
  if (to <= from) {
    if (rect.bottom <= 0) {
      from = Math.max(0, rows - 1);
      to = rows;
    } else {
      from = Math.max(0, Math.min(rows - 1, from));
      to = Math.min(rows, from + 1);
    }
  }
  // Ряд виден, если видна хотя бы часть карточки, а не только зазор после неё.
  const firstRow = Math.max(0, Math.min(rows - 1, Math.ceil((-rect.top - measured.cardH) / rowH)));
  return {
    win: { from, to, cols, rowH },
    anchor: { index: firstRow * cols, offset: rect.top + firstRow * rowH },
  };
}

/** Номер карточки с фокусом: её держим в разметке, даже если ряд ушёл из окна. */
function focusedIndex(ul: HTMLUListElement, count: number): number | null {
  const active = document.activeElement;
  if (!(active instanceof Element) || !ul.contains(active)) return null;
  const li = active.closest('li[data-drive-index]');
  if (!li || li.parentElement !== ul) return null;
  const index = Number(li.getAttribute('data-drive-index'));
  return Number.isInteger(index) && index >= 0 && index < count ? index : null;
}

function windowAt(
  ul: HTMLUListElement,
  measured: Measured,
  count: number,
  layout: Layout,
): { win: GridWindow; anchor: { index: number; offset: number } } {
  const { win, anchor } = rowWindow(measured);
  const focus = focusedIndex(ul, count);
  const start = win.from * win.cols;
  const end = Math.min(count, win.to * win.cols);
  const pinned = focus !== null && (focus < start || focus >= end) ? focus : null;
  return { win: { ...win, layout, pinned }, anchor };
}

function sameWindow(a: GridWindow, b: GridWindow): boolean {
  return (
    a.from === b.from &&
    a.to === b.to &&
    a.cols === b.cols &&
    a.rowH === b.rowH &&
    a.layout === b.layout &&
    a.pinned === b.pinned
  );
}

/**
 * Окно над большим списком: в DOM только видимые ряды и запас 800 px сверху и снизу.
 * Место невидимых рядов держат paddingTop и paddingBottom у ul, поэтому высота страницы
 * и полоса прокрутки не меняются. Пока ряды не измерены (jsdom, скрытый список) —
 * первые 40 карточек.
 */
function useWindow(count: number, layout: Layout) {
  const listRef = useRef<HTMLUListElement>(null);
  const [win, setWin] = useState<GridWindow>(EMPTY_WINDOW);
  const anchorRef = useRef<{ index: number; offset: number } | null>(null);
  const prevLayout = useRef(layout);
  const pendingScroll = useRef<number | null>(null);

  // Прокрутку после смены вида ставим, когда полная высота списка уже вернулась в разметку.
  useLayoutEffect(() => {
    if (pendingScroll.current === null || win.layout !== layout) return;
    const target = pendingScroll.current;
    pendingScroll.current = null;
    window.scrollTo(0, target);
  }, [win.layout, layout]);

  useLayoutEffect(() => {
    const ul = listRef.current;
    const fallback = () => {
      prevLayout.current = layout;
      anchorRef.current = null;
      setWin((prev) => (prev.cols === 0 && prev.from === 0 && prev.to === 0 ? prev : EMPTY_WINDOW));
    };
    if (count <= WINDOW_ALL || !ul) {
      fallback();
      return;
    }
    let measured = measureRows(ul, count, layout);
    if (!measured) {
      fallback();
      return;
    }
    if (prevLayout.current !== layout && anchorRef.current) {
      // Сменили вид — ставим тот же первый видимый файл на прежнее место экрана.
      const anchor = anchorRef.current;
      const index = Math.min(Math.max(anchor.index, 0), count - 1);
      const row = Math.floor(index / measured.cols);
      // В новом виде строка ниже: не даём якорю уйти целиком за верхний край и
      // не оставляем над ним щель, в которую выглядывает соседний ряд.
      const gap = Math.max(0, measured.rowH - measured.cardH);
      let offset = Math.max(anchor.offset, -Math.max(0, measured.cardH - 8));
      if (row > 0) offset = Math.min(offset, Math.max(0, gap - 1));
      const top = measured.rect.top + window.scrollY + row * measured.rowH - offset;
      pendingScroll.current = Math.max(0, top);
      // Ряды считаем для будущей прокрутки: сейчас в разметке прежнее окно карточек.
      const view = offset - row * measured.rowH;
      measured = {
        ...measured,
        rect: { top: view, bottom: view + measured.rows * measured.rowH },
      };
    } else {
      pendingScroll.current = null;
    }
    prevLayout.current = layout;
    const next = windowAt(ul, measured, count, layout);
    anchorRef.current = next.anchor;
    setWin((prev) => (sameWindow(prev, next.win) ? prev : next.win));
  }, [count, layout]);

  useEffect(() => {
    if (count <= WINDOW_ALL) return;
    const ul = listRef.current;
    if (!ul) return;
    let frame: number | null = null;
    const sync = () => {
      frame = null;
      const measured = measureRows(ul, count, layout);
      if (!measured) {
        anchorRef.current = null;
        setWin((prev) =>
          prev.cols === 0 && prev.from === 0 && prev.to === 0 ? prev : EMPTY_WINDOW,
        );
        return;
      }
      const next = windowAt(ul, measured, count, layout);
      anchorRef.current = next.anchor;
      setWin((prev) => (sameWindow(prev, next.win) ? prev : next.win));
    };
    // Прокрутка и изменение размера окна — не чаще кадра.
    const schedule = () => {
      if (frame !== null) return;
      frame = window.requestAnimationFrame(sync);
    };
    window.addEventListener('scroll', schedule, { passive: true });
    window.addEventListener('resize', schedule, { passive: true });
    // Ушёл фокус из списка — закреплённая карточка больше не нужна.
    ul.addEventListener('focusin', schedule);
    ul.addEventListener('focusout', schedule);
    const observer =
      typeof ResizeObserver === 'undefined' ? null : new ResizeObserver(() => schedule());
    observer?.observe(ul);
    return () => {
      if (frame !== null) window.cancelAnimationFrame(frame);
      window.removeEventListener('scroll', schedule);
      window.removeEventListener('resize', schedule);
      ul.removeEventListener('focusin', schedule);
      ul.removeEventListener('focusout', schedule);
      observer?.disconnect();
    };
  }, [count, layout]);

  if (count <= WINDOW_ALL) {
    return { listRef, start: 0, end: count, paddingTop: 0, paddingBottom: 0, pinned: null };
  }
  if (win.cols === 0) {
    return {
      listRef,
      start: 0,
      end: Math.min(count, WINDOW_START),
      paddingTop: 0,
      paddingBottom: 0,
      pinned: null,
    };
  }
  // Вид сменился, а мерки нового ещё нет — пока стоят прежние карточки: иначе десятки чужих
  // ключей размонтировались бы и встали заново ещё до отрисовки.
  const rows = Math.ceil(count / win.cols);
  const from = Math.min(win.from, rows);
  const to = Math.max(from, Math.min(win.to, rows));
  const start = from * win.cols;
  const end = Math.min(count, to * win.cols);
  let pinned = win.pinned;
  if (pinned !== null && (pinned >= count || (pinned >= start && pinned < end))) pinned = null;
  return {
    listRef,
    start,
    end,
    paddingTop: from * win.rowH,
    paddingBottom: (rows - to) * win.rowH,
    pinned,
  };
}

/** Папки одна за другой в начале — их место сверху; вперемешку (в «Недавних») порядок не трогаем. */
function foldersFirst(items: DriveItem[]): number {
  let count = 0;
  while (items[count]?.kind === 'folder') count += 1;
  return items.slice(count).some((item) => item.kind === 'folder') ? 0 : count;
}

/**
 * Папки — узкими строчками сверху, файлы — карточками с картинкой: у ряда каждого списка своя
 * высота, поэтому и окно ([`useWindow`]) у каждого своё.
 */
export function DriveItems({ items, ...rest }: DriveItemsProps): ReactNode {
  const count = useMemo(() => foldersFirst(items), [items]);
  const folders = useMemo(() => items.slice(0, count), [items, count]);
  const files = useMemo(() => items.slice(count), [items, count]);
  const { selected } = rest;
  // Тащат всё выбранное сразу, и папки, и файлы.
  const pickedIds = useMemo(
    () =>
      selected?.size
        ? items.filter((item) => selected.has(item.id)).map((item) => item.id)
        : NO_IDS,
    [items, selected],
  );
  return (
    <div className="drive-lists">
      {folders.length > 0 && (
        <Rows
          {...rest}
          key="folders"
          items={folders}
          pickedIds={pickedIds}
          className="drive-folders"
        />
      )}
      {files.length > 0 && <Rows {...rest} key="files" items={files} pickedIds={pickedIds} />}
    </div>
  );
}

function Rows({
  items,
  pickedIds,
  className,
  source,
  layout,
  selected,
  onOpen,
  onSelect,
  onMenu,
}: DriveItemsProps & { pickedIds: string[]; className?: string }): ReactNode {
  const { listRef, start, end, paddingTop, paddingBottom, pinned } = useWindow(
    items.length,
    layout,
  );
  const padding = paddingTop > 0 || paddingBottom > 0 ? { paddingTop, paddingBottom } : undefined;
  const rows: ReactNode[] = [];
  const push = (index: number, isPinned: boolean) => {
    const item = items[index];
    if (!item) return;
    const isSelected = selected?.has(item.id) ?? false;
    const dragIds = isSelected && pickedIds.length > 0 ? pickedIds : null;
    rows.push(
      <Item
        key={item.id}
        item={item}
        index={index}
        pinned={isPinned}
        source={source}
        isSelected={isSelected}
        dragIds={dragIds}
        onOpen={onOpen}
        onSelect={onSelect}
        onMenu={onMenu}
      />,
    );
  };
  if (pinned !== null && pinned < start) push(pinned, true);
  for (let index = start; index < end; index++) push(index, false);
  if (pinned !== null && pinned >= start) push(pinned, true);
  return (
    <ul
      ref={listRef}
      className={['drive-items', `drive-items--${layout}`, className].filter(Boolean).join(' ')}
      style={padding}
    >
      {rows}
    </ul>
  );
}
