import { expect, test } from '@playwright/test';
import { mockAuth, OWNER } from './auth-mock';
import { mockSync } from './sync-mock';

const SHOT_DIR = process.env.PHOTOS_SHOTS;

function mockSvg(bg: string, fg: string, label: string): Buffer {
  return Buffer.from(
    `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 400 300">` +
      `<rect width="400" height="300" fill="${bg}"/>` +
      `<circle cx="130" cy="110" r="46" fill="${fg}" opacity="0.85"/>` +
      `<path d="M0 240 L120 140 L230 220 L310 155 L400 235 L400 300 L0 300 Z" fill="${fg}" opacity="0.55"/>` +
      `<text x="20" y="280" fill="#ffffff" font-family="sans-serif" font-size="22">${label}</text>` +
      `</svg>`,
  );
}

interface MockPhoto {
  id: string;
  name: string;
  mime: string;
  size: number;
  starred: boolean;
  taken_at: string | null;
  modified_at: string;
  width: number;
  height: number;
  duration_ms: number | null;
  screenshot?: boolean;
}

test('Фото: лента по дням, фильтры, альбомы и просмотрщик без переполнения', async ({ page }) => {
  await mockSync(page);
  await mockAuth(page, { me: OWNER });

  const photos: MockPhoto[] = [
    {
      id: '11111111-1111-4111-8111-111111111111',
      name: 'IMG_20261230.jpg',
      mime: 'image/jpeg',
      size: 2_400_000,
      starred: true,
      taken_at: '2026-12-30T09:15:00Z',
      modified_at: '2026-12-30T09:15:00Z',
      width: 4032,
      height: 3024,
      duration_ms: null,
    },
    {
      id: '22222222-2222-4222-8222-222222222222',
      name: 'Screenshot_20261229.png',
      mime: 'image/png',
      size: 420_000,
      starred: false,
      taken_at: null,
      modified_at: '2026-12-29T14:20:00Z',
      width: 1080,
      height: 2400,
      duration_ms: null,
      screenshot: true,
    },
    {
      id: '33333333-3333-4333-8333-333333333333',
      name: 'VID_20261110.mp4',
      mime: 'video/mp4',
      size: 18_000_000,
      starred: false,
      taken_at: '2026-11-10T18:00:00Z',
      modified_at: '2026-11-10T18:00:00Z',
      width: 1920,
      height: 1080,
      duration_ms: 42_000,
    },
  ];

  const albums: Array<{
    id: string;
    title: string;
    itemIds: string[];
    created_at: string;
    updated_at: string;
  }> = [];

  const toDriveItem = (p: MockPhoto) => ({
    id: p.id,
    parent_id: null,
    kind: 'file',
    name: p.name,
    size: p.size,
    mime: p.mime,
    starred: p.starred,
    modified_at: p.modified_at,
    created_at: p.modified_at,
    trashed_at: null,
    shared: false,
    preview: 'ready',
    large: false,
    light: p.mime.startsWith('video/') ? 'ready' : 'none',
    width: p.width,
    height: p.height,
    duration_ms: p.duration_ms,
    taken_at: p.taken_at,
  });

  const toAlbumDto = (a: (typeof albums)[number]) => ({
    id: a.id,
    title: a.title,
    count: a.itemIds.length,
    cover_item_id: a.itemIds[0] ?? null,
    cover_preview: a.itemIds.length > 0 ? 'ready' : 'none',
    created_at: a.created_at,
    updated_at: a.updated_at,
  });

  await page.route('**/api/v1/photos/timeline**', (route) => {
    const url = new URL(route.request().url());
    const filter = url.searchParams.get('filter') ?? 'all';
    const album = url.searchParams.get('album');
    let list = [...photos];
    if (album) {
      const found = albums.find((a) => a.id === album);
      list = found ? list.filter((p) => found.itemIds.includes(p.id)) : [];
    }
    if (filter === 'camera') list = list.filter((p) => !p.screenshot);
    if (filter === 'screenshots') list = list.filter((p) => p.screenshot);
    if (filter === 'videos') list = list.filter((p) => p.mime.startsWith('video/'));
    if (filter === 'starred') list = list.filter((p) => p.starred);
    return route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({
        items: list.map(toDriveItem),
        next: null,
        total: list.length,
      }),
    });
  });

  await page.route('**/api/v1/photos/albums', (route) => {
    const method = route.request().method();
    if (method === 'GET') {
      return route.fulfill({
        status: 200,
        contentType: 'application/json',
        body: JSON.stringify({ items: albums.map(toAlbumDto) }),
      });
    }
    if (method === 'POST') {
      const body = route.request().postDataJSON() as { title: string; item_ids?: string[] };
      const now = '2026-12-30T10:00:00Z';
      const created = {
        id: `aaaaaaaa-aaaa-4aaa-8aaa-00000000000${albums.length + 1}`,
        title: body.title,
        itemIds: body.item_ids ?? [],
        created_at: now,
        updated_at: now,
      };
      albums.unshift(created);
      return route.fulfill({
        status: 201,
        contentType: 'application/json',
        body: JSON.stringify(toAlbumDto(created)),
      });
    }
    return route.fallback();
  });

  await page.route('**/api/v1/drive/items/*/picture**', (route) => {
    const url = route.request().url();
    const svg = url.includes(photos[0]!.id)
      ? mockSvg('#25465e', '#f28b30', 'Закат')
      : url.includes(photos[1]!.id)
        ? mockSvg('#2b3342', '#7db3f5', 'Скрин')
        : mockSvg('#3b2c4a', '#e383b6', 'Видео');
    return route.fulfill({ status: 200, contentType: 'image/svg+xml', body: svg });
  });
  await page.route('**/api/v1/drive/items/*/content**', (route) =>
    route.fulfill({
      status: 200,
      contentType: 'image/svg+xml',
      body: mockSvg('#25465e', '#f28b30', 'Закат'),
    }),
  );
  await page.route('**/api/v1/drive/uploads', (route) =>
    route.fulfill({
      status: 200,
      contentType: 'application/json',
      body: JSON.stringify({ items: [] }),
    }),
  );

  if (SHOT_DIR && (page.viewportSize()?.width ?? 0) > 500)
    await page.setViewportSize({ width: 1440, height: 900 });
  await page.goto('/photos');
  const screen = page.locator('[data-obj="photos-screen"]');
  await expect(screen).toBeVisible();

  // Видим все 3 снимка, разделённые по месяцам (Декабрь и Ноябрь) + бейдж длительности видео 0:42.
  await expect(screen.locator('.photo-tile')).toHaveCount(3);
  await expect(screen.getByText('0:42')).toBeVisible();

  if (SHOT_DIR) {
    const w = page.viewportSize()?.width ?? 1440;
    const tag = w < 500 ? 'phone' : 'desktop';
    for (const theme of ['dark', 'light'] as const) {
      await page.evaluate((t) => {
        localStorage.setItem('qubite.look.v1', JSON.stringify({ theme: t }));
      }, theme);
      await page.reload();
      await expect(page.locator('[data-obj="photos-screen"] .photo-tile')).toHaveCount(3);
      await page.waitForTimeout(350);
      await page.screenshot({ path: `${SHOT_DIR}/photos-${tag}-${theme}.png` });
    }
  }

  // Фильтры: Скрины -> 1, Видео -> 1, Избранное -> 1, Все -> 3.
  await screen.getByRole('radio', { name: 'Скрины' }).click();
  await expect(screen.locator('.photo-tile')).toHaveCount(1);
  await screen.getByRole('radio', { name: 'Видео' }).click();
  await expect(screen.locator('.photo-tile')).toHaveCount(1);
  await screen.getByRole('radio', { name: 'Избранное' }).click();
  await expect(screen.locator('.photo-tile')).toHaveCount(1);
  await screen.getByRole('radio', { name: 'Все' }).click();
  await expect(screen.locator('.photo-tile')).toHaveCount(3);

  // pointerup и следующий click не должны отменить долгое нажатие.
  const tile = screen.locator('.photo-tile').first();
  await tile.locator('.photo-tile-open').click({ delay: 550, position: { x: 60, y: 60 } });
  await expect(tile.locator('.photo-tile-check')).toHaveAttribute('aria-pressed', 'true');
  await page.goBack();
  await expect(screen.locator('.photo-tile')).toHaveCount(1);
  await expect(screen.locator('[data-obj="photos-selection"]')).toBeHidden();
  await page.goForward();
  await expect(screen.locator('.photo-tile')).toHaveCount(3);

  // Выбираем фото и создаём альбом через окно «В альбом».
  await screen
    .locator(`[data-photo-id="${photos[0]!.id}"] button.photo-tile-check`)
    .click({ force: true });
  await expect(screen.locator('[data-obj="photos-selection"]')).toBeVisible();
  await screen.getByRole('button', { name: 'В альбом' }).click();
  const dialog = page.getByRole('dialog');
  await expect(dialog).toBeVisible();
  await dialog.getByLabel('Название нового альбома').fill('Поездка 2026');
  await dialog.getByRole('button', { name: 'Создать и добавить' }).click();
  await expect(dialog).toBeHidden();

  // Переходим во вкладку «Альбомы», открываем созданный альбом и видим там 1 фото.
  await screen.getByRole('radio', { name: 'Альбомы' }).click();
  await expect(screen.getByText('Поездка 2026')).toBeVisible();
  await screen.getByText('Поездка 2026').click();
  await expect(screen.locator('[data-obj="photos-album-head"]')).toContainText('Поездка 2026');
  await expect(screen.locator('.photo-tile')).toHaveCount(1);

  // Открываем просмотрщик, проверяем кнопки и закрываем Esc.
  await screen.locator('.photo-tile-open').first().click();
  await expect(page.getByRole('button', { name: 'Убрать из избранного' })).toBeVisible();
  await page.keyboard.press('Escape');
  await expect(page.getByRole('button', { name: 'Убрать из избранного' })).toBeHidden();

  // Нет горизонтального переполнения на 360px и на ПК.
  const overflow = await page.evaluate(
    () => document.documentElement.scrollWidth > window.innerWidth + 1,
  );
  expect(overflow).toBe(false);

  // Ссылка на фото за пределами первой страницы.
  const extra = { ...photos[0]!, id: '44444444-4444-4444-8444-444444444444' };
  await page.route('**/api/v1/drive/items/' + extra.id, (route) =>
    route.fulfill({ json: { item: toDriveItem(extra) } }),
  );
  await page.goto('/photos?item=' + extra.id);
  await expect(page.getByRole('button', { name: 'Убрать из избранного' })).toBeVisible();
});
