/*
 * Service worker Qubite (PLAN-004): push-напоминания, а в приложении для Android ещё и сайт без
 * сети (APP-004, адрес `/sw.js?offline`). В браузере запросы сайта он не трогает.
 *
 * Сервер шлёт зашифрованное сообщение {id, title, body, url}; браузер расшифровывает его
 * сам и будит этот файл, даже если вкладки Qubite закрыты.
 */
const OFFLINE = new URL(self.location.href).searchParams.has('offline');

self.addEventListener('install', (event) => {
  self.skipWaiting();
  // Без сети сейчас — не беда: страница обновит копию при следующем открытии.
  if (OFFLINE) event.waitUntil(refill().catch(() => {}));
});
self.addEventListener('activate', (event) => event.waitUntil(self.clients.claim()));

/* ---------------------------------------------------------------- сайт без сети (APP-004, APP-006)
 * Страница — из своей копии, сразу: сеть бывает медленной, а сборка весит больше мегабайта, и после
 * каждой выкладки человек смотрел бы на пустой экран. Новая версия качается рядом, целиком, и
 * открывается в следующий раз — или как только приложение свернут (`fresh.ts`). Файлы сборки лежат
 * под именем с хешем и не меняются. Данные (`/api`) сюда не попадают: у дел, входящих и документов
 * своё хранилище на устройстве. */
const COPY = 'qubite-site';
/** Содержимое файла задаёт его имя, а не заголовки: `Vary` от сервера копию не прячет. */
const ANY = { ignoreSearch: true, ignoreVary: true };
const THEME = '/theme-init.js';
/** Из чего сложена копия. */
const LIST = '/precache.json';

const get = async (path) => {
  const reply = await fetch(path, { cache: 'no-store' });
  if (!reply.ok) throw new Error(`${path}: ${reply.status}`);
  return reply;
};

/** Забрать сборку целиком: сначала все файлы, потом страницу — половины не бывает. */
async function refill() {
  const list = await (await get(LIST)).json();
  const copy = await caches.open(COPY);
  const have = (await copy.keys()).map((request) => new URL(request.url).pathname);
  await Promise.all(list.filter((file) => !have.includes(file)).map((file) => copy.add(file)));
  const before = await copy.match(LIST, ANY);
  // Прошлая версия может быть открыта и ещё попросит свой кусок: её файлы живут до следующей.
  const keep = new Set([...list, ...(before ? await before.json() : [])]);
  await copy.put(THEME, await get(THEME));
  await copy.put('/', await get('/'));
  await copy.put(LIST, new Response(JSON.stringify(list)));
  await Promise.all(
    have
      .filter((file) => file.startsWith('/assets/') && !keep.has(file))
      .map((file) => copy.delete(file)),
  );
}

/** Выложили новую версию — забрать её и сказать открытым страницам; та же — ничего не делать. */
async function renew() {
  const old = await caches.match('/', ANY);
  if (old && (await old.text()) === (await (await get('/')).text())) return;
  await refill();
  if (!old) return;
  const pages = await self.clients.matchAll({ type: 'window', includeUncontrolled: true });
  for (const one of pages) one.postMessage({ type: 'qubite:fresh' });
}

async function page(event) {
  event.waitUntil(renew().catch(() => {}));
  return (await caches.match('/', ANY)) ?? fetch(event.request);
}

self.addEventListener('fetch', (event) => {
  const { request } = event;
  const url = new URL(request.url);
  if (!OFFLINE || request.method !== 'GET' || url.origin !== self.location.origin) return;
  if (request.mode === 'navigate') {
    if (!url.pathname.startsWith('/api/')) event.respondWith(page(event));
  } else if (url.pathname.startsWith('/assets/') || url.pathname === THEME) {
    event.respondWith(caches.match(request, ANY).then((copy) => copy ?? fetch(request)));
  }
});

self.addEventListener('push', (event) => {
  let data;
  try {
    data = event.data ? event.data.json() : {};
  } catch {
    data = { body: event.data ? event.data.text() : '' };
  }
  event.waitUntil(
    self.registration.showNotification(data.title || 'Qubite', {
      body: data.body || '',
      // одно сообщение — одно уведомление: повтор с тем же id заменяет прежнее
      tag: data.id || undefined,
      data: { id: data.id || null, url: data.url || '/today' },
    }),
  );
});

/* Нажал на уведомление: открыть Qubite (или вкладку, что уже открыта) — там оно станет прочитанным. */
self.addEventListener('notificationclick', (event) => {
  event.notification.close();
  const url = new URL(event.notification.data?.url || '/today', self.location.origin).href;
  event.waitUntil(
    (async () => {
      const tabs = await self.clients.matchAll({ type: 'window', includeUncontrolled: true });
      for (const tab of tabs) {
        if (new URL(tab.url).origin !== self.location.origin) continue;
        await tab.focus();
        tab.postMessage({ type: 'qubite:notice', id: event.notification.data?.id ?? null });
        return;
      }
      await self.clients.openWindow(url);
    })(),
  );
});

/* Прочитано в колокольчике или в Telegram — убрать системное уведомление и здесь. */
self.addEventListener('message', (event) => {
  const ids = event.data && event.data.type === 'qubite:close' ? event.data.ids : null;
  if (!Array.isArray(ids) || ids.length === 0) return;
  event.waitUntil(
    self.registration.getNotifications().then((list) => {
      for (const n of list) if (ids.includes(n.tag)) n.close();
    }),
  );
});
