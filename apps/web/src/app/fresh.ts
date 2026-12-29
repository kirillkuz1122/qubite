/**
 * Новая версия сайта внутри приложения (APP-006). Приложение открывает свою копию сразу, а новую
 * качает рядом (`public/sw.js`). Когда она готова, страница меняется, пока на неё не смотрят:
 * свернули — открылась заново на том же месте. Не сворачивают — о ней скажет сообщение внизу.
 */
const FRESH = 'qubite:fresh';
/** У этих полей нет недописанного: выбор уже сохранён, а поиск легко повторить. */
const SETTLED = ['checkbox', 'radio', 'range', 'hidden', 'search'];

/** Есть недописанное: обновить страницу — потерять его. */
const writing = () =>
  [...document.querySelectorAll<HTMLInputElement | HTMLTextAreaElement>('input, textarea')].some(
    (field) => !SETTLED.includes(field.type) && field.value !== field.defaultValue,
  );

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
  return () => {
    worker?.removeEventListener('message', heard);
    document.removeEventListener('visibilitychange', leave);
  };
}
