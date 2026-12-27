/**
 * Письмо от руки в полях сайта (INK-008, D-1164): в приложении коснулся поля стилусом — под сайтом
 * открывается место для письма, а прочитанное появляется в поле, пока человек пишет.
 *
 * Поле при этом обычное: текст кладётся в него так, будто его напечатали, поэтому Command, поиск и
 * формы об этом не знают. Клавиатура не мешает: у поля на время письма `inputmode="none"`.
 */
import { androidApp } from './android';

export const HAND = 'qubite:hand';

export interface HandDetail {
  /** Всё, что прочитано с тех пор, как открыли место для письма. */
  text?: string;
  /** Отправить форму поля. */
  send?: boolean;
  /** Место для письма закрыли; `keyboard` — человек хочет печатать. */
  closed?: 'done' | 'keyboard';
}

type Field = HTMLInputElement | HTMLTextAreaElement;

const TYPES = new Set(['text', 'search', 'url', '']);
const writable = (el: Element | null): el is Field =>
  ((el instanceof HTMLInputElement && TYPES.has(el.type)) || el instanceof HTMLTextAreaElement) &&
  !el.readOnly &&
  !el.disabled;

/** Записать в поле так, чтобы React увидел ввод. */
function type(el: Field, value: string) {
  const proto = el instanceof HTMLInputElement ? HTMLInputElement : HTMLTextAreaElement;
  Object.getOwnPropertyDescriptor(proto.prototype, 'value')?.set?.call(el, value);
  el.dispatchEvent(new Event('input', { bubbles: true }));
  el.setSelectionRange(value.length, value.length);
}

/** Слово после слова, но знак препинания — вплотную. */
export function joined(before: string, text: string): string {
  if (!before || !text) return before + text;
  return /\s$/.test(before) || /^[,.!?:;)]/.test(text) ? before + text : `${before} ${text}`;
}

export function installHandwriting(): () => void {
  if (!androidApp()?.writeByHand) return () => {};
  let field: Field | null = null;
  let before = '';

  const release = () => {
    field?.removeAttribute('inputmode');
    field?.removeEventListener('blur', left);
    field = null;
  };
  /** Ушли из поля сами — место для письма больше не нужно. */
  const left = () => {
    const was = field;
    setTimeout(() => {
      if (!was || was !== field || document.activeElement === was) return;
      release();
      androidApp()?.closeHand?.();
    }, 250);
  };
  const down = (event: PointerEvent) => {
    if (event.pointerType !== 'pen' || !(event.target instanceof Element)) return;
    const el = event.target.closest('input, textarea');
    if (!writable(el) || el === field) return;
    release();
    field = el;
    before = el.value;
    el.inputMode = 'none';
    el.addEventListener('blur', left);
    androidApp()?.writeByHand?.();
  };
  const hear = (event: Event) => {
    const detail = (event as CustomEvent<HandDetail>).detail;
    const el = field;
    if (!el) return;
    if (detail.text !== undefined) type(el, joined(before, detail.text));
    if (detail.send) {
      before = '';
      if (el.form) el.form.requestSubmit();
      else el.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', bubbles: true }));
    }
    if (detail.closed) {
      release();
      if (detail.closed === 'keyboard') {
        // Клавиатура появляется только при новом фокусе.
        el.blur();
        el.focus();
      }
    }
  };
  document.addEventListener('pointerdown', down, true);
  window.addEventListener(HAND, hear);
  return () => {
    document.removeEventListener('pointerdown', down, true);
    window.removeEventListener(HAND, hear);
    release();
  };
}
