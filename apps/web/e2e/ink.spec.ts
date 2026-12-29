import { expect, test, type Page } from '@playwright/test';
import type { components } from '@qubite/api-client';
import { mkdir } from 'node:fs/promises';
import { join, resolve } from 'node:path';
import { mockDocs } from './docs-mock';
import { goSection } from './nav';

type Item = components['schemas']['InkItem'];

/** Лист «от руки»: сетка и несколько линий. Настоящие картинки присылает планшет. */
const sheet = (width: number, height: number) =>
  `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${width} ${height}">
  <defs><pattern id="g" width="40" height="40" patternUnits="userSpaceOnUse"><path d="M40 0H0V40" fill="none" stroke="#dcdcdc"/></pattern></defs>
  <rect width="100%" height="100%" fill="#fff"/><rect width="100%" height="100%" fill="url(#g)"/>
  <g fill="none" stroke="#111" stroke-width="6" stroke-linecap="round">
  <path d="M120 200q60-90 90 0t90 0 90 0"/><path d="M140 420h320M140 420l40-30M140 420l40 30"/><circle cx="560" cy="420" r="80"/></g></svg>`;

const notebook = (n: number, over: Partial<Item>): Item => ({
  id: `00000000-0000-4000-8000-00000000000${n}`,
  title: `Тетрадь ${n}`,
  kind: 'pages',
  revision: 3,
  updated_at: '2026-12-23T09:00:00Z',
  pages: 3,
  cover: { page_id: `00000000-0000-4000-9000-00000000000${n}`, revision: 2 },
  folder: '',
  subject: '',
  access: 'owner',
  members: 0,
  hits: [],
  ...over,
});

/** Тот же контракт, что у `crates/qubite-server/src/ink.rs`; список живёт в памяти теста. */
async function mockInk(page: Page) {
  const items = [
    notebook(1, { title: 'Физика: колебания и волны, 10 класс, вторая четверть' }),
    notebook(2, { title: 'Черновик по геометрии', kind: 'canvas', pages: 1 }),
    notebook(3, { title: 'Матан', pages: 12 }),
    notebook(4, { title: 'Новая', pages: 1, cover: null }),
  ];
  await page.route('**/api/v1/ink**', async (route) => {
    const request = route.request();
    const url = new URL(request.url());
    const [id, part] = url.pathname.replace('/api/v1/ink', '').split('/').slice(1);
    if (!id) {
      const q = url.searchParams.get('q')?.toLowerCase() ?? '';
      const trash = url.searchParams.get('trash') === 'true';
      const folder = url.searchParams.get('folder');
      // Давняя тетрадь в общий список уже не помещается: её отдаёт только своя папка.
      const found = items.filter(
        (item) =>
          item.title.toLowerCase().includes(q) &&
          !!item.trashed_at === trash &&
          (folder === null ? item.title !== 'Давняя' : item.folder === folder),
      );
      return route.fulfill({ json: { items: found } });
    }
    const item = items.find((one) => one.id === id);
    if (!item) return route.fulfill({ status: 404, json: { error: 'not_found', message: 'Нет' } });
    if (part === 'comments') return route.fulfill({ json: { items: [] } });
    if (part) {
      if (!item.cover) return route.fulfill({ status: 404, json: { error: 'not_found' } });
      return route.fulfill({ contentType: 'image/svg+xml', body: sheet(840, 1188) });
    }
    if (request.method() === 'DELETE') {
      items.splice(items.indexOf(item), 1);
      return route.fulfill({ status: 204 });
    }
    if (request.method() === 'PATCH') {
      const change = request.postDataJSON() as {
        title?: string;
        folder?: string;
        trashed?: boolean;
      };
      item.title = change.title ?? item.title;
      item.folder = change.folder ?? item.folder;
      if (change.trashed !== undefined)
        item.trashed_at = change.trashed ? '2026-12-26T12:00:00Z' : null;
    }
    return route.fulfill({
      json: {
        id: item.id,
        title: item.title,
        kind: item.kind,
        revision: item.revision,
        updated_at: item.updated_at,
        folder: item.folder,
        trashed_at: item.trashed_at,
        subject: item.subject,
        access: item.access,
        files: [],
        trash: [],
        pdf: false,
        pages: Array.from({ length: item.cover ? Math.min(item.pages, 3) : 0 }, (_, i) => ({
          id: `00000000-0000-4000-9000-0000000000${item.id.slice(-1)}${i}`,
          position: i,
          revision: 2,
          width: 840,
          height: 1188,
          paper: 'grid',
          pdf_page: null,
          has_preview: true,
        })),
      },
    });
  });
  return items;
}

