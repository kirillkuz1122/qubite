import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { LookProvider, ToastHost } from '@qubite/ui';
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { DriveItem, DriveLink } from './api';
import { DriveShare } from './DriveShare';

const mocks = vi.hoisted(() => ({ GET: vi.fn(), POST: vi.fn(), DELETE: vi.fn() }));
vi.mock('../../api', () => ({
  api: { GET: mocks.GET, POST: mocks.POST, DELETE: mocks.DELETE },
}));

interface Reply<T> {
  data?: T;
  error?: { error: string; message: string };
  response: { ok: boolean; status: number };
}

const ok = <T,>(data: T, status = 200): Reply<T> => ({ data, response: { ok: true, status } });
const bad = (status: number, code: string, message: string): Reply<never> => ({
  error: { error: code, message },
  response: { ok: false, status },
});

const base: DriveItem = {
  id: 'item-1',
  kind: 'file',
  name: 'Фото.jpg',
  size: 1024,
  mime: 'image/jpeg',
  starred: false,
  modified_at: '2026-12-20T09:00:00Z',
  created_at: '2026-12-20T09:00:00Z',
  trashed_at: null,
  shared: false,
  preview: 'ready',
  large: false,
  light: 'none',
  width: null,
  height: null,
  duration_ms: null,
  taken_at: null,
};
const file = (over: Partial<DriveItem> = {}): DriveItem => ({ ...base, ...over });

const link = (over: Partial<DriveLink> = {}): DriveLink => ({
  id: 'link-1',
  item_id: 'item-1',
  kind: 'file',
  name: 'Фото.jpg',
  token: 'tok1',
  expires_at: '2027-01-03T12:00:00Z',
  has_password: true,
  opened: 2,
  downloads: 1,
  used_at: null,
  created_at: '2026-12-27T09:00:00Z',
  ...over,
});

/** Поле с адресом: оно есть, только когда буфер обмена недоступен. */
const BARE = 'Скопируйте ссылку отсюда';
const address = (token: string) => `${location.origin}/d/${token}`;
const day = (iso: string) =>
  new Date(iso).toLocaleDateString('ru', { day: 'numeric', month: 'long' });

function clipboard(writeText?: (text: string) => Promise<void>) {
  Object.defineProperty(navigator, 'clipboard', {
    configurable: true,
    value: writeText ? { writeText } : undefined,
  });
}

interface Server {
  links: DriveLink[];
  createFails: Reply<never> | 'network' | null;
  closeFails: Reply<never> | 'network' | null;
  seq: number;
  posts: {
    path: string;
    item: string;
    body: { days: number | null; password: string | null };
  }[];
  closed: string[];
}

let server: Server;

beforeEach(() => {
  server = { links: [], createFails: null, closeFails: null, seq: 0, posts: [], closed: [] };
  clipboard();
  mocks.GET.mockReset().mockImplementation(
    (path: string, init?: { params?: { query?: { item?: string } } }) => {
      if (path === '/api/auth/me') {
        return Promise.resolve(
          ok({ id: 'acc-1', email: 'a@b.c', display_name: 'Я', is_owner: true }),
        );
      }
      if (path === '/api/v1/drive/links') {
        const item = init?.params?.query?.item;
        return Promise.resolve(
          ok({
            items: server.links
              .filter((one) => !item || one.item_id === item)
              .map((one) => ({ ...one })),
          }),
        );
      }
      return Promise.resolve(bad(404, 'not_found', 'Нет такого адреса'));
    },
  );
  mocks.POST.mockReset().mockImplementation(
    (
      path: string,
      init: {
        params: { path: { id: string } };
        body: { days?: number | null; password?: string | null };
      },
    ) => {
      if (server.createFails === 'network') return Promise.reject(new Error('нет сети'));
      if (server.createFails) return Promise.resolve(server.createFails);
      const days = init.body.days ?? null;
      const password = init.body.password ?? null;
      server.posts.push({
        path,
        item: init.params.path.id,
        body: { days, password },
      });
      server.seq += 1;
      const created = link({
        id: `link-new-${server.seq}`,
        item_id: init.params.path.id,
        token: `new${server.seq}`,
        has_password: password !== null,
        expires_at: days === null ? null : '2027-01-10T12:00:00Z',
        opened: 0,
        downloads: 0,
      });
      server.links.unshift(created);
      return Promise.resolve(ok(created));
    },
  );
  mocks.DELETE.mockReset().mockImplementation(
    (path: string, init: { params: { path: { id: string } } }) => {
      if (server.closeFails === 'network') return Promise.reject(new Error('нет сети'));
      if (server.closeFails) return Promise.resolve(server.closeFails);
      const id = init.params.path.id;
      server.closed.push(id);
      server.links = server.links.filter((one) => one.id !== id);
      return Promise.resolve(ok(null, 204));
    },
  );
});

