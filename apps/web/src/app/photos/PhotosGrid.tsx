/** Сетка «Фото» по месяцам и дням: превью WebP, длительность видео, избранное и выделение. */
import { Button, DotIcon } from '@qubite/ui';
import { memo, useEffect, useMemo, useRef, type PointerEvent, type ReactNode } from 'react';
import { ownDrive, type DriveItem } from '../drive/api';
import { formatDuration, groupByMonthDay, isVideo } from './model';
import './photos.css';

const HOLD_MS = 400;
const MOVE_PX = 8;

const SAFE_THUMB = new Set(['image/png', 'image/jpeg', 'image/gif', 'image/webp', 'image/avif']);

function thumbUrl(item: DriveItem): string | null {
  if (item.preview === 'ready') return ownDrive.picture(item);
  const mime = item.mime.split(';')[0]?.trim().toLowerCase() ?? '';
  if (!item.large && SAFE_THUMB.has(mime)) return ownDrive.content(item);
  return null;
}

const PhotoTile = memo(function PhotoTile({
  item,
  picking,
  selected,
  onOpen,
  onToggle,
}: {
  item: DriveItem;
  picking: boolean;
  selected: boolean;
  onOpen: (item: DriveItem) => void;
  onToggle: (id: string) => void;
}) {
  const hold = useRef<{ timer: number; x: number; y: number; fired: boolean } | null>(null);
  const src = thumbUrl(item);
  const video = isVideo(item);
  const duration = video ? formatDuration(item.duration_ms) : null;

  const cancelHold = () => {
    if (hold.current) {
      window.clearTimeout(hold.current.timer);
      hold.current = null;
    }
  };

  useEffect(() => cancelHold, []);

  const onPointerDown = (event: PointerEvent<HTMLButtonElement>) => {
    if (event.pointerType === 'mouse' && event.button !== 0) return;
    cancelHold();
    const state = {
      timer: window.setTimeout(() => {
        state.fired = true;
        onToggle(item.id);
      }, HOLD_MS),
      x: event.clientX,
      y: event.clientY,
      fired: false,
    };
    hold.current = state;
  };

  const onPointerMove = (event: PointerEvent<HTMLButtonElement>) => {
    const state = hold.current;
    if (!state || state.fired) return;
    if (Math.hypot(event.clientX - state.x, event.clientY - state.y) > MOVE_PX) cancelHold();
  };

  const onClick = (event: React.MouseEvent<HTMLButtonElement>) => {
    const fired = hold.current?.fired ?? false;
    cancelHold();
    if (fired && event.detail !== 0) return;
    if (picking) onToggle(item.id);
    else onOpen(item);
  };

  return (
    <div
      className="photo-tile"
      data-photo-id={item.id}
      data-picking={picking ? 'true' : undefined}
      data-selected={selected ? 'true' : undefined}
    >
      <button
        type="button"
        className="photo-tile-check"
        aria-label={selected ? `Снять выделение: ${item.name}` : `Выбрать: ${item.name}`}
        aria-pressed={selected}
        onClick={(event) => {
          event.stopPropagation();
          onToggle(item.id);
        }}
      >
        <span>{selected && <DotIcon name="check" size={14} />}</span>
      </button>
      <button
        type="button"
        className="photo-tile-open"
        aria-label={item.name}
        onPointerDown={onPointerDown}
        onPointerMove={onPointerMove}
        onPointerUp={() => {
          // После отпускания придёт click — он должен знать, что снимок уже выбран.
          if (!hold.current?.fired) cancelHold();
        }}
        onPointerCancel={cancelHold}
        onClick={onClick}
      >
        {src ? (
          <img
            className="photo-tile-img"
            src={src}
            alt={item.name}
            loading="lazy"
            decoding="async"
          />
        ) : (
          <span className="photo-tile-empty">
            <DotIcon name={video ? 'play' : 'image'} size={24} />
            <span>{item.preview === 'wait' ? 'Готовим…' : item.name}</span>
          </span>
        )}
      </button>
      {item.starred && (
        <span className="photo-tile-star" aria-label="В избранном">
          <DotIcon name="star" size={14} />
        </span>
      )}
      {video && (
        <span className="photo-tile-dur" aria-label={duration ? `Видео ${duration}` : 'Видео'}>
          <DotIcon name="play" size={12} />
          {duration ?? 'Видео'}
        </span>
      )}
    </div>
  );
});

export interface PhotosGridProps {
  items: readonly DriveItem[];
  selected: ReadonlySet<string>;
  hasMore: boolean;
  loadingMore: boolean;
  onLoadMore: () => void;
  onOpen: (item: DriveItem) => void;
  onToggle: (id: string) => void;
}

export function PhotosGrid({
  items,
  selected,
  hasMore,
  loadingMore,
  onLoadMore,
  onOpen,
  onToggle,
}: PhotosGridProps): ReactNode {
  const groups = useMemo(() => groupByMonthDay(items), [items]);
  const picking = selected.size > 0;

  return (
    <div className="photos-months">
      {groups.map((month) => (
        <section key={month.key} className="photos-month" aria-label={month.label}>
          <h2 className="photos-month-title">{month.label}</h2>
          {month.days.map((day) => (
            <div key={day.key} className="photos-day">
              <h3 className="photos-day-title">{day.label}</h3>
              <div className="photos-grid">
                {day.items.map((item) => (
                  <PhotoTile
                    key={item.id}
                    item={item}
                    picking={picking}
                    selected={selected.has(item.id)}
                    onOpen={onOpen}
                    onToggle={onToggle}
                  />
                ))}
              </div>
            </div>
          ))}
        </section>
      ))}
      {hasMore && (
        <div className="photos-more">
          <Button variant="outline" disabled={loadingMore} onClick={onLoadMore}>
            {loadingMore ? 'Загружаем…' : 'Показать ещё'}
          </Button>
        </div>
      )}
    </div>
  );
}
