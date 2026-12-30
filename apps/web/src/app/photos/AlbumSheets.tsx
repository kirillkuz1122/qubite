/** Окна альбомов в «Фото»: создать, переименовать, добавить снимки в альбом, удалить альбом. */
import { Button, Field, Note, Sheet, useToast } from '@qubite/ui';
import { useState, type FormEvent, type ReactNode } from 'react';
import { say } from '../../auth/client';
import { usePhotoAlbumActions, type PhotoAlbum } from './api';
import { shotCount } from './model';

/** Создать новый альбом или переименовать существующий. */
export function AlbumNameSheet({
  open,
  album,
  initialIds,
  onClose,
  onCreated,
}: {
  open: boolean;
  album: PhotoAlbum | null;
  initialIds?: string[];
  onClose: () => void;
  onCreated?: (album: PhotoAlbum) => void;
}): ReactNode {
  const [wasOpen, setWasOpen] = useState(open);
  const [session, setSession] = useState(0);
  if (open !== wasOpen) {
    setWasOpen(open);
    if (open) setSession((n) => n + 1);
  }
  return (
    <Sheet open={open} onClose={onClose} title={album ? 'Переименовать альбом' : 'Новый альбом'}>
      {open && (
        <AlbumNameBody
          key={`${session}-${album?.id ?? 'new'}`}
          album={album}
          initialIds={initialIds}
          onClose={onClose}
          onCreated={onCreated}
        />
      )}
    </Sheet>
  );
}

function AlbumNameBody({
  album,
  initialIds,
  onClose,
  onCreated,
}: {
  album: PhotoAlbum | null;
  initialIds: string[] | undefined;
  onClose: () => void;
  onCreated: ((album: PhotoAlbum) => void) | undefined;
}): ReactNode {
  const [title, setTitle] = useState(album?.title ?? '');
  const { create, patch } = usePhotoAlbumActions();
  const toast = useToast();
  const pending = create.isPending || patch.isPending;
  const error = create.error ?? patch.error;

  const submit = (event: FormEvent) => {
    event.preventDefault();
    const trimmed = title.trim();
    if (!trimmed || pending) return;
    if (album) {
      patch.mutate(
        { id: album.id, title: trimmed },
        {
          onSuccess: () => {
            toast.show('Альбом переименован');
            onClose();
          },
        },
      );
    } else {
      create.mutate(
        { title: trimmed, ...(initialIds?.length ? { item_ids: initialIds } : {}) },
        {
          onSuccess: (created) => {
            toast.show(`Альбом «${created.title}» создан`);
            onCreated?.(created);
            onClose();
          },
        },
      );
    }
  };

  return (
    <form className="album-sheet-body" onSubmit={submit}>
      <Field
        label="Название альбома"
        value={title}
        autoFocus
        maxLength={120}
        autoComplete="off"
        placeholder="Например, Поездка или Конспекты"
        onChange={(event) => setTitle(event.target.value)}
      />
      {error && <Note tone="bad">{say(error)}</Note>}
      <div className="album-sheet-actions">
        <Button type="button" variant="quiet" onClick={onClose}>
          Отмена
        </Button>
        <Button type="submit" variant="fill" disabled={!title.trim() || pending}>
          {album ? 'Сохранить' : 'Создать'}
        </Button>
      </div>
    </form>
  );
}

/** Добавить выбранные снимки в существующий или новый альбом. */
export function PickAlbumSheet({
  open,
  ids,
  albums,
  onClose,
  onDone,
}: {
  open: boolean;
  ids: string[];
  albums: readonly PhotoAlbum[];
  onClose: () => void;
  onDone?: () => void;
}): ReactNode {
  const [wasOpen, setWasOpen] = useState(open);
  const [session, setSession] = useState(0);
  if (open !== wasOpen) {
    setWasOpen(open);
    if (open) setSession((n) => n + 1);
  }
  return (
    <Sheet open={open} onClose={onClose} title={`В альбом (${shotCount(ids.length)})`}>
      {open && (
        <PickAlbumBody key={session} ids={ids} albums={albums} onClose={onClose} onDone={onDone} />
      )}
    </Sheet>
  );
}

