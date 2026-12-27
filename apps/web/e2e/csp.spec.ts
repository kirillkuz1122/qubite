import { expect, test } from '@playwright/test';
import { mockAi } from './ai-mock';
import { mockAuth, OWNER } from './auth-mock';
import { mockConsole } from './console-mock';
import { mockDocs } from './docs-mock';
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

test('в приложении собранный сайт открывается и без сети (APP-004)', async ({ page, context }) => {
  test.skip(!process.env.QUBITE_CSP, 'нужен playwright.csp.config.ts');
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
