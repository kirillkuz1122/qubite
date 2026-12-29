/**
 * «Диск» (DRIVE-001): сквозная проверка на поддельном сервере — путь Кирилла целиком,
 * обрыв загрузки с продолжением, недоступное хранилище и пустой Диск.
 * Снимки — в docs/design/screens/DRIVE-001 (как у INK-005).
 */
import { expect, test, type Locator, type Page, type Request } from '@playwright/test';
import { mkdir, mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { mockAuth, OWNER } from './auth-mock';
import { mockDrive, type DriveItem, type DriveMockOptions } from './drive-mock';
import { goSection } from './nav';

test.describe.configure({ timeout: 120_000 });

const SHOTS = resolve(import.meta.dirname, '../../../docs/design/screens/DRIVE-001');
type Theme = 'light' | 'dark';
type DriveProject = 'firefox' | 'firefox-mobile' | 'chromium';
// Вся сетка 2 ширины × 2 темы × 3 проекта (включая firefox-mobile с тем же движком Firefox)
// гоняла тяжёлый путь 12 раз. Раскладываем все 4 пары (ширина × тема) без повторов, сохраняя
// проверку в обоих браузерах (D-134), на ПК 1440 px, телефоне 360 px и в обеих темах.
const MATRIX: ReadonlyArray<{ width: 1440 | 360; theme: Theme; project: DriveProject }> = [
  { width: 1440, theme: 'light', project: 'firefox' },
  { width: 360, theme: 'dark', project: 'firefox-mobile' },
  { width: 1440, theme: 'dark', project: 'chromium' },
  { width: 360, theme: 'light', project: 'chromium' },
];
const GUEST_WIDTHS = [1440, 360] as const;
const TAKE_SHOTS = process.env.DRIVE_SHOTS === '1';

const escapeRe = (value: string) => value.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');

/** Адрес файла у гостя: путь тот же; у ссылки без пароля сервер тоже отдаёт пропуск в адресе. */
const guestContentRe = (token: string, id: string) =>
  new RegExp(
    `^/api/drive-link/${escapeRe(token)}/items/${escapeRe(id)}/content(?:\\?pass=[^&]+)?$`,
  );

/** Карточка с точным именем: «Лето» не должна находить «Лето_2026_фото.jpg». */
const card = (page: Page, name: string) =>
  page.locator('.drive-item').filter({
    has: page.locator('.drive-name', {
      hasText: new RegExp(`^\\s*${escapeRe(name)}\\s*$`),
    }),
  });

/** Картинка для загрузки: настоящий PNG, снятый со страницы с SVG (как draw() в ink-share.spec.ts). */
async function drawPicture(page: Page): Promise<Buffer> {
  await page.setContent(
    `<body style="margin:0"><svg xmlns="http://www.w3.org/2000/svg" width="320" height="240" viewBox="0 0 640 480">
      <defs><linearGradient id="sky" x1="0" y1="0" x2="0" y2="1">
        <stop offset="0" stop-color="#cfe8f7"/><stop offset="0.7" stop-color="#ffe0b0"/>
      </linearGradient></defs>
      <rect width="640" height="480" fill="url(#sky)"/>
      <circle cx="470" cy="130" r="58" fill="#fff0b8"/>
      <path d="M0 330 L150 220 L270 310 L400 200 L550 320 L640 250 L640 480 L0 480 Z" fill="#7fa3ba"/>
      <path d="M0 390 L190 295 L340 375 L480 305 L640 385 L640 480 L0 480 Z" fill="#41637f"/>
    </svg></body>`,
  );
  return page.locator('svg').screenshot();
}

interface SetupOptions {
  width: number;
  height: number;
  theme: Theme;
  drive?: DriveMockOptions;
}

/** Вход владельца, поддельный Диск, тема и перехват копирования ссылки. */
async function setup(page: Page, options: SetupOptions) {
  await page.setViewportSize({ width: options.width, height: options.height });
  await page.addInitScript((theme) => {
    localStorage.setItem('qubite.look.v1', JSON.stringify({ theme, motion: 'full' }));
    const view = window as unknown as { __copied?: string[] };
    view.__copied = [];
    Object.defineProperty(navigator, 'clipboard', {
      configurable: true,
      value: {
        writeText: async (text: string) => {
          view.__copied?.push(text);
        },
      },
    });
  }, options.theme);
  const auth = await mockAuth(page, { me: OWNER });
  const drive = await mockDrive(page, options.drive ?? {});
  return { auth, drive };
}

async function fits(page: Page) {
  await expect
    .poll(() => page.evaluate(() => document.documentElement.scrollWidth <= innerWidth))
    .toBe(true);
}

async function fitsScreen(page: Page, selector = '.drive-screen') {
  await fits(page);
  await expect
    .poll(() =>
      page
        .locator(selector)
        .first()
        .evaluate((el) => el.scrollWidth <= el.clientWidth + 1),
    )
    .toBe(true);
}

async function takeShot(page: Page, project: string, name: string, width: number, theme: Theme) {
  if (!TAKE_SHOTS) return;
  // Убираем курсор с карточек, чтобы на снимке не было случайной подсветки.
  await page.mouse.move(4, 4);
  await page.waitForTimeout(500);
  await page.screenshot({
    path: join(SHOTS, `${project}-${name}-${width}-${theme}.png`),
  });
}

type ChosenFile = { name: string; mimeType: string; buffer: Buffer };

/** Открыть меню «Добавить», нажать «Загрузить файлы» или «Загрузить папку» и выбрать. */
async function upload(
  page: Page,
  label: 'Загрузить файлы' | 'Загрузить папку',
  files: ChosenFile[] | string,
) {
  await page.getByRole('button', { name: 'Добавить' }).click();
  const [chooser] = await Promise.all([
    page.waitForEvent('filechooser'),
    page.getByRole('menu', { name: 'Добавить' }).getByRole('menuitem', { name: label }).click(),
  ]);
  await chooser.setFiles(files);
}

/** Свайп пальцем: обычные PointerEvent'ы, работают и в Firefox, и в Chromium. */
async function swipe(
  page: Page,
  from: { x: number; y: number },
  to: { x: number; y: number },
  steps = 10,
  pause = 12,
) {
  await page.evaluate(
    async ({ start, end, count, delay }) => {
      const wait = (ms: number) => new Promise((done) => setTimeout(done, ms));
      const target = document.elementFromPoint(start.x, start.y) ?? document.body;
      const send = (type: string, x: number, y: number) =>
        target.dispatchEvent(
          new PointerEvent(type, {
            bubbles: true,
            cancelable: true,
            pointerId: 11,
            pointerType: 'touch',
            isPrimary: true,
            button: 0,
            clientX: x,
            clientY: y,
          }),
        );
      send('pointerdown', start.x, start.y);
      for (let i = 1; i <= count; i++) {
        await wait(delay);
        send(
          'pointermove',
          start.x + ((end.x - start.x) * i) / count,
          start.y + ((end.y - start.y) * i) / count,
        );
      }
      await wait(delay);
      send('pointerup', end.x, end.y);
    },
    { start: from, end: to, count: steps, delay: pause },
  );
}

for (const { width, theme, project } of MATRIX) {
  const height = width === 360 ? 780 : 900;
  const tag = `${width}px, ${theme}`;

  test(`путь Кирилла целиком — ${tag}`, async ({ page, browserName }, info) => {
    test.skip(!TAKE_SHOTS && info.project.name !== project, 'эта пара идёт в другом проекте');
    // Тяжёлому сценарию Firefox нужно больше 120 с на весь путь; Chromium проходит вдвое быстрее.
    test.setTimeout(240_000);
    if (TAKE_SHOTS) await mkdir(SHOTS, { recursive: true });
    const { auth, drive } = await setup(page, { width, height, theme });
    const temp = await mkdtemp(join(tmpdir(), 'qubite-drive-e2e-'));
    try {
      const photoBytes = await drawPicture(page);
      const folderDir = join(temp, 'Поездка');
      await mkdir(folderDir);
      await writeFile(join(folderDir, 'вид из окна.png'), photoBytes);
      await writeFile(join(folderDir, 'поездка.txt'), 'План поездки: море, горы, друзья.');
      const archiveBytes = Buffer.alloc(5 * 1024 * 1024, 7);

      // Открыть «Диск» из меню.
      await page.goto('/home');
      await goSection(page, 'Диск');
      await expect(page).toHaveURL(/\/drive$/);
      await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
      await expect(page.getByRole('region', { name: 'Диск' })).toBeVisible();
      await expect(card(page, 'Лето')).toBeVisible();
      await expect(card(page, 'Заметки.txt')).toBeVisible();
      // Длинное имя на карточке сокращено в середине: расширение видно и всё внутри карточки.
      const longCard = card(
        page,
        'Очень длинное имя файла, которое никак не помещается в две строки на телефоне и должно аккуратно переноситься, сохраняя расширение.txt',
      );
      const longName = longCard.locator('.drive-name');
      await expect(longName).toHaveAttribute('data-short', /….*\.txt$/);
      await expect
        .poll(async () => {
          const nameBox = await longName.boundingBox();
          const longBox = await longCard.boundingBox();
          if (!nameBox || !longBox) return false;
          const overflow = await longName.evaluate((el) => el.scrollHeight - el.clientHeight);
          return (
            nameBox.x >= longBox.x - 1 &&
            nameBox.x + nameBox.width <= longBox.x + longBox.width + 1 &&
            nameBox.y + nameBox.height <= longBox.y + longBox.height + 1 &&
            overflow < 2
          );
        })
        .toBe(true);
      await expect(page.getByRole('radio', { name: 'Файлы' })).toHaveAttribute(
        'aria-checked',
        'true',
      );
      await expect(page.getByText(/^Занято .* из /)).toBeVisible();
      await fitsScreen(page);
      await takeShot(page, info.project.name, 'list', width, theme);

      // Два файла: большой архив и заметка. Пока идёт загрузка — снимок плашки.
      drive.chunkDelay(1200);
      await upload(page, 'Загрузить файлы', [
        { name: 'Архив_поездки.zip', mimeType: 'application/zip', buffer: archiveBytes },
        {
          name: 'Заметка с телефона.txt',
          mimeType: 'text/plain',
          buffer: Buffer.from('Купить билеты и зарядить камеру.'),
        },
      ]);
      await expect(page.locator('.drive-uploads')).toBeVisible();
      await page.locator('.drive-uploads-open').click();
      await expect(page.locator('.drive-uploads-row')).toHaveCount(2);
      await expect(page.locator('.drive-uploads-title')).toContainText(/[1-9]\d? %/);
      await fits(page);
      await takeShot(page, info.project.name, 'uploads', width, theme);
      drive.chunkDelay(0);
      await expect(card(page, 'Архив_поездки.zip')).toBeVisible({ timeout: 20_000 });
      await expect(card(page, 'Заметка с телефона.txt')).toBeVisible();
      await expect(page.locator('.drive-uploads')).toHaveCount(0, { timeout: 10_000 });

      // Папка «Поездка» с картинкой и заметкой.
      await upload(page, 'Загрузить папку', folderDir);
      await expect(card(page, 'Поездка')).toBeVisible({ timeout: 20_000 });
      await expect(page.locator('.drive-uploads')).toHaveCount(0, { timeout: 10_000 });
      const folder = drive.find('Поездка')!;
      expect(folder.kind).toBe('folder');
      const photo = drive.find('вид из окна.png')!;
      expect(photo.parent_id).toBe(folder.id);
      // У загруженной картинки ещё нет превью — как будто медиаслужба его сделала.
      photo.preview = 'ready';
      photo.large = false;
      photo.width = 640;
      photo.height = 480;
      drive.addFile('вид из окна.webm', folder.id, {
        preview: 'ready',
        light: 'ready',
        width: 320,
        height: 240,
        duration_ms: 3000,
      });

      // Зайти в папку.
      await card(page, 'Поездка').locator('.drive-card').click();
      await expect(page).toHaveURL(new RegExp(`/drive/${folder.id}$`));
      await expect(page.locator('.drive-crumb-current')).toHaveText('Поездка');
      await expect(page.locator('.drive-item')).toHaveCount(3);
      await expect(card(page, 'вид из окна.png').locator('img.drive-thumb')).toBeVisible();
      await fitsScreen(page);
      await takeShot(page, info.project.name, 'folder', width, theme);

      // Картинка в просмотре и снимок.
      await card(page, 'вид из окна.png').locator('.drive-card').click();
      const pictureDialog = page.getByRole('dialog', { name: 'вид из окна.png' });
      await expect(pictureDialog).toBeVisible();
      await expect(pictureDialog.locator('.drive-viewer-count')).toHaveText('1 из 3');
      const image = pictureDialog.locator('img.drive-viewer-image');
      await expect
        .poll(() => image.evaluate((el) => (el instanceof HTMLImageElement ? el.naturalWidth : 0)))
        .toBeGreaterThan(0);
      await expect(pictureDialog.getByRole('link', { name: 'Скачать' })).toHaveAttribute(
        'href',
        new RegExp(`/api/v1/drive/items/${photo.id}/content\\?download=true$`),
      );
      await fitsScreen(page, '.drive-viewer');
      await takeShot(page, info.project.name, 'viewer', width, theme);

      // Перелистнуть на видео: стрелка на ПК, свайп на телефоне.
      if (width === 360) {
        await swipe(page, { x: 320, y: 400 }, { x: 40, y: 400 });
      } else {
        await page.keyboard.press('ArrowRight');
      }
      const videoDialog = page.getByRole('dialog', { name: 'вид из окна.webm' });
      await expect(videoDialog).toBeVisible();
      await expect(videoDialog.locator('.drive-viewer-count')).toHaveText('2 из 3');
      const video = videoDialog.locator('video.drive-viewer-video');
      await expect(video).toHaveAttribute('controls', '');
      const videoItem = drive.find('вид из окна.webm')!;
      await expect(video).toHaveAttribute(
        'src',
        new RegExp(`/api/v1/drive/items/${videoItem.id}/light$`),
      );
      await expect
        .poll(
          () =>
            video.evaluate(
              (el) =>
                el instanceof HTMLVideoElement &&
                el.readyState >= 1 &&
                Number.isFinite(el.duration) &&
                el.duration > 0,
            ),
          { timeout: 15_000 },
        )
        .toBe(true);
      // Обратно на картинку и закрыть.
      await page.keyboard.press('ArrowLeft');
      await expect(page.getByRole('dialog', { name: 'вид из окна.png' })).toBeVisible();
      await page.keyboard.press('Escape');
      await expect(page.getByRole('dialog')).toHaveCount(0);
      await expect(page).toHaveURL(new RegExp(`/drive/${folder.id}$`));
      await expect(page.locator('.drive-item')).toHaveCount(3);

      // Вернуться в корень.
      const crumbs = page.getByRole('navigation', { name: 'Путь' });
      const rootCrumb = crumbs.getByRole('button', { name: 'Диск' });
      if (await rootCrumb.count()) await rootCrumb.click();
      else await crumbs.getByRole('button', { name: 'На уровень выше' }).click();
      await expect(page).toHaveURL(/\/drive$/);
      await expect(card(page, 'Заметка с телефона.txt')).toBeVisible();

      // PDF: на ПК — рамка со своего адреса, на телефоне — первая страница и «Открыть».
      const pdf = drive.find('Учебник_по_физике.pdf')!;
      await card(page, 'Учебник_по_физике.pdf').locator('.drive-card').click();
      const pdfDialog = page.getByRole('dialog', { name: 'Учебник_по_физике.pdf' });
      await expect(pdfDialog).toBeVisible();
      if (width === 1440) {
        const frame = pdfDialog.locator('iframe.drive-viewer-pdf');
        await expect(frame).toBeVisible();
        await expect(frame).toHaveAttribute('src', `/api/v1/drive/items/${pdf.id}/content`);
        const got = await page.evaluate(async (url) => {
          const response = await fetch(url);
          const bytes = new Uint8Array(await response.arrayBuffer());
          return {
            ok: response.ok,
            type: response.headers.get('content-type'),
            head: new TextDecoder().decode(bytes.slice(0, 5)),
          };
        }, `/api/v1/drive/items/${pdf.id}/content`);
        expect(got.ok).toBe(true);
        expect(got.type).toContain('application/pdf');
        expect(got.head).toBe('%PDF-');
      } else {
        const pageView = pdfDialog.locator('.drive-viewer-pdf-phone');
        await expect(pageView).toBeVisible();
        const pageImage = pageView.locator('img[alt="Первая страница"]');
        await expect(pageImage).toBeVisible();
        await expect
          .poll(() =>
            pageImage.evaluate((el) => (el instanceof HTMLImageElement ? el.naturalWidth : 0)),
          )
          .toBeGreaterThan(0);
        await expect(pageView.getByRole('link', { name: 'Открыть' })).toHaveAttribute(
          'href',
          `/api/v1/drive/items/${pdf.id}/content`,
        );
      }
      await page.keyboard.press('Escape');
      await expect(pdfDialog).toBeHidden();

      // Переименовать.
      await card(page, 'Заметка с телефона.txt').locator('.drive-more button').click();
      await page.getByRole('menuitem', { name: 'Переименовать' }).click();
      const rename = page.getByRole('dialog', { name: 'Переименовать' });
      await expect(rename).toBeVisible();
      await rename.getByLabel('Новое имя').fill('Список дел.txt');
      await rename.getByRole('button', { name: 'Сохранить' }).click();
      await expect(rename).toBeHidden();
      await expect(card(page, 'Список дел.txt')).toBeVisible();
      await expect(card(page, 'Заметка с телефона.txt')).toHaveCount(0);
      expect(drive.find('Список дел.txt')?.name).toBe('Список дел.txt');

      // Переложить в папку «Поездка».
      await card(page, 'Список дел.txt').locator('.drive-more button').click();
      await page.getByRole('menuitem', { name: 'Переложить' }).click();
      const move = page.getByRole('dialog', { name: 'Переложить' });
      await expect(move).toBeVisible();
      await move.locator('.drive-pick-row').filter({ hasText: 'Поездка' }).click();
      await expect(move.locator('.drive-crumb-current')).toHaveText('Поездка');
      await move.getByRole('button', { name: 'Переложить сюда' }).click();
      await expect(move).toBeHidden();
      await expect(page.locator('.q-toast')).toContainText('«Список дел.txt» переложено');
      await expect(card(page, 'Список дел.txt')).toHaveCount(0);
      expect(drive.find('Список дел.txt')?.parent_id).toBe(folder.id);

      // В корзину и откатить.
      await card(page, 'Архив_поездки.zip').locator('.drive-more button').click();
      await page.getByRole('menuitem', { name: 'В корзину' }).click();
      await expect(page.locator('.q-toast')).toContainText('«Архив_поездки.zip» в корзине');
      await expect(card(page, 'Архив_поездки.zip')).toHaveCount(0);
      expect(drive.find('Архив_поездки.zip')?.trashed_at).not.toBeNull();
      await page.getByRole('button', { name: 'Откатить' }).click();
      await expect(page.locator('.q-toast')).toContainText('Вернули');
      await expect(card(page, 'Архив_поездки.zip')).toBeVisible();
      expect(drive.find('Архив_поездки.zip')?.trashed_at).toBeNull();

      // Поиск находит файл во вложенной папке.
      const search = page.getByRole('searchbox', { name: 'Поиск' });
      await search.fill('вид из окна');
      await expect(page).toHaveURL(/[?&]q=/);
      await expect(card(page, 'вид из окна.png')).toBeVisible();
      await expect(card(page, 'вид из окна.webm')).toBeVisible();
      await expect(card(page, 'Заметки.txt')).toHaveCount(0);

      // Прежнее сообщение «Вернули» исчезает — на снимке окна его быть не должно.
      await expect(page.locator('.q-toast')).toHaveCount(0, { timeout: 10_000 });

      // Ссылка с паролем на картинку.
      await card(page, 'вид из окна.png').locator('.drive-more button').click();
      await page.getByRole('menuitem', { name: 'Поделиться' }).click();
      const share = page.getByRole('dialog', { name: 'Поделиться' });
      await expect(share).toBeVisible();
      await expect(share.getByRole('radio', { name: 'Неделя' })).toHaveAttribute(
        'aria-checked',
        'true',
      );
      await share.getByRole('switch', { name: 'Пароль' }).click();
      await expect(share.getByRole('switch', { name: 'Пароль' })).toHaveAttribute(
        'aria-checked',
        'true',
      );
      await share.getByLabel('Пароль ссылки').fill('море2026');
      await fits(page);
      await takeShot(page, info.project.name, 'share-pass', width, theme);
      await share.getByRole('button', { name: 'Сделать ссылку' }).click();
      const toast = page.locator('.q-toast').filter({ hasText: 'Ссылка скопирована' });
      await expect(toast).toBeVisible();
      expect(
        await toast.evaluate((el) => {
          const rect = el.getBoundingClientRect();
          const top = document.elementFromPoint(
            rect.left + rect.width / 2,
            rect.top + rect.height / 2,
          );
          return top !== null && el.contains(top);
        }),
      ).toBe(true);
      await expect.poll(() => drive.links.length).toBe(1);
      const link = drive.links[0]!;
      expect(link.has_password).toBe(true);
      expect(link.item_id).toBe(photo.id);
      expect(link.expires_at).not.toBeNull();
      // Скопировалось — поле с адресом не нужно: ссылка уже стоит в списке.
      await expect(share.getByLabel('Скопируйте ссылку отсюда')).toHaveCount(0);
      const copied = await page.evaluate(() => ({
        origin: location.origin,
        list: (window as unknown as { __copied?: string[] }).__copied ?? [],
      }));
      expect(copied.list.at(-1)).toBe(`${copied.origin}/d/${link.token}`);
      const linksList = share.getByRole('list', { name: 'Действующие ссылки' });
      await expect(linksList).toContainText(`/d/${link.token}`);
      await expect(linksList).toContainText('с паролем');
      await expect(linksList).toContainText('открыли 0 · скачали 0');
      await fits(page);
      await takeShot(page, info.project.name, 'share', width, theme);
      await page.keyboard.press('Escape');
      await expect(share).toBeHidden();
      await expect(card(page, 'вид из окна.png').locator('.drive-link-badge')).toBeVisible();

      // Вкладка «Ссылки»: у ссылки видны имя, адрес, срок и счётчики.
      await page.getByRole('radio', { name: 'Ссылки' }).click();
      const linksTab = page.getByRole('list', { name: 'Действующие ссылки' });
      await expect(linksTab).toContainText('вид из окна.png');
      await expect(linksTab).toContainText(`/d/${link.token}`);
      await expect(linksTab).toContainText('с паролем');
      await expect(linksTab).toContainText('открыли 0 · скачали 0');

      // Гость: без входа, пароль, картинка, скачивание.
      auth.me = null;
      await page.context().clearCookies();
      await page.goto(`/d/${link.token}`);
      await expect(
        page.getByText('Закрыто паролем. Его знает тот, кто прислал ссылку.'),
      ).toBeVisible();
      const password = page.getByLabel('Пароль', { exact: true });
      await password.fill('неверно');
      await page.getByRole('button', { name: 'Открыть' }).click();
      await expect(page.locator('.q-field-note')).toHaveText('Пароль не подошёл');
      await password.fill('море2026');
      await page.getByRole('button', { name: 'Открыть' }).click();
      await expect(page.getByRole('heading', { level: 1, name: 'вид из окна.png' })).toBeVisible();
      await expect(page.getByRole('navigation', { name: 'Разделы' })).toHaveCount(0);
      const guestImage = page.locator('img.drive-shared-image');
      await expect(guestImage).toHaveAttribute('alt', 'вид из окна.png');
      await expect
        .poll(() =>
          guestImage.evaluate((el) => (el instanceof HTMLImageElement ? el.naturalWidth : 0)),
        )
        .toBeGreaterThan(0);
      expect(link.opened).toBe(1);
      await fitsScreen(page, '.drive-shared');
      await takeShot(page, info.project.name, 'guest', width, theme);

      const downloadLink = page.getByRole('link', { name: 'Скачать' });
      await expect(downloadLink).toBeVisible();
      const [download] = await Promise.all([page.waitForEvent('download'), downloadLink.click()]);
      expect(download.suggestedFilename()).toBe('вид из окна.png');
      expect(download.url()).toContain(`/api/drive-link/${link.token}/items/${photo.id}/content`);
      expect(download.url()).toContain('download=true');
      if (browserName === 'chromium') {
        // Chromium не пропускает клик по <a download> через поддельный сервер:
        // событие download есть, а байты того же адреса проверяем запросом со страницы.
        const got = await page.evaluate(async (url) => {
          const response = await fetch(url);
          const bytes = new Uint8Array(await response.arrayBuffer());
          return { ok: response.ok, length: bytes.length, head: Array.from(bytes.slice(0, 8)) };
        }, download.url());
        expect(got.ok).toBe(true);
        expect(got.length).toBe(photoBytes.length);
        expect(got.head).toEqual(Array.from(photoBytes.subarray(0, 8)));
      } else {
        expect(await download.failure()).toBeNull();
        const file = await download.path();
        expect(file).not.toBeNull();
        const bytes = await readFile(file!);
        expect(bytes.length).toBe(photoBytes.length);
        expect(bytes.equals(photoBytes)).toBe(true);
      }
      await expect.poll(() => link.downloads).toBe(1);

      // Гость открывает по ссылке PDF: на ПК — рамка, на телефоне — первая страница и «Открыть».
      const pdfLink = drive.addLink(pdf.id);
      await page.goto(`/d/${pdfLink.token}`);
      await expect(
        page.getByRole('heading', { level: 1, name: 'Учебник_по_физике.pdf' }),
      ).toBeVisible();
      if (width === 1440) {
        const frame = page.locator('iframe.drive-shared-pdf');
        await expect(frame).toBeVisible();
        const frameSrc = (await frame.getAttribute('src')) ?? '';
        expect(frameSrc).toMatch(guestContentRe(pdfLink.token, pdf.id));
        const got = await page.evaluate(async (url) => {
          const response = await fetch(url);
          const bytes = new Uint8Array(await response.arrayBuffer());
          return {
            ok: response.ok,
            type: response.headers.get('content-type'),
            head: new TextDecoder().decode(bytes.slice(0, 5)),
          };
        }, frameSrc);
        expect(got.ok).toBe(true);
        expect(got.type).toContain('application/pdf');
        expect(got.head).toBe('%PDF-');
      } else {
        const pageView = page.locator('.drive-shared-pdf-page');
        await expect(pageView).toBeVisible();
        const pageImage = pageView.locator('img[alt="Первая страница"]');
        await expect(pageImage).toBeVisible();
        await expect
          .poll(() =>
            pageImage.evaluate((el) => (el instanceof HTMLImageElement ? el.naturalWidth : 0)),
          )
          .toBeGreaterThan(0);
        await expect(page.getByRole('link', { name: 'Открыть' })).toHaveAttribute(
          'href',
          guestContentRe(pdfLink.token, pdf.id),
        );
      }
      await fitsScreen(page, '.drive-shared');

      // Ссылка на папку без пароля: заход в подпапку — не второе открытие.
      const folderLink = drive.addLink('Лето');
      const leto = drive.find('Лето')!;
      const sub = drive.items.find((item) => item.parent_id === leto.id && item.kind === 'folder')!;
      await page.goto(`/d/${folderLink.token}`);
      await expect(page.getByRole('heading', { level: 1, name: 'Лето' })).toBeVisible();
      await expect(card(page, '2026')).toBeVisible();
      expect(folderLink.opened).toBe(1);
      await card(page, '2026').locator('.drive-card').click();
      await expect(page).toHaveURL(
        new RegExp(`/d/${escapeRe(folderLink.token)}\\?folder=${escapeRe(sub.id)}$`),
      );
      await expect(page.locator('.drive-shared-crumb-current')).toHaveText('2026');
      await expect(card(page, 'Лето_2026_заметки.txt')).toBeVisible();
      expect(folderLink.opened).toBe(1);
      await fitsScreen(page, '.drive-shared');
    } finally {
      await rm(temp, { recursive: true, force: true });
    }
  });
}

// Крайние случаи — на экране 360 px и на ПК 1440 px в обеих темах.
for (const { width, theme, project } of MATRIX) {
  const height = width === 360 ? 780 : 900;
  const tag = `${width}px, ${theme}`;

  test(`обрыв загрузки и продолжение — ${tag}`, async ({ page }, info) => {
    test.skip(info.project.name !== project, 'эта пара идёт в другом проекте');
    const { drive } = await setup(page, { width, height, theme, drive: { empty: true } });
    const temp = await mkdtemp(join(tmpdir(), 'qubite-drive-e2e-'));
    try {
      const name = 'большое_видео.mp4';
      const bytes = Buffer.alloc(5 * 1024 * 1024, 11);
      const filePath = join(temp, name);
      await writeFile(filePath, bytes);
      drive.chunkDelay(1200);

      await page.goto('/drive');
      await expect(page.getByText('Здесь пока пусто')).toBeVisible();
      await upload(page, 'Загрузить файлы', filePath);
      await expect(page.locator('.drive-uploads')).toBeVisible();
      await page.locator('.drive-uploads-open').click();
      await expect
        .poll(() => drive.uploads.find((one) => one.name === name)?.offset, { timeout: 15_000 })
        .toBe(1024 * 1024);
      const uploadId = drive.uploads.find((one) => one.name === name)!.id;

      // Перезагрузили страницу посреди загрузки — файл ждёт того же выбора.
      await page.reload();
      const pending = page.locator('.drive-uploads-pending-card');
      await expect(pending).toBeVisible({ timeout: 10_000 });
      await expect(pending).toContainText(`Не закончено: ${name}`);
      await expect(pending).toContainText('Выберите тот же файл, и загрузка продолжится');

      // Тот же файл — та же загрузка идёт дальше с места обрыва, а не с нуля.
      const puts: number[] = [];
      const watch = (request: Request) => {
        if (request.method() !== 'PUT') return;
        const url = new URL(request.url());
        if (url.pathname !== `/api/v1/drive/uploads/${uploadId}`) return;
        const offset = Number(url.searchParams.get('offset'));
        if (Number.isFinite(offset)) puts.push(offset);
      };
      page.on('request', watch);
      drive.chunkDelay(0);
      const [again] = await Promise.all([
        page.waitForEvent('filechooser'),
        pending.getByRole('button', { name: 'Выбрать файл', exact: true }).click(),
      ]);
      await again.setFiles(filePath);
      await expect(card(page, name)).toBeVisible({ timeout: 20_000 });
      page.off('request', watch);
      // Первый кусок после выбора идёт не с нуля: сервер уже принял часть байтов (пока
      // страница перезагружалась, мог доехать и кусок, начатый до перезагрузки).
      // Та же загрузка (тот же id) доходит до конца, второй с этим именем не появляется.
      expect(puts[0]).toBeGreaterThanOrEqual(1024 * 1024);
      expect(drive.uploads.filter((one) => one.name === name)).toHaveLength(1);
      expect(drive.uploads.find((one) => one.id === uploadId)?.state).toBe('done');
      const stored = drive.stored(name);
      expect(stored).toBeDefined();
      expect(Buffer.from(stored!).equals(bytes)).toBe(true);
    } finally {
      await rm(temp, { recursive: true, force: true });
    }
  });

  test(`хранилище не отвечает — ${tag}`, async ({ page }, info) => {
    test.skip(info.project.name !== project, 'эта пара идёт в другом проекте');
    const { drive } = await setup(page, { width, height, theme });
    await page.goto('/drive');
    await expect(card(page, 'Заметки.txt')).toBeVisible();
    drive.storageOffline(true);
    await page.reload();
    await expect(
      page.getByText('Хранилище не отвечает. Файлы целы, попробуйте чуть позже.'),
    ).toBeVisible();
    await expect(card(page, 'Заметки.txt')).toBeVisible();

    // Загрузка объясняет, что хранилище спит, и предлагает повторить.
    await upload(page, 'Загрузить файлы', [
      {
        name: 'пока_хранилище_спало.txt',
        mimeType: 'text/plain',
        buffer: Buffer.from('привет'),
      },
    ]);
    await expect(page.locator('.drive-uploads')).toBeVisible();
    await page.locator('.drive-uploads-open').click();
    const row = page.locator('.drive-uploads-row').filter({ hasText: 'пока_хранилище_спало.txt' });
    await expect(row).toHaveAttribute('data-status', 'failed', { timeout: 15_000 });
    await expect(row.locator('.drive-uploads-error')).toContainText('Хранилище сейчас не отвечает');

    // Хранилище вернулось — «Ещё раз» доводит файл до конца.
    drive.storageOffline(false);
    await row.getByRole('button', { name: 'Ещё раз' }).click();
    await expect(card(page, 'пока_хранилище_спало.txt')).toBeVisible({ timeout: 20_000 });
  });

  test(`пустой Диск — ${tag}`, async ({ page }, info) => {
    test.skip(info.project.name !== project, 'эта пара идёт в другом проекте');
    await setup(page, { width, height, theme, drive: { empty: true } });
    await page.goto('/drive');
    await expect(page.getByText('Здесь пока пусто')).toBeVisible();
    const hint = width === 360 ? 'откроете их и на компьютере' : 'просто перетащите их сюда';
    await expect(page.locator('.q-empty')).toContainText(hint);
    // На пустом Диске «Загрузить» сразу открывает выбор файлов.
    const [chooser] = await Promise.all([
      page.waitForEvent('filechooser'),
      page.locator('.q-empty-act').getByRole('button', { name: 'Загрузить' }).click(),
    ]);
    expect(chooser.isMultiple()).toBe(true);
    await page.getByRole('button', { name: 'Добавить' }).click();
    const menu = page.getByRole('menu', { name: 'Добавить' });
    await expect(menu.getByRole('menuitem')).toHaveText([
      'Загрузить файлы',
      'Загрузить папку',
      'Новая папка',
    ]);
    await menu.getByRole('menuitem', { name: 'Новая папка' }).click();
    await expect(page.getByRole('dialog', { name: 'Новая папка' })).toBeVisible();
    await page.keyboard.press('Escape');
    await expect(page.getByRole('dialog')).toHaveCount(0);

    await page.getByRole('radio', { name: 'Корзина' }).click();
    await expect(page.getByText('Корзина пуста')).toBeVisible();
    // В корзину ничего не добавить — и кнопки нет.
    await expect(page.getByRole('button', { name: 'Добавить' })).toHaveCount(0);
    await page.getByRole('radio', { name: 'Ссылки' }).click();
    await expect(page.getByText('Ссылок пока нет')).toBeVisible();
    await page.getByRole('radio', { name: 'Файлы' }).click();
    await page.getByRole('searchbox', { name: 'Поиск' }).fill('фото');
    await expect(page.getByText('Ничего не нашлось')).toBeVisible();
  });
}

// T15: тело файла одно для просмотра и страницы гостя — каждый вид проверяем у обоих.
async function imageReady(image: Locator) {
  await expect(image).toBeVisible();
  await expect
    .poll(() => image.evaluate((el) => (el instanceof HTMLImageElement ? el.naturalWidth : 0)))
    .toBeGreaterThan(0);
}

async function videoReady(player: Locator) {
  await expect
    .poll(
      () =>
        player.evaluate(
          (el) =>
            el instanceof HTMLVideoElement &&
            el.readyState >= 1 &&
            Number.isFinite(el.duration) &&
            el.duration > 0,
        ),
      { timeout: 15_000 },
    )
    .toBe(true);
}

for (const width of GUEST_WIDTHS) {
  test(`гость видит все виды файлов, как хозяин — ${width}px`, async ({ page }, info) => {
    test.skip(
      (info.project.name === 'firefox' && width === 360) ||
        (info.project.name === 'firefox-mobile' && width === 1440),
      'эта ширина Firefox идёт в другом проекте',
    );
    const height = width === 360 ? 780 : 900;
    const { auth, drive } = await setup(page, { width, height, theme: 'light' });
    const photo = drive.find('Важное_фото.jpg')!;
    const video = drive.find('видео_готовое_к_просмотру.webm')!;
    const audio = drive.find('голосовое_сообщение.wav')!;
    const text = drive.find('Заметки.txt')!;
    const pdf = drive.find('Учебник_по_физике.pdf')!;
    const other = drive.find('Документ.docx')!;

    const ownerDialog = async (item: DriveItem) => {
      await page.goto(`/drive/${item.id}`);
      const dialog = page.getByRole('dialog', { name: item.name });
      await expect(dialog).toBeVisible();
      return dialog;
    };
    const guestPage = async (item: DriveItem) => {
      const link = drive.addLink(item.id);
      await page.goto(`/d/${link.token}`);
      await expect(page.getByRole('heading', { level: 1, name: item.name })).toBeVisible();
      return link;
    };

    // Хозяин.
    let dialog = await ownerDialog(photo);
    await imageReady(dialog.locator('img.drive-viewer-image'));

    dialog = await ownerDialog(video);
    let player = dialog.locator('video.drive-viewer-video');
    await expect(player).toHaveAttribute('controls', '');
    await expect(player).toHaveAttribute(
      'src',
      new RegExp(`/api/v1/drive/items/${escapeRe(video.id)}/light$`),
    );
    await videoReady(player);

    dialog = await ownerDialog(audio);
    await expect(dialog.locator('.drive-viewer-audio audio')).toHaveAttribute('controls', '');

    dialog = await ownerDialog(text);
    await expect(dialog.locator('pre.drive-viewer-text')).toContainText('Заметки на каждый день.');

    dialog = await ownerDialog(pdf);
    if (width === 1440) {
      await expect(dialog.locator('iframe.drive-viewer-pdf')).toHaveAttribute(
        'src',
        `/api/v1/drive/items/${pdf.id}/content`,
      );
    } else {
      const pageView = dialog.locator('.drive-viewer-pdf-phone');
      await imageReady(pageView.locator('img[alt="Первая страница"]'));
      await expect(pageView.getByRole('link', { name: 'Открыть' })).toHaveAttribute(
        'href',
        `/api/v1/drive/items/${pdf.id}/content`,
      );
    }

    dialog = await ownerDialog(other);
    const ownerOther = dialog.locator('.drive-viewer-other');
    await expect(ownerOther.locator('.drive-viewer-other-name')).toHaveText(other.name);
    await expect(ownerOther.locator('.drive-viewer-other-size')).not.toBeEmpty();
    const ownerDownload = ownerOther.getByRole('link', { name: 'Скачать' });
    await expect(ownerDownload).toHaveAttribute(
      'href',
      `/api/v1/drive/items/${other.id}/content?download=true`,
    );
    await expect(ownerDownload).toHaveClass(/q-fill/);

    // Гость по ссылке без входа и пароля.
    auth.me = null;
    await page.context().clearCookies();

    let link = await guestPage(photo);
    const guestImage = page.locator('img.drive-shared-image');
    await imageReady(guestImage);
    await expect(guestImage).toHaveAttribute('alt', photo.name);
    await expect(guestImage).toHaveAttribute(
      'src',
      new RegExp(
        `^/api/drive-link/${escapeRe(link.token)}/items/${escapeRe(photo.id)}/content\\?pass=`,
      ),
    );

    link = await guestPage(video);
    player = page.locator('.drive-shared-file video.drive-shared-video');
    await expect(player).toHaveAttribute('controls', '');
    await expect(player).toHaveAttribute(
      'src',
      new RegExp(
        `^/api/drive-link/${escapeRe(link.token)}/items/${escapeRe(video.id)}/light\\?pass=`,
      ),
    );
    await videoReady(player);

    link = await guestPage(audio);
    const guestAudio = page.locator('.drive-shared-file .drive-shared-audio audio');
    await expect(guestAudio).toBeVisible();
    await expect(guestAudio).toHaveAttribute('controls', '');
    await expect(guestAudio).toHaveAttribute(
      'src',
      new RegExp(
        `^/api/drive-link/${escapeRe(link.token)}/items/${escapeRe(audio.id)}/content\\?pass=`,
      ),
    );
    if (width === 1440) {
      const bounds = await page.locator('.drive-shared-audio').boundingBox();
      expect(bounds).not.toBeNull();
      const center = bounds!.x + bounds!.width / 2;
      expect(Math.abs(center - width / 2)).toBeLessThan(40);
    }

    await guestPage(text);
    const guestText = page.locator('.drive-shared-file pre.drive-shared-text');
    await expect(guestText).toContainText('Заметки на каждый день.');

    link = await guestPage(pdf);
    if (width === 1440) {
      const frame = page.locator('.drive-shared-file iframe.drive-shared-pdf');
      await expect(frame).toBeVisible();
      await expect(frame).toHaveAttribute('src', guestContentRe(link.token, pdf.id));
    } else {
      const pageView = page.locator('.drive-shared-file .drive-shared-pdf-page');
      await imageReady(pageView.locator('img[alt="Первая страница"]'));
      await expect(page.getByRole('link', { name: 'Открыть' })).toHaveAttribute(
        'href',
        guestContentRe(link.token, pdf.id),
      );
    }

    link = await guestPage(other);
    await expect(page.locator('.drive-shared-other')).toHaveText(
      'Такой файл здесь не открыть — скачайте его',
    );
    await expect(page.getByRole('link', { name: 'Скачать' })).toHaveAttribute(
      'href',
      new RegExp(
        `^/api/drive-link/${escapeRe(link.token)}/items/${escapeRe(other.id)}/content\\?download=true(?:&pass=[^&]+)?$`,
      ),
    );
    await expect(page.locator('.drive-shared a.q-btn.q-fill', { hasText: 'Скачать' })).toHaveCount(
      1,
    );
  });
}

test('строка выделения остаётся на виду при прокрутке списка', async ({ page }, info) => {
  test.skip(info.project.name === 'firefox', 'для Firefox проверка идёт в firefox-mobile');
  await setup(page, { width: 360, height: 780, theme: 'light' });
  await page.goto('/drive');
  await expect(card(page, 'Заметки.txt')).toBeVisible();
  const target = card(page, 'скриншот_от_вчера.jpg');
  await target.scrollIntoViewIfNeeded();
  await target.locator('.drive-card').click({ modifiers: ['Control'] });
  const bar = page.locator('.drive-sel');
  await expect(bar).toBeVisible();
  await expect(bar.getByRole('button', { name: 'В корзину' })).toBeInViewport();
  const box = await bar.boundingBox();
  expect(box).not.toBeNull();
  expect(box!.y).toBeGreaterThanOrEqual(0);
  expect(box!.y + box!.height).toBeLessThanOrEqual(780);
});

// Просмотр PDF на ПК и у гостя идёт в рамке со своего адреса: политика Caddy обязана её пускать.
test('в политике безопасности сайта рамка PDF со своего адреса разрешена', async ({
  browserName,
}) => {
  test.skip(browserName !== 'chromium', 'статическая проверка файла — достаточно одного запуска');
  const caddy = await readFile(
    resolve(import.meta.dirname, '../../../deploy/pi/qubite.caddy'),
    'utf8',
  );
  const csp = /Content-Security-Policy "([^"]+)"/.exec(caddy)?.[1] ?? '';
  const frameSrc = csp
    .split(';')
    .map((part) => part.trim())
    .find((part) => part.startsWith('frame-src '));
  expect(frameSrc).toBeDefined();
  expect(frameSrc!.split(/\s+/)).toContain("'self'");
});

