/** «Диск» (DRIVE-001): плашка загрузок над нижним меню и зона перетаскивания файлов. */
import { loop, MASS, project } from '@qubite/motion';
import { Button, DotIcon, settleSwipe, swipe, useSpring } from '@qubite/ui';
import { useEffect, useId, useRef, useState, type DragEvent, type ReactNode } from 'react';
import { createPortal } from 'react-dom';
import { sizeText } from './model';
import {
  addFiles,
  addFolders,
  dropContents,
  useUploads,
  type DropContents,
  type PendingUpload,
  type UploadEntry,
  type UploadsView,
} from './uploads';
import './uploads.css';

/** Потянул плашку вниз дальше этого — она уезжает; раньше — пружиной назад. */
const CLOSE = 40;
/** Повторное нажатие раньше этого — промах по строке, по которой только что нажали. */
const ACTION_LOCK = 300;
/** После отмены строка исчезает, а после «Продолжить»/«Ещё раз» кнопка меняется на «Пауза»; двойной щелчок бывает до 0,7 с. */
const MISCLICK_LOCK = 700;

type RowAction = 'pause' | 'resume' | 'retry' | 'cancel';

/** Плашка загрузок. Очередь живёт вне React, поэтому переход между разделами её не прерывает. */
export function DriveUploads() {
  const view = useUploads();
  const { items, pending, batch } = view;
  /** Какую загрузку свернули свайпом: при новой работе (другой batch) плашка снова видна. */
  const [dismissed, setDismissed] = useState<number | null>(null);
  /** Какой batch развёрнут: следующая загрузка снова показывается свёрнутой. */
  const [opened, setOpened] = useState<number | null>(null);
  const listId = useId();
  const box = useRef<HTMLDivElement>(null);
  const closing = useRef(false);
  /** Последнее нажатие в списке: второе быстрое нажатие не должно попасть в новую кнопку на том же месте. */
  const lastAct = useRef<{ kind: RowAction; key: string; at: number }>({
    kind: 'cancel',
    key: '',
    at: 0,
  });
  const act = (kind: RowAction, key: string, run: () => void) => {
    const now = Date.now();
    const last = lastAct.current;
    const since = now - last.at;
    if (since < ACTION_LOCK) return;
    if (since < MISCLICK_LOCK) {
      // После отмены соседняя строка встала на то же место — её «Отменить» не принимаем.
      if (last.kind === 'cancel' && kind === 'cancel') return;
      // После «Продолжить»/«Ещё раз» на месте нажатой кнопки появилась «Пауза» той же строки.
      if ((last.kind === 'resume' || last.kind === 'retry') && last.key === key) return;
    }
    lastAct.current = { kind, key, at: now };
    run();
  };

  const hidden = dismissed === batch;
  const open = opened === batch && items.length > 0;
  const visible = (items.length > 0 || pending.length > 0) && !hidden;

  const s = useSpring(0, MASS.sheet, (v) => {
    const el = box.current;
    if (!el) return;
    if (v <= 0.001) {
      el.style.transform = '';
      el.style.opacity = '';
    } else {
      el.style.transform = `translateY(${(v * 100).toFixed(2)}%)`;
      el.style.opacity = v > 0.6 ? (1 - (v - 0.6) / 0.4).toFixed(3) : '';
    }
    if (closing.current && v > 0.97) {
      closing.current = false;
      setDismissed(batch);
    }
  });

  // Новая порция работы всегда показывает плашку и приходит свёрнутой.
  useEffect(() => {
    closing.current = false;
    loop().set(s, 0);
  }, [batch, s]);

  // Спрятанную плашку возвращаем в начало координат, чтобы следующая появилась на месте.
  useEffect(() => {
    if (hidden) {
      closing.current = false;
      loop().set(s, 0);
    }
  }, [hidden, s]);

  useEffect(() => {
    const el = box.current;
    if (!visible || !el) return;
    let height = 1;
    return swipe(el, {
      axis: 'y',
      direction: 1,
      // Страница за плашкой не должна забирать жест, а прокрученный список — закрывать плашку.
      scrollBoundary: (target) => target.closest('.drive-uploads') ?? el,
      onStart: () => {
        height = Math.max(1, el.offsetHeight);
        closing.current = false;
      },
      onMove: (distance) => {
        loop().hold(s, Math.min(1, Math.max(0, distance / height)), 0);
      },
      onEnd: (distance, velocity) => {
        if (distance >= CLOSE || (distance >= 10 && project(distance, velocity) >= CLOSE)) {
          closing.current = true;
          loop().to(s, 1);
        } else {
          settleSwipe(s, 0);
        }
      },
      onCancel: () => settleSwipe(s, 0),
    });
  }, [visible, s]);

  if (!visible) return null;

  const running = items.filter(
    (item) => item.status === 'uploading' || item.status === 'checking',
  ).length;
  const failed = items.filter((item) => item.status === 'failed').length;
  const done = items.filter((item) => item.status === 'done').length;
  const totalSize = items.reduce((sum, item) => sum + item.size, 0);
  const loadedSize = items.reduce((sum, item) => sum + Math.min(item.size, item.loaded), 0);
  const ratio = totalSize === 0 ? 1 : Math.min(1, loadedSize / totalSize);
  const percent = Math.round(ratio * 100);
  const allDone = items.length > 0 && done === items.length;
  const title = allDone
    ? 'Готово'
    : running === 0 && failed > 0
      ? `Не загружено: ${failed}`
      : `Загружаю ${running} из ${items.length} · ${percent} %`;

  return createPortal(
    <div ref={box} className="drive-uploads" data-done={allDone || undefined}>
      {items.length > 0 && (
        <div className="drive-uploads-head">
          <Button
            variant="quiet"
            size="sm"
            dot={false}
            className="drive-uploads-open"
            aria-expanded={open}
            aria-controls={open ? listId : undefined}
            onClick={() => setOpened((value) => (value === batch ? null : batch))}
          >
            <span className="drive-uploads-title">{title}</span>
            <span className="drive-uploads-caret" aria-hidden="true">
              <DotIcon name="down" size={16} />
            </span>
          </Button>
          <span className="drive-uploads-bar" aria-hidden="true">
            <i style={{ transform: `scaleX(${ratio.toFixed(4)})` }} />
          </span>
        </div>
      )}
      {pending.length > 0 && (
        <div className="drive-uploads-pending">
          {pending.map((one) => (
            <PendingCard
              key={one.key}
              pending={one}
              act={act}
              onChoose={view.choose}
              onCancel={view.cancel}
            />
          ))}
        </div>
      )}
      {open && (
        <ul id={listId} className="drive-uploads-list" role="list">
          {items.map((one) => (
            <Row key={one.key} item={one} view={view} act={act} />
          ))}
        </ul>
      )}
    </div>,
    document.body,
  );
}

