/**
 * «Диск» (DRIVE-001): просмотр файла поверх списка — картинки, видео, звук, PDF, текст и прочее.
 * Приближение считает zoom.ts, листание и закрытие свайпом — движком swipe из @qubite/ui.
 */
import { MATERIAL, MASS, loop, project, rubber } from '@qubite/motion';
import { DotIcon, IconButton, settleSwipe, swipe, tabbable, useSpring } from '@qubite/ui';
import {
  useCallback,
  useEffect,
  useLayoutEffect,
  useRef,
  useState,
  type PointerEvent as ReactPointerEvent,
  type ReactNode,
  type SyntheticEvent,
} from 'react';
import { createPortal } from 'react-dom';
import type { DriveItem, DriveSource } from './api';
import { DriveFileBody, imageOf } from './DriveFileBody';
import { kindOf, type DriveKind } from './model';
import {
  ZOOM_RESET,
  clampView,
  doubleTap,
  fitInside,
  panBy,
  pinchZoom,
  wheelZoom,
  type ZoomFrame,
  type ZoomPoint,
  type ZoomState,
} from './zoom';
import './viewer.css';

/** Через сколько без движения прячется верхняя панель на картинке и видео. */
const BAR_HIDE_MS = 3_000;
/** Доля ширины и скорость, после которых свайп перелистывает. */
const FLIP_PART = 0.22;
const FLING = 500;
/** Доля высоты, после которой свайп вниз закрывает просмотр, и наименьший путь для броска. */
const CLOSE_PART = 0.2;
const CLOSE_MIN = 10;
/** Двойное касание: не дольше и не дальше этого. */
const TAP_MS = 350;
const TAP_PX = 24;
const MOVE_PX = 8;
const WHEEL_LINE = 16;
/** Касание на них не листает влево-вправо: у видео и звука свои полосы, у рамки PDF — прокрутка. */
const SWIPE_SIDE_OFF = 'video, audio, iframe, a, button, input, textarea, select';
/** Вниз с видео и звука закрыть можно, а рамка PDF, ссылки и поля остаются своими. */
const SWIPE_DOWN_OFF = 'iframe, a, button, input, textarea, select';
/** Лента без отскока: новая картинка въезжает сбоку и не перелетает центр. */
const SLIDE_FEEL = { mass: MASS.row, damping: 2 * Math.sqrt(MATERIAL.stiffness * MASS.row) };
const NATIVE_KEYS = 'video, audio, iframe, input, textarea, select, [contenteditable="true"]';

interface TrackedPointer {
  x: number;
  y: number;
  startX: number;
  startY: number;
  moved: boolean;
  started: number;
}

type Gesture =
  | { kind: 'pan'; id: number; base: ZoomState; x: number; y: number }
  | { kind: 'pinch'; ids: [number, number]; base: ZoomState; from: [ZoomPoint, ZoomPoint] };

/** На что встанет Tab: кнопки и ссылки плюс родные плееры и рамка PDF. */
function focusables(box: HTMLElement): HTMLElement[] {
  const all = tabbable(box);
  for (const el of box.querySelectorAll<HTMLElement>('video[controls], audio[controls], iframe')) {
    if (el.getClientRects().length > 0) all.push(el);
  }
  return all;
}

export interface DriveViewerProps {
  /** Соседи по папке в порядке списка. */
  items: DriveItem[];
  /** Какой файл открыт. */
  id: string;
  source: DriveSource;
  onMove: (id: string) => void;
  onClose: () => void;
  /** Кнопки хозяина справа вверху. */
  actions?: ReactNode;
}

/** Просмотр файла поверх списка: `/drive/{id}` у хозяина, `?file=` у гостя. */
export function DriveViewer({ items, id, source, onMove, onClose, actions }: DriveViewerProps) {
  const files = items.filter((one) => one.kind === 'file');
  const index = files.findIndex((one) => one.id === id);
  const item = index >= 0 ? files[index] : undefined;
  if (!item) return null;
  return (
    <Viewer
      item={item}
      index={index}
      files={files}
      source={source}
      onMove={onMove}
      onClose={onClose}
      actions={actions ?? null}
    />
  );
}

