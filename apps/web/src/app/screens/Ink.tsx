import {
  Button,
  EmptyState,
  Field,
  IconButton,
  Menu,
  Note,
  type MenuItem,
  Segmented,
  Sheet,
  Swap,
  useToast,
} from '@qubite/ui';
import { useNavigate, useRouterState } from '@tanstack/react-router';
import { useEffect, useState } from 'react';
import { androidApp, DRAWING_CLOSED, type InkShelf } from '../android';
import { plural } from '../data';
import {
  changedAt,
  inkBin,
  inkFolders,
  inkInFolder,
  pagePicture,
  type InkAction,
  useInkAction,
  useInkList,
  useInkNotebook,
  useInkSubjects,
  type InkHit,
  type InkItem,
} from '../ink';
import { download, fileName } from '../download';
import { pdfOf } from '../ink-pdf';
import { useInkComments, useInkTalk } from '../ink-share';
import { InkAccess } from './InkAccess';
import { InkHistory } from './InkHistory';
import { InkBondLine, InkPlaceSheet } from './InkPlace';
import { TalkPanel, TalkSheet } from './InkTalk';
import '../ink.css';

/** Раздел «Рисование» (INK-005): `/ink` — тетради и черновики, `/ink/{id}` — листы одной тетради. */
export function InkScreen() {
  const path = useRouterState({ select: (state) => state.location.pathname });
  const id = path.startsWith('/ink/') ? decodeURIComponent(path.slice('/ink/'.length)) : null;
  return (
    <Swap view={id ? 'one' : 'all'} order={['all', 'one']}>
      {id ? <Notebook key={id} id={id} /> : <Drawings />}
    </Swap>
  );
}

function Drawings() {
  const [query, setQuery] = useState('');
  const [adding, setAdding] = useState(false);
  const [folder, setFolder] = useState('');
  const [bin, setBin] = useState(false);
  const navigate = useNavigate();
  const list = useInkList(query, bin);
  const all = list.data?.items ?? [];
  const folders = inkFolders(all);
  // Папку убрали, пока она была открыта, — показать всё.
  const place = !bin && folders.includes(folder) ? folder : '';
  const items = place ? all.filter((item) => item.folder === place) : all;
  const service = list.data?.service ?? [];
  const shelf = list.data?.shelf;
  const app = androidApp();
  const { refetch } = list;
  const open = (id: string) =>
    shelf && app ? app.openInk(id) : void navigate({ to: '/ink/$id', params: { id } });
  useEffect(() => {
    // Вернулись с листа: тетрадь уже изменилась на самом планшете.
    const back = () => void refetch();
    window.addEventListener(DRAWING_CLOSED, back);
    return () => window.removeEventListener(DRAWING_CLOSED, back);
  }, [refetch]);

  return (
    <section aria-label="Рисунки">
      <div className="ink-top">
        <Field
          className="ink-search"
          label="Поиск по названию и рукописному тексту"
          placeholder="Поиск по названию и почерку"
          type="search"
          value={query}
          onChange={(event) => setQuery(event.target.value)}
        />
        {shelf && (
          <Button variant="fill" onClick={() => setAdding(true)}>
            Новый рисунок
          </Button>
        )}
        {service.length > 0 && (
          <Menu
            variant="quiet"
            icon="star"
            label="Мой почерк и библиотека"
            items={service.map((item) => ({
              label: item.title,
              icon: item.title === 'Мой почерк' ? ('edit' as const) : ('star' as const),
              onPick: () => open(item.id),
            }))}
          />
        )}
      </div>
      {shelf && SHELF[shelf.state] && <p className="ink-state">{SHELF[shelf.state]}</p>}
      {inkBin() && list.isSuccess && (
        <div className="ink-folders">
          <Segmented
            label="Папки"
            variant="chips"
            value={bin ? BIN : place}
            options={[
              { value: '', label: 'Все' },
              ...folders.map((name) => ({
                value: name,
                label: name,
                count: all.filter((item) => item.folder === name).length,
              })),
              { value: BIN, label: 'Корзина' },
            ]}
            onChange={(value) => {
              setBin(value === BIN);
              setFolder(value === BIN ? '' : value);
            }}
          />
          {/* Поиск показывает не всё, а папку правят целиком. */}
          {place && !query.trim() && (
            <FolderMenu
              name={place}
              items={items}
              onName={setFolder}
              onChange={() => void refetch()}
            />
          )}
        </div>
      )}
      {list.isError && (
        <Note tone="bad">Не удалось загрузить рисунки. Проверьте связь и обновите страницу.</Note>
      )}
      {list.isSuccess && items.length === 0 && (
        <EmptyState
          kind="neit"
          title={
            query.trim()
              ? 'Ничего не нашлось.'
              : bin
                ? 'Корзина пуста.'
                : shelf
                  ? 'Здесь будут ваши конспекты.'
                  : 'Здесь будут рисунки с планшета.'
          }
          hint={
            query.trim()
              ? 'Почерк читается после того, как рисунок дошёл с планшета.'
              : bin
                ? 'Удалённые рисунки ждут здесь 30 дней.'
                : shelf
                  ? 'Нажмите «Новый рисунок» и пишите стилусом.'
                  : 'Пишите стилусом в приложении Qubite, а смотрите на любом компьютере.'
          }
        />
      )}
      <ul className="ink-grid">
        {items.map((item) => (
          <li key={item.id}>
            <Card item={item} onOpen={() => open(item.id)} />
            <CardMenu item={item} folders={folders} onChange={() => void refetch()} />
            <Hits
              item={item}
              onOpen={(hit) => {
                const [x = 0, y = 0, w = 0, h = 0] = hit.at;
                if (shelf && app?.openInkAt) app.openInkAt(item.id, hit.page_id, x, y, w, h);
                else
                  void navigate({
                    to: '/ink/$id',
                    params: { id: item.id },
                    hash: `${hit.page_id}:${hit.at.map(Math.round).join(',')}`,
                  });
              }}
            />
          </li>
        ))}
      </ul>
      {shelf && <NewInk open={adding} paper={shelf.paper} onClose={() => setAdding(false)} />}
    </section>
  );
}

