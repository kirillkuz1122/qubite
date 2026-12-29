/** Раздел «Диск» (DRIVE-001): `/drive` — корень и общие списки, `/drive/{id}` — папка или файл. */
import {
  Button,
  EmptyState,
  Menu,
  Note,
  Segmented,
  Swap,
  WIDE,
  useMedia,
  useToast,
  type MenuItem,
} from '@qubite/ui';
import { useLocation, useNavigate, useRouterState } from '@tanstack/react-router';
import {
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useState,
  type DragEvent,
  type ReactNode,
} from 'react';
import { Fail, say } from '../../auth/client';
import {
  ownDrive,
  useDriveActions,
  useDriveItem,
  useDriveLinkActions,
  useDriveLinks,
  useDriveList,
  useDriveUsage,
  type DriveCrumb,
  type DriveItem,
  type DriveSort,
  type DriveView,
} from '../drive/api';
import { sizeText } from '../drive/model';
import { DriveItems } from '../drive/DriveItems';
import { DriveSelection, DriveTop, type DriveLayout } from '../drive/DriveTop';
import {
  ConfirmSheet,
  Crumbs,
  MoveSheet,
  NewFolderSheet,
  RenameSheet,
} from '../drive/DriveActions';
import { androidApp } from '../android';
import { DriveViewer } from '../drive/DriveViewer';
import { DriveLinkCard, DriveShare } from '../drive/DriveShare';
import { DriveUploads, DriveDrop } from '../drive/DriveUploads';
import { addFiles, addFolders, dropContents } from '../drive/uploads';
import '../drive/items.css';

type ConfirmState = { kind: 'remove'; ids: string[]; name: string | null } | { kind: 'empty' };

const LAYOUT_KEY = 'qubite.drive.layout';
const SORT_KEY = 'qubite.drive.sort';
/** Больше 200 id не влезет в адрес архива за прокси. */
const ARCHIVE_LIMIT = 200;
/** За столько файлов до конца загруженного догружаем следующую страницу в просмотре. */
const VIEWER_AHEAD = 10;
const EMPTY_SET: ReadonlySet<string> = new Set<string>();
const NO_ITEMS: DriveItem[] = [];
const NO_CRUMBS: DriveCrumb[] = [];
const NO_MENU: MenuItem[] = [];
/** Тот же вид перетаскивания, что подставляет DriveItems. */
const DRAG_TYPE = 'application/x-qubite-drive-ids';

function readLayout(): DriveLayout {
  try {
    return globalThis.localStorage?.getItem(LAYOUT_KEY) === 'list' ? 'list' : 'grid';
  } catch {
    return 'grid';
  }
}

function readSort(): DriveSort {
  try {
    const value = globalThis.localStorage?.getItem(SORT_KEY);
    return value === 'modified' || value === 'size' ? value : 'name';
  } catch {
    return 'name';
  }
}

function remember(key: string, value: string) {
  try {
    globalThis.localStorage?.setItem(key, value);
  } catch {
    // Запрет хранилища не мешает: выбор живёт до перезагрузки.
  }
}

function idFromPath(path: string): string | null {
  if (!path.startsWith('/drive/')) return null;
  const rest = path.slice('/drive/'.length);
  if (!rest) return null;
  try {
    return decodeURIComponent(rest);
  } catch {
    return rest;
  }
}

/** Скачать по адресу: сервер сам ставит имя в Content-Disposition. */
function saveLink(href: string) {
  const link = document.createElement('a');
  link.href = href;
  link.hidden = true;
  document.body.append(link);
  link.click();
  link.remove();
}

/** Папку целиком умеет выбрать браузер; в приложении системное окно отдаёт только файлы. */
const picksFolders = () =>
  androidApp() === undefined && 'webkitdirectory' in document.createElement('input');

/** Переезд с тостом и откатом: один и тот же и из окна «Переложить», и из перетаскивания. */
function useMoveWithUndo() {
  const { move } = useDriveActions();
  const toast = useToast();
  const run = (targets: DriveItem[], target: string | null, onMoved?: () => void) => {
    if (targets.length === 0 || move.isPending) return;
    move.mutate(
      { ids: targets.map((item) => item.id), parent: target },
      {
        onSuccess: () => {
          // Для отката собираем, откуда что взяли: из одной папки — одним запросом.
          const groups = new Map<string | null, string[]>();
          for (const item of targets) {
            const from = item.parent_id ?? null;
            const ids = groups.get(from);
            if (ids) ids.push(item.id);
            else groups.set(from, [item.id]);
          }
          const undo = async () => {
            try {
              for (const [parent, ids] of groups) await move.mutateAsync({ ids, parent });
              toast.show('Вернули на место');
            } catch (error) {
              toast.show(say(error), { tone: 'bad' });
            }
          };
          const one = targets.length === 1 ? targets[0] : undefined;
          toast.show(one ? `«${one.name}» переложено` : `Переложено: ${targets.length}`, {
            undo: () => void undo(),
          });
          onMoved?.();
        },
        onError: (error) => toast.show(say(error), { tone: 'bad' }),
      },
    );
  };
  return { run, pending: move.isPending };
}