interface ViewerProps {
  item: DriveItem;
  index: number;
  files: DriveItem[];
  source: DriveSource;
  onMove: (id: string) => void;
  onClose: () => void;
  actions: ReactNode;
}

function Viewer({ item, index, files, source, onMove, onClose, actions }: ViewerProps) {
  const kind: DriveKind = kindOf(item);
  const prev = index > 0 ? (files[index - 1] ?? null) : null;
  const next = index < files.length - 1 ? (files[index + 1] ?? null) : null;

  const dialog = useRef<HTMLDivElement>(null);
  const bar = useRef<HTMLDivElement>(null);
  const stage = useRef<HTMLDivElement>(null);
  const slide = useRef<HTMLDivElement>(null);
  const img = useRef<HTMLImageElement>(null);
  const media = useRef<HTMLMediaElement | null>(null);
  const preloads = useRef<HTMLImageElement[]>([]);

  const zoom = useRef<ZoomState>(ZOOM_RESET);
  const natural = useRef({ width: 0, height: 0 });
  const pointers = useRef(new Map<number, TrackedPointer>());
  const gesture = useRef<Gesture | null>(null);
  const tap = useRef({ at: 0, x: 0, y: 0 });
  const off = useRef({ x: 0, p: 0 });
  const closing = useRef(false);
  const closed = useRef(false);
  const back = useRef<HTMLElement | null>(null);

  const hideTimer = useRef<number | undefined>(undefined);
  const barShownRef = useRef(true);
  const lastWake = useRef(0);
  const [barShown, setBarShown] = useState(true);
  const autoHide = kind === 'image' || kind === 'video';
  const autoHideRef = useRef(autoHide);

  const closeRef = useRef(onClose);
  const moveRef = useRef(onMove);
  const sourceRef = useRef(source);
  const live = useRef({ files, index, item });

  /** Область для картинки и жестов — ниже верхней панели, чтобы она не прятала край. */
  const areaNow = useCallback(() => {
    const rect = stage.current?.getBoundingClientRect();
    const left = rect?.left ?? 0;
    const top = rect?.top ?? 0;
    const width = rect?.width || window.innerWidth || 1;
    const height = rect?.height || window.innerHeight || 1;
    const barHeight = bar.current?.offsetHeight ?? 0;
    return { left, top: top + barHeight, width, height: Math.max(1, height - barHeight) };
  }, []);

  const frameNow = useCallback((): ZoomFrame => {
    const area = areaNow();
    const fit = fitInside(area.width, area.height, natural.current.width, natural.current.height);
    return { width: area.width, height: area.height, fitWidth: fit.width, fitHeight: fit.height };
  }, [areaNow]);

  const paintImage = useCallback(() => {
    const z = zoom.current;
    if (stage.current) {
      if (z.scale > 1.001) stage.current.dataset.zoomed = '1';
      else delete stage.current.dataset.zoomed;
    }
    const el = img.current;
    if (!el) return;
    el.style.transform =
      z.scale === 1 && z.x === 0 && z.y === 0
        ? ''
        : `translate(${z.x.toFixed(2)}px, ${z.y.toFixed(2)}px) scale(${z.scale.toFixed(4)})`;
  }, []);

  const paintSlide = useCallback(() => {
    const el = slide.current;
    if (!el) return;
    const { x, p } = off.current;
    const height = stage.current?.getBoundingClientRect().height || window.innerHeight || 1;
    el.style.transform =
      x === 0 && p === 0 ? '' : `translate(${x.toFixed(2)}px, ${(p * height).toFixed(2)}px)`;
    el.style.opacity = p === 0 ? '' : (1 - p * 0.35).toFixed(3);
    // Доехали вниз — закрываем; при «меньше движения» пружина ставит 1 сразу.
    if (closing.current && p > 0.99 && !closed.current) {
      closed.current = true;
      closeRef.current();
    }
  }, []);

  const slideX = useSpring(0, MASS.row, (v) => {
    off.current.x = v;
    paintSlide();
  });
  const slideY = useSpring(0, MASS.sheet, (p) => {
    off.current.p = p;
    paintSlide();
  });
  useLayoutEffect(() => {
    slideX.feel(SLIDE_FEEL);
  }, [slideX]);

  const wake = useCallback((force = false) => {
    const now = Date.now();
    if (!force && now - lastWake.current < 200 && barShownRef.current) return;
    lastWake.current = now;
    if (!barShownRef.current) {
      barShownRef.current = true;
      setBarShown(true);
    }
    window.clearTimeout(hideTimer.current);
    if (autoHideRef.current) {
      hideTimer.current = window.setTimeout(() => {
        barShownRef.current = false;
        setBarShown(false);
      }, BAR_HIDE_MS);
    }
  }, []);

  /** Поставит в `media` новый элемент и остановит прежний: перелистнули — видео молчит. */
  const setMedia = useCallback((el: HTMLMediaElement | null) => {
    if (media.current && media.current !== el) media.current.pause();
    media.current = el;
  }, []);

  /* Свежие значения для обработчиков, которые живут один раз. */
  useEffect(() => {
    closeRef.current = onClose;
    moveRef.current = onMove;
    sourceRef.current = source;
    live.current = { files, index, item };
  });

  /* Фокус внутри просмотра, фон не прокручивается, после закрытия — обратно на карточку. */
  useLayoutEffect(() => {
    const box = dialog.current;
    if (!box) return;
    if (back.current === null) {
      back.current = document.activeElement instanceof HTMLElement ? document.activeElement : null;
    }
    const root = document.getElementById('root');
    const wasInert = root?.inert ?? false;
    if (root) root.inert = true;
    const overflow = document.body.style.overflow;
    document.body.style.overflow = 'hidden';
    box.focus({ preventScroll: true });
    const pull = (event: FocusEvent) => {
      // Окно «Поделиться» или другое окно поверх просмотра само ведёт фокус.
      if (document.querySelector('.q-sheet-wrap')) return;
      if (!(event.target instanceof Node) || !box.contains(event.target)) {
        box.focus({ preventScroll: true });
      }
    };
    document.addEventListener('focusin', pull);
    return () => {
      document.removeEventListener('focusin', pull);
      if (root) root.inert = wasInert;
      document.body.style.overflow = overflow;
      const target = back.current;
      if (target?.isConnected) target.focus({ preventScroll: true });
    };
  }, []);

  /* Высота панели: содержимое не прячется под ней. */
  useLayoutEffect(() => {
    const barEl = bar.current;
    const box = dialog.current;
    if (!barEl || !box) return;
    const apply = () => {
      if (barEl.offsetHeight > 0) box.style.setProperty('--drive-bar', `${barEl.offsetHeight}px`);
    };
    apply();
    if (typeof ResizeObserver === 'undefined') return;
    const observer = new ResizeObserver(apply);
    observer.observe(barEl);
    return () => observer.disconnect();
  }, []);

  /* Клавиатура: стрелки листают, Escape закрывает, Tab ходит по кругу. */
  useEffect(() => {
    const key = (event: KeyboardEvent) => {
      if (document.querySelector('.q-sheet-wrap')) return;
      if (event.defaultPrevented) return;
      const target = event.target instanceof Element ? event.target : null;
      if (target?.closest('[role="menu"]')) return;
      wake(true);
      if (event.key === 'Escape') {
        event.preventDefault();
        closeRef.current();
        return;
      }
      if (event.key === 'Tab') {
        const box = dialog.current;
        if (!box) return;
        const all = focusables(box);
        const now = document.activeElement;
        const first = all[0];
        const last = all[all.length - 1];
        if (!first || !last) {
          event.preventDefault();
          box.focus({ preventScroll: true });
          return;
        }
        if (now === box || !box.contains(now)) {
          event.preventDefault();
          (event.shiftKey ? last : first).focus();
        } else if (event.shiftKey && now === first) {
          event.preventDefault();
          last.focus();
        } else if (!event.shiftKey && now === last) {
          event.preventDefault();
          first.focus();
        }
        return;
      }
      if (event.key === 'ArrowLeft' || event.key === 'ArrowRight') {
        if (event.ctrlKey || event.metaKey || event.altKey) return;
        // У видео и поля свои стрелки — не мешаем перемотке.
        if (target?.closest(NATIVE_KEYS)) return;
        const { files: list, index: at } = live.current;
        const other = list[event.key === 'ArrowLeft' ? at - 1 : at + 1];
        if (!other) return;
        event.preventDefault();
        moveRef.current(other.id);
      }
    };
    document.addEventListener('keydown', key);
    return () => document.removeEventListener('keydown', key);
  }, [wake]);

  /* Колесо с Ctrl приближает картинку к курсору. */
  useEffect(() => {
    const el = stage.current;
    if (!el) return;
    const onWheel = (event: WheelEvent) => {
      if (!event.ctrlKey && !event.metaKey) return;
      if (!img.current) return;
      event.preventDefault();
      const area = areaNow();
      const delta =
        event.deltaMode === 1
          ? event.deltaY * WHEEL_LINE
          : event.deltaMode === 2
            ? event.deltaY * area.height
            : event.deltaY;
      const point: ZoomPoint = { x: event.clientX - area.left, y: event.clientY - area.top };
      zoom.current = wheelZoom(zoom.current, delta, point, frameNow());
      paintImage();
      wake();
    };
    el.addEventListener('wheel', onWheel, { passive: false });
    return () => el.removeEventListener('wheel', onWheel);
  }, [areaNow, frameNow, paintImage, wake]);

  /* Свайпы: влево-вправо — соседний файл, вниз — закрыть (палец ведёт, рано отпустил — вернулось). */
  useEffect(() => {
    const el = stage.current;
    const sl = slide.current;
    if (!el || !sl) return;
    const zoomed = () => zoom.current.scale > 1.001 || gesture.current !== null;
    const allowedX = (target: Element) => !zoomed() && !target.closest(SWIPE_SIDE_OFF);
    const allowedY = (target: Element) => !zoomed() && !target.closest(SWIPE_DOWN_OFF);
    const measure = () => {
      const rect = el.getBoundingClientRect();
      return {
        width: rect.width || window.innerWidth || 1,
        height: rect.height || window.innerHeight || 1,
      };
    };
    const stopX = swipe(el, {
      axis: 'x',
      direction: 'both',
      scrollBoundary: () => el,
      filter: (_event, target) => allowedX(target),
      onStart: () => {},
      onMove: (distance) => {
        const { files: list, index: at } = live.current;
        const has = distance < 0 ? at < list.length - 1 : at > 0;
        loop().hold(slideX, has ? distance : rubber(distance, 0, 0, 80), 0);
      },
      onEnd: (distance, velocity) => {
        const { files: list, index: at } = live.current;
        const target = distance < 0 ? list[at + 1] : list[at - 1];
        const { width } = measure();
        const far = Math.abs(distance) > width * FLIP_PART || Math.abs(velocity) > FLING;
        if (target && far && distance !== 0) {
          // Новая картинка въезжает с противоположной свайпу стороны и без перелёта.
          loop().set(slideX, distance < 0 ? width : -width);
          moveRef.current(target.id);
          settleSwipe(slideX, 0);
        } else {
          settleSwipe(slideX, 0);
        }
      },
      onCancel: () => settleSwipe(slideX, 0),
    });
    // Ось «вниз» — на слайде, а не на сцене: иначе два движка снимают захват пальца друг у друга.
    const stopY = swipe(sl, {
      axis: 'y',
      direction: 1,
      scrollBoundary: () => el,
      filter: (_event, target) => allowedY(target),
      onStart: () => {
        closing.current = false;
      },
      onMove: (distance) => {
        const { height } = measure();
        loop().hold(slideY, Math.min(1, Math.max(0, distance / height)), 0);
      },
      onEnd: (distance, velocity) => {
        const { height } = measure();
        const threshold = height * CLOSE_PART;
        if (
          distance > threshold ||
          (distance >= CLOSE_MIN && project(distance, velocity) >= threshold)
        ) {
          closing.current = true;
          settleSwipe(slideY, 1);
        } else {
          settleSwipe(slideY, 0);
        }
      },
      onCancel: () => {
        closing.current = false;
        settleSwipe(slideY, 0);
      },
    });
    return () => {
      stopX();
      stopY();
    };
  }, [slideX, slideY]);

  /* Панель: три секунды без движения на картинке и видео — прячется, движение возвращает. */
  useEffect(() => {
    autoHideRef.current = autoHide;
    wake(true);
  }, [autoHide, item.id, wake]);

  useEffect(() => () => window.clearTimeout(hideTimer.current), []);

  /* Другой файл — приближение и касания сначала. */
  useLayoutEffect(() => {
    zoom.current = ZOOM_RESET;
    natural.current = { width: 0, height: 0 };
    pointers.current.clear();
    gesture.current = null;
    tap.current = { at: 0, x: 0, y: 0 };
    closing.current = false;
    closed.current = false;
    paintImage();
  }, [item.id, paintImage]);

  /* Соседние картинки грузим заранее, чтобы листание было мгновенным; готовность превью
     приходит новым объектом соседа — тогда предзагрузка повторяется. */
  useEffect(() => {
    if (typeof Image === 'undefined') return;
    const loaded: HTMLImageElement[] = [];
    for (const one of [prev, next]) {
      if (!one || kindOf(one) !== 'image') continue;
      const { src } = imageOf(one, sourceRef.current);
      if (!src) continue;
      const ahead = new Image();
      ahead.src = src;
      loaded.push(ahead);
    }
    preloads.current = loaded;
  }, [prev, next]);

  const onImgLoad = (event: SyntheticEvent<HTMLImageElement>) => {
    const el = event.currentTarget;
    natural.current = {
      width: el.naturalWidth || item.width || 0,
      height: el.naturalHeight || item.height || 0,
    };
    zoom.current = clampView(zoom.current, frameNow());
    paintImage();
  };

  const relative = (clientX: number, clientY: number): ZoomPoint => {
    const area = areaNow();
    return { x: clientX - area.left, y: clientY - area.top };
  };

  const onPointerDown = (event: ReactPointerEvent<HTMLDivElement>) => {
    if (event.pointerType === 'mouse' && event.button !== 0) return;
    if (!img.current) return;
    const id = event.pointerId;
    pointers.current.set(id, {
      x: event.clientX,
      y: event.clientY,
      startX: event.clientX,
      startY: event.clientY,
      moved: false,
      started: performance.now(),
    });
    try {
      event.currentTarget.setPointerCapture(id);
    } catch {
      // Без захвата события идут, пока палец над картинкой.
    }
    const entries = [...pointers.current.entries()];
    if (entries.length === 1) {
      if (zoom.current.scale > 1.001) {
        gesture.current = {
          kind: 'pan',
          id,
          base: { ...zoom.current },
          x: event.clientX,
          y: event.clientY,
        };
      }
    } else if (entries.length === 2) {
      tap.current.at = 0;
      const first = entries[0];
      const second = entries[1];
      if (first && second) {
        const at = (pointer: TrackedPointer): ZoomPoint => relative(pointer.x, pointer.y);
        gesture.current = {
          kind: 'pinch',
          ids: [first[0], second[0]],
          base: { ...zoom.current },
          from: [at(first[1]), at(second[1])],
        };
      }
    }
  };

  const onPointerMove = (event: ReactPointerEvent<HTMLDivElement>) => {
    const tracked = pointers.current.get(event.pointerId);
    if (tracked) {
      tracked.x = event.clientX;
      tracked.y = event.clientY;
      if (Math.hypot(tracked.x - tracked.startX, tracked.y - tracked.startY) > MOVE_PX) {
        tracked.moved = true;
      }
    }
    const active = gesture.current;
    if (!active || !img.current) return;
    if (active.kind === 'pinch') {
      const a = pointers.current.get(active.ids[0]);
      const b = pointers.current.get(active.ids[1]);
      if (!a || !b) return;
      const to: [ZoomPoint, ZoomPoint] = [relative(a.x, a.y), relative(b.x, b.y)];
      zoom.current = pinchZoom(active.base, active.from, to, frameNow());
      paintImage();
      if (event.cancelable) event.preventDefault();
      return;
    }
    if (active.id === event.pointerId) {
      if (!tracked?.moved) return;
      const dx = event.clientX - active.x;
      const dy = event.clientY - active.y;
      zoom.current = panBy(active.base, dx, dy, frameNow());
      paintImage();
      if (event.cancelable) event.preventDefault();
    }
  };

  const finishPointer = (event: ReactPointerEvent<HTMLDivElement>, cancelled: boolean) => {
    const id = event.pointerId;
    const tracked = pointers.current.get(id);
    pointers.current.delete(id);
    const active = gesture.current;
    if (active) {
      if (active.kind === 'pinch') {
        if (active.ids[0] === id || active.ids[1] === id) {
          gesture.current = null;
          const rest = [...pointers.current.entries()][0];
          if (!cancelled && rest && img.current && zoom.current.scale > 1.001) {
            gesture.current = {
              kind: 'pan',
              id: rest[0],
              base: { ...zoom.current },
              x: rest[1].x,
              y: rest[1].y,
            };
          }
        }
        tap.current.at = 0;
        return;
      }
      if (active.id === id) gesture.current = null;
    }
    if (cancelled || !tracked || !img.current) {
      tap.current.at = 0;
      return;
    }
    const now = performance.now();
    if (tracked.moved || now - tracked.started > TAP_MS * 2) {
      tap.current.at = 0;
      return;
    }
    const last = tap.current;
    if (
      now - last.at <= TAP_MS &&
      Math.hypot(event.clientX - last.x, event.clientY - last.y) <= TAP_PX
    ) {
      const point = relative(event.clientX, event.clientY);
      zoom.current = doubleTap(zoom.current, point, frameNow());
      paintImage();
      tap.current = { at: 0, x: 0, y: 0 };
    } else {
      tap.current = { at: now, x: event.clientX, y: event.clientY };
    }
  };

  const onLostCapture = (event: ReactPointerEvent<HTMLDivElement>) => {
    if (pointers.current.has(event.pointerId)) finishPointer(event, true);
  };

  const padded = kind !== 'image' && kind !== 'video';

  return createPortal(
    <div
      ref={dialog}
      className="drive-viewer"
      role="dialog"
      aria-modal="true"
      aria-label={item.name}
      tabIndex={-1}
      onPointerDown={() => wake(true)}
      onPointerMove={() => wake()}
      onFocus={() => wake(true)}
    >
      <div ref={bar} className="drive-viewer-bar" data-hidden={barShown ? undefined : '1'}>
        <IconButton icon="close" label="Закрыть" onClick={() => closeRef.current()} />
        <div className="drive-viewer-title">
          <span className="drive-viewer-name">{item.name}</span>
          <span className="drive-viewer-count">
            {index + 1} из {files.length}
          </span>
        </div>
        <div className="drive-viewer-tools">
          <a
            className="q-btn q-sm drive-viewer-download"
            href={source.content(item, true)}
            download={item.name}
            aria-label="Скачать"
          >
            <span className="drive-viewer-download-icon" aria-hidden="true">
              <DotIcon name="download" size={16} />
            </span>
            <span className="q-dot drive-viewer-download-dot" aria-hidden="true" />
            <span className="drive-viewer-download-label">Скачать</span>
          </a>
          {actions}
        </div>
      </div>
      <div
        ref={stage}
        className="drive-viewer-stage"
        onPointerDown={onPointerDown}
        onPointerMove={onPointerMove}
        onPointerUp={(event) => finishPointer(event, false)}
        onPointerCancel={(event) => finishPointer(event, true)}
        onLostPointerCapture={onLostCapture}
      >
        <div ref={slide} className="drive-viewer-slide">
          <div
            key={item.id}
            className={padded ? 'drive-viewer-body drive-viewer-body-pad' : 'drive-viewer-body'}
          >
            <DriveFileBody
              item={item}
              source={source}
              imageRef={img}
              onImageLoad={onImgLoad}
              mediaRef={setMedia}
            />
          </div>
        </div>
      </div>
    </div>,
    document.body,
  );
}
