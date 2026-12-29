/** «Рисование» (INK-005): тетради с планшета. Рисуют в приложении, сайт показывает и ищет. */
import type { components } from '@qubite/api-client';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { api } from '../api';
import { must, useMe } from '../auth/client';
import { androidApp, type InkShelf } from './android';

type ServerItem = components['schemas']['InkItem'];
/** Рисунок в списке. `cover` — готовый адрес картинки: с сервера или из приложения. */
export type InkHit = components['schemas']['InkHit'];
export type InkItem = Pick<
  ServerItem,
  'id' | 'title' | 'kind' | 'pages' | 'updated_at' | 'folder' | 'access'
> & {
  cover: string | null;
  trashed_at: string | null;
  /** Где нашлось: лист и место на нём. Только у поиска. */
  hits?: InkHit[];
};
export interface InkListing {
  items: InkItem[];
  /** «Мой почерк» и «Библиотека рисунков»: отдельно от рисунков. */
  service?: InkItem[];
  /** Есть только в приложении. */
  shelf?: Pick<InkShelf, 'state' | 'paper'>;
}

const fromServer = (item: ServerItem): InkItem => ({
  ...item,
  trashed_at: item.trashed_at ?? null,
  cover: item.cover ? pagePicture(item.id, item.cover.page_id, item.cover.revision) : null,
});

/**
 * Список в приложении: свои тетради планшета, без ожидания сервера. Он нужен только поиску по
 * почерку: [found] — что нашлось там.
 */
export function shelfListing(
  shelf: InkShelf,
  query: string,
  found: Map<string, InkHit[]>,
  trash = false,
): InkListing {
  const q = query.trim().toLowerCase();
  const items = shelf.items
    .map((item) => ({
      ...item,
      folder: item.folder ?? '',
      access: item.access ?? 'owner',
      trashed_at: item.trashed_at ?? null,
      hits: found.get(item.id) ?? [],
    }))
    .filter((item) => (item.trashed_at !== null) === trash)
    .filter((item) => !q || item.title.toLowerCase().includes(q) || found.has(item.id))
    .sort((a, b) => (b.trashed_at ?? b.updated_at).localeCompare(a.trashed_at ?? a.updated_at));
  return { items, shelf: { state: shelf.state, paper: shelf.paper } };
}

/**
 * Служебная тетрадь: прописи и библиотека рисунков. Их заводит само приложение, по одной на аккаунт,
 * поэтому ID у них считается из имени (UUID версии 3), а у рисунков человека он случайный.
 */
const isService = (item: InkItem) => item.id[14] === '3';

/** Среди рисунков служебным тетрадям не место: они отвлекают. В корзине видно всё. */
export const withoutService = (list: InkListing, trash: boolean): InkListing =>
  trash
    ? list
    : {
        ...list,
        items: list.items.filter((item) => !isService(item)),
        service: list.items.filter(isService),
      };

/** Папки списка по алфавиту. */
export const inkFolders = (items: InkItem[]): string[] =>
  [...new Set(items.map((item) => item.folder).filter(Boolean))].sort((a, b) =>
    a.localeCompare(b, 'ru'),
  );

async function listInk(q: string, trash: boolean): Promise<InkListing> {
  const query = { ...(q ? { q } : {}), ...(trash ? { trash } : {}) };
  const server = () => must(api.GET('/api/v1/ink', { params: { query } }));
  const shelf = androidApp()?.inkList?.();
  if (shelf === undefined) return { items: (await server()).items.map(fromServer) };
  const found = new Map<string, InkHit[]>();
  if (q.length >= 2) {
    // Без сети остаётся поиск по названию.
    const all = await server().catch(() => ({ items: [] }));
    for (const item of all.items) found.set(item.id, item.hits);
  }
  return shelfListing(JSON.parse(shelf) as InkShelf, q, found, trash);
}

/** Пока вкладка открыта, картинка на экране не старше этого. */
const FRESH = 5_000;

/** Ключ — с id аккаунта: чужие рисунки не показать после смены входа в той же вкладке. */
function useKey() {
  const me = useMe();
  return { key: ['ink', me.data?.id ?? 'guest'] as const, ready: me.isSuccess };
}

export function useInkList(query: string, trash = false) {
  const { key, ready } = useKey();
  const q = query.trim();
  return useQuery({
    queryKey: [...key, 'list', q, trash],
    enabled: ready,
    queryFn: async () => withoutService(await listInk(q, trash), trash),
    placeholderData: (previous) => previous,
    refetchInterval: FRESH,
    retry: false,
  });
}

export function useInkNotebook(id: string) {
  const { key, ready } = useKey();
  return useQuery({
    queryKey: [...key, 'notebook', id],
    enabled: ready,
    queryFn: () => must(api.GET('/api/v1/ink/{id}', { params: { path: { id } } })),
    refetchInterval: FRESH,
    retry: false,
  });
}

