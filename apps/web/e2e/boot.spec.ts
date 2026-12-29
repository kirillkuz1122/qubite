import { expect, test } from '@playwright/test';
import { mockAuth, OWNER } from './auth-mock';
import { mockSync } from './sync-mock';

/* Заставка (APP-006): пока сайт качается, экран не бывает пустым, а долгое ожидание объясняется. */
test('медленная сеть: сразу видно Qubite, потом слова и «Повторить»', async ({ page }) => {
  await page.clock.install();
  // Скрипт сборки «в пути»: страница ждёт его, как на слабой сети.
  let release = () => {};
  const slow = new Promise<void>((resolve) => (release = resolve));
  await page.route(/\/(src\/main\.tsx|assets\/index-[^/]+\.js)/, async (route) => {
    await slow;
    await route.fallback();
  });
  await mockSync(page);
  await mockAuth(page, { me: OWNER });
  await page.goto('/today', { waitUntil: 'commit' });
  const boot = page.getByRole('status', { name: 'Qubite загружается' });
  await expect(boot).toBeVisible();
  const again = page.getByRole('button', { name: 'Повторить' });
  await expect(again).toBeHidden();
  await page.clock.fastForward(4_000);
  await expect(boot).toContainText('Загружаю…');
  await page.clock.fastForward(9_000);
  await expect(boot).toContainText('Сеть медленная');
  await page.clock.fastForward(15_000);
  await expect(again).toBeVisible();
  release();
  await page.clock.resume();
  await expect(page.getByRole('heading', { name: 'Сегодня', level: 1 })).toBeAttached();
  await expect(boot).toHaveCount(0);
});
