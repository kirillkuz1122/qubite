import { afterEach, describe, expect, it, vi } from 'vitest';
import type { DriveItem } from '../drive/api';
import {
  analyzeItems,
  buildCleanupGroups,
  cleanupCounts,
  cleanupReason,
  isImageItem,
  isScreenshot,
  looksLikeScreenshotName,
  phashFromGray,
  phashSimilarity,
  sha256Hex,
  sharpnessFromGray,
  signatureFromPixels,
  BLUR_THRESHOLD,
  type PhotoEntry,
  type PhotoSignature,
} from './cleanup';

function item(id: string, overrides: Partial<DriveItem> = {}): DriveItem {
  return {
    id,
    parent_id: null,
    kind: 'file',
    name: `${id}.jpg`,
    size: 1024,
    mime: 'image/jpeg',
    starred: false,
    modified_at: '2026-12-29T10:00:00Z',
    created_at: '2026-12-29T10:00:00Z',
    trashed_at: null,
    shared: false,
    preview: 'ready',
    large: false,
    light: 'none',
    width: 64,
    height: 64,
    duration_ms: null,
    taken_at: '2026-12-29T10:00:00Z',
    ...overrides,
  };
}

function signature(overrides: Partial<PhotoSignature> = {}): PhotoSignature {
  return {
    sha: 'sha',
    phash: 'ffffffffffffffff',
    sharpness: 0.8,
    bytes: 1000,
    width: 64,
    height: 64,
    screenshot: false,
    ...overrides,
  };
}

function entry(
  id: string,
  overrides: Partial<PhotoSignature> = {},
  itemOverrides: Partial<DriveItem> = {},
): PhotoEntry {
  return {
    item: item(id, itemOverrides),
    signature: signature({ sha: id, ...overrides }),
  };
}

