import 'fake-indexeddb/auto';
import { QueryClientProvider, type QueryClient } from '@tanstack/react-query';
import { act, renderHook } from '@testing-library/react';
import { IDBFactory } from 'fake-indexeddb';
import { setImmediate as nodeSetImmediate } from 'node:timers';
import { createElement, type ReactNode } from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { Me, components } from '@qubite/api-client';
import type { DriveItem, DriveUploadNew } from './api';
import type { PendingUpload, UploadEntry, UploadsView } from './uploads';
import {
  CHUNK_MAX,
  CHUNK_MIN,
  CHUNK_START,
  RETRY_DELAYS,
  chunkLength,
  chunkSizeAfter,
  retryAfterSeconds,
  retryDelay,
  sameFile,
} from './uploads';

type Schemas = components['schemas'];
type DriveList = Schemas['DriveList'];

const mocks = vi.hoisted(() => ({
  GET: vi.fn(),
  POST: vi.fn(),
  DELETE: vi.fn(),
}));

vi.mock('../../api', () => ({
  api: { GET: mocks.GET, POST: mocks.POST, DELETE: mocks.DELETE },
}));

// ---------------------------------------------------------------- поддельный сервер

type ServerState = 'uploading' | 'checking' | 'done' | 'failed';

interface Reply<T> {
  data?: T;
  error?: { error: string; message: string };
  response: {
    ok: boolean;
    status: number;
    headers?: { get(name: string): string | null };
  };
}

interface ApiFault {
  network?: boolean;
  status?: number;
  code?: string;
  message?: string;
  retryAfter?: string;
}

function ok<T>(data: T, status = 200): Reply<T> {
  return { data, response: { ok: true, status } };
}

function err(status: number, code: string, message: string): Reply<never> {
  return { error: { error: code, message }, response: { ok: false, status } };
}

function faultReply(fault: ApiFault): Reply<never> | Promise<never> {
  if (fault.network) return Promise.reject(new Error('нет сети'));
  const reply = err(fault.status ?? 500, fault.code ?? 'error', fault.message ?? 'Ошибка');
  if (fault.retryAfter !== undefined) {
    const value = fault.retryAfter;
    reply.response.headers = {
      get: (name) => (name.toLowerCase() === 'retry-after' ? value : null),
    };
  }
  return reply;
}

interface ServerUpload {
  id: string;
  name: string;
  size: number;
  offset: number;
  state: ServerState;
  message: string | null;
  parent_id: string | null;
  folder: string;
  modified_at: string | null;
  created_at: string;
  parts: Uint8Array[];
  pollsLeft: number;
}

interface UploadJson {
  id: string;
  parent_id: string | null;
  name: string;
  size: number;
  offset: number;
  state: ServerState;
  message: string | null;
  item: null;
  created_at: string;
}

function uploadJson(upload: ServerUpload): UploadJson {
  return {
    id: upload.id,
    parent_id: upload.parent_id,
    name: upload.name,
    size: upload.size,
    offset: upload.offset,
    state: upload.state,
    message: upload.message,
    item: null,
    created_at: upload.created_at,
  };
}

function concatBytes(parts: Uint8Array[]): Uint8Array<ArrayBuffer> {
  let total = 0;
  for (const part of parts) total += part.length;
  const out = new Uint8Array(total);
  let at = 0;
  for (const part of parts) {
    out.set(part, at);
    at += part.length;
  }
  return out;
}

function itemFixture(id: string, parentId: string | null, name: string, kind: string): DriveItem {
  return {
    id,
    parent_id: parentId,
    kind,
    name,
    size: 0,
    mime: kind === 'folder' ? '' : 'text/plain',
    starred: false,
    modified_at: '2026-12-20T09:00:00Z',
    created_at: '2026-12-20T09:00:00Z',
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
}

function blobBytes(blob: Blob): Promise<Uint8Array<ArrayBuffer>> {
  if (typeof blob.arrayBuffer === 'function') {
    return blob.arrayBuffer().then((buffer) => new Uint8Array(buffer));
  }
  return new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => resolve(new Uint8Array(reader.result as ArrayBuffer));
    reader.onerror = () => reject(reader.error ?? new Error('не прочитать'));
    reader.readAsArrayBuffer(blob);
  });
}

interface PendingChunk {
  xhr: FakeXhr;
  id: string;
  offset: number;
  bytes: Uint8Array;
}

class FakeXhr {
  static server: FakeDriveServer | null = null;
  static requests: FakeXhr[] = [];
  method = '';
  url = '';
  status = 0;
  responseText = '';
  headers: Record<string, string> = {};
  responseHeaders: Record<string, string> = {};
  body: Blob | null = null;
  aborted = false;
  upload: { onprogress: ((event: { loaded: number }) => void) | null } = { onprogress: null };
  onload: (() => void) | null = null;
  onerror: (() => void) | null = null;
  onabort: (() => void) | null = null;

  open(method: string, url: string): void {
    this.method = method;
    this.url = url;
  }

  setRequestHeader(name: string, value: string): void {
    this.headers[name.toLowerCase()] = value;
  }

  send(body?: Blob | null): void {
    this.body = body ?? null;
    FakeXhr.requests.push(this);
    void FakeXhr.server?.handleXhr(this);
  }

  abort(): void {
    if (this.aborted) return;
    this.aborted = true;
    this.onabort?.();
  }

  getResponseHeader(name: string): string | null {
    return this.responseHeaders[name.toLowerCase()] ?? null;
  }

  respond(status: number, json: unknown, headers: Record<string, string> = {}): void {
    if (this.aborted) return;
    this.status = status;
    this.responseText = json === undefined ? '' : JSON.stringify(json);
    this.responseHeaders = {};
    for (const [name, value] of Object.entries(headers)) {
      this.responseHeaders[name.toLowerCase()] = value;
    }
    this.onload?.();
  }

  networkError(): void {
    if (this.aborted) return;
    this.status = 0;
    this.onerror?.();
  }
}

const realXhr = globalThis.XMLHttpRequest;

class FakeDriveServer {
  uploads = new Map<string, ServerUpload>();
  items: DriveItem[] = [];
  posts: DriveUploadNew[] = [];
  deletes: string[] = [];
  putLog: { id: string; offset: number; bytes: Uint8Array }[] = [];
  getUploadsCalls = 0;
  getUploadLog: string[] = [];
  folderPosts: { name: string; parent_id: string | null }[] = [];
  folderGets: { parent: string | null; skip: number }[] = [];
  postFaults: (ApiFault | null)[] = [];
  getUploadsFaults: (ApiFault | null)[] = [];
  getUploadFaults: (ApiFault | null)[] = [];
  chunkFaults: (ApiFault | null)[] = [];
  folderFaults: (ApiFault | null)[] = [];
  listFaults: (ApiFault | null)[] = [];
  holdChunks = false;
  holdNextChunk = false;
  pendingChunks: PendingChunk[] = [];
  checkingPolls = 0;
  checkingFailMessage: string | null = null;
  stored = new Map<string, Uint8Array>();
  pageSize = 500;
  seq = 0;
  folderSeq = 0;
  folderItemSeq = 0;
  onStart: ((upload: ServerUpload) => void) | null = null;
  onFolder: (() => void) | null = null;
  chunkFaultFor: ((upload: ServerUpload | undefined, offset: number) => ApiFault | null) | null =
    null;

  seedUpload(init: {
    id: string;
    name: string;
    size: number;
    offset?: number;
    parts?: Uint8Array[];
    state?: ServerState;
    message?: string | null;
    parent_id?: string | null;
    folder?: string;
  }): ServerUpload {
    const upload: ServerUpload = {
      id: init.id,
      name: init.name,
      size: init.size,
      offset: init.offset ?? 0,
      state: init.state ?? 'uploading',
      message: init.message ?? null,
      parent_id: init.parent_id ?? null,
      folder: init.folder ?? '',
      modified_at: null,
      created_at: new Date(1_700_000_000_000 + this.uploads.size * 1_000).toISOString(),
      parts: init.parts ?? [],
      pollsLeft: 0,
    };
    this.uploads.set(upload.id, upload);
    return upload;
  }

  seedFolder(id: string, parentId: string | null, name: string): DriveItem {
    const item = itemFixture(id, parentId, name, 'folder');
    this.items.push(item);
    return item;
  }

  seedFileItem(id: string, parentId: string | null, name: string): DriveItem {
    const item = itemFixture(id, parentId, name, 'file');
    this.items.push(item);
    return item;
  }

  holdPosts = false;
  holdNextPost = false;
  pendingPosts: { release: () => void }[] = [];

  postUploads(body: DriveUploadNew): Reply<UploadJson> | Promise<Reply<UploadJson>> {
    this.posts.push(body);
    if (this.holdPosts || this.holdNextPost) {
      this.holdNextPost = false;
      return new Promise((resolve) => {
        this.pendingPosts.push({ release: () => resolve(this.createUpload(body)) });
      });
    }
    return this.createUpload(body);
  }

  createUpload(body: DriveUploadNew): Reply<UploadJson> | Promise<Reply<UploadJson>> {
    const fault = this.postFaults.shift();
    if (fault) return faultReply(fault);
    if (body.id) {
      const existing = this.uploads.get(body.id);
      if (existing) return ok(uploadJson(existing));
    }
    const upload: ServerUpload = {
      id: body.id ?? `upload-${++this.seq}`,
      name: body.name,
      size: body.size,
      offset: 0,
      state: 'uploading',
      message: null,
      parent_id: body.parent_id ?? null,
      folder: body.folder ?? '',
      modified_at: body.modified_at ?? null,
      created_at: new Date(1_700_000_000_000 + this.seq * 1_000).toISOString(),
      parts: [],
      pollsLeft: 0,
    };
    this.uploads.set(upload.id, upload);
    this.onStart?.(upload);
    if (upload.size === 0) this.finish(upload);
    return ok(uploadJson(upload));
  }

  releasePost(index = 0): void {
    const [pending] = this.pendingPosts.splice(index, 1);
    pending?.release();
  }

  getUploads(): Reply<{ items: UploadJson[] }> | Promise<never> {
    this.getUploadsCalls += 1;
    const fault = this.getUploadsFaults.shift();
    if (fault) return faultReply(fault);
    const open = [...this.uploads.values()].filter((upload) => upload.state === 'uploading');
    return ok({ items: open.map(uploadJson) });
  }

  getUpload(id: string): Reply<UploadJson> | Promise<never> {
    this.getUploadLog.push(id);
    const fault = this.getUploadFaults.shift();
    if (fault) return faultReply(fault);
    const upload = this.uploads.get(id);
    if (!upload) return err(404, 'not_found', 'Нет такой загрузки');
    if (upload.state === 'checking' && upload.pollsLeft > 0) {
      upload.pollsLeft -= 1;
      if (upload.pollsLeft <= 0) {
        if (this.checkingFailMessage) {
          upload.state = 'failed';
          upload.message = this.checkingFailMessage;
        } else {
          upload.state = 'done';
          this.stored.set(upload.id, concatBytes(upload.parts));
        }
      }
    }
    return ok(uploadJson(upload));
  }

  deleteUpload(id: string): Reply<undefined> {
    this.deletes.push(id);
    if (!this.uploads.has(id)) return err(404, 'not_found', 'Нет такой загрузки');
    this.uploads.delete(id);
    this.stored.delete(id);
    return ok(undefined, 204);
  }

  postFolder(body: { name: string; parent_id?: string | null }): Reply<DriveItem> | Promise<never> {
    const parentId = body.parent_id ?? null;
    this.folderPosts.push({ name: body.name, parent_id: parentId });
    this.onFolder?.();
    const fault = this.folderFaults.shift();
    if (fault) return faultReply(fault);
    const clash = this.items.some(
      (item) =>
        !item.trashed_at && (item.parent_id ?? null) === parentId && item.name === body.name,
    );
    if (clash) return err(409, 'exists', 'Такое имя здесь уже есть');
    const id = `folder-${++this.folderSeq}`;
    const item = itemFixture(id, parentId, body.name, 'folder');
    this.items.push(item);
    return ok(item);
  }

