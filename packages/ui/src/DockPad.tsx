import { useEffect, useLayoutEffect, useRef, useState, type RefObject } from 'react';
import { createPortal } from 'react-dom';
import { Button } from './Button';
import type { NavItem } from './Dock';
import { DotText } from './DotText';
import { useFlow } from './Flow';
import { DotIcon } from './icons';
import { Presence } from './Presence';
import { tabbable } from './Sheet';
import { loop } from './useSpring';

/** Зажал док дольше этого — открылась панель; зажал плитку — разделы можно переставлять. */
const HOLD_MS = 300;
const LIFT_MS = 420;
/** Палец сдвинулся дальше — это уже не нажатие. */
const SLOP = 8;
/** Повёл от дока вверх на столько — панель открывается сразу, без ожидания. */
const PULL = 14;
/** Высота плитки — и подсветки под пальцем. */
const TILE = 76;
/** Насколько мимо дока можно промахнуться, перетаскивая в него раздел. */
const NEAR = 28;

/**
 * Куда лёг раздел, который тащат: на место `at` в доке, `null` — обратно на панель. Полный док
 * меняет раздел на том месте, куда отпустили. Последний раздел из дока не убрать.
 */
export function arranged<T extends string>(dock: T[], id: T, at: number | null, max: number): T[] {
  const others = dock.filter((one) => one !== id);
  if (at === null) return others.length ? others : dock;
  const place = Math.max(0, Math.min(at, others.length));
  return others.length < max
    ? [...others.slice(0, place), id, ...others.slice(place)]
    : others.map((one, i) => (i === Math.min(place, max - 1) ? id : one));
}

interface Lifted<T> {
  item: NavItem<T & string>;
  x: number;
  y: number;
}

export interface DockPadOptions<T extends string> {
  dock: RefObject<HTMLElement | null>;
  open: boolean;
  onOpen: (open: boolean) => void;
  /** Слушать ли док: панель есть, а строка Command закрыта. */
  enabled: boolean;
  /** Подсветку дока тащат вбок — панели тут нет места; `cancel` — палец забрала панель. */
  drag: RefObject<{ readonly active: boolean; cancel(): void } | null>;
  onPick: (id: T) => void;
  items: NavItem<T>[];
  rest: NavItem<T>[];
  /** Какое из `count` мест дока под точкой экрана. */
  slotAt: (x: number, count: number) => number;
  onArrange: ((ids: T[]) => void) | undefined;
  max: number;
}

/**
 * Пальцы на доке и на панели разделов. Повёл от дока вверх или зажал его — панель открыта, и тот же
 * палец выбирает плитку: отпустил — раздел открыт. Отпустил, ничего не выбрав, — панель ждёт нажатия.
 * Зажал плитку — она в руке: её кладут в док, переставляют в нём и уносят обратно.
 */
