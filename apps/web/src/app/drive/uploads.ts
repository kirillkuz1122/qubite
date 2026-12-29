/**
 * «Диск»: очередь загрузок. Живёт вне React — уход с раздела её не прерывает.
 * Файл целиком в память не читаем: кусок берётся через `file.slice`, а в IndexedDB
 * (без байт) лежит только то, что нужно, чтобы продолжить после перезагрузки.
 */
import { useQueryClient, type QueryClient } from '@tanstack/react-query';
import { ACCOUNT_HEADER, CSRF_HEADER, csrfFromCookie, type components } from '@qubite/api-client';
import { useEffect, useSyncExternalStore } from 'react';
import { currentAccount, ME, recheckAccount } from '../../account';
import { api } from '../../api';
import { Fail, MAINTENANCE_EVENT, must } from '../../auth/client';
import type { DriveUpload, DriveUploadNew } from './api';
import { sizeText } from './model';

type Schemas = components['schemas'];
type DriveUploads = Schemas['DriveUploads'];

export interface DropFile {
  /** Файл из выбора или перетаскивания. */
  file: File;
  /** Путь папки внутри текущей папки Диска: «Лето/2026»; пусто — файл прямо в неё. */
  folder: string;
}

export type UploadStatus = 'waiting' | 'uploading' | 'checking' | 'paused' | 'done' | 'failed';

export interface UploadEntry {
  /** Постоянный ключ строки для действий. */
  key: string;
  name: string;
  size: number;
  /** Байт уже у сервера. */
  loaded: number;
  status: UploadStatus;
  /** Байт в секунду, пока идёт, иначе 0. */
  speed: number;
  /** Ошибка простыми словами; пусто, если её нет. */
  message: string;
}

export interface PendingUpload {
  /** ID загрузки на сервере — им зовут `choose`. */
  key: string;
  name: string;
  size: number;
  loaded: number;
  /** `file.lastModified` в миллисекундах. */
  modified: number;
  /** «Не тот файл» и т. п.; пусто, если всё в порядке. */
  message: string;
}

export interface UploadsView {
  items: UploadEntry[];
  pending: PendingUpload[];
  /** Растёт при `addFiles` и при успешном `choose`. */
  batch: number;
  pause(key: string): void;
  resume(key: string): void;
  cancel(key: string): void;
  retry(key: string): void;
  choose(key: string, file: File): void;
}

// ---------------------------------------------------------------- размер куска и паузы

const MIB = 1024 * 1024;
const KIB = 1024;
/** С него начинает каждый файл. */
export const CHUNK_START = MIB;
/** Больше не шлём, даже если кусок уходит мгновенно. */
export const CHUNK_MAX = 8 * MIB;
/** Меньше не режем, даже если кусок идёт долго. */
export const CHUNK_MIN = 256 * KIB;
/** Паузы после сетевых сбоев: 1, 2, 5, 10, 30 с. */
export const RETRY_DELAYS = [1_000, 2_000, 5_000, 10_000, 30_000] as const;
/** Сколько готовый файл висит в списке. */
const DONE_LINGER = 4_000;
/** Как часто обновлять активный список, пока готовится пачка файлов. */
const REFRESH_MS = 4_000;

const MSG = {
  offline: 'Нет связи. Проверьте интернет',
  storage: 'Хранилище сейчас не отвечает',
  space: 'Не хватает места на Диске',
  missing: 'Загрузка не найдена. Начните заново',
  generic: 'Не удалось загрузить файл',
} as const;

/** Размер следующего куска по времени ответа: быстрый — вдвое больше, долгий — вдвое меньше. */
export function chunkSizeAfter(current: number, elapsedMs: number): number {
  if (elapsedMs < 4_000) return Math.min(CHUNK_MAX, current * 2);
  if (elapsedMs > 12_000) return Math.max(CHUNK_MIN, Math.floor(current / 2));
  return current;
}

/** Длина куска: не длиннее остатка файла. */
export function chunkLength(size: number, offset: number, hint: number): number {
  return Math.max(0, Math.min(hint, size - offset));
}

/** Пауза перед повтором после `failures` неудач подряд; `null` — попытки кончились. */
export function retryDelay(failures: number): number | null {
  return RETRY_DELAYS[failures] ?? null;
}

/** Целые секунды из Retry-After; без заголовка, с мусором или нулём — 1 с. */
export function retryAfterSeconds(header: string | null | undefined): number {
  const text = (header ?? '').trim();
  if (/^\d+$/.test(text)) {
    const seconds = Number(text);
    if (seconds > 0 && Number.isSafeInteger(seconds)) return seconds;
  }
  return 1;
}

/** Тот же ли это файл, что ждал продолжения: имя, размер и дата точно совпадают. */
export function sameFile(
  pending: Pick<PendingUpload, 'name' | 'size' | 'modified'>,
  file: Pick<File, 'name' | 'size' | 'lastModified'>,
): boolean {
  return (
    file.name === pending.name &&
    file.size === pending.size &&
    file.lastModified === pending.modified
  );
}

// ---------------------------------------------------------------- разбор выбранного и брошенного

function isTransfer(input: FileList | DataTransfer): input is DataTransfer {
  return typeof input === 'object' && input !== null && 'items' in input;
}

function toArray<T>(list: ArrayLike<T> | null | undefined): T[] {
  const out: T[] = [];
  if (!list) return out;
  for (let i = 0; i < list.length; i++) {
    const item = list[i];
    if (item !== undefined) out.push(item);
  }
  return out;
}

function cleanFolder(path: string): string {
  return path
    .split('/')
    .map((part) => part.trim())
    .filter((part) => part.length > 0)
    .join('/');
}

function folderOfRelative(relative: string): string {
  const parts = relative.split('/').filter((part) => part.length > 0);
  return parts.length > 1 ? parts.slice(0, -1).join('/') : '';
}

function filesFromList(list: ArrayLike<File> | null | undefined): DropFile[] {
  const out: DropFile[] = [];
  for (const file of toArray(list)) {
    const relative = typeof file.webkitRelativePath === 'string' ? file.webkitRelativePath : '';
    out.push({ file, folder: folderOfRelative(relative) });
  }
  return out;
}

function entryOfItem(item: DataTransferItem | undefined): FileSystemEntry | null {
  if (!item) return null;
  try {
    if (typeof item.webkitGetAsEntry === 'function') return item.webkitGetAsEntry();
  } catch {
    // запись недоступна — пропускаем этот элемент, остальное загрузится
  }
  return null;
}

function fileOfItem(item: DataTransferItem | undefined): File | null {
  if (!item) return null;
  try {
    if (typeof item.getAsFile === 'function') return item.getAsFile();
  } catch {
    // файл не отдали — пропускаем
  }
  return null;
}

