/**
 * Поддельный сервер «Диска» (DRIVE-001) для браузерных проверок: тот же договор,
 * что у `crates/qubite-server/src/drive` — `/api/v1/drive/**` и `/api/drive-link/**`,
 * с состоянием в памяти теста. Подключать после `mockAuth` (тот вешает `/api/**`).
 *
 * Стартовый набор — правдоподобный каталог: вложенные папки, 40 файлов, очень длинное
 * имя, имя без пробелов, картинки (оригинал — настоящий JPEG, превью рисуется в тесте и
 * отдаётся как SVG), видео, звук, PDF, текст, HEIC (готовая и неготовая картинка) и большой
 * ZIP. Даты — от фиксированного дня (`BASE`), чтобы снимки совпадали.
 *
 * Два разных сбоя. `offline(true)` — пропала сеть: обрываются все запросы. `storageOffline(true)` —
 * не отвечает хранилище: список, папки, поиск, корзина и ссылки работают, `usage` отдаёт
 * `online: false, free: 0`, а байты и загрузки — 503 `storage_offline`. `failNext('storage')` —
 * такой же 503 один раз.
 *
 * Тест управляет сервером через возвращаемый объект: `addFolder`, `addFile`, `addLink`,
 * `closeLink`, `failNext`, `offline`, `storageOffline`, `chunkDelay`; что лежит на Диске и что
 * загружено — в `items`, `uploads`, `links`, `find` и `stored`. Строки в `items` можно менять
 * на ходу: например, `preview = 'ready'` или `light = 'ready'`.
 */
import type { Page, Request, Route } from '@playwright/test';
import type { components } from '@qubite/api-client';
import { createHash } from 'node:crypto';
import { deflateSync } from 'node:zlib';

type Schemas = components['schemas'];
export type DriveChange = Schemas['DriveChange'];
export type DriveItem = Schemas['DriveItem'];
export type DriveCrumb = Schemas['DriveCrumb'];
export type DriveFolderNew = Schemas['DriveFolderNew'];
export type DriveIds = Schemas['DriveIds'];
export type DriveLink = Schemas['DriveLink'];
export type DriveLinkNew = Schemas['DriveLinkNew'];
export type DriveList = Schemas['DriveList'];
export type DriveMove = Schemas['DriveMove'];
export type DriveOne = Schemas['DriveOne'];
export type DriveOpen = Schemas['DriveOpen'];
export type DriveUpload = Schemas['DriveUpload'];
export type DriveUploadNew = Schemas['DriveUploadNew'];
export type DriveUsage = Schemas['DriveUsage'];
export type DriveShared = Schemas['DriveShared'];
export type DriveSort = Schemas['DriveSort'];
export type DriveView = Schemas['DriveView'];

export const GIB = 1024 * 1024 * 1024;
/** День, от которого считаются все даты стартового набора. */
export const BASE = '2026-12-20T09:00:00Z';
const BASE_TIME = Date.parse(BASE);
const HOUR = 60 * 60 * 1000;
const DAY = 24 * HOUR;
const MAX_NAME = 255;
const DEFAULT_QUOTA = 650 * GIB;
const DEFAULT_PAGE = 500;

export interface DriveMockOptions {
  /** Предел Диска в байтах. По умолчанию 650 ГиБ. */
  quota?: number;
  /** Сколько строк в одной странице списка и у гостя. По умолчанию 500, как на сервере. */
  pageSize?: number;
  /** Пустой Диск вместо стартового набора. */
  empty?: boolean;
}

/** Что можно завалить `failNext`: имя ответа мока; `storage` — ответ 503 `storage_offline`. */
export type DriveFailure =
  | 'list'
  | 'item'
  | 'folder'
  | 'change'
  | 'move'
  | 'trash'
  | 'restore'
  | 'delete'
  | 'empty'
  | 'usage'
  | 'uploads'
  | 'upload'
  | 'uploadGet'
  | 'chunk'
  | 'cancel'
  | 'content'
  | 'picture'
  | 'light'
  | 'archive'
  | 'share'
  | 'links'
  | 'unlink'
  | 'open'
  | 'sharedContent'
  | 'sharedPicture'
  | 'sharedLight'
  | 'sharedArchive'
  | 'storage';

/** Что можно задать файлу при добавлении в мок; остальное считается по аргументам и байтам. */
export type DriveFileOverrides = Pick<
  Partial<DriveItem>,
  | 'starred'
  | 'preview'
  | 'large'
  | 'light'
  | 'width'
  | 'height'
  | 'duration_ms'
  | 'taken_at'
  | 'modified_at'
  | 'created_at'
  | 'trashed_at'
> & {
  /** Свои байты; без них — настоящая картинка/звук/PDF/видео/ZIP по типу. */
  content?: Uint8Array;
  /** Тип файла; без него — по расширению. */
  mime?: string;
  /** Логический размер, если нужен файл больше своих байтов (например, для проверки списка). */
  size?: number;
};

/** Что можно задать папке при добавлении в мок. */
export type DriveFolderOverrides = Pick<
  Partial<DriveItem>,
  | 'starred'
  | 'preview'
  | 'large'
  | 'light'
  | 'width'
  | 'height'
  | 'duration_ms'
  | 'taken_at'
  | 'modified_at'
  | 'created_at'
  | 'trashed_at'
>;

export interface DriveMock {
  /** Все строки Диска, включая корзину. Можно менять (`preview` и т. п.) — ответы пересобираются. */
  items: DriveItem[];
  /** Загрузки, как отдаёт сервер; новые — в конец. */
  uploads: DriveUpload[];
  /** Все ссылки, включая закрытые. */
  links: DriveLink[];
  /** Отделить Диск от сети: все запросы обрываются, как при пропавшем интернете. */
  offline(value: boolean): this;
  /**
   * Хранилище не отвечает: список, папки, поиск, корзина и ссылки работают, `usage` отдаёт
   * `online: false, free: 0`, а файлы, картинки, архив и загрузки — 503 `storage_offline`.
   */
  storageOffline(value: boolean): this;
  /** Следующий запрос вида `kind` оборвать вместо ответа (`storage` — ответить 503). */
  failNext(kind: DriveFailure): this;
  /** Задержка перед ответом на кусок, мс. `chunkDelay(0)` убирает. */
  chunkDelay(ms: number): this;
  /** Папка в `parent` (нет — в корне); имя занято — «имя (2)». */
  addFolder(name: string, parent?: string | null, over?: DriveFolderOverrides): DriveItem;
  /** Файл в `parent`; байты — `content` или по типу файла; поля `over` применяются как есть. */
  addFile(name: string, parent?: string | null, over?: DriveFileOverrides): DriveItem;
  /** Найти строку по имени (в корзине тоже). */
  find(name: string): DriveItem | undefined;
  /** Байты файла по имени или id: что лежит в хранилище мока. */
  stored(idOrName: string): Uint8Array | undefined;
  /** Сразу сделать ссылку на файл или папку (по id или имени). */
  addLink(itemIdOrName: string, options?: DriveLinkNew & { expires_at?: string | null }): DriveLink;
  /** Закрыть ссылку по id или токену. */
  closeLink(idOrToken: string): void;
  /** Сделать ссылку просроченной: срок вышел только что. */
  expireLink(idOrToken: string): void;
}

const encoder = new TextEncoder();

/** Буфер без копии байтов: Playwright отдаёт Buffer как есть. */
const asBuffer = (data: Uint8Array): Buffer =>
  Buffer.isBuffer(data) ? data : Buffer.from(data.buffer, data.byteOffset, data.byteLength);

const escapeXml = (value: string) =>
  value
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&apos;');

/** Латинское имя на случай браузера без `filename*`: только безопасные знаки. */
const asciiName = (name: string) => {
  let out = '';
  for (const char of name) out += /^[A-Za-z0-9._-]$/.test(char) ? char : '_';
  return out || 'file';
};

/** Процентное кодирование для `filename*`: буквы, цифры и `-._` как есть. */
const encodeName = (name: string) => {
  let out = '';
  for (const byte of Buffer.from(name, 'utf8')) {
    const char = String.fromCharCode(byte);
    out += /^[A-Za-z0-9._-]$/.test(char)
      ? char
      : `%${byte.toString(16).toUpperCase().padStart(2, '0')}`;
  }
  return out;
};

/** `Content-Disposition`: запасное латинское имя и полное по RFC 5987. */
const contentDisposition = (kind: 'inline' | 'attachment', name: string) =>
  `${kind}; filename="${asciiName(name)}"; filename*=UTF-8''${encodeName(name)}`;

/** У архива запасное имя всегда `archive.zip`, полное — `<имя>.zip`. */
const archiveDisposition = (name: string) =>
  `attachment; filename="archive.zip"; filename*=UTF-8''${encodeName(`${name}.zip`)}`;

/** С каким типом можно показать файл прямо в браузере; `null` — только скачать. */
function shownAs(mime: string): string | null {
  const base = mime.split(';')[0]?.trim() ?? '';
  if (['image/png', 'image/jpeg', 'image/gif', 'image/webp', 'image/avif'].includes(base)) {
    return base;
  }
  if (base === 'application/pdf') return base;
  if (base === 'text/plain' || base === 'text/markdown' || base === 'text/csv') {
    return 'text/plain; charset=utf-8';
  }
  if (base.startsWith('video/') || base.startsWith('audio/')) return base;
  return null;
}

const json = (request: Request): unknown => {
  try {
    return request.postDataJSON();
  } catch {
    return {};
  }
};

const str = (value: unknown): string => (typeof value === 'string' ? value : '');

/** Настоящий SHA-256 содержимого: по нему работает быстрый путь загрузки и сверка хеша. */
const shaOf = (data: Uint8Array | string): string =>
  createHash('sha256').update(data).digest('hex');

const CSP_SANDBOX = "default-src 'none'; sandbox";
/** У PDF без `sandbox`: иначе просмотрщик браузера не работает. */
const CSP_PDF = "default-src 'none'";
const NO_CACHE = 'private, no-cache';
const IMMUTABLE = 'private, max-age=31536000, immutable';

/** «фото 2» раньше «фото 10», без учёта регистра — как на сервере. */
function naturalLess(a: string, b: string): boolean {
  const left = a.toLowerCase().match(/\d+|\D+/g) ?? [];
  const right = b.toLowerCase().match(/\d+|\D+/g) ?? [];
  for (let i = 0; i < Math.max(left.length, right.length); i++) {
    const p = left[i] ?? '';
    const q = right[i] ?? '';
    const pn = /^\d+$/.test(p) ? Number(p) : null;
    const qn = /^\d+$/.test(q) ? Number(q) : null;
    if (pn !== null && qn !== null) {
      if (pn !== qn) return pn < qn;
      continue;
    }
    if (p !== q) return p < q;
  }
  return false;
}

/** Сортировка списка: папки сверху при любой сортировке, при равенстве — по id. */
function sorted(list: DriveItem[], sort: DriveSort, foldersFirst: boolean): DriveItem[] {
  const compare = (a: DriveItem, b: DriveItem): number => {
    if (foldersFirst && a.kind !== b.kind) return a.kind === 'folder' ? -1 : 1;
    if (sort === 'modified') {
      const byDate = b.modified_at.localeCompare(a.modified_at);
      if (byDate !== 0) return byDate;
    } else if (sort === 'size') {
      if (a.size !== b.size) return b.size - a.size;
    } else {
      if (naturalLess(a.name, b.name)) return -1;
      if (naturalLess(b.name, a.name)) return 1;
    }
    return a.id.localeCompare(b.id);
  };
  return [...list].sort(compare);
}

/** Число знаков (code points), а не UTF-16 единиц — как `chars().count()` на сервере. */
function charCount(value: string): number {
  let count = 0;
  const iterator = value[Symbol.iterator]();
  while (!iterator.next().done) count += 1;
  return count;
}

/** Первые `limit` знаков строки: обычные имена режутся без посимвольного обхода. */
function takeChars(value: string, limit: number): string {
  if (limit <= 0) return '';
  if (value.length <= limit) return value;
  let out = '';
  let count = 0;
  for (const char of value) {
    if (count >= limit) break;
    out += char;
    count += 1;
  }
  return out;
}

/** «имя (2).jpg»: номер перед расширением, имя не длиннее 255 знаков — как на сервере. */
function numbered(name: string, n: number): string {
  if (n === 1) return name;
  const suffix = ` (${n})`;
  const suffixLength = suffix.length;
  const dot = name.lastIndexOf('.');
  const hasExt = dot > 0 && dot + 1 < name.length;
  let stem = hasExt ? name.slice(0, dot) : name;
  let ext = hasExt ? name.slice(dot) : '';
  // Если расширение само не влезает с номером, номер ставим в конец всего имени.
  if (suffixLength + charCount(ext) >= MAX_NAME) {
    stem = name;
    ext = '';
  }
  const room = MAX_NAME - suffixLength - charCount(ext);
  return `${takeChars(stem, room)}${suffix}${ext}`;
}