  getItems(query: Record<string, unknown>): Reply<DriveList> | Promise<never> {
    const parent = typeof query.parent === 'string' ? query.parent : null;
    const skip = typeof query.skip === 'number' ? query.skip : 0;
    this.folderGets.push({ parent, skip });
    const fault = this.listFaults.shift();
    if (fault) return faultReply(fault);
    const children = this.items.filter(
      (item) => !item.trashed_at && (item.parent_id ?? null) === parent,
    );
    const page = children.slice(skip, skip + this.pageSize);
    const next = skip + page.length < children.length ? skip + page.length : null;
    return ok({ items: page, path: [], next });
  }

  finish(upload: ServerUpload): void {
    if (this.checkingPolls > 0) {
      upload.state = 'checking';
      upload.pollsLeft = this.checkingPolls;
      return;
    }
    upload.state = 'done';
    this.stored.set(upload.id, concatBytes(upload.parts));
  }

  async handleXhr(xhr: FakeXhr): Promise<void> {
    const url = new URL(xhr.url, 'http://test.local');
    const segments = url.pathname.split('/');
    const id = decodeURIComponent(segments[segments.length - 1] ?? '');
    const offset = Number(url.searchParams.get('offset') ?? '0');
    let bytes: Uint8Array = new Uint8Array(0);
    if (xhr.body) {
      try {
        bytes = await blobBytes(xhr.body);
      } catch {
        xhr.networkError();
        return;
      }
    }
    if (xhr.aborted) return;
    const pending: PendingChunk = { xhr, id, offset, bytes };
    if (this.holdChunks || this.holdNextChunk) {
      this.holdNextChunk = false;
      this.pendingChunks.push(pending);
      return;
    }
    this.processChunk(pending);
  }

  processChunk(pending: PendingChunk): void {
    const { xhr, id, offset, bytes } = pending;
    if (xhr.aborted) return;
    this.putLog.push({ id, offset, bytes });
    const fault = this.chunkFaultFor?.(this.uploads.get(id), offset) ?? this.chunkFaults.shift();
    if (fault) {
      this.respondFault(xhr, fault);
      return;
    }
    const upload = this.uploads.get(id);
    if (!upload) {
      xhr.respond(404, { error: 'not_found', message: 'Нет такой загрузки' });
      return;
    }
    if (upload.state !== 'uploading') {
      xhr.respond(200, uploadJson(upload));
      return;
    }
    if (offset !== upload.offset) {
      xhr.respond(409, {
        error: 'gap',
        message: 'Кусок не с того места — продолжите с offset',
      });
      return;
    }
    if (offset + bytes.length > upload.size) {
      xhr.respond(400, { error: 'invalid', message: 'Байтов больше, чем обещали' });
      return;
    }
    upload.parts.push(bytes);
    upload.offset += bytes.length;
    if (upload.offset === upload.size) this.finish(upload);
    xhr.respond(200, uploadJson(upload));
  }

  respondFault(xhr: FakeXhr, fault: ApiFault): void {
    if (fault.network) {
      xhr.networkError();
      return;
    }
    const headers: Record<string, string> = {};
    if (fault.retryAfter !== undefined) headers['Retry-After'] = fault.retryAfter;
    xhr.respond(
      fault.status ?? 500,
      { error: fault.code ?? 'error', message: fault.message ?? 'Ошибка' },
      headers,
    );
  }

  releaseOne(index = 0): void {
    const [pending] = this.pendingChunks.splice(index, 1);
    if (pending) this.processChunk(pending);
  }

  releaseAll(): void {
    for (;;) {
      const pending = this.pendingChunks.shift();
      if (!pending) return;
      this.processChunk(pending);
    }
  }
}

function record(value: unknown): Record<string, unknown> {
  return typeof value === 'object' && value !== null ? (value as Record<string, unknown>) : {};
}

function paramId(opts: unknown): string {
  const params = record(record(opts).params);
  const path = record(params.path);
  return typeof path.id === 'string' ? path.id : '';
}

function queryOf(opts: unknown): Record<string, unknown> {
  return record(record(record(opts).params).query);
}

function bodyOf<T>(opts: unknown): T {
  return record(opts).body as T;
}

function installMocks(server: FakeDriveServer): void {
  mocks.GET.mockImplementation((path: string, opts?: unknown) => {
    if (path === '/api/v1/drive/uploads') return server.getUploads();
    if (path === '/api/v1/drive/uploads/{id}') return server.getUpload(paramId(opts));
    if (path === '/api/v1/drive/items') return server.getItems(queryOf(opts));
    return Promise.reject(new Error(`GET ${path}`));
  });
  mocks.POST.mockImplementation((path: string, opts?: unknown) => {
    if (path === '/api/v1/drive/uploads') return server.postUploads(bodyOf<DriveUploadNew>(opts));
    if (path === '/api/v1/drive/folders') {
      return server.postFolder(bodyOf<{ name: string; parent_id?: string | null }>(opts));
    }
    return Promise.reject(new Error(`POST ${path}`));
  });
  mocks.DELETE.mockImplementation((path: string, opts?: unknown) => {
    if (path === '/api/v1/drive/uploads/{id}') return server.deleteUpload(paramId(opts));
    return Promise.reject(new Error(`DELETE ${path}`));
  });
}

// ---------------------------------------------------------------- обвязка тестов

function me(id: string): Me {
  return {
    id,
    display_name: id,
    email: `${id}@test.local`,
    is_owner: false,
    session_expires_at: '2030-01-01T00:00:00Z',
    session_id: `session-${id}`,
  };
}

function bytesOf(size: number, seed = 0): Uint8Array<ArrayBuffer> {
  const out = new Uint8Array(size);
  for (let i = 0; i < size; i++) out[i] = (i * 31 + seed + (i >>> 8)) & 0xff;
  return out;
}

function makeFile(name: string, bytes: Uint8Array<ArrayBuffer>, lastModified = 1_000): File {
  return new File([bytes], name, { lastModified });
}

function sameBytes(actual: Uint8Array | undefined, expected: Uint8Array): boolean {
  if (!actual || actual.length !== expected.length) return false;
  for (let i = 0; i < expected.length; i++) {
    if (actual[i] !== expected[i]) return false;
  }
  return true;
}

function sliceBytes(bytes: Uint8Array, start: number, end = bytes.length): Uint8Array {
  return bytes.slice(start, end);
}

async function flush(rounds = 25): Promise<void> {
  for (let i = 0; i < rounds; i++) {
    await Promise.resolve();
    await new Promise<void>((resolve) => {
      nodeSetImmediate(() => resolve());
    });
  }
}

async function run(fn: () => void | Promise<void>): Promise<void> {
  await act(async () => {
    await fn();
    await flush();
  });
}

async function tick(ms: number): Promise<void> {
  await act(async () => {
    await vi.advanceTimersByTimeAsync(ms);
    await flush();
  });
}

interface Env {
  uploads: typeof import('./uploads');
  server: FakeDriveServer;
  queryClient: QueryClient;
  ME: readonly ['me'];
  view(): UploadsView;
  unmount(): void;
}

async function boot(server: FakeDriveServer, account?: string | null): Promise<Env> {
  vi.resetModules();
  mocks.GET.mockReset();
  mocks.POST.mockReset();
  mocks.DELETE.mockReset();
  installMocks(server);
  FakeXhr.server = server;
  FakeXhr.requests = [];
  globalThis.XMLHttpRequest = FakeXhr as unknown as typeof XMLHttpRequest;
  const accountModule = await import('../../account');
  if (account) accountModule.queryClient.setQueryData(accountModule.ME, me(account));
  const uploads = await import('./uploads');
  const rendered = renderHook(() => uploads.useUploads(), {
    wrapper: ({ children }: { children: ReactNode }) =>
      createElement(QueryClientProvider, { client: accountModule.queryClient }, children),
  });
  await act(async () => {
    await flush();
  });
  return {
    uploads,
    server,
    queryClient: accountModule.queryClient,
    ME: accountModule.ME,
    view: () => rendered.result.current,
    unmount: rendered.unmount,
  };
}

async function open(account?: string | null): Promise<Env> {
  return boot(new FakeDriveServer(), account);
}

function entryOf(env: Env, name: string): UploadEntry {
  const entry = env.view().items.find((item) => item.name === name);
  if (!entry) throw new Error(`Нет строки загрузки «${name}»`);
  return entry;
}

function pendingOf(env: Env, name: string): PendingUpload {
  const entry = env.view().pending.find((item) => item.name === name);
  if (!entry) throw new Error(`Нет ожидающей загрузки «${name}»`);
  return entry;
}

function uploadIdOf(env: Env, name: string): string {
  for (const pending of env.view().pending) {
    if (pending.name === name) return pending.key;
  }
  for (const upload of env.server.uploads.values()) {
    if (upload.name === name) return upload.id;
  }
  throw new Error(`Нет загрузки на сервере «${name}»`);
}

const DB_NAME = 'qubite-drive-uploads';
const STORE = 'uploads';

function openDb(): Promise<IDBDatabase> {
  return new Promise((resolve, reject) => {
    const request = indexedDB.open(DB_NAME, 1);
    request.onupgradeneeded = () => {
      if (!request.result.objectStoreNames.contains(STORE)) {
        request.result.createObjectStore(STORE, { keyPath: 'id' });
      }
    };
    request.onsuccess = () => resolve(request.result);
    request.onerror = () => reject(request.error);
  });
}

async function dbRecords(): Promise<Record<string, unknown>[]> {
  const db = await openDb();
  try {
    return await new Promise<Record<string, unknown>[]>((resolve, reject) => {
      const tx = db.transaction(STORE, 'readonly');
      const request = tx.objectStore(STORE).getAll();
      request.onsuccess = () => resolve(request.result as Record<string, unknown>[]);
      request.onerror = () => reject(request.error);
    });
  } finally {
    db.close();
  }
}

async function putRecord(row: Record<string, unknown>): Promise<void> {
  const db = await openDb();
  try {
    await new Promise<void>((resolve, reject) => {
      const tx = db.transaction(STORE, 'readwrite');
      tx.objectStore(STORE).put(row);
      tx.oncomplete = () => resolve();
      tx.onerror = () => reject(tx.error);
    });
  } finally {
    db.close();
  }
}

const IDB_KEYS = ['account', 'folder', 'id', 'modified', 'name', 'offset', 'parent', 'size'];

beforeEach(() => {
  Object.defineProperty(globalThis, 'indexedDB', {
    value: new IDBFactory(),
    configurable: true,
    writable: true,
  });
  vi.useFakeTimers({
    toFake: ['setTimeout', 'clearTimeout', 'setInterval', 'clearInterval', 'Date'],
  });
});

afterEach(async () => {
  await act(async () => {
    await flush(5);
  });
  vi.useRealTimers();
  globalThis.XMLHttpRequest = realXhr;
  FakeXhr.server = null;
  FakeXhr.requests = [];
});

// ---------------------------------------------------------------- чистые расчёты