function emptyCopy(
  view: DriveView,
  searching: boolean,
  wide: boolean,
): { title: string; hint: string } {
  if (searching) return { title: 'Ничего не нашлось', hint: 'Попробуйте другое название' };
  switch (view) {
    case 'recent':
      return {
        title: 'Недавних файлов пока нет',
        hint: 'Здесь появятся ваши файлы — новые сверху',
      };
    case 'starred':
      return {
        title: 'Со звёздочкой пусто',
        hint: 'Отметьте нужное звёздочкой в меню «Ещё»',
      };
    case 'shared':
      return {
        title: 'Ссылок пока нет',
        hint: 'Нажмите «Поделиться» у файла или папки',
      };
    case 'trash':
      return {
        title: 'Корзина пуста',
        hint: 'Удалённое лежит здесь 30 дней, потом пропадает',
      };
    default:
      return {
        title: 'Здесь пока пусто',
        hint: wide
          ? 'Загрузите файлы или просто перетащите их сюда'
          : 'Загрузите файлы — откроете их и на компьютере',
      };
  }
}

export function DriveScreen() {
  const path = useRouterState({ select: (state) => state.location.pathname });
  const navigate = useNavigate();
  const rawId = idFromPath(path);
  const one = useDriveItem(rawId);
  const oneItem = one.data?.item ?? null;
  const onePath = one.data?.path ?? NO_CRUMBS;

  // Последняя известная папка: пока новый `/drive/{id}` не ответил, остаёмся на ней.
  // Так при прямом заходе не запрашивается корень и не мелькают чужие строки.
  const [known, setKnown] = useState<string | null | undefined>(rawId === null ? null : undefined);
  if (rawId === null) {
    if (known !== null) setKnown(null);
  } else if (oneItem) {
    const at = oneItem.kind === 'file' ? (onePath.at(-1)?.id ?? null) : rawId;
    if (at !== known) setKnown(at);
  }
  const trashed = rawId !== null && oneItem?.trashed_at ? oneItem : null;
  const folderId =
    rawId === null
      ? null
      : oneItem
        ? oneItem.kind === 'file'
          ? (onePath.at(-1)?.id ?? null)
          : rawId
        : (known ?? null);
  const ready = rawId === null || oneItem !== null || known !== undefined;

  if (rawId !== null && one.isError) {
    return (
      <section className="drive-screen" aria-label="Диск">
        {one.error instanceof Fail && one.error.status === 404 ? (
          <EmptyState
            kind="neit"
            title="Такого файла или папки нет"
            hint="Возможно, его удалили или он переехал."
          >
            <Button onClick={() => void navigate({ to: '/drive' })}>На Диск</Button>
          </EmptyState>
        ) : (
          <Note className="drive-note" tone="bad">
            {say(one.error)}{' '}
            <Button size="sm" variant="quiet" onClick={() => void one.refetch()}>
              Ещё раз
            </Button>
          </Note>
        )}
      </section>
    );
  }
  if (trashed) {
    return (
      <section className="drive-screen" aria-label="Диск">
        <EmptyState
          kind="neit"
          title="В корзине"
          hint={`«${trashed.name}» лежит в корзине. Вернуть можно в корзине.`}
        >
          <Button onClick={() => void navigate({ to: '/drive', search: { view: 'trash' } })}>
            Открыть корзину
          </Button>
          <Button variant="quiet" onClick={() => void navigate({ to: '/drive' })}>
            На Диск
          </Button>
        </EmptyState>
      </section>
    );
  }
  if (!ready) {
    return (
      <section className="drive-screen" aria-label="Диск">
        <p className="drive-state">Загружаю…</p>
      </section>
    );
  }
  return <DriveMain rawId={rawId} folderId={folderId} oneItem={oneItem} />;
}