function PendingCard({
  pending,
  act,
  onChoose,
  onCancel,
}: {
  pending: PendingUpload;
  act: (kind: RowAction, key: string, run: () => void) => void;
  onChoose: UploadsView['choose'];
  onCancel: UploadsView['cancel'];
}) {
  const input = useRef<HTMLInputElement>(null);
  return (
    <div className="drive-uploads-pending-card">
      <p className="drive-uploads-pending-text">
        {`Не закончено: ${pending.name}, ${sizeText(pending.loaded)} из ${sizeText(pending.size)}. Выберите тот же файл, и загрузка продолжится`}
      </p>
      {pending.message && (
        <p className="drive-uploads-error">
          <span className="q-dot" aria-hidden="true" />
          <span>{pending.message}</span>
        </p>
      )}
      <input
        ref={input}
        type="file"
        className="drive-uploads-file"
        aria-label={`Выбрать файл: ${pending.name}`}
        tabIndex={-1}
        onChange={(e) => {
          const file = e.currentTarget.files?.[0];
          e.currentTarget.value = '';
          if (file) onChoose(pending.key, file);
        }}
      />
      <div className="drive-uploads-pending-act">
        <Button size="sm" variant="outline" onClick={() => input.current?.click()}>
          Выбрать файл
        </Button>
        <Button
          variant="quiet"
          size="sm"
          dot={false}
          onClick={() => act('cancel', pending.key, () => onCancel(pending.key))}
        >
          Отменить
        </Button>
      </div>
    </div>
  );
}

