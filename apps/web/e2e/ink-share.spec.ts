import { expect, test, type Page } from '@playwright/test';
import type { components } from '@qubite/api-client';
import { mkdir, readFile } from 'node:fs/promises';
import { join, resolve } from 'node:path';
import { mockDocs } from './docs-mock';

type Comment = components['schemas']['InkComment'];
type Link = components['schemas']['InkLinkView'];

const ID = '00000000-0000-4000-8000-000000000001';
const SHEETS = [1, 2].map((n) => `00000000-0000-4000-9000-00000000000${n}`);
const SHEET = `<body style="margin:0"><svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1000 1414" width="600">
  <defs><pattern id="g" width="40" height="40" patternUnits="userSpaceOnUse"><path d="M40 0H0V40" fill="none" stroke="#dcdcdc"/></pattern></defs>
  <rect width="1000" height="1414" fill="#fff"/><rect width="1000" height="1414" fill="url(#g)"/>
  <g fill="none" stroke="#111" stroke-width="6" stroke-linecap="round">
  <path d="M120 200q60-90 90 0t90 0 90 0"/><path d="M140 420h320M140 420l40-30M140 420l40 30"/><circle cx="560" cy="420" r="80"/></g></svg>`;

/** Лист «от руки» настоящим PNG: PDF и история собираются из растровых картинок, а не из SVG. */
async function draw(page: Page) {
  await page.setContent(SHEET);
  return page.locator('svg').screenshot();
}

const pages = SHEETS.map((id, i) => ({
  id,
  position: i,
  width: 1000,
  height: 1414,
  paper: 'grid',
  pdf_page: null,
  revision: 3,
  has_preview: true,
}));

