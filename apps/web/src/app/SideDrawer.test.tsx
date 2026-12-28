import { loop } from '@qubite/motion';
import { LookProvider } from '@qubite/ui';
import { act, cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, expect, it } from 'vitest';
import { SideDrawer } from './SideDrawer';
import { useSideAway } from './side-away';

afterEach(() => {
  cleanup();
  localStorage.clear();
});

function Demo() {
  const [away, setAway] = useSideAway();
  return (
    <LookProvider>
      <SideDrawer away={away} onAway={setAway}>
        <button type="button">Planner</button>
      </SideDrawer>
      <div className="main">
        <div className="main-in">Дела</div>
      </div>
    </LookProvider>
  );
}
let now = 0;
const settle = () => act(() => void Array.from({ length: 200 }, () => loop().frame((now += 16))));
const side = () => document.documentElement.dataset.side;

it('меню прячется, помнит это и возвращается; фокус не теряется', () => {
  const { unmount } = render(<Demo />);
  settle();
  expect(side()).toBeUndefined();
  fireEvent.click(screen.getByRole('button', { name: 'Спрятать меню' }));
  settle();
  expect(side()).toBe('away');
  const menu = document.querySelector<HTMLElement>('.side')!;
  expect(menu).toHaveAttribute('inert');
  expect(menu.style.transform).toBe('translateX(-100.00%)');
  expect(screen.getByRole('button', { name: 'Показать меню' })).toHaveFocus();

  // Открыли заново — меню всё ещё спрятано.
  unmount();
  expect(side()).toBeUndefined();
  render(<Demo />);
  settle();
  expect(side()).toBe('away');

  fireEvent.click(screen.getByRole('button', { name: 'Показать меню' }));
  settle();
  expect(side()).toBeUndefined();
  expect(document.querySelector<HTMLElement>('.side')!.style.transform).toBe('');
  expect(screen.queryByRole('button', { name: 'Показать меню' })).toBeNull();
  expect(document.querySelector('.side-hide')).toHaveFocus();
});