export type InkAction =
  | { id: string; do: 'rename'; title: string }
  | { id: string; do: 'move'; folder: string }
  /** `leave` — убрать у себя тетрадь, которую открыл другой человек. */
  | { id: string; do: 'trash' | 'restore' | 'purge' | 'leave' };

/** К чему относится тетрадь. */
export interface InkBond {
  subject: string;
  /** Дело, домашка или проект. */
  target_id: string | null;
}

export function useInkPlace(id: string) {
  const qc = useQueryClient();
  const { key } = useKey();
  return useMutation({
    mutationFn: (bond: Partial<InkBond>) =>
      must(api.PATCH('/api/v1/ink/{id}', { params: { path: { id } }, body: bond })),
    onSuccess: () => qc.invalidateQueries({ queryKey: key }),
  });
}

/** Все тетради, как их знает сервер: у планшета своего списка привязок нет. */
function useServerInk(enabled = true) {
  const { key, ready } = useKey();
  return useQuery({
    queryKey: [...key, 'server'],
    enabled: ready && enabled,
    queryFn: async () => (await must(api.GET('/api/v1/ink', { params: { query: {} } }))).items,
    staleTime: 30_000,
    retry: false,
  });
}

/** Тетради, привязанные к делу или проекту. */
export function useInkOf(target: string): InkItem[] {
  const all = useServerInk();
  return (all.data ?? []).filter((item) => item.target_id === target).map(fromServer);
}

/** Предметы, которые уже назывались. */
export function useInkSubjects(enabled: boolean): string[] {
  const all = useServerInk(enabled);
  return [...new Set((all.data ?? []).map((item) => item.subject).filter(Boolean))].sort();
}

/** Свои рисунки папки — все. В списке их не больше пятисот, а папку правят целиком. */
export async function inkInFolder(folder: string, shown: InkItem[]): Promise<string[]> {
  // В приложении список — с самого планшета: он уже полный и есть без сети.
  const items = androidApp()?.inkList
    ? shown
    : (await must(api.GET('/api/v1/ink', { params: { query: { folder } } }))).items;
  return items.filter((item) => item.access === 'owner').map((item) => item.id);
}

/** Корзина есть на сайте и в приложении с версии 0.3; раньше приложение удаляло сразу. */
export const inkBin = () => androidApp()?.inkList === undefined || !!androidApp()?.restoreInk;

/**
 * Название, папка и корзина. В приложении — сразу на планшете, оно само расскажет серверу
 * (и без сети тоже), на сайте — на сервере.
 */
export function useInkAction() {
  const qc = useQueryClient();
  const { key } = useKey();
  const me = useMe();
  return useMutation({
    mutationFn: async (action: InkAction) => {
      const { id } = action;
      const app = androidApp();
      if (app?.inkList) {
        if (action.do === 'rename') app.renameInk?.(id, action.title);
        else if (action.do === 'move') app.moveInk?.(id, action.folder);
        else if (action.do === 'restore') app.restoreInk?.(id);
        else app.deleteInk?.(id);
        return;
      }
      if (action.do === 'purge') {
        const { error } = await api.DELETE('/api/v1/ink/{id}', { params: { path: { id } } });
        if (error) throw new Error(error.message);
        return;
      }
      if (action.do === 'leave') {
        const path = { id, account: me.data?.id ?? '' };
        await must(api.DELETE('/api/v1/ink/{id}/members/{account}', { params: { path } }));
        return;
      }
      const body =
        action.do === 'rename'
          ? { title: action.title }
          : action.do === 'move'
            ? { folder: action.folder }
            : { trashed: action.do === 'trash' };
      await must(api.PATCH('/api/v1/ink/{id}', { params: { path: { id } }, body }));
    },
    onSuccess: () => qc.invalidateQueries({ queryKey: key }),
  });
}

/** Адрес картинки страницы: номер версии в нём меняет картинку сразу после правки. */
export const pagePicture = (id: string, page: string, revision: number) =>
  `/api/v1/ink/${id}/pages/${page}/preview?v=${revision}`;
export const coverPicture = (id: string, version: string | number) =>
  `/api/v1/ink/${id}/cover?v=${version}`;

/** «сегодня, 14:05» или «23 дек.» */
export function changedAt(iso: string, now = new Date()): string {
  const at = new Date(iso);
  return at.toDateString() === now.toDateString()
    ? `сегодня, ${at.toLocaleTimeString('ru', { hour: '2-digit', minute: '2-digit' })}`
    : at.toLocaleDateString('ru', { day: 'numeric', month: 'short' });
}
