/**
 * Новая версия сайта внутри приложения (APP-006). Приложение открывает свою копию сразу, а новую
 * качает рядом (`public/sw.js`). Когда она готова, страница меняется, пока на неё не смотрят:
 * свернули — открылась заново на том же месте. Не сворачивают — о ней скажет сообщение внизу.
 */
const FRESH = 'qubite:fresh';
/** У этих полей нет недописанного: выбор уже сохранён, а поиск легко повторить. */
const SETTLED = ['checkbox', 'radio', 'range', 'hidden', 'search'];

/** Есть недописанное: обновить страницу — потерять его. */
const isEditable = (node: EventTarget | null): node is HTMLInputElement | HTMLTextAreaElement =>
  (node instanceof HTMLInputElement || node instanceof HTMLTextAreaElement) &&
  !node.disabled &&
  !node.readOnly &&
  !SETTLED.includes(node.type);

/** Следить за новой версией. Возвращает функцию остановки. */
export function watchFresh({
  tell,
  talking,
  reload = () => location.reload(),
}: {
  /** Новая версия готова, а на страницу смотрят. */
  tell: () => void;
  /** Идёт запись голоса. */
  talking: () => boolean;
  reload?: () => void;
}): () => void {
  // В окне без https и в тестах его нет.
  const worker = navigator.serviceWorker as ServiceWorkerContainer | undefined;
  // У управляемых React-полей `defaultValue` синхронизируется с `value`, поэтому запоминаем
  // исходное значение при фокусе и помечаем поля, в которых человек действительно печатал.
  const baseline = new WeakMap<Element, string>();
  const edited = new WeakSet<Element>();
  const onFocus = (event: FocusEvent) => {
    if (isEditable(event.target) && !baseline.has(event.target)) {
      baseline.set(event.target, event.target.value);
    }
  };
  const onInput = (event: Event) => {
    if (!isEditable(event.target)) return;
    if (!baseline.has(event.target)) baseline.set(event.target, '');
    edited.add(event.target);
  };
  const writing = () =>
    [...document.querySelectorAll<HTMLInputElement | HTMLTextAreaElement>('input, textarea')].some(
      (field) =>
        isEditable(field) &&
        (field.value !== field.defaultValue ||
          (edited.has(field) && field.value !== (baseline.get(field) ?? ''))),
    );
  let ready = false;
  const leave = () => {
    if (ready && document.hidden && !talking() && !writing()) reload();
  };
  const heard = (event: MessageEvent) => {
    if ((event.data as { type?: string } | null)?.type !== FRESH) return;
    ready = true;
    if (document.hidden) leave();
    else tell();
  };
  worker?.addEventListener('message', heard);
  document.addEventListener('visibilitychange', leave);
  document.addEventListener('focusin', onFocus, true);
  document.addEventListener('input', onInput, true);
  return () => {
    worker?.removeEventListener('message', heard);
    document.removeEventListener('visibilitychange', leave);
    document.removeEventListener('focusin', onFocus, true);
    document.removeEventListener('input', onInput, true);
  };
}
