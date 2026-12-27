import { Button, Field, IconButton, Note } from '@qubite/ui';
import { useState, type FormEvent, type MouseEvent, type ReactNode } from 'react';
import { say } from '../../auth/client';
import { changedAt } from '../ink';
import { threads, type InkComment, type InkNote } from '../ink-share';

/** Кто пишет и что ему можно. */
export interface Talk {
  items: InkComment[];
  /** Нет — только читать. */
  add?: (note: InkNote) => Promise<unknown>;
  resolve?: (comment: string, resolved: boolean) => void;
  remove?: (comment: InkComment) => void;
  /** Хозяин тетради убирает любой комментарий. */
  owner?: boolean;
}

type Spot = Pick<InkNote, 'page_id' | 'x' | 'y'>;

/** Комментарии одной тетради: какой открыт и где ставят новый. */
export function useTalk(talk: Talk) {
  const [placing, setPlacing] = useState(false);
  const [spot, setSpot] = useState<Spot | null>(null);
  const [open, setOpen] = useState<string | null>(null);
  return { talk, placing, setPlacing, spot, setSpot, open, setOpen };
}
type TalkState = ReturnType<typeof useTalk>;

/**
 * Лист с метками комментариев. Пока ставят новый, нажатие на лист выбирает место; в остальное
 * время лист ведёт себя как обычно.
 */
export function TalkSheet({
  state,
  page,
  hidden = false,
  children,
}: {
  state: TalkState;
  page: { id: string; width: number; height: number };
  /** Комментарии закрыты или на этой картинке места не отметить. */
  hidden?: boolean;
  children: ReactNode;
}) {
  const { talk, placing, setPlacing, spot, setSpot, open, setOpen } = state;
  const here = threads(talk.items).filter(
    ({ head }) => head.page_id === page.id && (!head.resolved_at || head.id === open),
  );
  const place = (event: MouseEvent<HTMLDivElement>) => {
    if (!placing) return;
    event.preventDefault();
    event.stopPropagation();
    const box = event.currentTarget.getBoundingClientRect();
    setSpot({
      page_id: page.id,
      x: ((event.clientX - box.left) / box.width) * page.width,
      y: ((event.clientY - box.top) / box.height) * page.height,
    });
    setPlacing(false);
    setOpen(null);
  };
  const at = (x: number, y: number) => ({
    left: `${(x / page.width) * 100}%`,
    top: `${(y / page.height) * 100}%`,
  });
  return (
    <div
      className={placing ? 'ink-talk-sheet ink-placing' : 'ink-talk-sheet'}
      onClickCapture={place}
    >
      {children}
      {(hidden ? [] : here).map(({ head, replies }) => (
        <button
          key={head.id}
          type="button"
          className={open === head.id ? 'ink-pin q-on' : 'ink-pin'}
          style={at(head.x, head.y)}
          aria-label={`Комментарий: ${head.author}. ${head.body}`}
          onClick={() => setOpen(open === head.id ? null : head.id)}
        >
          {replies.length + 1}
        </button>
      ))}
      {spot?.page_id === page.id && (
        <span className="ink-pin ink-pin-new" style={at(spot.x, spot.y)} />
      )}
    </div>
  );
}

/** Список комментариев: ветки по листам, новый и ответы. */
export function TalkPanel({ state, pages }: { state: TalkState; pages: { id: string }[] }) {
  const { talk, placing, setPlacing, spot, setSpot, open, setOpen } = state;
  const [closed, setClosed] = useState(false);
  const all = threads(talk.items);
  const done = all.filter(({ head }) => head.resolved_at).length;
  const shown = all.filter(({ head }) => closed || !head.resolved_at || head.id === open);
  return (
    <aside className="ink-talk" aria-label="Комментарии">
      {talk.add && !spot && (
        <Button variant={placing ? 'outline' : 'fill'} onClick={() => setPlacing(!placing)}>
          {placing ? 'Нажмите на место листа' : 'Новый комментарий'}
        </Button>
      )}
      {spot && talk.add && (
        <Write
          label="Комментарий"
          send={(body) => talk.add!({ ...spot, parent_id: null, body })}
          done={() => setSpot(null)}
          cancel={() => setSpot(null)}
        />
      )}
      {shown.length === 0 && !spot && (
        <p className="ink-state">
          {talk.add
            ? 'Комментариев пока нет: нажмите кнопку и выберите место.'
            : 'Комментариев пока нет.'}
        </p>
      )}
      <ul className="ink-threads">
        {shown.map(({ head, replies }) => {
          const n = pages.findIndex((page) => page.id === head.page_id) + 1;
          return (
            <li key={head.id} className={head.resolved_at ? 'ink-thread ink-done' : 'ink-thread'}>
              <Button
                size="sm"
                variant="quiet"
                onClick={() => {
                  setOpen(open === head.id ? null : head.id);
                  document
                    .getElementById(`ink-${head.page_id}`)
                    ?.scrollIntoView({ block: 'center', behavior: 'smooth' });
                }}
              >
                {n > 0 ? `Лист ${n}` : 'Удалённый лист'}
              </Button>
              {[head, ...replies].map((one) => (
                <div key={one.id} className="ink-said">
                  <b>{one.author}</b> <small>{changedAt(one.created_at)}</small>
                  <p>{one.body}</p>
                  {talk.remove && (one.mine || talk.owner) && (
                    <IconButton
                      icon="trash"
                      label={`Удалить: ${one.body.slice(0, 40)}`}
                      onClick={() => talk.remove!(one)}
                    />
                  )}
                </div>
              ))}
              {open === head.id && talk.add && (
                <Write
                  label="Ответ"
                  send={(body) =>
                    talk.add!({
                      page_id: head.page_id,
                      x: head.x,
                      y: head.y,
                      parent_id: head.id,
                      body,
                    })
                  }
                  done={() => {}}
                />
              )}
              {talk.resolve && (
                <Button
                  size="sm"
                  variant="quiet"
                  onClick={() => talk.resolve!(head.id, !head.resolved_at)}
                >
                  {head.resolved_at ? 'Открыть снова' : 'Решено'}
                </Button>
              )}
            </li>
          );
        })}
      </ul>
      {done > 0 && (
        <Button size="sm" variant="quiet" onClick={() => setClosed(!closed)}>
          {closed ? 'Скрыть решённые' : `Решённые: ${done}`}
        </Button>
      )}
    </aside>
  );
}

function Write({
  label,
  send,
  done,
  cancel,
}: {
  label: string;
  send: (body: string) => Promise<unknown>;
  done: () => void;
  cancel?: () => void;
}) {
  const [body, setBody] = useState('');
  const [busy, setBusy] = useState(false);
  const [problem, setProblem] = useState('');
  const submit = async (event: FormEvent) => {
    event.preventDefault();
    if (!body.trim() || busy) return;
    setBusy(true);
    setProblem('');
    try {
      await send(body.trim());
      setBody('');
      done();
    } catch (error) {
      setProblem(say(error));
    } finally {
      setBusy(false);
    }
  };
  return (
    <form className="ink-write" onSubmit={(event) => void submit(event)}>
      <Field
        label={label}
        value={body}
        maxLength={2000}
        autoFocus
        onChange={(event) => setBody(event.target.value)}
      />
      <div>
        <Button type="submit" size="sm" variant="fill" disabled={busy || !body.trim()}>
          Отправить
        </Button>
        {cancel && (
          <Button size="sm" variant="quiet" onClick={cancel}>
            Отмена
          </Button>
        )}
      </div>
      {problem && <Note tone="bad">{problem}</Note>}
    </form>
  );
}
