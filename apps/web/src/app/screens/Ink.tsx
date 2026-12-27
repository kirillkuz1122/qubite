import {
  Button,
  EmptyState,
  Field,
  IconButton,
  Menu,
  Note,
  Segmented,
  Sheet,
  Swap,
} from '@qubite/ui';
import { useNavigate, useRouterState } from '@tanstack/react-router';
import { useEffect, useState } from 'react';
import { androidApp, DRAWING_CLOSED, type InkShelf } from '../android';
import { plural } from '../data';
import {
  changedAt,
  pagePicture,
  useDeleteInk,
  useInkList,
  useInkNotebook,
  useRenameInk,
  type InkHit,
  type InkItem,
} from '../ink';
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
  const navigate = useNavigate();
  const list = useInkList(query);
  const items = list.data?.items ?? [];
  const shelf = list.data?.shelf;
  const app = androidApp();
  const { refetch } = list;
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
      </div>
      {shelf && SHELF[shelf.state] && <p className="ink-state">{SHELF[shelf.state]}</p>}
      {list.isError && (
        <Note tone="bad">Не удалось загрузить рисунки. Проверьте связь и обновите страницу.</Note>
      )}
      {list.isSuccess && items.length === 0 && (
        <EmptyState
          kind="neit"
          title={
            query.trim()
              ? 'Ничего не нашлось.'
              : shelf
                ? 'Здесь будут ваши конспекты.'
                : 'Здесь будут рисунки с планшета.'
          }
          hint={
            query.trim()
              ? 'Почерк читается после того, как рисунок дошёл с планшета.'
              : shelf
                ? 'Нажмите «Новый рисунок» и пишите стилусом.'
                : 'Пишите стилусом в приложении Qubite, а смотрите на любом компьютере.'
          }
        />
      )}
      <ul className="ink-grid">
        {items.map((item) => (
          <li key={item.id}>
            <Card
              item={item}
              onOpen={() =>
                shelf && app
                  ? app.openInk(item.id)
                  : void navigate({ to: '/ink/$id', params: { id: item.id } })
              }
            />
            {shelf && <CardMenu item={item} onChange={() => void refetch()} />}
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

/** Название и удаление прямо на планшете: работает и без сети. */
function CardMenu({ item, onChange }: { item: InkItem; onChange: () => void }) {
  const [title, setTitle] = useState<string | null>(null);
  const [sure, setSure] = useState(false);
  const app = androidApp();
  return (
    <>
      <Menu
        className="ink-card-menu"
        variant="quiet"
        label={`Ещё: ${item.title}`}
        align="end"
        items={[
          { label: 'Переименовать', icon: 'edit', onPick: () => setTitle(item.title) },
          { label: 'Удалить', icon: 'trash', tone: 'bad', onPick: () => setSure(true) },
        ]}
      />
      <TitleSheet
        title={title}
        onTitle={setTitle}
        onSave={(next) => {
          app?.renameInk?.(item.id, next);
          onChange();
        }}
      />
      <DeleteSheet
        open={sure}
        onClose={() => setSure(false)}
        onDelete={() => {
          app?.deleteInk?.(item.id);
          setSure(false);
          onChange();
        }}
      />
    </>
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
      </span>
    </Button>
  );
}

/** Окно названия; `title === null` — закрыто. */
function TitleSheet({
  title,
  onTitle,
  onSave,
}: {
  title: string | null;
  onTitle: (title: string | null) => void;
  onSave: (title: string) => void;
}) {
  return (
    <Sheet open={title !== null} onClose={() => onTitle(null)} title="Название рисунка">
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
        <p>Он исчезнет и на планшете, и на сайте.</p>
        <Button variant="fill" onClick={onDelete}>
          Удалить
        </Button>
      </div>
    </Sheet>
  );
}

function Notebook({ id }: { id: string }) {
  const navigate = useNavigate();
  const notebook = useInkNotebook(id);
  const rename = useRenameInk(id);
  const remove = useDeleteInk(id);
  const [title, setTitle] = useState<string | null>(null);
  const [sure, setSure] = useState(false);
  const back = () => void navigate({ to: '/ink' });
  const data = notebook.data;
  const pages = data?.pages.filter((page) => page.has_preview) ?? [];
  const app = androidApp();
  const spot = useSpot(pages.length > 0);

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
        <Menu
          label="Ещё"
          align="end"
          disabled={!data}
          items={[
            { label: 'Переименовать', icon: 'edit', onPick: () => setTitle(data?.title ?? '') },
            { label: 'Удалить', icon: 'trash', tone: 'bad', onPick: () => setSure(true) },
          ]}
        />
      </header>
      {notebook.isError && <Note tone="bad">Рисунок не найден или нет связи с Qubite.</Note>}
      {(rename.isError || remove.isError) && (
        <Note tone="bad">Не получилось сохранить. Попробуйте ещё раз.</Note>
      )}
      {data && pages.length === 0 && (
        <Note>Листы ещё не приехали с планшета. Они появятся здесь сами.</Note>
      )}
      <div className="ink-pages">
        {pages.map((page, index) => (
          <a
            key={page.id}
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
              {...(data?.kind === 'pages'
                ? { style: { aspectRatio: `${page.width} / ${page.height}` } }
                : {})}
            />
            {spot?.page === page.id && data?.kind === 'pages' && (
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
        ))}
      </div>

      <TitleSheet title={title} onTitle={setTitle} onSave={(next) => rename.mutate(next)} />
      <DeleteSheet
        open={sure}
        onClose={() => setSure(false)}
        onDelete={() =>
          remove.mutate(undefined, { onSuccess: back, onSettled: () => setSure(false) })
        }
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