export function useDockPad<T extends string>(options: DockPadOptions<T>) {
  const { dock, open } = options;
  const [hot, setHot] = useState<T | null>(null);
  const [edit, setEdit] = useState(false);
  const [lifted, setLifted] = useState<Lifted<T> | null>(null);
  const clone = useRef<HTMLDivElement>(null);
  const live = useRef(options);
  live.current = options;
  const editing = useRef(edit);
  editing.current = edit;
  // Закрыли панель — в следующий раз она снова просто открывает разделы.
  if (!open && (edit || hot !== null)) {
    setEdit(false);
    setHot(null);
  }

  useEffect(() => {
    const host = dock.current;
    if (!host) return;
    const mounted = new AbortController();
    const listening = { capture: true, signal: mounted.signal };
    type Press = {
      id: number;
      x: number;
      y: number;
      timer: number;
      /** Что делает палец: ещё не ясно, ведёт по плиткам, несёт раздел, прокручивает сетку. */
      mode: 'wait' | 'slide' | 'carry' | 'scroll';
      /** Кнопка под пальцем. */
      button: HTMLElement;
      /** Сетка, если нажали на плитку, и её прокрутка в начале жеста. */
      grid: HTMLElement | null;
      scrollTop: number;
      /** Раздел, с которого начали: его можно взять в руку. */
      from: T | null;
      /** Хоть раз был на плитке: отпустил потом мимо — передумал. */
      touched: boolean;
      /** Каким был док, пока раздел не взяли. */
      before: T[];
    };
    let press: Press | null = null;
    let swallow = false;

    const all = () => [...live.current.items, ...live.current.rest];
    const buzz = (ms: number) => navigator.vibrate?.(ms);

    /** Плитка под пальцем. */
    function under(x: number, y: number): T | null {
      const tile = document.elementFromPoint(x, y)?.closest<HTMLElement>('[data-pad]');
      return tile && host!.contains(tile) ? (tile.dataset.pad as T) : null;
    }

    function grab(id: number) {
      swallow = true;
      try {
        host!.setPointerCapture?.(id);
      } catch {
        // Слушатели окна ведут палец и без захвата.
      }
    }

    function slide() {
      if (!press || live.current.drag.current?.active) return;
      live.current.drag.current?.cancel();
      press.mode = 'slide';
      window.clearTimeout(press.timer);
      grab(press.id);
      buzz(10);
      live.current.onOpen(true);
    }

    function carry() {
      if (!press || press.from === null || !live.current.onArrange) return;
      const item = all().find((one) => one.id === press!.from);
      if (!item) return;
      live.current.drag.current?.cancel();
      press.mode = 'carry';
      press.before = live.current.items.map((one) => one.id);
      window.clearTimeout(press.timer);
      grab(press.id);
      buzz(14);
      setEdit(true);
      setHot(null);
      setLifted({ item, x: press.x, y: press.y });
    }

    function place(x: number, y: number) {
      const { items, onArrange, slotAt, max } = live.current;
      if (!press?.from || !onArrange) return;
      const { from, before } = press;
      const count = Math.min(max, before.filter((one) => one !== from).length + 1);
      const at = y > host!.getBoundingClientRect().top - NEAR ? slotAt(x, count) : null;
      const next = arranged(before, from, at, max);
      if (next.join() === items.map((one) => one.id).join()) return;
      buzz(6);
      onArrange(next);
    }

    function stop() {
      const was = press;
      if (!was) return null;
      press = null;
      window.clearTimeout(was.timer);
      if (host!.hasPointerCapture?.(was.id)) host!.releasePointerCapture(was.id);
      setHot(null);
      setLifted(null);
      return was;
    }

    function cancel() {
      const was = stop();
      if (was?.mode === 'carry') live.current.onArrange?.(was.before);
      if (was?.mode === 'slide') live.current.onOpen(false);
    }

    function move(event: PointerEvent) {
      if (event.pointerId !== press?.id) return;
      const { clientX: x, clientY: y } = event;
      if (press.mode === 'wait') {
        const dx = x - press.x;
        const dy = y - press.y;
        if (Math.hypot(dx, dy) < SLOP) return;
        const scrolls =
          live.current.open &&
          !!press.grid &&
          press.grid.scrollHeight > press.grid.clientHeight + 1 &&
          Math.abs(dy) >= Math.abs(dx);
        // Переполненная сетка (низкий экран) прокручивается пальцем и в обычном режиме, и в правке.
        if (scrolls) {
          window.clearTimeout(press.timer);
          press.mode = 'scroll';
          grab(press.id);
        } else if (editing.current) {
          if (press.from === null) stop();
          else carry();
        } else if (live.current.open) {
          slide();
        }
        // Панель закрыта: вверх — открыть её, вбок — тащить подсветку дока.
        else if (live.current.enabled && dy <= -PULL) slide();
        else if (Math.abs(dx) > -dy) stop();
      }
      if (press?.mode === 'scroll' && press.grid) {
        press.grid.scrollTop = press.scrollTop - (y - press.y);
      } else if (press?.mode === 'carry') {
        if (clone.current) clone.current.style.translate = `${x}px ${y}px`;
        place(x, y);
      } else if (press?.mode === 'slide') {
        const next = under(x, y);
        if (next !== null) press.touched = true;
        setHot((was) => {
          if (next !== null && next !== was) buzz(6);
          return next;
        });
      }
    }

    function up(event: PointerEvent) {
      if (event.pointerId !== press?.id) return;
      const choice = press.mode === 'slide' ? under(event.clientX, event.clientY) : null;
      const was = stop();
      if (was?.mode === 'wait' && event.pointerType !== 'mouse') {
        // После долгого жеста браузер телефона может не прислать следующий click: нажимаем сами,
        // а его, если придёт, пропускаем.
        swallow = true;
        was.button.click();
      }
      if (was?.mode !== 'slide') return;
      if (choice !== null || was.touched) live.current.onOpen(false);
      if (choice !== null) live.current.onPick(choice);
    }

    host.addEventListener(
      'pointerdown',
      (event) => {
        if (press || !event.isPrimary || event.button !== 0 || !(event.target instanceof Element))
          return;
        const tile = event.target.closest<HTMLElement>('[data-pad]');
        const nav = event.target.closest<HTMLElement>('.q-navb');
        const { open: shown, enabled: ready, onArrange } = live.current;
        // Док: зажать или повести вверх. Панель и правка: взять раздел.
        const from = (tile?.dataset.pad ?? (editing.current ? nav?.dataset.navTarget : null)) as T;
        const takes = shown && !!onArrange && !!from && from !== 'more';
        const opens = !shown && ready && !!nav && event.pointerType !== 'mouse';
        const button = tile ?? nav;
        if (!button || (event.pointerType === 'mouse' && !takes)) return;
        const grid = tile?.closest<HTMLElement>('.q-pad-grid') ?? null;
        press = {
          id: event.pointerId,
          x: event.clientX,
          y: event.clientY,
          timer:
            takes || opens
              ? window.setTimeout(takes ? carry : slide, takes ? LIFT_MS : HOLD_MS)
              : 0,
          mode: 'wait',
          button,
          grid,
          scrollTop: grid?.scrollTop ?? 0,
          from: takes ? from : null,
          touched: false,
          before: [],
        };
      },
      listening,
    );
    window.addEventListener('pointermove', move, listening);
    window.addEventListener('pointerup', up, listening);
    window.addEventListener(
      'pointercancel',
      (event) => {
        if (event.pointerId === press?.id) cancel();
      },
      listening,
    );
    window.addEventListener(
      'pointerdown',
      (event) => {
        swallow = false;
        if (press && event.pointerId !== press.id) cancel();
      },
      listening,
    );
    window.addEventListener('blur', cancel, { signal: mounted.signal });
    window.addEventListener(
      'keydown',
      (event) => {
        if (event.key !== 'Escape' || !press || press.mode === 'wait') return;
        event.preventDefault();
        event.stopImmediatePropagation();
        cancel();
      },
      listening,
    );
    // Долгое нажатие — наше: меню браузера и выделение подписи ему мешают.
    host.addEventListener(
      'contextmenu',
      (event) => {
        if (press || swallow) event.preventDefault();
      },
      listening,
    );
    window.addEventListener(
      'click',
      (event) => {
        if (!swallow || event.detail === 0) return;
        swallow = false;
        event.preventDefault();
        event.stopPropagation();
      },
      listening,
    );
    return () => {
      stop();
      mounted.abort();
    };
  }, [dock]);

  return { hot, edit, setEdit, lifted, clone };
}

