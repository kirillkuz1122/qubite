/**
 * Файл или папка «Диска» по ссылке `/d/{token}` (DRIVE-001): без входа и без меню Qubite.
 * Открытая папка и файл живут в адресе (`?folder=`, `?file=`), поэтому «назад» браузера работает.
 */
import { Button, DotText, EmptyState, Field, Note, WIDE, useMedia } from '@qubite/ui';
import { useNavigate, useParams, useSearch } from '@tanstack/react-router';
import { Fragment, useEffect, useMemo, useRef, useState, type ReactNode } from 'react';
import { sharedDrive, useSharedDrive, type DriveCrumb, type DriveItem } from '../app/drive/api';
import { DriveFileBody } from '../app/drive/DriveFileBody';
import { DriveItems } from '../app/drive/DriveItems';
import { DriveViewer } from '../app/drive/DriveViewer';
import { sizeText } from '../app/drive/model';
import { Fail, say } from '../auth/client';
import './shared.css';

const NOT_FOUND = 'Ссылка не работает: её отключили или вышел срок';
const WRONG_PASSWORD = 'Пароль не подошёл';
const EXPIRES_DAY = new Intl.DateTimeFormat('ru-RU', { day: 'numeric', month: 'long' });
/** Пока в списке есть несделанная картинка или лёгкая копия видео, перечитываем его сами. */
const PREVIEW_WAIT = 4_000;
/** Сколько страниц папки догружаем сами, чтобы найти файл из `?file=`. */
const SEEK_PAGES = 20;

/** «открыто до 5 января»; ссылка без срока об этом не говорит. */
function expiresText(iso: string | null | undefined): string | null {
  const date = new Date(iso ?? '');
  if (Number.isNaN(date.getTime())) return null;
  const day = EXPIRES_DAY.format(date);
  return date.getFullYear() === new Date().getFullYear()
    ? `открыто до ${day}`
    : `открыто до ${day} ${date.getFullYear()}`;
}

function Logo() {
  return (
    <div className="drive-shared-logo">
      <DotText text="qubite" pitch={3} assemble={false} repel={0} label="Qubite" />
    </div>
  );
}

function Loading() {
  return (
    <main className="drive-shared drive-shared-door">
      <Logo />
      <p className="drive-shared-state" role="status">
        Загружаю…
      </p>
    </main>
  );
}

/** Путь от открытой по ссылке папки до показываемой: на телефоне — «… / текущая». */
function Trail({
  crumbs,
  wide,
  onGo,
}: {
  crumbs: DriveCrumb[];
  wide: boolean;
  onGo: (index: number) => void;
}): ReactNode {
  if (crumbs.length <= 1) return null;
  const last = crumbs.length - 1;
  const current = crumbs[last];
  if (!current) return null;
  if (!wide) {
    return (
      <nav className="drive-shared-crumbs" aria-label="Путь">
        <Button
          variant="quiet"
          size="sm"
          className="drive-shared-crumb drive-shared-crumb-dots"
          aria-label="На уровень выше"
          onClick={() => onGo(last - 1)}
        >
          …
        </Button>
        <span className="drive-shared-crumb-sep" aria-hidden="true">
          /
        </span>
        <span className="drive-shared-crumb-current" aria-current="page">
          {current.name}
        </span>
      </nav>
    );
  }
  return (
    <nav className="drive-shared-crumbs" aria-label="Путь">
      {crumbs.map((crumb, index) => (
        <Fragment key={crumb.id}>
          {index > 0 && (
            <span className="drive-shared-crumb-sep" aria-hidden="true">
              /
            </span>
          )}
          {index === last ? (
            <span className="drive-shared-crumb-current" aria-current="page">
              {crumb.name}
            </span>
          ) : (
            <Button
              variant="quiet"
              size="sm"
              className="drive-shared-crumb"
              onClick={() => onGo(index)}
            >
              {crumb.name}
            </Button>
          )}
        </Fragment>
      ))}
    </nav>
  );
}

