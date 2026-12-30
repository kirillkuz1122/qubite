/** «Фото» (D-1253): разбор снимков в браузере — дубли, похожие, размытие и скрины. */
import type { DriveItem, DriveSource } from '../drive/api';

/** Оценка одного снимка. Только числа — по ним удобно проверять и показывать в таблице. */
export interface PhotoSignature {
  /** SHA-256 байтов файла: точный дубль. */
  sha: string;
  /** Перцептивный хеш для близких кадров (64 бита). */
  phash: string;
  /** Резкость 0..1: меньше — размытее. */
  sharpness: number;
  /** Размер файла, байт. */
  bytes: number;
  /** Ширина и высота, px. */
  width: number;
  height: number;
  /** Похоже на снимок экрана: имя или PNG без даты съёмки с пропорциями экрана. */
  screenshot: boolean;
}

/** Снимок ленты и его подпись. */
export interface PhotoEntry {
  item: DriveItem;
  signature: PhotoSignature;
}

export type PhotoKind = 'duplicate' | 'similar' | 'blurred' | 'screenshot';

export interface PhotoGroup {
  id: string;
  kind: PhotoKind;
  /** Почему снимки попали в группу. */
  reason: string;
  /** Для дублей и похожих: первый — «оригинал», остальные — к разбору. */
  items: PhotoEntry[];
  /** Что предлагается убрать по умолчанию (всегда можно снять). */
  suggested: string[];
}

export interface CleanupScan {
  images: PhotoEntry[];
  /** Снимки, которые не удалось прочитать, и почему. */
  failed: { id: string; name: string; reason: string }[];
  /** Не изображения: видео, папки и прочее. */
  skipped: { id: string; name: string; reason: string }[];
}

export interface AnalyzeOptions {
  source: Pick<DriveSource, 'content'>;
  signal?: AbortSignal;
  onProgress?: (done: number, total: number) => void;
}

/** Порог для «похожих»: доля общих битов перцептивного хеша. */
export const SIMILAR_DISTANCE = 0.91;
/** Порог размытия: ниже этой резкости снимок считается размытым. */
export const BLUR_THRESHOLD = 0.2;
/** Наибольшая сторона уменьшенной копии для разбора, px. */
export const ANALYSIS_SIDE = 64;

function toHex8(value: number): string {
  return (value >>> 0).toString(16).padStart(8, '0');
}

/** 64-битный перцептивный хеш dHash из 9×8 серых пикселей. */
export function phashFromGray(gray: ArrayLike<number>): string {
  let out = 0n;
  let bit = 0n;
  for (let y = 0; y < 8; y += 1) {
    for (let x = 0; x < 8; x += 1) {
      const left = gray[y * 9 + x] ?? 0;
      const right = gray[y * 9 + x + 1] ?? 0;
      if (right > left) out |= 1n << bit;
      bit += 1n;
    }
  }
  return out.toString(16).padStart(16, '0');
}

/** Доля одинаковых битов двух хешей: 1 — одинаковые, 0 — все разные. */
export function phashSimilarity(a: string, b: string): number {
  if (!/^[0-9a-f]{16}$/i.test(a) || !/^[0-9a-f]{16}$/i.test(b)) return 0;
  let x = BigInt('0x' + a) ^ BigInt('0x' + b);
  let same = 0;
  for (let i = 0; i < 64; i += 1) {
    if ((x & 1n) === 0n) same += 1;
    x >>= 1n;
  }
  return same / 64;
}

/**
 * Резкость 0..1 из серых пикселей (среднее |Лаплас|): размытие даёт около 0,
 * чёткая сцена — заметно больше порога.
 */
export function sharpnessFromGray(gray: ArrayLike<number>, width: number, height: number): number {
  if (width < 3 || height < 3) return 0;
  let sum = 0;
  let count = 0;
  for (let y = 1; y < height - 1; y += 1) {
    for (let x = 1; x < width - 1; x += 1) {
      const i = y * width + x;
      const v = gray[i] ?? 0;
      const lap =
        -4 * v +
        (gray[i - 1] ?? 0) +
        (gray[i + 1] ?? 0) +
        (gray[i - width] ?? 0) +
        (gray[i + width] ?? 0);
      sum += Math.abs(lap);
      count += 1;
    }
  }
  return count === 0 ? 0 : Math.min(1, sum / count / 120);
}

