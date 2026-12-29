/** Что нашёл сервер, пока человек пишет в Command: тетради — по названию и по почерку. */
import { useQuery } from '@tanstack/react-query';
import { useEffect, useMemo, useState } from 'react';
import { api } from '../api';
import { must } from '../auth/client';
import { plural } from './data';
import type { CommandEntry } from './command';

/** Пишут дальше — спрашивать рано. */
const PAUSE_MS = 220;
/** Столько тетрадей в подсказке: остальные — на полке в «Рисовании». */
const FOUND = 3;
const NOTHING: CommandEntry[] = [];

export function useFinds(query: string, on: boolean): CommandEntry[] {
  const [q, setQ] = useState('');
  const next = on ? query.trim().toLowerCase() : '';
  useEffect(() => {
    const timer = setTimeout(() => setQ(next), next ? PAUSE_MS : 0);
    return () => clearTimeout(timer);
  }, [next]);
  const ink = useQuery({
    queryKey: ['command', 'ink', q],
    queryFn: () => must(api.GET('/api/v1/ink', { params: { query: { q } } })),
    enabled: q.length >= 3,
    staleTime: 60_000,
    retry: false,
  });
  const items = ink.data?.items;
  return useMemo(
    () =>
      q.length < 3 || !items
        ? NOTHING
        : items.slice(0, FOUND).map((one) => ({
            id: `ink-${one.id}`,
            title: one.title,
            where: one.hits?.[0]
              ? `Рисование · «${one.hits[0].text}»`
              : `Рисование · ${one.pages} ${plural(one.pages, 'лист', 'листа', 'листов')}`,
            color: 'sky',
            icon: 'ink',
            group: 'object',
            run: { type: 'ink', id: one.id },
          })),
    [q, items],
  );
}