function Row({
  item,
  view,
  act,
}: {
  item: UploadEntry;
  view: UploadsView;
  act: (kind: RowAction, key: string, run: () => void) => void;
}) {
  const ratio = item.size === 0 ? 1 : Math.min(1, item.loaded / item.size);
  const percent = Math.round(ratio * 100);
  const speed = item.status === 'uploading' && item.speed > 0 ? ` · ${sizeText(item.speed)}/с` : '';
  const meta =
    item.status === 'checking'
      ? 'Проверяю…'
      : item.status === 'done'
        ? 'Готово'
        : `${percent} %${speed}`;
  return (
    <li className="drive-uploads-row" data-status={item.status}>
      <div className="drive-uploads-row-top">
        <span className="drive-uploads-name">{item.name}</span>
        <span className="drive-uploads-meta">{meta}</span>
      </div>
      <span className="drive-uploads-bar" aria-hidden="true">
        <i style={{ transform: `scaleX(${ratio.toFixed(4)})` }} />
      </span>
      {item.status === 'failed' && item.message && (
        <p className="drive-uploads-error">
          <span className="q-dot" aria-hidden="true" />
          <span>{item.message}</span>
        </p>
      )}
      <RowActions item={item} view={view} act={act} />
    </li>
  );
}

function RowActions({
  item,
  view,
  act,
}: {
  item: UploadEntry;
  view: UploadsView;
  act: (kind: RowAction, key: string, run: () => void) => void;
}) {
  if (item.status === 'done') return null;
  return (
    <div className="drive-uploads-act">
      {item.status === 'failed' && (
        <Button
          variant="outline"
          size="sm"
          onClick={() => act('retry', item.key, () => view.retry(item.key))}
        >
          Ещё раз
        </Button>
      )}
      {item.status === 'paused' && (
        <Button
          variant="quiet"
          size="sm"
          dot={false}
          onClick={() => act('resume', item.key, () => view.resume(item.key))}
        >
          Продолжить
        </Button>
      )}
      {(item.status === 'waiting' || item.status === 'uploading') && (
        <Button
          variant="quiet"
          size="sm"
          dot={false}
          onClick={() => act('pause', item.key, () => view.pause(item.key))}
        >
          Пауза
        </Button>
      )}
      <Button
        variant="quiet"
        size="sm"
        dot={false}
        onClick={() => act('cancel', item.key, () => view.cancel(item.key))}
      >
        Отменить
      </Button>
    </div>
  );
}

/** Файлы из системы: у текста, ссылок и своих карточек таких типов нет. */
function hasFiles(dt: DataTransfer | null): dt is DataTransfer {
  if (!dt) return false;
  // В Firefox types бывает списком, а не массивом — приводим к массиву.
  const types = Array.from(dt.types);
  return types.includes('Files') || types.includes('application/x-moz-file');
}

/** Область, куда можно бросить файлы и папки; рамка появляется только для файлов из системы. */
export function DriveDrop({ parent, children }: { parent: string | null; children: ReactNode }) {
  const [over, setOver] = useState(false);
  const depth = useRef(0);

  const onDragEnter = (e: DragEvent<HTMLDivElement>) => {
    if (!hasFiles(e.dataTransfer)) return;
    e.preventDefault();
    e.dataTransfer.dropEffect = 'copy';
    depth.current += 1;
    setOver(true);
  };

  const onDragOver = (e: DragEvent<HTMLDivElement>) => {
    if (!hasFiles(e.dataTransfer)) return;
    e.preventDefault();
    e.dataTransfer.dropEffect = 'copy';
    setOver(true);
  };

  const onDragLeave = () => {
    if (depth.current === 0) return;
    depth.current -= 1;
    if (depth.current === 0) setOver(false);
  };

  const onDrop = (e: DragEvent<HTMLDivElement>) => {
    const dt = e.dataTransfer;
    if (!hasFiles(dt)) return;
    e.preventDefault();
    depth.current = 0;
    setOver(false);
    // Дерево снимаем сразу, пока DataTransfer ещё жив: после await он уже пуст.
    const contents = dropContents(dt).catch((): DropContents => ({ files: [], folders: [] }));
    void (async () => {
      try {
        const { files, folders } = await contents;
        if (folders.length > 0) await addFolders(folders, parent);
        if (files.length > 0) addFiles(files, parent);
      } catch {
        // Ошибка очереди не должна ронять страницу.
      }
    })();
  };

  return (
    <div
      className="drive-drop"
      onDragEnter={onDragEnter}
      onDragOver={onDragOver}
      onDragLeave={onDragLeave}
      onDrop={onDrop}
    >
      {children}
      {/* В body: у оболочки сайта `will-change`, и внутри неё `fixed` считался бы от всей страницы. */}
      {createPortal(
        <div className="drive-drop-frame" data-on={over || undefined} aria-hidden="true">
          <span className="drive-drop-caption">Отпустите — загружу сюда</span>
        </div>,
        document.body,
      )}
    </div>
  );
}
