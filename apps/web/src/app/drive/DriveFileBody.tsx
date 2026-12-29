/**
 * «Диск» (DRIVE-001): содержимое файла — картинка, видео, звук, PDF, текст и «без просмотра».
 * Одинаково показывается и в просмотре поверх списка, и на странице гостя:
 * откуда брать адреса, говорит `DriveSource`, а оформление задаёт свойство `look`.
 */
import { DotIcon, Note, WIDE, useMedia } from '@qubite/ui';
import { useEffect, useState, type ReactNode, type Ref, type SyntheticEvent } from 'react';
import { androidApp } from '../android';
import type { DriveItem, DriveSource } from './api';
import { KIND_ICON, kindOf, sizeText } from './model';

/** Текст больше этого показываем как обычный файл, чтобы не грузить память. */
const TEXT_LIMIT = 1024 * 1024;
/** Форматы, которые браузер показывает сам; остальные картинки — через большую картинку с сервера. */
const SAFE_IMAGE = new Set(['image/png', 'image/jpeg', 'image/gif', 'image/webp', 'image/avif']);

/** Где показан файл: поверх списка у хозяина или на странице гостя. От этого — классы и рамка. */
export type DriveFileLook = 'viewer' | 'shared';

/** Большая картинка, если она есть, иначе маленькая; `null` — картинки ещё нет. */
function pictureOf(item: DriveItem, source: DriveSource): string | null {
  if (item.preview !== 'ready') return null;
  return source.picture(item, true) ?? source.picture(item);
}

/**
 * Что показать у картинки: сам файл (его покажет браузер), картинку с сервера или ждать.
 * Нужна и просмотру — для предзагрузки соседних картинок.
 */
// eslint-disable-next-line react-refresh/only-export-components -- функция адреса нужна просмотру.
export function imageOf(
  item: DriveItem,
  source: DriveSource,
): { src: string | null; waiting: boolean } {
  const mime = item.mime.split(';')[0]?.trim().toLowerCase() ?? '';
  const picture = pictureOf(item, source);
  if (!item.large && SAFE_IMAGE.has(mime)) return { src: source.content(item), waiting: false };
  return { src: picture, waiting: picture === null && item.preview === 'wait' };
}

export interface DriveFileBodyProps {
  item: DriveItem;
  source: DriveSource;
  /** `viewer` — просмотр поверх списка, `shared` — страница гостя. По умолчанию `viewer`. */
  look?: DriveFileLook;
  /** Картинка: ссылка для приближения в просмотре. */
  imageRef?: Ref<HTMLImageElement>;
  /** Картинка загрузилась: просмотру нужны её настоящие размеры. */
  onImageLoad?: (event: SyntheticEvent<HTMLImageElement>) => void;
  /** Видео и звук: элемент, чтобы остановить звук при перелистывании. */
  mediaRef?: (element: HTMLMediaElement | null) => void;
}