/** «Корзина» в ряду папок: такого имени у папки не бывает. */
const BIN = '\u0000bin';

/** Строки рукописи, где нашлось: нажать — открыть лист на этом месте. */
function Hits({ item, onOpen }: { item: InkItem; onOpen: (hit: InkHit) => void }) {
  if (!item.hits?.length) return null;
  return (
    <ul className="ink-hits" aria-label={`Найдено: ${item.title}`}>
      {item.hits.slice(0, 3).map((hit) => (
        <li key={`${hit.page_id}:${hit.at.join()}`}>
          <Button variant="quiet" size="sm" onClick={() => onOpen(hit)}>
            {hit.text}
          </Button>
        </li>
      ))}
    </ul>
  );
}

/** Что с обменом: в приложении рисунки сначала лежат на планшете. */
const SHELF: Record<InkShelf['state'], string> = {
  idle: '',
  busy: 'Отправляю на компьютер…',
  offline: 'Нет сети: всё сохраняется на планшете и отправится само.',
  signed_out: 'Войдите в Qubite, и рисунки будут видны на компьютере.',
  error: 'Часть рисунков ещё не отправлена, попробую снова.',
};

const PAPERS = [
  { value: 'grid', label: 'Клетка' },
  { value: 'lines', label: 'Линия' },
  { value: 'dots', label: 'Точки' },
  { value: 'blank', label: 'Чистый' },
];

/** Новый рисунок в приложении: бумага и что именно. */
function NewInk({ open, paper, onClose }: { open: boolean; paper: string; onClose: () => void }) {
  const [chosen, setChosen] = useState<string | null>(null);
  const on = chosen ?? paper;
  const app = androidApp();
  const create = (kind: string) => {
    onClose();
    app?.createInk?.(kind, on);
  };
  return (
    <Sheet open={open} onClose={onClose} title="Новый рисунок">
      <div className="ink-form">
        <Segmented label="Бумага" value={on} options={PAPERS} onChange={setChosen} />
        <Button variant="fill" onClick={() => create('pages')}>
          Тетрадь с листами
        </Button>
        <Button onClick={() => create('canvas')}>Черновик без краёв</Button>
        <Button
          onClick={() => {
            onClose();
            app?.importInk?.();
          }}
        >
          Из файла PDF
        </Button>
        {app?.openCopybook && (
          <Button
            variant="quiet"
            onClick={() => {
              onClose();
              app.openCopybook?.();
            }}
          >
            Мой почерк: научить программу
          </Button>
        )}
      </div>
    </Sheet>
  );
}

