/** «Рисование» вместе (INK-011): доступ по ссылке, комментарии к месту на листе и история листа. */
import type { components } from '@qubite/api-client';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useState } from 'react';
import { api } from '../api';
import { Fail, must, useMe } from '../auth/client';

export type InkPeople = components['schemas']['InkPeople'];
export type InkLinkNew = components['schemas']['InkLinkNew'];
export type InkComment = components['schemas']['InkComment'];
export type InkShared = components['schemas']['InkShared'];
export type InkVersion = components['schemas']['InkVersion'];

/** Адрес ссылки на сайте. */
export const linkAddress = (token: string) => `${location.origin}/r/${token}`;

/** Что можно по ссылке — словами. */
export const ACCESS: Record<string, string> = {
  view: 'смотреть',
  comment: 'смотреть и комментировать',
  edit: 'рисовать вместе',
  owner: 'всё',
};

const usePart = (id: string, part: string) => {
  const me = useMe();
  return ['ink', me.data?.id ?? 'guest', part, id] as const;
};

export function useInkPeople(id: string, enabled: boolean) {
  return useQuery({
    queryKey: usePart(id, 'people'),
    enabled,
    queryFn: () => must(api.GET('/api/v1/ink/{id}/people', { params: { path: { id } } })),
    retry: false,
  });
}

export function useInkLinks(id: string) {
  const qc = useQueryClient();
  const key = usePart(id, 'people');
  const refresh = () => qc.invalidateQueries({ queryKey: key });
  return {
    create: useMutation({
      mutationFn: (body: InkLinkNew) =>
        must(api.POST('/api/v1/ink/{id}/links', { params: { path: { id } }, body })),
      onSuccess: refresh,
    }),
    close: useMutation({
      mutationFn: (link: string) =>
        must(api.DELETE('/api/v1/ink/{id}/links/{link}', { params: { path: { id, link } } })),
      onSuccess: refresh,
    }),
    expel: useMutation({
      mutationFn: (account: string) =>
        must(
          api.DELETE('/api/v1/ink/{id}/members/{account}', { params: { path: { id, account } } }),
        ),
      onSuccess: refresh,
    }),
  };
}

// ---------------------------------------------------------------- комментарии

/** Новый комментарий: место в единицах листа или ответ на другой. */
export interface InkNote {
  page_id: string;
  parent_id: string | null;
  x: number;
  y: number;
  body: string;
}

export function useInkComments(id: string) {
  const qc = useQueryClient();
  const key = usePart(id, 'comments');
  const refresh = () => qc.invalidateQueries({ queryKey: key });
  const path = (comment: string) => ({ params: { path: { id, comment } } });
  return {
    list: useQuery({
      queryKey: key,
      queryFn: () => must(api.GET('/api/v1/ink/{id}/comments', { params: { path: { id } } })),
      refetchInterval: 10_000,
      retry: false,
    }),
    add: useMutation({
      mutationFn: (note: InkNote) =>
        must(
          api.POST('/api/v1/ink/{id}/comments', {
            params: { path: { id } },
            body: { id: crypto.randomUUID(), ...note },
          }),
        ),
      onSuccess: refresh,
    }),
    resolve: useMutation({
      mutationFn: ({ comment, resolved }: { comment: string; resolved: boolean }) =>
        must(
          api.PATCH('/api/v1/ink/{id}/comments/{comment}', {
            ...path(comment),
            body: { resolved },
          }),
        ),
      onSuccess: refresh,
    }),
    remove: useMutation({
      mutationFn: (comment: string) =>
        must(api.DELETE('/api/v1/ink/{id}/comments/{comment}', path(comment))),
      onSuccess: refresh,
    }),
  };
}

/** Ветка: первый комментарий на листе и ответы на него. */
export interface InkThread {
  head: InkComment;
  replies: InkComment[];
}

export function threads(items: InkComment[]): InkThread[] {
  return items
    .filter((one) => !one.parent_id)
    .map((head) => ({ head, replies: items.filter((one) => one.parent_id === head.id) }));
}

/** Разговор на листах: кто пишет и что ему можно. */
export interface InkTalk {
  items: InkComment[];
  /** Нет — только читать. */
  add?: (note: InkNote) => Promise<unknown>;
  resolve?: (comment: string, resolved: boolean) => void;
  remove?: (comment: InkComment) => void;
  /** Хозяин тетради убирает любой комментарий. */
  owner?: boolean;
}

