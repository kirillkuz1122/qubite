import {
  useEffect,
  useLayoutEffect,
  useMemo,
  useRef,
  useState,
  type CSSProperties,
  type PointerEvent,
  type ReactNode,
} from 'react';
import { drag, project, rubber, type DragHandle } from '@qubite/motion';
import { DockPad, arranged, useDockPad } from './DockPad';
import { feelOf, scaled } from './feel';
import { useFlow } from './Flow';
import { DotIcon, type IconName } from './icons';
import { usePress } from './press';
import { loop, useSpring } from './useSpring';

export interface NavItem<T extends string = string> {
  id: T;
  label: string;
  icon: IconName;
  /** число справа (ПК) или точка-метка (телефон); 0 — ничего */
  count?: number;
  /** на телефоне показывать метку только у этих пунктов */
  badge?: boolean;
}

export interface DockProps<T extends string> {
  /** Разделы в доке, слева направо. */
  items: NavItem<T>[];
  /** Остальные разделы: они на панели «Ещё». Нет — нет и «Ещё». */
  rest?: NavItem<T>[] | undefined;
  current: T;
  /** Открыть раздел; нажали на открытый — придёт он же. */
  onGo: (id: T) => void;
  /** Открыта ли панель «Ещё». */
  pad?: boolean;
  onPad?: (open: boolean) => void;
  /** Человек переставил разделы: новый набор дока. Нет — док не настраивается. */
  onArrange?: (ids: T[]) => void;
  /** Зажали кнопку Command — говорят, пока держат; `end(true)` — палец увели, передумали. */
  onTalk?: { start: () => void; end: (cancelled: boolean) => void } | undefined;
  /** раскрыта ли строка Command */
  open: boolean;
  onOpenChange: (open: boolean) => void;
  /** Что делает оранжевая кнопка, пока строка раскрыта: микрофон, отправить, остановить. */
  action?: DockAction | undefined;
  /** поле строки Command */
  children: ReactNode;
}

export interface DockAction {
  icon: IconName;
  label: string;
  onClick: () => void;
  disabled?: boolean;
}

/** Больше разделов в доке не поместится: подписи начнут обрезаться. */
export const DOCK_MAX = 4;
const MORE = 'more';
const NONE: never[] = [];

/* панель 64 px (DESIGN_SYSTEM §5); раздел — значок и подпись 10 px под ним */
const H = 64;
const GAP = 8;
const ITEM = 60;
/** половина ширины подсветки раздела */
const HALF = 30;
/** Разделы, которые вытолкнула строка, стоят за левым краем экрана: док отступает от него на 12 px. */
const OUT = 20;
/** Кнопка внутри строки меньше, чем сама по себе: вокруг неё край в 8 px. */
const INSIDE = 0.75;

/**
 * Нижняя «капля» на телефоне: разделы с подписями и оранжевая кнопка Command — две пилюли в одном слое.
 * По нажатию на Command из-под кнопки влево вытекает строка и выталкивает разделы за край экрана, а сама
 * кнопка остаётся под пальцем: пустая строка — микрофон, есть текст — отправить (D-1236).
 * Подсветку раздела можно тащить пальцем и смахивать: отпустил — открылся раздел под ней,
 * быстрый свайп — соседний раздел. Escape или прокрутка посреди жеста возвращают её на место.
 * Вверх от дока или зажать его — панель «Ещё» ([`DockPad`]), там же док собирают под себя.
 */
