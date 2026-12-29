import { act, cleanup, fireEvent, render, screen, within } from '@testing-library/react';
import { useState } from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { Dock, type DockProps, type NavItem } from './Dock';
import { arranged } from './DockPad';
import { LookProvider } from './look';

type Id = 'home' | 'today' | 'planner' | 'docs' | 'ink' | 'inbox';
const ALL: NavItem<Id>[] = [
  { id: 'home', label: 'Главная', icon: 'home' },
  { id: 'today', label: 'Сегодня', icon: 'today' },
  { id: 'planner', label: 'Planner', icon: 'planner' },
  { id: 'docs', label: 'Docs', icon: 'docs' },
  { id: 'ink', label: 'Рисование', icon: 'ink' },
  { id: 'inbox', label: 'Входящие', icon: 'inbox', count: 2, badge: true },
];

function Demo({ start, ...rest }: { start: Id[] } & Partial<DockProps<Id>>) {
  const [dock, setDock] = useState(start);
  const [pad, setPad] = useState(false);
  const [current, setCurrent] = useState<Id>('home');
  return (
    <LookProvider>
      <Dock
        items={dock.map((id) => ALL.find((one) => one.id === id)!)}
        rest={ALL.filter((one) => !dock.includes(one.id))}
        current={current}
        onGo={setCurrent}
        pad={pad}
        onPad={setPad}
        onArrange={setDock}
        open={false}
        onOpenChange={() => {}}
        {...rest}
      >
        <input aria-label="Строка Command" />
      </Dock>
    </LookProvider>
  );
}

const nav = () => screen.getByRole('navigation', { name: 'Разделы' });
const inDock = () =>
  [...nav().querySelectorAll<HTMLElement>('.q-navb')].map((one) => one.dataset.navTarget);
const more = () => screen.getByRole('button', { name: 'Ещё' });
const pad = () => screen.getByRole('dialog', { name: 'Ещё' });

/** jsdom не считает геометрию: док шириной 336 px внизу экрана, под пальцем — `under`. */
let under: Element | null = null;
beforeEach(() => {
  vi.useFakeTimers();
  under = null;
  vi.spyOn(HTMLElement.prototype, 'offsetWidth', 'get').mockReturnValue(336);
  document.elementFromPoint = () => under;
  vi.spyOn(HTMLElement.prototype, 'getBoundingClientRect').mockReturnValue(
    new DOMRect(12, 700, 336, 64),
  );
});
afterEach(() => {
  cleanup();
  vi.useRealTimers();
  vi.restoreAllMocks();
});

const touch = { pointerId: 1, isPrimary: true, button: 0, pointerType: 'touch' };
const wait = (ms: number) => act(() => void vi.advanceTimersByTime(ms));

describe('набор дока', () => {
  it('вставить, переставить, вынести; полный док меняет раздел на том месте, куда отпустили', () => {
    expect(arranged(['a', 'b'], 'c', 1, 4)).toEqual(['a', 'c', 'b']);
    expect(arranged(['a', 'b', 'c'], 'a', 2, 4)).toEqual(['b', 'c', 'a']);
    expect(arranged(['a', 'b'], 'b', null, 4)).toEqual(['a']);
    expect(arranged(['a', 'b', 'c', 'd'], 'x', 2, 4)).toEqual(['a', 'b', 'x', 'd']);
    expect(arranged(['a', 'b', 'c', 'd'], 'a', 3, 4)).toEqual(['b', 'c', 'd', 'a']);
  });

  it('последний раздел не вынести, чужой мимо дока ничего не меняет', () => {
    expect(arranged(['a'], 'a', null, 4)).toEqual(['a']);
    expect(arranged(['a', 'b'], 'x', null, 4)).toEqual(['a', 'b']);
  });
});