function DriveMain({
  rawId,
  folderId,
  oneItem,
}: {
  rawId: string | null;
  folderId: string | null;
  oneItem: DriveItem | null;
}) {
  const searchStr = useLocation({ select: (location) => location.searchStr });
  const navigate = useNavigate();
  const toast = useToast();
  const wide = useMedia(WIDE);
  const search = new URLSearchParams(searchStr);
  const rawView = search.get('view');
  const q = rawId !== null ? '' : (search.get('q') ?? '');
  const searching = q.trim() !== '';
  const urlView: DriveView =
    !searching &&
    (rawView === 'recent' || rawView === 'starred' || rawView === 'shared' || rawView === 'trash')
      ? rawView
      : 'folder';
  // У `/drive/{id}` раздела и поиска нет, а поиск всегда идёт по живому Диску.
  const view: DriveView = rawId !== null ? 'folder' : urlView;
  const fileMode = rawId !== null && oneItem?.kind === 'file';
  const inTrash = rawId === null && view === 'trash' && !searching;

  const [layout, setLayout] = useState<DriveLayout>(readLayout);
  const [sort, setSort] = useState<DriveSort>(readSort);

  const list = useDriveList({
    view,
    ...(folderId ? { parent: folderId } : {}),
    q,
    sort,
  });
  const usage = useDriveUsage();
  const actions = useDriveActions();
  const changeItem = actions.change.mutate;
  const trashMutate = actions.trash.mutate;
  const restoreMutate = actions.restore.mutate;
  const removeMutate = actions.remove.mutate;
  const emptyTrashMutate = actions.emptyTrash.mutate;
  const mover = useMoveWithUndo();

  const items = useMemo(
    () => list.data?.pages.flatMap((page) => page.items) ?? NO_ITEMS,
    [list.data],
  );
  const crumbs = list.data?.pages[0]?.path ?? NO_CRUMBS;

  let currentKey: string;
  if (rawId !== null) currentKey = `f:${folderId ?? 'root'}`;
  else if (searching) currentKey = `q:${q}`;
  else if (view === 'folder') currentKey = 'f:root';
  else currentKey = `v:${view}`;

  // Стек ключей: новое в конец (въезд справа), возврат обрезает хвост (влево).
  const [walk, setWalk] = useState<{ keys: string[]; prev: string | null }>(() => ({
    keys: [currentKey],
    prev: null,
  }));
  if (walk.keys[walk.keys.length - 1] !== currentKey) {
    const keys = walk.keys;
    const at = keys.indexOf(currentKey);
    const prev = keys[keys.length - 1] ?? null;
    // Swap сравнивает порядок в этом же рендере, иначе смена папки поедет не в ту сторону.
    setWalk({ keys: at >= 0 ? keys.slice(0, at + 1) : [...keys, currentKey], prev });
  }
  // При возврате прежнего ключа уже нет в обрезанном стеке; дописываем его в конец,
  // чтобы Swap увидел движение назад, а не вперёд.
  const order = walk.prev && !walk.keys.includes(walk.prev) ? [...walk.keys, walk.prev] : walk.keys;

  const [newFolder, setNewFolder] = useState(false);
  const [rename, setRename] = useState<DriveItem | null>(null);
  const [move, setMove] = useState<DriveItem[] | null>(null);
  const [share, setShare] = useState<DriveItem | null>(null);
  const [confirm, setConfirm] = useState<ConfirmState | null>(null);

  // Номер просматриваемого файла живёт отдельно от адреса: листание не меняет адрес.
  const [viewed, setViewed] = useState<{ file: string | null; id: string | null }>({
    file: rawId,
    id: rawId,
  });
  if (viewed.file !== rawId) {
    setViewed({ file: rawId, id: rawId });
  }
  const viewedId = rawId === null ? null : viewed.file === rawId ? viewed.id : rawId;

  const resetKey = `${rawId ?? ''}|${view}|${q}|${searching ? 'q' : ''}`;
  const [picked, setPicked] = useState<{ key: string; ids: ReadonlySet<string> }>(() => ({
    key: resetKey,
    ids: EMPTY_SET,
  }));
  const selected = picked.key === resetKey ? picked.ids : EMPTY_SET;
  const selectedItems = useMemo(
    () => items.filter((item) => selected.has(item.id)),
    [items, selected],
  );
  const selectedIds = useMemo(() => selectedItems.map((item) => item.id), [selectedItems]);

  const sentinelRef = useRef<HTMLDivElement>(null);
  // Файл, открытый из списка: закрытие просмотра — шаг назад по истории, а не замена адреса.
  const openedFromList = useRef<string | null>(null);
  // Переход из корня в папку или к файлу: пока сервер не сказал, что это за адрес,
  // строки корня под ним не показываем и запрос списка не шлём.
  const pendingFolder = rawId !== null && oneItem === null && folderId === null;
  // Вкладка «Ссылки» показывает сами ссылки с адресом, сроком и счётчиками, а не карточки.
  const showLinks = view === 'shared' && !searching && !pendingFolder;
  const links = useDriveLinks(null, showLinks);
  const linkActions = useDriveLinkActions();

  const current = viewedId
    ? (items.find((item) => item.id === viewedId) ??
      (oneItem?.kind === 'file' ? oneItem : undefined))
    : undefined;
  const viewerOpen = rawId !== null && fileMode && current !== undefined;
  // Свежие значения для обработчиков карточек, которые живут один раз: приход страницы
  // и выделение не должны менять их и перерисовывать старые карточки.
  const live = useRef({
    items,
    current,
    viewerOpen,
    inTrash,
    resetKey,
    folderId,
    rawId,
  });
  useEffect(() => {
    live.current = { items, current, viewerOpen, inTrash, resetKey, folderId, rawId };
  });
  const placeholder = list.isPlaceholderData;
  const viewerItems = useMemo(
    () =>
      current
        ? items.some((item) => item.id === current.id)
          ? items
          : placeholder
            ? [current]
            : [current, ...items]
        : items,
    [current, items, placeholder],
  );

  const uploadParent = folderId;
  const noUpload = inTrash;
  const dialogsOpen =
    newFolder || rename !== null || move !== null || share !== null || confirm !== null;

  const clearSelection = useCallback(() => {
    setPicked({ key: live.current.resetKey, ids: EMPTY_SET });
  }, []);

  const toggleSelect = useCallback((id: string) => {
    setPicked((prev) => {
      const key = live.current.resetKey;
      const base = prev.key === key ? prev.ids : EMPTY_SET;
      const ids = new Set(base);
      if (ids.has(id)) ids.delete(id);
      else ids.add(id);
      return { key, ids };
    });
  }, []);

  const closeViewer = useCallback(() => {
    // Файл открыли из списка — запись папки уже лежит в истории: просто шагаем назад.
    const { rawId: id, folderId: folder } = live.current;
    if (id !== null && openedFromList.current === id) {
      openedFromList.current = null;
      window.history.back();
      return;
    }
    if (folder) void navigate({ to: '/drive/$id', params: { id: folder }, replace: true });
    else void navigate({ to: '/drive', replace: true });
  }, [navigate]);

  const restoreItems = useCallback(
    (ids: string[]) => {
      if (ids.length === 0) return;
      restoreMutate(ids, {
        onSuccess: () => {
          clearSelection();
          toast.show('Вернули');
        },
        onError: (error) => toast.show(say(error), { tone: 'bad' }),
      });
    },
    [clearSelection, restoreMutate, toast],
  );

  const trashItems = useCallback(
    (ids: string[]) => {
      if (ids.length === 0) return;
      const { items: now, current: shown, viewerOpen: open } = live.current;
      const names = ids.map(
        (id) => now.find((item) => item.id === id)?.name ?? (shown?.id === id ? shown.name : ''),
      );
      const closeCurrent = open && !!shown && ids.includes(shown.id);
      trashMutate(ids, {
        onSuccess: () => {
          clearSelection();
          if (closeCurrent) closeViewer();
          toast.show(ids.length === 1 ? `«${names[0]}» в корзине` : `В корзину: ${ids.length}`, {
            undo: () =>
              restoreMutate(ids, {
                onSuccess: () => toast.show('Вернули'),
                onError: (error) => toast.show(say(error), { tone: 'bad' }),
              }),
          });
        },
        onError: (error) => toast.show(say(error), { tone: 'bad' }),
      });
    },
    [clearSelection, closeViewer, restoreMutate, toast, trashMutate],
  );

  const setStar = useCallback(
    (item: DriveItem, starred: boolean) => {
      changeItem(
        { id: item.id, starred },
        {
          onSuccess: () => {
            if (!starred) {
              toast.show('Звёздочка снята');
              return;
            }
            toast.show('Отмечено звёздочкой', {
              undoLabel: 'Снять',
              undo: () =>
                changeItem(
                  { id: item.id, starred: false },
                  {
                    onSuccess: () => toast.show('Звёздочка снята'),
                    onError: (error) => toast.show(say(error), { tone: 'bad' }),
                  },
                ),
            });
          },
          onError: (error) => toast.show(say(error), { tone: 'bad' }),
        },
      );
    },
    [changeItem, toast],
  );

  const downloadItem = useCallback((item: DriveItem) => {
    saveLink(item.kind === 'folder' ? ownDrive.archive([item]) : ownDrive.content(item, true));
  }, []);

  const askRemove = useCallback(
    (targets: DriveItem[]) => {
      if (targets.length === 0) return;
      setConfirm({
        kind: 'remove',
        ids: targets.map((item) => item.id),
        name: targets.length === 1 ? (targets[0]?.name ?? null) : null,
      });
    },
    [setConfirm],
  );

  const openItem = useCallback(
    (item: DriveItem) => {
      if (live.current.inTrash) {
        toggleSelect(item.id);
        return;
      }
      if (item.kind === 'file') openedFromList.current = item.id;
      void navigate({ to: '/drive/$id', params: { id: item.id } });
    },
    [navigate, toggleSelect],
  );

  const buildMenu = useCallback(
    (item: DriveItem, trashed: boolean): MenuItem[] => {
      if (trashed) {
        return [
          { label: 'Вернуть', icon: 'undo', onPick: () => restoreItems([item.id]) },
          {
            label: 'Удалить насовсем',
            icon: 'trash',
            tone: 'bad',
            onPick: () => askRemove([item]),
          },
        ];
      }
      return [
        { label: 'Поделиться', icon: 'link', onPick: () => setShare(item) },
        { label: 'Скачать', icon: 'download', onPick: () => downloadItem(item) },
        { label: 'Переименовать', icon: 'edit', onPick: () => setRename(item) },
        { label: 'Переложить', icon: 'folder', onPick: () => setMove([item]) },
        {
          label: item.starred ? 'Снять звёздочку' : 'Отметить звёздочкой',
          icon: 'star',
          onPick: () => setStar(item, !item.starred),
        },
        { label: 'В корзину', icon: 'trash', tone: 'bad', onPick: () => trashItems([item.id]) },
      ];
    },
    [askRemove, downloadItem, restoreItems, setMove, setRename, setShare, setStar, trashItems],
  );

  const menuFor = useCallback(
    (item: DriveItem): MenuItem[] => buildMenu(item, live.current.inTrash),
    [buildMenu],
  );

  const applySearch = useCallback(
    (next: string) => {
      // Поиск идёт по живому Диску: чип «Корзина» при этом не должен оставаться выбранным.
      void navigate({ to: '/drive', search: next ? { q: next } : {}, replace: true });
    },
    [navigate],
  );

  const showView = (next: DriveView) => {
    if (next === view && !searching) return;
    void navigate({ to: '/drive', search: next === 'folder' ? {} : { view: next } });
  };

  const goCrumb = (id: string | null) => {
    if (id) void navigate({ to: '/drive/$id', params: { id } });
    else void navigate({ to: '/drive' });
  };

  const pickLayout = (next: DriveLayout) => {
    setLayout(next);
    remember(LAYOUT_KEY, next);
  };

  const pickSort = (next: DriveSort) => {
    setSort(next);
    remember(SORT_KEY, next);
  };

  const uploadFrom = (directory: boolean) => {
    const input = document.createElement('input');
    input.type = 'file';
    input.multiple = true;
    if (directory) input.webkitdirectory = true;
    input.hidden = true;
    document.body.append(input);
    const clean = () => input.remove();
    input.addEventListener('cancel', clean);
    input.addEventListener('change', () => {
      void (async () => {
        try {
          const files = input.files;
          if (!files) return;
          const { files: list, folders } = await dropContents(files);
          if (folders.length > 0) await addFolders(folders, uploadParent);
          if (list.length > 0) addFiles(list, uploadParent);
        } catch {
          toast.show('Не удалось прочитать файлы', { tone: 'bad' });
        } finally {
          clean();
        }
      })();
    });
    input.click();
  };

  const add: MenuItem[] = noUpload
    ? []
    : [
        { label: 'Загрузить файлы', icon: 'upload', onPick: () => uploadFrom(false) },
        ...(picksFolders()
          ? [{ label: 'Загрузить папку', icon: 'folder' as const, onPick: () => uploadFrom(true) }]
          : []),
        { label: 'Новая папка', icon: 'plus', onPick: () => setNewFolder(true) },
      ];

  const finishMove = (target: string | null) => {
    const moved = move;
    const closed =
      !!moved && viewerOpen && !!current && moved.some((item) => item.id === current.id);
    setMove(null);
    clearSelection();
    if (closed) {
      if (target) void navigate({ to: '/drive/$id', params: { id: target }, replace: true });
      else void navigate({ to: '/drive', replace: true });
    }
  };

  const runConfirm = () => {
    if (!confirm) return;
    if (confirm.kind === 'empty') {
      emptyTrashMutate(undefined, {
        onSuccess: () => {
          setConfirm(null);
          clearSelection();
        },
        onError: (error) => toast.show(say(error), { tone: 'bad' }),
      });
      return;
    }
    removeMutate(confirm.ids, {
      onSuccess: () => {
        setConfirm(null);
        clearSelection();
        toast.show('Удалено насовсем');
      },
      onError: (error) => toast.show(say(error), { tone: 'bad' }),
    });
  };

  const hasItems = items.length > 0;
  // Пока показаны строки прошлой папки, листать нечего: иначе следующий запрос возьмёт
  // чужой номер пропуска.
  const hasMore = list.hasNextPage && !list.isPlaceholderData;
  const fetchingMore = list.isFetchingNextPage;
  const fetchNextPage = list.fetchNextPage;
  const canFetchNext = hasMore && !fetchingMore;

  // Просмотр догружает соседей только у конца загруженного: открытие одного фото
  // в папке на тысячи файлов не тянет все страницы.
  const viewerFiles = useMemo(
    () => (viewerOpen ? viewerItems.filter((item) => item.kind === 'file') : NO_ITEMS),
    [viewerItems, viewerOpen],
  );
  const viewerAt = viewedId ? viewerFiles.findIndex((item) => item.id === viewedId) : -1;
  const viewerNeedsMore =
    viewerOpen &&
    viewerAt >= 0 &&
    viewerFiles.length - viewerAt <= VIEWER_AHEAD &&
    list.hasNextPage &&
    !list.isPlaceholderData &&
    !list.isFetchingNextPage &&
    !list.isFetchNextPageError;
  useEffect(() => {
    if (viewerNeedsMore) void fetchNextPage();
  }, [viewerNeedsMore, fetchNextPage]);

  useEffect(() => {
    const node = sentinelRef.current;
    if (!node || !hasItems || typeof IntersectionObserver === 'undefined') return;
    const observer = new IntersectionObserver(
      (entries) => {
        if (!entries.some((entry) => entry.isIntersecting)) return;
        if (canFetchNext) void fetchNextPage();
      },
      { rootMargin: '1200px' },
    );
    observer.observe(node);
    return () => observer.disconnect();
  }, [hasItems, canFetchNext, fetchNextPage]);

  useEffect(() => {
    const onKey = (event: KeyboardEvent) => {
      if (event.repeat || event.defaultPrevented || event.isComposing) return;
      const target = event.target;
      if (target instanceof HTMLElement) {
        if (target.isContentEditable) return;
        if (target.closest('input, textarea, select')) return;
        if (target.closest('[role="menu"], [role="dialog"]')) return;
      }
      // Окна знаем по своему состоянию: закрывающееся окно ещё доигрывает в разметке.
      if (dialogsOpen || pendingFolder) return;
      const active = document.activeElement;
      const host = active instanceof Element ? active.closest('[data-drive-id]') : null;
      const focusedId = host?.getAttribute('data-drive-id') ?? null;
      const focusedItem = focusedId ? items.find((item) => item.id === focusedId) : undefined;
      if (event.key === 'Delete') {
        if (inTrash || viewerOpen) return;
        const ids =
          selectedItems.length > 0
            ? selectedItems.map((item) => item.id)
            : focusedItem
              ? [focusedItem.id]
              : [];
        if (ids.length === 0) return;
        event.preventDefault();
        trashItems(ids);
        return;
      }
      if (event.key === 'F2') {
        if (inTrash || viewerOpen) return;
        let item: DriveItem | undefined;
        if (selectedItems.length === 1) {
          item = selectedItems[0];
        } else if (selectedItems.length === 0) {
          item = focusedItem;
        }
        if (!item) return;
        event.preventDefault();
        setRename(item);
      }
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [dialogsOpen, inTrash, items, pendingFolder, selectedItems, trashItems, viewerOpen]);

  const dropOnFolder = (ids: string[], target: string) => {
    if (inTrash || ids.includes(target)) return;
    const targets = ids
      .map((id) => items.find((item) => item.id === id))
      .filter((item): item is DriveItem => item !== undefined);
    if (targets.length === 0) return;
    mover.run(targets, target, clearSelection);
  };

  const dragOverList = (event: DragEvent<HTMLDivElement>) => {
    if (inTrash || !Array.from(event.dataTransfer.types).includes(DRAG_TYPE)) return;
    const target = event.target;
    const host =
      target instanceof Element ? target.closest('[data-drive-id][data-kind="folder"]') : null;
    if (!host) return;
    event.preventDefault();
    event.dataTransfer.dropEffect = 'move';
  };

  const dropOnList = (event: DragEvent<HTMLDivElement>) => {
    if (inTrash || !Array.from(event.dataTransfer.types).includes(DRAG_TYPE)) return;
    event.preventDefault();
    const target = event.target;
    const host =
      target instanceof Element ? target.closest('[data-drive-id][data-kind="folder"]') : null;
    const folderTarget = host?.getAttribute('data-drive-id');
    if (!folderTarget) return;
    let ids: unknown;
    try {
      ids = JSON.parse(event.dataTransfer.getData(DRAG_TYPE));
    } catch {
      return;
    }
    if (!Array.isArray(ids)) return;
    const moving = ids.filter((id): id is string => typeof id === 'string' && id !== folderTarget);
    if (moving.length > 0) dropOnFolder(moving, folderTarget);
  };

  const downloadSelected = () => {
    if (selectedItems.length > ARCHIVE_LIMIT) {
      toast.show('За раз можно скачать не больше 200 файлов и папок', { tone: 'info' });
      return;
    }
    if (selectedItems.length === 0) return;
    saveLink(ownDrive.archive(selectedItems));
  };

  const copyLink = async (address: string) => {
    try {
      await navigator.clipboard.writeText(address);
      toast.show('Ссылка скопирована');
    } catch {
      toast.show('Не удалось скопировать ссылку', { tone: 'bad' });
    }
  };

  const closeLink = (id: string) => {
    linkActions.close.mutate(id, {
      onSuccess: () => toast.show('Ссылка отключена'),
      onError: (error) => toast.show(say(error), { tone: 'bad' }),
    });
  };

  const viewerMenu = useMemo(
    () => (current ? buildMenu(current, false) : NO_MENU),
    [current, buildMenu],
  );

  let body: ReactNode;
  if (showLinks) {
    const linkItems = links.data?.items ?? [];
    body = (
      <>
        {links.isError && (
          <Note className="drive-note" tone="bad">
            {say(links.error)}{' '}
            <Button size="sm" variant="quiet" onClick={() => void links.refetch()}>
              Ещё раз
            </Button>
          </Note>
        )}
        {links.isPending && !links.isError && <p className="drive-state">Загружаю…</p>}
        {links.isSuccess && linkItems.length === 0 && (
          <EmptyState
            kind="neit"
            title="Ссылок пока нет"
            hint="Нажмите «Поделиться» у файла или папки"
          />
        )}
        {linkItems.length > 0 && (
          <ul className="drive-share-links drive-links" aria-label="Действующие ссылки">
            {linkItems.map((link) => (
              <DriveLinkCard
                key={link.id}
                link={link}
                showItem
                disabled={linkActions.close.isPending}
                onCopy={(address) => void copyLink(address)}
                onClose={closeLink}
              />
            ))}
          </ul>
        )}
      </>
    );
  } else if (pendingFolder) {
    body = null;
  } else {
    const listError = list.isError;
    const waiting =
      items.length === 0 &&
      ((list.isPending && !list.isError) || (list.isPlaceholderData && list.isFetching));
    const readyForEmpty =
      items.length === 0 && list.isSuccess && !list.isError && !list.isPlaceholderData && !waiting;
    const copy = emptyCopy(view, searching, wide);
    const listContent =
      items.length > 0 ? (
        <>
          <div className="drive-drop-zone" onDragOver={dragOverList} onDrop={dropOnList}>
            <DriveItems
              key={currentKey}
              items={items}
              source={ownDrive}
              layout={layout}
              selected={selected}
              onOpen={openItem}
              onSelect={toggleSelect}
              onMenu={menuFor}
            />
          </div>
          <div className="drive-sentinel" ref={sentinelRef} aria-hidden="true" />
          {list.isFetchingNextPage && <p className="drive-state">Загружаю…</p>}
        </>
      ) : null;
    body = (
      <>
        {listError && (
          <Note className="drive-note" tone="bad">
            {say(list.error)}{' '}
            <Button size="sm" variant="quiet" onClick={() => void list.refetch()}>
              Ещё раз
            </Button>
          </Note>
        )}
        {usage.data && !usage.data.online && !list.isError && (
          <Note className="drive-note" tone="bad">
            Хранилище не отвечает. Файлы целы, попробуйте чуть позже.
          </Note>
        )}
        {waiting && <p className="drive-state">Загружаю…</p>}
        {readyForEmpty && (
          <EmptyState kind="neit" title={copy.title} hint={copy.hint}>
            {view === 'folder' && !searching && (
              <Button onClick={() => uploadFrom(false)}>Загрузить</Button>
            )}
          </EmptyState>
        )}
        {items.length > 0 && listContent}
      </>
    );
  }
  if (!noUpload) body = <DriveDrop parent={uploadParent}>{body}</DriveDrop>;

  return (
    <section className="drive-screen" aria-label="Диск">
      <DriveTop
        q={q}
        onSearch={applySearch}
        layout={layout}
        sort={sort}
        onLayout={pickLayout}
        onSort={pickSort}
        add={add}
      />
      <div className="drive-bar">
        {pendingFolder ? (
          <p className="drive-state">Загружаю…</p>
        ) : rawId !== null ? (
          <Crumbs crumbs={crumbs} wide={wide} onGo={goCrumb} />
        ) : (
          <>
            <Segmented
              label="Разделы Диска"
              variant="chips"
              value={view}
              options={[
                { value: 'folder', label: 'Файлы' },
                { value: 'recent', label: 'Недавние' },
                { value: 'starred', label: 'Со звёздочкой' },
                { value: 'shared', label: 'Ссылки' },
                { value: 'trash', label: 'Корзина' },
              ]}
              onChange={showView}
            />
            {view === 'trash' && !searching && items.length > 0 && (
              <p className="drive-trash">
                Удалённое лежит здесь 30 дней
                <Button size="sm" onClick={() => setConfirm({ kind: 'empty' })}>
                  Очистить
                </Button>
              </p>
            )}
          </>
        )}
      </div>
      {selectedItems.length > 0 && (
        <DriveSelection
          count={selectedItems.length}
          onClear={clearSelection}
          actions={
            inTrash
              ? [
                  { label: 'Вернуть', icon: 'undo', onPick: () => restoreItems(selectedIds) },
                  {
                    label: 'Удалить насовсем',
                    icon: 'trash',
                    onPick: () => askRemove(selectedItems),
                  },
                ]
              : [
                  { label: 'Скачать', icon: 'download', onPick: downloadSelected },
                  { label: 'Переложить', icon: 'folder', onPick: () => setMove(selectedItems) },
                  { label: 'В корзину', icon: 'trash', onPick: () => trashItems(selectedIds) },
                ]
          }
        />
      )}
      <Swap className="drive-body" view={currentKey} order={order}>
        {body}
      </Swap>
      {usage.data && (
        <p className="drive-foot">
          Занято {sizeText(usage.data.used)} из {sizeText(usage.data.quota)}
        </p>
      )}
      {viewerOpen && current && (
        <DriveViewer
          items={viewerItems}
          id={viewedId ?? current.id}
          source={ownDrive}
          onMove={(nextId) => setViewed({ file: rawId, id: nextId })}
          onClose={closeViewer}
          actions={<Menu label={`Ещё: ${current.name}`} items={viewerMenu} />}
        />
      )}
      <NewFolderSheet
        open={newFolder}
        parentId={uploadParent}
        onClose={() => setNewFolder(false)}
      />
      <RenameSheet item={rename} onClose={() => setRename(null)} />
      <MoveSheet
        items={move}
        onClose={() => setMove(null)}
        onDone={finishMove}
        onMove={mover.run}
        movePending={mover.pending}
      />
      <ConfirmSheet
        open={confirm !== null}
        title={confirm?.kind === 'empty' ? 'Очистить корзину?' : 'Удалить насовсем?'}
        text={
          confirm?.kind === 'empty'
            ? 'Всё из корзины пропадёт навсегда. Вернуть будет нельзя.'
            : confirm?.kind === 'remove' && confirm.name
              ? `«${confirm.name}» пропадёт навсегда. Вернуть его будет нельзя.`
              : 'Файлы и папки пропадут навсегда. Вернуть их будет нельзя.'
        }
        confirmLabel={confirm?.kind === 'empty' ? 'Очистить' : 'Удалить'}
        pending={
          confirm?.kind === 'empty' ? actions.emptyTrash.isPending : actions.remove.isPending
        }
        onConfirm={runConfirm}
        onClose={() => setConfirm(null)}
      />
      <DriveShare item={share} onClose={() => setShare(null)} />
      <DriveUploads />
    </section>
  );
}
