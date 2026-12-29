/** «Диск»: окна действий — новая папка, переименовать, переложить, подтверждение, путь. */
import { Button, DotIcon, Field, Note, Sheet, WIDE, useMedia } from '@qubite/ui';
import { Fragment, useState, type FormEvent, type ReactNode } from 'react';
import { say } from '../../auth/client';
import { useDriveActions, useDriveList, type DriveCrumb, type DriveItem } from './api';

/** Путь от корня: на телефоне длинный сжимается до «… / последняя». */
export function Crumbs({
  crumbs,
  wide,
  onGo,
}: {
  crumbs: DriveCrumb[];
  wide: boolean;
  onGo: (id: string | null) => void;
}): ReactNode {
  const last = crumbs[crumbs.length - 1];
  const parent = crumbs[crumbs.length - 2];
  if (!wide && crumbs.length > 1 && last) {
    return (
      <nav className="drive-crumbs" aria-label="Путь">
        <Button
          variant="quiet"
          size="sm"
          className="drive-crumb drive-crumb-dots"
          aria-label="На уровень выше"
          onClick={() => onGo(parent?.id ?? null)}
        >
          …
        </Button>
        <span className="drive-crumb-sep" aria-hidden="true">
          /
        </span>
        <span className="drive-crumb drive-crumb-current" aria-current="page">
          {last.name}
        </span>
      </nav>
    );
  }
  return (
    <nav className="drive-crumbs" aria-label="Путь">
      <Button variant="quiet" size="sm" className="drive-crumb" onClick={() => onGo(null)}>
        Диск
      </Button>
      {crumbs.map((crumb, index) => (
        <Fragment key={crumb.id}>
          <span className="drive-crumb-sep" aria-hidden="true">
            /
          </span>
          {index === crumbs.length - 1 ? (
            <span className="drive-crumb drive-crumb-current" aria-current="page">
              {crumb.name}
            </span>
          ) : (
            <Button
              variant="quiet"
              size="sm"
              className="drive-crumb"
              onClick={() => onGo(crumb.id)}
            >
              {crumb.name}
            </Button>
          )}
        </Fragment>
      ))}
    </nav>
  );
}

/** Новая папка в `parentId` (null — корень); созданную отдаёт экрану. */
export function NewFolderSheet({
  open,
  parentId,
  onClose,
  onDone,
}: {
  open: boolean;
  parentId: string | null;
  onClose: () => void;
  onDone?: (folder: DriveItem) => void;
}): ReactNode {
  const [wasOpen, setWasOpen] = useState(open);
  const [session, setSession] = useState(0);
  if (open !== wasOpen) {
    setWasOpen(open);
    // Новое открытие — новое тело: пустое поле и без прошлой ошибки.
    if (open) setSession((count) => count + 1);
  }
  return (
    <Sheet open={open} onClose={onClose} title="Новая папка">
      {open && (
        <NewFolderBody key={session} parentId={parentId} onClose={onClose} onDone={onDone} />
      )}
    </Sheet>
  );
}

function NewFolderBody({
  parentId,
  onClose,
  onDone,
}: {
  parentId: string | null;
  onClose: () => void;
  onDone: ((folder: DriveItem) => void) | undefined;
}): ReactNode {
  const [name, setName] = useState('');
  const { createFolder } = useDriveActions();
  const submit = (event: FormEvent) => {
    event.preventDefault();
    const trimmed = name.trim();
    if (!trimmed || createFolder.isPending) return;
    createFolder.mutate(
      { name: trimmed, parent_id: parentId },
      {
        onSuccess: (folder) => {
          onDone?.(folder);
          onClose();
        },
      },
    );
  };
  return (
    <form className="drive-form" onSubmit={submit}>
      <Field
        label="Имя папки"
        value={name}
        autoFocus
        maxLength={255}
        autoComplete="off"
        onChange={(event) => setName(event.target.value)}
      />
      <Button type="submit" variant="fill" disabled={!name.trim() || createFolder.isPending}>
        Создать
      </Button>
      {createFolder.isError && <Note tone="bad">{say(createFolder.error)}</Note>}
    </form>
  );
}

/** Переименование; `item === null` — окно закрыто. */
export function RenameSheet({
  item,
  onClose,
  onDone,
}: {
  item: DriveItem | null;
  onClose: () => void;
  onDone?: (item: DriveItem) => void;
}): ReactNode {
  const open = item !== null;
  const [wasOpen, setWasOpen] = useState(open);
  const [session, setSession] = useState(0);
  if (open !== wasOpen) {
    setWasOpen(open);
    // Новое открытие — новое тело: имя текущего файла, без прошлой ошибки.
    if (open) setSession((count) => count + 1);
  }
  return (
    <Sheet open={open} onClose={onClose} title="Переименовать">
      {item !== null && (
        <RenameBody key={`${session}:${item.id}`} item={item} onClose={onClose} onDone={onDone} />
      )}
    </Sheet>
  );
}

function RenameBody({
  item,
  onClose,
  onDone,
}: {
  item: DriveItem;
  onClose: () => void;
  onDone: ((item: DriveItem) => void) | undefined;
}): ReactNode {
  const [name, setName] = useState(item.name);
  const { change } = useDriveActions();
  const trimmed = name.trim();
  const unchanged = trimmed === item.name;
  const submit = (event: FormEvent) => {
    event.preventDefault();
    if (!trimmed || unchanged || change.isPending) return;
    change.mutate(
      { id: item.id, name: trimmed },
      {
        onSuccess: (updated) => {
          onDone?.(updated);
          onClose();
        },
      },
    );
  };
  return (
    <form className="drive-form" onSubmit={submit}>
      <Field
        label="Новое имя"
        value={name}
        autoFocus
        maxLength={255}
        autoComplete="off"
        onChange={(event) => setName(event.target.value)}
      />
      <Button type="submit" variant="fill" disabled={!trimmed || unchanged || change.isPending}>
        Сохранить
      </Button>
      {change.isError && <Note tone="bad">{say(change.error)}</Note>}
    </form>
  );
}