describe('размер куска и паузы', () => {
  it('старт 1 МиБ, быстрый кусок удваивает до 8 МиБ, долгий уменьшает до 256 КиБ', () => {
    expect(CHUNK_START).toBe(1_048_576);
    expect(CHUNK_MAX).toBe(8_388_608);
    expect(CHUNK_MIN).toBe(262_144);
    expect(chunkSizeAfter(CHUNK_START, 1_000)).toBe(2 * CHUNK_START);
    expect(chunkSizeAfter(2 * CHUNK_START, 3_999)).toBe(4 * CHUNK_START);
    expect(chunkSizeAfter(4 * CHUNK_START, 0)).toBe(CHUNK_MAX);
    expect(chunkSizeAfter(CHUNK_MAX, 0)).toBe(CHUNK_MAX);
    expect(chunkSizeAfter(CHUNK_MAX, 4_000)).toBe(CHUNK_MAX);
    expect(chunkSizeAfter(CHUNK_MAX, 12_000)).toBe(CHUNK_MAX);
    expect(chunkSizeAfter(CHUNK_MAX, 12_001)).toBe(4 * CHUNK_START);
    expect(chunkSizeAfter(CHUNK_START, 12_001)).toBe(512 * 1024);
    expect(chunkSizeAfter(512 * 1024, 12_001)).toBe(CHUNK_MIN);
    expect(chunkSizeAfter(CHUNK_MIN, 20_000)).toBe(CHUNK_MIN);
    // Последний кусок — не больше остатка.
    expect(chunkLength(10, 0, CHUNK_START)).toBe(10);
    expect(chunkLength(5 * 1024 * 1024, 4 * 1024 * 1024, 2 * 1024 * 1024)).toBe(1024 * 1024);
    expect(chunkLength(2 * 1024 * 1024 + 10, 2 * 1024 * 1024, 2 * 1024 * 1024)).toBe(10);
    expect(chunkLength(100, 100, CHUNK_START)).toBe(0);
  });

  it('паузы повторов 1, 2, 5, 10, 30 с, потом null', () => {
    expect([...RETRY_DELAYS]).toEqual([1_000, 2_000, 5_000, 10_000, 30_000]);
    expect([0, 1, 2, 3, 4].map((n) => retryDelay(n))).toEqual([
      1_000, 2_000, 5_000, 10_000, 30_000,
    ]);
    expect(retryDelay(5)).toBeNull();
    expect(retryDelay(6)).toBeNull();
  });

  it('Retry-After: целые секунды, а ноль, без заголовка или с мусором — 1 с', () => {
    expect(retryAfterSeconds('3')).toBe(3);
    expect(retryAfterSeconds(' 15 ')).toBe(15);
    expect(retryAfterSeconds('0')).toBe(1);
    expect(retryAfterSeconds(null)).toBe(1);
    expect(retryAfterSeconds(undefined)).toBe(1);
    expect(retryAfterSeconds('')).toBe(1);
    expect(retryAfterSeconds('-2')).toBe(1);
    expect(retryAfterSeconds('1.5')).toBe(1);
    expect(retryAfterSeconds('Wed, 21 Oct 2026 07:28:00 GMT')).toBe(1);
  });

  it('сверка файла по имени, размеру и дате — точно', () => {
    const pending = { name: 'видео.mp4', size: 4, modified: 500 };
    expect(sameFile(pending, { name: 'видео.mp4', size: 4, lastModified: 500 })).toBe(true);
    expect(sameFile(pending, { name: 'другое.mp4', size: 4, lastModified: 500 })).toBe(false);
    expect(sameFile(pending, { name: 'видео.mp4', size: 5, lastModified: 500 })).toBe(false);
    expect(sameFile(pending, { name: 'видео.mp4', size: 4, lastModified: 501 })).toBe(false);
  });
});

// ---------------------------------------------------------------- очередь

describe('очередь загрузок', () => {
  it('три файла: одновременно не больше двух, третий ждёт и стартует после первого готового', async () => {
    const env = await open('acc-1');
    env.server.holdChunks = true;
    const names = ['первый.bin', 'второй.bin', 'третий.bin'];
    await run(() => {
      env.uploads.addFiles(
        names.map((name) => ({ file: makeFile(name, bytesOf(100)), folder: '' })),
        null,
      );
    });
    expect(env.view().batch).toBe(1);
    expect(entryOf(env, 'первый.bin').status).toBe('uploading');
    expect(entryOf(env, 'второй.bin').status).toBe('uploading');
    expect(entryOf(env, 'третий.bin').status).toBe('waiting');
    expect(env.server.posts.map((post) => post.name)).toEqual(['первый.bin', 'второй.bin']);
    expect(env.server.pendingChunks).toHaveLength(2);

    const firstId = [...env.server.uploads.values()].find((one) => one.name === 'первый.bin')?.id;
    const firstAt = env.server.pendingChunks.findIndex((chunk) => chunk.id === firstId);
    await run(() => env.server.releaseOne(firstAt));
    expect(env.server.posts.map((post) => post.name)).toEqual([
      'первый.bin',
      'второй.bin',
      'третий.bin',
    ]);
    expect(entryOf(env, 'первый.bin').status).toBe('done');
    expect(entryOf(env, 'третий.bin').status).toBe('uploading');

    env.server.holdChunks = false;
    await run(() => env.server.releaseAll());
    for (const name of names) {
      const entry = entryOf(env, name);
      expect(entry.status).toBe('done');
      expect(entry.loaded).toBe(100);
      expect(entry.speed).toBe(0);
      expect(entry.message).toBe('');
    }
    expect(env.server.posts).toHaveLength(3);
    expect(env.server.pendingChunks).toHaveLength(0);
  });

  it('сетевые сбои: повторы через 1, 2, 5, 10, 30 с, после последнего — ошибка', async () => {
    const env = await open('acc-1');
    env.server.chunkFaults = [
      { network: true },
      { network: true },
      { network: true },
      { network: true },
      { network: true },
      { network: true },
    ];
    await run(() =>
      env.uploads.addFiles([{ file: makeFile('файл.bin', bytesOf(10)), folder: '' }], null),
    );
    expect(env.server.putLog).toHaveLength(1);
    expect(entryOf(env, 'файл.bin').status).toBe('uploading');

    const delays = [1_000, 2_000, 5_000, 10_000, 30_000];
    for (let i = 0; i < delays.length; i++) {
      const delay = delays[i] ?? 0;
      await tick(delay - 1);
      expect(env.server.putLog).toHaveLength(i + 1);
      await tick(1);
      expect(env.server.putLog).toHaveLength(i + 2);
    }
    const failed = entryOf(env, 'файл.bin');
    expect(failed.status).toBe('failed');
    expect(failed.message).toBe('Нет связи. Проверьте интернет');
    expect(failed.speed).toBe(0);
    // Автоматически больше не повторяем.
    await tick(60_000);
    expect(env.server.putLog).toHaveLength(6);
    // Убираем строку, чтобы её слушатель online не мешал следующим тестам.
    await run(() => env.view().cancel(failed.key));
  });

  it('online будит ожидание сразу, а упавшее из-за сети само встаёт в очередь', async () => {
    const env = await open('acc-1');
    env.server.chunkFaults = [{ network: true }];
    await run(() =>
      env.uploads.addFiles([{ file: makeFile('будильник.bin', bytesOf(10)), folder: '' }], null),
    );
    expect(env.server.putLog).toHaveLength(1);
    await run(() => {
      window.dispatchEvent(new Event('online'));
      return flush();
    });
    expect(env.server.putLog).toHaveLength(2);
    expect(entryOf(env, 'будильник.bin').status).toBe('done');

    // Шесть сбоев подряд — упало «Нет связи»; вернулась сеть — повторяем сами.
    env.server.chunkFaults = [
      { network: true },
      { network: true },
      { network: true },
      { network: true },
      { network: true },
      { network: true },
    ];
    await run(() =>
      env.uploads.addFiles([{ file: makeFile('сеть.bin', bytesOf(10)), folder: '' }], null),
    );
    expect(entryOf(env, 'сеть.bin').status).toBe('uploading');
    for (const delay of [1_000, 2_000, 5_000, 10_000, 30_000]) await tick(delay);
    expect(entryOf(env, 'сеть.bin').status).toBe('failed');
    expect(entryOf(env, 'сеть.bin').message).toBe('Нет связи. Проверьте интернет');
    await run(() => {
      window.dispatchEvent(new Event('online'));
      return flush();
    });
    expect(entryOf(env, 'сеть.bin').status).toBe('done');
  });

  it('успешный ответ сбрасывает счётчик неудач, и обрыв посередине продолжается с того же места', async () => {
    const env = await open('acc-1');
    const data = bytesOf(2_621_440, 3); // 2,5 МиБ — два куска
    env.server.chunkFaults = [{ network: true }, null, { network: true }];
    await run(() =>
      env.uploads.addFiles([{ file: makeFile('большой.bin', data), folder: '' }], null),
    );
    expect(env.server.putLog).toHaveLength(1);
    expect(env.server.putLog[0]?.offset).toBe(0);
    await tick(1_000);
    // Первый кусок (1 МиБ) принят, сразу ушёл второй (остаток 1,5 МиБ) и упал.
    expect(env.server.putLog).toHaveLength(3);
    expect(env.server.putLog[2]?.offset).toBe(1_048_576);
    expect(sameBytes(env.server.putLog[2]?.bytes, sliceBytes(data, 1_048_576))).toBe(true);
    // Счётчик сбросился: следующая пауза снова 1 с, а не 2 с.
    await tick(999);
    expect(env.server.putLog).toHaveLength(3);
    await tick(1);
    expect(env.server.putLog).toHaveLength(4);
    expect(env.server.putLog[3]?.offset).toBe(1_048_576);
    expect(sameBytes(env.server.putLog[3]?.bytes, sliceBytes(data, 1_048_576))).toBe(true);
    expect(entryOf(env, 'большой.bin').status).toBe('done');
    const upload = env.server.uploads.get(uploadIdOf(env, 'большой.bin'));
    expect(sameBytes(env.server.stored.get(upload?.id ?? ''), data)).toBe(true);
  });

  it('409 gap: спрашивает GET и продолжает с offset сервера, байты с того же места', async () => {
    const env = await open('acc-1');
    const data = bytesOf(4_096, 7);
    env.server.holdChunks = true;
    await run(() =>
      env.uploads.addFiles([{ file: makeFile('дырка.bin', data), folder: '' }], null),
    );
    const pending = env.server.pendingChunks[0];
    expect(pending?.offset).toBe(0);
    // Пока кусок с offset=0 шёл, на сервере уже лежали первые 1000 байт.
    const upload = env.server.uploads.get(pending?.id ?? '');
    if (!upload) throw new Error('Загрузка не создана');
    upload.offset = 1_000;
    upload.parts = [sliceBytes(data, 0, 1_000)];
    env.server.holdChunks = false;
    await run(() => env.server.releaseAll());
    // Первый PUT был с offset=0 и получил 409 gap, потом GET и PUT с offset=1000.
    expect(env.server.putLog[0]?.offset).toBe(0);
    expect(env.server.getUploadLog).toHaveLength(1);
    expect(env.server.putLog).toHaveLength(2);
    expect(env.server.putLog[1]?.offset).toBe(1_000);
    expect(sameBytes(env.server.putLog[1]?.bytes, sliceBytes(data, 1_000))).toBe(true);
    expect(entryOf(env, 'дырка.bin').status).toBe('done');
    expect(sameBytes(env.server.stored.get(uploadIdOf(env, 'дырка.bin')), data)).toBe(true);
  });
});

// ---------------------------------------------------------------- checking и ошибки

