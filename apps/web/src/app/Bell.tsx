/**
 * Колокольчик (PLAN-004): всё, что Qubite написал тебе, — напоминания о делах, позже сообщения
 * агента. Пока вкладка видна, сервер не шлёт push и Telegram (одно сообщение — один канал),
 * а новое всплывает здесь же. Прочитал здесь — гаснет в Telegram и в системных уведомлениях.
 */
import type { components } from '@qubite/api-client';
import { Button, DotIcon, Presence, Sheet, useLook } from '@qubite/ui';
import { Link } from '@tanstack/react-router';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useEffect, useRef, useState, type RefObject } from 'react';
import { api } from '../api';
import { must, useMe } from '../auth/client';
import { plural } from './data';
import { byDay, noticeLine, noticeWhen } from './notice-view';
import { closeShown } from './push';

type NoticeItem = components['schemas']['NoticeItem'];
type NoticeList = components['schemas']['NoticeList'];

const NOTICES = ['notices'] as const;

/** Вкладка видна — сервер знает, что ты в Qubite (раз в минуту и при переключении). */
function usePresence(on: boolean) {
  useEffect(() => {
    if (!on) return;
    const tell = (visible: boolean) =>
      void api.POST('/api/v1/notifications/presence', { body: { visible } }).catch(() => null);
    const now = () => tell(document.visibilityState === 'visible');
    now();
    const t = setInterval(() => {
      if (document.visibilityState === 'visible') tell(true);
    }, 60_000);
    const hide = () => tell(false);
    document.addEventListener('visibilitychange', now);
    window.addEventListener('pagehide', hide);
    return () => {
      clearInterval(t);
      document.removeEventListener('visibilitychange', now);
      window.removeEventListener('pagehide', hide);
    };
  }, [on]);
}

/** Внизу шторки, под большим пальцем: тема и настройки в одно касание из любого раздела. */
function Quick({ onGo }: { onGo: () => void }) {
  const { theme, set } = useLook();
  const dark = theme === 'dark';
  return (
    <div className="bell-quick">
      <Button
        dot={false}
        onClick={(e) => set('theme', dark ? 'light' : 'dark', { x: e.clientX, y: e.clientY })}
      >
        <DotIcon name={dark ? 'today' : 'moon'} />
        {dark ? 'Светлая тема' : 'Тёмная тема'}
      </Button>
      <Link className="q-btn" to="/settings" onClick={onGo}>
        <DotIcon name="settings" />
        Настройки
      </Link>
    </div>
  );
}

/** Сколько точек у шторки: больше стольких новых — горят все. */
const DOTS = 5;
/** Первой горит средняя, дальше по обе стороны от неё. */
const LIT = [3, 1, 0, 2, 4];

/**
 * Где уведомления. На ПК (`side`) — колокольчик в левой панели рядом с владельцем: список выезжает
 * справа от неё и не закрывает ни шапку с помощником, ни Command (D-421, D-433); панель спрятана
 * (`head`) — колокольчик у заголовка. На телефоне (`shade`) кнопки нет (D-1234): страницу тянут вниз,
 * и список выходит шторкой; у верхнего края её точки, горят столько, сколько пришло нового.
 */
