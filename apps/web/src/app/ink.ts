/** «Рисование» (INK-005): тетради с планшета. Рисуют в приложении, сайт показывает и ищет. */
import type { components } from '@qubite/api-client';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { api } from '../api';
import { must, useMe } from '../auth/client';

export type InkItem = components['schemas']['InkItem'];
export type InkNotebook = components['schemas']['InkNotebook'];

/** Пока вкладка открыта, картинка на экране не старше этого. */
const FRESH = 5_000;

/** Ключ — с id аккаунта: чужие рисунки не показать после смены входа в той же вкладке. */
function useKey() {
  const me = useMe();
  return { key: ['ink', me.data?.id ?? 'guest'] as const, ready: me.isSuccess };
}

export function useInkList(query: string) {
  const { key, ready } = useKey();
  const q = query.trim();
  return useQuery({
    queryKey: [...key, 'list', q],
    enabled: ready,
    queryFn: () => must(api.GET('/api/v1/ink', { params: { query: q ? { q } : {} } })),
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

export function useRenameInk(id: string) {
  const qc = useQueryClient();
  const { key } = useKey();
  return useMutation({
    mutationFn: (title: string) =>
      must(api.PATCH('/api/v1/ink/{id}', { params: { path: { id } }, body: { title } })),
    onSuccess: () => qc.invalidateQueries({ queryKey: key }),
  });
}

export function useDeleteInk(id: string) {
  const qc = useQueryClient();
  const { key } = useKey();
  return useMutation({
    mutationFn: async () => {
      const { error } = await api.DELETE('/api/v1/ink/{id}', { params: { path: { id } } });
      if (error) throw new Error(error.message);
    },
    onSuccess: () => qc.invalidateQueries({ queryKey: [...key, 'list'] }),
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
