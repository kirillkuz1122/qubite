/** Какие разделы человек держит в доке телефона (D-1233): набор свой у каждого устройства. */
const SAVED_IN = 'qubite.dock.v1';

export function loadDock(): string[] | null {
  try {
    const saved: unknown = JSON.parse(localStorage.getItem(SAVED_IN) ?? 'null');
    return Array.isArray(saved) ? saved.filter((id) => typeof id === 'string') : null;
  } catch {
    return null;
  }
}

export function saveDock(ids: string[]) {
  try {
    localStorage.setItem(SAVED_IN, JSON.stringify(ids));
  } catch {
    // Запрет хранилища не мешает: набор живёт до перезагрузки.
  }
}

/**
 * Что показать в доке. Раздел могли убрать из Qubite или у человека его нет (Пульт — только у
 * владельца): такого не показываем, но и не забываем. Ничего не осталось — набор по умолчанию.
 */
export function dockOf<T extends string>(saved: string[] | null, all: T[], usual: T[]): T[] {
  const mine = [...new Set(saved ?? [])].filter((id): id is T => all.includes(id as T));
  return mine.length ? mine : usual.filter((id) => all.includes(id));
}