function joinFolder(parent: string, name: string): string {
  const clean = cleanFolder(name);
  if (!parent) return clean;
  if (!clean) return parent;
  return `${parent}/${clean}`;
}

function readEntryFile(entry: FileSystemEntry): Promise<File | null> {
  const source = entry as Partial<FileSystemFileEntry>;
  if (typeof source.file !== 'function') return Promise.resolve(null);
  return new Promise((resolve) => {
    try {
      source.file?.(
        (file) => resolve(file),
        () => resolve(null),
      );
    } catch {
      resolve(null);
    }
  });
}

function readEntryBatch(reader: FileSystemDirectoryReader): Promise<FileSystemEntry[] | null> {
  return new Promise((resolve) => {
    try {
      reader.readEntries(
        (entries) => resolve(Array.isArray(entries) ? entries : null),
        () => resolve(null),
      );
    } catch {
      resolve(null);
    }
  });
}

async function readEntryChildren(entry: FileSystemEntry): Promise<FileSystemEntry[]> {
  const directory = entry as Partial<FileSystemDirectoryEntry>;
  if (typeof directory.createReader !== 'function') return [];
  let reader: FileSystemDirectoryReader;
  try {
    reader = directory.createReader();
  } catch {
    return [];
  }
  const all: FileSystemEntry[] = [];
  // Браузер отдаёт содержимое папки пачками (до 100), пока не вернёт пустой массив.
  for (;;) {
    const batch = await readEntryBatch(reader);
    if (!batch || batch.length === 0) return all;
    for (const child of batch) all.push(child);
  }
}

interface WalkedEntry {
  files: DropFile[];
  /** Папки, внутри которых нет ни одного файла (включая вложенные). */
  empty: string[];
  hasFiles: boolean;
}

async function walkEntry(entry: FileSystemEntry, folder: string): Promise<WalkedEntry> {
  if (entry.isFile) {
    const file = await readEntryFile(entry);
    return file
      ? { files: [{ file, folder: cleanFolder(folder) }], empty: [], hasFiles: true }
      : { files: [], empty: [], hasFiles: false };
  }
  if (!entry.isDirectory) return { files: [], empty: [], hasFiles: false };
  const path = joinFolder(folder, entry.name);
  const children = await readEntryChildren(entry);
  const files: DropFile[] = [];
  const empty: string[] = [];
  let hasFiles = false;
  for (const child of children) {
    const walked = await walkEntry(child, path);
    if (walked.hasFiles) hasFiles = true;
    for (const one of walked.files) files.push(one);
    for (const one of walked.empty) empty.push(one);
  }
  if (!hasFiles && path) empty.push(path);
  return { files, empty, hasFiles };
}

/** Что достали из выпавшего или выбранного: файлы с путями и папки без файлов. */
export interface DropContents {
  files: DropFile[];
  folders: string[];
}

/**
 * Один проход по дереву: файлы и пустые папки (с родителями, чтобы было к чему их привязать).
 * Непустые папки сервер сам создаст по полю `folder` файла.
 */
export async function dropContents(input: FileList | DataTransfer): Promise<DropContents> {
  if (!isTransfer(input)) return { files: filesFromList(input), folders: [] };
  // Снимаем записи синхронно: после первого `await` DataTransfer уже пуст.
  const items = toArray(input.items);
  const entries = items.map((item) => entryOfItem(item));
  if (items.length === 0) return { files: filesFromList(input.files), folders: [] };
  const files: DropFile[] = [];
  const empty: string[] = [];
  let anyEntry = false;
  for (let i = 0; i < items.length; i++) {
    const entry = entries[i] ?? null;
    if (entry) {
      anyEntry = true;
      const walked = await walkEntry(entry, '');
      for (const one of walked.files) files.push(one);
      for (const one of walked.empty) empty.push(one);
      continue;
    }
    const file = fileOfItem(items[i]);
    if (file) files.push({ file, folder: '' });
  }
  if (files.length === 0 && !anyEntry && input.files) {
    return { files: filesFromList(input.files), folders: [] };
  }
  return { files, folders: folderTree(empty) };
}

// ---------------------------------------------------------------- папки на Диске

/** Пути с добавленными родителями; родители раньше детей, без повторов. */
function folderTree(paths: string[]): string[] {
  const seen = new Set<string>();
  const ordered: { path: string; depth: number; index: number }[] = [];
  for (const raw of paths) {
    const parts = raw
      .split('/')
      .map((part) => part.trim())
      .filter((part) => part.length > 0);
    for (let i = 1; i <= parts.length; i++) {
      const path = parts.slice(0, i).join('/');
      if (seen.has(path)) continue;
      seen.add(path);
      ordered.push({ path, depth: i, index: ordered.length });
    }
  }
  ordered.sort((a, b) => a.depth - b.depth || a.index - b.index);
  return ordered.map((entry) => entry.path);
}

/** Создать папку: её id, `exists` — имя занято, `null` — сервер не ответил. */
async function postFolder(
  parentId: string | null,
  name: string,
): Promise<{ id: string } | { exists: true } | null> {
  try {
    const item = await must(
      api.POST('/api/v1/drive/folders', {
        body: { name, parent_id: parentId },
      }),
    );
    return { id: item.id };
  } catch (e) {
    if (e instanceof Fail) {
      if (e.code === 'account_mismatch') recheckAccount();
      if (e.code === 'exists') return { exists: true };
    }
    return null;
  }
}

/** Живая папка с этим именем в родителе: её мог создать файл или параллельная загрузка. */
async function findFolder(parentId: string | null, name: string): Promise<string | null> {
  let skip = 0;
  for (;;) {
    const page = await must(
      api.GET('/api/v1/drive/items', {
        params: {
          query: {
            view: 'folder',
            sort: 'name',
            skip,
            ...(parentId ? { parent: parentId } : {}),
          },
        },
      }),
    );
    const found = page.items.find((item) => item.kind === 'folder' && item.name === name);
    if (found) return found.id;
    if (page.next == null) return null;
    skip = page.next;
  }
}

/** Тот ли ещё человек вошёл. Пока неизвестно, кто вошёл, — тот: чьё это, скажет первый ответ. */
function stillHere(owner: string | undefined): boolean {
  return owner === undefined || currentAccount() === owner;
}

/**
 * Создать пустые папки и их родителей: непустые сервер сделает сам по полю `folder` файлов.
 * Имя занято — ищем уже живую папку в родителе и кладём вложенные пустые папки в неё.
 */
