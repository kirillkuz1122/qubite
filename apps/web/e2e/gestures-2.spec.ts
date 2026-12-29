import { expect, test, type Locator, type Page } from '@playwright/test';
import { shot, touchInput } from './gesture-input';
import { goSection } from './nav';
import { mockSync } from './sync-mock';

async function pointAt(locator: Locator, fraction = 0.5) {
  await expect(locator).toBeVisible();
  const box = (await locator.boundingBox())!;
  return { x: box.x + box.width * fraction, y: box.y + box.height / 2 };
}

function plannerTabs(page: Page) {
  return page.getByRole('radiogroup', { name: 'Вид', exact: true });
}

const weekContent = (page: Page) => page.locator('[data-screen="planner"] [data-view="week"]');

const projectsHeading = (page: Page) =>
  weekContent(page)
    .locator('.sec-h')
    .filter({
      has: page.getByRole('heading', { name: 'Проекты', exact: true }),
    });

test.describe('MOB-002, часть 2', { tag: '@gestures-touch' }, () => {
  for (const theme of ['dark', 'light'] as const) {
    test.describe(theme, () => {
      test.use({
        viewport: { width: 360, height: 780 },
        hasTouch: true,
        isMobile: true,
        reducedMotion: theme === 'light' ? 'reduce' : 'no-preference',
      });

      test.beforeEach(async ({ page }) => {
        await page.addInitScript(
          (value) => localStorage.setItem('qubite.look.v1', JSON.stringify({ theme: value })),
          theme,
        );
        await mockSync(page);
      });

      test('Свайп из содержимого, возврат пальца и соседняя вкладка', async ({ page }, info) => {
        await page.goto('/planner');
        const tabs = plannerTabs(page);
        const week = tabs.getByRole('radio', { name: 'Неделя' });
        const board = tabs.getByRole('radio', { name: 'Доска' });
        const indicator = tabs.locator('.q-tab-flow').first();
        // Под днями недели, внутри содержимого вкладки.
        const y = (await pointAt(projectsHeading(page))).y;
        const start = { x: 265, y };
        const end = { x: 120, y };
        const touch = await touchInput(page);
        await expect(week).toHaveAttribute('aria-checked', 'true');
        await expect(indicator).not.toHaveCSS('transform', 'none');
        const initial = await indicator.evaluate((el) => getComputedStyle(el).transform);

        await touch.start(start);
        await touch.move(end);
        await expect(indicator).not.toHaveCSS('transform', initial);
        await expect(week).toHaveAttribute('aria-checked', 'true');
        await shot(page, info, `tabs-drag-${theme}`);
        await touch.move(start);
        await touch.end();
        await expect(indicator).toHaveCSS('transform', initial);
        await expect(week).toHaveAttribute('aria-checked', 'true');

        await touch.start(start);
        await touch.move(end);
        await touch.end();
        await expect(board).toHaveAttribute('aria-checked', 'true');
        await expect(page.locator('[data-screen="planner"] [data-view="board"]')).toBeVisible();

        const from = await pointAt(tabs, 0.35);
        await touch.start(from);
        await touch.move({ ...from, x: from.x + 120 });
        await touch.end();
        await expect(week).toHaveAttribute('aria-checked', 'true');
      });

      test('На первой вкладке история приложения решает, можно ли вернуться', async ({ page }) => {
        await page.goto('/planner');
        const touch = await touchInput(page);
        const back = async () => {
          const from = await pointAt(plannerTabs(page), 0.3);
          await touch.start(from);
          await touch.move({ ...from, x: from.x + 155 });
          await touch.end();
        };

        await back();
        await expect(page).toHaveURL(/\/planner$/);
        await goSection(page, 'Главная');
        await expect(page).toHaveURL(/\/home$/);
        await goSection(page, 'Planner');
        await expect(page).toHaveURL(/\/planner$/);
        await back();
        await expect(page).toHaveURL(/\/home$/);
      });

      test('Горизонтальная и вертикальная прокрутка сохраняют вкладку', async ({ page }) => {
        await page.goto('/planner');
        const week = plannerTabs(page).getByRole('radio', { name: 'Неделя' });
        const content = weekContent(page);
        await content.evaluate((el) => {
          const scroller = document.createElement('div');
          const line = document.createElement('div');
          scroller.dataset.testid = 'horizontal-scroll';
          Object.assign(scroller.style, { width: '240px', overflowX: 'auto' });
          Object.assign(line.style, { width: '640px', height: '48px' });
          scroller.append(line);
          el.prepend(scroller);
          el.style.minHeight = '1200px';
        });
        const scroller = content.getByTestId('horizontal-scroll');
        const touch = await touchInput(page);
        const from = await pointAt(scroller, 0.75);
        await touch.start(from);
        await touch.move({ ...from, x: from.x - 110 });
        await touch.end();
        await expect.poll(() => scroller.evaluate((el) => el.scrollLeft)).toBeGreaterThan(0);
        await expect(week).toHaveAttribute('aria-checked', 'true');

        await touch.start({ x: 160, y: 540 });
        await touch.move({ x: 160, y: 350 });
        await touch.end();
        await expect.poll(() => page.evaluate(() => scrollY)).toBeGreaterThan(0);
        await expect(week).toHaveAttribute('aria-checked', 'true');
      });

      test('Вверх от дока — и тем же пальцем в раздел', async ({ page }, info) => {
        await page.goto('/home');
        const nav = page.getByRole('navigation', { name: 'Разделы' });
        const touch = await touchInput(page);
        const pad = page.getByRole('dialog', { name: 'Ещё' });
        const from = await pointAt(nav.getByRole('button', { name: 'Сегодня', exact: true }));
        await touch.start(from);
        await touch.move({ ...from, y: from.y - 40 });
        await expect(pad).toBeVisible();
        // разделы, которые и так под рукой в доке, на панели не повторяются
        await expect(pad.getByRole('button', { name: 'Главная', exact: true })).toHaveCount(0);
        await expect(nav.locator('.q-pad')).toHaveCSS('transform', 'none');
        const docs = pad.getByRole('button', { name: 'Docs', exact: true });
        await touch.move(await pointAt(docs));
        await expect(docs).toHaveAttribute('data-hot', 'true');
        await expect(pad.getByRole('img', { name: 'Docs' })).toBeVisible();
        await shot(page, info, `picker-highlight-${theme}`);
        await touch.end();
        await expect(page).toHaveURL(/\/docs$/);
        await expect(pad).toBeHidden();
      });

      test('Дотащил подсветку до «Ещё» — панель вышла, и док дальше нажимается', async ({
        page,
      }) => {
        await page.goto('/home');
        const nav = page.getByRole('navigation', { name: 'Разделы' });
        const button = (name: string) => nav.getByRole('button', { name, exact: true });
        const pad = page.getByRole('dialog', { name: 'Ещё' });
        const touch = await touchInput(page);
        for (const next of ['Ещё', 'Сегодня']) {
          await touch.start(await pointAt(button('Главная')));
          await touch.move(await pointAt(button('Ещё')));
          await touch.end();
          await expect(pad).toBeVisible();
          await button(next).tap();
          await expect(pad).toBeHidden();
        }
        await expect(page).toHaveURL(/\/today$/);
      });

      test('Зажал док и отпустил — панель ждёт; увёл палец мимо — закрылась', async ({ page }) => {
        await page.goto('/home');
        const nav = page.getByRole('navigation', { name: 'Разделы' });
        const more = nav.getByRole('button', { name: 'Ещё', exact: true });
        const pad = page.getByRole('dialog', { name: 'Ещё' });
        const touch = await touchInput(page);
        await touch.start(await pointAt(more));
        await expect(pad).toBeVisible();
        await touch.end();
        await expect(pad).toBeVisible();
        await page.touchscreen.tap(180, 200);
        await expect(pad).toBeHidden();

        await touch.start(await pointAt(more));
        await expect(pad).toBeVisible();
        const docs = pad.getByRole('button', { name: 'Docs', exact: true });
        await touch.move(await pointAt(docs));
        await expect(docs).toHaveAttribute('data-hot', 'true');
        await touch.move({ x: 28, y: 200 });
        await touch.end();
        await expect(pad).toBeHidden();
        await expect(page).toHaveURL(/\/home$/);

        await more.tap();
        await expect(pad).toBeVisible();
        await page.keyboard.press('Escape');
        await expect(pad).toBeHidden();
      });

      test('Свой док: перетащил раздел — он там и после перезагрузки', async ({ page }, info) => {
        await page.goto('/home');
        const nav = page.getByRole('navigation', { name: 'Разделы' });
        const pad = page.getByRole('dialog', { name: 'Ещё' });
        const inDock = () =>
          nav
            .locator('.q-navb')
            .evaluateAll((all) => all.map((one) => one.getAttribute('data-nav-target')));
        expect(await inDock()).toEqual(['home', 'today', 'planner', 'more']);
        const touch = await touchInput(page);
        await nav.getByRole('button', { name: 'Ещё', exact: true }).tap();
        // зажал плитку — разделы ослабли, и она уже в руке
        await touch.start(await pointAt(pad.getByRole('button', { name: 'Рисование' })));
        await expect(pad.getByRole('button', { name: 'Готово' })).toBeVisible();
        const slot = await pointAt(nav.locator('.q-navb[data-nav-target="today"]'));
        await touch.move(slot);
        await expect.poll(inDock).toEqual(['home', 'ink', 'today', 'planner', 'more']);
        await shot(page, info, `dock-edit-${theme}`);
        await touch.end();
        // нажатием — убрать из дока
        await nav.getByRole('button', { name: 'Сегодня: убрать из дока' }).tap();
        await expect.poll(inDock).toEqual(['home', 'ink', 'planner', 'more']);
        await pad.getByRole('button', { name: 'Готово' }).tap();
        await page.touchscreen.tap(180, 200);
        await expect(pad).toBeHidden();
        await page.reload();
        await nav.waitFor();
        expect(await inDock()).toEqual(['home', 'ink', 'planner', 'more']);
        await nav.getByRole('button', { name: 'Рисование' }).tap();
        await expect(page).toHaveURL(/\/ink$/);
        // нажал на открытый раздел — страница едет в начало
        await page.evaluate(() => (document.body.style.minHeight = '3000px'));
        await page.evaluate(() => scrollTo(0, 900));
        await nav.getByRole('button', { name: 'Рисование' }).tap();
        await expect.poll(() => page.evaluate(() => scrollY)).toBe(0);
      });
    });
  }

  test.describe('ПК', () => {
    test.use({ viewport: { width: 1440, height: 900 }, hasTouch: true, isMobile: false });

    test('Свайп касанием по содержимому не переключает вкладку', async ({ page }, info) => {
      await mockSync(page);
      await page.goto('/planner');
      const from = await pointAt(projectsHeading(page));
      const touch = await touchInput(page);
      await touch.start(from);
      await touch.move({ ...from, x: from.x - 115 });
      await touch.end();
      await expect(plannerTabs(page).getByRole('radio', { name: 'Неделя' })).toHaveAttribute(
        'aria-checked',
        'true',
      );
      await shot(page, info, 'tabs-desktop');
    });
  });
});
