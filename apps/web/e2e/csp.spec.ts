import { expect, test } from '@playwright/test';
import { mockAi } from './ai-mock';
import { mockAuth, OWNER } from './auth-mock';
import { mockConsole } from './console-mock';
import { mockDocs } from './docs-mock';
import { mockDrive } from './drive-mock';
import { mockSync } from './sync-mock';

/* SEC-002: главные экраны открываются под настоящей CSP из deploy/pi/qubite.caddy
   (pnpm e2e:csp) — ни одного нарушения политики. Под обычным `pnpm e2e` не идёт. */

const screens = [
  '/',
  '/home',
  '/planner',
  '/calendar',
  '/docs',
  '/english?view=talk',
  '/console/platform',
  '/auth',
];

for (const path of screens) {
  test(`CSP: ${path} без нарушений`, async ({ page }) => {
    test.skip(!process.env.QUBITE_CSP, 'нужен playwright.csp.config.ts');
    const problems: string[] = [];
    page.on('console', (message) => {
      if (/content security policy|refused to/i.test(message.text())) {
        problems.push(message.text());
      }
    });
    page.on('pageerror', (error) => problems.push(error.message));
    await page.addInitScript(() => {
      document.addEventListener('securitypolicyviolation', (event) =>
        console.error(`Content Security Policy: ${event.violatedDirective} ${event.blockedURI}`),
      );
    });
    const auth = await mockAuth(page, { me: path === '/auth' || path === '/' ? null : OWNER });
    const consoleMock = await mockConsole(page, auth);
    await mockAi(page, auth, consoleMock);
    await mockDocs(page);
    await mockSync(page);
    const response = await page.goto(path);
    expect(response?.headers()['content-security-policy']).toContain("default-src 'self'");
    await page.waitForLoadState('networkidle');
    await page.waitForTimeout(500);
    expect(problems).toEqual([]);
  });
}

test('CSP: проверка ловит нарушения (встроенный скрипт запрещён)', async ({ page }) => {
  test.skip(!process.env.QUBITE_CSP, 'нужен playwright.csp.config.ts');
  const violations: string[] = [];
  await page.exposeFunction('report', (text: string) => violations.push(text));
  await page.addInitScript(() => {
    document.addEventListener('securitypolicyviolation', (event) => {
      (window as unknown as { report(text: string): void }).report(event.violatedDirective);
    });
  });
  await mockAuth(page, { me: null });
  await page.goto('/auth');
  await page.evaluate(() => {
    const script = document.createElement('script');
    script.textContent = 'window.__pwned = 1';
    document.body.append(script);
  });
  await expect.poll(() => violations).toContain('script-src-elem');
});

/* PDF из Диска на ПК у хозяина и у гостя по ссылке идёт в <iframe> со своего адреса:
   без frame-src 'self' политика Caddy блокирует рамку и на странице пусто. */
test('CSP: PDF из Диска у хозяина и гостя открывается в рамке', async ({ page }) => {
  test.skip(!process.env.QUBITE_CSP, 'нужен playwright.csp.config.ts');
  const problems: string[] = [];
  page.on('console', (message) => {
    if (/content security policy|refused to/i.test(message.text())) {
      problems.push(message.text());
    }
  });
  page.on('pageerror', (error) => problems.push(error.message));
  await page.addInitScript(() => {
    document.addEventListener('securitypolicyviolation', (event) =>
      console.error(`Content Security Policy: ${event.violatedDirective} ${event.blockedURI}`),
    );
  });
  const requests: string[] = [];
  page.on('request', (request) => {
    const path = new URL(request.url()).pathname;
    if (/^\/api\/(?:v1\/drive|drive-link)\//.test(path) && /\/items\/[^/]+\/content$/.test(path)) {
      requests.push(path);
    }
  });
  const auth = await mockAuth(page, { me: OWNER });
  const drive = await mockDrive(page);
  const pdf = drive.find('Учебник_по_физике.pdf')!;

  // Хозяин: /drive/{id} показывает PDF в рамке со своего адреса.
  let response = await page.goto(`/drive/${pdf.id}`);
  const ownerCsp = response?.headers()['content-security-policy'] ?? '';
  expect(ownerCsp).toContain("default-src 'self'");
  expect(ownerCsp).toMatch(/frame-src [^;]*'self'/);
  await expect(page.locator('iframe.drive-viewer-pdf')).toHaveAttribute(
    'src',
    `/api/v1/drive/items/${pdf.id}/content`,
  );
  await expect.poll(() => requests).toContain(`/api/v1/drive/items/${pdf.id}/content`);
  await page.waitForTimeout(300);
  expect(problems).toEqual([]);

  // Гость по ссылке: /d/{token} — та же рамка, только адрес файла с пропуском.
  auth.me = null;
  await page.context().clearCookies();
  const link = drive.addLink(pdf.id);
  requests.length = 0;
  response = await page.goto(`/d/${link.token}`);
  const guestCsp = response?.headers()['content-security-policy'] ?? '';
  expect(guestCsp).toContain("default-src 'self'");
  expect(guestCsp).toMatch(/frame-src [^;]*'self'/);
  const frame = page.locator('iframe.drive-shared-pdf');
  await expect(frame).toBeVisible();
  await expect(frame).toHaveAttribute(
    'src',
    new RegExp(`^/api/drive-link/${link.token}/items/${pdf.id}/content(?:\\?pass=[^&]+)?$`),
  );
  await expect
    .poll(() => requests.some((path) => path.startsWith(`/api/drive-link/${link.token}/`)))
    .toBe(true);
  await page.waitForTimeout(300);
  expect(problems).toEqual([]);
});

