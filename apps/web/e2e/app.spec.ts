import { expect, test, type Page } from '@playwright/test';
import { mockSync, type SyncMock } from './sync-mock';
import { mockDocs } from './docs-mock';
import { goSection } from './nav';

// Сервер синхронизации подделан: без него мысли просто ждали бы сети.
let server: SyncMock;
test.beforeEach(async ({ page }) => {
  server = await mockSync(page);
});

const pad = (n: number) => String(n).padStart(2, '0');
const today = () => {
  const d = new Date();
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
};

/* ПК — боковая панель и плавающая Command; телефон (360×780) — нижняя капля */
const isPhone = (page: Page) => (page.viewportSize()?.width ?? 1280) < 900;

async function go(page: Page, name: string) {
  await goSection(page, name);
}

async function openCommand(page: Page) {
  if (isPhone(page)) await page.getByRole('button', { name: 'Открыть Command' }).click();
  else await page.keyboard.press('Control+k');
  const input = page.getByRole('combobox', { name: 'Строка Command' });
  await expect(input).toBeFocused();
  return input;
}

test('все пять разделов открываются, адрес и заголовок меняются', async ({ page }) => {
  await page.goto('/today');
  const sections: [string, RegExp][] = [
    ['Входящие', /\/inbox$/],
    ['Planner', /\/planner$/],
    ['Docs', /\/docs$/],
    ['Настройки', /\/settings$/],
    ['Сегодня', /\/today$/],
  ];
  for (const [name, url] of sections) {
    await go(page, name);
    await expect(page).toHaveURL(url);
    await expect(page.getByRole('heading', { level: 1, name })).toBeAttached();
    await expect(page).toHaveTitle(`${name} · Qubite`);
  }
});

test('мысль из Command долетает во «Входящие»', async ({ page }) => {
  await page.goto('/today');
  const input = await openCommand(page);
  await input.fill('идея: бот для расписания');
  await expect(page.getByRole('status').filter({ hasText: 'Мысль' })).toContainText('Входящие');
  await input.press('Enter');
  // на телефоне строка после сохранения сама закрывается — проверяем результат во «Входящих»
  await go(page, 'Входящие');
  // на экране — не в спрятанной карточке под строкой, где та же строка лежит в «Недавнем»
  const screen = page.locator('.screen');
  await expect(screen.getByText('идея: бот для расписания', { exact: true })).toBeVisible();
  // Элик подсказывает разбор — тот же, что был в карточке
  await expect(screen.getByText('Элик: Мысль: бот для расписания')).toBeVisible();
});

test('чип над строкой говорит, что в ней пишут; команду «/д» человек не видит', async ({
  page,
}) => {
  await page.goto('/today');
  const input = await openCommand(page);
  const chip = page.getByRole('radio', { name: 'Дело', exact: true });
  await chip.click();
  await expect(chip).toHaveAttribute('aria-checked', 'true');
  await expect(input).toHaveValue('');
  await expect(input).toHaveAttribute('placeholder', 'Что сделать и когда');
  await expect(input).toBeFocused();
  await input.fill('полить цветы');
  await expect(page.getByRole('status').filter({ hasText: 'Дело' })).toContainText('Planner');
  // стёр текст и нажал ещё раз — чип снят
  await input.fill('');
  await input.press('Backspace');
  await expect(chip).toHaveAttribute('aria-checked', 'false');
  // а набранная руками команда сама становится чипом
  await input.pressSequentially('/м идея');
  await expect(page.getByRole('radio', { name: 'Мысль', exact: true })).toHaveAttribute(
    'aria-checked',
    'true',
  );
  await expect(input).toHaveValue('идея');
});