/** Название, папка и корзина рисунка. */
function CardMenu({
  item,
  folders,
  onChange,
}: {
  item: InkItem;
  folders: string[];
  onChange: () => void;
}) {
  const edit = useInkEdit(item, folders, onChange);
  const navigate = useNavigate();
  const { id } = item;
  return (
    <>
      <Menu
        className="ink-card-menu"
        variant="quiet"
        label={`Ещё: ${item.title}`}
        align="end"
        items={[
          ...(item.access === 'owner' && !item.trashed_at
            ? [
                {
                  label: 'Открыть другому',
                  icon: 'team' as const,
                  onPick: () => void navigate({ href: `/ink/${id}?pane=access` }),
                },
              ]
            : []),
          ...edit.items,
        ]}
      />
      {edit.sheets}
    </>
  );
}

/** Пункты меню рисунка и их окна: одни и те же у карточки и у открытой тетради. */
function useInkEdit(
  item: Pick<InkItem, 'id' | 'title' | 'folder' | 'trashed_at' | 'access'>,
  folders: string[],
  onChange: () => void,
  /** Рисунка здесь больше нет: удалён насовсем или убран у себя. */
  onGone = onChange,
) {
  const [title, setTitle] = useState<string | null>(null);
  const [folder, setFolder] = useState<string | null>(null);
  const [sure, setSure] = useState(false);
  const action = useInkAction();
  const toast = useToast();
  const { id } = item;
  const run = (what: Parameters<typeof action.mutate>[0], said?: () => void) =>
    action.mutate(what, {
      onSuccess: () => {
        said?.();
        if (what.do === 'leave' || what.do === 'purge') onGone();
        else onChange();
      },
      onError: () => toast.show('Не получилось. Попробуйте ещё раз.', { tone: 'bad' }),
    });
  const restore = () => run({ id, do: 'restore' });
  const items: MenuItem[] =
    item.access !== 'owner'
      ? [{ label: 'Убрать у себя', icon: 'close', onPick: () => run({ id, do: 'leave' }) }]
      : item.trashed_at
        ? [
            { label: 'Вернуть', icon: 'undo', onPick: restore },
            { label: 'Удалить насовсем', icon: 'trash', tone: 'bad', onPick: () => setSure(true) },
          ]
        : [
            { label: 'Переименовать', icon: 'edit', onPick: () => setTitle(item.title) },
            ...(inkBin()
              ? [
                  {
                    label: item.folder ? 'В другую папку' : 'В папку',
                    icon: 'folder' as const,
                    onPick: () => setFolder(item.folder),
                  },
                  ...(item.folder
                    ? [
                        {
                          label: 'Убрать из папки',
                          icon: 'undo' as const,
                          onPick: () => {
                            const from = item.folder;
                            run({ id, do: 'move', folder: '' }, () =>
                              toast.show(`«${item.title}» больше не в папке «${from}»`, {
                                undo: () => run({ id, do: 'move', folder: from }),
                                undoLabel: 'Вернуть',
                              }),
                            );
                          },
                        },
                      ]
                    : []),
                  {
                    label: 'В корзину',
                    icon: 'trash' as const,
                    tone: 'bad' as const,
                    onPick: () =>
                      run({ id, do: 'trash' }, () =>
                        toast.show(`«${item.title}» в корзине`, {
                          undo: restore,
                          undoLabel: 'Вернуть',
                        }),
                      ),
                  },
                ]
              : [
                  {
                    label: 'Удалить',
                    icon: 'trash' as const,
                    tone: 'bad' as const,
                    onPick: () => setSure(true),
                  },
                ]),
          ];
  const sheets = (
    <>
      <TitleSheet
        title={title}
        onTitle={setTitle}
        onSave={(next) => run({ id, do: 'rename', title: next })}
      />
      <FolderSheet
        folder={folder}
        folders={folders}
        onFolder={setFolder}
        onSave={(next) => run({ id, do: 'move', folder: next })}
      />
      <DeleteSheet
        open={sure}
        onClose={() => setSure(false)}
        onDelete={() => {
          setSure(false);
          run({ id, do: 'purge' });
        }}
      />
    </>
  );
  return { items, sheets };
}

/**
 * Папка целиком: другое имя, убрать (рисунки останутся) или в корзину вместе с рисунками. Папка —
 * это имя у рисунков, поэтому правятся они сами; чужие, открытые по ссылке, не трогаем.
 */