describe('панель «Ещё»', () => {
  it('нажатие открывает её, плитка ведёт в раздел и закрывает', () => {
    render(<Demo start={['home', 'today']} />);
    expect(inDock()).toEqual(['home', 'today', 'more']);
    // непрочитанное из «Входящих» видно и на закрытой панели
    expect(more().querySelector('.q-badge')).not.toBeNull();
    fireEvent.click(more());
    expect(within(pad()).getAllByRole('button').slice(1)).toHaveLength(4);
    fireEvent.click(within(pad()).getByRole('button', { name: 'Docs' }));
    // раздела нет в доке — подсвечено «Ещё»
    expect(more()).toHaveAttribute('aria-current', 'page');
  });

  it('повёл от дока вверх — тот же палец выбирает плитку', () => {
    const go = vi.fn();
    render(<Demo start={['home', 'today']} onGo={go} />);
    fireEvent.pointerDown(screen.getByRole('button', { name: 'Сегодня' }), {
      ...touch,
      clientX: 100,
      clientY: 730,
    });
    fireEvent.pointerMove(window, { ...touch, clientX: 102, clientY: 710 });
    const docs = within(pad()).getByRole('button', { name: 'Docs' });
    under = docs;
    fireEvent.pointerMove(window, { ...touch, clientX: 200, clientY: 560 });
    expect(docs).toHaveAttribute('data-hot', 'true');
    // имя раздела под пальцем пишут точки: сам палец его закрывает
    expect(within(pad()).getByRole('img', { name: 'Docs' })).toBeInTheDocument();
    fireEvent.pointerUp(window, { ...touch, clientX: 200, clientY: 560 });
    expect(go).toHaveBeenCalledWith('docs');
  });

  it('зажал и отпустил — панель ждёт; побывал на плитке и увёл палец — передумал', () => {
    const go = vi.fn();
    const open = vi.fn();
    render(<Demo start={['home', 'today']} onGo={go} onPad={open} />);
    const home = screen.getByRole('button', { name: 'Главная' });
    const at = { ...touch, clientX: 40, clientY: 730 };
    fireEvent.pointerDown(home, at);
    wait(310);
    expect(open).toHaveBeenLastCalledWith(true);
    fireEvent.pointerUp(window, at);
    expect(open).toHaveBeenCalledTimes(1);

    cleanup();
    open.mockClear();
    render(<Demo start={['home', 'today']} onGo={go} />);
    fireEvent.pointerDown(screen.getByRole('button', { name: 'Главная' }), at);
    wait(310);
    under = within(pad()).getByRole('button', { name: 'Docs' });
    fireEvent.pointerMove(window, { ...at, clientX: 200, clientY: 560 });
    under = null;
    fireEvent.pointerMove(window, { ...at, clientX: 200, clientY: 200 });
    fireEvent.pointerUp(window, { ...at, clientX: 200, clientY: 200 });
    expect(go).not.toHaveBeenCalled();
    wait(1_000);
    expect(nav().querySelector('.q-dock-ind')).not.toBeNull();
  });

  it('нажатие пальцем срабатывает один раз, даже если браузер не прислал click', () => {
    const go = vi.fn();
    render(<Demo start={['home', 'today']} onGo={go} />);
    const today = screen.getByRole('button', { name: 'Сегодня' });
    const at = { ...touch, clientX: 100, clientY: 730 };
    fireEvent.pointerDown(today, at);
    fireEvent.pointerUp(window, at);
    expect(go).toHaveBeenCalledTimes(1);
    // а прислал — второй раз раздел не открываем
    fireEvent.click(today, { detail: 1 });
    expect(go).toHaveBeenCalledTimes(1);
    // мышь и клавиатура — обычным нажатием
    fireEvent.pointerDown(today, { ...at, pointerType: 'mouse' });
    fireEvent.pointerUp(window, { ...at, pointerType: 'mouse' });
    fireEvent.click(today, { detail: 1 });
    expect(go).toHaveBeenCalledTimes(2);
  });

  it('дотащил подсветку до «Ещё» — док после этого нажимается', () => {
    const go = vi.fn();
    render(<Demo start={['home', 'today']} onGo={go} />);
    const at = { ...touch, clientY: 730 };
    const swipeToMore = () => {
      fireEvent.pointerDown(screen.getByRole('button', { name: 'Главная' }), {
        ...at,
        clientX: 40,
      });
      for (const x of [90, 170, 250])
        fireEvent.pointerMove(screen.getByRole('button', { name: 'Главная' }), {
          ...at,
          clientX: x,
        });
      fireEvent.pointerUp(screen.getByRole('button', { name: 'Главная' }), { ...at, clientX: 250 });
    };
    const tap = (button: HTMLElement) => {
      fireEvent.pointerDown(button, { ...at, clientX: 100 });
      fireEvent.pointerUp(button, { ...at, clientX: 100 });
    };
    swipeToMore();
    expect(more()).toHaveAttribute('aria-expanded', 'true');
    tap(more());
    expect(more()).toHaveAttribute('aria-expanded', 'false');
    swipeToMore();
    tap(screen.getByRole('button', { name: 'Сегодня' }));
    expect(go).toHaveBeenCalledExactlyOnceWith('today');
  });

  it('Tab в открытой панели «Ещё» не попадает в скрытую строку Command', () => {
    render(<Demo start={['home', 'today']} />);
    const input = screen.getByLabelText('Строка Command');
    expect(input.closest('.q-dock-field')).toHaveAttribute('inert');
    fireEvent.click(more());
    for (let i = 0; i < 12; i++) {
      fireEvent.keyDown(document.activeElement ?? pad(), { key: 'Tab' });
      expect(document.activeElement).not.toBe(input);
    }
    expect(document.activeElement).not.toBe(pad());
  });

  it('вбок по доку панель не открывает', () => {
    const open = vi.fn();
    render(<Demo start={['home', 'today']} onPad={open} />);
    fireEvent.pointerDown(screen.getByRole('button', { name: 'Главная' }), {
      ...touch,
      clientX: 40,
      clientY: 730,
    });
    fireEvent.pointerMove(window, { ...touch, clientX: 80, clientY: 728 });
    wait(600);
    expect(open).not.toHaveBeenCalled();
  });
});

