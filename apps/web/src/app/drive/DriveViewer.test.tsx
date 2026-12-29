import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { useState, type ReactNode } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { DriveItem, DriveSource } from './api';
import { DriveViewer } from './DriveViewer';

function file(over: Partial<DriveItem> & { id: string; name: string }): DriveItem {
  return {
    kind: 'file',
    size: 1024,
    mime: 'application/octet-stream',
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
    ...over,
  };
}

const photo = (id: string, name: string, over: Partial<DriveItem> = {}) =>
  file({ id, name, mime: 'image/jpeg', size: 1000, preview: 'ready', ...over });

const source: DriveSource = {
  content: (item, download) => `/content/${item.id}${download ? '?download=true' : ''}`,
  picture: (item, large = false) =>
    item.preview === 'ready' && (!large || item.large)
      ? `/picture/${item.id}${large ? '?large=true' : ''}`
      : null,
  light: (item) => `/light/${item.id}`,
  archive: () => '/archive',
};

const noop = () => {};

/** Событие указателя: jsdom не умеет PointerEvent, поэтому поля кладём сами. */
function pointer(type: string, props: Record<string, unknown>) {
  const event = new Event(type, { bubbles: true, cancelable: true });
  const fields: Record<string, unknown> = {
    pointerId: 1,
    pointerType: 'touch',
    isPrimary: true,
    button: 0,
    clientX: 0,
    clientY: 0,
    ...props,
  };
  for (const [key, value] of Object.entries(fields)) {
    Object.defineProperty(event, key, { value });
  }
  return event;
}

function dispatch(
  target: Element | Document | Window,
  type: string,
  props: Record<string, unknown>,
) {
  fireEvent(target, pointer(type, props));
}

function tap(target: Element, x: number, y: number, pointerId = 1) {
  dispatch(target, 'pointerdown', { pointerId, clientX: x, clientY: y });
  dispatch(target, 'pointerup', { pointerId, clientX: x, clientY: y });
}

/** Листалка: `id` меняется по `onMove`, как это делает экран Диска. */
function Pager({
  items,
  source: src = source,
  start,
  onClose = noop,
  onMoved,
  actions,
}: {
  items: DriveItem[];
  source?: DriveSource;
  start?: string;
  onClose?: () => void;
  onMoved?: (id: string) => void;
  actions?: ReactNode;
}) {
  const [id, setId] = useState(start ?? items[0]!.id);
  return (
    <DriveViewer
      items={items}
      id={id}
      source={src}
      actions={actions}
      onMove={(next) => {
        onMoved?.(next);
        setId(next);
      }}
      onClose={onClose}
    />
  );
}

afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
  vi.useRealTimers();
  document.body.style.overflow = '';
});