function FolderMenu({
  name,
  items,
  onName,
  onChange,
}: {
  name: string;
  items: InkItem[];
  onName: (name: string) => void;
  onChange: () => void;
}) {
  const [title, setTitle] = useState<string | null>(null);
  const action = useInkAction();
  const toast = useToast();
  /** [ids] — вернуть те же рисунки: в папке их уже нет. */
  const each = (what: (id: string) => InkAction, done: (ids: string[]) => void, ids?: string[]) =>
    void (async () => {
      try {
        const all = ids ?? (await inkInFolder(name, items));
        for (const id of all) await action.mutateAsync(what(id));
        done(all);
      } catch {
        toast.show('Получилось не со всеми рисунками. Попробуйте ещё раз.', { tone: 'bad' });
      }
      onChange();
    })();
  const move = (to: string) => (id: string) => ({ id, do: 'move' as const, folder: to });
  return (
    <>
      <Menu
        variant="quiet"
        label={`Папка «${name}»`}
        items={[
          { label: 'Переименовать папку', icon: 'edit', onPick: () => setTitle(name) },
          {
            label: 'Убрать папку, рисунки оставить',
            icon: 'folder',
            onPick: () =>
              each(move(''), (ids) => {
                onName('');
                toast.show(`Папки «${name}» больше нет, рисунки на месте`, {
                  undo: () => each(move(name), () => onName(name), ids),
                  undoLabel: 'Вернуть',
                });
              }),
          },
          {
            label: 'В корзину вместе с рисунками',
            icon: 'trash',
            tone: 'bad',
            onPick: () =>
              each(
                (id) => ({ id, do: 'trash' }),
                (ids) => {
                  onName('');
                  toast.show(`Папка «${name}» в корзине: ${ids.length}`, {
                    undo: () =>
                      each(
                        (id) => ({ id, do: 'restore' }),
                        () => onName(name),
                        ids,
                      ),
                    undoLabel: 'Вернуть',
                  });
                },
              ),
          },
        ]}
      />
      <TitleSheet
        heading="Название папки"
        title={title}
        onTitle={setTitle}
        onSave={(next) => next !== name && each(move(next), () => onName(next))}
      />
    </>
  );
}

/** Папка рисунка: выбрать из готовых или назвать новую; `folder === null` — закрыто. */
function FolderSheet({
  folder,
  folders,
  onFolder,
  onSave,
}: {
  folder: string | null;
  folders: string[];
  onFolder: (folder: string | null) => void;
  onSave: (folder: string) => void;
}) {
  const save = (next: string) => {
    onSave(next.trim());
    onFolder(null);
  };
  return (
    <Sheet open={folder !== null} onClose={() => onFolder(null)} title="Папка">
      <form
        className="ink-form"
        onSubmit={(event) => {
          event.preventDefault();
          save(folder ?? '');
        }}
      >
        {folders.length > 0 && (
          <div className="ink-folders" role="group" aria-label="Готовые папки">
            {folders.map((name) => (
              <Button key={name} size="sm" onClick={() => save(name)}>
                {name}
              </Button>
            ))}
          </div>
        )}
        <Field
          label="Новая папка"
          placeholder="Например, Физика"
          value={folder ?? ''}
          maxLength={200}
          onChange={(event) => onFolder(event.target.value)}
        />
        <Button type="submit" variant="fill">
          {folder?.trim() ? 'Положить' : 'Без папки'}
        </Button>
      </form>
    </Sheet>
  );
}

function Card({ item, onOpen }: { item: InkItem; onOpen: () => void }) {
  return (
    <Button className="ink-card" variant="quiet" onClick={onOpen}>
      <span className={`ink-cover${item.kind === 'canvas' ? ' ink-cover-fit' : ''}`}>
        {item.cover && <img src={item.cover} alt="" loading="lazy" />}
      </span>
      <span className="ink-card-title">{item.title}</span>
      <span className="ink-card-when">
        {changedAt(item.updated_at)} ·{' '}
        {item.kind === 'canvas'
          ? 'черновик'
          : `${item.pages} ${plural(item.pages, 'лист', 'листа', 'листов')}`}
        {item.folder && ` · ${item.folder}`}
        {item.access !== 'owner' && ' · вам открыли'}
      </span>
    </Button>
  );
}

