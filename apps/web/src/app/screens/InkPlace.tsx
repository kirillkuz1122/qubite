import { Button, Field, Note, Sheet } from '@qubite/ui';
import { useNavigate } from '@tanstack/react-router';
import { useMemo, useState } from 'react';
import { say } from '../../auth/client';
import { linkHref } from '../docs/links';
import { androidApp } from '../android';
import { useInkOf, useInkPlace, type InkBond } from '../ink';
import { SecHead } from '../parts';
import { usePlanner } from '../planner-context';

type Target = { id: string; kind: 'planner.task' | 'planner.project'; title: string };

/** Живые проекты и несделанные дела; ищем по началу любого слова. */
export function inkTargets(
  data: ReturnType<typeof usePlanner>['data'],
  query: string,
  limit = 8,
): Target[] {
  const q = query.trim().toLowerCase();
  const fits = (title: string) =>
    !q ||
    title
      .toLowerCase()
      .split(/\s+/)
      .some((word) => word.startsWith(q)) ||
    title.toLowerCase().includes(q);
  return [
    ...data.projects
      .filter((one) => one.status === 'active' && fits(one.title))
      .map(({ id, title }): Target => ({ id, title, kind: 'planner.project' })),
    ...data.tasks
      .filter((one) => one.status !== 'done' && fits(one.title))
      .sort((a, b) => (a.due_date ?? '9999').localeCompare(b.due_date ?? '9999'))
      .map(({ id, title }): Target => ({ id, title, kind: 'planner.task' })),
  ].slice(0, limit);
}

const useTarget = (id: string | null): Target | null => {
  const { data } = usePlanner();
  return useMemo(() => {
    const project = data.projects.find((one) => one.id === id);
    if (project) return { id: project.id, kind: 'planner.project', title: project.title };
    const task = data.tasks.find((one) => one.id === id);
    return task ? { id: task.id, kind: 'planner.task', title: task.title } : null;
  }, [data, id]);
};

/** Строка под названием тетради: предмет и дело, к которым она относится. */
export function InkBondLine({ bond, onEdit }: { bond: InkBond; onEdit: () => void }) {
  const target = useTarget(bond.target_id);
  const navigate = useNavigate();
  if (!bond.subject && !target) return null;
  return (
    <p className="ink-bond">
      {bond.subject && (
        <Button size="sm" variant="quiet" onClick={onEdit}>
          {bond.subject}
        </Button>
      )}
      {target && (
        <Button
          size="sm"
          variant="quiet"
          onClick={() => void navigate({ href: linkHref(target.id, target.kind) })}
        >
          {target.kind === 'planner.project' ? 'Проект' : 'Дело'}: {target.title}
        </Button>
      )}
    </p>
  );
}

/** «К чему относится»: предмет, дело (в том числе домашка) или проект. */
export function InkPlaceSheet({
  id,
  bond,
  subjects,
  open,
  onClose,
}: {
  id: string;
  bond: InkBond;
  subjects: string[];
  open: boolean;
  onClose: () => void;
}) {
  const { data } = usePlanner();
  const save = useInkPlace(id);
  const [subject, setSubject] = useState<string | null>(null);
  const [query, setQuery] = useState('');
  const now = useTarget(bond.target_id);
  const value = subject ?? bond.subject;
  const close = () => {
    setSubject(null);
    setQuery('');
    onClose();
  };
  const put = (change: Partial<InkBond>) =>
    save.mutate({ subject: value.trim(), ...change }, { onSuccess: close });
  return (
    <Sheet open={open} onClose={close} title="К чему относится">
      <form
        className="ink-form"
        onSubmit={(event) => {
          event.preventDefault();
          put({});
        }}
      >
        <Field
          label="Предмет"
          placeholder="Физика"
          value={value}
          maxLength={100}
          onChange={(event) => setSubject(event.target.value)}
        />
        {subjects.length > 0 && (
          <div className="ink-folders" role="group" aria-label="Мои предметы">
            {subjects.map((name) => (
              <Button key={name} size="sm" onClick={() => setSubject(name)}>
                {name}
              </Button>
            ))}
          </div>
        )}
        {now && (
          <p>
            Сейчас: {now.title}{' '}
            <Button size="sm" variant="quiet" onClick={() => put({ target_id: null })}>
              Отвязать
            </Button>
          </p>
        )}
        <Field
          label="Дело, домашка или проект"
          placeholder="Начните писать название"
          value={query}
          onChange={(event) => setQuery(event.target.value)}
        />
        <div className="ink-targets" role="group" aria-label="Привязать к">
          {inkTargets(data, query).map((one) => (
            <Button
              key={one.id}
              size="sm"
              variant="quiet"
              onClick={() => put({ target_id: one.id })}
            >
              {one.kind === 'planner.project' ? '# ' : ''}
              {one.title}
            </Button>
          ))}
        </div>
        {save.isError && <Note tone="bad">{say(save.error)}</Note>}
        <Button type="submit" variant="fill" disabled={save.isPending}>
          Сохранить предмет
        </Button>
      </form>
    </Sheet>
  );
}

/** Рисунки, привязанные к проекту или делу. */
export function InkOf({ target }: { target: string }) {
  const items = useInkOf(target);
  const navigate = useNavigate();
  if (!items.length) return null;
  return (
    <section aria-label="Рисунки проекта">
      <SecHead text="РИСУНКИ" label="Рисунки" />
      <ul className="ink-grid">
        {items.map((item) => (
          <li key={item.id}>
            <Button
              className="ink-card"
              variant="quiet"
              onClick={() => {
                const app = androidApp();
                if (app) app.openInk(item.id);
                else void navigate({ to: '/ink/$id', params: { id: item.id } });
              }}
            >
              <span className={`ink-cover${item.kind === 'canvas' ? ' ink-cover-fit' : ''}`}>
                {item.cover && <img src={item.cover} alt="" loading="lazy" />}
              </span>
              <span className="ink-card-title">{item.title}</span>
            </Button>
          </li>
        ))}
      </ul>
    </section>
  );
}