// Свайп вниз закрывает окно Диска и плашку загрузок; загрузка за спрятанной плашкой идёт дальше.
test('свайп вниз закрывает плашку загрузок и окно', async ({ page }, info) => {
  test.skip(info.project.name === 'firefox', 'для Firefox проверка идёт в firefox-mobile');
  const { drive } = await setup(page, { width: 360, height: 780, theme: 'light' });
  await page.goto('/drive');
  await expect(card(page, 'Заметки.txt')).toBeVisible();

  // Окно «Новая папка»: тянем за заголовок вниз — окно уезжает.
  await page.getByRole('button', { name: 'Добавить' }).click();
  await page.getByRole('menuitem', { name: 'Новая папка' }).click();
  let sheet = page.getByRole('dialog', { name: 'Новая папка' });
  await expect(sheet).toBeVisible();
  await expect(sheet).toHaveCSS('transform', 'none');
  let head = (await sheet.locator('.q-sheet-head').boundingBox())!;
  await swipe(
    page,
    { x: head.x + head.width / 2, y: head.y + head.height / 2 },
    { x: head.x + head.width / 2, y: head.y + head.height / 2 + 260 },
  );
  await expect(sheet).toBeHidden();

  // Окно «Поделиться» закрывается так же.
  await card(page, 'Заметки.txt').locator('.drive-more button').click();
  await page.getByRole('menuitem', { name: 'Поделиться' }).click();
  sheet = page.getByRole('dialog', { name: 'Поделиться' });
  await expect(sheet).toBeVisible();
  await expect(sheet).toHaveCSS('transform', 'none');
  head = (await sheet.locator('.q-sheet-head').boundingBox())!;
  await swipe(
    page,
    { x: head.x + head.width / 2, y: head.y + head.height / 2 },
    { x: head.x + head.width / 2, y: head.y + head.height / 2 + 360 },
  );
  await expect(sheet).toBeHidden();

  // Плашка загрузок: потянули вниз — спряталась, а файл догрузился сам.
  drive.chunkDelay(1200);
  await upload(page, 'Загрузить файлы', [
    {
      name: 'свайп_плашки.txt',
      mimeType: 'text/plain',
      buffer: Buffer.alloc(2 * 1024 * 1024, 97),
    },
  ]);
  const bar = page.locator('.drive-uploads');
  await expect(bar).toBeVisible();
  const box = (await bar.boundingBox())!;
  await swipe(
    page,
    { x: box.x + box.width / 2, y: box.y + 20 },
    { x: box.x + box.width / 2, y: box.y + 120 },
  );
  await expect(bar).toHaveCount(0);
  drive.chunkDelay(0);
  await expect(card(page, 'свайп_плашки.txt')).toBeVisible({ timeout: 20_000 });
});