describe('проверка и ошибки сервера', () => {
  it('checking: опрос раз в секунду до done, пауза не мешает, speed = 0', async () => {
    const env = await open('acc-1');
    env.server.checkingPolls = 2;
    const data = bytesOf(100);
    await run(() => env.uploads.addFiles([{ file: makeFile('фото.jpg', data), folder: '' }], null));
    const checking = entryOf(env, 'фото.jpg');
    expect(checking.status).toBe('checking');
    expect(checking.loaded).toBe(100);
    expect(checking.speed).toBe(0);
    expect(env.server.getUploadLog).toHaveLength(0);

    await tick(999);
    expect(env.server.getUploadLog).toHaveLength(0);
    await tick(1);
    expect(env.server.getUploadLog).toHaveLength(1);
    expect(entryOf(env, 'фото.jpg').status).toBe('checking');

    // Пауза во время проверки ничего не делает.
    await run(() => env.view().pause(entryOf(env, 'фото.jpg').key));
    expect(entryOf(env, 'фото.jpg').status).toBe('checking');

    await tick(999);
    expect(env.server.getUploadLog).toHaveLength(1);
    await tick(1);
    expect(env.server.getUploadLog).toHaveLength(2);
    const done = entryOf(env, 'фото.jpg');
    expect(done.status).toBe('done');
    expect(done.loaded).toBe(100);
    expect(done.speed).toBe(0);
  });

  it('checking: failed с текстом сервера и 404 — «Загрузка не найдена. Начните заново»', async () => {
    const env = await open('acc-1');
    env.server.checkingPolls = 1;
    env.server.checkingFailMessage = 'Хеш не сошёлся с обещанным. Начните загрузку заново';
    await run(() =>
      env.uploads.addFiles([{ file: makeFile('битый.bin', bytesOf(50)), folder: '' }], null),
    );
    expect(entryOf(env, 'битый.bin').status).toBe('checking');
    await tick(1_000);
    expect(entryOf(env, 'битый.bin').status).toBe('failed');
    expect(entryOf(env, 'битый.bin').message).toBe(
      'Хеш не сошёлся с обещанным. Начните загрузку заново',
    );
    // Сервер отверг загрузку — запись о ней в IndexedDB больше не нужна.
    expect(await dbRecords()).toHaveLength(0);

    // 404 при проверке: загрузку убрали с сервера.
    env.server.checkingPolls = 5;
    env.server.checkingFailMessage = null;
    await run(() =>
      env.uploads.addFiles([{ file: makeFile('пропал.bin', bytesOf(60)), folder: '' }], null),
    );
    const upload = [...env.server.uploads.values()].find((one) => one.name === 'пропал.bin');
    expect(upload?.state).toBe('checking');
    if (upload) env.server.uploads.delete(upload.id);
    await tick(1_000);
    expect(entryOf(env, 'пропал.bin').status).toBe('failed');
    expect(entryOf(env, 'пропал.bin').message).toBe('Загрузка не найдена. Начните заново');
    expect(await dbRecords()).toHaveLength(0);
  });

  it('429 с Retry-After ждёт указанные секунды и повторяет тот же кусок', async () => {
    const env = await open('acc-1');
    env.server.chunkFaults = [{ status: 429, code: 'busy', message: 'Занято', retryAfter: '2' }];
    const data = bytesOf(30);
    await run(() =>
      env.uploads.addFiles([{ file: makeFile('занято.bin', data), folder: '' }], null),
    );
    expect(env.server.putLog).toHaveLength(1);
    expect(entryOf(env, 'занято.bin').status).toBe('uploading');
    await tick(1_999);
    expect(env.server.putLog).toHaveLength(1);
    await tick(1);
    expect(env.server.putLog).toHaveLength(2);
    expect(env.server.putLog[1]?.offset).toBe(0);
    expect(sameBytes(env.server.putLog[1]?.bytes, data)).toBe(true);
    expect(entryOf(env, 'занято.bin').status).toBe('done');
  });

  it('429 без заголовка ждёт 1 с и не тратит попытки сколько бы раз ни было', async () => {
    const env = await open('acc-1');
    env.server.chunkFaults = Array.from({ length: 6 }, () => ({
      status: 429,
      code: 'busy',
      message: 'Занято',
    }));
    await run(() =>
      env.uploads.addFiles([{ file: makeFile('очередь.bin', bytesOf(20)), folder: '' }], null),
    );
    for (let i = 0; i < 6; i++) {
      expect(env.server.putLog).toHaveLength(i + 1);
      expect(entryOf(env, 'очередь.bin').status).toBe('uploading');
      await tick(999);
      expect(env.server.putLog).toHaveLength(i + 1);
      await tick(1);
    }
    expect(env.server.putLog).toHaveLength(7);
    expect(entryOf(env, 'очередь.bin').status).toBe('done');
    expect(entryOf(env, 'очередь.bin').message).toBe('');
  });

  it('429 на POST и GET тоже ждёт Retry-After, а ноль — как одна секунда', async () => {
    const env = await open('acc-1');
    env.server.postFaults = [{ status: 429, code: 'busy', message: 'Занято', retryAfter: '3' }];
    await run(() =>
      env.uploads.addFiles([{ file: makeFile('пост.bin', bytesOf(10)), folder: '' }], null),
    );
    expect(env.server.posts).toHaveLength(1);
    expect(entryOf(env, 'пост.bin').status).toBe('uploading');
    await tick(2_999);
    expect(env.server.posts).toHaveLength(1);
    await tick(1);
    expect(env.server.posts).toHaveLength(2);
    expect(entryOf(env, 'пост.bin').status).toBe('done');

    // Ноль в заголовке не должен крутить повторы без паузы.
    env.server.postFaults = [{ status: 429, code: 'busy', message: 'Занято', retryAfter: '0' }];
    await run(() =>
      env.uploads.addFiles([{ file: makeFile('ноль.bin', bytesOf(10)), folder: '' }], null),
    );
    expect(env.server.posts).toHaveLength(3);
    await tick(999);
    expect(env.server.posts).toHaveLength(3);
    await tick(1);
    expect(env.server.posts).toHaveLength(4);
    expect(entryOf(env, 'ноль.bin').status).toBe('done');

    // GET /uploads/{id} при проверке: 429 с Retry-After: 2.
    env.server.checkingPolls = 1;
    env.server.getUploadFaults = [
      { status: 429, code: 'busy', message: 'Занято', retryAfter: '2' },
    ];
    await run(() =>
      env.uploads.addFiles([{ file: makeFile('опрос.bin', bytesOf(20)), folder: '' }], null),
    );
    expect(entryOf(env, 'опрос.bin').status).toBe('checking');
    await tick(1_000);
    expect(env.server.getUploadLog).toHaveLength(1);
    expect(entryOf(env, 'опрос.bin').status).toBe('checking');
    await tick(1_999);
    expect(env.server.getUploadLog).toHaveLength(1);
    await tick(1);
    expect(env.server.getUploadLog).toHaveLength(2);
    expect(entryOf(env, 'опрос.bin').status).toBe('done');
  });

  it('пауза прерывает ожидание 429, продолжение идёт с offset сервера', async () => {
    const env = await open('acc-1');
    env.server.chunkFaults = [{ status: 429, code: 'busy', message: 'Занято', retryAfter: '10' }];
    const data = bytesOf(40);
    await run(() => env.uploads.addFiles([{ file: makeFile('жду.bin', data), folder: '' }], null));
    expect(env.server.putLog).toHaveLength(1);
    await tick(100);
    await run(() => env.view().pause(entryOf(env, 'жду.bin').key));
    expect(entryOf(env, 'жду.bin').status).toBe('paused');
    expect(entryOf(env, 'жду.bin').speed).toBe(0);
    await tick(20_000);
    expect(env.server.putLog).toHaveLength(1);
    await run(() => env.view().resume(entryOf(env, 'жду.bin').key));
    await flush();
    expect(env.server.getUploadLog).toHaveLength(1);
    expect(env.server.putLog).toHaveLength(2);
    expect(sameBytes(env.server.putLog[1]?.bytes, data)).toBe(true);
    expect(entryOf(env, 'жду.bin').status).toBe('done');
  });

  it('507 и 503: понятный текст, без автоповтора, «Ещё раз» повторяет', async () => {
    const env = await open('acc-1');
    env.server.postFaults = [
      { status: 507, code: 'no_space', message: 'На Диске не хватает места' },
    ];
    await run(() =>
      env.uploads.addFiles([{ file: makeFile('нет места.bin', bytesOf(10)), folder: '' }], null),
    );
    expect(entryOf(env, 'нет места.bin').status).toBe('failed');
    expect(entryOf(env, 'нет места.bin').message).toBe('Не хватает места на Диске');
    expect(entryOf(env, 'нет места.bin').speed).toBe(0);
    await tick(60_000);
    expect(env.server.posts).toHaveLength(1);
    await run(() => env.view().retry(entryOf(env, 'нет места.bin').key));
    await flush();
    expect(entryOf(env, 'нет места.bin').status).toBe('done');
    expect(entryOf(env, 'нет места.bin').message).toBe('');
    expect(env.server.posts).toHaveLength(2);

    env.server.postFaults = [
      { status: 503, code: 'storage_offline', message: 'Хранилище не отвечает' },
    ];
    await run(() =>
      env.uploads.addFiles([{ file: makeFile('хранилище.bin', bytesOf(10)), folder: '' }], null),
    );
    expect(entryOf(env, 'хранилище.bin').status).toBe('failed');
    expect(entryOf(env, 'хранилище.bin').message).toBe('Хранилище сейчас не отвечает');
    await tick(60_000);
    expect(env.server.posts.filter((post) => post.name === 'хранилище.bin')).toHaveLength(1);
    await run(() => env.view().retry(entryOf(env, 'хранилище.bin').key));
    await flush();
    expect(entryOf(env, 'хранилище.bin').status).toBe('done');
  });

  it('404 на старте: папку убрали в корзину — показываем текст сервера, а не «загрузка не найдена»', async () => {
    const env = await open('acc-1');
    env.server.postFaults = [{ status: 404, code: 'not_found', message: 'Нет такой папки' }];
    await run(() =>
      env.uploads.addFiles(
        [{ file: makeFile('в-корзину.bin', bytesOf(10)), folder: '' }],
        'folder-gone',
      ),
    );
    expect(entryOf(env, 'в-корзину.bin').status).toBe('failed');
    expect(entryOf(env, 'в-корзину.bin').message).toBe('Нет такой папки');
    expect(env.server.posts).toHaveLength(1);
    await tick(60_000);
    expect(env.server.posts).toHaveLength(1);

    // Старый сервер без текста — запасная фраза про пропавшую загрузку.
    env.server.postFaults = [{ status: 404, code: 'not_found', message: '' }];
    await run(() =>
      env.uploads.addFiles([{ file: makeFile('без-текста.bin', bytesOf(10)), folder: '' }], null),
    );
    expect(entryOf(env, 'без-текста.bin').status).toBe('failed');
    expect(entryOf(env, 'без-текста.bin').message).toBe('Загрузка не найдена. Начните заново');
  });

  it('503 на куске: ошибка, запись в IndexedDB остаётся, а «Ещё раз» продолжает с offset сервера без нового POST', async () => {
    const env = await open('acc-1');
    const data = bytesOf(2_621_440, 11);
    env.server.chunkFaults = [null, { status: 503, code: 'storage_offline', message: 'Нет' }];
    await run(() => env.uploads.addFiles([{ file: makeFile('кино.bin', data), folder: '' }], null));
    const failed = entryOf(env, 'кино.bin');
    expect(failed.status).toBe('failed');
    expect(failed.message).toBe('Хранилище сейчас не отвечает');
    expect(failed.loaded).toBe(1_048_576);
    expect(env.server.posts).toHaveLength(1);
    // Загрузка на сервере ещё жива — запись остаётся, чтобы после перезагрузки предложить тот же файл.
    const rows = await dbRecords();
    expect(rows).toHaveLength(1);
    expect(rows[0]?.offset).toBe(1_048_576);

    await run(() => env.view().retry(failed.key));
    expect(env.server.posts).toHaveLength(1);
    expect(env.server.getUploadLog).toHaveLength(1);
    expect(env.server.putLog.at(-1)?.offset).toBe(1_048_576);
    expect(entryOf(env, 'кино.bin').status).toBe('done');
    expect(sameBytes(env.server.stored.get(uploadIdOf(env, 'кино.bin')), data)).toBe(true);
    expect(await dbRecords()).toHaveLength(0);
  });

  it('404 на куске, 400 и 409 не gap — failed с понятным текстом', async () => {
    const env = await open('acc-1');
    env.server.chunkFaults = [{ status: 404, code: 'not_found', message: 'Нет такой загрузки' }];
    await run(() =>
      env.uploads.addFiles([{ file: makeFile('исчез.bin', bytesOf(10)), folder: '' }], null),
    );
    expect(entryOf(env, 'исчез.bin').status).toBe('failed');
    expect(entryOf(env, 'исчез.bin').message).toBe('Загрузка не найдена. Начните заново');
    await tick(60_000);
    expect(env.server.putLog).toHaveLength(1);

    env.server.chunkFaults = [
      { status: 400, code: 'invalid', message: 'Байтов больше, чем обещали' },
    ];
    await run(() =>
      env.uploads.addFiles([{ file: makeFile('лишнее.bin', bytesOf(10)), folder: '' }], null),
    );
    expect(entryOf(env, 'лишнее.bin').status).toBe('failed');
    expect(entryOf(env, 'лишнее.bin').message).toBe('Байтов больше, чем обещали');

    env.server.chunkFaults = [
      { status: 409, code: 'account_mismatch', message: 'Вошел другой аккаунт' },
    ];
    await run(() =>
      env.uploads.addFiles([{ file: makeFile('чужой.bin', bytesOf(10)), folder: '' }], null),
    );
    expect(entryOf(env, 'чужой.bin').status).toBe('failed');
    expect(entryOf(env, 'чужой.bin').message).toBe('Вошел другой аккаунт');
  });
});

