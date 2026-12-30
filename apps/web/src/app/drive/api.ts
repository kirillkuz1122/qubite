/** «Диск» (DRIVE-001): запросы к серверу. Что значит каждое поле — docs/engineering/DRIVE.md. */
import type { components } from '@qubite/api-client';
import {
  useInfiniteQuery,
  useMutation,
  useQuery,
  useQueryClient,
  type InfiniteData,
  type QueryClient,
} from '@tanstack/react-query';
import { useEffect } from 'react';
import { api } from '../../api';
import { Fail, must, useMe } from '../../auth/client';

type Schemas = components['schemas'];
export type DriveItem = Schemas['DriveItem'];
export type DriveList = Schemas['DriveList'];
export type DriveCrumb = Schemas['DriveCrumb'];
export type DriveLink = Schemas['DriveLink'];
export type DriveLinkNew = Schemas['DriveLinkNew'];
export type DriveShared = Schemas['DriveShared'];
export type DriveSort = Schemas['DriveSort'];
export type DriveUpload = Schemas['DriveUpload'];
export type DriveUploadNew = Schemas['DriveUploadNew'];
export type DriveUsage = Schemas['DriveUsage'];
export type DriveView = Schemas['DriveView'];

/** Что показать: папка (без `parent` — корень), общий список или поиск. */
export interface DriveQuery {
  view: DriveView;
  parent?: string;
  q?: string;
  sort: DriveSort;
}

/** Ключ — с id аккаунта: чужие файлы не показать после смены входа в той же вкладке. */
function useKey() {
  const me = useMe();
  return { key: ['drive', me.data?.id ?? 'guest'] as const, ready: me.isSuccess && !!me.data };
}

/** Перечитать всё про Диск: после загрузки, переезда, удаления. */
export function useDriveRefresh() {
  const qc = useQueryClient();
  const { key } = useKey();
  return () => qc.invalidateQueries({ queryKey: key });
}

/** Пока превью готовится, спрашиваем только его; лёгкая копия видео готовится минутами — реже. */
const PREVIEW_WAIT = 4_000;
const LIGHT_WAIT = 10_000;
const LIGHT_WAIT_MAX = 60_000;

/** Обновить в кэше списка только те строки, чьи превью или копии ждали. */
async function refreshWaiting(qc: QueryClient, key: readonly unknown[], ids: string[]) {
  const found = await Promise.all(
    ids.map(async (id) => {
      try {
        const one = await must(api.GET('/api/v1/drive/items/{id}', { params: { path: { id } } }));
        return one.item;
      } catch {
        // Файл могли убрать или сервер моргнул — при следующем шаге проверим снова.
        return undefined;
      }
    }),
  );
  const fresh = new Map(
    found.filter((item): item is DriveItem => item !== undefined).map((item) => [item.id, item]),
  );
  if (fresh.size === 0) return;
  qc.setQueryData<InfiniteData<DriveList>>([...key], (old) => {
    if (!old) return old;
    return {
      ...old,
      pages: old.pages.map((page) => ({
        ...page,
        items: page.items.map((item) => fresh.get(item.id) ?? item),
      })),
    };
  });
}

export function useDriveList({ view, parent, q = '', sort }: DriveQuery) {
  const { key, ready } = useKey();
  const qc = useQueryClient();
  const text = q.trim();
  const account = key[1];
  const query = useInfiniteQuery({
    queryKey: [...key, 'list', view, parent ?? '', text, sort],
    enabled: ready,
    initialPageParam: 0,
    queryFn: ({ pageParam }) =>
      must(
        api.GET('/api/v1/drive/items', {
          params: {
            query: {
              view,
              sort,
              skip: pageParam,
              ...(parent ? { parent } : {}),
              ...(text ? { q: text } : {}),
            },
          },
        }),
      ),
    getNextPageParam: (last) => last.next ?? undefined,
    placeholderData: (previous) => previous,
    retry: false,
  });
  const pages = query.data?.pages;
  const previewWait: string[] = [];
  const lightWait: string[] = [];
  for (const page of pages ?? []) {
    for (const item of page.items) {
      if (item.preview === 'wait') previewWait.push(item.id);
      else if (item.light === 'wait') lightWait.push(item.id);
    }
  }
  const previewKey = previewWait.join(',');
  const lightKey = lightWait.join(',');
  useEffect(() => {
    if (!ready || !previewKey) return;
    const ids = previewKey.split(',');
    const listKey = ['drive', account, 'list', view, parent ?? '', text, sort];
    const timer = window.setInterval(() => void refreshWaiting(qc, listKey, ids), PREVIEW_WAIT);
    return () => window.clearInterval(timer);
  }, [ready, previewKey, qc, account, view, parent, text, sort]);
  useEffect(() => {
    if (!ready || !lightKey) return;
    const ids = lightKey.split(',');
    const listKey = ['drive', account, 'list', view, parent ?? '', text, sort];
    let delay = LIGHT_WAIT;
    let timer = 0;
    let stopped = false;
    const tick = async () => {
      await refreshWaiting(qc, listKey, ids);
      if (stopped) return;
      delay = Math.min(delay * 2, LIGHT_WAIT_MAX);
      timer = window.setTimeout(() => void tick(), delay);
    };
    timer = window.setTimeout(() => void tick(), delay);
    return () => {
      stopped = true;
      window.clearTimeout(timer);
    };
  }, [ready, lightKey, qc, account, view, parent, text, sort]);
  return query;
}