test('дело отмечается кольцом — счётчик и Planner видят это', async ({ page }) => {
  const day = today();
  server.addTask('Зарядка', { due_date: day, due_time: '07:30', status: 'done' });
  server.addTask('Алгебра: № 214–220', { due_date: day, due_time: '18:00' });
  server.addTask('Позвонить бабушке', { due_date: day });
  await page.goto('/today');
  await expect(page.getByText('1 из 3')).toBeVisible();
  const ring = page.getByRole('checkbox', { name: 'Готово: Позвонить бабушке' });
  await ring.click();
  await expect(ring).toHaveAttribute('aria-checked', 'true');
  await expect(page.getByText('2 из 3')).toBeVisible();
  await go(page, 'Planner');
  await expect(page.getByRole('checkbox', { name: 'Готово: Позвонить бабушке' })).toHaveAttribute(
    'aria-checked',
    'true',
  );
});

test('строка Docs открывает документ и возвращается в список', async ({ page }) => {
  const docs = await mockDocs(page, server);
  const id = docs.add('Дерево Фенвика', 'Частичные суммы');
  await page.goto('/docs');
  await page.getByRole('button', { name: /Дерево Фенвика/ }).click();
  const doc = page.getByRole('article', { name: 'Документ' });
  await expect(page).toHaveURL(new RegExp(`/docs/${id}$`));
  await expect(doc.getByRole('textbox', { name: 'Название документа' })).toHaveValue(
    'Дерево Фенвика',
  );
  await expect(doc.getByRole('textbox', { name: 'Текст документа' })).toContainText(
    'Частичные суммы',
  );
  await doc.getByRole('button', { name: 'К документам' }).click();
  await expect(doc).toBeHidden();
});

test('настройки: тема и форма точки меняются и запоминаются', async ({ page }) => {
  await page.goto('/settings');
  await page.getByRole('radio', { name: 'Светлая' }).click();
  await expect(page.locator('html')).toHaveAttribute('data-theme', 'light');
  await page.getByRole('switch', { name: 'Закрепить ползунки' }).click();
  await page.getByRole('slider', { name: 'Форма точки' }).fill('0');
  await expect(page.locator('html')).toHaveCSS('--q-round', '0');
  await page.reload();
  await expect(page.locator('html')).toHaveAttribute('data-theme', 'light');
  await expect(page.getByRole('slider', { name: 'Форма точки' })).toHaveValue('0');
});

test('помощника можно спрятать из шапки', async ({ page }) => {
  await page.goto('/settings');
  await expect(page.getByRole('img', { name: 'Фоти' })).toBeAttached();
  await page.getByRole('switch', { name: 'Фоти' }).click();
  await expect(page.getByRole('img', { name: 'Помощник спрятан' })).toBeAttached();
});

test('на странице нет горизонтальной прокрутки', async ({ page }) => {
  for (const path of ['/', '/today', '/inbox', '/planner', '/docs', '/settings']) {
    await page.goto(path);
    await page.waitForTimeout(300);
    const wide = await page.evaluate(
      () => document.documentElement.scrollWidth - document.documentElement.clientWidth,
    );
    expect(wide, path).toBeLessThanOrEqual(0);
  }
});

test('на невысоком широком экране боковая панель прокручивается, а низ с колокольчиком виден', async ({
  page,
}) => {
  test.skip(isPhone(page), 'на телефоне боковой панели нет');
  await page.setViewportSize({ width: 1280, height: 640 });
  await page.goto('/today');
  const foot = page.locator('.side-foot');
  await expect(foot).toBeVisible();
  const footBox = await foot.boundingBox();
  expect(footBox).not.toBeNull();
  expect(footBox!.y + footBox!.height).toBeLessThanOrEqual(640);
  await expect(foot.getByRole('button', { name: /Уведомления/ })).toBeVisible();

  const scroll = page.locator('.side-scroll');
  const scrollable = await scroll.evaluate((el) => el.scrollHeight > el.clientHeight);
  expect(scrollable).toBe(true);
  await scroll.evaluate((el) => {
    el.scrollTop = el.scrollHeight;
  });
  const last = scroll.getByRole('button', { name: 'Настройки' });
  await expect(last).toBeVisible();
  const lastBox = await last.boundingBox();
  expect(lastBox).not.toBeNull();
  expect(lastBox!.y + lastBox!.height).toBeLessThanOrEqual(footBox!.y + 1);
});
