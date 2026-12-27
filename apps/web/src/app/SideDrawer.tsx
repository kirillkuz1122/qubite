import { loop, MASS } from '@qubite/motion';
import { IconButton, settleSwipe, swipe } from '@qubite/ui';
import { useEffect, useLayoutEffect, useRef, type ReactNode } from 'react';

/** Ширина меню: та же, что `--side` в app.css. */
const WIDTH = 248;
/** Откуда тянут спрятанное меню. Самые 0–24 px Android оставляет себе (D-1141). */
const EDGE = 64;
/** Дальше этой доли пути или быстрее броска — меню доезжает само (как шторки, D-1143). */
const SHARE = 0.3;
const FLING = 500;

/**
 * Боковое меню планшета и ПК (D-1181). Палец ведёт его за собой: по самому меню влево — уезжает,
 * от левого края экрана вправо — выезжает; мышью и с клавиатуры — кнопкой. Страница занимает
 * освободившееся место.
 */
export function SideDrawer({
  away,
  onAway,
  children,
}: {
  away: boolean;
  onAway: (away: boolean) => void;
  children: ReactNode;
}) {
  const side = useRef<HTMLElement>(null);
  const toggle = useRef<(away: boolean) => void>(() => {});
  const live = useRef({ away, onAway });
  useEffect(() => {
    live.current = { away, onAway };
  });

  useLayoutEffect(() => {
    const panel = side.current;
    // Страница стоит в разметке после меню, и её ref к этому моменту ещё пуст.
    const page = panel?.parentElement?.querySelector<HTMLElement>('.main');
    if (!panel || !page) return;
    const root = document.documentElement;
    const L = loop();
    /** 1 — меню на месте, 0 — за краем. */
    const spring = L.spring(live.current.away ? 0 : 1, MASS.sheet);
    let held = false;
    /** Насколько меню сдвигает колонку страницы, px. */
    let gap = 0;

    /* Пока меню в пути, страница уже разложена во всю ширину и только сдвинута: в конце ничего
       не перекладывается рывком. Обычная раскладка возвращается, когда меню встало на место. */
    const lay = (gone: boolean) => {
      if (gone) root.dataset.side = 'away';
      else delete root.dataset.side;
    };
    const column = () => {
      const inner = page.firstElementChild ?? page;
      return inner.getBoundingClientRect().left + parseFloat(getComputedStyle(inner).paddingLeft);
    };
    const draw = () => {
      const x = Math.min(1, Math.max(0, spring.x));
      const still = !held && spring.goal === x;
      if (still && x === 1) lay(false);
      // доехало — встало: у края меню не раскачивается
      if (still && spring.x !== x) L.set(spring, x);
      panel.style.transform = x === 1 ? '' : `translateX(${((x - 1) * 100).toFixed(2)}%)`;
      const moving = x > 0 && !(still && x === 1);
      page.style.setProperty('transform', moving ? `translateX(${(x * gap).toFixed(2)}px)` : '');
      const bar = document.querySelector<HTMLElement>('.pc-cmd');
      if (bar) bar.style.translate = moving ? `${((x * WIDTH) / 2).toFixed(2)}px` : '';
    };
    spring.onChange = L.render(draw);

    const begin = () => {
      page.style.removeProperty('transform');
      lay(false);
      const shown = column();
      lay(true);
      gap = shown - column();
    };
    const end = (goal: 0 | 1) => {
      held = false;
      settleSwipe(spring, goal);
      if (live.current.away !== (goal === 0)) live.current.onAway(goal === 0);
    };
    const hold = (x: number) => L.hold(spring, Math.min(1, Math.max(0, x)), 0);
    const start = () => {
      begin();
      held = true;
    };
    const free = () => !document.querySelector('.q-sheet-wrap');
    const far = (distance: number, velocity: number) =>
      distance > WIDTH * SHARE || velocity > FLING;

    const hide = swipe(panel, {
      axis: 'x',
      direction: -1,
      filter: free,
      onStart: start,
      onMove: (distance) => hold(1 - distance / WIDTH),
      onEnd: (distance, velocity) => end(far(distance, velocity) ? 0 : 1),
      onCancel: () => end(1),
    });
    const show = swipe(page, {
      axis: 'x',
      direction: 1,
      filter: (event) => live.current.away && event.clientX <= EDGE && free(),
      onStart: start,
      onMove: (distance) => hold(distance / WIDTH),
      onEnd: (distance, velocity) => end(far(distance, velocity) ? 1 : 0),
      onCancel: () => end(0),
    });
    toggle.current = (gone) => {
      begin();
      end(gone ? 0 : 1);
    };

    lay(live.current.away);
    draw();
    return () => {
      hide();
      show();
      spring.onChange = null;
      L.set(spring, 1);
      lay(false);
      page.style.removeProperty('transform');
    };
  }, []);

  /* Нажал кнопку — фокус переходит на обратную, а не теряется вместе со спрятанным меню. */
  const pressed = useRef(false);
  const press = (gone: boolean) => {
    pressed.current = true;
    toggle.current(gone);
  };
  useEffect(() => {
    if (!pressed.current) return;
    pressed.current = false;
    document.querySelector<HTMLElement>(away ? '.side-show' : '.side-hide')?.focus();
  }, [away]);

  return (
    <>
      <aside ref={side} className="side" aria-label="Боковая панель" inert={away}>
        {children}
        <IconButton
          icon="back"
          label="Спрятать меню"
          className="side-hide"
          onClick={() => press(true)}
        />
      </aside>
      {away && (
        <IconButton
          icon="list"
          label="Показать меню"
          className="side-show"
          onClick={() => press(false)}
        />
      )}
    </>
  );
}