describe('просмотр файла (DriveViewer)', () => {
  it('показывает картинку, имя, номер, скачивание, действия и заранее грузит соседей', () => {
    const created: string[] = [];
    class FakeImage {
      set src(value: string) {
        created.push(value);
      }
    }
    vi.stubGlobal('Image', FakeImage);
    const items = [photo('a', 'Фото 1.jpg'), photo('b', 'Фото 2.jpg'), photo('c', 'Фото 3.jpg')];
    render(
      <DriveViewer
        items={[file({ id: 'folder', name: 'Папка', kind: 'folder', mime: '', size: 0 }), ...items]}
        id="b"
        source={source}
        onMove={noop}
        onClose={noop}
        actions={<button type="button">Поделиться</button>}
      />,
    );
    const dialog = screen.getByRole('dialog', { name: 'Фото 2.jpg' });
    expect(dialog).toHaveAttribute('aria-modal', 'true');
    const picture = screen.getByRole('img', { name: 'Фото 2.jpg' });
    expect(picture).toHaveAttribute('src', '/content/b');
    expect(screen.getByText('2 из 3')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Закрыть' })).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Поделиться' })).toBeInTheDocument();
    const download = screen.getByRole('link', { name: 'Скачать' });
    expect(download).toHaveAttribute('href', '/content/b?download=true');
    expect(download).toHaveAttribute('download', 'Фото 2.jpg');
    expect(created).toEqual(['/content/a', '/content/c']);
  });

  it('у HEIC показывает большую картинку, а пока её нет — «Готовится картинка»', () => {
    const ready = file({
      id: 'heic',
      name: 'Снимок.heic',
      mime: 'image/heic',
      preview: 'ready',
      large: true,
    });
    const waiting = file({
      id: 'wait',
      name: 'Ждём.heic',
      mime: 'image/heic',
      preview: 'wait',
    });
    const view = render(
      <DriveViewer items={[ready]} id="heic" source={source} onMove={noop} onClose={noop} />,
    );
    expect(screen.getByRole('img', { name: 'Снимок.heic' })).toHaveAttribute(
      'src',
      '/picture/heic?large=true',
    );
    view.rerender(
      <DriveViewer
        items={[ready, waiting]}
        id="wait"
        source={source}
        onMove={noop}
        onClose={noop}
      />,
    );
    expect(screen.queryByRole('img')).toBeNull();
    expect(screen.getByText('Готовится картинка')).toBeInTheDocument();
  });

  it('видео: готовая лёгкая копия, исходник с подсказкой и остановка при листании', () => {
    const pause = vi.spyOn(HTMLMediaElement.prototype, 'pause').mockImplementation(() => {});
    const ready = file({
      id: 'v1',
      name: 'Готовое.webm',
      mime: 'video/webm',
      light: 'ready',
      size: 7500,
    });
    const waiting = file({
      id: 'v2',
      name: 'Ждёт.webm',
      mime: 'video/webm',
      light: 'wait',
      size: 7500,
    });
    render(<Pager items={[ready, waiting]} start="v1" />);
    let video = document.querySelector('video');
    expect(video).not.toBeNull();
    expect(video).toHaveAttribute('src', '/light/v1');
    expect(video?.controls).toBe(true);
    expect(screen.queryByText('Готовится копия для браузера')).toBeNull();

    fireEvent.keyDown(document, { key: 'ArrowRight' });
    expect(screen.getByRole('dialog', { name: 'Ждёт.webm' })).toBeInTheDocument();
    video = document.querySelector('video');
    expect(video).toHaveAttribute('src', '/content/v2');
    expect(screen.getByText('Готовится копия для браузера')).toBeInTheDocument();
    expect(screen.getByText('2 из 2')).toBeInTheDocument();
    expect(pause).toHaveBeenCalled();
  });

  it('звук — родной аудиоплеер с самим файлом', () => {
    vi.spyOn(HTMLMediaElement.prototype, 'pause').mockImplementation(() => {});
    const audio = file({ id: 'a1', name: 'Голос.wav', mime: 'audio/wav', size: 5000 });
    render(<Pager items={[audio]} />);
    const player = document.querySelector('audio');
    expect(player).not.toBeNull();
    expect(player?.controls).toBe(true);
    expect(player).toHaveAttribute('src', '/content/a1');
    expect(screen.getByRole('dialog', { name: 'Голос.wav' })).toBeInTheDocument();
  });

  it('текст до 1 МБ читает и показывает моноширинным блоком', async () => {
    const fetchMock = vi.fn().mockResolvedValue({
      ok: true,
      text: async () => 'Привет, Диск!\nВторая строка',
    });
    vi.stubGlobal('fetch', fetchMock);
    const note = file({ id: 't1', name: 'заметка.txt', mime: 'text/plain', size: 40 });
    render(<Pager items={[note]} />);
    expect(await screen.findByText(/Привет, Диск!/)).toBeInTheDocument();
    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(fetchMock.mock.calls[0]?.[0]).toBe('/content/t1');
    expect(document.querySelector('pre.drive-viewer-text')).not.toBeNull();
  });

  it('текст больше 1 МБ не читает, а показывает как обычный файл', () => {
    const fetchMock = vi.fn();
    vi.stubGlobal('fetch', fetchMock);
    const big = file({
      id: 't2',
      name: 'книга.txt',
      mime: 'text/plain',
      size: 2 * 1024 * 1024,
    });
    render(<Pager items={[big]} />);
    expect(fetchMock).not.toHaveBeenCalled();
    expect(document.querySelector('pre')).toBeNull();
    expect(document.querySelector('.drive-viewer-other-name')).toHaveTextContent('книга.txt');
    expect(screen.getByText('2 МБ')).toBeInTheDocument();
  });

  it('если текст не открылся, говорит об этом простыми словами', async () => {
    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new Error('offline')));
    const note = file({ id: 't3', name: 'заметка.txt', mime: 'text/plain', size: 40 });
    render(<Pager items={[note]} />);
    expect(await screen.findByText('Не удалось открыть текст. Скачайте файл.')).toBeInTheDocument();
  });

  it('PDF на ПК — в рамке, на телефоне и в приложении — первая страница и «Открыть»', () => {
    const pdf = file({
      id: 'p1',
      name: 'Учебник.pdf',
      mime: 'application/pdf',
      preview: 'ready',
      large: true,
      size: 8000,
    });
    vi.stubGlobal('matchMedia', (query: string) => ({
      matches: query.includes('min-width: 900px'),
      addEventListener: vi.fn(),
      removeEventListener: vi.fn(),
    }));
    const view = render(<Pager items={[pdf]} />);
    const frame = document.querySelector('iframe.drive-viewer-pdf');
    expect(frame).not.toBeNull();
    expect(frame).toHaveAttribute('src', '/content/p1');
    expect(frame).toHaveAttribute('title', 'Учебник.pdf');
    expect(screen.queryByRole('link', { name: 'Открыть' })).toBeNull();

    view.unmount();
    vi.stubGlobal('matchMedia', () => ({
      matches: false,
      addEventListener: vi.fn(),
      removeEventListener: vi.fn(),
    }));
    render(<Pager items={[pdf]} />);
    expect(document.querySelector('iframe.drive-viewer-pdf')).toBeNull();
    expect(screen.getByRole('img', { name: 'Первая страница' })).toHaveAttribute(
      'src',
      '/picture/p1?large=true',
    );
    const open = screen.getByRole('link', { name: 'Открыть' });
    expect(open).toHaveAttribute('href', '/content/p1');
    expect(open).toHaveAttribute('target', '_blank');
  });

  it('PDF в приложении даже на широком экране — картинкой и «Открыть»', () => {
    const pdf = file({
      id: 'p2',
      name: 'Учебник.pdf',
      mime: 'application/pdf',
      preview: 'ready',
      large: true,
    });
    vi.stubGlobal('matchMedia', () => ({
      matches: true,
      addEventListener: vi.fn(),
      removeEventListener: vi.fn(),
    }));
    vi.stubGlobal('QubiteAndroid', { version: () => '1.0' });
    render(<Pager items={[pdf]} />);
    expect(document.querySelector('iframe.drive-viewer-pdf')).toBeNull();
    expect(screen.getByRole('img', { name: 'Первая страница' })).toBeInTheDocument();
    expect(screen.getByRole('link', { name: 'Открыть' })).toBeInTheDocument();
  });

  it('неизвестный файл — значок, имя, размер и «Скачать»', () => {
    const zip = file({
      id: 'z1',
      name: 'архив.zip',
      mime: 'application/zip',
      size: 12 * 1024 * 1024,
    });
    render(<Pager items={[zip]} />);
    expect(document.querySelector('.drive-viewer-other')).not.toBeNull();
    expect(document.querySelector('.drive-viewer-other-name')).toHaveTextContent('архив.zip');
    expect(screen.getByText('12 МБ')).toBeInTheDocument();
    const links = screen.getAllByRole('link', { name: 'Скачать' });
    expect(links).toHaveLength(2);
    expect(links[1]).toHaveAttribute('href', '/content/z1?download=true');
  });

  it('держит фокус внутри, закрывает Escape и возвращает фокус на карточку', () => {
    const root = document.createElement('div');
    root.id = 'root';
    document.body.append(root);
    document.body.style.overflow = 'auto';
    function Opener() {
      const [open, setOpen] = useState(false);
      return (
        <>
          <button type="button" onClick={() => setOpen(true)}>
            Открыть карточку
          </button>
          {open && (
            <DriveViewer
              items={[photo('a', 'Фото.jpg')]}
              id="a"
              source={source}
              onMove={noop}
              onClose={() => setOpen(false)}
              actions={<button type="button">Ещё</button>}
            />
          )}
        </>
      );
    }
    render(<Opener />);
    const trigger = screen.getByRole('button', { name: 'Открыть карточку' });
    trigger.focus();
    fireEvent.click(trigger);
    const dialog = screen.getByRole('dialog', { name: 'Фото.jpg' });
    expect(dialog).toHaveFocus();
    expect(document.body.style.overflow).toBe('hidden');
    expect(root.inert).toBe(true);

    fireEvent.keyDown(document, { key: 'Tab' });
    const close = screen.getByRole('button', { name: 'Закрыть' });
    expect(close).toHaveFocus();
    fireEvent.keyDown(document, { key: 'Tab', shiftKey: true });
    const more = screen.getByRole('button', { name: 'Ещё' });
    expect(more).toHaveFocus();
    fireEvent.keyDown(document, { key: 'Tab' });
    expect(close).toHaveFocus();

    fireEvent.keyDown(document, { key: 'Escape' });
    expect(screen.queryByRole('dialog')).toBeNull();
    expect(trigger).toHaveFocus();
    expect(document.body.style.overflow).toBe('auto');
    expect(root.inert).toBe(false);
    root.remove();
  });

  it('стрелки листают соседей и не уходят за края', () => {
    const items = [photo('a', 'Первый.jpg'), photo('b', 'Второй.jpg'), photo('c', 'Третий.jpg')];
    const moved = vi.fn();
    render(<Pager items={items} start="b" onMoved={moved} />);
    fireEvent.keyDown(document, { key: 'ArrowRight' });
    expect(moved).toHaveBeenLastCalledWith('c');
    expect(screen.getByRole('dialog', { name: 'Третий.jpg' })).toBeInTheDocument();
    fireEvent.keyDown(document, { key: 'ArrowRight' });
    expect(moved).toHaveBeenCalledTimes(1);
    fireEvent.keyDown(document, { key: 'ArrowLeft' });
    expect(moved).toHaveBeenLastCalledWith('b');
    fireEvent.keyDown(document, { key: 'ArrowLeft' });
    expect(moved).toHaveBeenLastCalledWith('a');
    fireEvent.keyDown(document, { key: 'ArrowLeft' });
    expect(moved).toHaveBeenCalledTimes(3);
  });

  it('свайп влево-вправо листает, а на приближенной картинке — не листает', () => {
    const items = [photo('a', 'Первый.jpg'), photo('b', 'Второй.jpg')];
    const moved = vi.fn();
    render(<Pager items={items} start="a" onMoved={moved} />);
    const stage = document.querySelector('.drive-viewer-stage')!;
    const slide = document.querySelector('.drive-viewer-slide')!;
    const picture = screen.getByRole('img', { name: 'Первый.jpg' });

    // приближаем двойным нажатием по центру экрана (1024×768 в jsdom)
    tap(picture, 512, 384);
    tap(picture, 512, 384);
    expect(picture.style.transform).toContain('scale(2.5000)');
    expect(stage).toHaveAttribute('data-zoomed', '1');

    dispatch(slide, 'pointerdown', { clientX: 800, clientY: 400 });
    dispatch(slide, 'pointermove', { clientX: 200, clientY: 400 });
    dispatch(slide, 'pointerup', { clientX: 200, clientY: 400 });
    expect(moved).not.toHaveBeenCalled();

    // сбрасываем приближение двойным нажатием и листаем тем же свайпом
    tap(picture, 512, 384);
    tap(picture, 512, 384);
    expect(picture.style.transform).toBe('');
    expect(stage).not.toHaveAttribute('data-zoomed');
    dispatch(slide, 'pointerdown', { clientX: 800, clientY: 400 });
    dispatch(slide, 'pointermove', { clientX: 200, clientY: 400 });
    dispatch(slide, 'pointerup', { clientX: 200, clientY: 400 });
    expect(moved).toHaveBeenCalledWith('b');
    expect(screen.getByRole('dialog', { name: 'Второй.jpg' })).toBeInTheDocument();
  });

  it('при листании новая картинка въезжает со стороны, противоположной свайпу', async () => {
    const items = [photo('a', 'Первый.jpg'), photo('b', 'Второй.jpg'), photo('c', 'Третий.jpg')];
    const offset = (el: Element) => {
      const match = /translate\((-?[\d.]+)px/.exec(el.getAttribute('style') ?? '');
      return match ? Number(match[1]) : 0;
    };
    const view = render(<Pager items={items} start="b" />);
    const slide = document.querySelector('.drive-viewer-slide')!;
    dispatch(slide, 'pointerdown', { pointerId: 7, clientX: 800, clientY: 400 });
    dispatch(slide, 'pointermove', { pointerId: 7, clientX: 500, clientY: 400 });
    dispatch(slide, 'pointermove', { pointerId: 7, clientX: 200, clientY: 400 });
    dispatch(slide, 'pointerup', { pointerId: 7, clientX: 200, clientY: 400 });
    expect(screen.getByRole('dialog', { name: 'Третий.jpg' })).toBeInTheDocument();
    // Следующая картинка въезжает справа (+ширина) и идёт к нулю без перелёта.
    await waitFor(() => expect(offset(slide)).toBeGreaterThan(0));
    expect(offset(slide)).toBeLessThan(1024);

    view.unmount();
    render(<Pager items={items} start="b" />);
    const prevSlide = document.querySelector('.drive-viewer-slide')!;
    dispatch(prevSlide, 'pointerdown', { pointerId: 8, clientX: 200, clientY: 400 });
    dispatch(prevSlide, 'pointermove', { pointerId: 8, clientX: 500, clientY: 400 });
    dispatch(prevSlide, 'pointermove', { pointerId: 8, clientX: 800, clientY: 400 });
    dispatch(prevSlide, 'pointerup', { pointerId: 8, clientX: 800, clientY: 400 });
    expect(screen.getByRole('dialog', { name: 'Первый.jpg' })).toBeInTheDocument();
    // Предыдущая въезжает слева (−ширина).
    await waitFor(() => expect(offset(prevSlide)).toBeLessThan(0));
    expect(offset(prevSlide)).toBeGreaterThan(-1024);
  });

  it('щипок двумя пальцами приближает картинку', () => {
    render(<Pager items={[photo('a', 'Фото.jpg')]} />);
    const stage = document.querySelector('.drive-viewer-stage')!;
    const picture = screen.getByRole('img', { name: 'Фото.jpg' });
    dispatch(picture, 'pointerdown', { pointerId: 1, clientX: 400, clientY: 384 });
    dispatch(picture, 'pointerdown', { pointerId: 2, clientX: 624, clientY: 384 });
    dispatch(picture, 'pointermove', { pointerId: 2, clientX: 736, clientY: 384 });
    expect(picture.style.transform).toContain('scale(1.5000)');
    expect(stage).toHaveAttribute('data-zoomed', '1');
    dispatch(picture, 'pointerup', { pointerId: 1, clientX: 400, clientY: 384 });
    dispatch(picture, 'pointerup', { pointerId: 2, clientX: 736, clientY: 384 });
  });

  it('перетаскивание приближенной картинки сдвигает её и не отрывает от краёв', () => {
    render(<Pager items={[photo('a', 'Фото.jpg')]} />);
    const picture = screen.getByRole('img', { name: 'Фото.jpg' });
    tap(picture, 512, 384);
    tap(picture, 512, 384);
    expect(picture.style.transform).toContain('scale(2.5000)');
    dispatch(picture, 'pointerdown', {
      pointerId: 3,
      pointerType: 'mouse',
      clientX: 500,
      clientY: 384,
    });
    dispatch(picture, 'pointermove', {
      pointerId: 3,
      pointerType: 'mouse',
      clientX: 590,
      clientY: 420,
    });
    expect(picture.style.transform).toContain('translate(90.00px, 36.00px)');
    // далеко за край — картинка упирается в границу экрана
    dispatch(picture, 'pointermove', {
      pointerId: 3,
      pointerType: 'mouse',
      clientX: 5000,
      clientY: 5000,
    });
    expect(picture.style.transform).toContain('translate(768.00px, 576.00px)');
    dispatch(picture, 'pointerup', {
      pointerId: 3,
      pointerType: 'mouse',
      clientX: 5000,
      clientY: 5000,
    });
  });

  it('свайп вниз закрывает, а рано отпущенный — возвращает', async () => {
    vi.stubGlobal('matchMedia', () => ({
      matches: true,
      addEventListener: vi.fn(),
      removeEventListener: vi.fn(),
    }));
    const moved = vi.fn();
    const close = vi.fn();
    const items = [photo('a', 'Фото.jpg'), photo('b', 'Второе.jpg')];
    const view = render(<Pager items={items} start="b" onMoved={moved} onClose={close} />);
    let slide = document.querySelector('.drive-viewer-slide')!;
    dispatch(slide, 'pointerdown', { pointerId: 4, clientX: 400, clientY: 200 });
    dispatch(slide, 'pointermove', { pointerId: 4, clientX: 400, clientY: 230 });
    dispatch(slide, 'pointerup', { pointerId: 4, clientX: 400, clientY: 230 });
    expect(close).not.toHaveBeenCalled();
    expect(moved).not.toHaveBeenCalled();

    // короткий быстрый мах (60 px за ~100 мс) — отпустил рано, просмотр возвращается
    slide = document.querySelector('.drive-viewer-slide')!;
    const down = performance.now();
    dispatch(slide, 'pointerdown', {
      pointerId: 5,
      clientX: 400,
      clientY: 200,
      timeStamp: down,
    });
    for (let i = 1; i <= 6; i++) {
      dispatch(slide, 'pointermove', {
        pointerId: 5,
        clientX: 400,
        clientY: 200 + i * 10,
        timeStamp: down + i * 16,
      });
    }
    dispatch(slide, 'pointerup', {
      pointerId: 5,
      clientX: 400,
      clientY: 260,
      timeStamp: down + 100,
    });
    expect(close).not.toHaveBeenCalled();

    slide = document.querySelector('.drive-viewer-slide')!;
    dispatch(slide, 'pointerdown', { pointerId: 6, clientX: 400, clientY: 200 });
    dispatch(slide, 'pointermove', { pointerId: 6, clientX: 400, clientY: 600 });
    dispatch(slide, 'pointerup', { pointerId: 6, clientX: 400, clientY: 600 });
    await waitFor(() => expect(close).toHaveBeenCalled());
    view.unmount();
  });

  it('свайп вниз закрывает видео и звук, а влево-вправо с видео не листает', async () => {
    vi.spyOn(HTMLMediaElement.prototype, 'pause').mockImplementation(() => {});
    const video = file({ id: 'v1', name: 'Кино.webm', mime: 'video/webm', light: 'none' });
    const other = photo('b', 'Второе.jpg');
    const moved = vi.fn();
    const close = vi.fn();
    const view = render(
      <Pager items={[video, other]} start="v1" onMoved={moved} onClose={close} />,
    );
    const player = document.querySelector('video')!;
    // У видео своя полоса перемотки: горизонтальный свайп с него не листает.
    dispatch(player, 'pointerdown', { pointerId: 21, clientX: 300, clientY: 300 });
    dispatch(player, 'pointermove', { pointerId: 21, clientX: 100, clientY: 300 });
    dispatch(player, 'pointerup', { pointerId: 21, clientX: 100, clientY: 300 });
    expect(moved).not.toHaveBeenCalled();
    // А вниз с видео просмотр закрывается.
    dispatch(player, 'pointerdown', { pointerId: 22, clientX: 180, clientY: 300 });
    dispatch(player, 'pointermove', { pointerId: 22, clientX: 180, clientY: 600 });
    dispatch(player, 'pointerup', { pointerId: 22, clientX: 180, clientY: 600 });
    await waitFor(() => expect(close).toHaveBeenCalledTimes(1));
    view.unmount();

    const closeAudio = vi.fn();
    render(
      <Pager
        items={[file({ id: 'a1', name: 'Голос.wav', mime: 'audio/wav' })]}
        onClose={closeAudio}
      />,
    );
    const audio = document.querySelector('audio')!;
    dispatch(audio, 'pointerdown', { pointerId: 23, clientX: 180, clientY: 300 });
    dispatch(audio, 'pointermove', { pointerId: 23, clientX: 180, clientY: 600 });
    dispatch(audio, 'pointerup', { pointerId: 23, clientX: 180, clientY: 600 });
    await waitFor(() => expect(closeAudio).toHaveBeenCalled());
  });

  it('рамка PDF на ПК не перехватывает свайп, а фон вокруг и страница PDF на телефоне — закрывают', async () => {
    const pdf = file({
      id: 'p1',
      name: 'Учебник.pdf',
      mime: 'application/pdf',
      preview: 'ready',
      large: true,
      size: 8000,
    });
    const wide = () => {
      vi.stubGlobal('matchMedia', (query: string) => ({
        matches: query.includes('min-width: 900px'),
        addEventListener: vi.fn(),
        removeEventListener: vi.fn(),
      }));
    };
    wide();
    const close = vi.fn();
    const view = render(<Pager items={[pdf]} onClose={close} />);
    const frame = document.querySelector('iframe.drive-viewer-pdf')!;
    // Касание на самой рамке — документу (прокрутка), окно остаётся.
    dispatch(frame, 'pointerdown', { pointerId: 31, clientX: 400, clientY: 300 });
    dispatch(frame, 'pointermove', { pointerId: 31, clientX: 400, clientY: 600 });
    dispatch(frame, 'pointerup', { pointerId: 31, clientX: 400, clientY: 600 });
    expect(close).not.toHaveBeenCalled();
    // Свободный фон вокруг рамки закрывает просмотр.
    const background = document.querySelector('.drive-viewer-body')!;
    dispatch(background, 'pointerdown', { pointerId: 32, clientX: 20, clientY: 200 });
    dispatch(background, 'pointermove', { pointerId: 32, clientX: 20, clientY: 500 });
    dispatch(background, 'pointerup', { pointerId: 32, clientX: 20, clientY: 500 });
    await waitFor(() => expect(close).toHaveBeenCalledTimes(1));
    view.unmount();

    // На телефоне PDF — первая страница картинкой: свайп по ней закрывает просмотр.
    vi.stubGlobal('matchMedia', () => ({
      matches: false,
      addEventListener: vi.fn(),
      removeEventListener: vi.fn(),
    }));
    const closePhone = vi.fn();
    render(<Pager items={[pdf]} onClose={closePhone} />);
    const pageImage = screen.getByRole('img', { name: 'Первая страница' });
    dispatch(pageImage, 'pointerdown', { pointerId: 33, clientX: 180, clientY: 300 });
    dispatch(pageImage, 'pointermove', { pointerId: 33, clientX: 180, clientY: 600 });
    dispatch(pageImage, 'pointerup', { pointerId: 33, clientX: 180, clientY: 600 });
    await waitFor(() => expect(closePhone).toHaveBeenCalled());
  });

  it('панель уходит через 3 секунды без движения на картинке и видео, касание возвращает', () => {
    vi.spyOn(HTMLMediaElement.prototype, 'pause').mockImplementation(() => {});
    vi.useFakeTimers();
    const view = render(<Pager items={[photo('a', 'Фото.jpg')]} />);
    let bar = document.querySelector('.drive-viewer-bar')!;
    expect(bar).not.toHaveAttribute('data-hidden');
    act(() => vi.advanceTimersByTime(3000));
    expect(bar).toHaveAttribute('data-hidden', '1');
    fireEvent.pointerDown(screen.getByRole('dialog'));
    expect(bar).not.toHaveAttribute('data-hidden');
    act(() => vi.advanceTimersByTime(3000));
    expect(bar).toHaveAttribute('data-hidden', '1');

    view.unmount();
    render(
      <Pager items={[file({ id: 'v', name: 'Видео.webm', mime: 'video/webm', light: 'none' })]} />,
    );
    bar = document.querySelector('.drive-viewer-bar')!;
    expect(bar).not.toHaveAttribute('data-hidden');
    act(() => vi.advanceTimersByTime(3000));
    expect(bar).toHaveAttribute('data-hidden', '1');
  });

  it('на тексте и прочем панель не прячется', () => {
    vi.useFakeTimers();
    const zip = file({ id: 'z', name: 'архив.zip', mime: 'application/zip' });
    render(<Pager items={[zip]} />);
    const bar = document.querySelector('.drive-viewer-bar')!;
    act(() => vi.advanceTimersByTime(10_000));
    expect(bar).not.toHaveAttribute('data-hidden');
  });

  it('панель прячется через 3 секунды, даже если фокус остался на её кнопке', () => {
    vi.useFakeTimers();
    render(<Pager items={[photo('a', 'Фото.jpg')]} actions={<button type="button">Ещё</button>} />);
    const bar = document.querySelector('.drive-viewer-bar')!;
    const more = screen.getByRole('button', { name: 'Ещё' });
    act(() => more.focus());
    expect(bar).not.toHaveAttribute('data-hidden');
    act(() => vi.advanceTimersByTime(3000));
    expect(bar).toHaveAttribute('data-hidden', '1');
  });

  it('пустой текстовый файл показывает «Файл пустой» вместо пустой плашки', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: true, text: async () => '  \n' }));
    const note = file({ id: 'empty', name: 'Пустой файл.txt', mime: 'text/plain', size: 0 });
    render(<Pager items={[note]} />);
    expect(await screen.findByText('Файл пустой')).toBeInTheDocument();
    expect(document.querySelector('pre.drive-viewer-text')).toBeNull();
  });

  it('предзагрузка соседа повторяется, когда его картинка готова', () => {
    const created: string[] = [];
    class FakeImage {
      set src(value: string) {
        created.push(value);
      }
    }
    vi.stubGlobal('Image', FakeImage);
    const first = photo('a', 'Фото.jpg');
    const waiting = file({
      id: 'heic',
      name: 'Снимок.heic',
      mime: 'image/heic',
      preview: 'wait',
      large: true,
    });
    const view = render(
      <DriveViewer items={[first, waiting]} id="a" source={source} onMove={noop} onClose={noop} />,
    );
    expect(created).toEqual([]);
    const ready = { ...waiting, preview: 'ready' as const };
    view.rerender(
      <DriveViewer items={[first, ready]} id="a" source={source} onMove={noop} onClose={noop} />,
    );
    expect(created).toEqual(['/picture/heic?large=true']);
  });
});