/** Перекладывание выбранного; `items === null` — окно закрыто. */
export function MoveSheet({
  items,
  onClose,
  onDone,
  onMove,
  movePending = false,
}: {
  items: DriveItem[] | null;
  onClose: () => void;
  onDone?: (target: string | null) => void;
  /** Сам переезд с тостом и откатом: его делает экран, чтобы тем же пользовалось перетаскивание. */
  onMove: (targets: DriveItem[], target: string | null, onMoved?: () => void) => void;
  movePending?: boolean;
}): ReactNode {
  const open = items !== null;
  const [wasOpen, setWasOpen] = useState(open);
  const [session, setSession] = useState(0);
  if (open !== wasOpen) {
    setWasOpen(open);
    // Новое открытие — новое тело: путь начинается с корня, даже если прошлое окно ещё уходит.
    if (open) setSession((count) => count + 1);
  }
  return (
    <Sheet open={open} onClose={onClose} title="Переложить">
      {items !== null && (
        <MoveBody
          key={session}
          items={items}
          onClose={onClose}
          onDone={onDone}
          onMove={onMove}
          movePending={movePending}
        />
      )}
    </Sheet>
  );
}

function MoveBody({
  items,
  onClose,
  onDone,
  onMove,
  movePending,
}: {
  items: DriveItem[];
  onClose: () => void;
  onDone: ((target: string | null) => void) | undefined;
  onMove: (targets: DriveItem[], target: string | null, onMoved?: () => void) => void;
  movePending: boolean;
}) {
  const wide = useMedia(WIDE);
  // Путь ведём по выбранным папкам, а не по ответам сервера: на медленной сети старая
  // страница списка не должна показывать чужой путь и уводить файл не туда.
  const [trail, setTrail] = useState<DriveCrumb[]>([]);
  const at = trail[trail.length - 1]?.id ?? null;
  const [creating, setCreating] = useState(false);
  const list = useDriveList({ view: 'folder', sort: 'name', ...(at ? { parent: at } : {}) });
  // useDriveList держит прошлую страницу, пока грузится новая.
  const loading = list.isPending || (list.isPlaceholderData && list.isFetching);

  const moving = new Set(items.map((item) => item.id));
  const folders = (list.data?.pages.flatMap((page) => page.items) ?? []).filter(
    (item) => item.kind === 'folder' && !moving.has(item.id),
  );
  const nothingToDo = items.length === 0 || items.every((item) => (item.parent_id ?? null) === at);
  const enter = (folder: DriveItem) =>
    setTrail((prev) => [...prev, { id: folder.id, name: folder.name }]);
  const go = (id: string | null) => {
    if (id === null) {
      setTrail([]);
      return;
    }
    const index = trail.findIndex((crumb) => crumb.id === id);
    if (index >= 0) setTrail(trail.slice(0, index + 1));
  };

  const confirm = () => {
    if (nothingToDo || movePending || list.isError) return;
    const target = at;
    onMove(items, target, () => {
      onDone?.(target);
      onClose();
    });
  };

  return (
    <div className="drive-move">
      <Crumbs crumbs={trail} wide={wide} onGo={go} />
      {list.isError ? (
        <Note tone="bad">
          {say(list.error)}{' '}
          <Button size="sm" variant="quiet" onClick={() => void list.refetch()}>
            Ещё раз
          </Button>
        </Note>
      ) : loading ? (
        <p className="drive-state">Загружаю…</p>
      ) : folders.length === 0 ? (
        <p className="drive-hint">Папок здесь нет.</p>
      ) : (
        <ul className="drive-pick">
          {folders.map((folder) => (
            <li key={folder.id}>
              <Button variant="quiet" className="drive-pick-row" onClick={() => enter(folder)}>
                <span className="drive-glyph">
                  <DotIcon name="folder" />
                </span>
                <span className="drive-pick-name">{folder.name}</span>
              </Button>
            </li>
          ))}
        </ul>
      )}
      {!loading && !list.isError && list.hasNextPage && (
        <Button
          size="sm"
          variant="quiet"
          disabled={list.isFetchingNextPage}
          onClick={() => void list.fetchNextPage()}
        >
          Показать ещё
        </Button>
      )}
      <Button onClick={() => setCreating(true)}>Новая папка</Button>
      <Button
        variant="fill"
        disabled={nothingToDo || movePending || list.isError}
        onClick={confirm}
      >
        Переложить сюда
      </Button>
      <NewFolderSheet
        open={creating}
        parentId={at}
        onClose={() => setCreating(false)}
        onDone={(folder) => {
          setCreating(false);
          enter(folder);
        }}
      />
    </div>
  );
}

/** Подтверждение действия с опасным последствием; тексты передаёт экран. */
export function ConfirmSheet({
  open,
  title,
  text,
  confirmLabel,
  pending = false,
  onConfirm,
  onClose,
}: {
  open: boolean;
  title: string;
  text?: ReactNode;
  confirmLabel: string;
  pending?: boolean;
  onConfirm: () => void;
  onClose: () => void;
}): ReactNode {
  return (
    <Sheet open={open} onClose={onClose} title={title}>
      <div className="drive-form">
        {text && <p className="drive-hint">{text}</p>}
        <div className="drive-form-actions">
          <Button variant="quiet" onClick={onClose}>
            Отмена
          </Button>
          <Button variant="fill" disabled={pending} onClick={onConfirm}>
            {confirmLabel}
          </Button>
        </div>
      </div>
    </Sheet>
  );
}