const fits = (page: Page) =>
  expect
    .poll(() => page.evaluate(() => document.documentElement.scrollWidth <= innerWidth))
    .toBe(true);

for (const width of [1440, 360]) {
  for (const theme of ['light', 'dark']) {
    test(`рисунки: список, тетрадь и документ, ${width}px, ${theme}`, async ({ page }, info) => {
      await page.setViewportSize({ width, height: width === 360 ? 780 : 900 });
      await page.addInitScript((value) => {
        localStorage.setItem('qubite.look.v1', JSON.stringify({ theme: value }));
      }, theme);
      const directory = resolve('../../docs/design/screens/INK-005');
      await mkdir(directory, { recursive: true });
      const shot = async (name: string) => {
        await page.waitForTimeout(1200);
        await page.screenshot({
          path: join(directory, `${info.project.name}-${name}-${width}-${theme}.png`),
        });
      };
      const docs = await mockDocs(page);
      const items = await mockInk(page);
      const doc = docs.add(
        'Маятник',
        `Период зависит от длины нити.\n![Рисунок](qubite-ink://${items[0]!.id})\nДальше — задача.`,
      );
      await page.goto('/home');
      await goSection(page, 'Рисование');
      await expect(page).toHaveURL(/\/ink$/);
      const cards = page.getByRole('region', { name: 'Рисунки' }).getByRole('listitem');
      await expect(cards).toHaveCount(4);
      await fits(page);
      await shot('list');

      await page.getByRole('searchbox').fill('матан');
      await expect(cards).toHaveCount(1);
      await page.getByRole('searchbox').fill('');
      await cards.first().getByRole('button').first().click();
      await expect(page).toHaveURL(new RegExp(`/ink/${items[0]!.id}$`));
      await expect(page.getByRole('img', { name: 'Лист 1' })).toBeVisible();
      await fits(page);
      await shot('notebook');

      await page.goto(`/docs/${doc}`);
      const drawing = page.getByRole('link', { name: 'Открыть рисунок' });
      await expect(drawing).toBeVisible();
      await drawing.scrollIntoViewIfNeeded();
      await fits(page);
      await shot('doc');
      await drawing.click();
      await expect(page).toHaveURL(new RegExp(`/ink/${items[0]!.id}$`));
    });
  }
}

test('переименовать, убрать в корзину и вернуть, удалить насовсем', async ({ page }) => {
  await mockDocs(page);
  const items = await mockInk(page);
  await page.goto(`/ink/${items[2]!.id}`);
  const more = page.getByRole('article').getByRole('button', { name: 'Ещё' });
  await more.click();
  await page.getByRole('menuitem', { name: 'Переименовать' }).click();
  await page.getByRole('textbox', { name: 'Название' }).fill('Матанализ');
  await page.getByRole('button', { name: 'Сохранить' }).click();
  await expect(page.getByRole('heading', { name: 'Матанализ' })).toBeVisible();
  await more.click();
  await page.getByRole('menuitem', { name: 'В корзину' }).click();
  await expect(page.getByText('Рисунок в корзине.')).toBeVisible();

  await page.getByRole('button', { name: 'К рисункам' }).click();
  const cards = page.getByRole('region', { name: 'Рисунки' }).getByRole('listitem');
  await expect(cards).toHaveCount(3);
  const folders = page.getByRole('radiogroup', { name: 'Папки' });
  await folders.getByRole('radio', { name: /^Корзина/ }).click();
  await expect(cards).toHaveCount(1);
  await page.getByRole('button', { name: 'Ещё: Матанализ' }).click();
  await page.getByRole('menuitem', { name: 'Вернуть' }).click();
  await expect(page.getByText('Корзина пуста.')).toBeVisible();
  await folders.getByRole('radio', { name: /^Все/ }).click();
  await expect(cards).toHaveCount(4);

  // Из списка: сразу в корзину, с возможностью вернуть.
  await page.getByRole('button', { name: 'Ещё: Новая' }).click();
  await page.getByRole('menuitem', { name: 'В корзину' }).click();
  await expect(cards).toHaveCount(3);
  await page.getByRole('button', { name: 'Вернуть' }).click();
  await expect(cards).toHaveCount(4);
  await page.getByRole('button', { name: 'Ещё: Новая' }).click();
  await page.getByRole('menuitem', { name: 'В корзину' }).click();
  await folders.getByRole('radio', { name: /^Корзина/ }).click();
  await page.getByRole('button', { name: 'Ещё: Новая' }).click();
  await page.getByRole('menuitem', { name: 'Удалить насовсем' }).click();
  await page.getByRole('dialog').getByRole('button', { name: 'Удалить' }).click();
  await expect(page.getByText('Корзина пуста.')).toBeVisible();
  expect(items).toHaveLength(3);
});