/** Тетрадь с листами, комментариями, ссылками и историей; всё живёт в памяти теста. */
async function mock(page: Page) {
  const state = {
    /** С чем просили открыть тетрадь у себя. */
    joined: null as Record<string, unknown> | null,
    access: 'owner',
    subject: '',
    target_id: null as string | null,
    comments: [
      {
        id: 'c1',
        page_id: SHEETS[0]!,
        parent_id: null,
        x: 500,
        y: 300,
        author: 'Учитель',
        mine: false,
        body: 'Здесь потерян минус',
        created_at: '2026-12-26T10:00:00Z',
        resolved_at: null,
      },
    ] as Comment[],
    links: [] as Link[],
    asked: [] as unknown[],
    written: [] as Record<string, unknown>[],
    left: '',
  };
  const picture = await draw(page);
  const book = () => ({
    id: ID,
    title: 'Физика',
    kind: 'pages',
    revision: 3,
    updated_at: '2026-12-26T10:00:00Z',
    pdf: false,
    pages,
    trash: [],
    files: [],
    folder: '',
    subject: state.subject,
    target_id: state.target_id,
    trashed_at: null,
    access: state.access,
  });
  const note = (body: Record<string, unknown>, author: string, mine: boolean) => {
    const comment = {
      parent_id: null,
      resolved_at: null,
      ...body,
      author,
      mine,
      created_at: '2026-12-26T11:00:00Z',
    } as unknown as Comment;
    state.comments.push(comment);
  };
  await page.route('**/api/v1/ink**', async (route) => {
    const request = route.request();
    const path = new URL(request.url()).pathname.replace('/api/v1/ink', '');
    const method = request.method();
    const body = () => request.postDataJSON() as Record<string, unknown>;
    const json = (data: unknown) => route.fulfill({ json: data });
    if (path === '')
      return json({
        items: state.left ? [] : [{ ...book(), pages: 2, cover: null, members: 0, hits: [] }],
      });
    if (path.startsWith(`/${ID}/members/`)) {
      state.left = path;
      return route.fulfill({ status: 204 });
    }
    if (path === '/join') {
      state.joined = body();
      return json({ id: ID, access: 'edit' });
    }
    if (path === `/${ID}`) {
      if (method === 'PATCH') Object.assign(state, body());
      return json(book());
    }
    if (path.endsWith('/preview'))
      return route.fulfill({ contentType: 'image/png', body: picture });
    if (path === `/${ID}/people`) return json({ links: state.links, members: [] });
    if (path === `/${ID}/links`) {
      state.asked.push(body());
      state.links.push({
        id: 'l1',
        access: String(body().access),
        has_password: !!body().password,
        expires_at: '2027-01-02T10:00:00Z',
        created_at: '2026-12-26T10:00:00Z',
        opened: 0,
      });
      return json({ id: 'l1', token: 'ключ-ссылки' });
    }
    if (path.startsWith(`/${ID}/links/`)) {
      state.links = [];
      return route.fulfill({ status: 204 });
    }
    if (path === `/${ID}/comments`) {
      if (method !== 'POST') return json({ items: state.comments });
      note(body(), 'Кирилл', true);
      return route.fulfill({ status: 204 });
    }
    if (path.startsWith(`/${ID}/comments/`)) {
      const id = path.split('/').pop();
      if (method === 'DELETE') state.comments = state.comments.filter((one) => one.id !== id);
      else
        state.comments.find((one) => one.id === id)!.resolved_at = body().resolved
          ? '2026-12-26T12:00:00Z'
          : null;
      return route.fulfill({ status: 204 });
    }
    if (path.endsWith('/versions'))
      return json({
        items: [{ revision: 2, saved_at: '2026-12-25T10:00:00Z', has_preview: true }],
      });
    if (path.endsWith('/versions/2')) return json({ revision: 2, data: 'UUlOSw==' });
    if (method === 'PUT') {
      state.written.push(body());
      return json({ revision: 4 });
    }
    return json({ ...pages[0], data: 'AAAA' });
  });
  await page.route('**/api/ink-link/**', async (route) => {
    const path = new URL(route.request().url()).pathname;
    if (path.endsWith('/preview'))
      return route.fulfill({ contentType: 'image/png', body: picture });
    const body = (route.request().postDataJSON() ?? {}) as Record<string, unknown>;
    if (path.endsWith('/comments')) {
      const { name, ...rest } = body;
      note(rest, `${String(name)} (по ссылке)`, false);
      return route.fulfill({ status: 204 });
    }
    if (body.password !== 'секрет' && body.pass !== 'пропуск')
      return route.fulfill({
        status: 403,
        json: {
          error: 'password_needed',
          message: body.password ? 'Пароль не подошёл' : 'Нужен пароль',
        },
      });
    return route.fulfill({
      json: {
        title: 'Физика',
        kind: 'pages',
        access: 'comment',
        pages,
        comments: state.comments,
        pass: 'пропуск',
      },
    });
  });
  return state;
}

const fits = (page: Page) =>
  expect
    .poll(() => page.evaluate(() => document.documentElement.scrollWidth <= innerWidth))
    .toBe(true);

async function shot(page: Page, project: string, name: string) {
  const directory = resolve('../../docs/design/screens/INK-011');
  await mkdir(directory, { recursive: true });
  await page.waitForTimeout(900);
  await page.screenshot({ path: join(directory, `${project}-${name}.png`) });
}

test('доступ по ссылке: права, срок и пароль; закрыть', async ({ page }, info) => {
  await mockDocs(page);
  const state = await mock(page);
  await page.goto(`/ink/${ID}`);
  await page.getByRole('article').getByRole('button', { name: 'Ещё' }).click();
  await page.getByRole('menuitem', { name: 'Открыть другому' }).click();
  const sheet = page.getByRole('dialog', { name: 'Кому открыто' });
  await sheet.getByRole('radio', { name: 'Рисовать' }).click();
  await sheet.getByRole('radio', { name: 'Месяц' }).click();
  await sheet.getByRole('switch', { name: 'Спрашивать пароль' }).click();
  await expect(sheet.getByRole('button', { name: 'Сделать ссылку' })).toBeDisabled();
  await sheet.getByRole('textbox', { name: 'Пароль ссылки' }).fill('секрет');
  await sheet.getByRole('button', { name: 'Сделать ссылку' }).click();
  await expect(sheet.getByRole('textbox', { name: 'Ссылка' })).toHaveValue(/\/r\/ключ-ссылки$/);
  expect(state.asked).toEqual([{ access: 'edit', days: 30, password: 'секрет' }]);
  const list = sheet.getByRole('list', { name: 'Действующие ссылки' });
  await expect(list).toContainText('Можно рисовать вместе');
  await expect(list).toContainText('с паролем');
  await shot(page, info.project.name, 'dostup');
  await list.getByRole('button', { name: 'Закрыть' }).click();
  await expect(list).toHaveCount(0);
});

