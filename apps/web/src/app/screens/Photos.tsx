/** Раздел «Фото» (Этап 4, D-1253): лента по дням/месяцам, фильтры и альбомы поверх Диска. */
import {
  Button,
  DotIcon,
  EmptyState,
  IconButton,
  Menu,
  Note,
  Presence,
  Segmented,
  useToast,
  type MenuItem,
} from '@qubite/ui';
import { useNavigate, useRouterState } from '@tanstack/react-router';
import { useMemo, useRef, useState, type ReactNode } from 'react';
import { currentAccount } from '../../account';
import { say } from '../../auth/client';
import { ownDrive, useDriveActions, useDriveItem, type DriveItem } from '../drive/api';
import { DriveShare } from '../drive/DriveShare';
import { DriveUploads } from '../drive/DriveUploads';
import { DriveViewer } from '../drive/DriveViewer';
import { dayText, sizeText } from '../drive/model';
import { addContents } from '../drive/uploads';
import { AlbumNameSheet, DeleteAlbumSheet, PickAlbumSheet } from '../photos/AlbumSheets';
import {
  usePhotoAlbumActions,
  usePhotoAlbums,
  usePhotoTimeline,
  type PhotoAlbum,
  type PhotoFilter,
} from '../photos/api';
import { shotCount } from '../photos/model';
import { PhotoCleanup } from '../photos/PhotoCleanup';
import { PhotoBackup } from '../photos/PhotoBackup';
import { PhotosGrid } from '../photos/PhotosGrid';
import '../photos/photos.css';

type PhotosTab = PhotoFilter | 'albums';

const TABS: { value: PhotosTab; label: string }[] = [
  { value: 'all', label: 'Все' },
  { value: 'camera', label: 'Камера' },
  { value: 'screenshots', label: 'Скрины' },
  { value: 'videos', label: 'Видео' },
  { value: 'starred', label: 'Избранное' },
  { value: 'albums', label: 'Альбомы' },
];

const VALID_FILTERS = new Set<string>([
  'all',
  'camera',
  'screenshots',
  'videos',
  'starred',
  'albums',
]);

function parseTab(raw: unknown): PhotosTab {
  return typeof raw === 'string' && VALID_FILTERS.has(raw) ? (raw as PhotosTab) : 'all';
}

function saveLink(href: string) {
  const link = document.createElement('a');
  link.href = href;
  link.hidden = true;
  document.body.append(link);
  link.click();
  link.remove();
}

function AlbumsGrid({
  albums,
  onOpen,
  onRename,
  onDelete,
}: {
  albums: readonly PhotoAlbum[];
  onOpen: (id: string) => void;
  onRename: (album: PhotoAlbum) => void;
  onDelete: (album: PhotoAlbum) => void;
}): ReactNode {
  return (
    <div className="photos-albums" data-obj="photos-albums">
      {albums.map((album) => {
        const coverSrc =
          album.cover_item_id && album.cover_preview === 'ready'
            ? `/api/v1/drive/items/${encodeURIComponent(album.cover_item_id)}/picture`
            : null;
        const menuItems: MenuItem[] = [
          { label: 'Переименовать', icon: 'edit', onPick: () => onRename(album) },
          {
            label: 'Удалить альбом',
            icon: 'trash',
            tone: 'bad',
            onPick: () => onDelete(album),
          },
        ];
        return (
          <article key={album.id} className="album-card" data-album-id={album.id}>
            <button type="button" className="album-cover-btn" onClick={() => onOpen(album.id)}>
              <div className="album-cover">
                {coverSrc ? (
                  <img src={coverSrc} alt={album.title} loading="lazy" decoding="async" />
                ) : (
                  <DotIcon name="image" size={28} />
                )}
              </div>
            </button>
            <div className="album-foot">
              <button
                type="button"
                className="album-cover-btn album-meta"
                onClick={() => onOpen(album.id)}
              >
                <span className="album-name">{album.title}</span>
                <span className="album-count">{shotCount(album.count)}</span>
              </button>
              <Menu variant="quiet" label={`Ещё: ${album.title}`} items={menuItems} />
            </div>
          </article>
        );
      })}
    </div>
  );
}

export function PhotosScreen(): ReactNode {
  const search = useRouterState({
    select: (s) => s.location.search as Record<string, string | undefined>,
  });
  const tab = parseTab(search.filter);
  const albumId = search.album ?? null;
  const openItemId = search.item ?? null;
  return (
    <PhotosFeed
      key={JSON.stringify([tab, albumId])}
      tab={tab}
      albumId={albumId}
      openItemId={openItemId}
    />
  );
}

