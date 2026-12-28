import { Button, Field, IconButton, Note, Segmented, Sheet, Switch, useToast } from '@qubite/ui';
import { useState } from 'react';
import { say } from '../../auth/client';
import { ACCESS, linkAddress, useInkLinks, useInkPeople } from '../ink-share';

const RIGHTS = [
  { value: 'view', label: 'Смотреть' },
  { value: 'comment', label: 'Комментировать' },
  { value: 'edit', label: 'Рисовать' },
];
const TERMS = [
  { value: '1', label: 'День' },
  { value: '7', label: 'Неделя' },
  { value: '30', label: 'Месяц' },
  { value: '', label: 'Без срока' },
];
const day = (iso: string) =>
  new Date(iso).toLocaleDateString('ru', { day: 'numeric', month: 'long' });

/** «Кому открыто»: сделать ссылку со сроком и паролем, закрыть её, убрать человека. */
export function InkAccess({
  id,
  open,
  onClose,
}: {
  id: string;
  open: boolean;
  onClose: () => void;
}) {
  const people = useInkPeople(id, open);
  const links = useInkLinks(id);
  const toast = useToast();
  const [access, setAccess] = useState('view');
  const [days, setDays] = useState('7');
  const [locked, setLocked] = useState(false);
  const [password, setPassword] = useState('');
  const [made, setMade] = useState<string | null>(null);

  const copy = async (address: string) => {
    try {
      await navigator.clipboard.writeText(address);
      toast.show('Ссылка скопирована');
    } catch {
      toast.show('Скопируйте ссылку из поля', { tone: 'info' });
    }
  };
  const create = () =>
    links.create.mutate(
      {
        access: access as 'view' | 'comment' | 'edit',
        days: days ? Number(days) : null,
        password: locked ? password.trim() : null,
      },
      {
        onSuccess: ({ token }) => {
          const address = linkAddress(token);
          setMade(address);
          setPassword('');
          setLocked(false);
          void copy(address);
        },
      },
    );
  const data = people.data;

  return (
    <Sheet
      open={open}
      onClose={() => {
        setMade(null);
        onClose();
      }}
      title="Кому открыто"
    >
      <div className="ink-form">
        <div>
          <p className="q-field-label">Что можно по ссылке</p>
          <Segmented label="Что можно" value={access} options={RIGHTS} onChange={setAccess} />
        </div>
        <div>
          <p className="q-field-label">Сколько она действует</p>
          <Segmented label="Срок" value={days} options={TERMS} onChange={setDays} />
        </div>
        <div className="ink-switch">
          <span>
            Спрашивать пароль<small>ссылку могут переслать дальше</small>
          </span>
          <Switch label="Спрашивать пароль" checked={locked} onChange={setLocked} />
        </div>
        {locked && (
          <Field
            label="Пароль ссылки"
            value={password}
            maxLength={100}
            autoComplete="off"
            onChange={(event) => setPassword(event.target.value)}
          />
        )}
        <Button
          variant="fill"
          disabled={links.create.isPending || (locked && password.trim().length < 4)}
          onClick={create}
        >
          Сделать ссылку
        </Button>
        {links.create.isError && <Note tone="bad">{say(links.create.error)}</Note>}
        {made && (
          <div className="ink-link-made">
            <Field
              label="Ссылка"
              value={made}
              readOnly
              onFocus={(event) => event.target.select()}
            />
            <Button size="sm" onClick={() => void copy(made)}>
              Скопировать
            </Button>
            <small>Полный адрес виден только сейчас: потом останется лишь закрыть её.</small>
          </div>
        )}
        {data && data.links.length > 0 && (
          <ul className="ink-people" aria-label="Действующие ссылки">
            {data.links.map((link) => (
              <li key={link.id}>
                <span>
                  <b>Можно {ACCESS[link.access]}</b>
                  <small>
                    {link.expires_at ? `до ${day(link.expires_at)}` : 'без срока'}
                    {link.has_password && ' · с паролем'} · открывали: {link.opened}
                  </small>
                </span>
                <Button size="sm" variant="quiet" onClick={() => links.close.mutate(link.id)}>
                  Закрыть
                </Button>
              </li>
            ))}
          </ul>
        )}
        {data && data.members.length > 0 && (
          <ul className="ink-people" aria-label="Люди">
            {data.members.map((member) => (
              <li key={member.account_id}>
                <span>
                  <b>{member.name}</b>
                  <small>может {ACCESS[member.access]}</small>
                </span>
                <IconButton
                  icon="close"
                  label={`Убрать: ${member.name}`}
                  onClick={() => links.expel.mutate(member.account_id)}
                />
              </li>
            ))}
          </ul>
        )}
      </div>
    </Sheet>
  );
}