export async function addFolders(paths: string[], parent: string | null): Promise<void> {
  const owner = currentAccount();
  try {
    const tree = folderTree(paths);
    if (tree.length === 0) return;
    const resolved = new Map<string, string | null>();
    resolved.set('', parent);
    let created = false;
    for (const path of tree) {
      const cut = path.lastIndexOf('/');
      const parentPath = cut >= 0 ? path.slice(0, cut) : '';
      const name = cut >= 0 ? path.slice(cut + 1) : path;
      if (!resolved.has(parentPath)) continue;
      if (!stillHere(owner)) return;
      const parentId = resolved.get(parentPath) ?? null;
      const result = await postFolder(parentId, name);
      if (result === null) continue;
      let id: string;
      if ('id' in result) {
        id = result.id;
        created = true;
      } else {
        const found = await findFolder(parentId, name).catch(() => null);
        if (found === null) continue;
        id = found;
      }
      resolved.set(path, id);
    }
    if (created) refreshDriveNow();
  } catch {
    // создание папок не должно валить загрузку файлов
  }
}

// ---------------------------------------------------------------- IndexedDB (без байт файла)

const DB_NAME = 'qubite-drive-uploads';
const STORE_NAME = 'uploads';

interface StoredUpload {
  id: string;
  account: string;
  name: string;
  size: number;
  modified: number;
  parent: string | null;
  folder: string;
  offset: number;
}

let dbPromise: Promise<IDBDatabase> | null = null;
let dbChain: Promise<void> = Promise.resolve();

function openDb(): Promise<IDBDatabase> {
  if (!dbPromise) {
    dbPromise = new Promise((resolve, reject) => {
      if (typeof indexedDB === 'undefined') {
        reject(new Error('IndexedDB недоступна'));
        return;
      }
      let request: IDBOpenDBRequest;
      try {
        request = indexedDB.open(DB_NAME, 1);
      } catch (e) {
        reject(e);
        return;
      }
      request.onupgradeneeded = () => {
        const db = request.result;
        if (!db.objectStoreNames.contains(STORE_NAME)) {
          db.createObjectStore(STORE_NAME, { keyPath: 'id' });
        }
      };
      request.onsuccess = () => resolve(request.result);
      request.onerror = () => reject(request.error ?? new Error('IndexedDB недоступна'));
    });
    dbPromise.catch(() => {
      dbPromise = null;
    });
  }
  return dbPromise;
}

/** Пишем строго по очереди, чтобы ранняя запись не перебила позднее удаление. */
function dbWrite(action: (store: IDBObjectStore) => void): Promise<void> {
  const run = dbChain.then(async () => {
    try {
      const db = await openDb();
      await new Promise<void>((resolve, reject) => {
        const tx = db.transaction(STORE_NAME, 'readwrite');
        action(tx.objectStore(STORE_NAME));
        tx.oncomplete = () => resolve();
        tx.onerror = () => reject(tx.error ?? new Error('IndexedDB'));
        tx.onabort = () => reject(tx.error ?? new Error('IndexedDB'));
      });
    } catch {
      // Браузер не дал место — загрузка всё равно идёт, продолжить после перезагрузки не выйдет.
    }
  });
  dbChain = run.catch(() => undefined);
  return run;
}

async function readStored(): Promise<StoredUpload[]> {
  await dbChain;
  try {
    const db = await openDb();
    return await new Promise<StoredUpload[]>((resolve) => {
      const tx = db.transaction(STORE_NAME, 'readonly');
      const request = tx.objectStore(STORE_NAME).getAll();
      request.onsuccess = () => {
        const rows: unknown = request.result;
        resolve(Array.isArray(rows) ? (rows as StoredUpload[]) : []);
      };
      request.onerror = () => resolve([]);
    });
  } catch {
    return [];
  }
}

function forgetUpload(id: string | null): void {
  if (!id) return;
  void dbWrite((store) => {
    store.delete(id);
  });
}

// ---------------------------------------------------------------- состояние очереди

interface Task {
  key: string;
  /** Чей это файл: при смене аккаунта задачи прежнего убираются из очереди. */
  account: string | null;
  file: File;
  name: string;
  size: number;
  modified: number;
  parent: string | null;
  folder: string;
  loaded: number;
  status: UploadStatus;
  speed: number;
  message: string;
  requestId: string | null;
  uploadId: string | null;
  chunk: number;
  /** Неудачи сети подряд — для пауз 1, 2, 5, 10, 30 с. */
  failures: number;
  /** Поколение запуска: пауза, отмена и «Ещё раз» его меняют. */
  token: number;
  abortCurrent: (() => void) | null;
  doneTimer: ReturnType<typeof setTimeout> | null;
  cancelled: boolean;
  /** Перед кусками спросить у сервера, откуда продолжать. */
  needsServer: boolean;
  /** Упало из-за сети — событие `online` само поставит в очередь. */
  networkFailed: boolean;
  /** Убрали при смене аккаунта: поздний ответ сервера не трогаем, загрузку не бросаем. */
  detached: boolean;
  /** Нужна ли запись в IndexedDB: после 404 и неверного хеша она забыта. */
  keepRecord: boolean;
  queuedAt: number;
}

interface PendingItem extends PendingUpload {
  parent: string | null;
  folder: string;
  account: string | null;
}

type UploadState = 'uploading' | 'checking' | 'done' | 'failed';

interface Reply {
  id: string;
  name: string;
  size: number;
  offset: number;
  state: UploadState;
  message: string;
}

const tasks: Task[] = [];
let pendingList: PendingItem[] = [];
let batch = 0;
let localSeq = 0;
let queueSeq = 0;
let snapshot: UploadsView | null = null;
const listeners = new Set<() => void>();
const onlineWaiters = new Set<() => void>();
let onlineAttached = false;
let unloadAttached = false;
let activeClient: QueryClient | null = null;
/** Последний известный ответ «кто вошёл»: `undefined` — ещё не ответили, `null` — никто. */
let accountState: string | null | undefined;
/** Сверка по этому аккаунту прошла; после сбоя GET /uploads повторяем её по online. */
let accountSynced = false;
let reconcileVersion = 0;

function makeTask(
  key: string,
  file: File,
  parent: string | null,
  folder: string,
  extra: Partial<Pick<Task, 'loaded' | 'uploadId' | 'needsServer'>> = {},
): Task {
  return {
    key,
    account: currentAccount() ?? null,
    file,
    name: file.name,
    size: file.size,
    modified: file.lastModified,
    parent,
    folder,
    loaded: extra.loaded ?? 0,
    status: 'waiting',
    speed: 0,
    message: '',
    requestId: null,
    uploadId: extra.uploadId ?? null,
    chunk: CHUNK_START,
    failures: 0,
    token: 0,
    abortCurrent: null,
    doneTimer: null,
    cancelled: false,
    needsServer: extra.needsServer ?? false,
    networkFailed: false,
    detached: false,
    keepRecord: true,
    queuedAt: ++queueSeq,
  };
}

function findTask(key: string): Task | undefined {
  return tasks.find((task) => task.key === key);
}

function live(task: Task, token: number): boolean {
  return !task.cancelled && task.token === token && tasks.includes(task);
}