afterEach(() => {
  cleanup();
  Reflect.deleteProperty(navigator, 'clipboard');
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

function show(item: DriveItem | null) {
  const client = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  });
  const onClose = vi.fn();
  const view = render(
    <LookProvider>
      <QueryClientProvider client={client}>
        <ToastHost>
          <DriveShare item={item} onClose={onClose} />
        </ToastHost>
      </QueryClientProvider>
    </LookProvider>,
  );
  return { ...view, onClose, client };
}

describe('окно «Поделиться»', () => {
  it('item === null: окно закрыто и ничего не показывает', () => {
    const { container } = show(null);
    expect(screen.queryByRole('dialog')).toBeNull();
    expect(screen.queryByRole('button', { name: 'Сделать ссылку' })).toBeNull();
    expect(container).toBeEmptyDOMElement();
    expect(mocks.GET).not.toHaveBeenCalled();
    expect(mocks.POST).not.toHaveBeenCalled();
  });

  it('по умолчанию выбран срок «Неделя»; ссылка создаётся без пароля', async () => {
    show(file());
    expect(screen.getByRole('radio', { name: 'Неделя' })).toHaveAttribute('aria-checked', 'true');
    expect(screen.getByRole('radio', { name: 'День' })).toHaveAttribute('aria-checked', 'false');
    fireEvent.click(screen.getByRole('button', { name: 'Сделать ссылку' }));
    await waitFor(() => expect(server.posts).toHaveLength(1));
    expect(server.posts[0]).toEqual({
      path: '/api/v1/drive/items/{id}/links',
      item: 'item-1',
      body: { days: 7, password: null },
    });
    await screen.findByLabelText(BARE);
  });

  it('срок и пароль меняют запрос; короткий пароль не отправляется', async () => {
    show(file());
    fireEvent.click(screen.getByRole('radio', { name: 'Месяц' }));
    expect(screen.getByRole('radio', { name: 'Месяц' })).toHaveAttribute('aria-checked', 'true');
    expect(screen.getByRole('radio', { name: 'Неделя' })).toHaveAttribute('aria-checked', 'false');

    fireEvent.click(screen.getByRole('switch', { name: 'Пароль' }));
    expect(screen.getByRole('switch', { name: 'Пароль' })).toHaveAttribute('aria-checked', 'true');
    const pass = screen.getByLabelText('Пароль ссылки');
    expect(pass).toHaveAttribute('type', 'password');
    expect(pass).toHaveAttribute('autocomplete', 'off');

    fireEvent.change(pass, { target: { value: ' ab ' } });
    const make = screen.getByRole('button', { name: 'Сделать ссылку' });
    expect(make).toBeDisabled();
    fireEvent.click(make);
    expect(server.posts).toHaveLength(0);

    fireEvent.change(pass, { target: { value: ' 1234 ' } });
    expect(make).toBeEnabled();
    fireEvent.click(make);
    await waitFor(() => expect(server.posts).toHaveLength(1));
    expect(server.posts[0]!.body).toEqual({ days: 30, password: '1234' });

    // после создания пароль и переключатель сброшены
    await screen.findByLabelText(BARE);
    expect(screen.getByRole('switch', { name: 'Пароль' })).toHaveAttribute('aria-checked', 'false');
    expect(screen.queryByLabelText('Пароль ссылки')).toBeNull();

    fireEvent.click(screen.getByRole('radio', { name: 'Без срока' }));
    expect(screen.getByRole('radio', { name: 'Без срока' })).toHaveAttribute(
      'aria-checked',
      'true',
    );
    fireEvent.click(screen.getByRole('button', { name: 'Сделать ссылку' }));
    await waitFor(() => expect(server.posts).toHaveLength(2));
    expect(server.posts[1]!.body).toEqual({ days: null, password: null });

    fireEvent.click(screen.getByRole('radio', { name: 'День' }));
    fireEvent.click(screen.getByRole('button', { name: 'Сделать ссылку' }));
    await waitFor(() => expect(server.posts).toHaveLength(3));
    expect(server.posts[2]!.body).toEqual({ days: 1, password: null });
  });

  it('при смене файла форма сбрасывается: «Неделя», без пароля и прошлой ссылки', async () => {
    const client = new QueryClient({
      defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
    });
    const tree = (item: DriveItem) => (
      <LookProvider>
        <QueryClientProvider client={client}>
          <ToastHost>
            <DriveShare item={item} onClose={vi.fn()} />
          </ToastHost>
        </QueryClientProvider>
      </LookProvider>
    );
    const view = render(tree(file({ id: 'a' })));
    fireEvent.click(screen.getByRole('radio', { name: 'Месяц' }));
    fireEvent.click(screen.getByRole('switch', { name: 'Пароль' }));
    fireEvent.change(screen.getByLabelText('Пароль ссылки'), { target: { value: '1234' } });
    fireEvent.click(screen.getByRole('button', { name: 'Сделать ссылку' }));
    await screen.findByLabelText(BARE);

    view.rerender(tree(file({ id: 'b' })));
    expect(screen.getByRole('radio', { name: 'Неделя' })).toHaveAttribute('aria-checked', 'true');
    expect(screen.getByRole('switch', { name: 'Пароль' })).toHaveAttribute('aria-checked', 'false');
    expect(screen.queryByLabelText('Пароль ссылки')).toBeNull();
    expect(screen.queryByLabelText(BARE)).toBeNull();
  });

  it('после создания адрес сразу копируется и показывается «Ссылка скопирована»', async () => {
    const writeText = vi.fn().mockResolvedValue(undefined);
    clipboard(writeText);
    show(file());
    fireEvent.click(screen.getByRole('button', { name: 'Сделать ссылку' }));
    await waitFor(() => expect(writeText).toHaveBeenCalledWith(address('new1')));
    expect(await screen.findByText('Ссылка скопирована')).toBeInTheDocument();
    // Адрес не показан дважды: поля нет, а ссылка стоит в списке.
    expect(screen.queryByLabelText(BARE)).toBeNull();
    const list = await screen.findByRole('list', { name: 'Действующие ссылки' });
    expect(within(list).getByText('/d/new1')).toBeInTheDocument();
    expect(within(list).getByRole('button', { name: 'Скопировать' })).toBeEnabled();
  });

  it('без clipboard показывает поле с адресом и выделяет его; скопировалось кнопкой — поле уходит', async () => {
    show(file());
    fireEvent.click(screen.getByRole('button', { name: 'Сделать ссылку' }));
    expect(await screen.findByText('Скопируйте ссылку из поля')).toBeInTheDocument();
    const field = (await screen.findByLabelText(BARE)) as HTMLInputElement;
    expect(field).toHaveValue(address('new1'));
    expect(field.readOnly).toBe(true);
    // адрес выделен сразу при появлении поля
    expect(field.selectionStart).toBe(0);
    expect(field.selectionEnd).toBe(address('new1').length);

    field.setSelectionRange(0, 0);
    fireEvent.focus(field);
    expect(field.selectionStart).toBe(0);
    expect(field.selectionEnd).toBe(address('new1').length);

    const writeText = vi.fn().mockResolvedValue(undefined);
    clipboard(writeText);
    const list = await screen.findByRole('list', { name: 'Действующие ссылки' });
    fireEvent.click(within(list).getByRole('button', { name: 'Скопировать' }));
    await waitFor(() => expect(writeText).toHaveBeenCalledWith(address('new1')));
    expect(await screen.findByText('Ссылка скопирована')).toBeInTheDocument();
    // Скопировалось — поле больше не нужно.
    await waitFor(() => expect(screen.queryByLabelText(BARE)).toBeNull());
  });

  it('если clipboard отказал — поле с адресом и подсказка скопировать вручную', async () => {
    const writeText = vi.fn().mockRejectedValue(new Error('denied'));
    clipboard(writeText);
    show(file());
    fireEvent.click(screen.getByRole('button', { name: 'Сделать ссылку' }));
    expect(await screen.findByText('Скопируйте ссылку из поля')).toBeInTheDocument();
    expect(await screen.findByLabelText(BARE)).toHaveValue(address('new1'));
    expect(screen.queryByText('Ссылка скопирована')).toBeNull();
  });

  it('список действующих ссылок: срок, пароль, счётчики, «Скопировать» и «Отключить»', async () => {
    const writeText = vi.fn().mockResolvedValue(undefined);
    clipboard(writeText);
    server.links = [
      link({
        id: 'l1',
        token: 'abc123',
        expires_at: '2027-01-03T12:00:00Z',
        has_password: true,
        opened: 2,
        downloads: 1,
      }),
      link({
        id: 'l2',
        token: 'def456',
        expires_at: null,
        has_password: false,
        opened: 5,
        downloads: 0,
      }),
    ];
    show(file());
    const list = await screen.findByRole('list', { name: 'Действующие ссылки' });
    const rows = within(list).getAllByRole('listitem');
    expect(rows).toHaveLength(2);

    expect(within(rows[0]!).getByText('/d/abc123')).toHaveAttribute('title', address('abc123'));
    expect(rows[0]!.textContent).toContain(`до ${day('2027-01-03T12:00:00Z')}`);
    expect(rows[0]!.textContent).toContain('с паролем');
    expect(rows[0]!.textContent).toContain('открыли 2 · скачали 1');

    expect(within(rows[1]!).getByText('/d/def456')).toHaveAttribute('title', address('def456'));
    expect(rows[1]!.textContent).toContain('без срока');
    expect(rows[1]!.textContent).toContain('без пароля');
    expect(rows[1]!.textContent).toContain('открыли 5 · скачали 0');

    fireEvent.click(within(rows[1]!).getByRole('button', { name: 'Скопировать' }));
    await waitFor(() => expect(writeText).toHaveBeenCalledWith(address('def456')));
    expect(await screen.findByText('Ссылка скопирована')).toBeInTheDocument();

    fireEvent.click(within(rows[0]!).getByRole('button', { name: 'Отключить' }));
    await waitFor(() => expect(server.closed).toEqual(['l1']));
    expect(mocks.DELETE.mock.calls[0]![0]).toBe('/api/v1/drive/links/{id}');
    expect(mocks.DELETE.mock.calls[0]![1]).toEqual({ params: { path: { id: 'l1' } } });
    await waitFor(() => {
      const current = screen.getByRole('list', { name: 'Действующие ссылки' });
      expect(within(current).getAllByRole('listitem')).toHaveLength(1);
    });
    expect(screen.queryByText('/d/abc123')).toBeNull();
    expect(screen.getByText('/d/def456')).toBeInTheDocument();
  });

  it('отключили только что созданную ссылку — поле с мёртвым адресом пропадает', async () => {
    show(file());
    fireEvent.click(screen.getByRole('button', { name: 'Сделать ссылку' }));
    const field = await screen.findByLabelText(BARE);
    expect(field).toHaveValue(address('new1'));
    const list = await screen.findByRole('list', { name: 'Действующие ссылки' });
    fireEvent.click(within(list).getByRole('button', { name: 'Отключить' }));
    await waitFor(() => expect(screen.queryByLabelText(BARE)).toBeNull());
    expect(screen.getByText('Ссылок пока нет')).toBeInTheDocument();
  });

  it('пустой список — «Ссылок пока нет»', async () => {
    show(file());
    expect(await screen.findByText('Ссылок пока нет')).toBeInTheDocument();
  });

  it('ошибка создания показывается простым текстом', async () => {
    server.createFails = bad(400, 'too_many', 'У этого файла уже 20 ссылок');
    show(file());
    fireEvent.click(screen.getByRole('button', { name: 'Сделать ссылку' }));
    const note = await screen.findByRole('alert');
    expect(note).toHaveTextContent('У этого файла уже 20 ссылок');
    expect(screen.queryByLabelText(BARE)).toBeNull();
  });

  it('ошибка отключения показывается простым текстом, ссылка остаётся', async () => {
    server.links = [link({ id: 'l1', token: 'abc123' })];
    server.closeFails = bad(500, 'upstream', 'Сервер сейчас не отвечает. Попробуйте чуть позже');
    show(file());
    const list = await screen.findByRole('list', { name: 'Действующие ссылки' });
    fireEvent.click(within(list).getByRole('button', { name: 'Отключить' }));
    const note = await screen.findByRole('alert');
    expect(note).toHaveTextContent('Сервер сейчас не отвечает. Попробуйте чуть позже');
    expect(within(list).getByText('/d/abc123')).toBeInTheDocument();
    expect(server.closed).toEqual([]);
  });

  it('пока запросы идут, кнопки неактивны', async () => {
    const writeText = vi.fn().mockResolvedValue(undefined);
    clipboard(writeText);
    server.links = [link({ id: 'l1', token: 'abc123' })];

    let finishCreate!: (reply: Reply<DriveLink>) => void;
    const pendingCreate = new Promise<Reply<DriveLink>>((resolve) => {
      finishCreate = resolve;
    });
    mocks.POST.mockImplementationOnce(() => pendingCreate);
    show(file());
    const list = await screen.findByRole('list', { name: 'Действующие ссылки' });
    fireEvent.click(screen.getByRole('button', { name: 'Сделать ссылку' }));
    const make = screen.getByRole('button', { name: 'Сделать ссылку' });
    await waitFor(() => expect(make).toBeDisabled());
    expect(within(list).getByRole('button', { name: 'Отключить' })).toBeDisabled();
    expect(within(list).getByRole('button', { name: 'Скопировать' })).toBeDisabled();
    finishCreate(ok(link({ id: 'l2', token: 'new1', has_password: false, expires_at: null })));
    await waitFor(() => expect(make).toBeEnabled());

    let finishClose!: (reply: Reply<null>) => void;
    const pendingClose = new Promise<Reply<null>>((resolve) => {
      finishClose = resolve;
    });
    mocks.DELETE.mockImplementationOnce(() => pendingClose);
    const current = await screen.findByRole('list', { name: 'Действующие ссылки' });
    fireEvent.click(within(current).getByRole('button', { name: 'Отключить' }));
    const close = within(current).getByRole('button', { name: 'Отключить' });
    await waitFor(() => expect(close).toBeDisabled());
    expect(screen.getByRole('button', { name: 'Сделать ссылку' })).toBeDisabled();
    finishClose(ok(null, 204));
    await waitFor(() => expect(close).toBeEnabled());
  });
});