afterEach(() => {
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

describe('признаки снимка в браузере', () => {
  it('считает SHA-256 одинаковым для одинаковых байтов и разным для разных', async () => {
    const a = await sha256Hex(new Uint8Array([1, 2, 3, 4]));
    const b = await sha256Hex(new Uint8Array([1, 2, 3, 4]));
    const c = await sha256Hex(new Uint8Array([1, 2, 3, 5]));
    expect(a).toBe(b);
    expect(a).not.toBe(c);
    expect(a).toMatch(/^[0-9a-f]{16,}$/);
    expect(c).toMatch(/^[0-9a-f]{16,}$/);
  });

  it('находит похожие отпечатки и отличает далёкие кадры', () => {
    const ascending = new Float32Array(9 * 8);
    const lightAscending = new Float32Array(9 * 8);
    const descending = new Float32Array(9 * 8);
    for (let y = 0; y < 8; y += 1) {
      for (let x = 0; x < 9; x += 1) {
        ascending[y * 9 + x] = x * 8;
        lightAscending[y * 9 + x] = x * 8 + 100;
        descending[y * 9 + x] = 100 - x * 8;
      }
    }
    const a = phashFromGray(ascending);
    const shifted = phashFromGray(lightAscending);
    const opposite = phashFromGray(descending);
    expect(a).toMatch(/^[0-9a-f]{16}$/);
    expect(phashSimilarity(a, shifted)).toBe(1);
    expect(phashSimilarity(a, opposite)).toBe(0);
    expect(phashSimilarity('ffffffffffffffff', 'fffffffffffffffe')).toBe(63 / 64);
    expect(phashSimilarity('не-хеш', a)).toBe(0);
  });

  it('отличает резкий кадр от размытого и плоского', () => {
    const width = 64;
    const height = 64;
    const flat = new Float32Array(width * height).fill(120);
    const sharp = new Float32Array(width * height);
    const blurred = new Float32Array(width * height);
    for (let y = 0; y < height; y += 1) {
      for (let x = 0; x < width; x += 1) {
        sharp[y * width + x] = (x + y) % 2 === 0 ? 0 : 255;
        blurred[y * width + x] = x * 2 + y * 2;
      }
    }
    expect(sharpnessFromGray(flat, width, height)).toBe(0);
    expect(sharpnessFromGray(blurred, width, height)).toBeLessThan(BLUR_THRESHOLD);
    expect(sharpnessFromGray(sharp, width, height)).toBeGreaterThan(BLUR_THRESHOLD);
    expect(sharpnessFromGray(sharp, 1, 1)).toBe(0);
  });

  it('собирает подпись из пикселей без сети', async () => {
    const width = 64;
    const height = 64;
    const pixels = new Uint8ClampedArray(width * height * 4);
    for (let y = 0; y < height; y += 1) {
      for (let x = 0; x < width; x += 1) {
        const i = (y * width + x) * 4;
        const value = (x + y) % 2 === 0 ? 0 : 255;
        pixels[i] = value;
        pixels[i + 1] = value;
        pixels[i + 2] = value;
        pixels[i + 3] = 255;
      }
    }
    const first = await signatureFromPixels(new Uint8Array([1, 2]), pixels, width, height);
    const second = await signatureFromPixels(new Uint8Array([1, 2]), pixels, width, height);
    expect(first.sha).toBe(second.sha);
    expect(first.phash).toBe(second.phash);
    expect(first.sharpness).toBeGreaterThan(BLUR_THRESHOLD);
    expect(first.bytes).toBe(2);
  });

  it('узнаёт скрины по имени и по PNG без даты съёмки', () => {
    expect(looksLikeScreenshotName('Screenshot_2026-12-30-10-00.png')).toBe(true);
    expect(looksLikeScreenshotName('Screen Shot 2026-12-30.png')).toBe(true);
    expect(looksLikeScreenshotName('Снимок экрана 2026-12-30.png')).toBe(true);
    expect(looksLikeScreenshotName('IMG_20261230.jpg')).toBe(false);

    const png = item('s', { name: 'IMG_0001.png', mime: 'image/png', taken_at: null });
    expect(isScreenshot(png, 1080, 2400)).toBe(true);
    expect(isScreenshot(png, 1170, 2532)).toBe(true);
    expect(isScreenshot(png, 64, 64)).toBe(false);
    expect(isScreenshot({ ...png, taken_at: '2026-12-01T10:00:00Z' }, 1080, 2400)).toBe(false);
    expect(
      isScreenshot(
        item('s', { name: 'IMG_0001.jpg', mime: 'image/jpeg', taken_at: null }),
        1920,
        1080,
      ),
    ).toBe(false);
    expect(
      isScreenshot(
        item('s', {
          name: 'Screenshot_1.png',
          mime: 'image/png',
          taken_at: '2026-12-01T10:00:00Z',
        }),
        64,
        64,
      ),
    ).toBe(true);
  });

  it('разбирает только изображения из ленты', () => {
    expect(isImageItem(item('a'))).toBe(true);
    expect(isImageItem({ kind: 'file', mime: 'IMAGE/PNG' })).toBe(true);
    expect(isImageItem({ kind: 'file', mime: 'video/mp4' })).toBe(false);
    expect(isImageItem({ kind: 'folder', mime: 'image/jpeg' })).toBe(false);
  });
});

describe('группы чистки', () => {
  it('собирает дубли, похожие, размытые и скрины без повторов между списками', () => {
    const big = entry('big', { sha: 'same', bytes: 2000 });
    const middle = entry('middle', { sha: 'same', bytes: 1500 });
    const small = entry('small', { sha: 'same', bytes: 1000 });
    const similarA = entry('sim-a', {
      sha: 'a',
      phash: 'ffffffffffffffff',
      sharpness: 0.8,
    });
    const similarB = entry('sim-b', {
      sha: 'b',
      phash: 'fffffffffffffffe',
      sharpness: 0.95,
    });
    const blurred = entry('blur', {
      sha: 'blur',
      phash: '0000000000000000',
      sharpness: 0.05,
    });
    const screen = entry('screen', {
      sha: 'screen',
      phash: '0101010101010101',
      sharpness: 0.7,
      screenshot: true,
    });

    const groups = buildCleanupGroups([small, blurred, similarA, big, screen, similarB, middle]);
    expect(groups.map((group) => group.kind)).toEqual([
      'duplicate',
      'similar',
      'blurred',
      'screenshot',
    ]);
    const duplicate = groups[0]!;
    expect(duplicate.items.map((one) => one.item.id)).toEqual(['big', 'middle', 'small']);
    expect(duplicate.suggested).toEqual(['middle', 'small']);
    expect(cleanupReason(duplicate, big)).toBe('Оставляем как оригинал');
    expect(cleanupReason(duplicate, small)).toBe(duplicate.reason);

    const similar = groups[1]!;
    expect(similar.items.map((one) => one.item.id)).toEqual(['sim-b', 'sim-a']);
    expect(similar.suggested).toEqual(['sim-a']);
    expect(cleanupReason(similar, similarB)).toBe('Оставляем как самый резкий');

    expect(groups[2]!.suggested).toEqual(['blur']);
    expect(groups[3]!.suggested).toEqual([]);
    expect(cleanupCounts(groups)).toEqual({
      duplicate: 1,
      similar: 1,
      blurred: 1,
      screenshot: 1,
    });
    // Дубликаты не попадают заодно в «похожие».
    expect(
      groups
        .filter((group) => group.kind === 'similar')
        .flatMap((group) => group.items.map((one) => one.item.id)),
    ).not.toContain('big');
  });

  it('не считает дублем один снимок и не смешивает далёкие кадры', () => {
    const one = entry('one', { sha: 'one', phash: 'ffffffffffffffff' });
    const other = entry('two', { sha: 'two', phash: '0000000000000000', sharpness: 0.8 });
    expect(buildCleanupGroups([one, other])).toEqual([]);
  });
});

type FakeBlob = Blob & { width: number; height: number; pixels: Uint8ClampedArray };

function makePixels(
  width: number,
  height: number,
  shade: (x: number, y: number) => number,
): Uint8ClampedArray {
  const out = new Uint8ClampedArray(width * height * 4);
  for (let y = 0; y < height; y += 1) {
    for (let x = 0; x < width; x += 1) {
      const i = (y * width + x) * 4;
      const value = shade(x, y);
      out[i] = value;
      out[i + 1] = value;
      out[i + 2] = value;
      out[i + 3] = 255;
    }
  }
  return out;
}

function fakeBlob(bytes: number[], pixels: Uint8ClampedArray): FakeBlob {
  const blob = new Blob([new Uint8Array(bytes)], { type: 'image/png' }) as FakeBlob;
  Object.defineProperty(blob, 'width', { value: 64 });
  Object.defineProperty(blob, 'height', { value: 64 });
  Object.defineProperty(blob, 'pixels', { value: pixels });
  return blob;
}

describe('локальный проход analyzeItems', () => {
  it('находит дубли, размытие и скрин, пропускает видео и не читает битый файл', async () => {
    const sharpPixels = makePixels(64, 64, (x, y) => ((x + y) % 2 === 0 ? 0 : 255));
    const flatPixels = makePixels(64, 64, () => 120);
    const blobs = new Map<string, FakeBlob>([
      ['/content/a', fakeBlob([1, 2, 3], sharpPixels)],
      ['/content/b', fakeBlob([1, 2, 3], sharpPixels)],
      ['/content/c', fakeBlob([9, 9], flatPixels)],
      ['/content/d', fakeBlob([7], sharpPixels)],
    ]);
    const fetchMock = vi.fn(async (input: RequestInfo | URL) => {
      const url = String(input);
      if (url === '/content/broken') return { ok: false, status: 404 } as Response;
      const blob = blobs.get(url);
      if (!blob) throw new Error(`Неожиданный адрес: ${url}`);
      return { ok: true, status: 200, blob: async () => blob } as unknown as Response;
    });
    vi.stubGlobal('fetch', fetchMock);

    let current: FakeBlob | null = null;
    vi.stubGlobal(
      'createImageBitmap',
      vi.fn(async (blob: FakeBlob) => {
        current = blob;
        return { width: blob.width, height: blob.height, close: vi.fn() };
      }),
    );
    vi.spyOn(HTMLCanvasElement.prototype, 'getContext').mockImplementation(
      () =>
        ({
          drawImage: () => undefined,
          getImageData: () => ({ data: current?.pixels ?? new Uint8ClampedArray(64 * 64 * 4) }),
        }) as unknown as CanvasRenderingContext2D,
    );

    const items = [
      item('a', { name: 'a.jpg', size: 3 }),
      item('b', { name: 'b.jpg', size: 3 }),
      item('c', { name: 'c.jpg', size: 2 }),
      item('d', { name: 'Screenshot_2026.png', mime: 'image/png', size: 1 }),
      item('video', { name: 'clip.mp4', mime: 'video/mp4' }),
      item('broken', { name: 'broken.jpg' }),
    ];
    const progress: [number, number][] = [];
    const result = await analyzeItems(items, {
      source: { content: (one) => `/content/${one.id}` },
      onProgress: (done, total) => progress.push([done, total]),
    });

    expect(progress.at(-1)).toEqual([5, 5]);
    expect(result.skipped.map((one) => one.name)).toEqual(['clip.mp4']);
    expect(result.failed.map((one) => one.name)).toEqual(['broken.jpg']);
    expect(result.images).toHaveLength(4);
    expect(fetchMock.mock.calls.every(([url]) => String(url).startsWith('/content/'))).toBe(true);

    const groups = buildCleanupGroups(result.images);
    expect(
      groups
        .find((group) => group.kind === 'duplicate')
        ?.items.map((one) => one.item.id)
        .sort(),
    ).toEqual(['a', 'b']);
    expect(
      groups.find((group) => group.kind === 'blurred')?.items.map((one) => one.item.id),
    ).toEqual(['c']);
    expect(
      groups.find((group) => group.kind === 'screenshot')?.items.map((one) => one.item.id),
    ).toEqual(['d']);
  });

  it('отменяется по сигналу и не делает запросов', async () => {
    const controller = new AbortController();
    controller.abort();
    const fetchMock = vi.fn();
    vi.stubGlobal('fetch', fetchMock);
    await expect(
      analyzeItems([item('a')], {
        source: { content: () => '/content/a' },
        signal: controller.signal,
      }),
    ).rejects.toMatchObject({ name: 'AbortError' });
    expect(fetchMock).not.toHaveBeenCalled();
  });
});