// ---------------------------------------------------------------- пауза, продолжение, отмена

describe('пауза, продолжение и отмена', () => {
  it('пауза прерывает кусок, а продолжение спрашивает offset у сервера и шлёт байты с него', async () => {
    const env = await open('acc-1');
    const data = bytesOf(2_621_440, 5);
    env.server.holdChunks = true;
    await run(() =>
      env.uploads.addFiles([{ file: makeFile('плёнка.bin', data), folder: '' }], null),
    );
    expect(env.server.pendingChunks).toHaveLength(1);
    await run(() => env.server.releaseOne(0));
    // Второй кусок (1,5 МиБ) висит в полёте.
    expect(env.server.pendingChunks).toHaveLength(1);
    const second = env.server.pendingChunks[0];
    const id = second?.id ?? '';
    const key = entryOf(env, 'плёнка.bin').key;

    await run(() => env.view().pause(key));
    expect(second?.xhr.aborted).toBe(true);
    expect(entryOf(env, 'плёнка.bin').status).toBe('paused');
    expect(entryOf(env, 'плёнка.bin').loaded).toBe(1_048_576);
    expect(entryOf(env, 'плёнка.bin').speed).toBe(0);
    const rows = await dbRecords();
    expect(rows).toHaveLength(1);
    expect(rows[0]?.offset).toBe(1_048_576);
    await tick(10_000);
    expect(env.server.putLog).toHaveLength(1);

    // Сервер успел принять ещё немного байт, пока пауза доходила.
    const upload = env.server.uploads.get(id);
    if (!upload) throw new Error('Загрузка пропала');
    const offset = 1_048_576 + 4_096;
    upload.offset = offset;
    upload.parts = [sliceBytes(data, 0, offset)];
    const before = env.server.putLog.length;
    env.server.holdChunks = false;
    await run(() => env.view().resume(key));
    expect(env.server.getUploadLog).toEqual([id]);
    expect(env.server.putLog).toHaveLength(before + 1);
    expect(env.server.putLog.at(-1)?.offset).toBe(offset);
    expect(sameBytes(env.server.putLog.at(-1)?.bytes, sliceBytes(data, offset))).toBe(true);
    expect(entryOf(env, 'плёнка.bin').status).toBe('done');
    expect(sameBytes(env.server.stored.get(id), data)).toBe(true);
  });

  it('пауза в очереди освобождает место, а продолжение встаёт в конец очереди', async () => {
    const env = await open('acc-1');
    env.server.holdChunks = true;
    const files = ['а.bin', 'б.bin', 'в.bin'].map((name) => ({
      file: makeFile(name, bytesOf(100)),
      folder: '',
    }));
    const dataA = bytesOf(100);
    await run(() => env.uploads.addFiles(files, null));
    expect(entryOf(env, 'в.bin').status).toBe('waiting');

    await run(() => env.view().pause(entryOf(env, 'а.bin').key));
    expect(entryOf(env, 'а.bin').status).toBe('paused');
    await flush();
    expect(entryOf(env, 'в.bin').status).toBe('uploading');
    expect(env.server.posts.map((post) => post.name)).toEqual(['а.bin', 'б.bin', 'в.bin']);

    const aId = uploadIdOf(env, 'а.bin');
    await run(() => env.view().resume(entryOf(env, 'а.bin').key));
    expect(entryOf(env, 'а.bin').status).toBe('waiting');
    expect(env.server.getUploadLog).toEqual([]);

    env.server.holdChunks = false;
    await run(() => env.server.releaseAll());
    await flush();
    expect(env.server.getUploadLog).toEqual([aId]);
    expect(env.server.posts).toHaveLength(3);
    for (const name of ['а.bin', 'б.bin', 'в.bin']) {
      expect(entryOf(env, name).status).toBe('done');
    }
    expect(sameBytes(env.server.stored.get(uploadIdOf(env, 'а.bin')), dataA)).toBe(true);
  });

  it('поздний ответ POST после паузы и продолжения не перебивает новую загрузку', async () => {
    const env = await open('acc-1');
    env.server.holdNextPost = true;
    const data = bytesOf(100, 4);
    await run(() =>
      env.uploads.addFiles([{ file: makeFile('файл.bin', data, 900), folder: '' }], null),
    );
    expect(env.server.pendingPosts).toHaveLength(1);
    const key = entryOf(env, 'файл.bin').key;

    // Пауза, пока первый POST ещё в пути.
    await run(() => env.view().pause(key));
    expect(entryOf(env, 'файл.bin').status).toBe('paused');
    // Продолжили — второй POST сразу завёл загрузку и файл уже готов.
    await run(() => env.view().resume(key));
    await flush();
    expect(entryOf(env, 'файл.bin').status).toBe('done');
    expect(env.server.uploads.size).toBe(1);
    expect(await dbRecords()).toHaveLength(0);

    // Пришёл ответ первого POST с тем же id — лишней загрузки нет, готовую не трогаем.
    await run(() => {
      env.server.releasePost(0);
      return flush();
    });
    expect(env.server.deletes).toHaveLength(0);
    expect(env.server.uploads.size).toBe(1);
    expect([...env.server.uploads.values()][0]?.state).toBe('done');
    expect(env.view().items.find((item) => item.name === 'файл.bin')?.status).toBe('done');
    expect(await dbRecords()).toHaveLength(0);

    // Перезагрузка: ничего незаконченного нет.
    env.unmount();
    const env2 = await boot(env.server, 'acc-1');
    expect(env2.view().pending).toEqual([]);
  });

  it('пауза на время POST: поздний ответ принимается и продолжение не шлёт второй POST', async () => {
    const env = await open('acc-1');
    env.server.holdNextPost = true;
    const data = bytesOf(120, 5);
    await run(() =>
      env.uploads.addFiles([{ file: makeFile('ждущий.bin', data, 901), folder: '' }], null),
    );
    const key = entryOf(env, 'ждущий.bin').key;
    await run(() => env.view().pause(key));
    await run(() => {
      env.server.releasePost(0);
      return flush();
    });
    expect(env.server.posts).toHaveLength(1);
    expect(env.server.uploads.size).toBe(1);
    expect(entryOf(env, 'ждущий.bin').status).toBe('paused');
    let rows = await dbRecords();
    expect(rows).toHaveLength(1);
    expect(rows[0]?.offset).toBe(0);

    // Продолжили: второй POST не нужен, грузим в ту же загрузку.
    await run(() => env.view().resume(key));
    await flush();
    expect(env.server.posts).toHaveLength(1);
    expect(entryOf(env, 'ждущий.bin').status).toBe('done');
    expect(sameBytes(env.server.stored.get(uploadIdOf(env, 'ждущий.bin')), data)).toBe(true);
    rows = await dbRecords();
    expect(rows).toHaveLength(0);
  });

  it('отмена посередине: прерывает XHR, шлёт DELETE, убирает запись и не шлёт новых PUT', async () => {
    const env = await open('acc-1');
    const data = bytesOf(2_621_440, 9);
    env.server.holdChunks = true;
    await run(() =>
      env.uploads.addFiles([{ file: makeFile('отмена.bin', data), folder: '' }], null),
    );
    const pending = env.server.pendingChunks[0];
    const id = pending?.id ?? '';
    const key = entryOf(env, 'отмена.bin').key;
    expect(await dbRecords()).toHaveLength(1);

    await run(() => env.view().cancel(key));
    await flush();
    const puts = () => FakeXhr.requests.filter((xhr) => xhr.method === 'PUT').length;
    expect(pending?.xhr.aborted).toBe(true);
    expect(env.view().items).toHaveLength(0);
    expect(env.server.deletes).toEqual([id]);
    expect(env.server.uploads.has(id)).toBe(false);
    expect(puts()).toBe(1);
    expect(await dbRecords()).toHaveLength(0);

    await run(() => env.server.releaseAll());
    await tick(20_000);
    expect(puts()).toBe(1);
    expect(env.server.posts).toHaveLength(1);
    expect(env.view().items).toHaveLength(0);
  });

  it('beforeunload висит, пока идёт загрузка, и снимается после отмены', async () => {
    const env = await open('acc-1');
    env.server.holdChunks = true;
    await run(() =>
      env.uploads.addFiles([{ file: makeFile('уйти.bin', bytesOf(10)), folder: '' }], null),
    );
    const during = new Event('beforeunload', { cancelable: true });
    window.dispatchEvent(during);
    expect(during.defaultPrevented).toBe(true);

    await run(() => env.view().cancel(entryOf(env, 'уйти.bin').key));
    const after = new Event('beforeunload', { cancelable: true });
    window.dispatchEvent(after);
    expect(after.defaultPrevented).toBe(false);
  });

  it('скорость считается по прогрессу XHR не чаще ~4 раз в секунду и обнуляется в checking', async () => {
    const env = await open('acc-1');
    env.server.holdChunks = true;
    await run(() =>
      env.uploads.addFiles([{ file: makeFile('скорость.bin', bytesOf(1_024)), folder: '' }], null),
    );
    const pending = env.server.pendingChunks[0];
    expect(pending).toBeDefined();
    await tick(500);
    await run(() => {
      pending?.xhr.upload.onprogress?.({ loaded: 512 });
    });
    const entry = entryOf(env, 'скорость.bin');
    expect(entry.speed).toBe(1_024);
    expect(entry.loaded).toBe(0); // loaded — байты уже у сервера, а не в полёте
    env.server.holdChunks = false;
    await run(() => env.server.releaseAll());
    await flush();
    expect(entryOf(env, 'скорость.bin').status).toBe('done');
    expect(entryOf(env, 'скорость.bin').speed).toBe(0);
  });
});

// ---------------------------------------------------------------- папки: разбор

function withRelativePath(file: File, path: string): File {
  Object.defineProperty(file, 'webkitRelativePath', { value: path, configurable: true });
  return file;
}

function fileListOf(files: File[]): FileList {
  return files as unknown as FileList;
}

interface MockEntryInit {
  name: string;
  children?: MockEntryInit[];
  file?: File;
  broken?: boolean;
  stats?: { reads: number };
}

function mockEntry(init: MockEntryInit, batchSize = 2): FileSystemEntry {
  if (init.children) {
    const children = init.children.map((child) => mockEntry(child, batchSize));
    return {
      isDirectory: true,
      isFile: false,
      name: init.name,
      createReader() {
        let at = 0;
        return {
          readEntries(
            success: (entries: FileSystemEntry[]) => void,
            failure?: (error: unknown) => void,
          ) {
            if (init.stats) init.stats.reads += 1;
            if (init.broken) {
              failure?.(new Error('сломано'));
              return;
            }
            const batch = children.slice(at, at + batchSize);
            at += batch.length;
            success(batch);
          },
        };
      },
    } as unknown as FileSystemEntry;
  }
  return {
    isDirectory: false,
    isFile: true,
    name: init.name,
    file(success: (file: File) => void, failure?: () => void) {
      if (init.broken) {
        failure?.();
        return;
      }
      success(init.file ?? new File([init.name], init.name));
    },
  } as unknown as FileSystemEntry;
}

function transferOf(entries: (FileSystemEntry | null)[], files: File[] = []): DataTransfer {
  return {
    items: entries.map((entry) => ({
      webkitGetAsEntry: () => entry,
    })),
    files,
    types: ['Files'],
  } as unknown as DataTransfer;
}