/** Содержимое файла без рамки и панелей — общее для просмотра и страницы гостя. */
export function DriveFileBody({
  item,
  source,
  look = 'viewer',
  imageRef,
  onImageLoad,
  mediaRef,
}: DriveFileBodyProps) {
  const kind = kindOf(item);
  const textMode = kind === 'text' && item.size <= TEXT_LIMIT;
  const wide = useMedia(WIDE);
  const app = androidApp();
  const framePdf = wide && app === undefined;
  const p = look === 'shared' ? 'drive-shared' : 'drive-viewer';
  const contentUrl = source.content(item);

  const [broken, setBroken] = useState<string | null>(null);
  const [loaded, setLoaded] = useState<{
    id: string;
    state: 'ready' | 'error';
    body: string;
  }>({ id: '', state: 'ready', body: '' });

  /* Текст до 1 МБ читаем сами; больше — показываем как обычный файл. */
  useEffect(() => {
    if (!textMode) return;
    const controller = new AbortController();
    const id = item.id;
    fetch(contentUrl, { signal: controller.signal })
      .then(async (response) => {
        if (!response.ok) throw new Error(String(response.status));
        return response.text();
      })
      .then((body) => {
        if (!controller.signal.aborted) setLoaded({ id, state: 'ready', body });
      })
      .catch(() => {
        if (!controller.signal.aborted) setLoaded({ id, state: 'error', body: '' });
      });
    return () => controller.abort();
  }, [contentUrl, item.id, textMode]);

  /** На странице гостя файл лежит в своей сетке, в просмотре сетку даёт сам просмотр. */
  const box = (content: ReactNode) =>
    look === 'shared' ? <div className="drive-shared-file">{content}</div> : content;

  const wait = (content: ReactNode, status = false) => (
    <div className={`${p}-wait`} role={status ? 'status' : undefined}>
      {content}
    </div>
  );

  if (kind === 'image') {
    const { src, waiting } = imageOf(item, source);
    if (src && broken !== src) {
      return box(
        <img
          ref={imageRef}
          className={`${p}-image`}
          src={src}
          alt={item.name}
          draggable={false}
          onLoad={onImageLoad}
          onError={() => setBroken(src)}
        />,
      );
    }
    if (waiting) {
      return wait(
        <>
          <DotIcon name="image" size={64} />
          <p>Готовится картинка</p>
        </>,
        true,
      );
    }
    if (src) {
      return wait(<Note tone="bad">Не удалось открыть картинку. Скачайте файл.</Note>);
    }
    // Картинки нет и она не готовится (например, HEIC с ошибкой) — показываем как обычный файл.
  } else if (kind === 'pdf') {
    if (framePdf) {
      return box(<iframe className={`${p}-pdf`} src={contentUrl} title={item.name} />);
    }
    const picture = pictureOf(item, source);
    const page = (
      <div className={`${p}-pdf-page`}>
        {picture ? (
          <img src={picture} alt="Первая страница" draggable={false} />
        ) : item.preview === 'wait' ? (
          wait(<p>Готовится картинка</p>, true)
        ) : (
          wait(
            <>
              <DotIcon name={KIND_ICON.pdf} size={64} />
              <p>Первая страница не готова</p>
            </>,
          )
        )}
      </div>
    );
    const open = (
      <a
        className={look === 'viewer' ? 'q-btn drive-viewer-open' : 'q-btn'}
        href={contentUrl}
        target="_blank"
        rel="noreferrer"
        onClick={(event) => {
          if (!app?.openFile) return;
          event.preventDefault();
          app.openFile(contentUrl, item.name, 'application/pdf');
        }}
      >
        <span className="q-dot" aria-hidden="true" />
        Открыть
      </a>
    );
    return look === 'viewer' ? (
      <div className="drive-viewer-pdf-phone">
        {page}
        {open}
      </div>
    ) : (
      box(
        <>
          {page}
          {open}
        </>,
      )
    );
  } else if (kind === 'video') {
    const src = item.light === 'ready' ? source.light(item) : contentUrl;
    const player = (
      <video
        ref={mediaRef}
        className={`${p}-video`}
        src={src}
        controls
        playsInline
        preload="metadata"
      />
    );
    const note =
      item.light === 'wait' ? (
        <p
          className={look === 'shared' ? 'drive-shared-caption' : 'drive-viewer-note'}
          role="status"
        >
          Готовится копия для браузера
        </p>
      ) : null;
    return box(
      <>
        {player}
        {note}
      </>,
    );
  } else if (kind === 'audio') {
    return box(
      <div className={`${p}-audio`}>
        <DotIcon name="mic" size={64} />
        <audio ref={mediaRef} src={contentUrl} controls preload="metadata" />
      </div>,
    );
  } else if (textMode) {
    const state = loaded.id === item.id ? loaded.state : 'loading';
    if (state === 'ready') {
      return loaded.body.trim() === ''
        ? wait(<p>Файл пустой</p>, true)
        : box(<pre className={`${p}-text`}>{loaded.body}</pre>);
    }
    if (state === 'error') {
      return wait(<Note tone="bad">Не удалось открыть текст. Скачайте файл.</Note>);
    }
    return wait(<p>Открываю текст…</p>, true);
  }

  // У гостя имя, размер и «Скачать» уже стоят над файлом: повторять их незачем.
  const thumb = source.picture(item, false);
  const preview =
    thumb && broken !== thumb ? (
      <img
        className={`${p}-other-preview`}
        src={thumb}
        alt={`Превью: ${item.name}`}
        draggable={false}
        onError={() => setBroken(thumb)}
      />
    ) : (
      <DotIcon name={KIND_ICON[kind]} size={64} />
    );

  if (look === 'shared') {
    return (
      <div className="drive-shared-other">
        {preview}
        <p>Такой файл здесь не открыть — скачайте его</p>
      </div>
    );
  }
  return (
    <div className="drive-viewer-other">
      {preview}
      <p className="drive-viewer-other-name">{item.name}</p>
      <p className="drive-viewer-other-size">{sizeText(item.size)}</p>
      <a className="q-btn q-fill" href={source.content(item, true)} download={item.name}>
        <span className="q-dot" aria-hidden="true" />
        Скачать
      </a>
    </div>
  );
}
