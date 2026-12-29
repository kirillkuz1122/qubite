import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { DriveItem, DriveSource } from './api';
import { DriveFileBody, imageOf } from './DriveFileBody';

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

const source: DriveSource = {
  content: (item, download) => `/content/${item.id}${download ? '?download=true' : ''}`,
  picture: (item, large = false) =>
    item.preview === 'ready' && (!large || item.large)
      ? `/picture/${item.id}${large ? '?large=true' : ''}`
      : null,
  light: (item) => `/light/${item.id}`,
  archive: () => '/archive',
};

/** Ширина экрана: ПК — true, телефон — false. */
function screenWidth(wide: boolean) {
  vi.stubGlobal('matchMedia', (query: string) => ({
    matches: wide && query.includes('min-width: 900px'),
    addEventListener: vi.fn(),
    removeEventListener: vi.fn(),
  }));
}

afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
});

describe('тело файла (DriveFileBody)', () => {
  it('обычная картинка берёт сам файл, большая — картинку с сервера или ждёт', () => {
    const photo = file({ id: 'p', name: 'Фото.jpg', mime: 'image/jpeg', preview: 'ready' });
    expect(imageOf(photo, source)).toEqual({ src: '/content/p', waiting: false });
    const heic = file({
      id: 'h',
      name: 'Снимок.heic',
      mime: 'image/heic',
      preview: 'ready',
      large: true,
    });
    expect(imageOf(heic, source)).toEqual({ src: '/picture/h?large=true', waiting: false });
    const wait = file({ id: 'w', name: 'Ждём.heic', mime: 'image/heic', preview: 'wait' });
    expect(imageOf(wait, source)).toEqual({ src: null, waiting: true });
  });

  it('картинка в просмотре: класс, ссылка и события приближения; ошибка — понятный текст', () => {
    const photo = file({ id: 'p', name: 'Фото.jpg', mime: 'image/jpeg', preview: 'ready' });
    const ref = { current: null as HTMLImageElement | null };
    const onLoad = vi.fn();
    render(<DriveFileBody item={photo} source={source} imageRef={ref} onImageLoad={onLoad} />);
    const img = document.querySelector('img.drive-viewer-image');
    expect(img).not.toBeNull();
    expect(img).toHaveAttribute('src', '/content/p');
    expect(img).toHaveAttribute('alt', 'Фото.jpg');
    expect(ref.current).toBe(img);
    expect(document.querySelector('.drive-shared-file')).toBeNull();
    fireEvent.load(img!);
    expect(onLoad).toHaveBeenCalledTimes(1);

    fireEvent.error(img!);
    expect(screen.getByText('Не удалось открыть картинку. Скачайте файл.')).toBeInTheDocument();
    expect(document.querySelector('img.drive-viewer-image')).toBeNull();
  });

  it('ожидание картинки HEIC и картинка без превью', () => {
    const wait = file({ id: 'w', name: 'Ждём.heic', mime: 'image/heic', preview: 'wait' });
    const view = render(<DriveFileBody item={wait} source={source} />);
    expect(screen.getByRole('status')).toHaveTextContent('Готовится картинка');
    expect(document.querySelector('.drive-viewer-wait')).not.toBeNull();

    const none = file({ id: 'n', name: 'Битая.heic', mime: 'image/heic', preview: 'error' });
    view.rerender(<DriveFileBody item={none} source={source} />);
    expect(document.querySelector('.drive-viewer-other-name')).toHaveTextContent('Битая.heic');
  });

  it('видео: лёгкая копия, исходник с подсказкой у гостя и ссылка на элемент', () => {
    const ready = file({
      id: 'v1',
      name: 'Готовое.webm',
      mime: 'video/webm',
      light: 'ready',
      size: 7500,
    });
    const media = vi.fn();
    const view = render(<DriveFileBody item={ready} source={source} mediaRef={media} />);
    let video = document.querySelector('video.drive-viewer-video');
    expect(video).toHaveAttribute('src', '/light/v1');
    expect(video).toHaveAttribute('controls');
    expect(media).toHaveBeenLastCalledWith(video);
    expect(screen.queryByText('Готовится копия для браузера')).toBeNull();

    const waiting = file({
      id: 'v2',
      name: 'Ждёт.webm',
      mime: 'video/webm',
      light: 'wait',
      size: 7500,
    });
    view.rerender(<DriveFileBody item={waiting} source={source} look="shared" />);
    video = document.querySelector('video.drive-shared-video');
    expect(video).toHaveAttribute('src', '/content/v2');
    expect(document.querySelector('.drive-shared-file')).not.toBeNull();
    expect(document.querySelector('.drive-shared-caption')).toHaveTextContent(
      'Готовится копия для браузера',
    );

    const waitViewer = file({ id: 'v3', name: 'Ждёт.webm', mime: 'video/webm', light: 'wait' });
    view.rerender(<DriveFileBody item={waitViewer} source={source} />);
    expect(document.querySelector('.drive-viewer-video')).toBeInTheDocument();
    expect(document.querySelector('.drive-viewer-note')).toHaveTextContent(
      'Готовится копия для браузера',
    );
  });

  it('звук — родной плеер со значком и ссылкой на элемент', () => {
    const audio = file({ id: 'a1', name: 'Голос.wav', mime: 'audio/wav', size: 5000 });
    const media = vi.fn();
    render(<DriveFileBody item={audio} source={source} mediaRef={media} />);
    const player = document.querySelector('.drive-viewer-audio audio');
    expect(player).not.toBeNull();
    expect(player).toHaveAttribute('src', '/content/a1');
    expect(player).toHaveAttribute('controls');
    expect(media).toHaveBeenLastCalledWith(player);
  });

  it('у гостя звук лежит внутри рамки страницы, как остальные виды', () => {
    const audio = file({ id: 'a2', name: 'Голос.wav', mime: 'audio/wav', size: 5000 });
    const view = render(<DriveFileBody item={audio} source={source} look="shared" />);
    const wrapper = document.querySelector('.drive-shared-file');
    expect(wrapper).not.toBeNull();
    expect(wrapper?.querySelector('audio')).toHaveAttribute('src', '/content/a2');
    expect(view.container.querySelector('.drive-viewer-audio')).toBeNull();
  });

  it('PDF на ПК — в рамке, а на телефоне — первая страница и «Открыть»', () => {
    const pdf = file({
      id: 'p1',
      name: 'Учебник.pdf',
      mime: 'application/pdf',
      preview: 'ready',
      large: true,
      size: 8000,
    });
    screenWidth(true);
    const view = render(<DriveFileBody item={pdf} source={source} />);
    const frame = document.querySelector('iframe.drive-viewer-pdf');
    expect(frame).toHaveAttribute('src', '/content/p1');
    expect(frame).toHaveAttribute('title', 'Учебник.pdf');

    screenWidth(false);
    view.rerender(<DriveFileBody item={pdf} source={source} />);
    expect(document.querySelector('iframe')).toBeNull();
    expect(document.querySelector('.drive-viewer-pdf-phone')).not.toBeNull();
    expect(screen.getByRole('img', { name: 'Первая страница' })).toHaveAttribute(
      'src',
      '/picture/p1?large=true',
    );
    const open = screen.getByRole('link', { name: 'Открыть' });
    expect(open).toHaveAttribute('href', '/content/p1');
    expect(open).toHaveAttribute('target', '_blank');
  });

  it('PDF на телефоне без первой страницы: значок, «Первая страница не готова», «Открыть»', () => {
    screenWidth(false);
    const pdf = file({ id: 'p2', name: 'Скан.pdf', mime: 'application/pdf', preview: 'error' });
    const view = render(<DriveFileBody item={pdf} source={source} look="shared" />);
    expect(document.querySelector('.drive-shared-file')).not.toBeNull();
    expect(document.querySelector('.drive-shared-pdf-page')).not.toBeNull();
    expect(screen.getByText('Первая страница не готова')).toBeInTheDocument();
    expect(screen.getByRole('link', { name: 'Открыть' })).toHaveAttribute('href', '/content/p2');

    view.rerender(<DriveFileBody item={pdf} source={source} />);
    expect(document.querySelector('.drive-viewer-pdf-phone')).not.toBeNull();
    expect(screen.getByText('Первая страница не готова')).toBeInTheDocument();
    expect(screen.getByRole('link', { name: 'Открыть' })).toHaveClass('drive-viewer-open');

    const waiting = { ...pdf, preview: 'wait' as const };
    view.rerender(<DriveFileBody item={waiting} source={source} />);
    expect(screen.getByRole('status')).toHaveTextContent('Готовится картинка');
    expect(screen.queryByText('Первая страница не готова')).toBeNull();
  });

  it('PDF в приложении даже на широком экране — картинкой и «Открыть»', () => {
    screenWidth(true);
    const openFile = vi.fn();
    vi.stubGlobal('QubiteAndroid', { version: () => '1.0', openFile });
    const pdf = file({
      id: 'p3',
      name: 'Учебник.pdf',
      mime: 'application/pdf',
      preview: 'ready',
      large: true,
    });
    render(<DriveFileBody item={pdf} source={source} />);
    expect(document.querySelector('iframe')).toBeNull();
    expect(document.querySelector('.drive-viewer-pdf-phone')).not.toBeNull();
    const open = screen.getByRole('link', { name: 'Открыть' });
    expect(open).toBeInTheDocument();
    fireEvent.click(open);
    expect(openFile).toHaveBeenCalledWith('/content/p3', 'Учебник.pdf', 'application/pdf');
  });

  it('текст до 1 МБ читает и показывает; пустой, ошибка и ожидание — простые слова', async () => {
    const fetchMock = vi.fn().mockResolvedValue({ ok: true, text: async () => 'Привет, Диск!' });
    vi.stubGlobal('fetch', fetchMock);
    const note = file({ id: 't1', name: 'заметка.txt', mime: 'text/plain', size: 40 });
    const view = render(<DriveFileBody item={note} source={source} />);
    expect(screen.getByRole('status')).toHaveTextContent('Открываю текст…');
    expect(await screen.findByText('Привет, Диск!')).toBeInTheDocument();
    expect(fetchMock).toHaveBeenCalledWith('/content/t1', expect.anything());
    expect(document.querySelector('pre.drive-viewer-text')).not.toBeNull();

    const sharedNote = file({ id: 't2', name: 'заметка.txt', mime: 'text/plain', size: 40 });
    view.rerender(<DriveFileBody item={sharedNote} source={source} look="shared" />);
    expect(await screen.findByText('Привет, Диск!')).toBeInTheDocument();
    expect(document.querySelector('.drive-shared-file pre.drive-shared-text')).not.toBeNull();
  });

  it('пустой текст и ошибка чтения текста', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: true, text: async () => '  \n' }));
    const note = file({ id: 'e1', name: 'Пусто.txt', mime: 'text/plain', size: 0 });
    const view = render(<DriveFileBody item={note} source={source} />);
    expect(await screen.findByText('Файл пустой')).toBeInTheDocument();

    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new Error('offline')));
    const broken = file({ id: 'e2', name: 'Сбой.txt', mime: 'text/plain', size: 30 });
    view.rerender(<DriveFileBody item={broken} source={source} />);
    expect(await screen.findByText('Не удалось открыть текст. Скачайте файл.')).toBeInTheDocument();
  });

  it('текст больше 1 МБ не читает, а показывает как обычный файл', () => {
    const fetchMock = vi.fn();
    vi.stubGlobal('fetch', fetchMock);
    const big = file({
      id: 'b1',
      name: 'книга.txt',
      mime: 'text/plain',
      size: 2 * 1024 * 1024,
    });
    render(<DriveFileBody item={big} source={source} />);
    expect(fetchMock).not.toHaveBeenCalled();
    expect(document.querySelector('pre')).toBeNull();
    expect(document.querySelector('.drive-viewer-other-name')).toHaveTextContent('книга.txt');
  });

  it('файл без просмотра: значок, имя, размер и «Скачать»', () => {
    const zip = file({
      id: 'z1',
      name: 'архив.zip',
      mime: 'application/zip',
      size: 12 * 1024 * 1024,
    });
    const view = render(<DriveFileBody item={zip} source={source} />);
    expect(document.querySelector('.drive-viewer-other')).not.toBeNull();
    expect(document.querySelector('.drive-viewer-other-name')).toHaveTextContent('архив.zip');
    expect(screen.getByText('12 МБ')).toBeInTheDocument();
    const link = screen.getByRole('link', { name: 'Скачать' });
    expect(link).toHaveAttribute('href', '/content/z1?download=true');
    expect(link).toHaveAttribute('download', 'архив.zip');

    // У гостя имя, размер и «Скачать» стоят в шапке страницы — тело их не повторяет.
    view.rerender(<DriveFileBody item={zip} source={source} look="shared" />);
    expect(document.querySelector('.drive-shared-other')).toHaveTextContent(
      'Такой файл здесь не открыть — скачайте его',
    );
    expect(screen.queryByText('архив.zip')).toBeNull();
    expect(screen.queryByRole('link', { name: 'Скачать' })).toBeNull();

    view.rerender(<DriveFileBody item={zip} source={source} />);
    expect(screen.getByRole('link', { name: 'Скачать' }).className).toContain('q-fill');
  });

  it('документ без полного просмотра (Word, архив) показывает сжатое превью и откатывается к значку при ошибке', () => {
    const docx = file({
      id: 'd1',
      name: 'Отчёт.docx',
      mime: 'application/vnd.openxmlformats-officedocument.wordprocessingml.document',
      size: 48_000,
      preview: 'ready',
    });
    const view = render(<DriveFileBody item={docx} source={source} />);
    const img = document.querySelector('img.drive-viewer-other-preview');
    expect(img).not.toBeNull();
    expect(img).toHaveAttribute('src', '/picture/d1');
    expect(screen.getByRole('link', { name: 'Скачать' })).toBeInTheDocument();

    fireEvent.error(img!);
    expect(document.querySelector('img.drive-viewer-other-preview')).toBeNull();
    expect(document.querySelector('.drive-viewer-other .q-ico')).not.toBeNull();

    view.rerender(<DriveFileBody item={{ ...docx, id: 'd2' }} source={source} look="shared" />);
    expect(document.querySelector('img.drive-shared-other-preview')).toHaveAttribute(
      'src',
      '/picture/d2',
    );
    expect(document.querySelector('.drive-shared-other')).toHaveTextContent(
      'Такой файл здесь не открыть — скачайте его',
    );
  });

  it('у гостя картинка и звук лежат в своих рамках страницы', () => {
    const photo = file({ id: 'g1', name: 'Фото.jpg', mime: 'image/jpeg', preview: 'ready' });
    const view = render(<DriveFileBody item={photo} source={source} look="shared" />);
    expect(document.querySelector('.drive-shared-file')).not.toBeNull();
    expect(document.querySelector('img.drive-shared-image')).toHaveAttribute('src', '/content/g1');
    expect(document.querySelector('.drive-viewer-image')).toBeNull();

    const audio = file({ id: 'g2', name: 'Голос.wav', mime: 'audio/wav' });
    view.rerender(<DriveFileBody item={audio} source={source} look="shared" />);
    expect(document.querySelector('.drive-shared-audio audio')).toHaveAttribute(
      'src',
      '/content/g2',
    );

    const wait = file({ id: 'g3', name: 'Ждём.heic', mime: 'image/heic', preview: 'wait' });
    view.rerender(<DriveFileBody item={wait} source={source} look="shared" />);
    expect(document.querySelector('.drive-shared-wait')).toHaveTextContent('Готовится картинка');
  });

  it('PDF гостя в рамке на ПК', () => {
    screenWidth(true);
    const pdf = file({
      id: 'g4',
      name: 'Документ.pdf',
      mime: 'application/pdf',
      preview: 'ready',
      large: true,
    });
    render(<DriveFileBody item={pdf} source={source} look="shared" />);
    expect(document.querySelector('.drive-shared-file iframe.drive-shared-pdf')).toHaveAttribute(
      'src',
      '/content/g4',
    );
  });
});
