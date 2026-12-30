/** «Фото» (D-1253): чистка снимков на устройстве — дубли, похожие, размытые и скрины. */
import { Button, DotIcon, EmptyState, Note, Segmented, Sheet } from '@qubite/ui';
import { useEffect, useMemo, useRef, useState, type ReactNode } from 'react';
import { ownDrive, type DriveItem, type DriveSource } from '../drive/api';
import { sizeText } from '../drive/model';
import {
  analyzeItems,
  buildCleanupGroups,
  CLEANUP_LIMITATIONS,
  cleanupCounts,
  isImageItem,
  PHOTO_KIND_LABEL,
  type CleanupScan,
  type PhotoEntry,
  type PhotoGroup,
  type PhotoKind,
} from './cleanup';
import { shotCount } from './model';
import './photo-cleanup.css';

/** Откуда брать превью и байты снимков; по умолчанию — свой Диск. */
export type PhotoCleanupSource = Pick<DriveSource, 'picture' | 'content'>;

export interface PhotoCleanupProps {
  /** Открыто ли окно чистки. */
  open: boolean;
  /** Снимки из ленты «Фото»: проверяются только изображения. */
  items: readonly DriveItem[];
  /** Закрыть окно. */
  onClose: () => void;
  /** Перенести выбранные снимки в корзину (получает только их id). */
  onTrash: (ids: string[]) => void | Promise<void>;
  /** Вернуть перенесённые из корзины; без него кнопка возврата не показывается. */
  onRestore?: (ids: string[]) => void | Promise<void>;
  /** Свои адреса превью/контента; по умолчанию пользовательский Диск. */
  source?: PhotoCleanupSource;
}

const ORDER: readonly PhotoKind[] = ['duplicate', 'similar', 'blurred', 'screenshot'];

type Phase = 'idle' | 'scanning' | 'ready' | 'cancelled' | 'error';

function imageUrl(item: DriveItem, source: PhotoCleanupSource, large = false): string {
  if (large) return source.picture(item, true) ?? source.picture(item) ?? source.content(item);
  return source.picture(item) ?? source.content(item);
}

function errorText(error: unknown, fallback: string): string {
  return error instanceof Error && error.message.trim() ? error.message : fallback;
}

function PhotoCard({
  entry,
  source,
  selected,
  original,
  onToggle,
  onPreview,
}: {
  entry: PhotoEntry;
  source: PhotoCleanupSource;
  selected: boolean;
  original: boolean;
  onToggle: (id: string) => void;
  onPreview: (id: string) => void;
}): ReactNode {
  const { item, signature } = entry;
  return (
    <article
      className="photo-cleanup-card"
      data-photo-id={item.id}
      data-selected={selected ? 'true' : undefined}
    >
      <button
        type="button"
        className="photo-cleanup-thumb"
        aria-label={`Предпросмотр: ${item.name}`}
        onClick={() => onPreview(item.id)}
      >
        <img src={imageUrl(item, source)} alt="" loading="lazy" decoding="async" />
      </button>
      <div className="photo-cleanup-info">
        <p className="photo-cleanup-name">{item.name}</p>
        <p className="photo-cleanup-meta">
          {sizeText(signature.bytes)}
          {signature.width > 0 && signature.height > 0
            ? ` · ${signature.width}×${signature.height}`
            : ''}
        </p>
        {original && <span className="photo-cleanup-tag">оставляем</span>}
      </div>
      <button
        type="button"
        className="photo-cleanup-check"
        aria-label={selected ? `Снять выбор: ${item.name}` : `Выбрать: ${item.name}`}
        aria-pressed={selected}
        onClick={() => onToggle(item.id)}
      >
        <span>{selected && <DotIcon name="check" size={14} />}</span>
      </button>
    </article>
  );
}

function GroupBlock({
  group,
  source,
  selected,
  onToggle,
  onPreview,
}: {
  group: PhotoGroup;
  source: PhotoCleanupSource;
  selected: ReadonlySet<string>;
  onToggle: (id: string) => void;
  onPreview: (id: string) => void;
}): ReactNode {
  const keeper = group.items[0]?.item.id;
  const multiple = group.items.length > 1;
  return (
    <section className="photo-cleanup-group" aria-label={PHOTO_KIND_LABEL[group.kind]}>
      <p className="photo-cleanup-group-reason">{group.reason}</p>
      <div className="photo-cleanup-cards">
        {group.items.map((entry) => (
          <PhotoCard
            key={entry.item.id}
            entry={entry}
            source={source}
            selected={selected.has(entry.item.id)}
            original={multiple && entry.item.id === keeper}
            onToggle={onToggle}
            onPreview={onPreview}
          />
        ))}
      </div>
    </section>
  );
}