test('комментарий к месту на листе, ответ и «решено»', async ({ page }, info) => {
  await mockDocs(page);
  const state = await mock(page);
  await page.goto(`/ink/${ID}`);
  await page.getByRole('button', { name: 'Комментарии: 1' }).click();
  const talk = page.getByRole('complementary', { name: 'Комментарии' });
  await expect(talk).toContainText('Здесь потерян минус');
  await expect(page.getByRole('button', { name: /^Комментарий: Учитель/ })).toBeVisible();

  await talk.getByRole('button', { name: 'Новый комментарий' }).click();
  const sheet = page.locator(`#ink-${SHEETS[0]!}`);
  const box = (await sheet.boundingBox())!;
  await sheet.click({ position: { x: box.width / 2, y: box.height / 10 } });
  await talk.getByRole('textbox', { name: 'Комментарий' }).fill('А тут вопрос');
  await talk.getByRole('button', { name: 'Отправить' }).click();
  await expect(talk).toContainText('А тут вопрос');
  const made = state.comments.at(-1)!;
  expect(made.page_id).toBe(SHEETS[0]);
  expect(Math.abs(made.x - 500)).toBeLessThan(12);
  expect(Math.abs(made.y - 141)).toBeLessThan(12);

  await page.getByRole('button', { name: /^Комментарий: Учитель/ }).click();
  await talk.getByRole('textbox', { name: 'Ответ' }).fill('Исправил');
  await talk.getByRole('button', { name: 'Отправить' }).click();
  await expect(talk).toContainText('Исправил');
  expect(state.comments.at(-1)?.parent_id).toBe('c1');
  await shot(page, info.project.name, 'kommentarii');
  await talk.getByRole('button', { name: 'Решено' }).first().click();
  await expect(talk.getByRole('button', { name: 'Решённые: 1' })).toBeVisible();
  await fits(page);
});

test('чужая тетрадь: видно, что она чужая, и её можно убрать у себя', async ({ page }) => {
  await mockDocs(page);
  const state = await mock(page);
  state.access = 'edit';
  await page.goto('/ink');
  await expect(page.getByRole('button', { name: /^Физика.*вам открыли/ })).toBeVisible();
  await page.goto(`/ink/${ID}`);
  await expect(page.getByText('Это тетрадь другого человека')).toBeVisible();
  await page.getByRole('article').getByRole('button', { name: 'Ещё' }).click();
  await expect(page.getByRole('menuitem', { name: 'Открыть другому' })).toHaveCount(0);
  await expect(page.getByRole('menuitem', { name: 'Переименовать' })).toHaveCount(0);
  await page.getByRole('menuitem', { name: 'Убрать у себя' }).click();
  await expect(page).toHaveURL(/\/ink$/);
  expect(state.left).toMatch(new RegExp(`^/${ID}/members/.+`));
});

test('приложение просит сразу открыть доступ', async ({ page }) => {
  await mockDocs(page);
  await mock(page);
  await page.goto(`/ink/${ID}?pane=access`);
  const sheet = page.getByRole('dialog', { name: 'Кому открыто' });
  await expect(sheet).toBeVisible();
  await page.keyboard.press('Escape');
  await expect(sheet).toHaveCount(0);
  await expect(page).toHaveURL(new RegExp(`/ink/${ID}$`));
});