/** Тип файла по расширению (сервер смотрит ещё и первые байты). */
function mimeFor(name: string): string {
  const ext = name.slice(name.lastIndexOf('.') + 1).toLowerCase();
  switch (ext) {
    case 'jpg':
    case 'jpeg':
      return 'image/jpeg';
    case 'png':
      return 'image/png';
    case 'gif':
      return 'image/gif';
    case 'webp':
      return 'image/webp';
    case 'avif':
      return 'image/avif';
    case 'heic':
    case 'heif':
      return 'image/heic';
    case 'svg':
      return 'image/svg+xml';
    case 'webm':
      return 'video/webm';
    case 'mp4':
    case 'm4v':
      return 'video/mp4';
    case 'mov':
      return 'video/quicktime';
    case 'mkv':
      return 'video/x-matroska';
    case 'wav':
      return 'audio/wav';
    case 'mp3':
      return 'audio/mpeg';
    case 'ogg':
      return 'audio/ogg';
    case 'flac':
      return 'audio/flac';
    case 'pdf':
      return 'application/pdf';
    case 'txt':
    case 'md':
    case 'csv':
      return 'text/plain';
    case 'json':
      return 'application/json';
    case 'zip':
      return 'application/zip';
    case 'docx':
      return 'application/vnd.openxmlformats-officedocument.wordprocessingml.document';
    default:
      return 'application/octet-stream';
  }
}

// ---------------------------------------------------------------- рисунки, звук, PDF, ZIP

/** Превью картинки, нарисованное в тесте: `/picture` отдаёт его как `image/svg+xml`. */
const svgPicture = (title: string, hue: number): Uint8Array => {
  const caption = escapeXml(title.length > 54 ? `${title.slice(0, 51)}…` : title);
  const svg = `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1024 768">
<defs><linearGradient id="g" x1="0" y1="0" x2="1" y2="1"><stop offset="0" stop-color="hsl(${hue} 68% 76%)"/><stop offset="1" stop-color="hsl(${(hue + 75) % 360} 62% 60%)"/></linearGradient></defs>
<rect width="1024" height="768" fill="url(#g)"/>
<circle cx="${300 + (hue % 230)}" cy="268" r="172" fill="hsl(${(hue + 170) % 360} 58% 34%)" opacity="0.9"/>
<rect x="96" y="560" width="832" height="64" rx="32" fill="#fff" opacity="0.92"/>
<text x="130" y="602" font-family="sans-serif" font-size="30" font-weight="bold" fill="#263238">${caption}</text>
</svg>`;
  return encoder.encode(svg);
};

const hslRgb = (hue: number, saturation: number, lightness: number): [number, number, number] => {
  const c = (1 - Math.abs(2 * lightness - 1)) * saturation;
  const hp = (((hue % 360) + 360) % 360) / 60;
  const x = c * (1 - Math.abs((hp % 2) - 1));
  const [r, g, b] =
    hp < 1
      ? [c, x, 0]
      : hp < 2
        ? [x, c, 0]
        : hp < 3
          ? [0, c, x]
          : hp < 4
            ? [0, x, c]
            : hp < 5
              ? [x, 0, c]
              : [c, 0, x];
  const m = lightness - c / 2;
  return [Math.round((r + m) * 255), Math.round((g + m) * 255), Math.round((b + m) * 255)];
};

/** Настоящий PNG 160×120: им проверяют картинки, добавленные без своих байтов. */
function pngBytes(hue: number): Uint8Array {
  const width = 160;
  const height = 120;
  const rows = Buffer.alloc((width * 3 + 1) * height);
  const [r0, g0, b0] = hslRgb(hue, 0.55, 0.86);
  const [r1, g1, b1] = hslRgb(hue + 75, 0.62, 0.62);
  for (let y = 0; y < height; y++) {
    const at = y * (width * 3 + 1);
    rows[at] = 0;
    for (let x = 0; x < width; x++) {
      const t = (x / width) * 0.6 + (y / height) * 0.4;
      const pos = at + 1 + x * 3;
      rows[pos] = Math.round(r0 * (1 - t) + r1 * t);
      rows[pos + 1] = Math.round(g0 * (1 - t) + g1 * t);
      rows[pos + 2] = Math.round(b0 * (1 - t) + b1 * t);
    }
  }
  const chunk = (type: string, data: Uint8Array): Buffer => {
    const out = Buffer.alloc(12 + data.length);
    out.writeUInt32BE(data.length, 0);
    out.write(type, 4, 4, 'ascii');
    Buffer.from(data).copy(out, 8);
    out.writeUInt32BE(crc32(out.subarray(4, 8 + data.length)), 8 + data.length);
    return out;
  };
  const header = Buffer.alloc(13);
  header.writeUInt32BE(width, 0);
  header.writeUInt32BE(height, 4);
  header[8] = 8;
  header[9] = 2;
  return Buffer.concat([
    Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]),
    chunk('IHDR', header),
    chunk('IDAT', deflateSync(rows)),
    chunk('IEND', new Uint8Array(0)),
  ]);
}

/** Настоящие JPEG 160×120 четырёх тонов: оригинал фото, а не превью. */
const PHOTO_JPEGS: readonly Buffer[] = [
  '/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAA4KCw0LCQ4NDA0QDw4RFiQXFhQUFiwgIRokNC43NjMuMjI6QVNGOj1OPjIySGJJTlZY' +
    'XV5dOEVmbWVabFNbXVn/2wBDAQ8QEBYTFioXFypZOzI7WVlZWVlZWVlZWVlZWVlZWVlZWVlZWVlZWVlZWVlZWVlZWVlZWVlZWVlZ' +
    'WVlZWVlZWVn/wAARCAB4AKADASIAAhEBAxEB/8QAGgABAAIDAQAAAAAAAAAAAAAAAAEFAgMEBv/EADAQAQACAQIEAwUIAwAAAAAA' +
    'AAABAgMEEQUhMUESIlETUmFxkRUjMjRCcsHRseHw/8QAGgEBAQADAQEAAAAAAAAAAAAAAgEAAwUEBv/EAB4RAQEBAAICAwEAAAAA' +
    'AAAAAAABAgMRBDESIUET/9oADAMBAAIRAxEAPwDpAeN9BaJBBtAEG0AQbQEoNAECgCDaAINokGDaAINrBIN7o2jRqdVj01fNO95j' +
    'eKx3ZajNXT4ZyW57dI36yoMmS2XJa9utp3LOe3j8nyP5zrPtuy67UZf1zSPSnJzA3SdOTretXvVbcWfLhn7u9q99u30WOk4lFvJq' +
    'Jitu1u0/NUg3Mp8fNvF+q9QK7heq8dYwX/FWPLO/WPRYvPqdXp1Mck3n5QABloAwbRIINoAg2gCDaxAb3RtVfF8nPHijf3p/j+VY' +
    '7+L/AJqv7I/zLgb8+nE8m28tACaABjG3T5fY56ZOflnnt6d3o3l3qGjl/Ht8W/VgA0vVaJBBtAEG0AQbRIINrABvdK1wcWxeLBXJ' +
    'G/knn8p/6FO9PMRaJiYiYnlMSo9bo74Mk2rWZxTziY7fCW3j1+OZ5fFe/nHIA2vCAzx475b+HHWbT6Qxfbfw/F7XWU67V807fD/e' +
    'y+aNHpo02GK8pvPO0x3b3l5NfKujw4+GfsShLW2UAQLQBBtEgg2gCDawAb3StCYi0TExExPKYnukYFV+XheK0747Wx/DrDm+ys/v' +
    '4/rP9LkKcmo82uDjv4q8XCZ65skfKn9u/Bp8enp4cddt+sz1ltB1u32uePOPUASBUAQbQBAtEgg2gCDaAMG1gkG90rQBAtAEGgJQ' +
    'aAINoAg2iQQLQBBtAGDaAINrEBvdK0AQKAlBoAg2gCDaAlBtAGBaAINoAg2iQQbWADe6VAEGpAYNAECgCDUgINAEGgCBRIINAEGv' +
    '/9k=',
  '/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAA4KCw0LCQ4NDA0QDw4RFiQXFhQUFiwgIRokNC43NjMuMjI6QVNGOj1OPjIySGJJTlZY' +
    'XV5dOEVmbWVabFNbXVn/2wBDAQ8QEBYTFioXFypZOzI7WVlZWVlZWVlZWVlZWVlZWVlZWVlZWVlZWVlZWVlZWVlZWVlZWVlZWVlZ' +
    'WVlZWVlZWVn/wAARCAB4AKADASIAAhEBAxEB/8QAGgABAQADAQEAAAAAAAAAAAAAAQACAwUGBP/EADMQAQABAwIDAwgLAAAAAAAA' +
    'AAABAgMRBCEFMUESUdETIiMycZGhsRUzNEJSYXOBweHw/8QAGQEBAQEBAQEAAAAAAAAAAAAAAQIEAAMF/8QAHhEBAQEAAgIDAQAA' +
    'AAAAAAAAAAECAxEhMRITMkH/2gAMAwEAAhEDEQA/APUBB8RjQQUEEFQIIKgQQMCCCoExLFUCCkKgQQVAggoOmCxYI0IIKgQQMCEo' +
    'KgTi8R41Tb9HpJprq3ia5jaPZ3/Jcd1/k6J0lv1qo8+qJ5R3f7p7Xnmjj4/7XpjHfmt9/V39TPprtVcZzjO3u5NCT3ez7bHFNXZn' +
    '62bkZzi5vn9+bv6PX2dZT5k4uRGaqJ5x4vJtlm7VZvUXKJxVTOYTcSo1iV7ANOk1NOq09N2nbO0xnlLa8umS+EEFBBBUDqBB8+NA' +
    'BYqgQQUEEFB43WX51Oru3t8VVbZjp0+DQk2taSTnJJOc7PAb292xOcevHyn+HYcHgX2yv9OfnDuvPU8snL+kEHR5IIKDqBBgjQgh' +
    'KgAWKgggqB5Xi1nyPELvPs1z24zPPPP45fE9ZxDSU6zTzRtFyN6Kp6S8vds3LFc0XaJoq7phoxruNONdxrSS1pJ9ug0Nepu01VUz' +
    'FmN5mfvflDhbJO66PBLXY01d2c5uTt7I/vLoqIimmIpiIiNoiOiR7Yta+V7AQMQggqB1JCDA0KQgQAWKoEEFBNGq0tnVUdm7TnHK' +
    'Y5w3BUd304t/gc5zYuxjPKvxjwafoXU/jte+fB3w9Jqr+3TmWeDWaJzdrquT3erDoxEU0xFMRERtER0Id7eetXXtBBSExIUAEC51' +
    'AgwPdBBUCYkSoCQgqBBBUcggqBBBQQQIQQUExIVA6YQYI90EJVApCCo4BBUCCCoEECEEFBBBQQQVAggqB0wk+fGgBJUAEpKgDFJQ' +
    'ASUAElABJQASMACSgAkoP//Z',
  '/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAA4KCw0LCQ4NDA0QDw4RFiQXFhQUFiwgIRokNC43NjMuMjI6QVNGOj1OPjIySGJJTlZY' +
    'XV5dOEVmbWVabFNbXVn/2wBDAQ8QEBYTFioXFypZOzI7WVlZWVlZWVlZWVlZWVlZWVlZWVlZWVlZWVlZWVlZWVlZWVlZWVlZWVlZ' +
    'WVlZWVlZWVn/wAARCAB4AKADASIAAhEBAxEB/8QAGgABAQEBAQEBAAAAAAAAAAAAAgABBgUEA//EAC4QAQEAAgECBAMGBwAAAAAA' +
    'AAEAAgMRBCEFEhMxIkFRFDJhgbHwMzQ1QnFykf/EABoBAQEAAwEBAAAAAAAAAAAAAAIBAAMEBQb/xAAfEQEBAQABBQEBAQAAAAAA' +
    'AAAAAQIDBBESITEiQWH/2gAMAwEAAhEDEQA/AOlWK0sVux8/IlitqxWpSJYrSxWpSJYrSxWpSJYrSxWpSJYrasVqcjFsWlitSkSx' +
    'WlitSkSxWlithSJYrS2LUpHRLFaWK2h50iWK0sVqUiWK0ti1KRi357dmGrXlnsyMcce6s1uc8U637Tt9PD+HrXh5+8/WHJuYndt4' +
    '8eV7P26vxfZlscemTHA/uTu/9+V5uezPZlzszyzfbnJ5hVw63rX125zM/CxyywyMsMnHI9keG+3p/E92vINr6mHs8+5+/wAb4Kpn' +
    'dz8q3Mv10uvdhuw8+vIyx9rVvB6PqXptvm4XF7ZF7nmEEeR9kvQ4uTzn+ufWPGpYrasVtzJEsVpYrUpEsVpYrUpHRLFbVitoebIl' +
    'itLFanIlitLFalI/Drd3odJt2HPIduPkvYuWuj8V/p+38v1LnLj6i/qR18E9Kqq5m9VVWMV7XQbfU6XHn3x+H9/leLer4Z/LZf7v' +
    '6F0dNf2G56fYsVpYrei1yJYrasVqUjFsWlitSkdEsVpYraHmyJYrasVqcjFsWlithSDtxNmvPB54yEeLls8XDPLHI4yxeEupW83x' +
    'Po3cerqxPOfeD3yLRz8d1O8/jfxa7XtXjVaiKIidkbLhdKqqsYr2+nw9LRhg+4d/83ydF0qZertx44+6J35+t9y3f03Hc/qter39' +
    'JYrSxW60kSxWlitSkSxWlitSkdGsVpYraHmyJYrSxWw5EsVpbFqUjFitqxWpR83UdHp35ebITL64vvfDn4ZsH4NmKfj2vVWK2vXD' +
    'jXuxsmrHl4+G7OfizwD6nLfTp6PVqTLvlkfN+TfSsVrnhxn3IXlalitLYtuWRixW1YrUpEsVpYrUpEsVpYrYUjolitqxW0PNkSxW' +
    'litTkSxWlitSiWK0sVqUiWK2rFalIxbFpYrUpEsVpYrU5EsVpYrYUiWK2rFalIxYrasVqUjolitLFbQ82RLFbVitTjFsWlitSkSx' +
    'WlitSkSxWlitSkSxWlsWpSMWxaWK2HIlitLFalIlitLFalIlitLYtSkdEsVqrQ82CsVqqlBWK1VhQVitVU4xYrVVKCsVqqlBWK1V' +
    'SgrFaqpxixWqqUFYrVVKP//Z',
  '/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAA4KCw0LCQ4NDA0QDw4RFiQXFhQUFiwgIRokNC43NjMuMjI6QVNGOj1OPjIySGJJTlZY' +
    'XV5dOEVmbWVabFNbXVn/2wBDAQ8QEBYTFioXFypZOzI7WVlZWVlZWVlZWVlZWVlZWVlZWVlZWVlZWVlZWVlZWVlZWVlZWVlZWVlZ' +
    'WVlZWVlZWVn/wAARCAB4AKADASIAAhEBAxEB/8QAGQABAQEBAQEAAAAAAAAAAAAAAAEEAgMF/8QALRABAAICAQIDBAsAAAAAAAAA' +
    'AAECAxEEMVESIWEFEyJBMjNCQ1JxcoGhwdH/xAAZAQEBAAMBAAAAAAAAAAAAAAABAgMEBQD/xAAfEQEBAQACAgIDAAAAAAAAAAAA' +
    'AQIDERIhBDETQWH/2gAMAwEAAhEDEQA/APZBHbbgCJIgJpEESQETSAgIgJpEESQESRASWxBG+1wETSIOcl4x0m9ukRtNvRc5s1MN' +
    'd3nW+kd3zcvMy3mdT4K9o/155ss5sk3ny30js83N5ee6vU+mjyc11ep9LMzMzMzuZdUyXxzulpr+TgYO/wBsPfXttwc2d6zdPxRD' +
    'bExMbidxL4rXws/hn3Vukz5T2bPFzXvx02+HnvfjpvQRst0BEkBEkQE0tYI6Fa4gJIx+0L+HFWkfan+Ia2H2l93+/wDTBz3rjrHz' +
    'esVgActzgB54WJmtomOsecIPPPr1tFqxaOkxtXGH6mn6YdOjL6dnPuAIFCAmkQRNLYio32uICaRn5tPHx7a61+J7ojU8pYNZ8p0+' +
    'INXL480tN6V+CflHyZXL1m5vVczebm9UASkd4qe8yVr3lzETadREzPaH0ONh91TdteOevp6MnHjyrNw8d3r+PYEbldURUTSICaUB' +
    'ElsQG/WuICSIIKRmycPHaZmu6T6dGlGPWZr7GsZ16sYJ4WTflaulpwrb+O0RHo2jF+HDFPj8byxYaYvox595egivU9RnzmSdQBBV' +
    'iAmkQRLwCAtiA32AQRNICJpEBJEBNeQESoRUTXhBAQESRATS2IDfrAgImkQEvCAmkQRJAQUiAkiCJpARJEBNLYgOhWugCSiAkiAk' +
    'oAmlEBJEBNKAClEBNIgJpf/Z',
].map((image) => Buffer.from(image, 'base64'));