function hashBytes(bytes: Uint8Array): string {
  let h1 = 0x811c9dc5 ^ (bytes.length >>> 0);
  let h2 = 0x9e3779b9 ^ (bytes.length >>> 0);
  for (let i = 0; i < bytes.length; i += 1) {
    const b = bytes[i]!;
    h1 = Math.imul(h1 ^ b, 0x01000193) >>> 0;
    h2 = Math.imul(h2 ^ (b + i), 0x85ebca6b) >>> 0;
    h2 = (h2 << 13) | (h2 >>> 19);
  }
  return (
    toHex8(h1) +
    toHex8(h2) +
    toHex8((h1 ^ h2) >>> 0) +
    toHex8((h1 + Math.imul(h2, 0x27d4eb2d)) >>> 0)
  );
}

/** Хеш файла для поиска точных совпадений; в браузере с SubtleCrypto это SHA-256. */
export async function sha256Hex(data: ArrayBuffer | Uint8Array): Promise<string> {
  const bytes = data instanceof Uint8Array ? data : new Uint8Array(data);
  const subtle = typeof crypto !== 'undefined' ? crypto.subtle : undefined;
  if (subtle?.digest) {
    const digest = await subtle.digest(
      'SHA-256',
      bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength) as ArrayBuffer,
    );
    return Array.from(new Uint8Array(digest), (b) => b.toString(16).padStart(2, '0')).join('');
  }
  return hashBytes(bytes);
}