test('папки: положить рисунок, открыть папку, достать', async ({ page }) => {
  await mockDocs(page);
  const items = await mockInk(page);
  await page.goto('/ink');
  const cards = page.getByRole('region', { name: 'Рисунки' }).getByRole('listitem');
  const folders = page.getByRole('radiogroup', { name: 'Папки' });
  await page.getByRole('button', { name: 'Ещё: Матан' }).click();
  await page.getByRole('menuitem', { name: 'В папку' }).click();
  await page.getByRole('textbox', { name: 'Новая папка' }).fill('Математика');
  await page.getByRole('button', { name: 'Положить' }).click();
  await folders.getByRole('radio', { name: /^Математика/ }).click();
  await expect(cards).toHaveCount(1);
  await expect(cards.first()).toContainText('Математика');
  // Готовую папку выбирают одним нажатием.
  await folders.getByRole('radio', { name: /^Все/ }).click();
  await page.getByRole('button', { name: 'Ещё: Черновик по геометрии' }).click();
  await page.getByRole('menuitem', { name: 'В папку' }).click();
  await page
    .getByRole('group', { name: 'Готовые папки' })
    .getByRole('button', { name: 'Математика' })
    .click();
  await folders.getByRole('radio', { name: /^Математика/ }).click();
  await expect(cards).toHaveCount(2);
  await fits(page);
  // Достали последний — папки больше нет, видно всё.
  for (const title of ['Матан', 'Черновик по геометрии']) {
    await page.getByRole('button', { name: `Ещё: ${title}` }).click();
    await page.getByRole('menuitem', { name: 'В другую папку' }).click();
    await page.getByRole('textbox', { name: 'Новая папка' }).fill('');
    await page.getByRole('button', { name: 'Без папки' }).click();
  }
  await expect(cards).toHaveCount(4);
  expect(items.every((item) => item.folder === '')).toBe(true);
});

