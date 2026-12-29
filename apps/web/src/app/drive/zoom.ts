/**
 * «Диск» (DRIVE-001): приближение картинки в просмотре. Чистая математика без DOM: точка под
 * пальцами остаётся на месте, края картинки не отрываются от экрана, приближение — от 1 до 8.
 * Проверяется тестами.
 */

export interface ZoomState {
  /** Приближение: 1 — вписано, 8 — вплотную. */
  scale: number;
  /** Сдвиг картинки от центра области просмотра, px. */
  x: number;
  y: number;
}

export interface ZoomFrame {
  /** Размер области просмотра, px. */
  width: number;
  height: number;
  /** Размер вписанной картинки при scale = 1, px. */
  fitWidth: number;
  fitHeight: number;
}

export interface ZoomPoint {
  /** px от левого края области просмотра. */
  x: number;
  /** px от верхнего края области просмотра. */
  y: number;
}

export const MIN_SCALE = 1;
export const MAX_SCALE = 8;
/** Во сколько раз приближает двойное нажатие. */
export const DOUBLE_SCALE = 2.5;
/** Чувствительность колеса с Ctrl: доля приближения на единицу deltaY. */
export const WHEEL_RATE = 0.002;

/** Вписано и не сдвинуто. */
export const ZOOM_RESET: ZoomState = { scale: MIN_SCALE, x: 0, y: 0 };

export function resetZoom(): ZoomState {
  return { scale: MIN_SCALE, x: 0, y: 0 };
}

/** Приближение всегда в пределах 1…8. */
export function clampScale(scale: number): number {
  if (Number.isNaN(scale)) return MIN_SCALE;
  return Math.min(MAX_SCALE, Math.max(MIN_SCALE, scale));
}

/** Размер картинки, вписанной в область целиком (как object-fit: contain). */
export function fitInside(
  width: number,
  height: number,
  naturalWidth: number,
  naturalHeight: number,
): { width: number; height: number } {
  if (!(width > 0 && height > 0)) return { width: 0, height: 0 };
  if (!(naturalWidth > 0 && naturalHeight > 0)) return { width, height };
  const k = Math.min(width / naturalWidth, height / naturalHeight);
  return { width: naturalWidth * k, height: naturalHeight * k };
}

/** Края картинки не заходят внутрь экрана; меньшая экрана — стоит по центру. */
export function clampView(state: ZoomState, frame: ZoomFrame): ZoomState {
  const scale = clampScale(state.scale);
  const limitX = Math.max(0, (frame.fitWidth * scale - frame.width) / 2);
  const limitY = Math.max(0, (frame.fitHeight * scale - frame.height) / 2);
  const x = Math.min(limitX, Math.max(-limitX, state.x));
  const y = Math.min(limitY, Math.max(-limitY, state.y));
  return { scale, x: x === 0 ? 0 : x, y: y === 0 ? 0 : y };
}

/** Приблизить к точке: она остаётся под пальцами; края не отрываются от экрана. */
export function zoomAt(
  state: ZoomState,
  scale: number,
  point: ZoomPoint,
  frame: ZoomFrame,
): ZoomState {
  const from = clampScale(state.scale);
  const next = clampScale(scale);
  const px = point.x - frame.width / 2;
  const py = point.y - frame.height / 2;
  const k = next / from;
  return clampView({ scale: next, x: px - (px - state.x) * k, y: py - (py - state.y) * k }, frame);
}

/** Сдвинуть приближенную картинку пальцем или мышью. */
export function panBy(state: ZoomState, dx: number, dy: number, frame: ZoomFrame): ZoomState {
  return clampView({ scale: state.scale, x: state.x + dx, y: state.y + dy }, frame);
}

/** Щипок двумя пальцами: `from` — где они коснулись, `to` — где сейчас. */
export function pinchZoom(
  state: ZoomState,
  from: readonly [ZoomPoint, ZoomPoint],
  to: readonly [ZoomPoint, ZoomPoint],
  frame: ZoomFrame,
): ZoomState {
  const start = clampScale(state.scale);
  const was = Math.hypot(from[1].x - from[0].x, from[1].y - from[0].y);
  const now = Math.hypot(to[1].x - to[0].x, to[1].y - to[0].y);
  const next = clampScale(was > 0 ? (start * now) / was : start);
  const mid0 = {
    x: (from[0].x + from[1].x) / 2 - frame.width / 2,
    y: (from[0].y + from[1].y) / 2 - frame.height / 2,
  };
  const mid1 = {
    x: (to[0].x + to[1].x) / 2 - frame.width / 2,
    y: (to[0].y + to[1].y) / 2 - frame.height / 2,
  };
  const k = next / start;
  return clampView(
    {
      scale: next,
      x: mid1.x - (mid0.x - state.x) * k,
      y: mid1.y - (mid0.y - state.y) * k,
    },
    frame,
  );
}

/** Двойное нажатие: приближено — вернуть как было, вписано — приблизить к точке. */
export function doubleTap(state: ZoomState, point: ZoomPoint, frame: ZoomFrame): ZoomState {
  if (state.scale > MIN_SCALE + 0.001) return resetZoom();
  return zoomAt(ZOOM_RESET, DOUBLE_SCALE, point, frame);
}

/** Колесо с Ctrl: вверх — ближе к точке под курсором, вниз — дальше. */
export function wheelZoom(
  state: ZoomState,
  deltaY: number,
  point: ZoomPoint,
  frame: ZoomFrame,
): ZoomState {
  const next = state.scale * Math.exp(-deltaY * WHEEL_RATE);
  return zoomAt(state, next, point, frame);
}
