/** «Фото» (Этап 4, D-1253): запросы к серверу для ленты снимков и пользовательских альбомов. */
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
import { must, useMe } from '../../auth/client';
import type { DriveItem } from '../drive/api';

type Schemas = components['schemas'];
export type PhotoFilter = Schemas['PhotoFilter'];
export type PhotoTimeline = Schemas['PhotoTimeline'];
export type PhotoAlbum = Schemas['PhotoAlbum'];
export type PhotoAlbums = Schemas['PhotoAlbums'];

const PREVIEW_WAIT = 4_000;
const LIGHT_WAIT = 10_000;
const LIGHT_WAIT_MAX = 60_000;

/** Общий префикс `['drive', account, ...]` гарантирует обновление «Фото» после любых правок Диска. */
function useKey() {
  const me = useMe();
  const account = me.data?.id ?? 'guest';
  return {
    driveKey: ['drive', account] as const,
    photosKey: ['drive', account, 'photos'] as const,
    ready: me.isSuccess && !!me.data,
  };
}

export function usePhotosRefresh() {
  const qc = useQueryClient();
  const { driveKey } = useKey();
  return () => qc.invalidateQueries({ queryKey: driveKey });
}

async function refreshWaiting(qc: QueryClient, key: readonly unknown[], ids: string[]) {
  const found = await Promise.all(
    ids.map(async (id) => {
      try {
        const one = await must(api.GET('/api/v1/drive/items/{id}', { params: { path: { id } } }));
        return one.item;
      } catch {
        return undefined;
      }
    }),
  );
  const fresh = new Map(
    found.filter((item): item is DriveItem => item !== undefined).map((item) => [item.id, item]),
  );
  if (fresh.size === 0) return;
  // EXIF может перенести снимок на другую страницу. Обновляем и порядок, и смещения.
  const timeline = qc.getQueryData<InfiniteData<PhotoTimeline>>(key);
  if (
    timeline?.pages.some((page) =>
      page.items.some((item) => {
        const next = fresh.get(item.id);
        return next && (item.taken_at ?? item.modified_at) !== (next.taken_at ?? next.modified_at);
      }),
    )
  ) {
    await qc.invalidateQueries({ queryKey: key, exact: true });
    return;
  }
  qc.setQueryData<InfiniteData<PhotoTimeline>>([...key], (old) => {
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

export function usePhotoTimeline({
  filter,
  album,
  enabled = true,
}: {
  filter: PhotoFilter;
  album?: string;
  enabled?: boolean;
}) {
  const { photosKey, ready } = useKey();
  const qc = useQueryClient();
  const account = photosKey[1];
  const query = useInfiniteQuery({
    queryKey: [...photosKey, 'timeline', filter, album ?? ''],
    enabled: ready && enabled,
    initialPageParam: 0,
    queryFn: ({ pageParam }) =>
      must(
        api.GET('/api/v1/photos/timeline', {
          params: {
            query: {
              filter,
              skip: pageParam,
              ...(album ? { album } : {}),
            },
          },
        }),
      ),
    getNextPageParam: (last) => last.next ?? undefined,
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
    if (!ready || !enabled || !previewKey) return;
    const ids = previewKey.split(',');
    const listKey = ['drive', account, 'photos', 'timeline', filter, album ?? ''];
    const timer = window.setInterval(() => void refreshWaiting(qc, listKey, ids), PREVIEW_WAIT);
    return () => window.clearInterval(timer);
  }, [ready, enabled, previewKey, qc, account, filter, album]);

  useEffect(() => {
    if (!ready || !enabled || !lightKey) return;
    const ids = lightKey.split(',');
    const listKey = ['drive', account, 'photos', 'timeline', filter, album ?? ''];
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
  }, [ready, enabled, lightKey, qc, account, filter, album]);

  return query;
}

export function usePhotoAlbums() {
  const { photosKey, ready } = useKey();
  return useQuery({
    queryKey: [...photosKey, 'albums'],
    enabled: ready,
    queryFn: () => must(api.GET('/api/v1/photos/albums')),
    retry: false,
  });
}

export function usePhotoAlbumActions() {
  const onSettled = usePhotosRefresh();
  return {
    create: useMutation({
      mutationFn: (body: Schemas['PhotoAlbumNew']) =>
        must(api.POST('/api/v1/photos/albums', { body })),
      onSettled,
    }),
    patch: useMutation({
      mutationFn: ({ id, ...body }: { id: string; title?: string; cover_item_id?: string }) =>
        must(api.PATCH('/api/v1/photos/albums/{id}', { params: { path: { id } }, body })),
      onSettled,
    }),
    removeAlbum: useMutation({
      mutationFn: (id: string) =>
        must(api.DELETE('/api/v1/photos/albums/{id}', { params: { path: { id } } })),
      onSettled,
    }),
    addItems: useMutation({
      mutationFn: ({ id, ids }: { id: string; ids: string[] }) =>
        must(
          api.POST('/api/v1/photos/albums/{id}/items', { params: { path: { id } }, body: { ids } }),
        ),
      onSettled,
    }),
    removeItems: useMutation({
      mutationFn: ({ id, ids }: { id: string; ids: string[] }) =>
        must(
          api.POST('/api/v1/photos/albums/{id}/remove', {
            params: { path: { id } },
            body: { ids },
          }),
        ),
      onSettled,
    }),
  };
}
