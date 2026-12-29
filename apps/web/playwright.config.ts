import { defineConfig, devices } from '@playwright/test';

// Свой порт — если параллельно идут браузерные тесты из другой копии репозитория.
const port = Number(process.env.E2E_PORT ?? 4173);
const chromiumTouch = /@board-touch|@gestures-touch/;

// Браузерные тесты: Firefox и Chromium обязательно (D-134).
// Сервер Rust здесь не нужен: ответы /api перехватываются в самих тестах.
export default defineConfig({
  testDir: './e2e',
  fullyParallel: true,
  forbidOnly: !!process.env.CI,
  retries: 0,
  reporter: process.env.PW_BLOB
    ? [['list'], ['blob']]
    : process.env.CI
      ? [['list'], ['html', { open: 'never' }]]
      : 'list',
  use: {
    baseURL: `http://127.0.0.1:${port}`,
    trace: 'retain-on-failure',
    // Знакомство (D-1235) здесь уже видели: его проверяет tour.spec.ts, а остальным оно закрыло бы экран.
    storageState: {
      cookies: [],
      origins: [
        {
          origin: `http://127.0.0.1:${port}`,
          localStorage: [{ name: 'qubite.tour.v1', value: '{"*":["phone","wide"]}' }],
        },
      ],
    },
  },
  projects: [
    {
      name: 'firefox',
      use: { ...devices['Desktop Firefox'] },
      testIgnore: /frames\.spec/,
      grepInvert: chromiumTouch,
    },
    {
      name: 'chromium',
      use: { ...devices['Desktop Chrome'] },
      testIgnore: /frames\.spec/,
      grepInvert: chromiumTouch,
    },
    {
      name: 'firefox-mobile',
      use: { ...devices['Desktop Firefox'], viewport: { width: 360, height: 780 } },
      testIgnore: /frames\.spec/,
      grepInvert: chromiumTouch,
    },
    {
      name: 'chromium-touch',
      use: {
        ...devices['Pixel 5'],
        viewport: { width: 360, height: 780 },
        hasTouch: true,
        reducedMotion: 'reduce',
      },
      testMatch: /(?:planner|tour|gestures-\d+)\.spec\.ts/,
      grep: chromiumTouch,
    },
    // замер кадров — после всех остальных и в одиночку (DS-002)
    {
      name: 'frames',
      use: { ...devices['Desktop Chrome'] },
      testMatch: /frames\.spec/,
      ...(process.env.PW_NO_DEPS
        ? {}
        : { dependencies: ['firefox', 'chromium', 'firefox-mobile', 'chromium-touch'] }),
    },
  ],
  webServer: {
    // в CI сайт уже собран в джобе static — отдаём готовый бандл без dev-транспиляции
    command: process.env.CI
      ? `pnpm exec vite preview --port ${port} --strictPort --host 127.0.0.1`
      : `pnpm exec vite --port ${port} --strictPort --host 127.0.0.1`,
    url: `http://127.0.0.1:${port}`,
    reuseExistingServer: !process.env.CI,
    timeout: 60_000,
    // настоящего сервера нет нарочно (порт 9 закрыт): запущенный рядом `just dev` не
    // подменит ответы, а без ответа /api/auth/me разделы открываются как без сети (D-229)
    env: { QUBITE_API: 'http://127.0.0.1:9' },
  },
});