/**
 * Окно «Чистка фото»: локально в браузере ищет дубли, похожие, размытые снимки и скрины.
 * Ничего не удаляет сама: выбранное пользователем уходит в корзину только после подтверждения,
 * а после переноса можно вернуть снимки, если передан `onRestore`.
 */
export function PhotoCleanup({
  open,
  items,
  onClose,
  onTrash,
  onRestore,
  source = ownDrive,
}: PhotoCleanupProps): ReactNode {
  const [phase, setPhase] = useState<Phase>(open ? 'scanning' : 'idle');
  const [scan, setScan] = useState<CleanupScan | null>(null);
  const [progress, setProgress] = useState({ done: 0, total: 0 });
  const [runId, setRunId] = useState(0);
  const [wasOpen, setWasOpen] = useState(open);
  const [view, setView] = useState<PhotoKind>('duplicate');
  const [selected, setSelected] = useState<ReadonlySet<string>>(new Set());
  const [trashedIds, setTrashedIds] = useState<string[]>([]);
  const [previewId, setPreviewId] = useState<string | null>(null);
  const [confirmOpen, setConfirmOpen] = useState(false);
  const [trashing, setTrashing] = useState(false);
  const [trashError, setTrashError] = useState<string | null>(null);
  const [restoring, setRestoring] = useState(false);
  const [restoreError, setRestoreError] = useState<string | null>(null);

  const controllerRef = useRef<AbortController | null>(null);
  const itemsRef = useRef(items);

  const resetForScan = () => {
    setPhase('scanning');
    setScan(null);
    setProgress({ done: 0, total: 0 });
    setView('duplicate');
    setSelected(new Set());
    setTrashedIds([]);
    setPreviewId(null);
    setConfirmOpen(false);
    setTrashError(null);
    setRestoreError(null);
  };

  if (open !== wasOpen) {
    setWasOpen(open);
    if (open) resetForScan();
  }

  useEffect(() => {
    itemsRef.current = items;
  }, [items]);

  useEffect(() => {
    if (!open) return;
    const controller = new AbortController();
    controllerRef.current = controller;
    let active = true;

    void analyzeItems(itemsRef.current, {
      source,
      signal: controller.signal,
      onProgress: (done, total) => {
        if (active) setProgress({ done, total });
      },
    })
      .then((result) => {
        if (!active) return;
        setScan(result);
        setPhase('ready');
      })
      .catch((error: unknown) => {
        if (!active) return;
        if (controller.signal.aborted || (error instanceof Error && error.name === 'AbortError')) {
          setPhase('cancelled');
        } else {
          setPhase('error');
        }
      });

    return () => {
      active = false;
      controller.abort();
      if (controllerRef.current === controller) controllerRef.current = null;
    };
  }, [open, source, runId]);

  const restart = () => {
    resetForScan();
    setRunId((n) => n + 1);
  };

  const entries = useMemo(() => scan?.images ?? [], [scan]);
  const failed = scan?.failed ?? [];
  const skipped = scan?.skipped ?? [];
  const available = useMemo(
    () => entries.filter((entry) => !trashedIds.includes(entry.item.id)),
    [entries, trashedIds],
  );
  const groups = useMemo(() => buildCleanupGroups(available), [available]);
  const counts = useMemo(() => cleanupCounts(groups), [groups]);
  const visibleKind: PhotoKind =
    counts[view] > 0 ? view : (ORDER.find((kind) => counts[kind] > 0) ?? view);
  const shownGroups = groups.filter((group) => group.kind === visibleKind);
  const previewEntry = available.find((entry) => entry.item.id === previewId) ?? null;
  const selectedEntries = available.filter((entry) => selected.has(entry.item.id));

  const toggleSelected = (id: string) => {
    setSelected((prev) => {
      const next = new Set(prev);
      if (next.has(id)) next.delete(id);
      else next.add(id);
      return next;
    });
  };

  const clearSelection = () => setSelected(new Set());

  const restoreTrashed = async () => {
    if (!onRestore || trashedIds.length === 0 || restoring) return;
    const ids = [...trashedIds];
    setRestoring(true);
    setRestoreError(null);
    try {
      await onRestore(ids);
      setTrashedIds([]);
    } catch (error) {
      setRestoreError(errorText(error, 'Не удалось вернуть снимки из корзины'));
    } finally {
      setRestoring(false);
    }
  };

  const confirmTrash = async () => {
    if (trashing) return;
    const ids = selectedEntries.map((entry) => entry.item.id);
    if (ids.length === 0) return;
    setTrashing(true);
    setTrashError(null);
    try {
      await onTrash(ids);
      setTrashedIds((prev) => Array.from(new Set([...prev, ...ids])));
      setSelected(new Set());
      setPreviewId((current) => (current && ids.includes(current) ? null : current));
      setConfirmOpen(false);
    } catch (error) {
      setTrashError(errorText(error, 'Не удалось перенести снимки в корзину'));
    } finally {
      setTrashing(false);
    }
  };

  const scanning = phase === 'scanning';
  const progressRatio =
    progress.total > 0 ? Math.min(1, Math.max(0, progress.done / progress.total)) : 0;

  const footer =
    phase === 'ready' && groups.length > 0 ? (
      <div className="photo-cleanup-footer">
        <span className="photo-cleanup-chosen">Выбрано: {selectedEntries.length}</span>
        <div className="photo-cleanup-actions">
          <Button
            size="sm"
            variant="quiet"
            disabled={selectedEntries.length === 0}
            onClick={clearSelection}
          >
            Снять выбор
          </Button>
          <Button
            size="sm"
            variant="fill"
            disabled={selectedEntries.length === 0 || trashing}
            onClick={() => setConfirmOpen(true)}
          >
            В корзину ({selectedEntries.length})
          </Button>
        </div>
      </div>
    ) : undefined;

  return (
    <>
      <Sheet open={open} onClose={onClose} title="Чистка фото" footer={footer}>
        <div className="photo-cleanup" data-obj="photo-cleanup">
          <Note tone="info">
            Проверяем снимки в браузере — без облака и ИИ. Ничего не удаляется само: в корзину уйдёт
            только выбранное после подтверждения.
          </Note>

          <details className="photo-cleanup-limits">
            <summary>Что проверяем и ограничения</summary>
            <ul>
              {CLEANUP_LIMITATIONS.map((line) => (
                <li key={line}>{line}</li>
              ))}
            </ul>
          </details>

          {trashedIds.length > 0 && (
            <div className="photo-cleanup-undo" role="status">
              <div className="photo-cleanup-undo-text">
                <p>
                  В корзину: {shotCount(trashedIds.length)}. Навсегда ничего не удалено — вернуть
                  можно из корзины Диска.
                </p>
                {restoreError && <Note tone="bad">{restoreError}</Note>}
              </div>
              {onRestore && (
                <Button
                  size="sm"
                  variant="outline"
                  disabled={restoring}
                  onClick={() => void restoreTrashed()}
                >
                  {restoring ? 'Возвращаем…' : 'Вернуть из корзины'}
                </Button>
              )}
            </div>
          )}

          {(phase === 'idle' || scanning) && (
            <div className="photo-cleanup-scan">
              <p className="photo-cleanup-status" role="status">
                {progress.total > 0
                  ? `Проверяем снимки: ${progress.done} из ${progress.total}…`
                  : 'Готовим проверку снимков…'}
              </p>
              <div
                className="photo-cleanup-bar"
                role="progressbar"
                aria-label="Ход проверки снимков"
                aria-valuemin={0}
                aria-valuemax={Math.max(1, progress.total)}
                aria-valuenow={progress.done}
              >
                <span style={{ transform: `scaleX(${progressRatio})` }} />
              </div>
              <Button size="sm" variant="quiet" onClick={() => controllerRef.current?.abort()}>
                Остановить проверку
              </Button>
            </div>
          )}

          {phase === 'cancelled' && (
            <div className="photo-cleanup-state">
              <Note tone="info">Проверка отменена. Ничего не изменилось.</Note>
              <Button size="sm" variant="outline" onClick={restart}>
                Проверить заново
              </Button>
            </div>
          )}

          {phase === 'error' && (
            <div className="photo-cleanup-state">
              <Note tone="bad">Не удалось проверить снимки. Попробуй ещё раз.</Note>
              <Button size="sm" variant="outline" onClick={restart}>
                Проверить заново
              </Button>
            </div>
          )}

          {phase === 'ready' && scan && (
            <>
              <p className="photo-cleanup-summary">
                Проверено: {shotCount(entries.length)}
                {skipped.length > 0 ? ` · пропущено файлов: ${skipped.length}` : ''}
                {failed.length > 0 ? ` · не прочитано: ${failed.length}` : ''}
              </p>

              {skipped.length > 0 && (
                <Note>Видео, папки и другие файлы не проверяем: {skipped.length} пропущено.</Note>
              )}

              {failed.length > 0 && (
                <Note tone="warn">
                  Не удалось прочитать {shotCount(failed.length)}:{' '}
                  {failed
                    .slice(0, 3)
                    .map((one) => one.name)
                    .join(', ')}
                  {failed.length > 3 ? ` и ещё ${failed.length - 3}` : ''}. Формат не поддерживается
                  браузером или файл недоступен.
                </Note>
              )}

              {entries.length === 0 ? (
                <EmptyState
                  kind="neit"
                  title={
                    items.some((item) => isImageItem(item))
                      ? 'Снимки не удалось прочитать'
                      : 'Нет снимков для проверки'
                  }
                  hint={
                    items.some((item) => isImageItem(item))
                      ? 'Попробуй другой браузер: здесь не получилось открыть изображения для разбора.'
                      : 'В ленте только видео, папки или другие файлы — их чистка фото не трогает.'
                  }
                >
                  <Button size="sm" variant="outline" onClick={restart}>
                    Попробовать снова
                  </Button>
                </EmptyState>
              ) : groups.length === 0 ? (
                <EmptyState
                  kind="neit"
                  title={
                    available.length === 0
                      ? 'Все проверенные снимки уже в корзине'
                      : 'Нечего чистить'
                  }
                  hint={
                    available.length === 0
                      ? 'Вернуть их можно из корзины Диска или кнопкой выше.'
                      : `Проверено ${shotCount(entries.length)} — дублей, похожих, размытых и скринов не нашлось.`
                  }
                />
              ) : previewEntry ? (
                <section className="photo-cleanup-preview" aria-label="Предпросмотр снимка">
                  <div className="photo-cleanup-preview-head">
                    <div className="photo-cleanup-info">
                      <p className="photo-cleanup-name">{previewEntry.item.name}</p>
                      <p className="photo-cleanup-meta">
                        {sizeText(previewEntry.signature.bytes)}
                        {previewEntry.signature.width > 0 && previewEntry.signature.height > 0
                          ? ` · ${previewEntry.signature.width}×${previewEntry.signature.height}`
                          : ''}
                      </p>
                    </div>
                    <Button size="sm" variant="quiet" onClick={() => setPreviewId(null)}>
                      Назад к списку
                    </Button>
                  </div>
                  <img
                    className="photo-cleanup-preview-img"
                    src={imageUrl(previewEntry.item, source, true)}
                    alt={previewEntry.item.name}
                  />
                </section>
              ) : (
                <div className="photo-cleanup-results">
                  <Segmented
                    label="Категории чистки"
                    value={visibleKind}
                    options={ORDER.map((kind) => ({
                      value: kind,
                      label: PHOTO_KIND_LABEL[kind],
                      count: counts[kind],
                    }))}
                    onChange={(next) => {
                      setView(next);
                      setPreviewId(null);
                    }}
                    wrap
                  />
                  {shownGroups.length === 0 ? (
                    <Note>В этом разделе пока пусто — выбери другую вкладку.</Note>
                  ) : (
                    shownGroups.map((group) => (
                      <GroupBlock
                        key={group.id}
                        group={group}
                        source={source}
                        selected={selected}
                        onToggle={toggleSelected}
                        onPreview={setPreviewId}
                      />
                    ))
                  )}
                </div>
              )}
            </>
          )}
        </div>
      </Sheet>

      <Sheet
        open={confirmOpen}
        onClose={() => {
          if (!trashing) setConfirmOpen(false);
        }}
        title="Перенести в корзину?"
      >
        <div className="photo-cleanup-confirm">
          <Note tone="info">
            В корзину Диска уйдут только отмеченные снимки — {shotCount(selectedEntries.length)}.
            Навсегда они не удаляются, вернуть можно из корзины.
          </Note>
          {selectedEntries.length > 0 && (
            <ul className="photo-cleanup-confirm-list">
              {selectedEntries.slice(0, 6).map((entry) => (
                <li key={entry.item.id}>{entry.item.name}</li>
              ))}
              {selectedEntries.length > 6 && <li>и ещё {selectedEntries.length - 6}</li>}
            </ul>
          )}
          {trashError && <Note tone="bad">{trashError}</Note>}
          <div className="photo-cleanup-confirm-actions">
            <Button
              variant="quiet"
              disabled={trashing}
              onClick={() => {
                setTrashError(null);
                setConfirmOpen(false);
              }}
            >
              Отмена
            </Button>
            <Button
              variant="fill"
              disabled={trashing || selectedEntries.length === 0}
              onClick={() => void confirmTrash()}
            >
              {trashing ? 'Переносим…' : 'Перенести в корзину'}
            </Button>
          </div>
        </div>
      </Sheet>
    </>
  );
}
