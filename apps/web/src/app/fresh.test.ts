import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { watchFresh } from './fresh';

/* Новая версия открывается, пока на неё не смотрят, и ничего недописанного не теряет (APP-006). */
let hidden = false;
let stop = () => {};
const worker = new EventTarget();
const tell = vi.fn();
const reload = vi.fn();
let talking = false;

const ready = () =>
  worker.dispatchEvent(new MessageEvent('message', { data: { type: 'qubite:fresh' } }));
const hide = (now: boolean) => {
  hidden = now;
  document.dispatchEvent(new Event('visibilitychange'));
};

beforeEach(() => {
  hidden = false;
  talking = false;
  vi.spyOn(document, 'hidden', 'get').mockImplementation(() => hidden);
  Object.defineProperty(navigator, 'serviceWorker', { configurable: true, value: worker });
  stop = watchFresh({ tell, talking: () => talking, reload });
});
afterEach(() => {
  stop();
  vi.restoreAllMocks();
  tell.mockClear();
  reload.mockClear();
  document.body.innerHTML = '';
  Reflect.deleteProperty(navigator, 'serviceWorker');
});

describe('новая версия в приложении', () => {
  it('смотрят на страницу — сказать; свернули — открыть новую', () => {
    hide(true);
    expect(reload).not.toHaveBeenCalled();
    hide(false);
    ready();
    expect(tell).toHaveBeenCalledTimes(1);
    expect(reload).not.toHaveBeenCalled();
    hide(true);
    expect(reload).toHaveBeenCalledTimes(1);
  });

  it('скачалась, пока приложение свёрнуто, — открыть молча', () => {
    hide(true);
    ready();
    expect(tell).not.toHaveBeenCalled();
    expect(reload).toHaveBeenCalledTimes(1);
  });

  it('недописанное и запись голоса не теряются', () => {
    document.body.innerHTML = '<textarea></textarea><input type="search" />';
    const [text, search] = [document.querySelector('textarea')!, document.querySelector('input')!];
    text.value = 'мысль на ходу';
    ready();
    hide(true);
    expect(reload).not.toHaveBeenCalled();
    text.value = '';
    search.value = 'физика';
    talking = true;
    hide(true);
    expect(reload).not.toHaveBeenCalled();
    talking = false;
    hide(true);
    expect(reload).toHaveBeenCalledTimes(1);
  });

  it('управляемое поле React (где defaultValue совпадает с value) тоже защищает черновик', () => {
    document.body.innerHTML = '<input type="text" value="" />';
    const field = document.querySelector('input')!;
    field.dispatchEvent(new FocusEvent('focusin', { bubbles: true }));
    // Как делает React при controlled input: обновляет и value, и defaultValue.
    field.value = 'черновик в Command';
    field.defaultValue = field.value;
    field.dispatchEvent(new Event('input', { bubbles: true }));
    ready();
    hide(true);
    expect(reload).not.toHaveBeenCalled();

    // Отправили форму — поле снова пустое, можно обновляться.
    field.value = '';
    field.defaultValue = '';
    hide(true);
    expect(reload).toHaveBeenCalledTimes(1);
  });
});