/** Настоящие короткие GIF и WebP 16×12: для addFile без своих байтов. */
const GIF_BYTES = Buffer.from(
  'R0lGODdhEAAMAIEAAHiq0gAAAAAAAAAAACwAAAAAEAAMAAAIGQABCBxIsKDBgwgTKlzIsKHDhxAjSpwoMCAAOw==',
  'base64',
);
const WEBP_BYTES = Buffer.from(
  'UklGRjQAAABXRUJQVlA4ICgAAADQAQCdASoQAAwAAUAmJZgCdLoB+AADsAD+7a/f848m9nl/25MvNtgA',
  'base64',
);

/** Настоящий короткий WAV: браузер может его проиграть. */
const wavBytes = (durationMs: number, sampleRate: number, frequency: number): Uint8Array => {
  const frames = Math.floor((durationMs / 1000) * sampleRate);
  const bytes = new Uint8Array(44 + frames * 2);
  const view = new DataView(bytes.buffer);
  const text = (at: number, value: string) => {
    for (let i = 0; i < value.length; i++) view.setUint8(at + i, value.charCodeAt(i));
  };
  text(0, 'RIFF');
  view.setUint32(4, 36 + frames * 2, true);
  text(8, 'WAVE');
  text(12, 'fmt ');
  view.setUint32(16, 16, true);
  view.setUint16(20, 1, true);
  view.setUint16(22, 1, true);
  view.setUint32(24, sampleRate, true);
  view.setUint32(28, sampleRate * 2, true);
  view.setUint16(32, 2, true);
  view.setUint16(34, 16, true);
  text(36, 'data');
  view.setUint32(40, frames * 2, true);
  for (let i = 0; i < frames; i++) {
    const sample = Math.sin((2 * Math.PI * frequency * i) / sampleRate) * 2600;
    view.setInt16(44 + i * 2, Math.round(sample), true);
  }
  return bytes;
};

/** Настоящий PDF на одну страницу: смещения xref посчитаны, текст ASCII. */
const pdfBytes = (text: string): Uint8Array => {
  const content = `BT /F1 22 Tf 110 640 Td (${text}) Tj ET`;
  const objects = [
    '<< /Type /Catalog /Pages 2 0 R >>',
    '<< /Type /Pages /Kids [3 0 R] /Count 1 >>',
    '<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Resources << /Font << /F1 5 0 R >> >> /Contents 4 0 R >>',
    `<< /Length ${content.length} >>\nstream\n${content}\nendstream`,
    '<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>',
  ];
  let body = '%PDF-1.4\n';
  const offsets: number[] = [];
  objects.forEach((object, i) => {
    offsets.push(body.length);
    body += `${i + 1} 0 obj\n${object}\nendobj\n`;
  });
  const xref = body.length;
  body += `xref\n0 ${objects.length + 1}\n0000000000 65535 f \n`;
  for (const offset of offsets) body += `${String(offset).padStart(10, '0')} 00000 n \n`;
  body += `trailer\n<< /Size ${objects.length + 1} /Root 1 0 R >>\nstartxref\n${xref}\n%%EOF`;
  return encoder.encode(body);
};

const crcTable = (() => {
  const table = new Uint32Array(256);
  for (let n = 0; n < 256; n++) {
    let c = n;
    for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
    table[n] = c;
  }
  return table;
})();

function crc32(data: Uint8Array): number {
  let crc = 0xffffffff;
  for (let i = 0; i < data.length; i++) {
    crc = crcTable[(crc ^ data[i]!) & 0xff]! ^ (crc >>> 8);
  }
  return (crc ^ 0xffffffff) >>> 0;
}

/** ZIP без сжатия, имена в UTF-8, CRC заранее: хватает для скачивания и проверок. */
function zipBytes(entries: { path: string; data: Uint8Array }[]): Uint8Array {
  const locals: Buffer[] = [];
  const centrals: Buffer[] = [];
  let offset = 0;
  for (const entry of entries) {
    const name = Buffer.from(entry.path, 'utf8');
    const crc = crc32(entry.data);
    const size = entry.data.length;
    const local = Buffer.alloc(30);
    local.writeUInt32LE(0x04034b50, 0);
    local.writeUInt16LE(20, 4);
    local.writeUInt16LE(0x0800, 6);
    local.writeUInt16LE(0, 8);
    local.writeUInt16LE(0, 10);
    local.writeUInt16LE(0, 12);
    local.writeUInt32LE(crc, 14);
    local.writeUInt32LE(size, 18);
    local.writeUInt32LE(size, 22);
    local.writeUInt16LE(name.length, 26);
    local.writeUInt16LE(0, 28);
    locals.push(local, name, asBuffer(entry.data));
    const central = Buffer.alloc(46);
    central.writeUInt32LE(0x02014b50, 0);
    central.writeUInt16LE(20, 4);
    central.writeUInt16LE(20, 6);
    central.writeUInt16LE(0x0800, 8);
    central.writeUInt16LE(0, 10);
    central.writeUInt16LE(0, 12);
    central.writeUInt16LE(0, 14);
    central.writeUInt32LE(crc, 16);
    central.writeUInt32LE(size, 20);
    central.writeUInt32LE(size, 24);
    central.writeUInt16LE(name.length, 28);
    central.writeUInt16LE(0, 30);
    central.writeUInt16LE(0, 32);
    central.writeUInt16LE(0, 34);
    central.writeUInt16LE(0, 36);
    central.writeUInt32LE(0, 38);
    central.writeUInt32LE(offset, 42);
    centrals.push(central, name);
    offset += 30 + name.length + size;
  }
  const directory = Buffer.concat(centrals);
  const end = Buffer.alloc(22);
  end.writeUInt32LE(0x06054b50, 0);
  end.writeUInt16LE(0, 4);
  end.writeUInt16LE(0, 6);
  end.writeUInt16LE(entries.length, 8);
  end.writeUInt16LE(entries.length, 10);
  end.writeUInt32LE(directory.length, 12);
  end.writeUInt32LE(offset, 16);
  end.writeUInt16LE(0, 20);
  return Buffer.concat([...locals, directory, end]);
}

/** Короткий настоящий WebM (7,5 КБ): играет в Firefox и Chromium. */
const VIDEO_BASE64 =
  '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y7ouy7awq65r26bqyrory3RZtV3f9m266rq2r8qur7uybOuu7eqybtu+75mmLJuqKdumqsqyLLu2bcuyL4ym6dqmq9qyqbqy7bqursuybNuiacqyqbqubaqmLMuybPuyLNu26sq67Nqy7buuLNuybQu77Aqzr7qyrbuybQurq9q27Ns+W1d1VQAAwIADAECACWWg0JCVAEAUAABgDGOMQWiUcs45CI1SzjkHIXMOQgipZM5BCKGkzDkIpaSUOQehlJRCCKWk1FoIoZSUWisAAKDAAQAgwAZNicUBCg1ZCQCkAgAYHEfTTNN1ZdkYFssSRVWVZds2hsWyRFFVZdm2hWMTRVWVZdvWdTRRVFVZtm3dV45TVWXZtn1dODJVVZZtW9d9I1WWbVvXhaGSKsu2beu+UUm2bV03huOoJNu27vu+cSzxhaGwLJXwlV84KoEAAPAEBwCgAhtWRzgpGgssNGQlAJABAAAYpJRRSimjlFJKKcaUUowJAAAYcAAACDChDBQasiIAiAIAAJxzzjnnnHPOOeecc84555xzzjnnGGOMMcYYY4wxxhhjjDHGGGOMMcYYY4wxxhhjjDHGBADsRDgA7ERYCIWGrAQAwgEAAIQUgpJSKaWUEjnnpJRSSimllMhBCKWUUkoppUTSSSmllFJKKaVxUEoppZRSSimhlFJKKaWUUkoJpZRSSimllFJKKaWUUkoppZRSSimllFJKKaWUUkoppZRSSimllFJKKaWUUkoppZRSSimllFJKKaWUUkoppZRSSimllFJKKaWUUkoppZRSSimllFJKAQAmDw4AUAk2zrCSdFY4GlxoyEoAIDcAAFCKOcYklJBKSCWEEErlGITOSQkptVZCCq2ECjponaOQUkutlZRKSZmEEEIooYRSWikltVIyCKGEUEoIIaVSSgmhZVBCCiWUlFJJLbRUSskghFBaCamV1FoKJZWUQSmphJJSKq21lEpKrYPSUimttdZKSiGVllIHpaSWUimltRZKa621TlIpLaTWUmutlVZKKZ2llEpJrbWWWmsppVZCKa200lopJbXWUmstldRaS62l1lJrraXWSiklpZZaa621lloqKbWUQimllZJCaqml1koqLYTQUkmllVZaaymllEooJZWUWiqptZZSaKWF0kpJJaWWSioppdRSKqGUElIqoZXUUmuppZZKKi211FIrqZSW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';
