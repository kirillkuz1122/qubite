import type { Page } from '@playwright/test';

/**
 * Перейти в раздел. На ПК все разделы — в боковой панели; на телефоне в доке только Главная,
 * Сегодня и Planner, остальное — плитками на панели «Ещё» (D-866, D-945, D-1233).
 */
export async function goSection(page: Page, name: string) {
  const nav = page.getByRole('navigation', { name: 'Разделы' });
  await nav.waitFor();
  const direct = nav.getByRole('button', { name });
  if (await direct.count()) {
    await direct.first().click();
    return;
  }
  await nav.getByRole('button', { name: 'Ещё', exact: true }).click();
  const pad = page.getByRole('dialog', { name: 'Ещё' });
  await pad.getByRole('button', { name }).click();
  await pad.waitFor({ state: 'hidden' });
}