/* DS-013 (ревью 12.11, №8): способ «локально» шлёт запись на Whisper этого компьютера —
   политика должна пускать туда и не пускать на чужие адреса. */
test('CSP: локальный Whisper на этом компьютере разрешён, чужой адрес — нет', async ({ page }) => {
  test.skip(!process.env.QUBITE_CSP, 'нужен playwright.csp.config.ts');
  const violations: string[] = [];
  await page.exposeFunction('report', (text: string) => violations.push(text));
  await page.addInitScript(() => {
    document.addEventListener('securitypolicyviolation', (event) => {
      (window as unknown as { report(text: string): void }).report(
        `${event.violatedDirective} ${event.blockedURI}`,
      );
    });
  });
  for (const origin of [
    'http://127.0.0.1:8080',
    'http://localhost:9000',
    'http://192.168.1.5:8080',
  ])
    await page.route(`${origin}/inference`, (route) =>
      route.fulfill({
        json: { text: 'привет' },
        headers: { 'access-control-allow-origin': '*' },
      }),
    );
  await mockAuth(page, { me: null });
  await page.goto('/auth');
  const ask = (url: string) =>
    page.evaluate(
      (u) =>
        fetch(u, { method: 'POST', body: new FormData() }).then(
          (r) => r.json().then((j: { text: string }) => j.text),
          () => 'blocked',
        ),
      url,
    );
  expect(await ask('http://127.0.0.1:8080/inference')).toBe('привет');
  expect(await ask('http://localhost:9000/inference')).toBe('привет');
  expect(violations).toEqual([]);
  expect(await ask('http://192.168.1.5:8080/inference')).toBe('blocked');
  await expect.poll(() => violations.join('\n')).toMatch(/connect-src http:\/\/192\.168\.1\.5/);
});

test('в приложении собранный сайт открывается и без сети (APP-004)', async ({
  page,
  context,
  browserName,
}) => {
  test.skip(!process.env.QUBITE_CSP, 'нужен playwright.csp.config.ts');
  // Приложение Android — это WebView на Chromium; в Firefox Playwright не отдаёт страницу
  // из кэша службы при выключенной сети.
  test.skip(browserName !== 'chromium', 'проверка приложения Android идёт в Chromium');
  await page.addInitScript(() => {
    (window as unknown as { QubiteAndroid: unknown }).QubiteAndroid = {
      version: () => '0.5',
      setTheme() {},
      signedIn() {},
    };
  });
  await mockAuth(page, { me: OWNER });
  await mockSync(page);
  await page.goto('/today');
  // Копия готова, когда в ней и страница, и каждый файл сборки.
  await expect
    .poll(() =>
      page.evaluate(async () => {
        const list = (await (await fetch('/precache.json')).json()) as string[];
        const copy = await caches.open('qubite-site');
        const have = (await copy.keys()).map((request) => new URL(request.url).pathname);
        return have.includes('/') && list.length > 5 && list.every((file) => have.includes(file));
      }),
    )
    .toBe(true);
  await context.setOffline(true);
  await page.goto('/planner');
  await expect(page.getByRole('heading', { level: 1, name: 'Planner' })).toBeAttached();
  await context.setOffline(false);
});

test('Permissions-Policy разрешает микрофон и геолокацию своему адресу, камеру — нет', async ({
  page,
  browserName,
}) => {
  test.skip(!process.env.QUBITE_CSP, 'нужен playwright.csp.config.ts');
  await mockAuth(page, { me: OWNER });
  await mockSync(page);
  const response = await page.goto('/today');
  const policy = response?.headers()['permissions-policy'] ?? '';
  expect(policy).toContain('microphone=(self)');
  expect(policy).toContain('geolocation=(self)');
  expect(policy).toContain('camera=()');
  if (browserName === 'chromium') {
    const allowed = await page.evaluate(() => {
      const fp = (
        document as Document & {
          featurePolicy?: { allowsFeature(name: string): boolean };
        }
      ).featurePolicy;
      return fp
        ? {
            mic: fp.allowsFeature('microphone'),
            geo: fp.allowsFeature('geolocation'),
            cam: fp.allowsFeature('camera'),
          }
        : null;
    });
    if (allowed) {
      expect(allowed).toEqual({ mic: true, geo: true, cam: false });
    }
  }
});
