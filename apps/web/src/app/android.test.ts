import { afterEach, expect, it, vi } from 'vitest';
import { androidApp, saveInApp, type QubiteAndroid } from './android';

afterEach(() => {
  delete window.QubiteAndroid;
});

it('в обычном браузере моста нет: файл скачивает сам сайт', () => {
  expect(androidApp()).toBeUndefined();
  expect(saveInApp(new Blob(['x']), 'x.md')).toBe(false);
});

it('в приложении файл уходит через мост', async () => {
  const save = vi.fn();
  window.QubiteAndroid = { save } as unknown as QubiteAndroid;
  expect(saveInApp(new Blob(['# Физика'], { type: 'text/markdown' }), 'Физика.md')).toBe(true);
  await vi.waitFor(() => expect(save).toHaveBeenCalledOnce());
  const [name, type, data] = save.mock.calls[0] as [string, string, string];
  expect([name, type]).toEqual(['Физика.md', 'text/markdown']);
  const bytes = Uint8Array.from(atob(data), (c) => c.charCodeAt(0));
  expect(new TextDecoder().decode(bytes)).toBe('# Физика');
});