describe('свой док', () => {
  const arrange = () => {
    fireEvent.click(more());
    fireEvent.click(within(pad()).getByRole('button', { name: 'Изменить' }));
  };

  it('нажатием: из панели — в док, из дока — обратно, пятому места нет', () => {
    render(<Demo start={['home', 'today', 'planner']} />);
    arrange();
    fireEvent.click(screen.getByRole('button', { name: 'Рисование: в док' }));
    expect(inDock()).toEqual(['home', 'today', 'planner', 'ink', 'more']);
    fireEvent.click(screen.getByRole('button', { name: 'Docs: в док' }));
    expect(inDock()).toEqual(['home', 'today', 'planner', 'ink', 'more']);
    expect(screen.getByRole('status')).toHaveTextContent('В доке четыре места');
    fireEvent.click(screen.getByRole('button', { name: 'Главная: убрать из дока' }));
    expect(inDock()).toEqual(['today', 'planner', 'ink', 'more']);
  });

  it('пальцем: раздел ложится туда, куда отпустили, а Escape возвращает всё', () => {
    render(<Demo start={['home', 'today', 'planner']} />);
    arrange();
    const carry = (to: { clientX: number; clientY: number }) => {
      fireEvent.pointerDown(screen.getByRole('button', { name: 'Рисование: в док' }), {
        ...touch,
        clientX: 200,
        clientY: 560,
      });
      fireEvent.pointerMove(window, { ...touch, clientX: 200, clientY: 580 });
      fireEvent.pointerMove(window, { ...touch, ...to });
    };
    carry({ clientX: 20, clientY: 730 });
    expect(inDock()).toEqual(['ink', 'home', 'today', 'planner', 'more']);
    fireEvent.keyDown(window, { key: 'Escape' });
    expect(inDock()).toEqual(['home', 'today', 'planner', 'more']);
    carry({ clientX: 90, clientY: 730 });
    fireEvent.pointerUp(window, { ...touch, clientX: 90, clientY: 730 });
    expect(inDock()).toEqual(['home', 'ink', 'today', 'planner', 'more']);
  });

  it('зажал плитку — она уже в руке', () => {
    render(<Demo start={['home', 'today']} />);
    fireEvent.click(more());
    fireEvent.pointerDown(within(pad()).getByRole('button', { name: 'Docs' }), {
      ...touch,
      clientX: 200,
      clientY: 560,
    });
    wait(430);
    expect(within(pad()).getByRole('button', { name: 'Готово' })).toBeInTheDocument();
    fireEvent.pointerMove(window, { ...touch, clientX: 20, clientY: 730 });
    fireEvent.pointerUp(window, { ...touch, clientX: 20, clientY: 730 });
    expect(inDock()).toEqual(['docs', 'home', 'today', 'more']);
  });

  it('переполненная сетка прокручивается пальцем и в обычном режиме, и в правке', () => {
    const go = vi.fn();
    render(<Demo start={['home', 'today']} onGo={go} />);
    fireEvent.click(more());
    const grid = pad().querySelector<HTMLElement>('.q-pad-grid')!;
    const h1 = vi.spyOn(grid, 'scrollHeight', 'get').mockReturnValue(400);
    const h2 = vi.spyOn(grid, 'clientHeight', 'get').mockReturnValue(160);
    try {
      const tile = within(pad()).getByRole('button', { name: 'Docs' });
      fireEvent.pointerDown(tile, { ...touch, clientX: 120, clientY: 500 });
      fireEvent.pointerMove(window, { ...touch, clientX: 120, clientY: 420 });
      fireEvent.pointerUp(window, { ...touch, clientX: 120, clientY: 420 });
      expect(grid.scrollTop).toBe(80);
      expect(go).not.toHaveBeenCalled();

      fireEvent.click(within(pad()).getByRole('button', { name: 'Изменить' }));
      const editTile = within(pad()).getByRole('button', { name: 'Docs: в док' });
      fireEvent.pointerDown(editTile, { ...touch, clientX: 120, clientY: 420 });
      fireEvent.pointerMove(window, { ...touch, clientX: 120, clientY: 460 });
      fireEvent.pointerUp(window, { ...touch, clientX: 120, clientY: 460 });
      expect(grid.scrollTop).toBe(40);
      expect(inDock()).toEqual(['home', 'today', 'more']);
    } finally {
      h1.mockRestore();
      h2.mockRestore();
    }
  });
});