/** Окно названия; `title === null` — закрыто. */
function TitleSheet({
  heading = 'Название рисунка',
  title,
  onTitle,
  onSave,
}: {
  heading?: string;
  title: string | null;
  onTitle: (title: string | null) => void;
  onSave: (title: string) => void;
}) {
  return (
    <Sheet open={title !== null} onClose={() => onTitle(null)} title={heading}>
      <form
        className="ink-form"
        onSubmit={(event) => {
          event.preventDefault();
          if (title?.trim()) onSave(title.trim());
          onTitle(null);
        }}
      >
        <Field
          label="Название"
          value={title ?? ''}
          maxLength={200}
          onChange={(event) => onTitle(event.target.value)}
        />
        <Button type="submit" variant="fill" disabled={!title?.trim()}>
          Сохранить
        </Button>
      </form>
    </Sheet>
  );
}

function DeleteSheet({
  open,
  onClose,
  onDelete,
}: {
  open: boolean;
  onClose: () => void;
  onDelete: () => void;
}) {
  return (
    <Sheet open={open} onClose={onClose} title="Удалить рисунок?">
      <div className="ink-form">
        <p>Он исчезнет и на планшете, и на сайте. Вернуть будет нельзя.</p>
        <Button variant="fill" onClick={onDelete}>
          Удалить
        </Button>
      </div>
    </Sheet>
  );
}

/** Что открыто поверх тетради. */
type Pane = 'access' | 'history' | 'place' | null;

