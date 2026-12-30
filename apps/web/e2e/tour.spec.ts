import { expect, test, type Locator, type Page } from '@playwright/test';
import { mockAuth, OWNER } from './auth-mock';
import { touchInput } from './gesture-input';
import { mockSync } from './sync-mock';

/* Знакомство при первом заходе (D-1235): на телефоне человек сам повторяет жесты, на ПК — рассказ. */
test.use({ storageState: { cookies: [], origins: [] } });

const card = (page: Page, title: string) =>
  page.getByRole('dialog', { name: `Знакомство: ${title}` });
const hello = (page: Page) => page.getByRole('dialog', { name: 'Знакомство', exact: true });

async function middle(locator: Locator) {
  const box = (await locator.boundingBox())!;
  return { x: box.x + box.width / 2, y: box.y + box.height / 2 };
}

test.beforeEach(async ({ page }) => {
  await mockSync(page);
  await mockAuth(page, { me: OWNER });
});

test.describe('телефон', { tag: '@gestures-touch' }, () => {
  test.use({ viewport: { width: 360, height: 780 }, hasTouch: true, isMobile: true });

  test('каждый жест — на настоящем экране, следующий приходит сам', async ({ page }) => {
    test.setTimeout(60_000);
    await page.goto('/home');
    await hello(page).getByRole('button', { name: 'Показать' }).tap();
    const nav = page.getByRole('navigation', { name: 'Разделы' });
    const touch = await touchInput(page);

    await expect(card(page, 'Док')).toBeVisible();
    await nav.getByRole('button', { name: 'Сегодня' }).tap();

    await expect(card(page, 'Разделы')).toBeVisible();
    const from = await middle(nav.getByRole('button', { name: 'Сегодня' }));
    await touch.start(from);
    await touch.move({ x: from.x, y: from.y - 40 });
    await touch.move(await middle(page.locator('[data-pad="docs"]')));
    await touch.end();
    await expect(page).toHaveURL(/\/docs$/);

    // Начать можно с любого места, даже с поля поиска.
    await expect(card(page, 'Шторка')).toBeVisible();
    await touch.start({ x: 120, y: 212 });
    await touch.move({ x: 120, y: 420 });
    await touch.end();
    await expect(page.getByRole('dialog', { name: 'Уведомления' })).toHaveCSS('transform', 'none');
    await page.touchscreen.tap(180, 440);

    await expect(card(page, 'Назад')).toBeVisible();
    await touch.start({ x: 32, y: 560 });
    await touch.move({ x: 280, y: 560 });
    await touch.end();
    await expect(page).toHaveURL(/\/today$/);

    await expect(card(page, 'Command')).toBeVisible();
    await page.getByRole('button', { name: 'Открыть Command' }).tap();
    await expect(page.getByRole('combobox', { name: 'Строка Command' })).toBeFocused();
    await page.touchscreen.tap(180, 60);

    await page
      .getByRole('dialog', { name: 'Готово' })
      .getByRole('button', { name: 'Поехали' })
      .tap();
    // показали один раз — больше само не приходит
    await page.reload();
    await nav.waitFor();
    await page.waitForTimeout(2_000);
    await expect(page.getByRole('dialog')).toHaveCount(0);
  });

  test('«Сам разберусь» — и больше не спросит; из Настроек можно позвать снова', async ({
    page,
  }) => {
    await page.goto('/home');
    await hello(page).getByRole('button', { name: 'Сам разберусь' }).tap();
    await expect(hello(page)).toHaveCount(0);
    await page.goto('/settings');
    await page.waitForTimeout(1_600);
    await expect(page.getByRole('dialog')).toHaveCount(0);
    await page.getByText('Для разработки', { exact: true }).tap();
    await page.getByRole('button', { name: 'Показать', exact: true }).tap();
    await hello(page).getByRole('button', { name: 'Показать' }).tap();
    await expect(card(page, 'Док')).toBeVisible();
    await card(page, 'Док').getByRole('button', { name: 'Хватит' }).tap();
    await expect(card(page, 'Док')).toHaveCount(0);

    // для разработки: первый вход целиком, с Главной
    await page.getByRole('button', { name: 'Пройти', exact: true }).tap();
    await expect(page).toHaveURL(/\/home$/);
    await expect(hello(page)).toBeVisible();
  });

  test('«Меньше движения»: жест нарисован, а не показан', async ({ page }) => {
    await page.emulateMedia({ reducedMotion: 'reduce' });
    await page.goto('/home');
    await hello(page).getByRole('button', { name: 'Показать' }).tap();
    await expect(card(page, 'Док')).toBeVisible();
    const hint = page.locator('.tour-finger > *');
    await expect(hint).toHaveCount(5);
    await expect(hint.last()).toHaveCSS('opacity', '1');
    const seen = await hint.evaluateAll((dots) => ({
      moving: dots.some((dot) => dot.getAnimations().length > 0),
      xs: dots.map((dot) => {
        const box = dot.getBoundingClientRect();
        return Math.round(box.left + box.width / 2);
      }),
    }));
    expect(seen.moving).toBe(false);
    // от первого раздела дока к третьему
    expect(seen.xs).toEqual([...seen.xs].sort((a, b) => a - b));
    expect(new Set(seen.xs).size).toBe(5);
  });

  test('пришёл по ссылке внутрь раздела — не мешаем', async ({ page }) => {
    await page.goto('/account');
    await page.waitForTimeout(2_000);
    await expect(page.getByRole('dialog')).toHaveCount(0);
  });
});

test('ПК: рамка идёт по разделам, под мышью — рассказ о том, на что навёл', async ({ page }) => {
  test.skip((page.viewportSize()?.width ?? 0) < 900, 'рассказ о разделах — на ПК');
  await page.goto('/home');
  await hello(page).getByRole('button', { name: 'Показать' }).click();
  await expect(card(page, 'Главная')).toContainText('День одним взглядом');
  // сама идёт дальше
  await expect(card(page, 'Сегодня')).toBeVisible({ timeout: 8_000 });
  const side = page.getByRole('navigation', { name: 'Разделы' });
  await side.getByRole('button', { name: 'Рисование' }).hover();
  await expect(card(page, 'Рисование')).toContainText('Тетради с планшета');
  for (const title of ['Command', 'Уведомления', 'Помощники', 'Больше места']) {
    await page.getByRole('button', { name: 'Дальше' }).click();
    const one = card(page, title);
    await expect(one).toBeVisible();
    // карточка целиком на экране
    await expect
      .poll(async () => {
        const box = (await one.boundingBox())!;
        const size = page.viewportSize()!;
        return (
          box.x >= 0 &&
          box.y >= 0 &&
          box.x + box.width <= size.width &&
          box.y + box.height <= size.height
        );
      })
      .toBe(true);
  }
  await page.getByRole('button', { name: 'Дальше' }).click();
  await page.getByRole('button', { name: 'Поехали' }).click();
  await expect(page.getByRole('dialog')).toHaveCount(0);
});