export function Bell({
  look,
  page,
  onShown,
}: {
  look: 'side' | 'head' | 'shade';
  /** Страница, с которой тянут шторку. */
  page?: RefObject<HTMLElement | null>;
  onShown?: (open: boolean) => void;
}) {
  const wide = look === 'side';
  const me = useMe();
  const on = !!me.data;
  const qc = useQueryClient();
  const [open, setOpen] = useState(false);
  const [toast, setToast] = useState<NoticeItem | null>(null);
  const seen = useRef<Set<string> | null>(null);
  const box = useRef<HTMLDivElement>(null);
  usePresence(on);
  useEffect(() => onShown?.(open), [open, onShown]);

  const list = useQuery({
    queryKey: NOTICES,
    queryFn: () => must(api.GET('/api/v1/notifications', { params: { query: { limit: 30 } } })),
    enabled: on,
    refetchInterval: () => (document.visibilityState === 'visible' ? 30_000 : false),
    refetchOnWindowFocus: true,
  });

  const read = useMutation({
    mutationFn: (id: string) =>
      must(api.POST('/api/v1/notifications/{id}/read', { params: { path: { id } } })),
    onMutate: (id) => {
      qc.setQueryData<NoticeList>(NOTICES, (old) =>
        old
          ? {
              unread: Math.max(
                0,
                old.unread - (old.items.some((n) => n.id === id && !n.read_at) ? 1 : 0),
              ),
              items: old.items.map((n) =>
                n.id === id && !n.read_at ? { ...n, read_at: new Date().toISOString() } : n,
              ),
            }
          : old,
      );
      void closeShown([id]);
    },
    onSettled: () => void qc.invalidateQueries({ queryKey: NOTICES }),
  });
  const readAll = useMutation({
    mutationFn: () => must(api.POST('/api/v1/notifications/read-all')),
    onSettled: () => void qc.invalidateQueries({ queryKey: NOTICES }),
  });
  // Кнопки ответа агенту («Да · 15 минут · Позже · Не сегодня», AGT-004).
  const answer = useMutation({
    mutationFn: ({ id, answer }: { id: string; answer: string }) =>
      must(
        api.POST('/api/v1/notifications/{id}/answer', {
          params: { path: { id } },
          body: { answer },
        }),
      ),
    onMutate: ({ id, answer }) => {
      qc.setQueryData<NoticeList>(NOTICES, (old) =>
        old
          ? {
              unread: Math.max(
                0,
                old.unread - (old.items.some((n) => n.id === id && !n.read_at) ? 1 : 0),
              ),
              items: old.items.map((n) =>
                n.id === id ? { ...n, answer, read_at: n.read_at ?? new Date().toISOString() } : n,
              ),
            }
          : old,
      );
      void closeShown([id]);
    },
    onSettled: () => void qc.invalidateQueries({ queryKey: NOTICES }),
  });
  const markRead = read.mutate;

  // Открыли из push (`?notice=…` или сообщение service worker) — прочитано.
  useEffect(() => {
    if (!on) return;
    const url = new URL(location.href);
    const id = url.searchParams.get('notice');
    if (id) {
      markRead(id);
      url.searchParams.delete('notice');
      history.replaceState(history.state, '', url.pathname + url.search + url.hash);
    }
    const sw = navigator.serviceWorker;
    if (!sw) return;
    const onMessage = (e: MessageEvent) => {
      const d = e.data as { type?: string; id?: string | null } | null;
      if (d?.type === 'qubite:notice' && d.id) markRead(d.id);
    };
    sw.addEventListener('message', onMessage);
    return () => sw.removeEventListener('message', onMessage);
  }, [on, markRead]);

  // Новое, пока ты здесь, — всплывает; прочитанное в другом канале — убрать из системных.
  const items = list.data?.items;
  useEffect(() => {
    if (!items) return;
    void closeShown(items.filter((n) => n.read_at).map((n) => n.id));
    if (seen.current === null) {
      seen.current = new Set(items.map((n) => n.id));
      return;
    }
    const fresh = items.find((n) => !seen.current!.has(n.id) && !n.read_at);
    for (const n of items) seen.current.add(n.id);
    if (fresh && document.visibilityState === 'visible') setToast(fresh);
  }, [items]);
  useEffect(() => {
    if (!toast) return;
    const t = setTimeout(() => setToast(null), 7000);
    return () => clearTimeout(t);
  }, [toast]);

  // На ПК панель закрывается при клике мимо или Escape.
  useEffect(() => {
    if (!open || !wide) return;
    const away = (e: PointerEvent) => {
      if (!box.current?.contains(e.target as Node)) setOpen(false);
    };
    const esc = (e: KeyboardEvent) => e.key === 'Escape' && setOpen(false);
    document.addEventListener('pointerdown', away);
    document.addEventListener('keydown', esc);
    return () => {
      document.removeEventListener('pointerdown', away);
      document.removeEventListener('keydown', esc);
    };
  }, [open, wide]);

  if (!on) return null;
  const unread = list.data?.unread ?? 0;
  const body = (
    <>
      {list.data && list.data.items.length === 0 && (
        <p className="bell-empty">
          Пока тихо. Напоминания о делах со временем появятся здесь — за 15 минут, а «сходить
          куда-то» — за час.
        </p>
      )}
      {byDay(list.data?.items ?? []).map(({ day, items }) => (
        <section key={day} aria-label={day}>
          <h3 className="bell-day">{day}</h3>
          <ul>
            {items.map((n) => (
              <li key={n.id} className={n.read_at ? 'read' : undefined}>
                <button type="button" onClick={() => !n.read_at && markRead(n.id)}>
                  <span className="bell-dot" aria-hidden="true" />
                  <span className="bell-t">
                    <b>{n.title}</b>
                    <small>{noticeLine(n)}</small>
                  </span>
                  <time dateTime={n.created_at}>{noticeWhen(n.created_at)}</time>
                </button>
                {n.options.length > 0 && (
                  <div className="bell-options" role="group" aria-label="Ответить">
                    {n.options.map((o) => (
                      <button
                        key={o.id}
                        type="button"
                        className={n.answer === o.id ? 'on' : undefined}
                        disabled={!!n.answer}
                        aria-pressed={n.answer === o.id}
                        onClick={() => answer.mutate({ id: n.id, answer: o.id })}
                      >
                        {o.text}
                      </button>
                    ))}
                  </div>
                )}
              </li>
            ))}
          </ul>
        </section>
      ))}
    </>
  );
  const all = unread > 0 && (
    <button type="button" className="bell-all" onClick={() => readAll.mutate()}>
      Прочитать всё
    </button>
  );
  const label = unread
    ? `Уведомления: ${unread} ${plural(unread, 'новое', 'новых', 'новых')}`
    : 'Уведомления';
  return (
    <div className={`bell bell-${look}`} ref={box}>
      <button
        type="button"
        className={look === 'shade' ? 'bell-grip' : open ? 'bell-btn on' : 'bell-btn'}
        aria-label={label}
        aria-expanded={open}
        onClick={() => setOpen((o) => !o)}
      >
        {look === 'shade' ? (
          Array.from({ length: DOTS }, (_, i) => (
            <i key={i} data-lit={LIT[i]! < unread || undefined} />
          ))
        ) : (
          <>
            <DotIcon name="bell" size={wide ? 20 : 18} />
            {unread > 0 && <b className="bell-n">{unread > 99 ? '99+' : unread}</b>}
          </>
        )}
      </button>
      <Presence className="bell-toast panel" show={!!toast && !open}>
        {toast && (
          <button
            type="button"
            role="status"
            onClick={() => {
              // Есть кнопки ответа — открыть список, чтобы ответить.
              if (toast.options.length > 0 && !toast.answer) setOpen(true);
              else markRead(toast.id);
              setToast(null);
            }}
          >
            <b>{toast.title}</b>
            <small>{noticeLine(toast)}</small>
          </button>
        )}
      </Presence>
      {wide ? (
        <Presence className="bell-panel panel" show={open}>
          <div role="dialog" aria-label="Уведомления">
            <div className="bell-head">
              <b>Уведомления</b>
              {all}
            </div>
            {body}
          </div>
        </Presence>
      ) : (
        <Sheet
          open={open}
          onClose={() => setOpen(false)}
          title="Уведомления"
          className="bell-mobile-panel"
          mobileFrom="top"
          pull={page && { from: page, onOpen: () => setOpen(true) }}
          action={all}
          footer={look === 'shade' && <Quick onGo={() => setOpen(false)} />}
        >
          {body}
        </Sheet>
      )}
    </div>
  );
}
