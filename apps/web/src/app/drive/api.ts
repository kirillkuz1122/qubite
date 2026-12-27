/** «Диск» (DRIVE-001): запросы к серверу. Что значит каждое поле — docs/engineering/DRIVE.md. */
import type { components } from '@qubite/api-client';
import { useInfiniteQuery, useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { api } from '../../api';
import { Fail, must, useMe } from '../../auth/client';

type Schemas = components['schemas'];
export type DriveItem = Schemas['DriveItem'];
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

/** Пока превью готовится, список перечитывается: картинка появится сама. */
const PREVIEW_WAIT = 4_000;

export function useDriveList({ view, parent, q = '', sort }: DriveQuery) {
  const { key, ready } = useKey();
  const text = q.trim();
  return useInfiniteQuery({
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
    refetchInterval: (query) =>
      query.state.data?.pages.some((page) => page.items.some((item) => item.preview === 'wait'))
        ? PREVIEW_WAIT
        : false,
    retry: false,
  });
}

/** Файл или папка по адресу `/drive/{id}` и путь к ним. */
export function useDriveItem(id: string | null) {
  const { key, ready } = useKey();
  return useQuery({
    queryKey: [...key, 'item', id],
    enabled: ready && id !== null,
    queryFn: () => must(api.GET('/api/v1/drive/items/{id}', { params: { path: { id: id! } } })),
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
      retry: (count, error) => !(error instanceof Fail && error.status > 0) && count < 2,
    }),
    unlock: useMutation({
      mutationFn: (password: string) => open(0, password),
      onSuccess: () => qc.invalidateQueries({ queryKey: key }),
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

/** Картинка меняется только вместе с файлом: версия в адресе — чтобы браузер хранил её вечно. */
const version = (item: DriveItem) => `v=${item.size}`;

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