function Notebook({ id }: { id: string }) {
  const navigate = useNavigate();
  const toast = useToast();
  const notebook = useInkNotebook(id);
  const others = useInkList('');
  const [picked, setPane] = useState<Pane>(null);
  // Приложение открывает окно сразу: `/ink/{id}?pane=access`.
  const asked = useRouterState({
    select: (state) => (state.location.search as { pane?: string }).pane,
  });
  const pane = picked ?? (asked === 'access' || asked === 'place' ? asked : null);
  const closePane = () => {
    setPane(null);
    if (asked) void navigate({ to: '/ink/$id', params: { id }, search: {}, replace: true });
  };
  const [talking, setTalking] = useState(false);
  const [saving, setSaving] = useState('');
  const subjects = useInkSubjects(pane === 'place');
  const back = () => void navigate({ to: '/ink' });
  const data = notebook.data;
  const mine = data?.access === 'owner';
  const edit = useInkEdit(
    {
      id,
      title: data?.title ?? '',
      folder: data?.folder ?? '',
      trashed_at: data?.trashed_at ?? null,
      access: data?.access ?? 'owner',
    },
    inkFolders(others.data?.items ?? []),
    () => {},
    back,
  );
  const pages = data?.pages.filter((page) => page.has_preview) ?? [];
  const endless = data?.kind === 'canvas';
  const app = androidApp();
  const spot = useSpot(pages.length > 0);

  const comments = useInkComments(id);
  const items = comments.list.data?.items ?? [];
  const waiting = items.filter((one) => !one.parent_id && !one.resolved_at).length;
  const state = useInkTalk({
    items,
    owner: mine,
    // У черновика без краёв картинка обрезана по рисунку: место на ней не совпадёт с листом.
    ...(data && data.access !== 'view' && !endless
      ? { add: (note) => comments.add.mutateAsync(note) }
      : {}),
    ...(data && data.access !== 'view'
      ? {
          resolve: (comment, resolved) => comments.resolve.mutate({ comment, resolved }),
          remove: (comment) => comments.remove.mutate(comment.id),
        }
      : {}),
  });

  const save = async () => {
    try {
      const file = await pdfOf(
        pages.map((page) => ({
          url: pagePicture(id, page.id, page.revision),
          width: page.width,
          height: page.height,
        })),
        data?.title ?? '',
        endless,
        (done) => setSaving(`Собираю PDF: ${done} из ${pages.length}`),
      );
      download(file, fileName(data?.title ?? '', 'pdf', 'Рисунок'));
    } catch {
      toast.show('PDF не собрался. Проверьте связь и попробуйте ещё раз.', { tone: 'bad' });
    }
    setSaving('');
  };
  const bond = { subject: data?.subject ?? '', target_id: data?.target_id ?? null };

  return (
    <article aria-label="Рисунок">
      <header className="ink-head">
        <IconButton icon="back" label="К рисункам" onClick={back} />
        <h2 className="ink-title">{data?.title ?? ''}</h2>
        {app && (
          <Button variant="fill" onClick={() => app.openInk(id)}>
            Рисовать
          </Button>
        )}
        <Button
          variant={talking ? 'outline' : 'quiet'}
          aria-pressed={talking}
          disabled={!data}
          onClick={() => setTalking(!talking)}
        >
          {waiting > 0 ? `Комментарии: ${waiting}` : 'Комментарии'}
        </Button>
        <Menu
          label="Ещё"
          align="end"
          disabled={!data}
          items={[
            {
              label: 'Скачать PDF',
              icon: 'download',
              disabled: !!saving || pages.length === 0,
              onPick: () => void save(),
            },
            ...(mine
              ? [
                  {
                    label: 'Открыть другому',
                    icon: 'team' as const,
                    onPick: () => setPane('access'),
                  },
                  {
                    label: 'К чему относится',
                    icon: 'link' as const,
                    onPick: () => setPane('place'),
                  },
                ]
              : []),
            { label: 'История листа', icon: 'history', onPick: () => setPane('history') },
            ...edit.items,
          ]}
        />
      </header>
      {data && <InkBondLine bond={bond} onEdit={() => setPane('place')} />}
      {saving && <p className="ink-state">{saving}</p>}
      {notebook.isError && <Note tone="bad">Рисунок не найден или нет связи с Qubite.</Note>}
      {data?.trashed_at && <Note>Рисунок в корзине. Вернуть его можно в меню «Ещё».</Note>}
      {data && !mine && <Note>Это тетрадь другого человека: он открыл её вам по ссылке.</Note>}
      {data && pages.length === 0 && (
        <Note>Листы ещё не приехали с планшета. Они появятся здесь сами.</Note>
      )}
      <div className={talking ? 'ink-with-talk ink-talk-first' : undefined}>
        <div className="ink-pages">
          {pages.map((page, index) => (
            <TalkSheet key={page.id} state={state} page={page} hidden={!talking || endless}>
              <a
                id={`ink-${page.id}`}
                className="ink-page"
                href={pagePicture(id, page.id, page.revision)}
                target="_blank"
                rel="noreferrer"
                aria-label={`Лист ${index + 1}: открыть картинкой`}
                onClick={(event) => {
                  if (!app) return;
                  event.preventDefault();
                  app.openInk(id);
                }}
              >
                <img
                  src={pagePicture(id, page.id, page.revision)}
                  alt={`Лист ${index + 1}`}
                  loading={index < 2 ? 'eager' : 'lazy'}
                  {...(endless ? {} : { style: { aspectRatio: `${page.width} / ${page.height}` } })}
                />
                {spot?.page === page.id && !endless && (
                  <span
                    className="ink-spot"
                    style={{
                      left: `${(spot.at[0] / page.width) * 100}%`,
                      top: `${(spot.at[1] / page.height) * 100}%`,
                      width: `${(spot.at[2] / page.width) * 100}%`,
                      height: `${(spot.at[3] / page.height) * 100}%`,
                    }}
                  />
                )}
              </a>
            </TalkSheet>
          ))}
        </div>
        {talking && (
          <div className="ink-side">
            {endless && (
              <Note>В черновике без краёв место для комментария выбирают на планшете.</Note>
            )}
            <TalkPanel state={state} pages={pages} />
          </div>
        )}
      </div>

      {edit.sheets}
      <InkAccess id={id} open={pane === 'access'} onClose={closePane} />
      <InkHistory id={id} pages={pages} open={pane === 'history'} onClose={closePane} />
      <InkPlaceSheet
        id={id}
        bond={bond}
        subjects={subjects}
        open={pane === 'place'}
        onClose={closePane}
      />
    </article>
  );
}

/** Место из адреса (`#лист:x,y,ширина,высота`): поиск привёл сюда — показать лист и подсветить. */
function useSpot(ready: boolean) {
  const hash = useRouterState({ select: (state) => state.location.hash });
  const [page = '', at = ''] = hash.split(':');
  useEffect(() => {
    if (ready && page) document.getElementById(`ink-${page}`)?.scrollIntoView({ block: 'center' });
  }, [ready, page]);
  const box = at.split(',').map(Number);
  if (!page || box.length !== 4 || box.some(Number.isNaN)) return null;
  return { page, at: box as [number, number, number, number] };
}