describe('оранжевая кнопка', () => {
  const button = () => nav().querySelector<HTMLElement>('.q-dock-cmd')!;

  it('закрыта строка — открывает, открыта — делает то, что сказано', () => {
    const open = vi.fn();
    const send = vi.fn();
    const view = render(<Demo start={['home']} onOpenChange={open} />);
    fireEvent.click(button());
    expect(open).toHaveBeenCalledWith(true);
    view.rerender(
      <Demo
        start={['home']}
        open
        onOpenChange={open}
        action={{ icon: 'send', label: 'Отправить', onClick: send }}
      />,
    );
    fireEvent.click(screen.getByRole('button', { name: 'Отправить' }));
    expect(send).toHaveBeenCalledTimes(1);
    expect(open).toHaveBeenCalledTimes(1);
  });

  it('зажал — говоришь, отпустил — готово, увёл палец — передумал', () => {
    const talk = { start: vi.fn(), end: vi.fn() };
    const open = vi.fn();
    render(<Demo start={['home']} onTalk={talk} onOpenChange={open} />);
    const at = { ...touch, clientX: 320, clientY: 730 };
    fireEvent.pointerDown(button(), at);
    wait(330);
    expect(talk.start).toHaveBeenCalledTimes(1);
    fireEvent.pointerUp(window, at);
    fireEvent.click(button(), { detail: 1 });
    expect(talk.end).toHaveBeenLastCalledWith(false);
    // то же касание не открывает строку для письма
    expect(open).not.toHaveBeenCalled();
    // а клавиатурный Enter/Space (detail === 0) после удержания работает
    fireEvent.click(button(), { detail: 0 });
    expect(open).toHaveBeenCalledTimes(1);
    open.mockClear();

    fireEvent.pointerDown(button(), at);
    wait(330);
    fireEvent.pointerUp(window, { ...at, clientX: 200 });
    expect(talk.end).toHaveBeenLastCalledWith(true);

    // короткое нажатие — не разговор
    fireEvent.pointerDown(button(), at);
    wait(120);
    fireEvent.pointerUp(window, at);
    fireEvent.click(button());
    expect(talk.start).toHaveBeenCalledTimes(2);
    expect(open).toHaveBeenCalledWith(true);
  });
});