/** Файл или папка по адресу `/drive/{id}` и путь к ним. */
export function useDriveItem(id: string | null) {
  const { key, ready } = useKey();
  return useQuery({
    queryKey: [...key, 'item', id],
    enabled: ready && id !== null,
    queryFn: () => must(api.GET('/api/v1/drive/items/{id}', { params: { path: { id: id! } } })),
    // Если файл вне первой страницы списка и ещё обрабатывается — опрашиваем его напрямую.
    refetchInterval: (query) => {
      const item = query.state.data?.item;
      if (!item) return false;
      if (item.preview === 'wait') return PREVIEW_WAIT;
      if (item.light === 'wait') {
        const step = Math.max(0, query.state.dataUpdateCount - 1);
        return Math.min(LIGHT_WAIT * 2 ** step, LIGHT_WAIT_MAX);
      }
      return false;
    },
    retry: false,
  });
}

export function useDriveUsage() {
  const { key, ready } = useKey();
  return useQuery({
    queryKey: [...key, 'usage'],
    enabled: ready,
    queryFn: () => must(api.GET('/api/v1/drive/usage')),
    refetchInterval: 60_000,
    retry: false,
  });
}

/** Всё, что меняет файлы. После каждого действия списки перечитываются сами. */
export function useDriveActions() {
  const onSettled = useDriveRefresh();
  return {
    createFolder: useMutation({
      mutationFn: (body: Schemas['DriveFolderNew']) =>
        must(api.POST('/api/v1/drive/folders', { body })),
      onSettled,
    }),
    change: useMutation({
      mutationFn: ({ id, ...body }: { id: string; name?: string; starred?: boolean }) =>
        must(api.PATCH('/api/v1/drive/items/{id}', { params: { path: { id } }, body })),
      onSettled,
    }),
    /** `parent: null` — в корень. */
    move: useMutation({
      mutationFn: ({ ids, parent }: { ids: string[]; parent: string | null }) =>
        must(api.POST('/api/v1/drive/move', { body: { ids, parent_id: parent } })),
      onSettled,
    }),
    trash: useMutation({
      mutationFn: (ids: string[]) => must(api.POST('/api/v1/drive/trash', { body: { ids } })),
      onSettled,
    }),
    restore: useMutation({
      mutationFn: (ids: string[]) => must(api.POST('/api/v1/drive/restore', { body: { ids } })),
      onSettled,
    }),
    /** Насовсем: только то, что уже в корзине. */
    remove: useMutation({
      mutationFn: (ids: string[]) => must(api.POST('/api/v1/drive/delete', { body: { ids } })),
      onSettled,
    }),
    emptyTrash: useMutation({
      mutationFn: () => must(api.DELETE('/api/v1/drive/trash')),
      onSettled,
    }),
  };
}

// ---------------------------------------------------------------- ссылки

/** Адрес ссылки на сайте. */
export const linkAddress = (token: string) => `${location.origin}/d/${token}`;

/** Действующие ссылки: на один файл или, без `item`, все. */
export function useDriveLinks(item: string | null, enabled = true) {
  const { key, ready } = useKey();
  return useQuery({
    queryKey: [...key, 'links', item ?? ''],
    enabled: ready && enabled,
    queryFn: () =>
      must(api.GET('/api/v1/drive/links', { params: { query: item ? { item } : {} } })),
    retry: false,
  });
}

export function useDriveLinkActions() {
  const onSettled = useDriveRefresh();
  return {
    create: useMutation({
      mutationFn: ({ item, ...body }: DriveLinkNew & { item: string }) =>
        must(api.POST('/api/v1/drive/items/{id}/links', { params: { path: { id: item } }, body })),
      onSettled,
    }),
    close: useMutation({
      mutationFn: (id: string) =>
        must(api.DELETE('/api/v1/drive/links/{id}', { params: { path: { id } } })),
      onSettled,
    }),
  };
}