/** Файл или папка по ссылке `/d/{token}` (DRIVE-001): без входа. */
export function SharedDrive() {
  const { token = '' } = useParams({ strict: false }) as { token?: string };
  const search = useSearch({ strict: false }) as { folder?: string; file?: string };
  const folder = search.folder || undefined;
  const file = search.file || undefined;
  const navigate = useNavigate();
  const wide = useMedia(WIDE);
  const shared = useSharedDrive(token, folder);
  const [password, setPassword] = useState('');
  // Файл открыли из списка — закрытие просмотра это шаг назад по истории, а не замена адреса.
  const openedFromList = useRef(false);

  useEffect(() => {
    // Адрес с ключом не должен попасть в чужие журналы через переходы со страницы.
    const meta = document.createElement('meta');
    meta.name = 'referrer';
    meta.content = 'no-referrer';
    document.head.append(meta);
    return () => meta.remove();
  }, []);

  useEffect(() => {
    if (!file) openedFromList.current = false;
  }, [file]);

  const data = shared.view.data;
  const view = shared.view;
  const error = view.error;
  const locked = error instanceof Fail && error.code === 'password_needed';
  const pass = data?.pages[0]?.pass ?? '';
  const source = useMemo(() => sharedDrive(token, pass, folder), [token, pass, folder]);

  const pages = data?.pages ?? [];
  const root = pages[0]?.item;
  const isFile = root?.kind === 'file';
  const items = pages.flatMap((page) => page.items);
  const fileItem = file
    ? items.find((item) => item.id === file && item.kind === 'file')
    : undefined;
  const fetchingMore = view.isFetchingNextPage;
  // Прямой адрес файла: если он на следующей странице, догружаем папку сами.
  const seeking =
    !!file &&
    !!root &&
    !isFile &&
    !fileItem &&
    !!view.hasNextPage &&
    !view.isFetchNextPageError &&
    pages.length < SEEK_PAGES;
  const waiting = pages.some(
    (page) =>
      page.item.preview === 'wait' ||
      page.item.light === 'wait' ||
      page.items.some((item) => item.preview === 'wait' || item.light === 'wait'),
  );
  const refetch = view.refetch;
  const fetchMore = view.fetchNextPage;

  useEffect(() => {
    if (!waiting) return;
    const timer = window.setInterval(() => void refetch(), PREVIEW_WAIT);
    return () => window.clearInterval(timer);
  }, [waiting, refetch]);

  useEffect(() => {
    if (!seeking || fetchingMore) return;
    void fetchMore();
  }, [seeking, fetchingMore, fetchMore]);

  const go = (next: { folder?: string; file?: string }, replace = false) => {
    void navigate({
      to: '/d/$token',
      params: { token },
      search: {
        ...(next.folder ? { folder: next.folder } : {}),
        ...(next.file ? { file: next.file } : {}),
      },
      replace,
    });
  };
  const openFile = (id: string) => {
    openedFromList.current = true;
    go({ ...(folder ? { folder } : {}), file: id });
  };
  const moveFile = (id: string) => {
    go({ ...(folder ? { folder } : {}), file: id }, true);
  };
  const closeFile = () => {
    if (openedFromList.current) {
      openedFromList.current = false;
      window.history.back();
      return;
    }
    go(folder ? { folder } : {}, true);
  };
  const openItem = (item: DriveItem) => {
    if (item.kind === 'folder') go({ folder: item.id });
    else openFile(item.id);
  };
  const goCrumb = (crumbs: DriveCrumb[], index: number) => {
    const crumb = crumbs[index];
    if (!crumb) return;
    if (index === 0) go({});
    else go({ folder: crumb.id });
  };

  if (data) {
    const first = data.pages[0];
    if (!first || !root) return <Loading />;
    const shownName = first.path.at(-1)?.name ?? root.name;
    const fileMissing =
      !!file && !isFile && !fileItem && !seeking && !fetchingMore && !view.isFetchNextPageError;
    const fileTooFar = fileMissing && !!view.hasNextPage;
    return (
      <main className="drive-shared">
        <header className="drive-shared-head">
          <div className="drive-shared-top">
            <Logo />
            {isFile ? (
              <a
                className="q-btn q-fill drive-shared-action"
                href={source.content(root, true)}
                download={root.name}
              >
                <span className="q-dot" aria-hidden="true" />
                Скачать
              </a>
            ) : items.length > 0 ? (
              <a
                className="q-btn q-fill drive-shared-action"
                href={source.archive(items)}
                download={`${shownName}.zip`}
              >
                <span className="q-dot" aria-hidden="true" />
                Скачать всё
              </a>
            ) : null}
          </div>
          <div className="drive-shared-title">
            <h1 className="drive-shared-name">{root.name}</h1>
            <p className="drive-shared-meta">
              {[isFile ? sizeText(root.size) : 'Папка', expiresText(first.expires_at)]
                .filter(Boolean)
                .join(' · ')}
            </p>
          </div>
        </header>
        {!isFile && (
          <Trail crumbs={first.path} wide={wide} onGo={(index) => goCrumb(first.path, index)} />
        )}
        {fileMissing && (
          <Note className="drive-shared-file-note" tone="bad">
            {fileTooFar
              ? 'Файл не открылся: нажмите «Показать ещё», чтобы дойти до него'
              : 'Файл не открылся: его нет в этой папке'}
          </Note>
        )}
        {isFile ? (
          <DriveFileBody item={root} source={source} look="shared" />
        ) : items.length === 0 ? (
          <EmptyState
            kind="neit"
            title="В этой папке пока пусто"
            hint="Тот, кто прислал ссылку, пока не добавил сюда файлы."
          />
        ) : (
          <>
            <DriveItems items={items} source={source} layout="grid" onOpen={openItem} />
            {view.isFetchNextPageError && (
              <Note className="drive-shared-more-error" tone="bad">
                {say(view.error)}
              </Note>
            )}
            {view.hasNextPage && (
              <div className="drive-shared-more">
                <Button disabled={fetchingMore} onClick={() => void view.fetchNextPage()}>
                  {fetchingMore ? 'Загружаю…' : 'Показать ещё'}
                </Button>
              </div>
            )}
          </>
        )}
        {fileItem && (
          <DriveViewer
            items={items}
            id={fileItem.id}
            source={source}
            onMove={moveFile}
            onClose={closeFile}
          />
        )}
      </main>
    );
  }

  if (locked) {
    const unlockError = shared.unlock.error;
    const wrong = unlockError instanceof Fail && unlockError.code === 'password_needed';
    if (shared.unlock.isSuccess && view.isFetching) return <Loading />;
    return (
      <main className="drive-shared drive-shared-door">
        <Logo />
        <form
          className="drive-shared-form"
          onSubmit={(event) => {
            event.preventDefault();
            if (!password.trim() || shared.unlock.isPending) return;
            shared.unlock.mutate(password.trim());
          }}
        >
          <p>Закрыто паролем. Его знает тот, кто прислал ссылку.</p>
          <Field
            label="Пароль"
            type="password"
            reveal
            autoFocus
            value={password}
            error={wrong ? WRONG_PASSWORD : null}
            onChange={(event) => setPassword(event.target.value)}
          />
          {unlockError && !wrong && <Note tone="bad">{say(unlockError)}</Note>}
          <Button
            type="submit"
            variant="fill"
            disabled={!password.trim() || shared.unlock.isPending}
          >
            Открыть
          </Button>
        </form>
      </main>
    );
  }

  if (view.isPending || (view.isError && view.isFetching)) return <Loading />;

  if (view.isError) {
    const message = say(error);
    if (error instanceof Fail && error.status === 404) {
      return (
        <main className="drive-shared drive-shared-door">
          <Logo />
          <EmptyState className="drive-shared-gone" kind="neit" title={NOT_FOUND} />
        </main>
      );
    }
    return (
      <main className="drive-shared drive-shared-door">
        <Logo />
        <div className="drive-shared-error">
          <Note tone="bad">{message}</Note>
          <Button onClick={() => void view.refetch()}>Ещё раз</Button>
        </div>
      </main>
    );
  }

  return <Loading />;
}