test('история листа: вернуть прошлый вид', async ({ page }) => {
  await mockDocs(page);
  const state = await mock(page);
  await page.goto(`/ink/${ID}`);
  await page.getByRole('article').getByRole('button', { name: 'Ещё' }).click();
  await page.getByRole('menuitem', { name: 'История листа' }).click();
  const sheet = page.getByRole('dialog', { name: 'История листа' });
  const picture = sheet.getByRole('img', { name: /Лист, каким был/ });
  await expect(picture).toBeVisible();
  // Уменьшена ровно в целое число раз: иначе линейка на картинке рябит.
  const dots = await picture.evaluate((img) => (img as HTMLElement).offsetWidth * devicePixelRatio);
  expect([200, 400, 800].some((width) => Math.abs(width - dots) < 2)).toBe(true);
  // Листов может быть много: между ними переходят по одному, номера не рассыпаются.
  await expect(sheet.getByText('Лист 1 из 2')).toBeVisible();
  await expect(sheet.getByRole('button', { name: 'Прошлый лист' })).toBeDisabled();
  await sheet.getByRole('button', { name: 'Следующий лист' }).click();
  await expect(sheet.getByText('Лист 2 из 2')).toBeVisible();
  await sheet.getByRole('button', { name: 'Прошлый лист' }).click();
  await sheet.getByRole('button', { name: 'Вернуть' }).click();
  await expect(sheet).toHaveCount(0);
  expect(state.written).toHaveLength(1);
  expect(state.written[0]).toMatchObject({ base_revision: 3, data: 'UUlOSw==', paper: 'grid' });
  expect(String(state.written[0]!.preview).startsWith('iVBOR')).toBe(true);
});

test('PDF тетради скачивается на компьютер', async ({ page }) => {
  await mockDocs(page);
  await mock(page);
  await page.goto(`/ink/${ID}`);
  await page.getByRole('article').getByRole('button', { name: 'Ещё' }).click();
  const waiting = page.waitForEvent('download');
  await page.getByRole('menuitem', { name: 'Скачать PDF' }).click();
  const file = await waiting;
  expect(file.suggestedFilename()).toBe('Физика.pdf');
  const body = (await readFile(await file.path())).toString('latin1');
  expect(body.startsWith('%PDF-1.4')).toBe(true);
  expect(body).toContain('/Count 2');
});

test('тетрадь по ссылке: пароль, комментарий гостя и своя копия адреса', async ({ page }, info) => {
  const { account } = (await mockDocs(page)).sync;
  const state = await mock(page);
  // Гость: вход не нужен.
  await page.route('**/api/auth/me', (route) =>
    route.fulfill({ status: 401, json: { error: 'unauthenticated', message: 'Нужно войти' } }),
  );
  await page.goto('/r/ключ-ссылки');
  await page.getByLabel('Пароль', { exact: true }).fill('мимо');
  await page.getByRole('button', { name: 'Открыть' }).click();
  await expect(page.getByText('Пароль не подошёл')).toBeVisible();
  await page.getByLabel('Пароль', { exact: true }).fill('секрет');
  await page.getByRole('button', { name: 'Открыть' }).click();
  await expect(page.getByRole('heading', { name: 'Физика' })).toBeVisible();
  await expect(page.getByRole('img', { name: 'Лист 2' })).toBeAttached();
  await fits(page);

  await page.getByRole('textbox', { name: 'Как вас зовут' }).fill('Аня');
  await page.getByRole('button', { name: 'Новый комментарий' }).click();
  await page.locator(`#ink-${SHEETS[0]!}`).click({ position: { x: 60, y: 60 } });
  await page.getByRole('textbox', { name: 'Комментарий' }).fill('Понятно!');
  await page.getByRole('button', { name: 'Отправить' }).click();
  await expect(page.getByRole('complementary')).toContainText('Понятно!');
  expect(state.comments.at(-1)?.author).toBe('Аня (по ссылке)');
  await shot(page, info.project.name, 'po-ssylke');

  // Пропуск помнится: перезагрузка пароль не спрашивает. Человек тем временем вошёл — и открывает
  // тетрадь у себя тем же пропуском.
  await page.route('**/api/auth/me', (route) => route.fulfill({ json: account }));
  await page.reload();
  await expect(page.getByRole('heading', { name: 'Физика' })).toBeVisible();
  await page.getByRole('button', { name: 'Открыть у себя' }).click();
  await expect.poll(() => state.joined?.pass).toBe('пропуск');
});