/** Комментарии одной тетради: какой открыт и где ставят новый. */
export function useInkTalk(talk: InkTalk) {
  const [placing, setPlacing] = useState(false);
  const [spot, setSpot] = useState<Pick<InkNote, 'page_id' | 'x' | 'y'> | null>(null);
  const [open, setOpen] = useState<string | null>(null);
  return { talk, placing, setPlacing, spot, setSpot, open, setOpen };
}
export type InkTalkState = ReturnType<typeof useInkTalk>;

// ---------------------------------------------------------------- по ссылке

/** Пропуск после верного пароля живёт, пока открыта вкладка. */
const passKey = (token: string) => `qubite.ink.pass.${token}`;
const passOf = (token: string) => {
  try {
    return sessionStorage.getItem(passKey(token)) ?? undefined;
  } catch {
    return undefined;
  }
};

export function useSharedInk(token: string) {
  const qc = useQueryClient();
  const key = ['ink-link', token] as const;
  const open = async (password?: string) => {
    const pass = passOf(token);
    const shared = await must(
      api.POST('/api/ink-link/{token}', {
        params: { path: { token } },
        body: { ...(password ? { password } : {}), ...(!password && pass ? { pass } : {}) },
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
    view: useQuery({
      queryKey: key,
      queryFn: () => open(),
      retry: (count, error) => !(error instanceof Fail && error.status > 0) && count < 2,
      refetchInterval: (query) => (query.state.data ? 10_000 : false),
    }),
    unlock: useMutation({
      mutationFn: open,
      onSuccess: (shared) => qc.setQueryData(key, shared),
    }),
    comment: useMutation({
      mutationFn: ({ name, ...note }: InkNote & { name: string }) =>
        must(
          api.POST('/api/ink-link/{token}/comments', {
            params: { path: { token }, query: { pass: passOf(token) ?? null } },
            body: { id: crypto.randomUUID(), name, ...note },
          }),
        ),
      onSuccess: () => qc.invalidateQueries({ queryKey: key }),
    }),
    join: useMutation({
      // Пропуск есть у каждого, кто видит тетрадь: пароль после обновления страницы уже не спросить.
      mutationFn: () =>
        must(api.POST('/api/v1/ink/join', { body: { token, pass: passOf(token) ?? null } })),
    }),
  };
}

export const sharedPicture = (token: string, page: string, revision: number, pass: string) =>
  `/api/ink-link/${token}/pages/${page}/preview?v=${revision}${pass ? `&pass=${pass}` : ''}`;

// ---------------------------------------------------------------- история листа

export function useInkVersions(id: string, page: string | null) {
  return useQuery({
    queryKey: [...usePart(id, 'versions'), page],
    enabled: page !== null,
    queryFn: () =>
      must(
        api.GET('/api/v1/ink/{id}/pages/{page}/versions', {
          params: { path: { id, page: page! } },
        }),
      ),
    retry: false,
  });
}

export const versionPicture = (id: string, page: string, revision: number) =>
  `/api/v1/ink/${id}/pages/${page}/versions/${revision}/preview`;

const base64 = async (blob: Blob) => {
  const url = await new Promise<string>((done, fail) => {
    const reader = new FileReader();
    reader.onload = () => done(String(reader.result));
    reader.onerror = () => fail(new Error('Картинка не прочиталась'));
    reader.readAsDataURL(blob);
  });
  return url.split(',')[1] ?? '';
};

/** Вернуть лист к прошлому виду. Это обычная запись: нынешний вид тоже останется в истории. */
export function useRestoreVersion(id: string) {
  const qc = useQueryClient();
  const me = useMe();
  return useMutation({
    mutationFn: async ({ page, revision }: { page: string; revision: number }) => {
      const where = { params: { path: { id, page } } };
      const [now, old, picture] = await Promise.all([
        must(api.GET('/api/v1/ink/{id}/pages/{page}', where)),
        must(
          api.GET('/api/v1/ink/{id}/pages/{page}/versions/{revision}', {
            params: { path: { id, page, revision } },
          }),
        ),
        fetch(versionPicture(id, page, revision), { credentials: 'include' }),
      ]);
      return must(
        api.PUT('/api/v1/ink/{id}/pages/{page}', {
          ...where,
          body: {
            base_revision: now.revision,
            position: now.position,
            width: now.width,
            height: now.height,
            paper: now.paper,
            pdf_page: now.pdf_page ?? null,
            data: old.data,
            preview: picture.ok ? await base64(await picture.blob()) : null,
          },
        }),
      );
    },
    onSuccess: () => qc.invalidateQueries({ queryKey: ['ink', me.data?.id ?? 'guest'] }),
  });
}
