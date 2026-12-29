import { describe, expect, it } from 'vitest';
import {
  DOUBLE_SCALE,
  MAX_SCALE,
  MIN_SCALE,
  ZOOM_RESET,
  clampScale,
  clampView,
  doubleTap,
  fitInside,
  panBy,
  pinchZoom,
  resetZoom,
  wheelZoom,
  zoomAt,
  type ZoomFrame,
  type ZoomPoint,
  type ZoomState,
} from './zoom';

/** Область 1000×800, вписанная картинка 4:3 — 800×600. */
const FRAME: ZoomFrame = { width: 1000, height: 800, fitWidth: 800, fitHeight: 600 };

/** Какая точка картинки лежит под точкой экрана (в координатах от центра картинки вписанной). */
function contentAt(state: ZoomState, point: ZoomPoint, frame: ZoomFrame): ZoomPoint {
  return {
    x: (point.x - frame.width / 2 - state.x) / state.scale,
    y: (point.y - frame.height / 2 - state.y) / state.scale,
  };
}

/** Где эта точка картинки теперь на экране. */
function screenOf(state: ZoomState, content: ZoomPoint, frame: ZoomFrame): ZoomPoint {
  return {
    x: frame.width / 2 + state.x + state.scale * content.x,
    y: frame.height / 2 + state.y + state.scale * content.y,
  };
}

/** Края картинки на экране. */
function edges(state: ZoomState, frame: ZoomFrame) {
  const halfW = (frame.fitWidth * state.scale) / 2;
  const halfH = (frame.fitHeight * state.scale) / 2;
  const cx = frame.width / 2 + state.x;
  const cy = frame.height / 2 + state.y;
  return { left: cx - halfW, right: cx + halfW, top: cy - halfH, bottom: cy + halfH };
}

function expectUnderFinger(before: ZoomState, after: ZoomState, point: ZoomPoint) {
  const content = contentAt(before, point, FRAME);
  const screen = screenOf(after, content, FRAME);
  expect(screen.x).toBeCloseTo(point.x, 6);
  expect(screen.y).toBeCloseTo(point.y, 6);
}