function PhotosFeed({
  tab,
  albumId,
  openItemId,
}: {
  tab: PhotosTab;
  albumId: string | null;
  openItemId: string | null;
}): ReactNode {
  const navigate = useNavigate();
  const inAlbumsList = tab === 'albums' && albumId === null;
  const activeFilter: PhotoFilter = tab === 'albums' ? 'all' : tab;

  const toast = useToast();
  const driveActions = useDriveActions();
  const albumActions = usePhotoAlbumActions();
  const fileInput = useRef<HTMLInputElement>(null);

  const [selected, setSelected] = useState<ReadonlySet<string>>(new Set());
  const [albumSheet, setAlbumSheet] = useState<{ open: boolean; album: PhotoAlbum | null }>({
    open: false,
    album: null,
  });
  const [pickForIds, setPickForIds] = useState<string[] | null>(null);
  const [cleanup, setCleanup] = useState(false);
  const [deletingAlbum, setDeletingAlbum] = useState<PhotoAlbum | null>(null);
  const [sharing, setSharing] = useState<DriveItem | null>(null);

  const albumsQuery = usePhotoAlbums();
  const albums = useMemo(() => albumsQuery.data?.items ?? [], [albumsQuery.data]);
  const currentAlbum = useMemo(
    () => (albumId ? (albums.find((a) => a.id === albumId) ?? null) : null),
    [albums, albumId],
  );

  const timeline = usePhotoTimeline({
    filter: activeFilter,
    ...(albumId ? { album: albumId } : {}),
    enabled: !inAlbumsList,
  });

  const items = useMemo(() => timeline.data?.pages.flatMap((p) => p.items) ?? [], [timeline.data]);
  const total = timeline.data?.pages[0]?.total ?? 0;

  const go = (next: { filter?: PhotosTab; album?: string | null; item?: string | null }) => {
    const nextFilter = next.filter !== undefined ? next.filter : tab;
    const nextAlbum = next.album !== undefined ? next.album : albumId;
    const nextItem = next.item !== undefined ? next.item : openItemId;
    const query: Record<string, string> = {};
    if (nextFilter !== 'all') query.filter = nextFilter;
    if (nextAlbum) query.album = nextAlbum;
    if (nextItem) query.item = nextItem;
    void navigate({ to: '/photos', search: query });
  };

  const switchTab = (next: PhotosTab) => {
    setSelected(new Set());
    go({ filter: next, album: next === 'albums' ? albumId : null, item: null });
  };

  const toggleSelect = (id: string) => {
    setSelected((prev) => {
      const next = new Set(prev);
      if (next.has(id)) next.delete(id);
      else next.add(id);
      return next;
    });
  };

  const clearSelection = () => setSelected(new Set());

  const uploadFiles = (list: FileList | null) => {
    if (!list || list.length === 0) return;
    const count = list.length;
    void addContents(list, null, currentAccount())
      .then(() => toast.show(`Загружаем на Диск: ${count}`))
      .catch(() => toast.show('Не удалось прочитать файлы', { tone: 'bad' }));
    if (fileInput.current) fileInput.current.value = '';
  };

  const trashItems = (ids: string[]) => {
    if (ids.length === 0) return;
    driveActions.trash.mutate(ids, {
      onSuccess: () => {
        clearSelection();
        if (openItemId && ids.includes(openItemId)) go({ item: null });
        toast.show(ids.length === 1 ? 'Перенесено в корзину Диска' : `В корзине: ${ids.length}`, {
          undo: () =>
            driveActions.restore.mutate(ids, {
              onSuccess: () => toast.show('Возвращено из корзины'),
              onError: (err) => toast.show(say(err), { tone: 'bad' }),
            }),
        });
      },
      onError: (err) => toast.show(say(err), { tone: 'bad' }),
    });
  };

  const toggleStar = (item: DriveItem) => {
    const next = !item.starred;
    driveActions.change.mutate(
      { id: item.id, starred: next },
      {
        onSuccess: () => toast.show(next ? 'Добавлено в избранное' : 'Убрано из избранного'),
        onError: (err) => toast.show(say(err)),
      },
    );
  };

  const starSelected = () => {
    const ids = Array.from(selected);
    const chosen = items.filter((one) => selected.has(one.id));
    const turnOn = chosen.some((one) => !one.starred);
    Promise.all(ids.map((id) => driveActions.change.mutateAsync({ id, starred: turnOn })))
      .then(() => {
        clearSelection();
        toast.show(turnOn ? 'Добавлено в избранное' : 'Убрано из избранного');
      })
      .catch((err) => toast.show(say(err)));
  };

  const removeSelectedFromAlbum = () => {
    if (!albumId || selected.size === 0) return;
    const ids = Array.from(selected);
    albumActions.removeItems.mutate(
      { id: albumId, ids },
      {
        onSuccess: () => {
          clearSelection();
          toast.show('Убрано из альбома');
        },
        onError: (err) => toast.show(say(err)),
      },
    );
  };

  const listed = items.find((item) => item.id === openItemId);
  const direct = useDriveItem(listed ? null : openItemId);
  const file = direct.data?.item;
  const activeItem =
    listed ?? (file && file.id === openItemId && /^(image|video)\//i.test(file.mime) ? file : null);

  return (
    <div className="photos-page" data-obj="photos-screen">
      <input
        ref={fileInput}
        type="file"
        accept="image/*,video/*"
        multiple
        hidden
        onChange={(event) => uploadFiles(event.target.files)}
      />

      <div className="photos-bar">
        <div className="photos-tabs">
          <Segmented label="Разделы Фото" value={tab} onChange={switchTab} options={TABS} />
        </div>
        <div className="photos-actions">
          {!inAlbumsList && items.some((item) => item.mime.startsWith('image/')) && (
            <Button variant="outline" onClick={() => setCleanup(true)}>
              Разобрать
            </Button>
          )}
          {inAlbumsList ? (
            <Button variant="fill" onClick={() => setAlbumSheet({ open: true, album: null })}>
              <DotIcon name="plus" size={16} />
              Новый альбом
            </Button>
          ) : (
            <Button variant="outline" onClick={() => fileInput.current?.click()}>
              <DotIcon name="upload" size={16} />
              Загрузить
            </Button>
          )}
        </div>
      </div>

      <DriveUploads />
      {cleanup && (
        <PhotoCleanup
          open
          items={items}
          onClose={() => setCleanup(false)}
          onTrash={async (ids) => {
            await driveActions.trash.mutateAsync(ids);
            clearSelection();
          }}
          onRestore={async (ids) => {
            await driveActions.restore.mutateAsync(ids);
          }}
        />
      )}

      {!albumId && tab !== 'albums' && <PhotoBackup />}

      {albumId && (
        <div className="photos-album-head" data-obj="photos-album-head">
          <div className="photos-album-back">
            <IconButton
              icon="back"
              label="Ко всем альбомам"
              onClick={() => {
                clearSelection();
                go({ filter: 'albums', album: null, item: null });
              }}
            />
            <h2 className="photos-album-title">{currentAlbum?.title ?? 'Альбом'}</h2>
            <span className="photos-album-count">{shotCount(total)}</span>
          </div>
          {currentAlbum && (
            <div className="photos-actions">
              {!inAlbumsList && items.some((item) => item.mime.startsWith('image/')) && (
                <Button variant="outline" onClick={() => setCleanup(true)}>
                  Разобрать
                </Button>
              )}
              <Button
                size="sm"
                variant="outline"
                onClick={() => setAlbumSheet({ open: true, album: currentAlbum })}
              >
                <DotIcon name="edit" size={16} />
                Переименовать
              </Button>
              <Button size="sm" variant="quiet" onClick={() => setDeletingAlbum(currentAlbum)}>
                <DotIcon name="trash" size={16} />
                Удалить
              </Button>
            </div>
          )}
        </div>
      )}

      <Presence show={selected.size > 0}>
        <div className="photos-selbar" data-obj="photos-selection">
          <span className="photos-selbar-count">Выбрано: {selected.size}</span>
          <div className="photos-selbar-btns">
            <Button size="sm" variant="fill" onClick={() => setPickForIds(Array.from(selected))}>
              <DotIcon name="plus" size={16} />В альбом
            </Button>
            <Button size="sm" variant="outline" onClick={starSelected}>
              <DotIcon name="star" size={16} />
              Избранное
            </Button>
            {albumId && (
              <Button size="sm" variant="outline" onClick={removeSelectedFromAlbum}>
                Убрать из альбома
              </Button>
            )}
            <Button size="sm" variant="outline" onClick={() => trashItems(Array.from(selected))}>
              <DotIcon name="trash" size={16} />В корзину
            </Button>
            <Button size="sm" variant="quiet" onClick={clearSelection}>
              Снять
            </Button>
          </div>
        </div>
      </Presence>

      {inAlbumsList ? (
        albumsQuery.isError ? (
          <Note tone="bad">{say(albumsQuery.error)}</Note>
        ) : albumsQuery.isPending ? (
          <Note>Загружаем альбомы…</Note>
        ) : albums.length === 0 ? (
          <EmptyState
            kind="neit"
            title="Пока нет альбомов"
            hint="Создай альбом для поездки, учёбы или проекта — снимки останутся на Диске без дублей."
          >
            <Button variant="fill" onClick={() => setAlbumSheet({ open: true, album: null })}>
              <DotIcon name="plus" size={16} />
              Новый альбом
            </Button>
          </EmptyState>
        ) : (
          <AlbumsGrid
            albums={albums}
            onOpen={(id) => {
              clearSelection();
              go({ filter: 'albums', album: id, item: null });
            }}
            onRename={(album) => setAlbumSheet({ open: true, album })}
            onDelete={setDeletingAlbum}
          />
        )
      ) : timeline.isError ? (
        <Note tone="bad">{say(timeline.error)}</Note>
      ) : timeline.isPending && items.length === 0 ? (
        <Note>Загружаем ленту фото…</Note>
      ) : items.length === 0 ? (
        <EmptyState
          kind="neit"
          title={
            albumId
              ? 'В этом альбоме пока пусто'
              : activeFilter === 'all'
                ? 'Здесь появятся твои фото и видео'
                : 'Ничего не нашлось'
          }
          hint={
            albumId
              ? 'Выбери снимки в общей ленте и нажми «В альбом».'
              : activeFilter === 'all'
                ? 'Загрузи снимки прямо сюда или включи резервную копию с телефона — всё хранится на твоём Диске.'
                : 'Попробуй другой фильтр или загрузи новые снимки.'
          }
        >
          {albumId ? (
            <Button variant="fill" onClick={() => switchTab('all')}>
              К общей ленте
            </Button>
          ) : (
            <Button variant="fill" onClick={() => fileInput.current?.click()}>
              <DotIcon name="upload" size={16} />
              Загрузить фото
            </Button>
          )}
        </EmptyState>
      ) : (
        <PhotosGrid
          items={items}
          selected={selected}
          hasMore={Boolean(timeline.hasNextPage)}
          loadingMore={timeline.isFetchingNextPage}
          onLoadMore={() => void timeline.fetchNextPage()}
          onOpen={(item) => go({ item: item.id })}
          onToggle={toggleSelect}
        />
      )}

      {activeItem && (
        <DriveViewer
          items={listed ? items : [activeItem]}
          id={activeItem.id}
          source={ownDrive}
          onMove={(nextId) => go({ item: nextId })}
          onClose={() => go({ item: null })}
          actions={
            <>
              <span className="photos-viewer-meta">
                <span>{dayText(activeItem.taken_at ?? activeItem.modified_at)}</span>
                {activeItem.width && activeItem.height && (
                  <span>
                    {activeItem.width}×{activeItem.height}
                  </span>
                )}
                <span>{sizeText(activeItem.size)}</span>
              </span>
              <IconButton
                icon="star"
                label={activeItem.starred ? 'Убрать из избранного' : 'В избранное'}
                onClick={() => toggleStar(activeItem)}
              />
              <IconButton
                icon="plus"
                label="Добавить в альбом"
                onClick={() => setPickForIds([activeItem.id])}
              />
              <IconButton
                icon="link"
                label="Поделиться ссылкой"
                onClick={() => setSharing(activeItem)}
              />
              <IconButton
                icon="download"
                label="Скачать"
                onClick={() => saveLink(ownDrive.content(activeItem, true))}
              />
              <IconButton
                icon="trash"
                label="В корзину"
                onClick={() => trashItems([activeItem.id])}
              />
            </>
          }
        />
      )}

      <AlbumNameSheet
        open={albumSheet.open}
        album={albumSheet.album}
        onClose={() => setAlbumSheet({ open: false, album: null })}
      />
      <PickAlbumSheet
        open={pickForIds !== null}
        ids={pickForIds ?? []}
        albums={albums}
        onClose={() => setPickForIds(null)}
        onDone={clearSelection}
      />
      <DeleteAlbumSheet
        album={deletingAlbum}
        onClose={() => setDeletingAlbum(null)}
        onDeleted={(id) => {
          if (albumId === id) go({ filter: 'albums', album: null, item: null });
        }}
      />
      <DriveShare item={sharing} onClose={() => setSharing(null)} />
    </div>
  );
}