test('папка целиком: переименовать, убрать, вернуть; тетрадь — из папки', async ({ page }) => {
  await mockDocs(page);
  const items = await mockInk(page);
  items.push(notebook(5, { title: 'Давняя' }));
  for (const item of [items[0]!, items[1]!, items[4]!]) item.folder = 'Физика';
  await page.goto('/ink');
  const cards = page.getByRole('region', { name: 'Рисунки' }).getByRole('listitem');
  const folders = page.getByRole('radiogroup', { name: 'Папки' });
  await expect(page.getByRole('button', { name: 'Папка «Физика»' })).toHaveCount(0);
  await folders.getByRole('radio', { name: /^Физика/ }).click();
  await page.getByRole('button', { name: 'Папка «Физика»' }).click();
  await page.getByRole('menuitem', { name: 'Переименовать папку' }).click();
  await page.getByRole('textbox', { name: 'Название' }).fill('Физика 9');
  await page.getByRole('button', { name: 'Сохранить' }).click();
  await expect(folders.getByRole('radio', { name: /^Физика 9/ })).toBeChecked();
  await expect(cards).toHaveCount(2);
  expect(items[4]!.folder).toBe('Физика 9');
  await fits(page);

  await page.getByRole('button', { name: `Ещё: ${items[0]!.title}` }).click();
  await page.getByRole('menuitem', { name: 'Убрать из папки' }).click();
  await expect(cards).toHaveCount(1);
  expect(items[0]!.folder).toBe('');

  await page.getByRole('button', { name: 'Папка «Физика 9»' }).click();
  await page.getByRole('menuitem', { name: 'Убрать папку, рисунки оставить' }).click();
  await expect(folders.getByRole('radio', { name: /^Физика/ })).toHaveCount(0);
  await expect(cards).toHaveCount(4);
  await page
    .getByRole('status')
    .filter({ hasText: 'больше нет' })
    .getByRole('button', { name: 'Вернуть' })
    .click();
  await expect(folders.getByRole('radio', { name: /^Физика 9/ })).toBeChecked();

  await page.getByRole('button', { name: 'Папка «Физика 9»' }).click();
  await page.getByRole('menuitem', { name: 'В корзину вместе с рисунками' }).click();
  await expect(cards).toHaveCount(3);
  expect(items[1]!.trashed_at).not.toBeNull();
});

test('вставить рисунок через «/» и убрать его из документа', async ({ page }) => {
  const docs = await mockDocs(page);
  await mockInk(page);
  const id = docs.add('Конспект', 'Начало');
  await page.goto(`/docs/${id}`);
  const text = page.getByRole('textbox', { name: 'Текст документа' });
  await expect(text).toContainText('Начало');
  await text.click();
  await page.keyboard.press('End');
  await page.keyboard.press('Enter');
  await page.keyboard.type('/рис');
  await page.keyboard.press('Enter');
  const picker = page.getByRole('dialog', { name: 'Рисунок в документ' });
  await picker.getByRole('button', { name: /Матан/ }).click();
  await expect(page.getByRole('link', { name: 'Открыть рисунок' })).toBeVisible();
  await expect
    .poll(() => docs.pushes.at(-1)?.text)
    .toContain('![Рисунок](qubite-ink://00000000-0000-4000-8000-000000000003)');
  await page.locator('.docs-ink').hover();
  await page.getByRole('button', { name: 'Убрать рисунок из документа' }).click();
  await expect(page.getByRole('link', { name: 'Открыть рисунок' })).toHaveCount(0);
});

test('в старом приложении (до 0.2) раздел открывает свой экран', async ({ page }) => {
  await page.addInitScript(() => {
    const calls: string[] = [];
    Object.assign(window, {
      calls,
      QubiteAndroid: {
        version: () => '0.1.0',
        openDrawing: () => calls.push('drawing'),
        openInk: (id: string) => calls.push(id),
        newInk: () => calls.push('new'),
        setTheme: () => {},
        signedIn: () => {},
        save: () => {},
      },
    });
  });
  const docs = await mockDocs(page);
  const items = await mockInk(page);
  const doc = docs.add('Маятник', `![Рисунок](qubite-ink://${items[0]!.id})`);
  await page.goto('/home');
  await goSection(page, 'Рисование');
  await expect(page).not.toHaveURL(/\/ink/);
  await page.goto(`/docs/${doc}`);
  await page.getByRole('link', { name: 'Открыть рисунок' }).click();
  await expect
    .poll(() => page.evaluate(() => (window as unknown as { calls: string[] }).calls))
    .toEqual([items[0]!.id]);
});

