import { expect, it } from 'vitest';
import { inkFolders, shelfListing, withoutService } from './ink';
import type { InkShelf } from './android';

const shelf: InkShelf = {
  state: 'offline',
  paper: 'lines',
  items: [
    {
      id: 'a',
      title: 'Матанализ',
      kind: 'pages',
      pages: 3,
      updated_at: '2026-12-20T10:00:00Z',
      cover: '/__ink/cover/a?v=1',
    },
    {
      id: 'b',
      title: 'Черновик',
      kind: 'canvas',
      pages: 1,
      updated_at: '2026-12-26T10:00:00Z',
      cover: null,
    },
  ],
};

it('в приложении — тетради планшета, свежие первыми', () => {
  const all = shelfListing(shelf, '', new Map());
  expect(all.items.map((i) => i.id)).toEqual(['b', 'a']);
  expect(all.shelf).toEqual({ state: 'offline', paper: 'lines' });
  expect(all.items[1]?.cover).toBe('/__ink/cover/a?v=1');
  // Старое приложение чужих тетрадей не знает: всё своё.
  expect(all.items[1]?.access).toBe('owner');
});

it('поиск — по названию на планшете и по почерку с сервера', () => {
  expect(shelfListing(shelf, ' матан ', new Map()).items.map((i) => i.id)).toEqual(['a']);
  expect(shelfListing(shelf, 'синус', new Map([['b', []]])).items.map((i) => i.id)).toEqual(['b']);
  expect(shelfListing(shelf, 'синус', new Map()).items).toEqual([]);
});

it('корзина отдельно, папки — по алфавиту; у старого приложения их нет', () => {
  const [a, b] = shelf.items;
  const now: InkShelf = {
    ...shelf,
    items: [
      { ...a!, folder: 'Физика', trashed_at: null },
      { ...b!, folder: 'Алгебра', trashed_at: null },
      { ...b!, id: 'c', folder: 'Физика', trashed_at: '2026-12-25T10:00:00Z' },
    ],
  };
  const all = shelfListing(now, '', new Map());
  expect(all.items.map((i) => i.id)).toEqual(['b', 'a']);
  expect(inkFolders(all.items)).toEqual(['Алгебра', 'Физика']);
  expect(shelfListing(now, '', new Map(), true).items.map((i) => i.id)).toEqual(['c']);
  expect(inkFolders(shelfListing(shelf, '', new Map()).items)).toEqual([]);
});

it('служебные тетради — отдельно от рисунков, а в корзине видно всё', () => {
  const item = (id: string, title: string) => ({
    id,
    title,
    kind: 'pages' as const,
    pages: 1,
    updated_at: '2026-12-28T10:00:00Z',
    folder: '',
    access: 'owner' as const,
    cover: null,
    trashed_at: null,
  });
  const list = {
    items: [
      item('cf1b6db6-0cb3-4377-bfba-720645dc2d76', 'Физика'),
      item('bd2ce0d1-8bf0-3dfd-9c21-868e892da74a', 'Мой почерк'),
    ],
  };
  const shown = withoutService(list, false);
  expect(shown.items.map((one) => one.title)).toEqual(['Физика']);
  expect(shown.service?.map((one) => one.title)).toEqual(['Мой почерк']);
  expect(withoutService(list, true).items).toHaveLength(2);
});