let refreshTimer: ReturnType<typeof setTimeout> | null = null;
/** Готовые файлы ещё не показаны общим обновлением (пока очередь шла — только список). */
let refreshOwed = false;

/** Перечитать всё про Диск сразу (после папок и когда очередь опустела). */
function refreshDriveNow(): void {
  if (refreshTimer !== null) {
    clearTimeout(refreshTimer);
    refreshTimer = null;
  }
  refreshOwed = false;
  if (!activeClient) return;
  void activeClient.invalidateQueries({ queryKey: ['drive'] });
}

/** Пока идёт пачка — только активный список: место и открытый файл обновятся в конце. */
function invalidateActiveList(): void {
  if (!activeClient) return;
  void activeClient.invalidateQueries({
    predicate: (query) =>
      query.isActive() && query.queryKey[0] === 'drive' && query.queryKey[2] === 'list',
  });
}

/** Первый готовый файл пачки ставит один таймер на 4 с; следующие его не сдвигают. */
function invalidateDrive(): void {
  if (!activeClient || refreshTimer !== null) return;
  refreshTimer = setTimeout(() => {
    refreshTimer = null;
    invalidateActiveList();
  }, REFRESH_MS);
}

function queueRunning(): boolean {
  return tasks.some(
    (task) =>
      task.status === 'waiting' || task.status === 'uploading' || task.status === 'checking',
  );
}

/** Очередь опустела раньше последнего готового файла (пауза, отмена, ошибка) — обновить всё сразу. */
function refreshIfIdle(): void {
  if (!refreshOwed || queueRunning()) return;
  refreshDriveNow();
}

function buildSnapshot(): UploadsView {
  const account = currentAccount() ?? null;
  return {
    items: tasks
      .filter((task) => task.account === account)
      .map((task) => ({
        key: task.key,
        name: task.name,
        size: task.size,
        loaded: task.loaded,
        status: task.status,
        speed: task.speed,
        message: task.message,
      })),
    pending: pendingList
      .filter((item) => item.account === account)
      .map((item) => ({
        key: item.key,
        name: item.name,
        size: item.size,
        loaded: item.loaded,
        modified: item.modified,
        message: item.message,
      })),
    batch,
    pause,
    resume,
    cancel,
    retry,
    choose,
  };
}

function getSnapshot(): UploadsView {
  if (!snapshot) snapshot = buildSnapshot();
  return snapshot;
}

function subscribe(listener: () => void): () => void {
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
}

const beforeUnload = (event: BeforeUnloadEvent): void => {
  event.preventDefault();
  event.returnValue = '';
};

function syncBeforeUnload(): void {
  if (typeof window === 'undefined') return;
  const active = tasks.some(
    (task) =>
      task.status === 'waiting' || task.status === 'uploading' || task.status === 'checking',
  );
  if (active && !unloadAttached) {
    window.addEventListener('beforeunload', beforeUnload);
    unloadAttached = true;
  } else if (!active && unloadAttached) {
    window.removeEventListener('beforeunload', beforeUnload);
    unloadAttached = false;
  }
}

function emit(): void {
  snapshot = null;
  syncBeforeUnload();
  for (const listener of [...listeners]) listener();
}

function onOnline(): void {
  for (const wake of [...onlineWaiters]) wake();
  let changed = false;
  for (const task of [...tasks]) {
    if (task.status === 'failed' && task.networkFailed) {
      task.status = 'waiting';
      task.message = '';
      task.networkFailed = false;
      task.failures = 0;
      task.speed = 0;
      task.needsServer = !!task.uploadId;
      task.queuedAt = ++queueSeq;
      changed = true;
    }
  }
  if (changed) emit();
  pump();
  // Сеть вернулась: «кто вошёл» ещё не ответил или сверка не достучалась — пробуем снова.
  if (!accountSynced) {
    if (accountState !== undefined) syncAccount(accountState);
    else if (activeClient?.getQueryState(ME)?.fetchStatus !== 'fetching') recheckAccount();
  }
}

function ensureOnlineListener(): void {
  if (onlineAttached || typeof window === 'undefined') return;
  window.addEventListener('online', onOnline);
  onlineAttached = true;
}

function activeCount(): number {
  return tasks.filter((task) => task.status === 'uploading' || task.status === 'checking').length;
}

function nextWaiting(): Task | undefined {
  let best: Task | undefined;
  for (const task of tasks) {
    if (task.status !== 'waiting') continue;
    if (!best || task.queuedAt < best.queuedAt) best = task;
  }
  return best;
}

function pump(): void {
  let started = false;
  while (activeCount() < 2) {
    const task = nextWaiting();
    if (!task) break;
    task.status = 'uploading';
    task.speed = 0;
    task.message = '';
    task.token += 1;
    const token = task.token;
    started = true;
    void runTask(task, token);
  }
  if (started) emit();
}

// ---------------------------------------------------------------- запись журнала

function saveTask(task: Task): void {
  if (!task.uploadId) return;
  const account = task.account;
  if (!account) return;
  const record: StoredUpload = {
    id: task.uploadId,
    account,
    name: task.name,
    size: task.size,
    modified: task.modified,
    parent: task.parent,
    folder: task.folder,
    offset: task.loaded,
  };
  void dbWrite((store) => {
    store.put(record);
  });
}

// ---------------------------------------------------------------- ответы сервера и ошибки

function readRecord(value: unknown): Record<string, unknown> | null {
  if (typeof value !== 'object' || value === null) return null;
  return value as Record<string, unknown>;
}

function parseJson(text: string): unknown {
  try {
    return JSON.parse(text);
  } catch {
    return null;
  }
}

function readReply(value: unknown): Reply | null {
  const record = readRecord(value);
  if (!record) return null;
  const { id, name, size, offset, state, message } = record;
  if (
    typeof id !== 'string' ||
    typeof name !== 'string' ||
    typeof size !== 'number' ||
    typeof offset !== 'number'
  ) {
    return null;
  }
  if (state !== 'uploading' && state !== 'checking' && state !== 'done' && state !== 'failed') {
    return null;
  }
  return { id, name, size, offset, state, message: typeof message === 'string' ? message : '' };
}

function readError(value: unknown): { code: string; message: string } {
  const record = readRecord(value);
  if (!record) return { code: '', message: '' };
  return {
    code: typeof record.error === 'string' ? record.error : '',
    message: typeof record.message === 'string' ? record.message : '',
  };
}

function toReply(upload: DriveUpload): Reply {
  return {
    id: upload.id,
    name: upload.name,
    size: upload.size,
    offset: upload.offset,
    state: upload.state,
    message: upload.message ?? '',
  };
}

type Answer<T> =
  | { kind: 'ok'; value: T }
  | { kind: 'http'; status: number; code: string; message: string; retryAfter: number }
  | { kind: 'network' };