const VIDEO_BYTES = new Uint8Array(Buffer.from(VIDEO_BASE64, 'base64'));

interface BigZip {
  data: Uint8Array;
  sha: string;
}

let bigZipSeed: BigZip | null = null;

/** Большой настоящий ZIP на 12 МБ: собирается один раз на процесс. */
const bigZipBytes = (): BigZip => {
  if (!bigZipSeed) {
    const payload = Buffer.alloc(12 * 1024 * 1024);
    const chunk = Buffer.alloc(64 * 1024);
    for (let i = 0; i < chunk.length; i++) chunk[i] = (i * 131 + (i >>> 8)) & 0xff;
    for (let at = 0; at < payload.length; at += chunk.length) {
      chunk.copy(payload, at, 0, Math.min(chunk.length, payload.length - at));
    }
    const data = zipBytes([{ path: 'содержимое.txt', data: payload }]);
    bigZipSeed = { data, sha: shaOf(data) };
  }
  return bigZipSeed;
};

/** Настоящие байты файла по типу, когда тест не передал свои. */
function defaultFileBytes(name: string, mime: string): Uint8Array {
  if (mime === 'image/jpeg') return PHOTO_JPEGS[0]!;
  if (mime === 'image/png') return pngBytes(200);
  if (mime === 'image/gif') return GIF_BYTES;
  if (mime === 'image/webp') return WEBP_BYTES;
  if (mime === 'image/svg+xml') return svgPicture(name, 200);
  if (mime.startsWith('audio/')) return wavBytes(500, 8000, 440);
  if (mime.startsWith('video/')) return VIDEO_BYTES;
  if (mime === 'application/pdf') return pdfBytes('Qubite Drive - PDF');
  if (mime === 'application/zip') return bigZipBytes().data;
  return encoder.encode(`Файл «${name}».`);
}

// ---------------------------------------------------------------- стартовый набор

interface SeedResult {
  items: DriveItem[];
  bytes: Map<string, Uint8Array>;
  shas: Map<string, string>;
}

/** 5 папок и 40 файлов: всё, что нужно для списков, просмотра и гостя. */
function seed(): SeedResult {
  const items: DriveItem[] = [];
  const bytes = new Map<string, Uint8Array>();
  const shas = new Map<string, string>();
  let n = 0;
  let fileIndex = 0;
  const uid = () => `00000000-0000-4000-8000-${String(++n).padStart(12, '0')}`;
  const folder = (name: string, parent: string | null): string => {
    const at = new Date(BASE_TIME - 30 * DAY).toISOString();
    const id = uid();
    items.push({
      id,
      parent_id: parent,
      kind: 'folder',
      name,
      size: 0,
      mime: '',
      starred: false,
      modified_at: at,
      created_at: at,
      trashed_at: null,
      shared: false,
      preview: 'none',
      large: false,
      light: 'none',
      width: null,
      height: null,
      duration_ms: null,
      taken_at: null,
    });
    return id;
  };
  const file = (
    parent: string | null,
    name: string,
    mime: string,
    data: Uint8Array,
    over: Partial<DriveItem> = {},
    knownSha?: string,
  ): DriveItem => {
    fileIndex += 1;
    const id = uid();
    const at = new Date(BASE_TIME - (fileIndex + 1) * HOUR - 17 * 60 * 1000).toISOString();
    const item: DriveItem = {
      id,
      parent_id: parent,
      kind: 'file',
      name,
      size: data.length,
      mime,
      starred: false,
      modified_at: at,
      created_at: at,
      trashed_at: null,
      shared: false,
      preview: 'none',
      large: false,
      light: 'none',
      width: null,
      height: null,
      duration_ms: null,
      taken_at: null,
      ...over,
    };
    items.push(item);
    bytes.set(id, data);
    shas.set(id, knownSha ?? shaOf(data));
    return item;
  };
  const photo = (parent: string | null, name: string, hue: number, over: Partial<DriveItem> = {}) =>
    file(parent, name, 'image/jpeg', PHOTO_JPEGS[Math.floor(hue / 90) % PHOTO_JPEGS.length]!, {
      preview: 'ready',
      width: 160,
      height: 120,
      ...over,
    });

  // Папки: Лето / 2026 / Море, Учёба и пустая.
  const leto = folder('Лето', null);
  const leto2026 = folder('2026', leto);
  const more = folder('Море', leto2026);
  const ucheba = folder('Учёба', null);
  folder('Пустая', null);

  // Корень — 19 файлов.
  file(
    null,
    'Заметки.txt',
    'text/plain',
    encoder.encode('Заметки на каждый день.\n\nНе забыть проверить Диск.'),
  );
  file(
    null,
    'Очень длинное имя файла, которое никак не помещается в две строки на телефоне и должно аккуратно переноситься, сохраняя расширение.txt',
    'text/plain',
    encoder.encode('Длинное имя нужно, чтобы проверить перенос строк на узком экране.'),
  );
  photo(null, 'отпускнаморе_без_пробелов_в_имени_2026_12_20_утро.jpg', 198);
  const bigZip = bigZipBytes();
  file(null, 'большого_веса.zip', 'application/zip', bigZip.data, {}, bigZip.sha);
  file(null, 'HEIC готовый.heic', 'image/heic', encoder.encode('heic-image-placeholder'), {
    preview: 'ready',
    large: true,
    width: 3024,
    height: 4032,
    taken_at: new Date(BASE_TIME - 3 * DAY).toISOString(),
  });
  file(null, 'HEIC в_ожидании.heic', 'image/heic', encoder.encode('heic-image-placeholder'), {
    preview: 'wait',
    large: false,
    width: 3024,
    height: 4032,
  });
  file(null, 'видео_готовое_к_просмотру.webm', 'video/webm', VIDEO_BYTES, {
    light: 'ready',
    width: 320,
    height: 240,
    duration_ms: 3000,
  });
  file(null, 'видео_в_ожидании.webm', 'video/webm', VIDEO_BYTES, {
    light: 'wait',
    width: 320,
    height: 240,
    duration_ms: 3000,
  });
  file(null, 'голосовое_сообщение.wav', 'audio/wav', wavBytes(700, 8000, 440));
  file(null, 'Учебник_по_физике.pdf', 'application/pdf', pdfBytes('Qubite Drive - Physics'), {
    preview: 'ready',
    large: true,
  });
  file(
    null,
    'Документ.docx',
    'application/vnd.openxmlformats-officedocument.wordprocessingml.document',
    encoder.encode('docx-placeholder'),
  );
  photo(null, 'Важное_фото.jpg', 15, { starred: true });
  photo(null, 'Фото_для_выделения.jpg', 92);
  file(null, 'логи.json', 'application/json', encoder.encode('{"ok": true, "level": "info"}'));
  file(null, 'идеи.txt', 'text/plain', encoder.encode('Придумать, что ещё положить на Диск.'));
  photo(null, 'скриншот_от_вчера.jpg', 260);
  photo(null, 'IMG_20261219_1830.jpg', 30);
  file(null, 'Конспект.txt', 'text/plain', encoder.encode('Краткий конспект по теме.'));
  file(null, 'Отчёт_за_четверть.pdf', 'application/pdf', pdfBytes('Qubite Drive - Report'), {
    preview: 'ready',
    large: true,
  });

  // Лето: видео; Лето/2026: фото и заметки; Лето/2026/Море: 14 фото «фото 1» … «фото 14».
  file(leto, 'Лето_2026_видео.webm', 'video/webm', VIDEO_BYTES, {
    light: 'none',
    width: 320,
    height: 240,
    duration_ms: 3000,
  });
  photo(leto2026, 'Лето_2026_фото.jpg', 340);
  file(leto2026, 'Лето_2026_заметки.txt', 'text/plain', encoder.encode('Море, солнце, тишина.'));
  for (let i = 1; i <= 14; i++) photo(more, `фото ${i}.jpg`, 170 + i * 11);

  // Учёба — 4 файла.
  file(ucheba, 'Учебник_по_алгебре.pdf', 'application/pdf', pdfBytes('Qubite Drive - Algebra'), {
    preview: 'ready',
    large: true,
  });
  file(ucheba, 'Заметки_ученика.txt', 'text/plain', encoder.encode('Формулы и примеры.'));
  file(
    ucheba,
    'Расписание_уроков.docx',
    'application/vnd.openxmlformats-officedocument.wordprocessingml.document',
    encoder.encode('docx-schedule'),
  );
  file(ucheba, 'Аудиозапись_урока.wav', 'audio/wav', wavBytes(500, 8000, 520));

  return { items, bytes, shas };
}

// ---------------------------------------------------------------- поддельный сервер

interface Problem {
  status: number;
  code: string;
  message: string;
}

const bad = (message: string): Problem => ({ status: 400, code: 'invalid', message });
const missing = (message = 'Такого файла или папки нет'): Problem => ({
  status: 404,
  code: 'not_found',
  message,
});
const offlineError = (): Problem => ({
  status: 503,
  code: 'storage_offline',
  message: 'Хранилище не отвечает. Файлы целы, попробуйте чуть позже',
});
const noSpace = (): Problem => ({
  status: 507,
  code: 'no_space',
  message: 'На Диске не хватает места',
});

/** Проверка имени: без пробелов по краям, косой черты и управляющих знаков. */
function cleanName(value: string): string | null {
  const name = value.trim();
  let count = 0;
  for (const char of name) {
    count += 1;
    const code = char.codePointAt(0) ?? 0;
    if (char === '/' || code < 32 || (code >= 127 && code <= 159)) return null;
  }
  return count === 0 || count > MAX_NAME || name === '.' || name === '..' ? null : name;
}

const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const RFC3339_RE = /^\d{4}-\d{2}-\d{2}[Tt]\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:[Zz]|[+-]\d{2}:\d{2})$/;

const isUuid = (value: unknown): value is string =>
  typeof value === 'string' && UUID_RE.test(value);

const isRecord = (value: unknown): value is Record<string, unknown> =>
  typeof value === 'object' && value !== null && !Array.isArray(value);

const isRfc3339 = (value: unknown): value is string =>
  typeof value === 'string' && RFC3339_RE.test(value) && !Number.isNaN(Date.parse(value));

/** Список ID из тела `DriveIds` / `DriveMove`: UUID, от 1 до 1000, без повторов. */
function parseIdList(ids: unknown, message: string): string[] | Problem {
  if (!Array.isArray(ids)) return bad(message);
  const list: string[] = [];
  for (const value of ids) {
    if (!isUuid(value)) return bad(message);
    list.push(value);
  }
  if (list.length === 0) return bad('Не выбран ни один файл или папка');
  if (list.length > 1000) return bad('За раз можно выбрать не больше 1000 файлов и папок');
  return [...new Set(list)];
}

function parseIdsBody(body: unknown, message: string): string[] | Problem {
  if (!isRecord(body) || Object.keys(body).some((key) => key !== 'ids')) return bad(message);
  return parseIdList(body.ids, message);
}

interface NewFileInput {
  parentId: string | null;
  name: string;
  mime: string;
  data: Uint8Array;
  starred?: boolean | undefined;
  preview?: string | undefined;
  large?: boolean | undefined;
  light?: string | undefined;
  width?: number | null | undefined;
  height?: number | null | undefined;
  durationMs?: number | null | undefined;
  takenAt?: string | null | undefined;
  modifiedAt?: string | undefined;
  createdAt?: string | undefined;
  trashedAt?: string | null | undefined;
}