export function Dock<T extends string>({
  items: chosen,
  rest,
  current: section,
  onGo,
  pad = false,
  onPad,
  onArrange,
  onTalk,
  open,
  onOpenChange,
  action,
  children,
}: DockProps<T>) {
  const items = useMemo<NavItem<T | typeof MORE>[]>(() => {
    if (!rest) return chosen;
    const count = rest.reduce((sum, one) => sum + (one.badge ? (one.count ?? 0) : 0), 0);
    return [...chosen, { id: MORE, label: 'Ещё', icon: 'more', count, badge: true }];
  }, [chosen, rest]);
  const current = items.some((one) => one.id === section) || !rest ? section : MORE;
  const host = useRef<HTMLElement>(null);
  const field = useRef<HTMLDivElement>(null);
  const cmdBtn = useRef<HTMLButtonElement>(null);
  const btns = useRef(new Map<string, HTMLButtonElement>());
  const [W, setW] = useState(0);
  const nav = useFlow(H, 0, { className: 'q-dock-body' });
  // кнопка Command — оранжевая; раскрылась в строку — подложка снова цвета панели
  const cmd = useFlow(H, 0, { className: 'q-dock-body q-dock-cmd-body' });
  const ind = useFlow(52, 6, { className: 'q-dock-ind' });
  const cmdPress = usePress(0.84);
  const talk = useTalk(onTalk);

  const closed = { na: 0, nb: W - H - GAP, ca: W - H, cb: W };
  const opened = { na: -W - OUT, nb: -OUT, ca: 0, cb: W };
  const step = closed.nb / Math.max(1, items.length);
  const x0 = (i: number) => step * (i + 0.5) - ITEM / 2;
  const geo = useRef({ x0 });
  geo.current = { x0 };

  /* «желе»: строка доехала — капля сплющивается и раскачивается, отскок видно глазом */
  const jel = useSpring(0, 0.7, (x) => {
    if (host.current)
      host.current.style.scale =
        x === 0 ? '' : `${(1 + 0.04 * x).toFixed(4)} ${(1 - 0.14 * x).toFixed(4)}`;
  });
  const fo = useSpring(open ? 1 : 0, 0.7, (x) => {
    const v = Math.min(1, Math.max(0, x));
    if (field.current) {
      field.current.style.opacity = v.toFixed(3);
      // Без обрезки: строка въезжает с перелётом. Масштабировать её нельзя:
      // scale(0.92) уменьшал зоны нажатия 44 px до 40.48 px (D-670).
      field.current.style.transform = `translateX(${((1 - x) * 56).toFixed(1)}px)`;
    }
    if (cmdBtn.current)
      cmdBtn.current.style.transform = x === 0 ? '' : `scale(${(1 - (1 - INSIDE) * x).toFixed(4)})`;
    items.forEach((it, i) => {
      const b = btns.current.get(it.id);
      if (!b) return;
      b.style.opacity = Math.max(0, 1 - v * 1.8).toFixed(3);
      b.style.pointerEvents = v > 0.5 ? 'none' : '';
      // свойство translate, а не transform: нажатие (usePress) и «вздрагивание» (flyDot) пишут scale,
      // а scale умножает transform — иконка при нажатии уезжала влево тем сильнее, чем правее стоит
      b.style.translate = `${(geo.current.x0(i) - x * 72).toFixed(2)}px`;
    });
  });

  /* ширина капли — от экрана */
  useLayoutEffect(() => {
    const el = host.current;
    if (!el) return;
    // ширина меняется и без изменения окна (появилась полоса прокрутки) — следим за самой каплей
    // настоящая ширина, без «желе»: getBoundingClientRect учёл бы покачивание (scale),
    // и иконки разъезжались бы — правые сильнее левых
    const measure = () => setW(el.offsetWidth);
    measure();
    if (typeof ResizeObserver !== 'function') {
      addEventListener('resize', measure);
      return () => removeEventListener('resize', measure);
    }
    const ro = new ResizeObserver(measure);
    ro.observe(el);
    return () => ro.disconnect();
  }, []);

  /* новая ширина: всё ставим на места сразу */
  useLayoutEffect(() => {
    if (!W) return;
    const g = open ? opened : closed;
    nav.to(g.na, g.nb, true);
    cmd.to(g.ca, g.cb, true);
    fo.emit();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [W]);

  /* подсветка — к текущему разделу. Разделов прибавилось (узнали, что вошёл владелец) — все
     встают на новые места, иначе новый лёг бы поверх первого */
  const first = useRef(true);
  const set = items.map((it) => it.id).join(' ');
  useLayoutEffect(() => {
    if (!W) return;
    const i = items.findIndex((it) => it.id === current);
    const cx = x0(i) + ITEM / 2 - (open ? 2 * W : 0);
    ind.to(cx - HALF, cx + HALF, first.current);
    first.current = false;
    fo.emit();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [current, W, set]);

  /* раскрытие и закрытие строки */
  const was = useRef(open);
  useEffect(() => {
    if (was.current === open || !W) return;
    was.current = open;
    const L = loop();
    const { A: nA, B: nB } = nav.edges;
    const { A: cA, B: cB } = cmd.edges;
    // тот же характер, что у подложки («Пружинистый»): ведущий край лёгкий, хвост тяжелее
    const f = feelOf('flow');
    if (open) {
      L.to(cA, opened.ca, scaled(f, 0.69));
      L.to(cB, opened.cb, f);
      setTimeout(() => {
        L.to(nA, opened.na, f);
        L.to(nB, opened.nb, scaled(f, 1.375));
        ind.to(-OUT - 2 * HALF, -OUT);
      }, 40);
    } else {
      L.to(nB, closed.nb, scaled(f, 0.75));
      setTimeout(() => {
        L.to(cA, closed.ca, scaled(f, 1.375));
        L.to(cB, closed.cb, f);
      }, 40);
      const i = items.findIndex((it) => it.id === current);
      const cx = x0(i) + ITEM / 2;
      ind.to(cx - HALF, cx + HALF);
    }
    L.to(fo, open ? 1 : 0, scaled(f, 0.875));
    const t = setTimeout(() => {
      L.to(jel, 0, f);
      L.kick(jel, open ? 15 : 11);
    }, 150);
    return () => clearTimeout(t);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open, W]);

  /* подсветку раздела тащат пальцем или смахивают */
  const dragged = useRef(false);
  const dockDrag = useRef<DragHandle | null>(null);
  const padState = useDockPad<T>({
    dock: host,
    open: pad,
    onOpen: (next) => onPad?.(next),
    enabled: !open && !!rest,
    drag: dockDrag,
    onPick: onGo,
    items: chosen,
    rest: rest ?? NONE,
    slotAt: (x, count) => {
      const left = host.current?.getBoundingClientRect().left ?? 0;
      const slot = Math.floor(((x - left) * (count + 1)) / Math.max(1, W - H - GAP));
      return Math.max(0, Math.min(count - 1, slot));
    },
    onArrange,
    max: DOCK_MAX,
  });
  const { edit } = padState;
  const pick = (id: T | typeof MORE) => {
    if (id === MORE) onPad?.(true);
    else onGo(id);
  };
  const live = useRef({ items, current, pick, open, W, still: pad });
  live.current = { items, current, pick, open, W, still: pad };
  useEffect(() => {
    const el = host.current;
    if (!el) return;
    let from = 0;
    let c = 0;
    const center = (i: number) => geo.current.x0(i) + ITEM / 2;
    const back = () => {
      const i = live.current.items.findIndex((it) => it.id === live.current.current);
      ind.to(center(i) - HALF, center(i) + HALF);
    };
    const h = drag(el, {
      axis: 'x',
      // только по разделам и только когда строка Command закрыта
      filter: (e) => {
        // новое касание — уже не тот свайп, даже если тащить сейчас нечего (открыта «Ещё»)
        dragged.current = false;
        const { open: writing, still, W: width } = live.current;
        return !writing && !still && e.clientX - el.getBoundingClientRect().left < width - H - GAP;
      },
      onStart: () => {
        dragged.current = true;
        from = center(live.current.items.findIndex((it) => it.id === live.current.current));
      },
      onMove: ({ dx }) => {
        const n = live.current.items.length;
        c = rubber(from + dx, center(0), center(n - 1), 18);
        ind.hold(c - HALF, c + HALF);
      },
      onEnd: ({ vx }) => {
        const { items: its, current: cur, pick: go } = live.current;
        const n = its.length;
        const now = its.findIndex((it) => it.id === cur);
        const goal = project(c, vx, 0.985);
        let i = 0;
        for (let j = 1; j < n; j++)
          if (Math.abs(center(j) - goal) < Math.abs(center(i) - goal)) i = j;
        // быстрый свайп, но не дотянул до соседа — всё равно соседний раздел
        if (i === now && Math.abs(vx) > 450) i = Math.min(n - 1, Math.max(0, now + Math.sign(vx)));
        ind.hold(c - HALF, c + HALF, vx);
        const to = its[i]!.id;
        // «Ещё» — панель, а не раздел: подсветка возвращается к текущему
        if (i === now || to === MORE) back();
        if (i !== now) go(to);
      },
      onCancel: back,
    });
    dockDrag.current = h;
    return () => {
      dockDrag.current = null;
      h.destroy();
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  return (
    <nav
      ref={host}
      className={['q-dock', open && 'q-open', edit && 'q-edit'].filter(Boolean).join(' ')}
      aria-label="Разделы"
      // каждый раздел ловит нажатие на всей своей доле капли, а не только на иконке
      style={{ '--q-slot': `${step}px` } as CSSProperties}
    >
      {nav.node}
      {cmd.node}
      {ind.node}
      {items.map((it) => (
        <DockButton
          key={it.id}
          item={it}
          on={it.id === current && !edit}
          carried={it.id === padState.lifted?.item.id}
          away={open}
          label={edit && it.id !== MORE ? `${it.label}: убрать из дока` : it.label}
          expanded={it.id === MORE ? pad : undefined}
          setRef={(el) => {
            if (el) btns.current.set(it.id, el);
            else btns.current.delete(it.id);
          }}
          onClick={() => {
            if (dragged.current) return; // раздел уже выбран жестом
            if (it.id === MORE) onPad?.(!pad);
            else if (edit) {
              const ids = chosen.map((one) => one.id);
              onArrange?.(arranged(ids, it.id, null, DOCK_MAX));
            } else {
              onPad?.(false);
              onGo(it.id);
            }
          }}
        />
      ))}
      <button
        {...cmdPress}
        ref={(el) => {
          cmdPress.ref.current = el;
          cmdBtn.current = el;
        }}
        className="q-dock-cmd"
        type="button"
        aria-label={open && action ? action.label : 'Открыть Command'}
        disabled={pad || (open && action?.disabled)}
        onPointerDown={(e) => {
          // Строка открыта — фокус остаётся в ней: клавиатура не прячется.
          if (open) e.preventDefault();
          cmdPress.onPointerDown(e);
          talk.down(e);
        }}
        onClick={(e) => {
          if (talk.used(e.detail)) return;
          if (open && action) action.onClick();
          else onOpenChange(true);
        }}
      >
        <DotIcon name={open && action ? action.icon : 'spark'} />
      </button>
      <div
        ref={field}
        className="q-dock-field"
        style={{ width: Math.max(0, W - H), opacity: 0 }}
        aria-hidden={!open}
        inert={!open}
      >
        {children}
      </div>
      {rest && (
        <DockPad
          dock={host}
          open={pad}
          onClose={() => onPad?.(false)}
          onPick={onGo}
          items={chosen}
          rest={rest}
          current={section}
          onEdit={padState.setEdit}
          onArrange={onArrange}
          max={DOCK_MAX}
          {...padState}
        />
      )}
    </nav>
  );
}

/** Держат кнопку дольше этого — говорят; увели палец на столько — передумали. */
const TALK_MS = 320;
const TALK_AWAY = 72;

/** Зажал — говоришь, отпустил — готово. Палец в стороне от кнопки в конце — запись не нужна. */
function useTalk(onTalk: DockProps<string>['onTalk']) {
  const live = useRef(onTalk);
  live.current = onTalk;
  const spoke = useRef(false);
  const down = (e: PointerEvent<HTMLElement>) => {
    spoke.current = false;
    if (!live.current || e.button !== 0 || !e.isPrimary) return;
    const { pointerId: id, clientX: x, clientY: y } = e;
    const listeners = new AbortController();
    const timer = window.setTimeout(() => {
      spoke.current = true;
      navigator.vibrate?.(12);
      live.current?.start();
    }, TALK_MS);
    const end = (one: globalThis.PointerEvent, lost: boolean) => {
      if (one.pointerId !== id) return;
      window.clearTimeout(timer);
      listeners.abort();
      const away = Math.hypot(one.clientX - x, one.clientY - y) > TALK_AWAY;
      if (spoke.current) live.current?.end(lost || away);
    };
    const listening = { capture: true, signal: listeners.signal };
    window.addEventListener('pointerup', (one) => end(one, false), listening);
    window.addEventListener('pointercancel', (one) => end(one, true), listening);
  };
  return {
    down,
    used: (detail: number) => {
      const was = spoke.current;
      spoke.current = false;
      // Клавиатура (Enter/Space) приходит с detail === 0 — её не гасим.
      return was && detail !== 0;
    },
  };
}

function DockButton({
  item,
  on,
  carried,
  away,
  label,
  expanded,
  setRef,
  onClick,
}: {
  item: NavItem;
  on: boolean;
  /** Строка Command вытолкнула разделы за край экрана. */
  away: boolean;
  /** Раздел в руке: здесь его место. */
  carried: boolean;
  label: string;
  /** Открыта ли панель этой кнопки — только у «Ещё». */
  expanded: boolean | undefined;
  setRef: (el: HTMLButtonElement | null) => void;
  onClick: () => void;
}) {
  const press = usePress(0.84);
  return (
    <button
      {...press}
      ref={(el) => {
        press.ref.current = el;
        setRef(el);
      }}
      type="button"
      className={on ? 'q-navb q-on' : 'q-navb'}
      inert={away}
      aria-label={label}
      aria-current={on ? 'page' : undefined}
      aria-expanded={expanded}
      data-nav-target={item.id}
      data-carried={carried || undefined}
      onClick={onClick}
    >
      <DotIcon name={item.icon} />
      <span className="q-navb-label" aria-hidden="true">
        {item.label}
      </span>
      {item.badge && !!item.count && <span className="q-badge" aria-hidden="true" />}
    </button>
  );
}