type CallResult<T> = {
  data?: T;
  error?: unknown;
  response: {
    ok: boolean;
    status: number;
    headers?: { get(name: string): string | null } | undefined;
  };
};

/** Ответ JSON-запроса в одном виде с куском: статус, код, текст и пауза из Retry-After. */
async function callJson<T>(call: Promise<CallResult<T>>): Promise<Answer<T>> {
  let r: CallResult<T>;
  try {
    r = await call;
  } catch {
    return { kind: 'network' };
  }
  if (r.error === undefined && r.response.ok) return { kind: 'ok', value: r.data as T };
  const body = readError(r.error);
  const status = r.response.status;
  // включили техработы — пусть экран узнает сразу, а не через полминуты
  if (body.code === 'maintenance') globalThis.dispatchEvent?.(new Event(MAINTENANCE_EVENT));
  let retryAfter = 1;
  if (status === 429) {
    try {
      retryAfter = retryAfterSeconds(r.response.headers?.get('Retry-After') ?? null);
    } catch {
      retryAfter = 1;
    }
  }
  return {
    kind: 'http',
    status,
    code: body.code || `http_${status}`,
    message: body.message,
    retryAfter,
  };
}

type Action =
  | { kind: 'retry'; delayMs: number; wake: boolean }
  | { kind: 'failed'; message: string; network: boolean; forget: boolean }
  | { kind: 'missing'; message: string }
  | { kind: 'gap' };

type FailureAnswer = Exclude<Answer<unknown>, { kind: 'ok' }>;

function networkFailure(task: Task): Action {
  const delay = retryDelay(task.failures);
  if (delay === null) return { kind: 'failed', message: MSG.offline, network: true, forget: false };
  task.failures += 1;
  return { kind: 'retry', delayMs: delay, wake: true };
}

/** Одно место, где статус ответа превращается в решение: ждать, повторить, сдаться. */
function classify(task: Task, answer: FailureAnswer): Action {
  if (answer.kind === 'network') return networkFailure(task);
  const { status, code, message, retryAfter } = answer;
  if (status === 429) return { kind: 'retry', delayMs: retryAfter * 1000, wake: false };
  if (status === 503) {
    return { kind: 'failed', message: MSG.storage, network: false, forget: false };
  }
  if (status === 507) return { kind: 'failed', message: MSG.space, network: false, forget: false };
  // У POST 404 значит «нет папки» (её убрали в корзину), у остальных — «загрузки нет».
  if (status === 404) return { kind: 'missing', message };
  if (status === 409 && code === 'gap') return { kind: 'gap' };
  if (status === 0 || status >= 500) return networkFailure(task);
  if (code === 'account_mismatch') recheckAccount();
  return {
    kind: 'failed',
    message: message || MSG.generic,
    network: false,
    forget: false,
  };
}

type WithRetry<T> =
  | { kind: 'ok'; value: T }
  | { kind: 'late'; value: T }
  | { kind: 'failed'; message: string; network: boolean; forget: boolean }
  | { kind: 'missing'; message: string }
  | { kind: 'gap' }
  | { kind: 'stopped' };

/**
 * Повтор запроса с теми же паузами, что у куска. `late` — ответ пришёл уже после паузы,
 * отмены или смены аккаунта: решает вызывающий, что с ним делать.
 */
async function withRetry<T>(
  task: Task,
  token: number,
  attempt: () => Promise<Answer<T> | { kind: 'aborted' }>,
): Promise<WithRetry<T>> {
  for (;;) {
    if (!live(task, token)) return { kind: 'stopped' };
    const answer = await attempt();
    if (answer.kind === 'aborted') return { kind: 'stopped' };
    if (answer.kind === 'ok') {
      if (!live(task, token)) return { kind: 'late', value: answer.value };
      task.failures = 0;
      return answer;
    }
    if (!live(task, token)) return { kind: 'stopped' };
    const action = classify(task, answer);
    if (action.kind === 'retry') {
      const ok = await wait(task, action.delayMs, action.wake);
      if (!ok) return { kind: 'stopped' };
      continue;
    }
    return action;
  }
}

function deleteRemote(uploadId: string): void {
  void must(api.DELETE('/api/v1/drive/uploads/{id}', { params: { path: { id: uploadId } } })).catch(
    () => undefined,
  );
}

// ---------------------------------------------------------------- ожидание и кусок

/** Подождать `ms`; `false` — прервали паузой/отменой; `online` будит, если `wake` — true. */
function wait(task: Task, ms: number, wake: boolean): Promise<boolean> {
  return new Promise((resolve) => {
    let settled = false;
    const finish = (ok: boolean) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      onlineWaiters.delete(onWake);
      if (task.abortCurrent === abort) task.abortCurrent = null;
      resolve(ok);
    };
    const abort = () => finish(false);
    const onWake = () => finish(true);
    const timer = setTimeout(onWake, ms);
    task.abortCurrent = abort;
    if (wake) onlineWaiters.add(onWake);
  });
}

function sendChunk(
  task: Task,
  uploadId: string,
  offset: number,
  len: number,
): Promise<Answer<Reply> | { kind: 'aborted' }> {
  return new Promise((resolve) => {
    const blob = task.file.slice(offset, offset + len);
    const xhr = new XMLHttpRequest();
    let settled = false;
    let sampleAt = Date.now();
    let sampleBytes = 0;

    const finish = (outcome: Answer<Reply> | { kind: 'aborted' }) => {
      if (settled) return;
      settled = true;
      if (task.abortCurrent === abort) task.abortCurrent = null;
      resolve(outcome);
    };
    const abort = () => {
      finish({ kind: 'aborted' });
      try {
        xhr.abort();
      } catch {
        // запрос уже закрыт
      }
    };

    xhr.open('PUT', `/api/v1/drive/uploads/${encodeURIComponent(uploadId)}?offset=${offset}`);
    xhr.setRequestHeader('Content-Type', 'application/octet-stream');
    const csrf = csrfFromCookie();
    if (csrf) xhr.setRequestHeader(CSRF_HEADER, csrf);
    const account = currentAccount();
    if (account) xhr.setRequestHeader(ACCOUNT_HEADER, account);

    if (xhr.upload) {
      xhr.upload.onprogress = (event) => {
        const now = Date.now();
        if (now - sampleAt < 250) return;
        const dt = (now - sampleAt) / 1000;
        const sent = event.loaded;
        if (dt > 0 && sent >= sampleBytes) {
          task.speed = Math.round((sent - sampleBytes) / dt);
          sampleAt = now;
          sampleBytes = sent;
          emit();
        }
      };
    }

    xhr.onload = () => {
      const status = xhr.status;
      if (status === 200) {
        const reply = readReply(parseJson(xhr.responseText));
        if (reply) finish({ kind: 'ok', value: reply });
        else finish({ kind: 'http', status, code: '', message: '', retryAfter: 1 });
        return;
      }
      const body = readError(parseJson(xhr.responseText));
      let retryAfter = 1;
      if (status === 429) {
        let header: string | null;
        try {
          header = xhr.getResponseHeader('Retry-After');
        } catch {
          header = null;
        }
        retryAfter = retryAfterSeconds(header);
      }
      if ((status === 0 || status >= 500) && status !== 503 && status !== 507) {
        finish({ kind: 'network' });
        return;
      }
      finish({ kind: 'http', status, code: body.code, message: body.message, retryAfter });
    };
    xhr.onerror = () => finish({ kind: 'network' });
    xhr.onabort = () => finish({ kind: 'aborted' });
    task.abortCurrent = abort;
    try {
      xhr.send(blob);
    } catch {
      finish({ kind: 'network' });
    }
  });
}