test('в приложении раздел остаётся на месте: меню, тетради планшета и новый рисунок', async ({
  page,
}) => {
  await page.addInitScript(() => {
    const calls: string[] = [];
    const shelf = {
      state: 'offline',
      paper: 'lines',
      items: [
        {
          id: '00000000-0000-4000-8000-0000000000aa',
          title: 'Кинематика',
          kind: 'pages',
          pages: 2,
          updated_at: '2026-12-26T10:00:00Z',
          cover: null,
          folder: '',
          trashed_at: null as string | null,
        },
      ],
    };
    Object.assign(window, {
      calls,
      QubiteAndroid: {
        version: () => '0.2.0',
        openDrawing: () => calls.push('drawing'),
        openInk: (id: string) => calls.push(`open ${id}`),
        newInk: () => {},
        setTheme: () => {},
        signedIn: () => {},
        save: () => {},
        inkList: () => JSON.stringify(shelf),
        createInk: (kind: string, paper: string) => calls.push(`create ${kind} ${paper}`),
        importInk: () => calls.push('pdf'),
        renameInk: (_id: string, title: string) => {
          shelf.items[0]!.title = title;
        },
        deleteInk: () => {
          const item = shelf.items[0]!;
          if (item.trashed_at) shelf.items = [];
          else item.trashed_at = '2026-12-26T12:00:00Z';
        },
        restoreInk: () => {
          shelf.items[0]!.trashed_at = null;
        },
        moveInk: (_id: string, folder: string) => {
          shelf.items[0]!.folder = folder;
        },
      },
    });
  });
  await mockDocs(page);
  await mockInk(page);
  await page.goto('/home');
  await goSection(page, 'Рисование');
  await expect(page).toHaveURL(/\/ink$/);
  await expect(page.getByRole('heading', { level: 1, name: 'Рисование' })).toBeAttached();
  // Тетради — с планшета, а не с сервера.
  await expect(page.getByText('Матанализ')).toHaveCount(0);
  await expect(page.getByText('Нет сети: всё сохраняется на планшете')).toBeVisible();
  await page.getByRole('button', { name: /^Кинематика/ }).click();
  await page.getByRole('button', { name: 'Новый рисунок' }).click();
  const sheet = page.getByRole('dialog', { name: 'Новый рисунок' });
  await sheet.getByRole('radio', { name: 'Точки' }).click();
  await sheet.getByRole('button', { name: 'Черновик без краёв' }).click();
  await expect
    .poll(() => page.evaluate(() => (window as unknown as { calls: string[] }).calls))
    .toEqual(['open 00000000-0000-4000-8000-0000000000aa', 'create canvas dots']);

  await page.getByRole('button', { name: 'Ещё: Кинематика' }).click();
  await page.getByRole('menuitem', { name: 'Переименовать' }).click();
  await page.getByRole('textbox', { name: 'Название' }).fill('Динамика');
  await page.getByRole('button', { name: 'Сохранить' }).click();
  await page.getByRole('button', { name: 'Ещё: Динамика' }).click();
  await page.getByRole('menuitem', { name: 'В папку' }).click();
  await page.getByRole('textbox', { name: 'Новая папка' }).fill('Физика');
  await page.getByRole('button', { name: 'Положить' }).click();
  await expect(page.getByRole('radio', { name: /^Физика/ })).toBeVisible();
  await page.getByRole('button', { name: 'Ещё: Динамика' }).click();
  await page.getByRole('menuitem', { name: 'В корзину' }).click();
  await expect(page.getByText('Здесь будут ваши конспекты.')).toBeVisible();
  await page.getByRole('radio', { name: 'Корзина' }).click();
  await page.getByRole('button', { name: 'Ещё: Динамика' }).click();
  await page.getByRole('menuitem', { name: 'Вернуть' }).click();
  await page.getByRole('radio', { name: 'Все' }).click();
  await expect(page.getByRole('button', { name: /^Динамика/ })).toBeVisible();
});

test('поиск показывает строку, где нашлось, и ведёт к месту на листе', async ({ page }) => {
  await mockDocs(page);
  const items = await mockInk(page);
  const id = items[0]!.id;
  const sheet1 = '00000000-0000-4000-9000-000000000010';
  items[0]!.hits = [{ page_id: sheet1, text: 'v = v₀ + a·t', at: [100, 400, 300, 60] }];
  await page.goto('/ink');
  await page.getByRole('searchbox').fill('колебания');
  await page
    .getByRole('list', { name: /^Найдено: Физика/ })
    .getByRole('button', { name: 'v = v₀ + a·t' })
    .click();
  await expect(page).toHaveURL(new RegExp(`/ink/${id}#${sheet1}:100,400,300,60$`));
  await expect(page.locator('.ink-spot')).toBeVisible();
});