describe('приближение (zoom.ts)', () => {
  it('держит приближение в пределах 1…8', () => {
    expect(MIN_SCALE).toBe(1);
    expect(MAX_SCALE).toBe(8);
    expect(clampScale(0.2)).toBe(1);
    expect(clampScale(1)).toBe(1);
    expect(clampScale(4)).toBe(4);
    expect(clampScale(50)).toBe(8);
    expect(clampScale(Number.NaN)).toBe(1);
    expect(clampScale(Number.POSITIVE_INFINITY)).toBe(8);
    expect(clampScale(Number.NEGATIVE_INFINITY)).toBe(1);
  });

  it('вписывает картинку в область как object-fit: contain', () => {
    expect(fitInside(1000, 800, 1600, 1200)).toEqual({ width: 1000, height: 750 });
    expect(fitInside(1000, 800, 600, 1200)).toEqual({ width: 400, height: 800 });
    // Маленькая картинка тоже вписывается в область целиком — как показывает её CSS.
    expect(fitInside(1000, 800, 160, 120)).toEqual({ width: 1000, height: 750 });
    expect(fitInside(1440, 900, 1024, 768)).toEqual({ width: 1200, height: 900 });
    expect(fitInside(1000, 800, 0, 0)).toEqual({ width: 1000, height: 800 });
    expect(fitInside(0, 0, 800, 600)).toEqual({ width: 0, height: 0 });
  });

  it('приближает к точке: она остаётся под пальцами', () => {
    const point = { x: 700, y: 300 };
    const next = zoomAt(ZOOM_RESET, 2, point, FRAME);
    expect(next.scale).toBe(2);
    expectUnderFinger(ZOOM_RESET, next, point);
    // приближение считается от уже приближенного: точка всё ещё под пальцами
    const more = zoomAt(next, 3.5, point, FRAME);
    expect(more.scale).toBe(3.5);
    expectUnderFinger(next, more, point);
  });

  it('держит точку под пальцами и у центра при плавном приближении', () => {
    let state = resetZoom();
    const point = { x: 500, y: 400 };
    for (const scale of [1.2, 1.8, 2.5, 5, 8]) {
      const next = zoomAt(state, scale, point, FRAME);
      expectUnderFinger(state, next, point);
      state = next;
    }
    expect(state).toEqual({ scale: 8, x: 0, y: 0 });
  });

  it('не отрывает края картинки от экрана при сдвиге', () => {
    const zoomed = zoomAt(ZOOM_RESET, 2, { x: 500, y: 400 }, FRAME);
    // 800×2 = 1600 при экране 1000: сдвиг не больше 300; 600×2 = 1200 при 800: не больше 200
    const far = panBy(zoomed, 5000, 5000, FRAME);
    expect(far).toEqual({ scale: 2, x: 300, y: 200 });
    expect(edges(far, FRAME)).toEqual({ left: 0, right: 1600, top: 0, bottom: 1200 });
    const back = panBy(zoomed, -5000, -5000, FRAME);
    expect(back).toEqual({ scale: 2, x: -300, y: -200 });
    expect(edges(back, FRAME)).toEqual({ left: -600, right: 1000, top: -400, bottom: 800 });
  });

  it('не даёт сдвинуть картинку, которая меньше экрана, и не двигает вписанную', () => {
    expect(panBy(ZOOM_RESET, 120, 80, FRAME)).toEqual({ scale: 1, x: 0, y: 0 });
    const small: ZoomFrame = { width: 1000, height: 800, fitWidth: 400, fitHeight: 300 };
    const zoomed = zoomAt(ZOOM_RESET, 2, { x: 500, y: 400 }, small);
    expect(panBy(zoomed, 100, 100, small)).toEqual({ scale: 2, x: 0, y: 0 });
  });

  it('маленькая картинка вписана в область и после приближения не уходит за её края', () => {
    // 160×120 меньше области 1000×800: CSS растягивает её до 1000×750, как и fitInside.
    const fit = fitInside(1000, 800, 160, 120);
    expect(fit).toEqual({ width: 1000, height: 750 });
    const small: ZoomFrame = {
      width: 1000,
      height: 800,
      fitWidth: fit.width,
      fitHeight: fit.height,
    };
    const zoomed = doubleTap(ZOOM_RESET, { x: 500, y: 400 }, small);
    expect(zoomed).toEqual({ scale: DOUBLE_SCALE, x: 0, y: 0 });
    // 1000×2.5 = 2500 при экране 1000: сдвиг не больше 750; 750×2.5 = 1875 при 800: не больше 537,5.
    const right = panBy(zoomed, 5000, 5000, small);
    expect(right).toEqual({ scale: DOUBLE_SCALE, x: 750, y: 537.5 });
    const at = edges(right, small);
    expect(at.left).toBeCloseTo(0, 6);
    expect(at.top).toBeCloseTo(0, 6);
    expect(at.right).toBeCloseTo(2500, 6);
    expect(at.bottom).toBeCloseTo(1875, 6);
    const left = panBy(zoomed, -5000, -5000, small);
    expect(left).toEqual({ scale: DOUBLE_SCALE, x: -750, y: -537.5 });
    const back = edges(left, small);
    expect(back.right).toBeCloseTo(1000, 6);
    expect(back.bottom).toBeCloseTo(800, 6);
  });

  it('картинка меньше области по одной стороне не отрывается от экрана', () => {
    // Широкая панорама 1000×150 в области 1000×800: по высоте она меньше экрана.
    const wide: ZoomFrame = { width: 1000, height: 800, fitWidth: 1000, fitHeight: 150 };
    const tapped = doubleTap(ZOOM_RESET, { x: 500, y: 400 }, wide);
    expect(tapped.scale).toBe(DOUBLE_SCALE);
    // По вертикали сдвигать некуда, по горизонтали — можно до края экрана.
    const down = panBy(tapped, 0, 5000, wide);
    expect(down.y).toBe(0);
    expect(down.x).toBe(0);
    const right = panBy(tapped, 5000, 0, wide);
    expect(right.x).toBe(750);
    const at = edges(right, wide);
    expect(at.left).toBeCloseTo(0, 6);
    expect(at.right).toBeCloseTo(2500, 6);
    // Верх и низ панорамы остаются внутри экрана, а не уезжают за него.
    expect(at.top).toBeGreaterThan(0);
    expect(at.bottom).toBeLessThan(wide.height);

    // На 8× панорама 8000×1200: вертикальный сдвиг всё ещё 200, а не больше.
    const full = zoomAt(ZOOM_RESET, MAX_SCALE, { x: 500, y: 400 }, wide);
    expect(panBy(full, 0, 9999, wide)).toEqual({ scale: MAX_SCALE, x: 0, y: 200 });
  });

  it('края не заходят внутрь экрана после сильного приближения у края', () => {
    const state = zoomAt(ZOOM_RESET, 4, { x: 0, y: 0 }, FRAME);
    const clamped = edges(state, FRAME);
    expect(clamped.left).toBeLessThanOrEqual(0);
    expect(clamped.top).toBeLessThanOrEqual(0);
    expect(clamped.right).toBeGreaterThanOrEqual(FRAME.width);
    expect(clamped.bottom).toBeGreaterThanOrEqual(FRAME.height);
  });

  it('щипок: середина пальцев остаётся на месте, приближение растёт от расстояния', () => {
    const from: [ZoomPoint, ZoomPoint] = [
      { x: 650, y: 300 },
      { x: 750, y: 300 },
    ];
    const to: [ZoomPoint, ZoomPoint] = [
      { x: 600, y: 300 },
      { x: 800, y: 300 },
    ];
    const next = pinchZoom(ZOOM_RESET, from, to, FRAME);
    expect(next.scale).toBe(2);
    const mid = { x: 700, y: 300 };
    expectUnderFinger(ZOOM_RESET, next, mid);
  });

  it('щипок: пальцы можно сдвинуть вместе, не меняя расстояния', () => {
    const start: ZoomState = { scale: 2, x: 0, y: 0 };
    const from: [ZoomPoint, ZoomPoint] = [
      { x: 450, y: 400 },
      { x: 550, y: 400 },
    ];
    const to: [ZoomPoint, ZoomPoint] = [
      { x: 480, y: 400 },
      { x: 580, y: 400 },
    ];
    const next = pinchZoom(start, from, to, FRAME);
    expect(next.scale).toBe(2);
    expect(next.x).toBeCloseTo(30, 6);
    const beforeMid = { x: 500, y: 400 };
    const afterMid = { x: 530, y: 400 };
    const content = contentAt(start, beforeMid, FRAME);
    const screen = screenOf(next, content, FRAME);
    expect(screen.x).toBeCloseTo(afterMid.x, 6);
    expect(screen.y).toBeCloseTo(afterMid.y, 6);
  });

  it('щипок не выходит за 1…8 и возвращает картинку в центр при сжатии', () => {
    const near: [ZoomPoint, ZoomPoint] = [
      { x: 450, y: 400 },
      { x: 550, y: 400 },
    ];
    const far: [ZoomPoint, ZoomPoint] = [
      { x: 0, y: 400 },
      { x: 1000, y: 400 },
    ];
    const hug = pinchZoom(ZOOM_RESET, near, far, FRAME);
    expect(hug.scale).toBe(8);
    expect(hug).toEqual({ scale: 8, x: 0, y: 0 });
    const more = pinchZoom(
      hug,
      far,
      [
        { x: -2000, y: 400 },
        { x: 3000, y: 400 },
      ],
      FRAME,
    );
    expect(more.scale).toBe(8);
    const closed = pinchZoom(
      hug,
      far,
      [
        { x: 495, y: 400 },
        { x: 505, y: 400 },
      ],
      FRAME,
    );
    expect(closed).toEqual({ scale: 1, x: 0, y: 0 });
  });

  it('двойное нажатие приближает к точке, а по приближенной — сбрасывает', () => {
    const point = { x: 620, y: 420 };
    const zoomed = doubleTap(ZOOM_RESET, point, FRAME);
    expect(zoomed.scale).toBe(DOUBLE_SCALE);
    expectUnderFinger(ZOOM_RESET, zoomed, point);
    expect(doubleTap(zoomed, point, FRAME)).toEqual({ scale: 1, x: 0, y: 0 });
    expect(resetZoom()).toEqual(ZOOM_RESET);
    expect(resetZoom()).not.toBe(ZOOM_RESET);
  });

  it('колесо с Ctrl приближает к курсору и упирается в 1 и 8', () => {
    const center = { x: 500, y: 400 };
    const point = { x: 700, y: 300 };
    const closer = wheelZoom(ZOOM_RESET, -120, center, FRAME);
    expect(closer.scale).toBeGreaterThan(1);
    expect(closer.scale).toBeLessThan(2);
    expectUnderFinger(ZOOM_RESET, closer, center);
    const farther = wheelZoom(closer, 120, center, FRAME);
    expect(farther.scale).toBeCloseTo(1, 6);
    expect(farther).toEqual({ scale: 1, x: 0, y: 0 });
    // на приближенной картинке точка под курсором остаётся на месте
    const zoomed = zoomAt(ZOOM_RESET, 2, center, FRAME);
    const aroundCursor = wheelZoom(zoomed, -120, point, FRAME);
    expect(aroundCursor.scale).toBeCloseTo(zoomed.scale * Math.exp(0.24), 6);
    expectUnderFinger(zoomed, aroundCursor, point);
    let top = ZOOM_RESET;
    for (let i = 0; i < 40; i++) top = wheelZoom(top, -300, center, FRAME);
    expect(top.scale).toBe(MAX_SCALE);
    let bottom = top;
    for (let i = 0; i < 80; i++) bottom = wheelZoom(bottom, 300, center, FRAME);
    expect(bottom.scale).toBe(MIN_SCALE);
    expect(bottom).toEqual({ scale: 1, x: 0, y: 0 });
  });

  it('clampView не меняет приближение за пределами 1…8', () => {
    expect(clampView({ scale: 20, x: 0, y: 0 }, FRAME).scale).toBe(MAX_SCALE);
    expect(clampView({ scale: 0.3, x: 50, y: -50 }, FRAME)).toEqual({ scale: 1, x: 0, y: 0 });
  });
});