/** Пропуск после верного пароля живёт, пока открыта вкладка. */
const passKey = (token: string) => `qubite.drive.pass.${token}`;
const passOf = (token: string) => {
  try {
    return sessionStorage.getItem(passKey(token)) ?? undefined;
  } catch {
    return undefined;
  }
};

/** То, что открыто по ссылке; `folder` — папка внутри открытой. */
export function useSharedDrive(token: string, folder?: string) {
  const qc = useQueryClient();
  const key = ['drive-link', token] as const;
  const open = async (skip: number, password?: string) => {
    const pass = passOf(token);
    const shared = await must(
      api.POST('/api/drive-link/{token}', {
        params: { path: { token } },
        body: {
          skip,
          ...(folder ? { folder } : {}),
          ...(password ? { password } : pass ? { pass } : {}),
        },
      }),
    );
    try {
      if (shared.pass) sessionStorage.setItem(passKey(token), shared.pass);
    } catch {
      // Хранилище закрыто — пароль спросят ещё раз.
    }
    return shared;
  };
  return {
    view: useInfiniteQuery({
      queryKey: [...key, folder ?? ''],
      initialPageParam: 0,
      queryFn: ({ pageParam }) => open(pageParam),
      getNextPageParam: (last) => last.next ?? undefined,
      // Возврат на вкладку и повторный заход в ту же папку не должны считаться новым открытием ссылки.
      refetchOnWindowFocus: false,
      refetchOnReconnect: false,
      staleTime: Infinity,
      retry: (count, error) => !(error instanceof Fail && error.status > 0) && count < 2,
    }),
    unlock: useMutation({
      mutationFn: (password: string) => open(0, password),
      // Ответ на верный пароль уже содержит первую страницу — кладём его в кэш, а не просим ещё раз.
      onSuccess: (shared) => {
        qc.setQueryData([...key, folder ?? ''], { pages: [shared], pageParams: [0] });
      },
    }),
  };
}

// ---------------------------------------------------------------- адреса файлов

/** Откуда экран берёт байты: свой Диск или чужая ссылка. Список и просмотр разницы не знают. */
export interface DriveSource {
  /** Сам файл; `download` — скачать под своим именем. */
  content(item: DriveItem, download?: boolean): string;
  /** Картинка; `null` — её нет (или ещё готовится: `item.preview`). */
  picture(item: DriveItem, large?: boolean): string | null;
  /** Лёгкая копия видео. */
  light(item: DriveItem): string;
  /** Выбранное одним ZIP. */
  archive(items: DriveItem[]): string;
}

/** Картинка меняется вместе с файлом: размер и дата в адресе обновляют кэш при замене того же id. */
const version = (item: DriveItem) => `v=${item.size}-${encodeURIComponent(item.modified_at)}`;

export const ownDrive: DriveSource = {
  content: (item, download) =>
    `/api/v1/drive/items/${item.id}/content${download ? '?download=true' : ''}`,
  picture: (item, large = false) =>
    item.preview === 'ready' && (!large || item.large)
      ? `/api/v1/drive/items/${item.id}/picture?${version(item)}${large ? '&large=true' : ''}`
      : null,
  light: (item) => `/api/v1/drive/items/${item.id}/light`,
  archive: (items) => `/api/v1/drive/archive?ids=${items.map((item) => item.id).join(',')}`,
};

/** `pass` — пропуск из ответа `useSharedDrive`; `folder` — открытая папка. */
export function sharedDrive(token: string, pass: string, folder?: string): DriveSource {
  const at = (item: DriveItem, part: string, query: string[]) => {
    const all = [...query, ...(pass ? [`pass=${pass}`] : [])].join('&');
    return `/api/drive-link/${token}/items/${item.id}/${part}${all ? `?${all}` : ''}`;
  };
  return {
    content: (item, download) => at(item, 'content', download ? ['download=true'] : []),
    picture: (item, large = false) =>
      item.preview === 'ready' && (!large || item.large)
        ? at(item, 'picture', [version(item), ...(large ? ['large=true'] : [])])
        : null,
    light: (item) => at(item, 'light', []),
    archive: () => {
      const query = [...(folder ? [`folder=${folder}`] : []), ...(pass ? [`pass=${pass}`] : [])];
      return `/api/drive-link/${token}/archive${query.length ? `?${query.join('&')}` : ''}`;
    },
  };
}