export interface DockPadProps<T extends string> {
  dock: RefObject<HTMLElement | null>;
  open: boolean;
  onClose: () => void;
  onPick: (id: T) => void;
  items: NavItem<T>[];
  rest: NavItem<T>[];
  current: T;
  hot: T | null;
  edit: boolean;
  onEdit: (edit: boolean) => void;
  onArrange: ((ids: T[]) => void) | undefined;
  max: number;
  lifted: Lifted<T> | null;
  clone: RefObject<HTMLDivElement | null>;
}

/**
 * Панель «Ещё»: все разделы, которых нет в доке, — плитками, без прокрутки. Имя раздела под пальцем
 * пишут сверху точки: сам палец его закрывает.
 */
export function DockPad<T extends string>({
  dock,
  open,
  onClose,
  onPick,
  items,
  rest,
  current,
  hot,
  edit,
  onEdit,
  onArrange,
  max,
  lifted,
  clone,
}: DockPadProps<T>) {
  const box = useRef<HTMLDivElement>(null);
  const grid = useRef<HTMLDivElement>(null);
  const [full, setFull] = useState(false);
  const { node, to } = useFlow(TILE, 0, { className: 'q-pad-flow' });
  const lit = useRef(false);
  useLayoutEffect(() => {
    const tile = hot && grid.current?.querySelector<HTMLElement>(`[data-pad="${hot}"]`);
    // Первая плитка загорается на месте, дальше подсветка перетекает.
    if (tile) to(tile.offsetLeft, tile.offsetLeft + tile.offsetWidth, !lit.current, tile.offsetTop);
    lit.current = !!tile;
  }, [hot, to]);

  /* Плитка ушла в док или вернулась — соседи доезжают на новые места. */
  const spots = useRef(new Map<string, { x: number; y: number }>());
  const order = rest.map((one) => one.id).join();
  useLayoutEffect(() => {
    const next = new Map<string, { x: number; y: number }>();
    for (const tile of grid.current?.querySelectorAll<HTMLElement>('[data-pad]') ?? []) {
      const at = { x: tile.offsetLeft, y: tile.offsetTop };
      const was = spots.current.get(tile.dataset.pad!);
      next.set(tile.dataset.pad!, at);
      if (!was || !edit || loop().reduced || (was.x === at.x && was.y === at.y)) continue;
      tile.animate?.(
        [{ translate: `${was.x - at.x}px ${was.y - at.y}px` }, { translate: '0px 0px' }],
        { duration: 260, easing: 'cubic-bezier(0.2, 1.1, 0.4, 1)' },
      );
    }
    spots.current = next;
  }, [order, edit, open]);

  useEffect(() => {
    if (!open) return;
    const back = document.activeElement;
    box.current?.focus({ preventScroll: true });
    const key = (event: KeyboardEvent) => {
      if (event.key === 'Escape') {
        event.stopPropagation();
        onClose();
        return;
      }
      if (event.key !== 'Tab' || !box.current) return;
      // Фокус ходит по панели и доку, а не по странице под ними.
      const all = tabbable(dock.current ?? box.current);
      const at = all.indexOf(document.activeElement as HTMLElement);
      const next = event.shiftKey ? at - 1 : at + 1;
      event.preventDefault();
      all[(next + all.length) % all.length]?.focus();
    };
    document.addEventListener('keydown', key, true);
    return () => {
      document.removeEventListener('keydown', key, true);
      if (back instanceof HTMLElement) back.focus({ preventScroll: true });
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open]);

  const press = (id: T) => {
    if (!edit) {
      onClose();
      onPick(id);
      return;
    }
    const dockIds = items.map((one) => one.id);
    setFull(dockIds.length >= max);
    if (dockIds.length < max) onArrange?.([...dockIds, id]);
  };
  const label = rest.find((one) => one.id === hot)?.label;
  const title = label ?? (edit ? 'Свой док' : 'Разделы');
  const carried = lifted?.item.id;

  return (
    <>
      {typeof document !== 'undefined' &&
        createPortal(
          <Presence show={open} className="q-pad-veil">
            <div onPointerDown={onClose} />
          </Presence>,
          document.body,
        )}
      <Presence show={open} className="q-pad" from="below">
        <div
          ref={box}
          role="dialog"
          aria-modal="true"
          aria-label="Ещё"
          tabIndex={-1}
          className={edit ? 'q-pad-box q-edit' : 'q-pad-box'}
          onPointerDownCapture={() => full && setFull(false)}
        >
          <div className="q-pad-head">
            <DotText
              text={title.toUpperCase()}
              pitch={3.2}
              assemble={false}
              repel={0}
              label={title}
            />
            {onArrange && (
              <Button size="sm" variant={edit ? 'fill' : 'quiet'} onClick={() => onEdit(!edit)}>
                {edit ? 'Готово' : 'Изменить'}
              </Button>
            )}
          </div>
          <div ref={grid} className="q-pad-grid" data-hot={hot ?? undefined}>
            {node}
            {rest.map((item) => (
              <button
                key={item.id}
                type="button"
                className="q-pad-tile"
                data-pad={item.id}
                data-nav-target={item.id}
                data-hot={item.id === hot || undefined}
                data-carried={item.id === carried || undefined}
                aria-label={edit ? `${item.label}: в док` : item.label}
                aria-current={item.id === current ? 'page' : undefined}
                onClick={() => press(item.id)}
              >
                <DotIcon name={item.icon} />
                <span>{item.label}</span>
                {item.badge && !!item.count && <b className="q-pad-count">{item.count}</b>}
              </button>
            ))}
          </div>
          {edit && (
            <p className="q-pad-hint" role="status">
              {full
                ? 'В доке четыре места. Нажми в нём на раздел, чтобы убрать'
                : 'Тащи разделы в док и обратно или просто нажимай'}
            </p>
          )}
        </div>
      </Presence>
      {lifted &&
        createPortal(
          <div
            ref={clone}
            className="q-pad-clone"
            style={{ translate: `${lifted.x}px ${lifted.y}px` }}
            aria-hidden="true"
          >
            <DotIcon name={lifted.item.icon} />
          </div>,
          document.body,
        )}
    </>
  );
}