// ---------------------------------------------------------------- переходы строки загрузки

function removeTask(task: Task): void {
  const at = tasks.indexOf(task);
  if (at >= 0) tasks.splice(at, 1);
  emit();
}

function completeTask(task: Task, reply?: Reply): void {
  if (reply) task.uploadId = reply.id;
  task.loaded = task.size;
  task.status = 'done';
  task.speed = 0;
  task.message = '';
  task.networkFailed = false;
  task.needsServer = false;
  task.abortCurrent = null;
  if (task.uploadId) forgetUpload(task.uploadId);
  // Пачка мелких файлов обновляет только активный список; после последнего — всё сразу.
  refreshOwed = true;
  if (queueRunning()) invalidateDrive();
  else refreshDriveNow();
  if (task.doneTimer !== null) clearTimeout(task.doneTimer);
  task.doneTimer = setTimeout(() => {
    task.doneTimer = null;
    removeTask(task);
  }, DONE_LINGER);
  emit();
  pump();
}

/**
 * `forget` — только когда сервер загрузку не помнит или отверг (404, не сошёлся хеш).
 * Сеть и 503/507 запись оставляют: после перезагрузки предложим выбрать тот же файл.
 */
function failTask(task: Task, message: string, network = false, forget = false): void {
  task.status = 'failed';
  task.speed = 0;
  task.message = message;
  task.networkFailed = network;
  task.needsServer = false;
  task.abortCurrent = null;
  if (forget) {
    task.keepRecord = false;
    task.requestId = null;
    if (task.uploadId) forgetUpload(task.uploadId);
  }
  emit();
  pump();
  refreshIfIdle();
}

function enterChecking(task: Task): void {
  task.status = 'checking';
  task.speed = 0;
  task.abortCurrent = null;
  emit();
}

function applyReply(task: Task, reply: Reply, token: number): 'next' | 'checking' | 'stop' {
  if (!live(task, token)) return 'stop';
  task.uploadId = reply.id;
  task.keepRecord = true;
  if (reply.state === 'done') {
    completeTask(task, reply);
    return 'stop';
  }
  if (reply.state === 'failed') {
    failTask(task, reply.message || MSG.generic, false, true);
    return 'stop';
  }
  if (reply.state === 'checking') {
    task.loaded = Math.max(task.loaded, Math.min(task.size, reply.offset));
    enterChecking(task);
    return 'checking';
  }
  if (reply.offset >= task.size) {
    task.loaded = Math.max(task.loaded, task.size);
    enterChecking(task);
    return 'checking';
  }
  task.loaded = reply.offset;
  task.message = '';
  saveTask(task);
  emit();
  return 'next';
}

// ---------------------------------------------------------------- запросы к серверу

async function beginUpload(task: Task, token: number): Promise<'next' | 'checking' | 'stop'> {
  if (!task.requestId) task.requestId = crypto.randomUUID();
  const body: DriveUploadNew = {
    id: task.requestId,
    name: task.name,
    size: task.size,
    modified_at: new Date(task.modified).toISOString(),
    ...(task.parent ? { parent_id: task.parent } : {}),
    ...(task.folder ? { folder: task.folder } : {}),
  };
  const result = await withRetry<Reply>(task, token, async () => {
    const answer = await callJson(api.POST('/api/v1/drive/uploads', { body }));
    return answer.kind === 'ok' ? { kind: 'ok', value: toReply(answer.value) } : answer;
  });
  if (result.kind === 'stopped') return 'stop';
  if (result.kind === 'failed') {
    failTask(task, result.message, result.network, result.forget);
    return 'stop';
  }
  if (result.kind === 'missing') {
    failTask(task, result.message || MSG.missing);
    return 'stop';
  }
  if (result.kind === 'gap') {
    failTask(task, MSG.generic);
    return 'stop';
  }
  if (result.kind === 'late') {
    const reply = result.value;
    if (task.detached) {
      // Задачу убрали при смене аккаунта: загрузку на сервере не бросаем, владелец продолжит.
      if (reply.state === 'uploading' && !task.uploadId) {
        task.uploadId = reply.id;
        task.loaded = reply.offset;
        task.keepRecord = true;
        saveTask(task);
      }
      return 'stop';
    }
    if (task.cancelled) {
      if (reply.state !== 'done') deleteRemote(reply.id);
      return 'stop';
    }
    if (task.status === 'paused' && !task.uploadId) {
      // Пауза, пока шёл POST: сервер уже завёл загрузку — забираем её, второй раз не начинаем.
      task.uploadId = reply.id;
      task.keepRecord = true;
      if (reply.state === 'uploading') {
        task.loaded = reply.offset;
        saveTask(task);
      } else if (reply.state === 'done') {
        completeTask(task, reply);
      } else if (reply.state === 'failed') {
        failTask(task, reply.message || MSG.generic, false, true);
      } else {
        task.loaded = Math.max(task.loaded, Math.min(task.size, reply.offset));
      }
      return 'stop';
    }
    if (reply.state === 'done') {
      // Файл уже на сервере (пустой или такой же есть): отмечаем готовым, лишний запуск бросим.
      task.token += 1;
      completeTask(task, reply);
      return 'stop';
    }
    if (reply.id !== task.uploadId) deleteRemote(reply.id);
    return 'stop';
  }
  return applyReply(task, result.value, token);
}

type RemoteResult =
  | { kind: 'ok'; reply: Reply }
  | { kind: 'missing' }
  | { kind: 'stopped' }
  | { kind: 'failed'; message: string; network?: boolean };

async function getUpload(task: Task, token: number): Promise<RemoteResult> {
  const uploadId = task.uploadId;
  if (!uploadId) return { kind: 'missing' };
  const result = await withRetry<Reply>(task, token, async () => {
    const answer = await callJson(
      api.GET('/api/v1/drive/uploads/{id}', { params: { path: { id: uploadId } } }),
    );
    return answer.kind === 'ok' ? { kind: 'ok', value: toReply(answer.value) } : answer;
  });
  if (result.kind === 'stopped' || result.kind === 'late') return { kind: 'stopped' };
  if (result.kind === 'missing') return { kind: 'missing' };
  if (result.kind === 'failed') {
    return result.network
      ? { kind: 'failed', message: result.message, network: true }
      : { kind: 'failed', message: result.message };
  }
  if (result.kind === 'gap') return { kind: 'failed', message: MSG.generic };
  return { kind: 'ok', reply: result.value };
}