/** Имя похоже на снимок экрана: так его называют телефоны и ПК. */
export function looksLikeScreenshotName(name: string): boolean {
  return /(^|[-_ .(])(?:screenshot|screen[-_ ]?shot|screencap|скриншот|снимок[-_ ]?экрана|скрин[-_ ]?экрана)/i.test(
    name.trim(),
  );
}

/** Признак скрина: имя файла или PNG без даты съёмки с пропорциями экрана. */
export function isScreenshot(
  item: Pick<DriveItem, 'name' | 'mime' | 'taken_at'>,
  width: number,
  height: number,
): boolean {
  if (looksLikeScreenshotName(item.name)) return true;
  if (item.mime.toLowerCase() !== 'image/png') return false;
  if (item.taken_at) return false;
  if (width <= 0 || height <= 0) return false;
  const ratio = Math.max(width, height) / Math.min(width, height);
  return ratio >= 1.65 && ratio <= 2.5;
}

/** Можно ли разбирать этот элемент ленты. */
export function isImageItem(item: Pick<DriveItem, 'kind' | 'mime'>): boolean {
  return item.kind === 'file' && item.mime.trim().toLowerCase().startsWith('image/');
}

/** Подпись по готовым пикселям — без браузера и сети, удобно проверять в тестах. */
export async function signatureFromPixels(
  bytes: Uint8Array,
  pixels: ArrayLike<number>,
  width: number,
  height: number,
  options: { screenshot?: boolean } = {},
): Promise<PhotoSignature> {
  const gray9 = new Uint8Array(9 * 8);
  for (let y = 0; y < 8; y += 1) {
    for (let x = 0; x < 9; x += 1) {
      const px = Math.min(width - 1, Math.floor(((x + 0.5) / 9) * width));
      const py = Math.min(height - 1, Math.floor(((y + 0.5) / 8) * height));
      const i = (py * width + px) * 4;
      const r = pixels[i] ?? 0;
      const g = pixels[i + 1] ?? 0;
      const b = pixels[i + 2] ?? 0;
      gray9[y * 9 + x] = Math.round(0.299 * r + 0.587 * g + 0.114 * b);
    }
  }
  const small = new Uint8Array(width * height);
  for (let i = 0; i < width * height; i += 1) {
    const j = i * 4;
    small[i] = Math.round(
      0.299 * (pixels[j] ?? 0) + 0.587 * (pixels[j + 1] ?? 0) + 0.114 * (pixels[j + 2] ?? 0),
    );
  }
  return {
    sha: await sha256Hex(bytes),
    phash: phashFromGray(Array.from(gray9)),
    sharpness: sharpnessFromGray(small, width, height),
    bytes: bytes.length,
    width,
    height,
    screenshot: options.screenshot === true,
  };
}

/** Прочитать картинку в маленькую копию и снять серую сетку 64×64. */
export async function decodePixels(blob: Blob): Promise<{
  width: number;
  height: number;
  sampleWidth: number;
  sampleHeight: number;
  pixels: Uint8ClampedArray;
}> {
  const bitmap = await createImageBitmap(blob);
  try {
    if (bitmap.width <= 0 || bitmap.height <= 0) throw new Error('Пустой размер картинки');
    const scale = Math.min(1, ANALYSIS_SIDE / Math.max(bitmap.width, bitmap.height));
    const width = Math.max(1, Math.round(bitmap.width * scale));
    const height = Math.max(1, Math.round(bitmap.height * scale));
    const canvas = document.createElement('canvas');
    canvas.width = width;
    canvas.height = height;
    const ctx = canvas.getContext('2d', { willReadFrequently: true });
    if (!ctx) throw new Error('Браузер не дал холст для разбора снимка');
    ctx.drawImage(bitmap, 0, 0, width, height);
    const pixels = ctx.getImageData(0, 0, width, height).data;
    return {
      width: bitmap.width,
      height: bitmap.height,
      sampleWidth: width,
      sampleHeight: height,
      pixels,
    };
  } finally {
    bitmap.close?.();
  }
}

function abortError(): Error {
  return typeof DOMException !== 'undefined'
    ? new DOMException('Проверка отменена', 'AbortError')
    : Object.assign(new Error('Проверка отменена'), { name: 'AbortError' });
}

/**
 * Пройти по снимкам ленты и посчитать подписи. Сеть — только свой Диск за байтами:
 * никаких облачных сервисов и ИИ; всё остальное считается в браузере.
 */
export async function analyzeItems(
  items: readonly DriveItem[],
  options: AnalyzeOptions,
): Promise<CleanupScan> {
  const images: PhotoEntry[] = [];
  const failed: CleanupScan['failed'] = [];
  const skipped: CleanupScan['skipped'] = [];
  const candidates: DriveItem[] = [];
  for (const item of items) {
    if (isImageItem(item)) {
      candidates.push(item);
      continue;
    }
    const reason =
      item.kind !== 'file'
        ? 'Папка — не снимок'
        : item.mime.toLowerCase().startsWith('video/')
          ? 'Видео пока не проверяем'
          : 'Это не изображение';
    skipped.push({ id: item.id, name: item.name, reason });
  }

  const total = candidates.length;
  let done = 0;
  for (const item of candidates) {
    if (options.signal?.aborted) throw abortError();
    try {
      const response = await fetch(options.source.content(item), {
        credentials: 'include',
        ...(options.signal ? { signal: options.signal } : {}),
      });
      if (!response.ok) throw new Error(`Сервер ответил ${response.status}`);
      const blob = await response.blob();
      const bytes = new Uint8Array(await blob.arrayBuffer());
      const decoded = await decodePixels(blob);
      const sha = await sha256Hex(bytes);
      const gray9 = new Uint8Array(9 * 8);
      const { pixels, width, height, sampleWidth, sampleHeight } = decoded;
      // Уменьшенная копия уже не больше 64 px по длинной стороне.
      const small = new Uint8Array(sampleWidth * sampleHeight);
      for (let i = 0; i < sampleWidth * sampleHeight; i += 1) {
        const j = i * 4;
        small[i] = Math.round(
          0.299 * (pixels[j] ?? 0) + 0.587 * (pixels[j + 1] ?? 0) + 0.114 * (pixels[j + 2] ?? 0),
        );
      }
      for (let y = 0; y < 8; y += 1) {
        for (let x = 0; x < 9; x += 1) {
          const px = Math.min(sampleWidth - 1, Math.floor(((x + 0.5) / 9) * sampleWidth));
          const py = Math.min(sampleHeight - 1, Math.floor(((y + 0.5) / 8) * sampleHeight));
          gray9[y * 9 + x] = small[py * sampleWidth + px] ?? 0;
        }
      }
      images.push({
        item,
        signature: {
          sha,
          phash: phashFromGray(Array.from(gray9)),
          sharpness: sharpnessFromGray(small, width, height),
          bytes: bytes.length,
          width,
          height,
          screenshot: isScreenshot(item, width, height),
        },
      });
    } catch (error) {
      if (options.signal?.aborted || (error instanceof Error && error.name === 'AbortError')) {
        throw abortError();
      }
      failed.push({ id: item.id, name: item.name, reason: 'Не удалось прочитать снимок' });
    } finally {
      if (!options.signal?.aborted) {
        done += 1;
        options.onProgress?.(done, total);
      }
    }
  }
  return { images, failed, skipped };
}

function groupId(prefix: string, entries: PhotoEntry[]): string {
  return `${prefix}:${entries
    .slice(0, 2)
    .map((entry) => entry.item.id)
    .join('|')}`;
}

/**
 * Собрать группы: точные дубли по SHA-256, похожие по перцептивному хешу,
 * размытые по резкости и скрины. Один снимок может попасть в разные списки,
 * но выбор хранится по id и удаляется только выбранное.
 */
export function buildCleanupGroups(entries: readonly PhotoEntry[]): PhotoGroup[] {
  const groups: PhotoGroup[] = [];
  const exact = new Map<string, PhotoEntry[]>();
  for (const entry of entries) {
    const list = exact.get(entry.signature.sha) ?? [];
    list.push(entry);
    exact.set(entry.signature.sha, list);
  }
  const duplicateIds = new Set<string>();
  for (const list of exact.values()) {
    if (list.length < 2) continue;
    const ordered = [...list].sort((a, b) => {
      const byBytes = b.signature.bytes - a.signature.bytes;
      return byBytes !== 0 ? byBytes : a.item.id.localeCompare(b.item.id);
    });
    const [original, ...rest] = ordered;
    if (!original || rest.length === 0) continue;
    for (const item of ordered) duplicateIds.add(item.item.id);
    groups.push({
      id: groupId('duplicate', ordered),
      kind: 'duplicate',
      reason: `Одинаковые байты: ${rest.length === 1 ? 'один дубль' : `${rest.length} дубля`}. Оставляем самый полный файл.`,
      items: ordered,
      suggested: rest.map((entry) => entry.item.id),
    });
  }

  const remaining = entries.filter((entry) => !duplicateIds.has(entry.item.id));
  const used = new Set<string>();
  for (let i = 0; i < remaining.length; i += 1) {
    const first = remaining[i]!;
    if (used.has(first.item.id)) continue;
    const bucket = [first];
    for (let j = i + 1; j < remaining.length; j += 1) {
      const second = remaining[j]!;
      if (used.has(second.item.id)) continue;
      if (phashSimilarity(first.signature.phash, second.signature.phash) >= SIMILAR_DISTANCE) {
        bucket.push(second);
      }
    }
    if (bucket.length < 2) continue;
    bucket.sort(
      (a, b) => b.signature.sharpness - a.signature.sharpness || a.item.id.localeCompare(b.item.id),
    );
    const [original, ...rest] = bucket;
    if (!original || rest.length === 0) continue;
    for (const item of bucket) used.add(item.item.id);
    groups.push({
      id: groupId('similar', bucket),
      kind: 'similar',
      reason: 'Похожие кадры: ракурс или момент съёмки почти совпадают. Оставляем самый резкий.',
      items: bucket,
      suggested: rest.map((entry) => entry.item.id),
    });
  }

  for (const entry of remaining) {
    if (entry.signature.sharpness < BLUR_THRESHOLD && entry.signature.width >= 3) {
      groups.push({
        id: `blur:${entry.item.id}`,
        kind: 'blurred',
        reason: `Резкость ${Math.round(entry.signature.sharpness * 100)} из 100 — кадр похож на размытый.`,
        items: [entry],
        suggested: [entry.item.id],
      });
    }
  }

  for (const entry of remaining) {
    if (!entry.signature.screenshot) continue;
    groups.push({
      id: `screen:${entry.item.id}`,
      kind: 'screenshot',
      reason: 'Похоже на скриншот: имя файла или PNG без даты съёмки с пропорциями экрана.',
      items: [entry],
      suggested: [],
    });
  }

  return groups;
}

export const PHOTO_KIND_LABEL: Record<PhotoKind, string> = {
  duplicate: 'Дубли',
  similar: 'Похожие',
  blurred: 'Размытые',
  screenshot: 'Скрины',
};

/** Сколько групп каждого вида. */
export function cleanupCounts(groups: readonly PhotoGroup[]): Record<PhotoKind, number> {
  const out: Record<PhotoKind, number> = { duplicate: 0, similar: 0, blurred: 0, screenshot: 0 };
  for (const group of groups) out[group.kind] += 1;
  return out;
}

/** Подпись строки снимка в группе. */
export function cleanupReason(group: PhotoGroup, entry: PhotoEntry): string {
  const index = group.items.findIndex((one) => one.item.id === entry.item.id);
  if (group.kind === 'duplicate') return index === 0 ? 'Оставляем как оригинал' : group.reason;
  if (group.kind === 'similar') return index === 0 ? 'Оставляем как самый резкий' : group.reason;
  return group.reason;
}

/** Текст ограничений — один для экрана и тестов. */
export const CLEANUP_LIMITATIONS: readonly string[] = [
  'Всё считается в браузере: снимки не отправляются в облачные сервисы и ИИ.',
  'Проверяются только изображения; видео, папки и другие файлы пропускаются.',
  'Дубли ищутся по точному совпадению байтов, похожие — по отпечатку уменьшенной копии.',
  'Размытие — оценка по резкости; однотонные кадры и ночные снимки могут попасть сюда ошибочно.',
  'Скрины узнаём по имени файла или PNG без даты съёмки с пропорциями экрана — тоже приблизительно.',
  'Неподдерживаемый браузером формат (например, HEIC) не читается и попадает в пропущенные.',
  'Удаление идёт только в корзину и только для отмеченных снимков; навсегда ничего не стираем.',
];