function PickAlbumBody({
  ids,
  albums,
  onClose,
  onDone,
}: {
  ids: string[];
  albums: readonly PhotoAlbum[];
  onClose: () => void;
  onDone: (() => void) | undefined;
}): ReactNode {
  const [newTitle, setNewTitle] = useState('');
  const { create, addItems } = usePhotoAlbumActions();
  const toast = useToast();
  const pending = create.isPending || addItems.isPending;
  const error = create.error ?? addItems.error;

  const pickExisting = (album: PhotoAlbum) => {
    if (pending) return;
    addItems.mutate(
      { id: album.id, ids },
      {
        onSuccess: () => {
          toast.show(`Добавлено в «${album.title}»`);
          onDone?.();
          onClose();
        },
      },
    );
  };

  const createWithItems = (event: FormEvent) => {
    event.preventDefault();
    const trimmed = newTitle.trim();
    if (!trimmed || pending) return;
    create.mutate(
      { title: trimmed, item_ids: ids },
      {
        onSuccess: (created) => {
          toast.show(`Создан альбом «${created.title}»`);
          onDone?.();
          onClose();
        },
      },
    );
  };

  return (
    <div className="album-sheet-body">
      {albums.length > 0 && (
        <div className="album-pick-list" role="list">
          {albums.map((album) => (
            <button
              key={album.id}
              type="button"
              className="album-pick-row"
              disabled={pending}
              onClick={() => pickExisting(album)}
            >
              <span className="album-name">{album.title}</span>
              <span className="album-count">{shotCount(album.count)}</span>
            </button>
          ))}
        </div>
      )}
      <form className="album-sheet-body" onSubmit={createWithItems}>
        <Field
          label={albums.length > 0 ? 'Или новый альбом' : 'Название нового альбома'}
          value={newTitle}
          maxLength={120}
          autoComplete="off"
          placeholder="Новый альбом…"
          onChange={(event) => setNewTitle(event.target.value)}
        />
        {error && <Note tone="bad">{say(error)}</Note>}
        <div className="album-sheet-actions">
          <Button type="button" variant="quiet" onClick={onClose}>
            Отмена
          </Button>
          <Button type="submit" variant="fill" disabled={!newTitle.trim() || pending}>
            Создать и добавить
          </Button>
        </div>
      </form>
    </div>
  );
}

/** Подтверждение удаления альбома (сами фото на Диске не затрагиваются). */
export function DeleteAlbumSheet({
  album,
  onClose,
  onDeleted,
}: {
  album: PhotoAlbum | null;
  onClose: () => void;
  onDeleted?: (id: string) => void;
}): ReactNode {
  const { removeAlbum } = usePhotoAlbumActions();
  const toast = useToast();

  const confirm = () => {
    if (!album || removeAlbum.isPending) return;
    const id = album.id;
    const title = album.title;
    removeAlbum.mutate(id, {
      onSuccess: () => {
        toast.show(`Альбом «${title}» удалён`);
        onDeleted?.(id);
        onClose();
      },
    });
  };

  return (
    <Sheet open={album !== null} onClose={onClose} title="Удалить альбом?">
      {album && (
        <div className="album-sheet-body">
          <Note>
            Альбом «{album.title}» исчезнет из списка, а сами фото и видео останутся на Диске и в
            общей ленте.
          </Note>
          {removeAlbum.error && <Note tone="bad">{say(removeAlbum.error)}</Note>}
          <div className="album-sheet-actions">
            <Button variant="quiet" onClick={onClose}>
              Отмена
            </Button>
            <Button variant="fill" disabled={removeAlbum.isPending} onClick={confirm}>
              Удалить альбом
            </Button>
          </div>
        </div>
      )}
    </Sheet>
  );
}
