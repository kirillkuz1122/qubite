import { Button, DotText, EmptyState, Field, Note, useToast } from '@qubite/ui';
import { useNavigate, useParams } from '@tanstack/react-router';
import { useEffect, useState } from 'react';
import { androidApp } from '../app/android';
import { download, fileName } from '../app/download';
import { pdfOf } from '../app/ink-pdf';
import { ACCESS, sharedPicture, useInkTalk, useSharedInk } from '../app/ink-share';
import { TalkPanel, TalkSheet } from '../app/screens/InkTalk';
import '../app/ink.css';
import { Fail, say, useMe } from '../auth/client';
import './shared.css';

const NAME = 'qubite.ink.guest';
const guestName = () => {
  try {
    return localStorage.getItem(NAME) ?? '';
  } catch {
    return '';
  }
};

/** Тетрадь по ссылке `/r/{token}` (INK-011): без входа, а вошедший может забрать её к себе. */
export function SharedInk() {
  const { token = '' } = useParams({ strict: false }) as { token?: string };
  const shared = useSharedInk(token);
  const me = useMe();
  const navigate = useNavigate();
  const toast = useToast();
  const [password, setPassword] = useState('');
  const [name, setName] = useState(guestName);
  const [busy, setBusy] = useState('');
  const data = shared.view.data;
  const locked = shared.view.error instanceof Fail && shared.view.error.code === 'password_needed';

  useEffect(() => {
    // Адрес с ключом не должен попасть в чужие журналы через переходы со страницы.
    const meta = document.createElement('meta');
    meta.name = 'referrer';
    meta.content = 'no-referrer';
    document.head.append(meta);
    return () => meta.remove();
  }, []);

  const guest = me.data?.display_name || name.trim();
  const state = useInkTalk({
    items: data?.comments ?? [],
    ...(data && data.access !== 'view' && data.kind !== 'canvas'
      ? {
          add: async (note) => {
            if (!guest) throw new Fail('name', 'Сначала напишите, как вас зовут', 0);
            try {
              localStorage.setItem(NAME, guest);
            } catch {
              // Имя спросим в следующий раз.
            }
            await shared.comment.mutateAsync({ ...note, name: guest });
          },
        }
      : {}),
  });

  if (!data)
    return (
      <main className="ink-shared ink-shared-door">
        <h1 className="ink-shared-dots">
          <DotText text="РИСУНОК" pitch={5} color="orange" label="Рисунок" />
        </h1>
        {locked ? (
          <form
            className="ink-form"
            onSubmit={(event) => {
              event.preventDefault();
              shared.unlock.mutate(password);
            }}
          >
            <p>Тетрадь закрыта паролем. Его знает тот, кто прислал ссылку.</p>
            <Field
              label="Пароль"
              type="password"
              reveal
              autoFocus
              value={password}
              error={shared.unlock.isError ? say(shared.unlock.error) : null}
              onChange={(event) => setPassword(event.target.value)}
            />
            <Button type="submit" variant="fill" disabled={!password || shared.unlock.isPending}>
              Открыть
            </Button>
          </form>
        ) : (
          shared.view.isError && (
            <EmptyState kind="neit" title="Ссылка не работает." hint={say(shared.view.error)} />
          )
        )}
      </main>
    );

  const pages = data.pages.filter((page) => page.has_preview);
  const endless = data.kind === 'canvas';
  const save = async () => {
    try {
      const file = await pdfOf(
        pages.map((page) => ({
          url: sharedPicture(token, page.id, page.revision, data.pass),
          width: page.width,
          height: page.height,
        })),
        data.title,
        endless,
        (done) => setBusy(`Собираю PDF: ${done} из ${pages.length}`),
      );
      download(file, fileName(data.title, 'pdf', 'Рисунок'));
    } catch {
      toast.show('PDF не собрался. Попробуйте ещё раз.', { tone: 'bad' });
    }
    setBusy('');
  };
  const join = () =>
    shared.join.mutate(password || undefined, {
      onSuccess: ({ id }) => {
        const app = androidApp();
        if (app) app.openInk(id);
        else void navigate({ to: '/ink/$id', params: { id } });
      },
      onError: (error) => toast.show(say(error), { tone: 'bad' }),
    });

  return (
    <main className="ink-shared">
      <header className="ink-shared-head">
        <div>
          <h1 className="ink-title">{data.title}</h1>
          <small>Вам открыли тетрадь: можно {ACCESS[data.access] ?? 'смотреть'}</small>
        </div>
        <Button disabled={!!busy || pages.length === 0} onClick={() => void save()}>
          {busy || 'Скачать PDF'}
        </Button>
        {me.data ? (
          <Button variant="fill" disabled={shared.join.isPending} onClick={join}>
            Открыть у себя
          </Button>
        ) : (
          data.access === 'edit' && (
            <Button
              variant="fill"
              onClick={() =>
                location.assign(
                  `/auth?${new URLSearchParams({ return_to: location.pathname }).toString()}`,
                )
              }
            >
              Войти и рисовать
            </Button>
          )
        )}
      </header>
      {pages.length === 0 && (
        <Note>В тетради пока ничего нарисовано. Страница обновится сама.</Note>
      )}
      <div className={data.access === 'view' && !data.comments.length ? '' : 'ink-with-talk'}>
        <div className="ink-pages">
          {pages.map((page, i) => (
            <TalkSheet key={page.id} state={state} page={page} hidden={endless}>
              <div id={`ink-${page.id}`} className="ink-page">
                <img
                  src={sharedPicture(token, page.id, page.revision, data.pass)}
                  alt={`Лист ${i + 1}`}
                  loading={i < 2 ? 'eager' : 'lazy'}
                  {...(endless ? {} : { style: { aspectRatio: `${page.width} / ${page.height}` } })}
                />
              </div>
            </TalkSheet>
          ))}
        </div>
        {(data.access !== 'view' || data.comments.length > 0) && (
          <div className="ink-side">
            {data.access !== 'view' && !me.data && (
              <Field
                label="Как вас зовут"
                value={name}
                maxLength={60}
                onChange={(event) => setName(event.target.value)}
              />
            )}
            <TalkPanel state={state} pages={pages} />
          </div>
        )}
      </div>
    </main>
  );
}