export async function mockDrive(page: Page, options: DriveMockOptions = {}): Promise<DriveMock> {
  const seeded = options.empty ? { items: [], bytes: new Map(), shas: new Map() } : seed();
  const items: DriveItem[] = seeded.items;
  const storedBytes = new Map<string, Uint8Array>(seeded.bytes);
  const shas = new Map<string, string>(seeded.shas);
  const uploads: DriveUpload[] = [];
  const links: DriveLink[] = [];
  const linkPasswords = new Map<string, string>();
  const linkPasses = new Map<string, string>();
  const closedLinks = new Set<string>();
  /** Что именно убрали руками: у содержимого удалённой папки — её id. */
  const trashedWith = new Map<string, string>();
  const wrongPasswords = new Map<string, number>();
  const failures: DriveFailure[] = [];
  const chunkParts = new Map<string, Uint8Array[]>();
  /** Обещанный хеш для загрузок, где его прислали: сверить после последнего куска. */
  const uploadShas = new Map<string, string>();
  /** Дата файла из `DriveUploadNew.modified_at`: в ответ `DriveUpload` она не входит. */
  const uploadDates = new Map<string, string>();
  /** С какого номера «(n)» искать свободное имя: без этого тысяча тёзок — куб по времени. */
  const nextNumbers = new Map<string, number>();
  const quota = options.quota ?? DEFAULT_QUOTA;
  const pageSize = options.pageSize ?? DEFAULT_PAGE;
  let offlineFlag = false;
  let storageOfflineFlag = false;
  let chunkMs = 0;
  let idCounter = 100;
  let clock = BASE_TIME;
  let uploadSeq = 0;
  let linkSeq = 0;

  const takeFailure = (kind: DriveFailure): boolean => {
    const at = failures.indexOf(kind);
    if (at < 0) return false;
    failures.splice(at, 1);
    return true;
  };

  /** Хранилище не отвечает: постоянный режим или разовый `failNext('storage')`. */
  const storageDown = (): boolean => {
    if (storageOfflineFlag) return true;
    return takeFailure('storage');
  };

  const tick = (): string => {
    clock += 1000;
    return new Date(clock).toISOString();
  };

  const nextId = () => {
    idCounter += 1;
    return `00000000-0000-4000-8000-${String(idCounter).padStart(12, '0')}`;
  };

  const byId = (id: string | null | undefined): DriveItem | undefined =>
    id ? items.find((item) => item.id === id) : undefined;

  const isTrashed = (item: DriveItem): boolean => {
    let current: DriveItem | undefined = item;
    while (current) {
      if (current.trashed_at) return true;
      current = byId(current.parent_id);
    }
    return false;
  };

  const activeLink = (link: DriveLink): boolean => {
    if (closedLinks.has(link.id)) return false;
    if (link.expires_at && Date.parse(link.expires_at) <= clock) return false;
    const target = byId(link.item_id);
    return !!target && !isTrashed(target);
  };

  const hasActiveLink = (itemId: string): boolean =>
    links.some((link) => link.item_id === itemId && activeLink(link));

  /** Хозяину: `shared` — есть действующая ссылка на живой файл. */
  const present = (item: DriveItem): DriveItem => ({ ...item, shared: hasActiveLink(item.id) });

  const isInsideRoot = (id: string, rootId: string): boolean => {
    let current = byId(id);
    while (current) {
      if (current.id === rootId) return true;
      current = byId(current.parent_id);
    }
    return false;
  };

  /** Гостю: без звёздочек и ссылок, `parent_id` — только внутри открытой папки. */
  const guestItem = (item: DriveItem, rootId: string | null): DriveItem => {
    const parentId = item.parent_id ?? null;
    const visible =
      rootId !== null && item.id !== rootId && parentId && isInsideRoot(parentId, rootId)
        ? parentId
        : null;
    return { ...item, starred: false, shared: false, parent_id: visible };
  };

  const childrenOf = (folderId: string | null): DriveItem[] =>
    items.filter((item) => !item.trashed_at && item.parent_id === folderId);

  const freeName = (parentId: string | null, wanted: string, skipId?: string): string => {
    const taken = new Set(
      items
        .filter((item) => !item.trashed_at && item.parent_id === parentId && item.id !== skipId)
        .map((item) => item.name),
    );
    const key = `${parentId ?? ''}\0${wanted}`;
    let n = skipId === undefined ? (nextNumbers.get(key) ?? 1) : 1;
    let candidate = numbered(wanted, n);
    while (taken.has(candidate)) {
      n += 1;
      candidate = numbered(wanted, n);
    }
    if (skipId === undefined) nextNumbers.set(key, n + 1);
    return candidate;
  };

  const newFolder = (parentId: string | null, name: string): DriveItem => {
    const at = tick();
    const item: DriveItem = {
      id: nextId(),
      parent_id: parentId,
      kind: 'folder',
      name,
      size: 0,
      mime: '',
      starred: false,
      modified_at: at,
      created_at: at,
      trashed_at: null,
      shared: false,
      preview: 'none',
      large: false,
      light: 'none',
      width: null,
      height: null,
      duration_ms: null,
      taken_at: null,
    };
    items.push(item);
    return item;
  };

  const newFile = (input: NewFileInput): DriveItem => {
    const at = input.createdAt ?? tick();
    const item: DriveItem = {
      id: nextId(),
      parent_id: input.parentId,
      kind: 'file',
      name: freeName(input.parentId, input.name),
      size: input.data.length,
      mime: input.mime,
      starred: input.starred ?? false,
      modified_at: input.modifiedAt ?? at,
      created_at: at,
      trashed_at: input.trashedAt ?? null,
      shared: false,
      preview: input.preview ?? 'none',
      large: input.large ?? false,
      light: input.light ?? 'none',
      width: input.width ?? null,
      height: input.height ?? null,
      duration_ms: input.durationMs ?? null,
      taken_at: input.takenAt ?? null,
    };
    items.push(item);
    storedBytes.set(item.id, input.data);
    shas.set(item.id, shaOf(input.data));
    if (item.trashed_at) trashedWith.set(item.id, item.id);
    return item;
  };

  /** Папки от корня до `folderId` включительно. */
  const crumbs = (folderId: string): DriveCrumb[] => {
    const result: DriveCrumb[] = [];
    let current = byId(folderId);
    while (current) {
      result.unshift({ id: current.id, name: current.name });
      current = byId(current.parent_id);
    }
    return result;
  };

  /** Все потомки папки (включая лежащие в корзине) — для удаления каскадом. */
  const descendants = (folderId: string): DriveItem[] => {
    const result: DriveItem[] = [];
    const queue = [folderId];
    while (queue.length) {
      const id = queue.shift()!;
      for (const item of items) {
        if (item.parent_id !== id) continue;
        result.push(item);
        if (item.kind === 'folder') queue.push(item.id);
      }
    }
    return result;
  };

  const storageUsed = (): { used: number; trash: number } => {
    const liveShas = new Set<string>();
    let used = 0;
    for (const item of items) {
      if (item.kind !== 'file' || isTrashed(item)) continue;
      const sha = shas.get(item.id) ?? '';
      if (liveShas.has(sha)) continue;
      liveShas.add(sha);
      used += item.size;
    }
    const trashShas = new Set<string>();
    let trash = 0;
    for (const item of items) {
      if (item.kind !== 'file' || !item.trashed_at) continue;
      const sha = shas.get(item.id) ?? '';
      if (liveShas.has(sha) || trashShas.has(sha)) continue;
      trashShas.add(sha);
      trash += item.size;
    }
    return { used, trash };
  };

  /** Сколько байт ещё обещано незаконченным загрузкам. */
  const promisedBytes = (): number => {
    let promised = 0;
    for (const upload of uploads) {
      if (upload.state === 'uploading' || upload.state === 'checking') {
        promised += Math.max(0, upload.size - upload.offset);
      }
    }
    return promised;
  };

  const room = (): number => {
    const { used, trash } = storageUsed();
    return Math.max(0, quota - used - trash - promisedBytes());
  };

  const contentFor = (item: DriveItem): Uint8Array | null => storedBytes.get(item.id) ?? null;

  const hueFor = (item: DriveItem): number => {
    let h = 0;
    for (let i = 0; i < item.id.length; i++) h = (h * 31 + item.id.charCodeAt(i)) % 360;
    return h;
  };

  /** Превью есть у любого готового файла: картинки, PDF, кадра видео. */
  const pictureFor = (item: DriveItem): Uint8Array | null =>
    item.kind === 'file' && item.preview === 'ready' ? svgPicture(item.name, hueFor(item)) : null;

  // -------------------------------------------------------------- загрузка кусками

  const finishUpload = (upload: DriveUpload): void => {
    const data = Buffer.concat(chunkParts.get(upload.id) ?? []);
    chunkParts.delete(upload.id);
    const wantedSha = uploadShas.get(upload.id);
    uploadShas.delete(upload.id);
    const modifiedAt = uploadDates.get(upload.id);
    uploadDates.delete(upload.id);
    upload.offset = data.length;
    if (wantedSha && wantedSha !== shaOf(data)) {
      upload.state = 'failed';
      upload.message = 'Хеш не сошёлся с обещанным. Начните загрузку заново';
      return;
    }
    // Папку могли убрать в корзину, пока шла загрузка: файл ложится в корень.
    let parentId = upload.parent_id ?? null;
    const parent = byId(parentId);
    if (parentId && (!parent || parent.trashed_at || parent.kind !== 'folder')) parentId = null;
    upload.parent_id = parentId;
    const item = newFile({
      parentId,
      name: upload.name,
      mime: mimeFor(upload.name),
      data,
      modifiedAt,
      createdAt: upload.created_at,
    });
    upload.item = item;
    upload.state = 'done';
  };

  const resolveFolderPath = (parentId: string | null, path: string): string | null | Problem => {
    const parent = parentId ? byId(parentId) : null;
    if (parentId && (!parent || parent.kind !== 'folder' || parent.trashed_at)) return missing();
    let current = parentId;
    const clean = path.trim().replace(/^\/+|\/+$/g, '');
    if (!clean) return current;
    for (const raw of clean.split('/').filter((part) => part.length > 0)) {
      const part = cleanName(raw);
      if (part === null) return bad('Имя папки — от 1 до 255 знаков, без косой черты');
      const existing = items.find(
        (item) =>
          !item.trashed_at &&
          item.parent_id === current &&
          item.kind === 'folder' &&
          item.name === part,
      );
      current = existing ? existing.id : newFolder(current, part).id;
    }
    return current;
  };

  const startUpload = (body: DriveUploadNew): DriveUpload | Problem => {
    const name = cleanName(str(body?.name));
    if (name === null) return bad('Имя — от 1 до 255 знаков, без косой черты');
    const size = typeof body?.size === 'number' && Number.isInteger(body.size) ? body.size : -1;
    if (size < 0) return bad('Размер должен быть целым числом не меньше нуля');
    let wantedSha: string | undefined;
    if (body?.sha256 !== undefined && body?.sha256 !== null) {
      if (typeof body.sha256 !== 'string') return bad('Хеш — 64 шестнадцатеричных знака');
      wantedSha = body.sha256.toLowerCase();
      if (!/^[0-9a-f]{64}$/.test(wantedSha)) return bad('Хеш — 64 шестнадцатеричных знака');
    }
    let modifiedAt = '';
    if (body?.modified_at !== undefined && body?.modified_at !== null) {
      if (!isRfc3339(body.modified_at)) return bad('Дата файла записана неверно');
      modifiedAt = new Date(body.modified_at).toISOString();
    }
    if (body?.parent_id !== undefined && body?.parent_id !== null && !isUuid(body.parent_id)) {
      return bad('Плохое тело запроса');
    }
    if (body?.folder !== undefined && body?.folder !== null && typeof body.folder !== 'string') {
      return bad('Плохое тело запроса');
    }
    let parentId: string | null = body?.parent_id ?? null;
    if (parentId) {
      const parent = byId(parentId);
      if (!parent || parent.kind !== 'folder') return missing('Нет такой папки');
      // Папка в корзине — кладём в корень.
      if (parent.trashed_at) parentId = null;
    }
    if (typeof body?.folder === 'string') {
      const resolved = resolveFolderPath(parentId, body.folder);
      if (resolved && typeof resolved === 'object') return resolved;
      parentId = resolved;
    }
    const created = tick();
    const fileModifiedAt = modifiedAt || created;
    const upload: DriveUpload = {
      id: `00000000-0000-4000-9000-${String(++uploadSeq).padStart(12, '0')}`,
      parent_id: parentId,
      name,
      size,
      offset: 0,
      state: 'uploading',
      message: null,
      item: null,
      created_at: created,
    };

    // Пустой файл проходит тот же путь прямо из POST.
    if (size === 0) {
      uploads.push(upload);
      const empty = new Uint8Array(0);
      const actual = shaOf(empty);
      if (wantedSha && wantedSha !== actual) {
        upload.state = 'failed';
        upload.message = 'Хеш не сошёлся с обещанным. Начните загрузку заново';
        return upload;
      }
      upload.item = newFile({
        parentId,
        name,
        mime: mimeFor(name),
        data: empty,
        modifiedAt: fileModifiedAt,
        createdAt: created,
      });
      upload.state = 'done';
      return upload;
    }

    // Прислали sha256, и такое содержимое уже есть у этого человека: байты не нужны.
    if (wantedSha) {
      const same = items.find(
        (item) => item.kind === 'file' && shas.get(item.id) === wantedSha && item.size === size,
      );
      if (same) {
        const data = contentFor(same) ?? new Uint8Array(size);
        upload.item = newFile({
          parentId,
          name,
          mime: same.mime || mimeFor(name),
          data,
          modifiedAt: fileModifiedAt,
          createdAt: created,
        });
        uploads.push(upload);
        upload.state = 'done';
        upload.offset = size;
        return upload;
      }
    }

    if (size > room()) return noSpace();
    uploads.push(upload);
    uploadDates.set(upload.id, fileModifiedAt);
    if (wantedSha) uploadShas.set(upload.id, wantedSha);
    return upload;
  };

  // -------------------------------------------------------------- ссылки

  const newToken = () => `q${(++linkSeq).toString(36)}${Math.random().toString(36).slice(2, 11)}`;

  const createLink = (item: DriveItem, body: DriveLinkNew): DriveLink | Problem => {
    const password = typeof body?.password === 'string' ? body.password : null;
    if (password !== null && password.length < 4) return bad('Пароль — от 4 знаков');
    const days = body?.days ?? null;
    if (days !== null && (!Number.isInteger(days) || days < 1 || days > 365)) {
      return bad('Срок — от 1 до 365 дней');
    }
    if (links.filter((link) => link.item_id === item.id && activeLink(link)).length >= 20) {
      return bad('У этого файла уже 20 ссылок');
    }
    const token = newToken();
    const id = nextId();
    const at = tick();
    const link: DriveLink = {
      id,
      item_id: item.id,
      kind: item.kind,
      name: item.name,
      token,
      has_password: password !== null,
      expires_at: days === null ? null : new Date(Date.parse(at) + days * DAY).toISOString(),
      created_at: at,
      opened: 0,
      downloads: 0,
      used_at: null,
    };
    if (password !== null) linkPasswords.set(id, password);
    // Пропуск есть у любой ссылки (как на сервере: sha256("drive-pass:{token}:{пароль}")):
    // так мок отличает первый заход от листания страниц и хождения по подпапкам.
    linkPasses.set(id, `${shaOf(`drive-pass:${token}:${password ?? ''}`)}`);
    links.push(link);
    return link;
  };

  const liveLink = (token: string): DriveLink | undefined =>
    links.find((link) => link.token === token && activeLink(link));

  const sharedOpen = (token: string, body: DriveOpen): DriveShared | Problem => {
    const link = liveLink(token);
    if (!link) return missing('Ссылка больше не работает');
    if (link.has_password) {
      // Как на сервере: пропуск проверяем сразу, пустой пароль — «Нужен пароль» и без попытки,
      // неверный непустой — «Пароль не подошёл» и тратит попытку.
      const pass = str(body.pass);
      const byPass = pass !== '' && pass === linkPasses.get(link.id);
      if (!byPass) {
        const password = str(body.password).trim();
        if (!password) return { status: 403, code: 'password_needed', message: 'Нужен пароль' };
        const fails = wrongPasswords.get(token) ?? 0;
        if (fails >= 10) {
          return {
            status: 429,
            code: 'too_many',
            message: 'Слишком много неверных попыток. Попробуйте позже',
          };
        }
        if (password !== linkPasswords.get(link.id)) {
          wrongPasswords.set(token, fails + 1);
          return { status: 403, code: 'password_needed', message: 'Пароль не подошёл' };
        }
        // Верный пароль возвращает занятую попытку.
        if (fails > 0) wrongPasswords.set(token, fails - 1);
      }
    }
    const root = byId(link.item_id);
    if (!root || isTrashed(root)) return missing('Ссылка больше не работает');
    const skip = typeof body.skip === 'number' && body.skip > 0 ? Math.floor(body.skip) : 0;
    const folderId = str(body.folder) || null;
    const pass = linkPasses.get(link.id) ?? '';

    let result: DriveShared;
    if (root.kind === 'file') {
      if (folderId) return missing('Такой папки по ссылке нет');
      result = {
        item: guestItem(root, null),
        path: [],
        items: [],
        next: null,
        pass,
        expires_at: link.expires_at ?? null,
      };
    } else {
      let shown = root;
      if (folderId) {
        const target = byId(folderId);
        if (
          !target ||
          target.kind !== 'folder' ||
          isTrashed(target) ||
          !isInsideRoot(target.id, root.id)
        ) {
          return missing('Такой папки по ссылке нет');
        }
        shown = target;
      }
      const all = sorted(childrenOf(shown.id), 'name', true);
      const pageItems = all.slice(skip, skip + pageSize);
      const next = skip + pageItems.length < all.length ? skip + pageItems.length : null;
      const full = crumbs(shown.id);
      const from = full.findIndex((crumb) => crumb.id === root.id);
      result = {
        item: guestItem(root, null),
        path: from >= 0 ? full.slice(from) : full,
        items: pageItems.map((item) => guestItem(item, root.id)),
        next,
        pass,
        expires_at: link.expires_at ?? null,
      };
    }
    // Счётчики — одним обновлением только при удачном открытии: неверный пароль время не двигает.
    // Открытие страницы: первый заход без пропуска (skip === 0), как на сервере; листание
    // страниц и заход в подпапку идут с пропуском и счётчик не крутят.
    link.used_at = tick();
    if (!str(body.pass) && skip === 0) link.opened += 1;
    return result;
  };

  // -------------------------------------------------------------- отдача байтов

  interface RangeResult {
    start: number;
    end: number;
  }

  const bareTag = (tag: string): string => {
    const trimmed = tag.trim();
    return trimmed.startsWith('W/') ? trimmed.slice(2) : trimmed;
  };

  const notModified = (header: string | undefined, etag: string): boolean => {
    if (!header) return false;
    const own = bareTag(etag);
    return header.split(',').some((part) => {
      const tag = part.trim();
      return tag === '*' || bareTag(tag) === own;
    });
  };

  const ifRangeMatches = (header: string | undefined, etag: string): boolean =>
    header === undefined || bareTag(header) === bareTag(etag);

  /** Разбор `Range: bytes=a-b`, `a-`, `-n`; чужой unit и несколько кусков — файл целиком. */
  const resolveRange = (header: string | undefined, size: number): RangeResult | null | 'full' => {
    if (!header) return 'full';
    const value = header.trim();
    const eq = value.indexOf('=');
    if (eq < 0) return 'full';
    if (value.slice(0, eq).trim().toLowerCase() !== 'bytes') return 'full';
    const spec = value.slice(eq + 1).trim();
    if (spec.includes(',')) return 'full';
    const dash = spec.indexOf('-');
    if (dash < 0) return null;
    const startText = spec.slice(0, dash).trim();
    const endText = spec.slice(dash + 1).trim();
    if (startText === '') {
      if (!/^\d+$/.test(endText)) return null;
      const count = Number(endText);
      if (count === 0 || size === 0) return null;
      return { start: Math.max(0, size - count), end: size - 1 };
    }
    if (!/^\d+$/.test(startText)) return null;
    const start = Number(startText);
    if (start >= size) return null;
    let end: number;
    if (endText === '') {
      end = size - 1;
    } else {
      if (!/^\d+$/.test(endText)) return null;
      const last = Number(endText);
      if (last < start) return null;
      end = Math.min(last, size - 1);
    }
    return { start, end };
  };

  const serveFile = (
    route: Route,
    item: DriveItem,
    data: Uint8Array,
    opts: {
      download?: boolean | undefined;
      part?: 'whole' | 'small' | 'large' | 'light' | undefined;
      immutable?: boolean | undefined;
    } = {},
  ) => {
    const request = route.request();
    const headers = request.headers();
    const head = request.method() === 'HEAD';
    const part = opts.part ?? 'whole';
    const suffix = part === 'whole' ? '' : `-${part}`;
    const etag = `"${shas.get(item.id) ?? shaOf(data)}${suffix}"`;
    let contentType: string;
    let disposition: string | null = null;
    let csp = CSP_SANDBOX;
    if (part === 'small' || part === 'large') {
      // В моке вместо WebP — нарисованная в тесте картинка.
      contentType = 'image/svg+xml';
    } else if (part === 'light') {
      contentType = 'video/webm';
      disposition = contentDisposition('inline', item.name);
    } else {
      const shown = opts.download ? null : shownAs(item.mime);
      if (shown) {
        contentType = shown;
        disposition = contentDisposition('inline', item.name);
        if (shown === 'application/pdf') csp = CSP_PDF;
      } else {
        contentType = 'application/octet-stream';
        disposition = contentDisposition('attachment', item.name);
      }
    }
    const common: Record<string, string> = {
      'content-type': contentType,
      etag,
      'cache-control': opts.immutable ? IMMUTABLE : NO_CACHE,
      'x-content-type-options': 'nosniff',
      'content-security-policy': csp,
    };
    if (part === 'whole' || part === 'light') common['accept-ranges'] = 'bytes';
    if (disposition) common['content-disposition'] = disposition;
    if (notModified(headers['if-none-match'], etag)) {
      return route.fulfill({
        status: 304,
        headers: {
          etag,
          'cache-control': opts.immutable ? IMMUTABLE : NO_CACHE,
          'x-content-type-options': 'nosniff',
          'content-security-policy': CSP_SANDBOX,
        },
      });
    }
    const range = resolveRange(
      ifRangeMatches(headers['if-range'], etag) ? headers['range'] : undefined,
      data.length,
    );
    if (range === null) {
      return route.fulfill({
        status: 416,
        headers: {
          etag,
          'cache-control': NO_CACHE,
          'content-range': `bytes */${data.length}`,
          'x-content-type-options': 'nosniff',
          'content-security-policy': CSP_SANDBOX,
        },
        ...(head ? {} : { json: { error: 'range', message: 'Такого куска в файле нет' } }),
      });
    }
    if (range === 'full') {
      return route.fulfill({
        status: 200,
        headers: { ...common, 'content-length': String(data.length) },
        ...(head ? {} : { body: asBuffer(data) }),
      });
    }
    const slice = data.subarray(range.start, range.end + 1);
    return route.fulfill({
      status: 206,
      headers: {
        ...common,
        'content-range': `bytes ${range.start}-${range.end}/${data.length}`,
        'content-length': String(slice.length),
      },
      ...(head ? {} : { body: asBuffer(slice) }),
    });
  };

  type FilePart = 'whole' | 'small' | 'large' | 'light';

  interface PartReady {
    data: Uint8Array;
    fileOpts: {
      download?: boolean | undefined;
      part?: FilePart | undefined;
      immutable?: boolean | undefined;
    };
  }

  const partContent = (
    item: DriveItem,
    part: FilePart,
    opts: { download?: boolean; immutable?: boolean } = {},
  ): PartReady | Problem => {
    if (item.kind !== 'file') return missing();
    if (part === 'whole') {
      const data = contentFor(item);
      if (!data) return missing();
      return { data, fileOpts: { download: opts.download } };
    }
    if (part === 'small' || part === 'large') {
      if (part === 'large' && !item.large) return missing('Большой картинки нет');
      const svg = pictureFor(item);
      if (!svg) return missing('Картинки нет или она ещё готовится');
      return { data: svg, fileOpts: { part, immutable: opts.immutable } };
    }
    if (item.light !== 'ready') return missing('Копии нет или она ещё готовится');
    return { data: VIDEO_BYTES, fileOpts: { part: 'light' } };
  };

  /** Отдать файл (`content`, `picture` или `light`) хозяину. */
  const servePart = (
    route: Route,
    item: DriveItem,
    part: FilePart,
    opts: { download?: boolean; immutable?: boolean } = {},
  ) => {
    const ready = partContent(item, part, opts);
    if ('status' in ready) return fail(route, ready);
    if (storageDown()) return fail(route, offlineError());
    return serveFile(route, item, ready.data, ready.fileOpts);
  };

  /** Общий ответ архива: одни и те же заголовки у хозяина и гостя. */
  const zipResponse = (route: Route, name: string, bytes: Uint8Array) =>
    route.fulfill({
      status: 200,
      headers: {
        'content-type': 'application/zip',
        'content-disposition': archiveDisposition(name),
        'cache-control': 'private, no-store',
        'x-content-type-options': 'nosniff',
        'content-security-policy': CSP_SANDBOX,
      },
      body: asBuffer(bytes),
    });

  // -------------------------------------------------------------- ZIP

  const zipRoots = (roots: DriveItem[]): Uint8Array => {
    const entries: { path: string; data: Uint8Array }[] = [];
    const addFolder = (folder: DriveItem, prefix: string) => {
      entries.push({ path: `${prefix}/`, data: new Uint8Array(0) });
      for (const child of sorted(childrenOf(folder.id), 'name', true)) {
        const path = `${prefix}/${child.name}`;
        if (child.kind === 'folder') addFolder(child, path);
        else entries.push({ path, data: contentFor(child) ?? new Uint8Array(0) });
      }
    };
    // Верхние имена не повторяются: тёзка из другой папки становится «имя (2)».
    const used = new Set<string>();
    for (const root of roots) {
      let top = root.name;
      for (let n = 2; used.has(top); n++) top = numbered(root.name, n);
      used.add(top);
      if (root.kind === 'folder') addFolder(root, top);
      else entries.push({ path: top, data: contentFor(root) ?? new Uint8Array(0) });
    }
    return zipBytes(entries);
  };

  // -------------------------------------------------------------- хозяин

  const fail = (route: Route, problem: Problem) =>
    route.fulfill({
      status: problem.status,
      json: { error: problem.code, message: problem.message },
    });

  const listItems = (url: URL): DriveList | Problem => {
    const view = (url.searchParams.get('view') ?? 'folder') as DriveView;
    const parentParam = url.searchParams.get('parent');
    const q = (url.searchParams.get('q') ?? '').trim();
    const sortRaw = url.searchParams.get('sort') ?? 'name';
    const sort: DriveSort = sortRaw === 'modified' || sortRaw === 'size' ? sortRaw : 'name';
    const skip = Math.max(0, Math.floor(Number(url.searchParams.get('skip') ?? '0') || 0));

    let found: DriveItem[];
    let path: DriveCrumb[] = [];
    if (q) {
      const needle = q.toLowerCase();
      found = sorted(
        items.filter((item) => !item.trashed_at && item.name.toLowerCase().includes(needle)),
        sort,
        true,
      );
    } else if (view === 'recent') {
      found = sorted(
        items.filter((item) => item.kind === 'file' && !item.trashed_at),
        sort,
        true,
      );
    } else if (view === 'starred') {
      found = sorted(
        items.filter((item) => !item.trashed_at && item.starred),
        sort,
        true,
      );
    } else if (view === 'shared') {
      found = sorted(
        items.filter((item) => !item.trashed_at && hasActiveLink(item.id)),
        sort,
        true,
      );
    } else if (view === 'trash') {
      found = sorted(
        items.filter((item) => item.trashed_at !== null && trashedWith.get(item.id) === item.id),
        sort,
        true,
      );
    } else if (parentParam) {
      const folder = byId(parentParam);
      if (!folder || folder.kind !== 'folder' || folder.trashed_at) {
        return missing('Нет такой папки');
      }
      path = crumbs(folder.id);
      found = sorted(childrenOf(folder.id), sort, true);
    } else {
      found = sorted(childrenOf(null), sort, true);
    }
    const page = found.slice(skip, skip + pageSize);
    const next = skip + page.length < found.length ? skip + page.length : null;
    return { path, items: page.map(present), next };
  };

  const trashItems = (ids: string[]): Problem | null => {
    const roots: DriveItem[] = [];
    for (const id of ids) {
      const item = byId(id);
      if (!item) return missing();
      if (!item.trashed_at) roots.push(item);
    }
    const at = tick();
    const seen = new Set<string>();
    const walk = (item: DriveItem, rootId: string) => {
      if (seen.has(item.id)) return;
      seen.add(item.id);
      item.trashed_at = at;
      trashedWith.set(item.id, rootId);
      if (item.kind === 'folder') {
        for (const child of items) {
          if (child.parent_id === item.id && !child.trashed_at) walk(child, rootId);
        }
      }
    };
    for (const root of roots) walk(root, root.id);
    if (seen.size > 0) nextNumbers.clear();
    // Ссылки на удалённое закрываются насовсем: после возврата из корзины они не оживают.
    for (const link of links) {
      if (seen.has(link.item_id)) closedLinks.add(link.id);
    }
    return null;
  };

  const restoreItems = (ids: string[]): Problem | null => {
    const groups = new Set<string>();
    for (const id of ids) {
      const item = byId(id);
      if (!item || !item.trashed_at) return missing('В корзине такого нет');
      groups.add(trashedWith.get(item.id) ?? item.id);
    }
    const toRestore = items.filter(
      (item) => item.trashed_at !== null && groups.has(trashedWith.get(item.id) ?? item.id),
    );
    // Сначала папки, чтобы дети встали на своё место и имена не столкнулись.
    toRestore.sort((a, b) => (a.kind === 'folder' ? 0 : 1) - (b.kind === 'folder' ? 0 : 1));
    for (const item of toRestore) {
      const parentId = item.parent_id ?? null;
      const parent = byId(parentId);
      const goodParent =
        parentId !== null && parent && !parent.trashed_at && parent.kind === 'folder'
          ? parentId
          : null;
      item.parent_id = goodParent;
      item.trashed_at = null;
      trashedWith.delete(item.id);
      item.name = freeName(goodParent, item.name, item.id);
    }
    if (toRestore.length > 0) nextNumbers.clear();
    return null;
  };

  const deletePermanently = (roots: DriveItem[]) => {
    const remove = new Set<string>();
    for (const root of roots) {
      remove.add(root.id);
      if (root.kind === 'folder') for (const child of descendants(root.id)) remove.add(child.id);
    }
    for (let i = items.length - 1; i >= 0; i--) {
      const item = items[i]!;
      if (!remove.has(item.id)) continue;
      items.splice(i, 1);
      storedBytes.delete(item.id);
      shas.delete(item.id);
      trashedWith.delete(item.id);
    }
    for (const link of links) {
      if (remove.has(link.item_id)) closedLinks.add(link.id);
    }
    if (remove.size > 0) nextNumbers.clear();
  };

  const handleOwner = async (route: Route) => {
    const request = route.request();
    const method = request.method();
    const url = new URL(request.url());
    const rest = url.pathname.replace(/^\/api\/v1\/drive\/?/, '');
    const seg = rest ? rest.split('/').map((part) => decodeURIComponent(part)) : [];
    const action = seg[0] ?? '';

    if (action === 'items' && seg.length === 1 && method === 'GET') {
      if (takeFailure('list')) return route.abort('internetdisconnected');
      const result = listItems(url);
      if ('status' in result) return fail(route, result);
      return route.fulfill({ json: result });
    }

    if (action === 'items' && seg.length === 2) {
      const item = byId(seg[1]);
      if (method === 'GET') {
        if (takeFailure('item')) return route.abort('internetdisconnected');
        if (!item) return fail(route, missing());
        // У папки путь включает её саму, у файла — только папки до неё.
        const path =
          item.kind === 'folder' ? crumbs(item.id) : item.parent_id ? crumbs(item.parent_id) : [];
        return route.fulfill({ json: { item: present(item), path } satisfies DriveOne });
      }
      if (method === 'PATCH') {
        if (takeFailure('change')) return route.abort('internetdisconnected');
        if (!item) return fail(route, missing());
        const body = (json(request) ?? {}) as DriveChange;
        if (body.name !== undefined && body.name !== null && typeof body.name !== 'string') {
          return fail(route, bad('Нужны name или starred'));
        }
        if (
          body.starred !== undefined &&
          body.starred !== null &&
          typeof body.starred !== 'boolean'
        ) {
          return fail(route, bad('Нужны name или starred'));
        }
        if (typeof body.name === 'string') {
          const name = cleanName(body.name);
          if (name === null) return fail(route, bad('Имя — от 1 до 255 знаков, без косой черты'));
          if (name !== item.name) {
            const clash = items.some(
              (other) =>
                !other.trashed_at &&
                other.parent_id === item.parent_id &&
                other.name === name &&
                other.id !== item.id,
            );
            if (clash) {
              return fail(route, {
                status: 409,
                code: 'exists',
                message: 'Такое имя здесь уже есть',
              });
            }
            item.name = name;
            nextNumbers.clear();
          }
        }
        if (typeof body.starred === 'boolean') item.starred = body.starred;
        return route.fulfill({ json: present(item) });
      }
    }

    if (action === 'items' && seg.length === 3) {
      const item = byId(seg[1]);
      const part = seg[2];
      if (!item) return fail(route, missing());
      if (part === 'links' && method === 'POST') {
        if (item.trashed_at) return fail(route, missing());
        if (takeFailure('share')) return route.abort('internetdisconnected');
        const body = (json(request) ?? {}) as DriveLinkNew;
        const link = createLink(item, body);
        if ('status' in link) return fail(route, link);
        return route.fulfill({ json: link });
      }
      if (item.kind !== 'file') return fail(route, missing());
      if (part === 'content' && (method === 'GET' || method === 'HEAD')) {
        if (takeFailure('content')) return route.abort('internetdisconnected');
        const download = url.searchParams.get('download') === 'true';
        return servePart(route, item, 'whole', { download });
      }
      if (part === 'picture' && (method === 'GET' || method === 'HEAD')) {
        if (takeFailure('picture')) return route.abort('internetdisconnected');
        const large = url.searchParams.get('large') === 'true';
        return servePart(route, item, large ? 'large' : 'small', {
          immutable: url.searchParams.has('v'),
        });
      }
      if (part === 'light' && (method === 'GET' || method === 'HEAD')) {
        if (takeFailure('light')) return route.abort('internetdisconnected');
        return servePart(route, item, 'light');
      }
    }

    if (action === 'folders' && method === 'POST') {
      if (takeFailure('folder')) return route.abort('internetdisconnected');
      const body = (json(request) ?? {}) as DriveFolderNew;
      const name = cleanName(str(body.name));
      if (name === null) return fail(route, bad('Имя — от 1 до 255 знаков, без косой черты'));
      if (body.parent_id !== undefined && body.parent_id !== null && !isUuid(body.parent_id)) {
        return fail(route, bad('Нужно имя папки'));
      }
      const parentId: string | null = body.parent_id ?? null;
      if (parentId) {
        const parent = byId(parentId);
        if (!parent || parent.kind !== 'folder' || parent.trashed_at) {
          return fail(route, missing('Нет такой папки'));
        }
      }
      const clash = items.some(
        (other) => !other.trashed_at && other.parent_id === parentId && other.name === name,
      );
      if (clash) {
        return fail(route, { status: 409, code: 'exists', message: 'Такое имя здесь уже есть' });
      }
      return route.fulfill({ json: present(newFolder(parentId, name)) });
    }

    if (action === 'move' && method === 'POST') {
      if (takeFailure('move')) return route.abort('internetdisconnected');
      const raw = json(request);
      if (
        !isRecord(raw) ||
        Object.keys(raw).some((key) => key !== 'ids' && key !== 'parent_id') ||
        (raw.parent_id !== undefined && raw.parent_id !== null && !isUuid(raw.parent_id))
      ) {
        return fail(route, bad('Нужны ids и parent_id'));
      }
      const move = raw as DriveMove;
      const ids = parseIdList(move.ids, 'Нужны ids и parent_id');
      if ('status' in ids) return fail(route, ids);
      const parentId: string | null = typeof move.parent_id === 'string' ? move.parent_id : null;
      if (parentId) {
        const target = byId(parentId);
        if (!target || target.kind !== 'folder' || target.trashed_at) {
          return fail(route, missing('Нет такой папки'));
        }
      }
      const moving: DriveItem[] = [];
      for (const id of ids) {
        const item = byId(id);
        if (!item || item.trashed_at) return fail(route, missing());
        moving.push(item);
      }
      for (const item of moving) {
        if (item.kind !== 'folder' || !parentId) continue;
        let cursor: DriveItem | undefined = byId(parentId);
        while (cursor) {
          if (cursor.id === item.id) {
            return fail(route, bad('Папку нельзя положить в неё саму или её содержимое'));
          }
          cursor = byId(cursor.parent_id);
        }
      }
      for (const item of moving) {
        item.parent_id = parentId;
        item.name = freeName(parentId, item.name, item.id);
      }
      if (moving.length > 0) nextNumbers.clear();
      return route.fulfill({ status: 204 });
    }

    if (action === 'trash' && method === 'POST') {
      if (takeFailure('trash')) return route.abort('internetdisconnected');
      const body = (json(request) ?? {}) as DriveIds;
      const ids = parseIdsBody(body, 'Нужны ids');
      if ('status' in ids) return fail(route, ids);
      const problem = trashItems(ids);
      if (problem) return fail(route, problem);
      return route.fulfill({ status: 204 });
    }

    if (action === 'trash' && method === 'DELETE') {
      if (takeFailure('empty')) return route.abort('internetdisconnected');
      deletePermanently(
        items.filter((item) => item.trashed_at !== null && trashedWith.get(item.id) === item.id),
      );
      return route.fulfill({ status: 204 });
    }

    if (action === 'restore' && method === 'POST') {
      if (takeFailure('restore')) return route.abort('internetdisconnected');
      const body = (json(request) ?? {}) as DriveIds;
      const ids = parseIdsBody(body, 'Нужны ids');
      if ('status' in ids) return fail(route, ids);
      const problem = restoreItems(ids);
      if (problem) return fail(route, problem);
      return route.fulfill({ status: 204 });
    }

    if (action === 'delete' && method === 'POST') {
      if (takeFailure('delete')) return route.abort('internetdisconnected');
      const body = (json(request) ?? {}) as DriveIds;
      const ids = parseIdsBody(body, 'Нужны ids');
      if ('status' in ids) return fail(route, ids);
      const roots: DriveItem[] = [];
      for (const id of ids) {
        const item = byId(id);
        if (!item || !item.trashed_at) return fail(route, missing('В корзине такого нет'));
        roots.push(item);
      }
      deletePermanently(roots);
      return route.fulfill({ status: 204 });
    }

    if (action === 'usage' && method === 'GET') {
      if (takeFailure('usage')) return route.abort('internetdisconnected');
      const { used, trash } = storageUsed();
      const online = !storageOfflineFlag;
      const usage: DriveUsage = {
        used,
        trash,
        quota,
        free: online ? Math.max(0, quota - used - trash) : 0,
        online,
        second_copy: false,
      };
      return route.fulfill({ json: usage });
    }

    if (action === 'archive' && method === 'GET') {
      if (takeFailure('archive')) return route.abort('internetdisconnected');
      const ids: string[] = [];
      for (const raw of (url.searchParams.get('ids') ?? '').split(',')) {
        const id = raw.trim();
        if (!id) continue;
        if (!isUuid(id)) return fail(route, bad('В списке есть неверный ID'));
        if (!ids.includes(id)) ids.push(id);
      }
      if (ids.length === 0) return fail(route, bad('Нечего скачивать'));
      if (ids.length > 200) {
        return fail(route, bad('За раз можно скачать не больше 200 файлов и папок'));
      }
      const roots: DriveItem[] = [];
      for (const id of ids) {
        const item = byId(id);
        if (!item || item.trashed_at) return fail(route, missing());
        roots.push(item);
      }
      if (storageDown()) return fail(route, offlineError());
      const single = roots.length === 1 ? roots[0] : undefined;
      const name =
        single?.kind === 'folder'
          ? single.name
          : `Диск ${new Date(clock).toISOString().slice(0, 10)}`;
      return zipResponse(route, name, zipRoots(roots));
    }

    if (action === 'links' && seg.length === 1 && method === 'GET') {
      if (takeFailure('links')) return route.abort('internetdisconnected');
      const itemId = url.searchParams.get('item');
      const active = links.filter(
        (link) => activeLink(link) && (!itemId || link.item_id === itemId),
      );
      return route.fulfill({ json: { items: [...active].reverse() } });
    }

    if (action === 'links' && seg.length === 2 && method === 'DELETE') {
      if (takeFailure('unlink')) return route.abort('internetdisconnected');
      const link = links.find((one) => one.id === seg[1]);
      if (!link || closedLinks.has(link.id)) return fail(route, missing('Нет такой ссылки'));
      closedLinks.add(link.id);
      return route.fulfill({ status: 204 });
    }

    if (action === 'uploads' && seg.length === 1 && method === 'GET') {
      if (takeFailure('uploads')) return route.abort('internetdisconnected');
      const open = uploads
        .filter((upload) => upload.state === 'uploading')
        .sort((a, b) => a.created_at.localeCompare(b.created_at));
      return route.fulfill({ json: { items: open.map((upload) => ({ ...upload })) } });
    }

    if (action === 'uploads' && seg.length === 1 && method === 'POST') {
      if (takeFailure('upload')) return route.abort('internetdisconnected');
      if (storageDown()) return fail(route, offlineError());
      const body = (json(request) ?? {}) as DriveUploadNew;
      const result = startUpload(body);
      if ('status' in result) return fail(route, result);
      return route.fulfill({ json: { ...result } });
    }

    if (action === 'uploads' && seg.length === 2) {
      const upload = uploads.find((one) => one.id === seg[1]);
      if (method === 'GET') {
        if (takeFailure('uploadGet')) return route.abort('internetdisconnected');
        if (!upload) return fail(route, missing('Нет такой загрузки'));
        return route.fulfill({ json: { ...upload } });
      }
      if (method === 'DELETE') {
        if (takeFailure('cancel')) return route.abort('internetdisconnected');
        if (!upload) return fail(route, missing('Нет такой загрузки'));
        uploads.splice(uploads.indexOf(upload), 1);
        chunkParts.delete(upload.id);
        uploadDates.delete(upload.id);
        uploadShas.delete(upload.id);
        return route.fulfill({ status: 204 });
      }
      if (method === 'PUT') {
        if (takeFailure('chunk')) return route.abort('internetdisconnected');
        if (!upload) return fail(route, missing('Нет такой загрузки'));
        // Ответ потерялся, а кусок повторили: состояние уже не `uploading` — ничего не пишем.
        if (upload.state !== 'uploading') return route.fulfill({ json: { ...upload } });
        if (storageDown()) return fail(route, offlineError());
        const offsetRaw = Number(url.searchParams.get('offset'));
        const offset = Number.isFinite(offsetRaw) ? Math.floor(offsetRaw) : -1;
        if (offset !== upload.offset) {
          return route.fulfill({
            status: 409,
            json: { error: 'gap', message: 'Кусок не с того места — продолжите с offset' },
          });
        }
        const body = request.postDataBuffer() ?? Buffer.alloc(0);
        if (upload.offset + body.length > upload.size) {
          return fail(route, bad('Байтов больше, чем обещали'));
        }
        if (chunkMs > 0) await new Promise((resolve) => setTimeout(resolve, chunkMs));
        // Загрузку могли отменить или сдвинуть другой кусок, пока этот ждал (перезагрузка
        // страницы в тесте обрыва): не дописываем устаревший кусок поверх нового offset.
        if (!uploads.includes(upload) || upload.state !== 'uploading') {
          return fail(route, missing('Нет такой загрузки'));
        }
        if (offset !== upload.offset) {
          return route.fulfill({
            status: 409,
            json: { error: 'gap', message: 'Кусок не с того места — продолжите с offset' },
          });
        }
        if (upload.offset + body.length > upload.size) {
          return fail(route, bad('Байтов больше, чем обещали'));
        }
        const parts = chunkParts.get(upload.id) ?? [];
        parts.push(new Uint8Array(body));
        chunkParts.set(upload.id, parts);
        upload.offset += body.length;
        if (upload.offset === upload.size) finishUpload(upload);
        return route.fulfill({ json: { ...upload } });
      }
    }

    return fail(route, missing('Такого адреса нет'));
  };

  // -------------------------------------------------------------- гость

  const handleShared = async (route: Route) => {
    const request = route.request();
    const method = request.method();
    const url = new URL(request.url());
    const rest = url.pathname.replace(/^\/api\/drive-link\/?/, '');
    const seg = rest ? rest.split('/').map((part) => decodeURIComponent(part)) : [];
    const token = seg[0] ?? '';

    if (seg.length === 1 && method === 'POST') {
      if (takeFailure('open')) return route.abort('internetdisconnected');
      const body = (json(request) ?? {}) as DriveOpen;
      const result = sharedOpen(token, body);
      if ('status' in result) return fail(route, result);
      return route.fulfill({ json: result });
    }

    const checkLink = (): { link: DriveLink; root: DriveItem } | Problem => {
      const link = liveLink(token);
      if (!link) return missing('Ссылка больше не работает');
      const root = byId(link.item_id);
      if (!root || isTrashed(root)) return missing('Ссылка больше не работает');
      if (link.has_password) {
        const pass = url.searchParams.get('pass') ?? '';
        if (pass !== linkPasses.get(link.id)) {
          return { status: 403, code: 'password_needed', message: 'Нужен пароль' };
        }
      }
      return { link, root };
    };

    if (seg.length === 2 && seg[1] === 'archive' && method === 'GET') {
      if (takeFailure('sharedArchive')) return route.abort('internetdisconnected');
      const checked = checkLink();
      if ('status' in checked) return fail(route, checked);
      const { link, root } = checked;
      if (root.kind !== 'folder') return fail(route, missing('Архив есть только у папки'));
      let shown = root;
      const folderId = url.searchParams.get('folder');
      if (folderId) {
        const target = byId(folderId);
        if (
          !target ||
          target.kind !== 'folder' ||
          isTrashed(target) ||
          !isInsideRoot(target.id, root.id)
        ) {
          return fail(route, missing('Такой папки по ссылке нет'));
        }
        shown = target;
      }
      if (storageDown()) return fail(route, offlineError());
      link.downloads += 1;
      link.used_at = tick();
      return zipResponse(route, shown.name, zipRoots([shown]));
    }

    if (seg.length >= 4 && seg[1] === 'items') {
      const id = seg[2] ?? '';
      const partName = seg[3] ?? '';
      const failKind: DriveFailure | null =
        partName === 'content'
          ? 'sharedContent'
          : partName === 'picture'
            ? 'sharedPicture'
            : partName === 'light'
              ? 'sharedLight'
              : null;
      const part: FilePart | null =
        partName === 'content'
          ? 'whole'
          : partName === 'picture'
            ? url.searchParams.get('large') === 'true'
              ? 'large'
              : 'small'
            : partName === 'light'
              ? 'light'
              : null;
      if (!failKind || !part) return fail(route, missing());
      if (method !== 'GET' && method !== 'HEAD') return fail(route, missing());
      if (takeFailure(failKind)) return route.abort('internetdisconnected');
      const checked = checkLink();
      if ('status' in checked) return fail(route, checked);
      const { link, root } = checked;
      const item = byId(id);
      if (!item || item.trashed_at || !isInsideRoot(item.id, root.id)) {
        return fail(route, missing('Файла по ссылке нет'));
      }
      const download = url.searchParams.get('download') === 'true';
      const ready = partContent(item, part, {
        download,
        immutable: url.searchParams.has('v'),
      });
      if ('status' in ready) return fail(route, ready);
      if (storageDown()) return fail(route, offlineError());
      const range = request.headers()['range'];
      if (download && (!range || /^bytes=0-/.test(range))) {
        link.downloads += 1;
      }
      link.used_at = tick();
      return serveFile(route, item, ready.data, ready.fileOpts);
    }

    return fail(route, missing('Такого адреса нет'));
  };

  const guarded = (handler: (route: Route) => Promise<void>) => async (route: Route) => {
    if (offlineFlag) return route.abort('internetdisconnected');
    try {
      await handler(route);
    } catch (error) {
      // Ошибка самого мока не должна выглядеть как ответ сервера: тест увидит 500 с текстом.
      const text = error instanceof Error ? error.message : String(error);
      await route.fulfill({
        status: 500,
        json: { error: 'mock_error', message: `Поддельный Диск сломался: ${text}` },
      });
    }
  };

  await page.route('**/api/v1/drive/**', guarded(handleOwner));
  await page.route('**/api/drive-link/**', guarded(handleShared));

  // -------------------------------------------------------------- управление из теста

  const find = (name: string): DriveItem | undefined =>
    items.find((item) => item.name === name && !item.trashed_at) ??
    items.find((item) => item.name === name);

  const addFolder = (
    rawName: string,
    parent: string | null = null,
    over: DriveFolderOverrides = {},
  ): DriveItem => {
    if (parent) {
      const parentItem = byId(parent);
      if (!parentItem || parentItem.kind !== 'folder') throw new Error(`Нет папки ${parent}`);
    }
    const name = cleanName(rawName);
    if (name === null) throw new Error(`Плохое имя папки: ${rawName}`);
    const folder = newFolder(parent, freeName(parent, name));
    Object.assign(folder, over);
    if (folder.trashed_at) {
      trashedWith.set(folder.id, folder.id);
      nextNumbers.clear();
    }
    return folder;
  };

  const addFile = (
    rawName: string,
    parent: string | null = null,
    over: DriveFileOverrides = {},
  ): DriveItem => {
    if (parent) {
      const parentItem = byId(parent);
      if (!parentItem || parentItem.kind !== 'folder') throw new Error(`Нет папки ${parent}`);
    }
    const name = cleanName(rawName);
    if (name === null) throw new Error(`Плохое имя файла: ${rawName}`);
    const { content, ...rest } = over;
    const mime = rest.mime ?? mimeFor(name);
    const data = content ?? defaultFileBytes(name, mime);
    const item = newFile({
      parentId: parent,
      name,
      mime,
      data,
      starred: rest.starred,
      preview: rest.preview,
      large: rest.large,
      light: rest.light,
      width: rest.width,
      height: rest.height,
      durationMs: rest.duration_ms,
      takenAt: rest.taken_at,
      modifiedAt: rest.modified_at,
      createdAt: rest.created_at,
      trashedAt: rest.trashed_at,
    });
    if (rest.size !== undefined) item.size = rest.size;
    if (rest.trashed_at) nextNumbers.clear();
    return item;
  };

  const stored = (idOrName: string): Uint8Array | undefined => {
    const item = byId(idOrName) ?? find(idOrName);
    return item ? storedBytes.get(item.id) : undefined;
  };

  const addLink = (
    itemIdOrName: string,
    options: DriveLinkNew & { expires_at?: string | null } = {},
  ): DriveLink => {
    const item = byId(itemIdOrName) ?? find(itemIdOrName);
    if (!item) throw new Error(`Нет файла или папки ${itemIdOrName}`);
    const { expires_at, ...body } = options;
    const link = createLink(item, body);
    if ('status' in link) throw new Error(link.message);
    if (expires_at !== undefined) link.expires_at = expires_at;
    return link;
  };

  const closeLink = (idOrToken: string): void => {
    const link = links.find((one) => one.id === idOrToken || one.token === idOrToken);
    if (!link) throw new Error(`Нет ссылки ${idOrToken}`);
    closedLinks.add(link.id);
  };

  const expireLink = (idOrToken: string): void => {
    const link = links.find((one) => one.id === idOrToken || one.token === idOrToken);
    if (!link) throw new Error(`Нет ссылки ${idOrToken}`);
    link.expires_at = new Date(clock - 1000).toISOString();
  };

  const mock: DriveMock = {
    items,
    uploads,
    links,
    offline(value: boolean) {
      offlineFlag = value;
      return mock;
    },
    storageOffline(value: boolean) {
      storageOfflineFlag = value;
      return mock;
    },
    failNext(kind: DriveFailure) {
      failures.push(kind);
      return mock;
    },
    chunkDelay(ms: number) {
      chunkMs = ms;
      return mock;
    },
    addFolder,
    addFile,
    find,
    stored,
    addLink,
    closeLink,
    expireLink,
  };
  return mock;
}
