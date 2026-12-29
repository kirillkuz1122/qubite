import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { beforeEach, describe, expect, it, vi } from 'vitest';

/* `public/sw.js` в приложении (APP-004, APP-006): страница — из своей копии и сразу, новая версия
   качается рядом. Сам файл исполняем как есть, браузер вокруг него — подделка. */
const CODE = readFileSync(resolve(import.meta.dirname, '../public/sw.js'), 'utf8');
const SITE = 'https://qubite.test';

type Handler = (event: Record<string, unknown>) => void;
let store: Map<string, string>;
/** Что сейчас выложено на сервере; `null` — сети нет, `undefined` — сеть молчит. */
let served: Record<string, string> | null | undefined;
let handlers: Record<string, Handler>;
const told = vi.fn();
const asked = vi.fn();

const path = (what: string | { url: string }) =>
  new URL(typeof what === 'string' ? what : what.url, SITE).pathname;
const build = (n: number) => ({
  '/': `страница ${n}`,
  '/theme-init.js': 'тема',
  '/precache.json': JSON.stringify([`/assets/app-${n}.js`, '/assets/font.woff2']),
  [`/assets/app-${n}.js`]: `код ${n}`,
  '/assets/font.woff2': 'шрифт',
});

beforeEach(() => {
  store = new Map();
  handlers = {};
  told.mockClear();
  asked.mockClear();
  const net = async (what: string | { url: string }) => {
    asked(path(what));
    if (served === undefined) return new Promise<Response>(() => {});
    // Любой раздел сайта сервер отдаёт одной и той же страницей.
    const body = served?.[path(what)] ?? (path(what).includes('.') ? undefined : served?.['/']);
    if (served === null) throw new TypeError('нет сети');
    return new Response(body ?? '', { status: body === undefined ? 404 : 200 });
  };
  const cache = {
    keys: async () => [...store.keys()].map((one) => ({ url: SITE + one })),
    match: async (what: string | { url: string }) => {
      const body = store.get(path(what));
      return body === undefined ? undefined : new Response(body);
    },
    add: async (what: string) => {
      const reply = await net(what);
      if (!reply.ok) throw new Error('нет файла');
      store.set(path(what), await reply.text());
    },
    put: async (what: string, reply: Response) => void store.set(path(what), await reply.text()),
    delete: async (what: string) => store.delete(path(what)),
  };
  const self = {
    location: { href: `${SITE}/sw.js?offline`, origin: SITE },
    addEventListener: (name: string, run: Handler) => (handlers[name] = run),
    skipWaiting: () => {},
    clients: { claim: async () => {}, matchAll: async () => [{ postMessage: told }] },
    registration: {},
  };
  const caches = { open: async () => cache, match: cache.match };
  new Function('self', 'caches', 'fetch', CODE)(self, caches, net);
});

/** Открыть страницу: ответ — сразу, `rest` — когда закончится то, что в фоне. */
function visit() {
  let answer: Promise<Response> = Promise.resolve(Response.error());
  const background: Promise<unknown>[] = [];
  handlers.fetch!({
    request: { url: `${SITE}/today`, method: 'GET', mode: 'navigate' },
    respondWith: (reply: Promise<Response>) => (answer = reply),
    waitUntil: (work: Promise<unknown>) => background.push(work),
  });
  return { text: answer.then((reply) => reply.text()), rest: () => Promise.all(background) };
}
async function install() {
  const work: Promise<unknown>[] = [];
  handlers.install!({ waitUntil: (one: Promise<unknown>) => work.push(one) });
  await Promise.all(work);
}

describe('копия сайта в приложении', () => {
  it('есть копия — открывается сразу, даже когда сеть молчит', async () => {
    served = build(1);
    await install();
    served = undefined;
    await expect(visit().text).resolves.toBe('страница 1');
  });

  it('вышла новая: сейчас — прежняя, новая качается целиком, и о ней говорят', async () => {
    served = build(1);
    await install();
    served = build(2);
    const first = visit();
    await expect(first.text).resolves.toBe('страница 1');
    await first.rest();
    expect(told).toHaveBeenCalledExactlyOnceWith({ type: 'qubite:fresh' });
    // Открытая прежняя страница ещё может попросить свой кусок.
    expect(store.has('/assets/app-1.js')).toBe(true);
    await expect(visit().text).resolves.toBe('страница 2');
    // Ещё через версию прежние файлы не нужны.
    served = build(3);
    await visit().rest();
    expect(store.has('/assets/app-1.js')).toBe(false);
    expect(store.has('/assets/app-2.js')).toBe(true);
  });

  it('версия та же — ничего не качает и не беспокоит', async () => {
    served = build(1);
    await install();
    asked.mockClear();
    await visit().rest();
    expect(asked.mock.calls.flat()).toEqual(['/']);
    expect(told).not.toHaveBeenCalled();
  });

  it('новая не докачалась — остаётся прежняя целиком', async () => {
    served = build(1);
    await install();
    const broken: Record<string, string> = build(2);
    delete broken['/assets/app-2.js'];
    served = broken;
    await visit().rest();
    expect(told).not.toHaveBeenCalled();
    served = null;
    await expect(visit().text).resolves.toBe('страница 1');
  });

  it('копии ещё нет — страница из сети', async () => {
    served = build(1);
    const first = visit();
    await expect(first.text).resolves.toBe('страница 1');
    await first.rest();
    expect(told).not.toHaveBeenCalled();
    expect(store.get('/')).toBe('страница 1');
  });
});