async function syncFromServer(task: Task, token: number): Promise<'next' | 'checking' | 'stop'> {
  const uploadId = task.uploadId;
  if (!uploadId) return 'next';
  const result = await getUpload(task, token);
  if (result.kind === 'stopped') return 'stop';
  if (result.kind === 'missing') {
    // Сервер загрузку не помнит — начинаем с начала с тем же файлом.
    forgetUpload(uploadId);
    task.requestId = null;
    task.uploadId = null;
    task.loaded = 0;
    task.chunk = CHUNK_START;
    task.message = '';
    emit();
    return 'next';
  }
  if (result.kind === 'failed') {
    failTask(task, result.message, result.network ?? false);
    return 'stop';
  }
  const reply = result.reply;
  if (reply.state === 'failed') {
    // Прошлая попытка не принята — новый POST с тем же файлом.
    forgetUpload(reply.id);
    task.requestId = null;
    task.uploadId = null;
    task.loaded = 0;
    task.chunk = CHUNK_START;
    task.message = '';
    emit();
    return 'next';
  }
  return applyReply(task, reply, token);
}

async function pollChecking(task: Task, token: number): Promise<'stop' | 'next'> {
  for (;;) {
    if (!live(task, token)) return 'stop';
    // Спрашиваем раз в секунду: сервер сам сказал, что проверка не уложилась в 2 с.
    const waited = await wait(task, 1_000, false);
    if (!waited) return 'stop';
    if (!live(task, token)) return 'stop';
    const result = await getUpload(task, token);
    if (result.kind === 'stopped') return 'stop';
    if (result.kind === 'missing') {
      failTask(task, MSG.missing, false, true);
      return 'stop';
    }
    if (result.kind === 'failed') {
      failTask(task, result.message, result.network ?? false);
      return 'stop';
    }
    const reply = result.reply;
    if (reply.state === 'done') {
      completeTask(task, reply);
      return 'stop';
    }
    if (reply.state === 'failed') {
      failTask(task, reply.message || MSG.generic, false, true);
      return 'stop';
    }
    if (reply.state === 'uploading' && reply.offset < task.size) {
      task.status = 'uploading';
      task.loaded = reply.offset;
      task.speed = 0;
      saveTask(task);
      emit();
      return 'next';
    }
  }
}

/** Гонит куски, пока не всё: `false` — остановиться, `true` — runTask сам решит, что дальше. */
async function uploadChunks(task: Task, token: number): Promise<boolean> {
  for (;;) {
    if (!live(task, token)) return false;
    const uploadId = task.uploadId;
    if (!uploadId) return true;
    if (task.loaded >= task.size) {
      enterChecking(task);
      return true;
    }
    const len = chunkLength(task.size, task.loaded, task.chunk);
    const offset = task.loaded;
    const sentAt = Date.now();
    const result = await withRetry<Reply>(task, token, () =>
      sendChunk(task, uploadId, offset, len),
    );
    if (result.kind === 'stopped') return false;
    if (result.kind === 'late') {
      if (task.detached) {
        const reply = result.value;
        if (reply.state !== 'failed' && task.keepRecord) {
          task.loaded = Math.max(task.loaded, Math.min(task.size, reply.offset));
          saveTask(task);
        }
      }
      return false;
    }
    if (result.kind === 'ok') {
      task.speed = 0;
      task.chunk = chunkSizeAfter(task.chunk, Date.now() - sentAt);
      const next = applyReply(task, result.value, token);
      if (next === 'next') continue;
      return next === 'checking';
    }
    if (result.kind === 'gap') {
      // 409 gap: правду о месте знает сервер — спросить его и продолжить с offset.
      const synced = await syncFromServer(task, token);
      if (synced === 'stop') return false;
      continue;
    }
    if (result.kind === 'missing') {
      failTask(task, MSG.missing, false, true);
      return false;
    }
    if (result.kind === 'failed') {
      failTask(task, result.message, result.network, result.forget);
      return false;
    }
    return false;
  }
}

async function runTask(task: Task, token: number): Promise<void> {
  try {
    for (;;) {
      if (!live(task, token)) return;
      if (task.status === 'checking') {
        const result = await pollChecking(task, token);
        if (result === 'next') continue;
        return;
      }
      if (task.uploadId && task.needsServer) {
        task.needsServer = false;
        const result = await syncFromServer(task, token);
        if (result === 'stop') return;
        continue;
      }
      if (!task.uploadId) {
        const result = await beginUpload(task, token);
        if (result === 'stop') return;
        continue;
      }
      if (task.status !== 'uploading') return;
      const more = await uploadChunks(task, token);
      if (!more) return;
      continue;
    }
  } catch {
    if (live(task, token)) failTask(task, MSG.generic);
  }
}

// ---------------------------------------------------------------- действия

function pause(key: string): void {
  const task = findTask(key);
  if (!task) return;
  if (task.status === 'waiting') {
    task.status = 'paused';
    task.speed = 0;
    emit();
    return;
  }
  if (task.status !== 'uploading') return;
  task.status = 'paused';
  task.speed = 0;
  task.token += 1;
  const abort = task.abortCurrent;
  task.abortCurrent = null;
  abort?.();
  if (task.uploadId) saveTask(task);
  emit();
  pump();
  refreshIfIdle();
}

function resume(key: string): void {
  const task = findTask(key);
  if (!task || task.status !== 'paused') return;
  task.status = 'waiting';
  task.message = '';
  task.speed = 0;
  task.failures = 0;
  task.needsServer = !!task.uploadId;
  task.queuedAt = ++queueSeq;
  emit();
  pump();
}

function retry(key: string): void {
  const task = findTask(key);
  if (!task || task.status !== 'failed') return;
  task.status = 'waiting';
  task.message = '';
  task.speed = 0;
  task.failures = 0;
  task.networkFailed = false;
  task.needsServer = !!task.uploadId;
  task.queuedAt = ++queueSeq;
  emit();
  pump();
}

function cancel(key: string): void {
  ensureOnlineListener();
  const task = findTask(key);
  if (task) {
    const uploadId = task.uploadId;
    const wasDone = task.status === 'done';
    task.cancelled = true;
    task.token += 1;
    const abort = task.abortCurrent;
    task.abortCurrent = null;
    abort?.();
    if (task.doneTimer !== null) {
      clearTimeout(task.doneTimer);
      task.doneTimer = null;
    }
    removeTask(task);
    if (uploadId) forgetUpload(uploadId);
    if (uploadId && !wasDone) deleteRemote(uploadId);
    pump();
    refreshIfIdle();
    return;
  }
  const account = currentAccount() ?? null;
  const item = pendingList.find((entry) => entry.key === key);
  if (item && item.account === account) {
    pendingList = pendingList.filter((entry) => entry.key !== key);
    forgetUpload(key);
    deleteRemote(key);
    emit();
  }
}

