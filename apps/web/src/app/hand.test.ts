import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import type { QubiteAndroid } from './android';
import { HAND, installHandwriting, joined, type HandDetail } from './hand';

let stop = () => {};
const open = vi.fn();
const close = vi.fn();

beforeEach(() => {
  window.QubiteAndroid = {
    writeByHand: open,
    closeHand: close,
  } as unknown as QubiteAndroid;
  document.body.innerHTML =
    '<form><input aria-label="Command" value="купить"></form><input type="password"><button>x</button>';
  stop = installHandwriting();
});
afterEach(() => {
  stop();
  delete window.QubiteAndroid;
  vi.clearAllMocks();
});

const touch = (el: Element, pointerType = 'pen') => {
  const event = new Event('pointerdown', { bubbles: true });
  Object.assign(event, { pointerType });
  el.dispatchEvent(event);
};
const say = (detail: HandDetail) => window.dispatchEvent(new CustomEvent(HAND, { detail }));

it('стилус открывает место для письма, а прочитанное появляется в поле', () => {
  const field = document.querySelector('input')!;
  const typed = vi.fn();
  field.addEventListener('input', typed);
  touch(field, 'touch');
  expect(open).not.toHaveBeenCalled();
  touch(field);
  expect(open).toHaveBeenCalledOnce();
  expect(field.inputMode).toBe('none');
  say({ text: 'грожжи' });
  say({ text: 'дрожжи' });
  expect(field.value).toBe('купить дрожжи');
  expect(typed).toHaveBeenCalledTimes(2);

  const sent = vi.fn((event: Event) => event.preventDefault());
  field.form!.addEventListener('submit', sent);
  say({ text: 'дрожжи завтра', send: true });
  expect(sent).toHaveBeenCalledOnce();
  expect(field.value).toBe('купить дрожжи завтра');
  say({ closed: 'done' });
  expect(field.hasAttribute('inputmode')).toBe(false);
  say({ text: 'поздно' });
  expect(field.value).toBe('купить дрожжи завтра');
});

it('пароль и кнопки стилус не трогает', () => {
  touch(document.querySelector('input[type=password]')!);
  touch(document.querySelector('button')!);
  expect(open).not.toHaveBeenCalled();
});

it('слова — через пробел, знаки — вплотную', () => {
  expect(joined('купить', 'хлеб')).toBe('купить хлеб');
  expect(joined('купить ', 'хлеб')).toBe('купить хлеб');
  expect(joined('хлеб', ', молоко')).toBe('хлеб, молоко');
  expect(joined('', 'хлеб')).toBe('хлеб');
});