// На телефоне касание на видео не мешает закрыть просмотр свайпом вниз; страница PDF — картинка.
test('свайп вниз закрывает просмотр видео и PDF на телефоне', async ({ page }, info) => {
  test.skip(info.project.name === 'firefox', 'для Firefox проверка идёт в firefox-mobile');
  await setup(page, { width: 360, height: 780, theme: 'light' });
  await page.goto('/drive');
  const videoName = 'видео_готовое_к_просмотру.webm';
  await expect(card(page, videoName)).toBeVisible();
  await card(page, videoName).locator('.drive-card').click();
  let dialog = page.getByRole('dialog', { name: videoName });
  await expect(dialog).toBeVisible();
  let box = (await dialog.locator('video.drive-viewer-video').boundingBox())!;
  let x = box.x + box.width / 2;
  let y = box.y + box.height / 2;
  await swipe(page, { x, y }, { x, y: Math.min(760, y + 300) });
  await expect(dialog).toBeHidden();

  await card(page, 'Учебник_по_физике.pdf').locator('.drive-card').click();
  dialog = page.getByRole('dialog', { name: 'Учебник_по_физике.pdf' });
  await expect(dialog).toBeVisible();
  box = (await dialog.locator('.drive-viewer-pdf-page img').boundingBox())!;
  x = box.x + box.width / 2;
  y = box.y + box.height / 2;
  await swipe(page, { x, y }, { x, y: Math.min(760, y + 260) });
  await expect(dialog).toBeHidden();
});
