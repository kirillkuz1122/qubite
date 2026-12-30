import { expect, test } from '@playwright/test';
import { mockAuth, OWNER } from './auth-mock';
import { mockSync } from './sync-mock';

test('Фото: карточка резервной копии с телефона показывает состояние и управляет копией', async ({
  page,
}) => {
  await mockSync(page);
  await mockAuth(page, { me: OWNER });

  await page.route('**/api/v1/photos/timeline**', (route) =>
    route.fulfill({ json: { items: [], next: null, total: 0 } }),
  );
  await page.route('**/api/v1/photos/albums', (route) => route.fulfill({ json: { items: [] } }));
  await page.route('**/api/v1/drive/uploads', (route) => route.fulfill({ json: { items: [] } }));

  await page.addInitScript(() => {
    const state = {
      notices: 'on',
      phone: { apps: 0, allowed: false },
      pins: false,
      copy: {
        going: false,
        part: 0,
        stop: null,
        last: 0,
        auto: false,
        allowed: false,
        mobile: false,
        wait: false,
        failed: 0,
        fresh: 0,
      },
    };
    const calls: string[] = [];
    const w = window as unknown as {
      __copyCalls?: string[];
      __copySet?: (patch: Record<string, unknown>) => void;
      QubiteAndroid?: Record<string, unknown>;
    };
    w.__copyCalls = calls;
    w.__copySet = (patch) => {
      Object.assign(state.copy, patch);
      window.dispatchEvent(new Event('qubite:device'));
    };
    w.QubiteAndroid = {
      version: () => '0.3.0',
      openDrawing: () => undefined,
      openInk: () => undefined,
      newInk: () => undefined,
      setTheme: () => undefined,
      signedIn: () => undefined,
      save: () => undefined,
      device: () => JSON.stringify(state),
      openCopy: () => calls.push('open'),
      disableCopyAuto: () => {
        calls.push('disable');
        state.copy.auto = false;
        window.dispatchEvent(new Event('qubite:device'));
      },
    };
  });

  await page.goto('/photos');
  const card = page.locator('[data-obj="photos-backup"]');
  await expect(card).toBeVisible();
  await expect(card).toContainText('Резервная копия выключена');

  await card.getByRole('button', { name: 'Включить' }).click();
  await expect
    .poll(() => page.evaluate(() => (window as unknown as { __copyCalls?: string[] }).__copyCalls))
    .toEqual(['open']);

  await page.evaluate(() =>
    (window as unknown as { __copySet?: (patch: Record<string, unknown>) => void }).__copySet?.({
      auto: true,
      allowed: true,
      last: Date.now(),
    }),
  );
  await expect(card).toContainText('Резервная копия включена');
  await expect(card).toContainText('сегодня');

  await card.getByRole('button', { name: 'Выключить' }).click();
  await expect(card).toContainText('Резервная копия выключена');
  await expect
    .poll(() => page.evaluate(() => (window as unknown as { __copyCalls?: string[] }).__copyCalls))
    .toEqual(['open', 'disable']);

  await page.setViewportSize({ width: 360, height: 780 });
  const overflow = await page.evaluate(
    () => document.documentElement.scrollWidth > window.innerWidth + 1,
  );
  expect(overflow).toBe(false);
});
