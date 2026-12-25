import { Button, EmptyState, Field, IconButton, Menu, Note, Sheet, Swap } from '@qubite/ui';
import { useNavigate, useRouterState } from '@tanstack/react-router';
import { useState } from 'react';
import { androidApp } from '../android';
import { plural } from '../data';
import {
  changedAt,
  pagePicture,
  useDeleteInk,
  useInkList,
  useInkNotebook,
  useRenameInk,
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
  const navigate = useNavigate();
  const list = useInkList(query);
  const items = list.data?.items ?? [];
  return (
    <section aria-label="Рисунки">
      <Field
        className="ink-search"
        label="Поиск по названию и рукописному тексту"
        placeholder="Поиск по названию и почерку"
        type="search"
        value={query}
        onChange={(event) => setQuery(event.target.value)}
      />
      {list.isError && (
        <Note tone="bad">Не удалось загрузить рисунки. Проверьте связь и обновите страницу.</Note>
      )}
      {list.isSuccess && items.length === 0 && (
        <EmptyState
          kind="neit"
          title={query.trim() ? 'Ничего не нашлось.' : 'Здесь будут рисунки с планшета.'}
          hint={
            query.trim()
              ? 'Почерк читается после того, как рисунок дошёл с планшета.'
              : 'Пишите стилусом в приложении Qubite, а смотрите на любом компьютере.'
          }
        />
      )}
      <ul className="ink-grid">
        {items.map((item) => (
          <li key={item.id}>
            <Card
              item={item}
              onOpen={() => void navigate({ to: '/ink/$id', params: { id: item.id } })}
            />
          </li>
        ))}
      </ul>
    </section>
  );
}

function Card({ item, onOpen }: { item: InkItem; onOpen: () => void }) {
  return (
    <Button className="ink-card" variant="quiet" onClick={onOpen}>
      <span className={`ink-cover${item.kind === 'canvas' ? ' ink-cover-fit' : ''}`}>
        {item.cover && (
          <img
            src={pagePicture(item.id, item.cover.page_id, item.cover.revision)}
            alt=""
            loading="lazy"
          />
        )}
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

  return (
    <article className="ink-notebook">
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
      <div className={data?.kind === 'canvas' ? 'ink-pages ink-pages-wide' : 'ink-pages'}>
        {pages.map((page, index) => (
          <a
            key={page.id}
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
          </a>
        ))}
      </div>

      <Sheet open={title !== null} onClose={() => setTitle(null)} title="Название рисунка">
        <form
          className="ink-form"
          onSubmit={(event) => {
            event.preventDefault();
            if (title?.trim()) rename.mutate(title.trim());
            setTitle(null);
          }}
        >
          <Field
            label="Название"
            value={title ?? ''}
            maxLength={200}
            onChange={(event) => setTitle(event.target.value)}
          />
          <Button type="submit" variant="fill" disabled={!title?.trim()}>
            Сохранить
          </Button>
        </form>
      </Sheet>
      <Sheet open={sure} onClose={() => setSure(false)} title="Удалить рисунок?">
        <div className="ink-form">
          <p>Он исчезнет и на планшете, и здесь.</p>
          <Button
            variant="fill"
            onClick={() =>
              remove.mutate(undefined, { onSuccess: back, onSettled: () => setSure(false) })
            }
          >
            Удалить
          </Button>
        </div>
      </Sheet>
    </article>
  );
}