function choose(key: string, file: File): void {
  ensureOnlineListener();
  const item = pendingList.find((entry) => entry.key === key);
  if (!item || item.account !== (currentAccount() ?? null)) return;
  if (!sameFile(item, file)) {
    const message = `Это не тот файл: нужен «${item.name}» размером ${sizeText(item.size)}`;
    pendingList = pendingList.map((entry) => (entry.key === key ? { ...entry, message } : entry));
    emit();
    return;
  }
  pendingList = pendingList.filter((entry) => entry.key !== key);
  const task = makeTask(item.key, file, item.parent, item.folder, {
    loaded: item.loaded,
    uploadId: item.key,
    needsServer: true,
  });
  tasks.push(task);
  batch += 1;
  emit();
  pump();
}

export function addFiles(files: DropFile[], parent: string | null): void {
  if (files.length === 0) return;
  ensureOnlineListener();
  for (const { file, folder } of files) {
    localSeq += 1;
    tasks.push(makeTask(`local-${localSeq}`, file, parent, cleanFolder(folder)));
  }
  batch += 1;
  emit();
  pump();
}

/**
 * Выбранное или брошенное — на Диск: пустые папки и файлы. Большая папка читается секунды;
 * сменился за это время вошедший — остаток бросаем: чужие файлы на Диск нового не кладём.
 * `owner` — чей это выбор, если его начали раньше.
 */
export async function addContents(
  input: FileList | DataTransfer,
  parent: string | null,
  owner = currentAccount(),
): Promise<void> {
  const { files, folders } = await dropContents(input);
  if (!stillHere(owner)) return;
  await addFolders(folders, parent);
  if (!stillHere(owner)) return;
  addFiles(files, parent);
}

// ---------------------------------------------------------------- сверка после перезагрузки

function applyPending(next: PendingItem[]): void {
  pendingList = next;
  emit();
}

async function reconcile(account: string | null, version: number): Promise<void> {
  await dbChain;
  const records = await readStored();
  if (version !== reconcileVersion) return;
  if (!account) {
    applyPending([]);
    return;
  }
  const mine = records.filter((record) => record.account === account);
  if (mine.length === 0) {
    applyPending([]);
    return;
  }
  let list: DriveUploads;
  try {
    list = await must(api.GET('/api/v1/drive/uploads'));
  } catch (e) {
    if (e instanceof Fail && e.code === 'account_mismatch') recheckAccount();
    if (version === reconcileVersion) accountSynced = false;
    return;
  }
  if (version !== reconcileVersion) return;
  const mineById = new Map(mine.map((record) => [record.id, record]));
  // Загрузка, которая уже идёт в этой вкладке (например, начатая до ответа «кто вошёл»),
  // не должна второй раз появляться карточкой «Не закончено», а её запись — считаться лишней.
  const busy = new Set<string>();
  for (const task of tasks) {
    if (task.uploadId && task.keepRecord && task.status !== 'done') busy.add(task.uploadId);
  }
  const open = list.items.filter(
    (upload) => upload.state === 'uploading' && mineById.has(upload.id) && !busy.has(upload.id),
  );
  const keep = new Set(open.map((upload) => upload.id));
  for (const id of busy) keep.add(id);
  const stale = mine.filter((record) => !keep.has(record.id)).map((record) => record.id);
  if (stale.length > 0) {
    await dbWrite((store) => {
      for (const id of stale) store.delete(id);
    });
  }
  if (version !== reconcileVersion) return;
  const next: PendingItem[] = [];
  for (const upload of open) {
    const record = mineById.get(upload.id);
    if (!record) continue;
    next.push({
      key: upload.id,
      name: record.name,
      size: record.size,
      loaded: upload.offset,
      modified: record.modified,
      message: '',
      parent: record.parent,
      folder: record.folder,
      account: record.account,
    });
  }
  applyPending(next);
}

/**
 * Сменился вошедший: задачи прежнего человека убираем из очереди, оборвав запрос куска.
 * Место в IndexedDB сохраняем, а загрузку на сервере не удаляем — владелец продолжит её.
 */
function dropForeign(next: string | null): void {
  let changed = false;
  for (let i = tasks.length - 1; i >= 0; i--) {
    const task = tasks[i];
    if (!task || task.account === next) continue;
    // Задачу начали до ответа «кто вошёл»: она ещё ничья, её забирает первый известный аккаунт.
    if (task.account === null && next !== null) {
      task.account = next;
      if (task.uploadId && task.keepRecord && task.status !== 'done') saveTask(task);
      changed = true;
      continue;
    }
    if (task.uploadId && task.keepRecord && task.status !== 'done') saveTask(task);
    task.detached = true;
    task.token += 1;
    const abort = task.abortCurrent;
    task.abortCurrent = null;
    abort?.();
    if (task.doneTimer !== null) {
      clearTimeout(task.doneTimer);
      task.doneTimer = null;
    }
    tasks.splice(i, 1);
    changed = true;
  }
  const remaining = pendingList.filter((item) => item.account === next);
  if (remaining.length !== pendingList.length) {
    pendingList = remaining;
    changed = true;
  }
  if (changed) {
    emit();
    pump();
  }
}

/** Кто вошёл: `undefined` — ответа ещё не было, `null` — никто. */
function knownAccount(qc: QueryClient): string | null | undefined {
  if (qc.getQueryState(ME)?.data === undefined) return undefined;
  return currentAccount(qc) ?? null;
}

function syncAccount(account: string | null | undefined): void {
  if (account === undefined) return;
  if (accountSynced && account === accountState) return;
  accountState = account;
  accountSynced = true;
  dropForeign(account);
  reconcileVersion += 1;
  const version = reconcileVersion;
  void reconcile(account, version);
}

/** Очередь загрузок для плашки: снимок стабилен между изменениями. */
export function useUploads(): UploadsView {
  const qc = useQueryClient();
  const view = useSyncExternalStore(subscribe, getSnapshot);
  useEffect(() => {
    activeClient = qc;
    ensureOnlineListener();
    syncAccount(knownAccount(qc));
    const unsubscribe = qc.getQueryCache().subscribe((event) => {
      if (event.type !== 'updated') return;
      if (event.query.queryKey.length !== 1 || event.query.queryKey[0] !== ME[0]) return;
      // И при том же аккаунте: прошлая сверка могла не достучаться до GET /uploads.
      syncAccount(knownAccount(qc));
    });
    return unsubscribe;
  }, [qc]);
  return view;
}
