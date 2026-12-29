import { defineConfig } from 'vitest/config';
import type { Plugin } from 'vite';
import react from '@vitejs/plugin-react';

// Адрес Rust-сервера в разработке: запросы /api/* проксируются туда,
// поэтому сайт и API работают с одного адреса (как будет в production).
const apiTarget = process.env.QUBITE_API ?? 'http://127.0.0.1:8080';

/** Список файлов сборки: по нему `sw.js` в приложении держит весь сайт на планшете (APP-004). */
const precache = (): Plugin => ({
  name: 'qubite-precache',
  apply: 'build',
  generateBundle(_, bundle) {
    const files = Object.keys(bundle).filter((file) => file.startsWith('assets/'));
    this.emitFile({
      type: 'asset',
      fileName: 'precache.json',
      source: JSON.stringify(files.map((file) => `/${file}`)),
    });
  },
});

export default defineConfig({
  plugins: [react(), precache()],
  server: {
    // временные ссылки туннелей, чтобы открыть сайт с телефона: Cloudflare (cloudflared),
    // localhost.run и Pinggy (через ssh), Tailscale (MagicDNS / Funnel)
    allowedHosts: ['.trycloudflare.com', '.lhr.life', '.localhost.run', '.pinggy.link', '.ts.net'],
    // ws — WebSocket «есть новое» для Входящих (/api/v1/sync/ws)
    proxy: { '/api': { target: apiTarget, changeOrigin: false, ws: true } },
  },
  // проверка CSP (playwright.csp.config.ts) и e2e в CI (vite preview): тот же прокси /api, что в dev
  preview: {
    proxy: { '/api': { target: apiTarget, changeOrigin: false, ws: true } },
    headers: {
      ...(process.env.QUBITE_CSP ? { 'Content-Security-Policy': process.env.QUBITE_CSP } : {}),
      ...(process.env.QUBITE_PERMISSIONS_POLICY
        ? { 'Permissions-Policy': process.env.QUBITE_PERMISSIONS_POLICY }
        : {}),
    },
  },
  test: {
    environment: 'jsdom',
    setupFiles: ['./src/test-setup.ts'],
    include: ['src/**/*.test.{ts,tsx}'],
  },
});
