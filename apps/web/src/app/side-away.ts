import { useState } from 'react';

const KEY = 'qubite.side';

/** Спрятал меню — оно спрятано и завтра. */
export function useSideAway() {
  const [away, setAway] = useState(() => {
    try {
      return localStorage.getItem(KEY) === 'away';
    } catch {
      return false;
    }
  });
  const change = (next: boolean) => {
    setAway(next);
    try {
      localStorage.setItem(KEY, next ? 'away' : 'here');
    } catch {
      /* хранилище недоступно — до перезагрузки всё равно работает */
    }
  };
  return [away, change] as const;
}