describe('разбор выбранного и брошенного', () => {
  it('FileList: folder из webkitRelativePath; пустых папок в FileList нет', async () => {
    const env = await open(null);
    const files = fileListOf([
      withRelativePath(makeFile('b.jpg', bytesOf(1)), 'Лето/2026/b.jpg'),
      withRelativePath(makeFile('a.jpg', bytesOf(1)), 'Лето/a.jpg'),
      withRelativePath(makeFile('c.jpg', bytesOf(1)), 'Лето/2026/Море/c.jpg'),
      makeFile('обычный.txt', bytesOf(1)),
    ]);
    const contents = await env.uploads.dropContents(files);
    expect(contents.files.map((one) => [one.file.name, one.folder])).toEqual([
      ['b.jpg', 'Лето/2026'],
      ['a.jpg', 'Лето'],
      ['c.jpg', 'Лето/2026/Море'],
      ['обычный.txt', ''],
    ]);
    expect(contents.folders).toEqual([]);
  });

  it('DataTransfer: один проход, вложенные файлы и только пустые папки с родителями', async () => {
    const env = await open(null);
    const stats = { reads: 0 };
    const dropRoot = mockEntry(
      {
        name: 'Лето',
        stats,
        children: [
          { name: 'a.jpg', file: makeFile('a.jpg', bytesOf(2)) },
          {
            name: '2026',
            stats,
            children: [
              { name: 'b.jpg', file: makeFile('b.jpg', bytesOf(2)) },
              { name: 'c.jpg', file: makeFile('c.jpg', bytesOf(2)) },
              { name: 'd.jpg', file: makeFile('d.jpg', bytesOf(2)) },
            ],
          },
          { name: 'Пустая', stats, children: [] },
        ],
      },
      2,
    );
    const rootFile = mockEntry({ name: 'корень.txt', file: makeFile('корень.txt', bytesOf(3)) });
    const items = [dropRoot, rootFile];
    let alive = true;
    const dt = {
      get items() {
        if (!alive) throw new Error('DataTransfer уже протух');
        return items.map((entry) => ({ webkitGetAsEntry: () => entry }));
      },
      files: [],
    } as unknown as DataTransfer;

    // Записи снимаются синхронно, пока DataTransfer жив; дерево обходится один раз.
    const contentsPromise = env.uploads.dropContents(dt);
    alive = false;
    const contents = await contentsPromise;
    expect(contents.files.map((one) => [one.file.name, one.folder])).toEqual([
      ['a.jpg', 'Лето'],
      ['b.jpg', 'Лето/2026'],
      ['c.jpg', 'Лето/2026'],
      ['d.jpg', 'Лето/2026'],
      ['корень.txt', ''],
    ]);
    // «2026» не пустая — её сервер создаст сам по полю folder; «Лето» нужна как родитель «Пустой».
    expect(contents.folders).toEqual(['Лето', 'Лето/Пустая']);
    // «Лето»: 3 ребёнка при пачке 2 — 3 чтения; «2026» — 3; «Пустая» — 1; всего 7, а не вдвое больше.
    expect(stats.reads).toBe(7);
  });

  it('DataTransfer: сломанная запись пропускается, а без webkitGetAsEntry — getAsFile и input.files', async () => {
    const env = await open(null);
    const dt = transferOf([
      mockEntry({ name: 'сломанный', broken: true }),
      mockEntry({ name: 'целый.txt', file: makeFile('целый.txt', bytesOf(1)) }),
    ]);
    expect((await env.uploads.dropContents(dt)).files.map((one) => one.file.name)).toEqual([
      'целый.txt',
    ]);
    expect((await env.uploads.dropContents(dt)).folders).toEqual([]);

    const viaItem = {
      items: [
        {
          webkitGetAsEntry: () => null,
          getAsFile: () => makeFile('пункт.txt', bytesOf(1)),
        },
      ],
      files: [],
    } as unknown as DataTransfer;
    expect(
      (await env.uploads.dropContents(viaItem)).files.map((one) => [one.file.name, one.folder]),
    ).toEqual([['пункт.txt', '']]);
    expect((await env.uploads.dropContents(viaItem)).folders).toEqual([]);

    const viaFiles = {
      items: [{ webkitGetAsEntry: () => null }],
      files: fileListOf([makeFile('запасной.txt', bytesOf(1))]),
    } as unknown as DataTransfer;
    expect((await env.uploads.dropContents(viaFiles)).files.map((one) => one.file.name)).toEqual([
      'запасной.txt',
    ]);
  });
});

// ---------------------------------------------------------------- папки на Диске

describe('создание папок на Диске', () => {
  it('создаёт дерево: родители раньше детей, даже если пути пришли не по порядку', async () => {
    const env = await open(null);
    await env.uploads.addFolders(['Лето/2026/Море', 'Лето'], null);
    expect(env.server.folderPosts).toEqual([
      { name: 'Лето', parent_id: null },
      { name: '2026', parent_id: 'folder-1' },
      { name: 'Море', parent_id: 'folder-2' },
    ]);
    expect(env.server.items.map((item) => [item.name, item.parent_id])).toEqual([
      ['Лето', null],
      ['2026', 'folder-1'],
      ['Море', 'folder-2'],
    ]);
    expect((await env.uploads.dropContents(fileListOf([]))).folders).toEqual([]);
    await env.uploads.addFolders([], null);
    expect(env.server.folderPosts).toHaveLength(3);
  });

  it('409 exists: находит живую папку в родителе и создаёт вложенные пустые папки внутри неё', async () => {
    const env = await open(null);
    env.server.seedFolder('folder-leto', null, 'Лето');
    await env.uploads.addFolders(['Лето/Вложенная'], null);
    expect(env.server.folderPosts).toEqual([
      { name: 'Лето', parent_id: null },
      { name: 'Вложенная', parent_id: 'folder-leto' },
    ]);
    expect(env.server.folderGets).toEqual([{ parent: null, skip: 0 }]);
    expect(env.server.items.map((item) => [item.name, item.parent_id])).toEqual([
      ['Лето', null],
      ['Вложенная', 'folder-leto'],
    ]);
  });

  it('409 exists: если имя занято файлом, папка не создаётся; ошибки сети глотаются', async () => {
    const env = await open(null);
    env.server.folderFaults = [{ network: true }];
    await expect(env.uploads.addFolders(['Плохая'], null)).resolves.toBeUndefined();
    expect(env.server.items).toHaveLength(0);

    env.server.seedFileItem('file-1', null, 'Занято');
    const postsBefore = env.server.folderPosts.length;
    await expect(env.uploads.addFolders(['Занято/Внутри'], null)).resolves.toBeUndefined();
    expect(env.server.folderPosts.length).toBe(postsBefore + 1);
    expect(env.server.folderGets).toEqual([{ parent: null, skip: 0 }]);
    expect(env.server.items.filter((item) => item.kind === 'folder')).toHaveLength(0);
  });
});

// ---------------------------------------------------------------- IndexedDB и сверка

