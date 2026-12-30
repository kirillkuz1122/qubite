import { expect, test } from '@playwright/test';
import { mockAuth, OWNER } from './auth-mock';
import { mockSync } from './sync-mock';

test.beforeEach(async ({ page }) => {
  await mockSync(page);
  await mockAuth(page, { me: OWNER });
});

test('история версий в Настройках: текущая, прошлые и переход «Попробовать»', async ({ page }) => {
  await page.addInitScript(() => {
    const calls: string[] = [];
    (window as unknown as { __tried?: string[] }).__tried = calls;
    const state = {
      notices: 'on',
      phone: { apps: 0, allowed: false },
      pins: false,
      app: { version: '0.2.104', latest: null, step: 'quiet', part: 0, problem: null },
    };
    window.QubiteAndroid = {
      version: () => '0.2.104',
      openDrawing: () => calls.push('drawing'),
      openInk: () => undefined,
      newInk: () => undefined,
      setTheme: () => undefined,
      signedIn: () => undefined,
      save: () => undefined,
      device: () => JSON.stringify(state),
      checkUpdate: () => undefined,
      installUpdate: () => undefined,
      openTour: (topic: string) => calls.push(`tour:${topic}`),
    };
  });

  await page.goto('/settings');
  const appBtn = page.locator('[data-obj="set-app"] button.set-ver-btn');
  await expect(appBtn).toBeVisible();
  await appBtn.click();

  const dialog = page.getByRole('dialog', { name: 'Что нового в Qubite' });
  await expect(dialog).toBeVisible();
  await expect(dialog.getByText('Установлена версия 0.2.104')).toBeVisible();
  // Текущая версия 0.9 открыта сразу
  await expect(dialog.getByText('Нейт рисует прямо на листе')).toBeVisible();

  // Раскрываем предыдущую версию 0.8.3 и нажимаем «Попробовать»
  await dialog.getByRole('button', { name: /Версия 0\.8\.3/ }).click();
  const sumsFeature = dialog.locator('[data-feature="fast-math-palette"]');
  await expect(sumsFeature).toBeVisible();
  await sumsFeature.getByRole('button', { name: 'Попробовать' }).click();

  await expect(dialog).toBeHidden();
  const tried = await page.evaluate(() => (window as unknown as { __tried?: string[] }).__tried);
  expect(tried).toEqual(['tour:sums']);

  // Без горизонтальной прокрутки на 360px
  const overflow = await page.evaluate(
    () => document.documentElement.scrollWidth > window.innerWidth + 1,
  );
  expect(overflow).toBe(false);
});

test('в браузере «Что нового» открывается из Настроек и ведёт в раздел', async ({ page }) => {
  await page.goto('/settings');
  await page.locator('[data-obj="set-whats-new"]').getByRole('button', { name: 'Открыть' }).click();

  const dialog = page.getByRole('dialog', { name: 'Что нового в Qubite' });
  await expect(dialog).toBeVisible();
  await dialog.locator('[data-release="0.9"] button.wn-rel-head').click();
  const driveItem = dialog.locator('[data-feature="drive-doc-previews"]');
  await expect(driveItem).toBeVisible();
  await driveItem.getByRole('button', { name: 'Открыть Диск' }).click();

  await expect(page).toHaveURL(/\/drive$/);
});
