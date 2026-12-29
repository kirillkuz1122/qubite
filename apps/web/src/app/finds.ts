/** Что нашёл сервер, пока человек пишет в Command: тетради — по названию и почерку, файлы Диска. */
import { useQuery } from '@tanstack/react-query';
import { useEffect, useMemo, useState } from 'react';
import { api } from '../api';
import { must } from '../auth/client';
import { plural } from './data';
import type { CommandEntry } from './command';
import { KIND_ICON, kindOf, sizeText } from './drive/model';

/** Пишут дальше — спрашивать рано. */
const PAUSE_MS = 220;
/** Столько тетрадей и столько файлов в подсказке: остальные — в своих разделах. */
const FOUND = 2;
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
  const drive = useQuery({
    queryKey: ['command', 'drive', q],
    queryFn: () =>
      must(
        api.GET('/api/v1/drive/items', {
          params: { query: { view: 'folder', sort: 'modified', q } },
        }),
      ),
    enabled: q.length >= 3,
    staleTime: 60_000,
    retry: false,
  });
  const books = ink.data?.items;
  const files = drive.data?.items;
  return useMemo<CommandEntry[]>(
    () =>
      q.length < 3
        ? NOTHING
        : [
            ...(books ?? []).slice(0, FOUND).map<CommandEntry>((one) => ({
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
            ...(files ?? []).slice(0, FOUND).map<CommandEntry>((one) => ({
              id: `drive-${one.id}`,
              title: one.name,
              where: one.kind === 'folder' ? 'Диск · папка' : `Диск · ${sizeText(one.size)}`,
              color: 'sky',
              icon: KIND_ICON[kindOf(one)],
              group: 'object',
              run: { type: 'drive', id: one.id },
            })),
          ],
    [q, books, files],
  );
}