describe('IndexedDB и сверка после перезагрузки', () => {
  it('запись без байт пишется во время загрузки и удаляется при done и cancel, а при 503 остаётся', async () => {
    const env = await open('acc-1');
    env.server.holdChunks = true;
    const data = bytesOf(100, 1);
    await run(() =>
      env.uploads.addFiles(
        [{ file: makeFile('фото.jpg', data, 12_345), folder: 'Лето/2026' }],
        'parent-1',
      ),
    );
    const id = env.server.pendingChunks[0]?.id ?? '';
    let rows = await dbRecords();
    expect(rows).toHaveLength(1);
    const row = rows[0] ?? {};
    expect(Object.keys(row).sort()).toEqual(IDB_KEYS);
    expect(row).toEqual({
      id,
      account: 'acc-1',
      name: 'фото.jpg',
      size: 100,
      modified: 12_345,
      parent: 'parent-1',
      folder: 'Лето/2026',
      offset: 0,
    });
    for (const value of Object.values(row)) {
      expect(
        value instanceof Blob || value instanceof ArrayBuffer || ArrayBuffer.isView(value),
      ).toBe(false);
    }

    env.server.holdChunks = false;
    await run(() => env.server.releaseAll());
    await flush();
    expect(entryOf(env, 'фото.jpg').status).toBe('done');
    expect(await dbRecords()).toHaveLength(0);

    // 503 после принятого куска: загрузка на сервере жива, запись с offset остаётся.
    env.server.holdChunks = true;
    env.server.chunkFaults = [null];
    const big = bytesOf(2_621_440, 2);
    await run(() =>
      env.uploads.addFiles([{ file: makeFile('большое.bin', big), folder: '' }], null),
    );
    await run(() => env.server.releaseOne(0));
    await flush();
    rows = await dbRecords();
    expect(rows).toHaveLength(1);
    expect(rows[0]?.offset).toBe(1_048_576);
    env.server.holdChunks = false;
    env.server.chunkFaults = [{ status: 503, code: 'storage_offline', message: 'Нет' }];
    await run(() => env.server.releaseAll());
    await flush();
    expect(entryOf(env, 'большое.bin').status).toBe('failed');
    rows = await dbRecords();
    expect(rows).toHaveLength(1);
    expect(rows[0]?.offset).toBe(1_048_576);

    // А отмена запись убирает.
    await run(() => env.view().cancel(entryOf(env, 'большое.bin').key));
    await flush();
    expect(await dbRecords()).toHaveLength(0);
  });

  it('после 503 и перезагрузки страницы карточка «Не закончено» предлагает тот же файл', async () => {
    const server = new FakeDriveServer();
    const env = await boot(server, 'acc-1');
    const big = bytesOf(2_621_440, 8);
    server.chunkFaults = [null, { status: 503, code: 'storage_offline', message: 'Нет' }];
    await run(() =>
      env.uploads.addFiles([{ file: makeFile('видео.mp4', big, 777), folder: '' }], null),
    );
    expect(entryOf(env, 'видео.mp4').status).toBe('failed');
    env.unmount();

    const env2 = await boot(server, 'acc-1');
    const pending = pendingOf(env2, 'видео.mp4');
    expect(pending.loaded).toBe(1_048_576);
    expect(pending.size).toBe(big.length);
    expect(pending.modified).toBe(777);
    expect(pending.message).toBe('');
  });

  it('сверка: порядок как у сервера, offset из ответа, лишние удаляются, чужие и неизвестные не видны', async () => {
    await putRecord({
      id: 'upload-b',
      account: 'acc-1',
      name: 'б.bin',
      size: 100,
      modified: 10,
      parent: null,
      folder: '',
      offset: 0,
    });
    await putRecord({
      id: 'upload-a',
      account: 'acc-1',
      name: 'а.bin',
      size: 200,
      modified: 20,
      parent: 'parent-1',
      folder: 'Папка',
      offset: 5,
    });
    await putRecord({
      id: 'upload-gone',
      account: 'acc-1',
      name: 'старое.bin',
      size: 50,
      modified: 30,
      parent: null,
      folder: '',
      offset: 5,
    });
    await putRecord({
      id: 'upload-foreign',
      account: 'acc-2',
      name: 'чужое.bin',
      size: 70,
      modified: 40,
      parent: null,
      folder: '',
      offset: 0,
    });
    const server = new FakeDriveServer();
    server.seedUpload({ id: 'upload-a', name: 'а.bin', size: 200, offset: 30 });
    server.seedUpload({ id: 'upload-b', name: 'б.bin', size: 100, offset: 40 });
    server.seedUpload({ id: 'upload-only', name: 'без записи.bin', size: 10, offset: 0 });
    const env = await boot(server, 'acc-1');
    expect(server.getUploadsCalls).toBe(1);
    expect(env.view().pending).toEqual([
      {
        key: 'upload-a',
        name: 'а.bin',
        size: 200,
        loaded: 30,
        modified: 20,
        message: '',
      },
      {
        key: 'upload-b',
        name: 'б.bin',
        size: 100,
        loaded: 40,
        modified: 10,
        message: '',
      },
    ]);
    expect(Object.keys(env.view().pending[0] ?? {}).sort()).toEqual([
      'key',
      'loaded',
      'message',
      'modified',
      'name',
      'size',
    ]);
    const ids = (await dbRecords()).map((row) => row.id).sort();
    expect(ids).toEqual(['upload-a', 'upload-b', 'upload-foreign']);
  });

  it('без локальных записей GET /uploads не зовётся; записи другого аккаунта не показываются', async () => {
    const server = new FakeDriveServer();
    server.seedUpload({ id: 'upload-1', name: 'а.bin', size: 10, offset: 0 });
    const env = await boot(server, 'acc-1');
    expect(server.getUploadsCalls).toBe(0);
    expect(env.view().pending).toEqual([]);

    await putRecord({
      id: 'upload-foreign',
      account: 'acc-2',
      name: 'чужое.bin',
      size: 10,
      modified: 1,
      parent: null,
      folder: '',
      offset: 0,
    });
    const env2 = await boot(server, 'acc-1');
    expect(server.getUploadsCalls).toBe(0);
    expect(env2.view().pending).toEqual([]);
    expect((await dbRecords()).map((row) => row.id)).toEqual(['upload-foreign']);
  });

  it('смена аккаунта перечитывает записи нового аккаунта', async () => {
    await putRecord({
      id: 'upload-1',
      account: 'acc-1',
      name: 'первый.bin',
      size: 10,
      modified: 1,
      parent: null,
      folder: '',
      offset: 0,
    });
    await putRecord({
      id: 'upload-2',
      account: 'acc-2',
      name: 'второй.bin',
      size: 20,
      modified: 2,
      parent: null,
      folder: '',
      offset: 0,
    });
    const server = new FakeDriveServer();
    server.seedUpload({ id: 'upload-1', name: 'первый.bin', size: 10, offset: 4 });
    server.seedUpload({ id: 'upload-2', name: 'второй.bin', size: 20, offset: 8 });
    const env = await boot(server, 'acc-1');
    expect(env.view().pending.map((item) => [item.key, item.loaded])).toEqual([['upload-1', 4]]);
    expect(server.getUploadsCalls).toBe(1);

    await run(() => {
      env.queryClient.setQueryData(env.ME, me('acc-2'));
      return flush();
    });
    expect(env.view().pending.map((item) => [item.key, item.loaded])).toEqual([['upload-2', 8]]);
    expect(server.getUploadsCalls).toBe(2);

    await run(() => {
      env.queryClient.setQueryData(env.ME, me('acc-3'));
      return flush();
    });
    expect(env.view().pending).toEqual([]);
    expect(server.getUploadsCalls).toBe(2);
  });

  it('сбой GET /uploads при сверке повторяется по online', async () => {
    await putRecord({
      id: 'upload-1',
      account: 'acc-1',
      name: 'видео.mp4',
      size: 100,
      modified: 5,
      parent: null,
      folder: '',
      offset: 10,
    });
    const server = new FakeDriveServer();
    server.seedUpload({ id: 'upload-1', name: 'видео.mp4', size: 100, offset: 10 });
    server.getUploadsFaults = [{ network: true }];
    const env = await boot(server, 'acc-1');
    expect(server.getUploadsCalls).toBe(1);
    expect(env.view().pending).toEqual([]);

    // Сеть вернулась — сверка повторяется сама.
    await run(() => {
      window.dispatchEvent(new Event('online'));
      return flush();
    });
    expect(server.getUploadsCalls).toBe(2);
    expect(env.view().pending.map((item) => [item.key, item.loaded])).toEqual([['upload-1', 10]]);
  });

  it('сбой GET /uploads повторяется, когда «кто вошёл» обновился для того же аккаунта', async () => {
    await putRecord({
      id: 'upload-2',
      account: 'acc-1',
      name: 'фото.jpg',
      size: 200,
      modified: 6,
      parent: null,
      folder: '',
      offset: 50,
    });
    const server = new FakeDriveServer();
    server.seedUpload({ id: 'upload-2', name: 'фото.jpg', size: 200, offset: 50 });
    server.getUploadsFaults = [{ network: true }];
    const env = await boot(server, 'acc-1');
    expect(env.view().pending).toEqual([]);

    await run(() => {
      env.queryClient.setQueryData(env.ME, me('acc-1'));
      return flush();
    });
    expect(server.getUploadsCalls).toBe(2);
    expect(env.view().pending.map((item) => item.key)).toEqual(['upload-2']);
  });

  it('смена аккаунта убирает чужие загрузки из плашки, но не удаляет их с сервера', async () => {
    const env = await open('acc-1');
    env.server.holdChunks = true;
    const data = bytesOf(2_621_440, 4);
    await run(() =>
      env.uploads.addFiles([{ file: makeFile('моё.bin', data, 902), folder: '' }], null),
    );
    await run(() => env.server.releaseOne(0));
    await flush();
    expect(entryOf(env, 'моё.bin').status).toBe('uploading');
    const key = entryOf(env, 'моё.bin').key;
    const id = uploadIdOf(env, 'моё.bin');
    const secondChunk = env.server.pendingChunks[0];
    const putsBefore = env.server.putLog.length;

    // В той же вкладке вошёл другой человек.
    await run(() => {
      env.queryClient.setQueryData(env.ME, me('acc-2'));
      return flush();
    });
    expect(secondChunk?.xhr.aborted).toBe(true);
    expect(env.view().items).toEqual([]);
    expect(env.view().pending).toEqual([]);
    // Загрузку на сервере не тронули, а управлять строкой старого человека нельзя.
    expect(env.server.uploads.has(id)).toBe(true);
    expect(env.server.deletes).toEqual([]);
    await run(() => env.view().retry(key));
    await run(() => env.view().resume(key));
    await flush();
    expect(env.server.putLog).toHaveLength(putsBefore);
    expect(env.server.posts).toHaveLength(1);

    // Запись осталась за прежним аккаунтом с последним принятым offset.
    const rows = await dbRecords();
    expect(rows.map((row) => [row.id, row.account, row.offset])).toEqual([
      [id, 'acc-1', 1_048_576],
    ]);
    expect(env.server.uploads.has(id)).toBe(true);

    // Вернулся прежний — загрузка снова видна и продолжается тем же файлом.
    await run(() => {
      env.queryClient.setQueryData(env.ME, me('acc-1'));
      return flush();
    });
    const pending = pendingOf(env, 'моё.bin');
    expect(pending.key).toBe(id);
    expect(pending.loaded).toBe(1_048_576);
    env.server.holdChunks = false;
    await run(() => env.view().choose(id, makeFile('моё.bin', data, 902)));
    await flush();
    expect(entryOf(env, 'моё.bin').status).toBe('done');
    expect(sameBytes(env.server.stored.get(id), data)).toBe(true);
    expect(await dbRecords()).toHaveLength(0);
  });

  it('аккаунт сменился, пока папка читалась или создавалась: новому человеку ничего не кладём', async () => {
    const env = await open('acc-1');
    const mine = makeFile('моё.jpg', bytesOf(10));
    const enter = (account: string) => void env.queryClient.setQueryData(env.ME, me(account));

    // Пока читали дерево: файл отдаётся только по команде.
    let give = () => {};
    const slow = {
      isDirectory: false,
      isFile: true,
      name: mine.name,
      file: (success: (file: File) => void) => (give = () => success(mine)),
    } as unknown as FileSystemEntry;
    const empty = mockEntry({ name: 'Пустая', children: [] });
    await run(() => {
      const done = env.uploads.addContents(transferOf([slow, empty]), null);
      enter('acc-2');
      give();
      return done;
    });
    expect(env.server.folderPosts).toEqual([]);

    // Пока на сервере создавалась первая папка: ни второй, ни файлов.
    await run(() => enter('acc-1'));
    const tree = mockEntry({ name: 'Лето', children: [{ name: 'Пустая', children: [] }] });
    const file = mockEntry({ name: mine.name, file: mine });
    env.server.onFolder = () => enter('acc-2');
    await run(() => env.uploads.addContents(transferOf([tree, file]), null));
    expect(env.server.folderPosts.map((post) => post.name)).toEqual(['Лето']);

    // Файлы выбрали, пока вошёл ещё прежний, а окно выбора закрыли уже при новом.
    env.server.onFolder = null;
    await run(() => env.uploads.addContents(fileListOf([mine]), null, 'acc-1'));
    expect(env.server.posts).toEqual([]);
    expect(env.view().items).toEqual([]);

    // Никто не менялся — файл уходит.
    await run(() => env.uploads.addContents(fileListOf([mine]), null, 'acc-2'));
    await flush();
    expect(env.server.posts.map((post) => post.name)).toEqual([mine.name]);
  });

  it('задача до ответа «кто вошёл» забирает аккаунт, пишет запись и доходит до done', async () => {
    const server = new FakeDriveServer();
    const data = bytesOf(2_621_440, 7);
    const env = await boot(server, null);
    env.server.holdChunks = true;
    await run(() =>
      env.uploads.addFiles([{ file: makeFile('до-входа.bin', data, 777), folder: '' }], null),
    );
    const id = uploadIdOf(env, 'до-входа.bin');
    expect(entryOf(env, 'до-входа.bin').status).toBe('uploading');

    // «Кто вошёл» ответил, пока первый кусок ещё в пути.
    await run(() => {
      env.queryClient.setQueryData(env.ME, me('acc-1'));
      return flush();
    });
    expect(env.view().items.map((item) => item.name)).toEqual(['до-входа.bin']);
    // Идущая загрузка не превращается ещё и в карточку «Не закончено».
    expect(env.view().pending).toEqual([]);
    expect((await dbRecords()).map((row) => [row.id, row.account, row.offset])).toEqual([
      [id, 'acc-1', 0],
    ]);

    env.server.holdChunks = false;
    await run(() => env.server.releaseAll());
    await flush();
    expect(entryOf(env, 'до-входа.bin').status).toBe('done');
    expect(sameBytes(server.stored.get(id), data)).toBe(true);
    expect(await dbRecords()).toHaveLength(0);
  });

  it('«кто вошёл» ещё не ответил: online переспрашивает /me, задача забирает аккаунт и доходит', async () => {
    const server = new FakeDriveServer();
    const data = bytesOf(2_621_440, 9);
    const env = await boot(server, null);
    const spy = vi.spyOn(env.queryClient, 'invalidateQueries');
    env.server.holdChunks = true;
    await run(() =>
      env.uploads.addFiles([{ file: makeFile('холодный.bin', data, 888), folder: '' }], null),
    );
    const id = uploadIdOf(env, 'холодный.bin');
    expect(spy).not.toHaveBeenCalledWith({ queryKey: env.ME });

    // Сеть вернулась, а /me ещё ни разу не ответил — спрашиваем заново.
    await run(() => {
      window.dispatchEvent(new Event('online'));
      return flush();
    });
    expect(spy).toHaveBeenCalledWith({ queryKey: env.ME });

    // Ответ пришёл: задача получает аккаунт, запись сохраняется.
    await run(() => {
      env.queryClient.setQueryData(env.ME, me('acc-1'));
      return flush();
    });
    expect((await dbRecords()).map((row) => [row.id, row.account])).toEqual([[id, 'acc-1']]);
    expect(env.view().items.map((item) => item.name)).toEqual(['холодный.bin']);

    env.server.holdChunks = false;
    await run(() => env.server.releaseAll());
    await flush();
    expect(entryOf(env, 'холодный.bin').status).toBe('done');
    expect(sameBytes(server.stored.get(id), data)).toBe(true);
    expect(await dbRecords()).toHaveLength(0);
  });
});

// ---------------------------------------------------------------- choose

describe('выбор того же файла (choose)', () => {
  async function seedPending(
    server: FakeDriveServer,
    offset = 2,
  ): Promise<Uint8Array<ArrayBuffer>> {
    const data = bytesOf(4, 6);
    server.seedUpload({
      id: 'upload-1',
      name: 'видео.mp4',
      size: 4,
      offset,
      parts: [sliceBytes(data, 0, offset)],
    });
    await putRecord({
      id: 'upload-1',
      account: 'acc-1',
      name: 'видео.mp4',
      size: 4,
      modified: 500,
      parent: 'parent-1',
      folder: 'Лето',
      offset,
    });
    return data;
  }

  it('не тот файл: pending остаётся с текстом, PUT не идёт', async () => {
    const server = new FakeDriveServer();
    await seedPending(server);
    const env = await boot(server, 'acc-1');
    const pending = pendingOf(env, 'видео.mp4');
    expect(pending.loaded).toBe(2);
    const key = pending.key;

    await run(() => env.view().choose(key, makeFile('другое.mp4', bytesOf(4, 6), 500)));
    expect(pendingOf(env, 'видео.mp4').message).toBe(
      'Это не тот файл: нужен «видео.mp4» размером 4 Б',
    );
    await run(() => env.view().choose(key, makeFile('видео.mp4', bytesOf(5, 6), 500)));
    expect(pendingOf(env, 'видео.mp4').message).toContain('не тот файл');
    await run(() => env.view().choose(key, makeFile('видео.mp4', bytesOf(4, 6), 501)));
    expect(pendingOf(env, 'видео.mp4').message).toContain('не тот файл');
    expect(server.putLog).toHaveLength(0);
    expect(server.posts).toHaveLength(0);
    expect(env.view().items).toHaveLength(0);
    expect(env.view().batch).toBe(0);
  });

  it('тот же файл: продолжает с offset сервера и обновляет списки Диска', async () => {
    const server = new FakeDriveServer();
    const data = await seedPending(server, 2);
    const env = await boot(server, 'acc-1');
    const spy = vi.spyOn(env.queryClient, 'invalidateQueries');
    const key = pendingOf(env, 'видео.mp4').key;

    await run(() => env.view().choose(key, makeFile('видео.mp4', data, 500)));
    await flush();
    expect(env.view().pending).toEqual([]);
    expect(env.view().batch).toBe(1);
    expect(server.posts).toHaveLength(0);
    expect(server.getUploadLog).toEqual(['upload-1']);
    expect(server.putLog).toHaveLength(1);
    expect(server.putLog[0]?.offset).toBe(2);
    expect(sameBytes(server.putLog[0]?.bytes, sliceBytes(data, 2))).toBe(true);
    expect(entryOf(env, 'видео.mp4').status).toBe('done');
    expect(entryOf(env, 'видео.mp4').loaded).toBe(4);
    expect(sameBytes(server.stored.get('upload-1'), data)).toBe(true);
    expect(spy).toHaveBeenCalledWith({ queryKey: ['drive'] });
    expect(await dbRecords()).toHaveLength(0);
  });

  it('загрузки на сервере уже нет — начинает заново с метаданными записи', async () => {
    const server = new FakeDriveServer();
    const data = await seedPending(server, 2);
    const env = await boot(server, 'acc-1');
    const key = pendingOf(env, 'видео.mp4').key;
    // Пока человек выбирал файл, сервер загрузку забыл.
    server.uploads.delete('upload-1');

    await run(() => env.view().choose(key, makeFile('видео.mp4', data, 500)));
    await flush();
    expect(server.posts).toHaveLength(1);
    expect(server.posts[0]).toEqual({
      id: expect.any(String),
      name: 'видео.mp4',
      size: 4,
      parent_id: 'parent-1',
      folder: 'Лето',
      modified_at: new Date(500).toISOString(),
    });
    expect(server.putLog.at(-1)?.offset).toBe(0);
    expect(sameBytes(server.putLog.at(-1)?.bytes, data)).toBe(true);
    expect(entryOf(env, 'видео.mp4').status).toBe('done');
    expect(sameBytes(server.stored.get(uploadIdOf(env, 'видео.mp4')), data)).toBe(true);
  });
});

// ---------------------------------------------------------------- три файла, обрыв, перезагрузка

describe('три файла, обрыв и перезагрузка страницы', () => {
  it('три файла, обрыв посередине, перезагрузка и продолжение того же файла', async () => {
    const server = new FakeDriveServer();
    const env = await boot(server, 'acc-1');
    const first = bytesOf(4_000, 1);
    const second = bytesOf(2_621_440, 2);
    const third = bytesOf(3_000, 3);
    let faulted = false;
    server.chunkFaultFor = (upload, offset) => {
      if (upload?.name === 'видео.bin' && offset === 1_048_576 && !faulted) {
        faulted = true;
        return { network: true };
      }
      return null;
    };
    await run(() =>
      env.uploads.addFiles(
        [
          { file: makeFile('одно.bin', first, 1_001), folder: '' },
          { file: makeFile('видео.bin', second, 1_002), folder: '' },
          { file: makeFile('три.bin', third, 1_003), folder: '' },
        ],
        null,
      ),
    );
    // Первый и третий уже готовы, второй упал на втором куске и ждёт повтора.
    expect(entryOf(env, 'одно.bin').status).toBe('done');
    expect(entryOf(env, 'три.bin').status).toBe('done');
    const broken = entryOf(env, 'видео.bin');
    expect(broken.status).toBe('uploading');
    expect(broken.loaded).toBe(1_048_576);
    const videoId = uploadIdOf(env, 'видео.bin');
    expect(await dbRecords()).toHaveLength(1);

    // Человек перезагрузил страницу, пока загрузка ждала повтор.
    await run(() => env.view().pause(broken.key));
    env.unmount();
    const env2 = await boot(server, 'acc-1');
    const pending = pendingOf(env2, 'видео.bin');
    expect(pending.key).toBe(videoId);
    expect(pending.loaded).toBe(1_048_576);
    expect(pending.size).toBe(second.length);
    expect(pending.modified).toBe(1_002);
    expect(pending.message).toBe('');
    expect(env2.view().pending).toHaveLength(1);

    // Выбрал тот же файл — загрузка продолжилась с места, где оборвалась.
    const before = server.putLog.length;
    await run(() => env2.view().choose(pending.key, makeFile('видео.bin', second, 1_002)));
    expect(env2.view().pending).toEqual([]);
    expect(entryOf(env2, 'видео.bin').status).toBe('done');
    expect(server.putLog).toHaveLength(before + 2);
    expect(server.putLog[before]?.offset).toBe(1_048_576);
    expect(sameBytes(server.putLog[before]?.bytes, sliceBytes(second, 1_048_576, 2_097_152))).toBe(
      true,
    );
    expect(server.putLog[before + 1]?.offset).toBe(2_097_152);
    expect(sameBytes(server.putLog[before + 1]?.bytes, sliceBytes(second, 2_097_152))).toBe(true);
    expect(sameBytes(server.stored.get(videoId), second)).toBe(true);
    const stored = [...server.stored.entries()];
    expect(stored.some(([, bytes]) => sameBytes(bytes, first))).toBe(true);
    expect(stored.some(([, bytes]) => sameBytes(bytes, third))).toBe(true);
    expect(await dbRecords()).toHaveLength(0);
  });
});

// ---------------------------------------------------------------- обновление списков

describe('обновление списков Диска', () => {
  it('пачка готовых файлов перечитывает список один раз, после последнего — сразу', async () => {
    const env = await open('acc-1');
    const spy = vi.spyOn(env.queryClient, 'invalidateQueries');
    env.server.holdChunks = true;
    const names = ['1.bin', '2.bin', '3.bin', '4.bin', '5.bin'];
    await run(() =>
      env.uploads.addFiles(
        names.map((name) => ({ file: makeFile(name, bytesOf(10)), folder: '' })),
        null,
      ),
    );
    expect(env.server.pendingChunks).toHaveLength(2);
    for (let i = 0; i < 4; i++) {
      await run(() => env.server.releaseOne(0));
      await flush();
    }
    // Четыре файла готовы за доли секунды — списки ещё не перечитывались.
    expect(spy).not.toHaveBeenCalled();
    await run(() => env.server.releaseOne(0));
    await flush();
    expect(env.view().items.every((item) => item.status === 'done')).toBe(true);
    expect(spy).toHaveBeenCalledTimes(1);
    expect(spy).toHaveBeenCalledWith({ queryKey: ['drive'] });
    await tick(2_000);
    expect(spy).toHaveBeenCalledTimes(1);
  });

  it('пока пачка идёт, активный список обновляется не чаще раза в 4 с; после последнего — всё сразу', async () => {
    const env = await open('acc-1');
    const spy = vi.spyOn(env.queryClient, 'invalidateQueries');
    env.server.holdChunks = true;
    const names = ['1.bin', '2.bin', '3.bin', '4.bin'];
    await run(() =>
      env.uploads.addFiles(
        names.map((name) => ({ file: makeFile(name, bytesOf(10)), folder: '' })),
        null,
      ),
    );

    // Первый готовый файл ставит таймер на 4 с, а не обновляет списки сразу.
    await run(() => env.server.releaseOne(0));
    await flush();
    expect(spy).not.toHaveBeenCalled();
    await tick(3_999);
    expect(spy).not.toHaveBeenCalled();
    await tick(1);
    expect(spy).toHaveBeenCalledTimes(1);
    const first = spy.mock.calls[0]?.[0] as unknown as {
      queryKey?: unknown;
      predicate?: (query: { isActive(): boolean; queryKey: readonly unknown[] }) => boolean;
    };
    expect(first.queryKey).toBeUndefined();
    const predicate = first.predicate;
    expect(predicate).toBeTypeOf('function');
    if (predicate) {
      const list = ['drive', 'acc-1', 'list', 'files', '', '', 'name'];
      expect(predicate({ isActive: () => true, queryKey: list })).toBe(true);
      expect(predicate({ isActive: () => false, queryKey: list })).toBe(false);
      expect(predicate({ isActive: () => true, queryKey: ['drive', 'acc-1', 'usage'] })).toBe(
        false,
      );
      expect(predicate({ isActive: () => true, queryKey: ['drive', 'acc-1', 'item', 'x'] })).toBe(
        false,
      );
    }

    // Два готовых файла внутри одного окна 4 с дают одно обновление, а не два.
    await run(() => env.server.releaseOne(0));
    await flush();
    await tick(100);
    await run(() => env.server.releaseOne(0));
    await flush();
    await tick(100);
    expect(spy).toHaveBeenCalledTimes(1);
    await tick(3_799);
    expect(spy).toHaveBeenCalledTimes(1);
    await tick(1);
    expect(spy).toHaveBeenCalledTimes(2);

    // Последний файл пачки обновляет всё сразу и снимает таймер.
    await run(() => env.server.releaseOne(0));
    await flush();
    expect(env.view().items.every((item) => item.status === 'done')).toBe(true);
    expect(spy).toHaveBeenCalledTimes(3);
    expect(spy).toHaveBeenLastCalledWith({ queryKey: ['drive'] });
    await tick(5_000);
    expect(spy).toHaveBeenCalledTimes(3);
  });

  it('пачка встала на паузу после обновления списка — когда очередь опустела, перечитываем всё', async () => {
    const env = await open('acc-1');
    const spy = vi.spyOn(env.queryClient, 'invalidateQueries');
    env.server.holdChunks = true;
    await run(() =>
      env.uploads.addFiles(
        ['1.bin', '2.bin', '3.bin'].map((name) => ({
          file: makeFile(name, bytesOf(10)),
          folder: '',
        })),
        null,
      ),
    );
    await run(() => env.server.releaseOne(0));
    await flush();
    await tick(4_000);
    expect(spy).toHaveBeenCalledTimes(1);
    expect(spy.mock.calls[0]?.[0]).not.toHaveProperty('queryKey');

    const running = env.view().items.filter((item) => item.status === 'uploading');
    expect(running).toHaveLength(2);
    await run(() => {
      for (const item of running) env.view().pause(item.key);
    });
    expect(spy).toHaveBeenCalledTimes(2);
    expect(spy).toHaveBeenLastCalledWith({ queryKey: ['drive'] });
  });

  it('повтор POST после обрыва шлёт тот же id и не создаёт вторую загрузку', async () => {
    const env = await open('acc-1');
    env.server.postFaults.push({ network: true });
    await run(() =>
      env.uploads.addFiles([{ file: makeFile('a.bin', bytesOf(10)), folder: '' }], null),
    );
    await tick(1_500);
    await flush();
    expect(env.server.posts).toHaveLength(2);
    expect(typeof env.server.posts[0]?.id).toBe('string');
    expect(env.server.posts[1]?.id).toBe(env.server.posts[0]?.id);
    expect(env.server.uploads.size).toBe(1);
  });
});
