import { Button, Field, Note, Segmented, Sheet, Switch, useToast } from '@qubite/ui';
import { memo, useEffect, useRef, useState } from 'react';
import { say } from '../../auth/client';
import {
  linkAddress,
  useDriveLinkActions,
  useDriveLinks,
  type DriveItem,
  type DriveLink,
} from './api';
import './share.css';

/** Окно «Поделиться» (DRIVE-001): `item === null` — закрыто. */
export interface DriveShareProps {
  item: DriveItem | null;
  onClose: () => void;
}

const TERMS = [
  { value: '1', label: 'День' },
  { value: '7', label: 'Неделя' },
  { value: '30', label: 'Месяц' },
  { value: '', label: 'Без срока' },
];
const day = (iso: string) =>
  new Date(iso).toLocaleDateString('ru', { day: 'numeric', month: 'long' });

/** Без лишних перерисовок от ввода пароля: иначе пружина ручки переключателя может застрять. */
const PasswordSwitch = memo(Switch);

/** Действующая ссылка: до какого числа, что с ней было и что с ней сделать. Общая для окна и вкладки «Ссылки». */
export function DriveLinkCard({
  link,
  disabled,
  showItem = false,
  onCopy,
  onClose,
}: {
  link: DriveLink;
  disabled?: boolean;
  showItem?: boolean;
  onCopy: (address: string) => void;
  onClose: (id: string) => void;
}) {
  const until = link.expires_at ? `до ${day(link.expires_at)}` : 'без срока';
  const terms = `${until} · ${link.has_password ? 'с паролем' : 'без пароля'}`;
  return (
    <li className="drive-share-link">
      <span className="drive-share-link-info">
        <b className="drive-share-link-item">{showItem ? link.name : terms}</b>
        {showItem && <small>{terms}</small>}
        <small>
          открыли {link.opened} · скачали {link.downloads}
        </small>
        <small className="drive-share-link-address" title={linkAddress(link.token)}>
          /d/{link.token}
        </small>
      </span>
      <span className="drive-share-link-actions">
        <Button size="sm" disabled={disabled} onClick={() => onCopy(linkAddress(link.token))}>
          Скопировать
        </Button>
        <Button size="sm" variant="quiet" disabled={disabled} onClick={() => onClose(link.id)}>
          Отключить
        </Button>
      </span>
    </li>
  );
}

/** На телефоне ссылку можно отправить через системное окно «Поделиться»; на ПК только копируем. */
const shareOnPhone = () =>
  typeof navigator.share === 'function' &&
  typeof matchMedia === 'function' &&
  matchMedia('(pointer: coarse)').matches;

export function DriveShare({ item, onClose }: DriveShareProps) {
  return (
    <Sheet open={item !== null} onClose={onClose} title="Поделиться">
      {item !== null && <ShareBody key={item.id} item={item} />}
    </Sheet>
  );
}

function ShareBody({ item }: { item: DriveItem }) {
  const links = useDriveLinks(item.id, true);
  const { create: createLink, close: closeLink } = useDriveLinkActions();
  const toast = useToast();
  const [days, setDays] = useState('7');
  const [locked, setLocked] = useState(false);
  const [password, setPassword] = useState('');
  /** Буфер обмена недоступен: адрес копируют из поля. */
  const [bare, setBare] = useState<string | null>(null);
  const field = useRef<HTMLInputElement>(null);

  useEffect(() => {
    if (!bare) return;
    field.current?.focus();
    field.current?.select();
  }, [bare]);

  const copy = async (address: string, share = false) => {
    try {
      await navigator.clipboard.writeText(address);
      setBare(null);
      toast.show('Ссылка скопирована');
    } catch {
      setBare(address);
      toast.show('Скопируйте ссылку из поля', { tone: 'info' });
    }
    if (share && shareOnPhone()) {
      try {
        await navigator.share({ url: address });
      } catch {
        // Системное окно закрыли — ссылка уже скопирована.
      }
    }
  };

  const busy = createLink.isPending || closeLink.isPending;
  const badPassword = locked && password.trim().length < 4;
  // Мутация становится pending только после перерисовки: двойное быстрое нажатие успело бы
  // создать две ссылки. Закрываем эту дыру флагом сразу, до первого mutate.
  const making = useRef(false);
  const make = () => {
    if (busy || badPassword || making.current) return;
    making.current = true;
    createLink.mutate(
      {
        item: item.id,
        days: days ? Number(days) : null,
        password: locked ? password.trim() : null,
      },
      {
        onSuccess: ({ token }) => {
          setPassword('');
          setLocked(false);
          void copy(linkAddress(token), true);
        },
        onSettled: () => {
          making.current = false;
        },
      },
    );
  };
  const data = links.data;
  const close = (id: string) => {
    const closing = data?.items.find((link) => link.id === id);
    closeLink.mutate(id, {
      onSuccess: () => {
        // Отключённую ссылку нельзя больше предлагать скопировать из поля.
        if (closing && bare === linkAddress(closing.token)) setBare(null);
      },
    });
  };

  return (
    <div className="drive-share">
      <div className="drive-share-form">
        <div>
          <p className="q-field-label">Срок ссылки</p>
          <Segmented label="Срок ссылки" value={days} options={TERMS} onChange={setDays} />
        </div>
        <div className="drive-share-switch">
          <span>
            Пароль<small>ссылку могут переслать дальше</small>
          </span>
          <PasswordSwitch label="Пароль" checked={locked} onChange={setLocked} />
        </div>
        {locked && (
          <Field
            label="Пароль ссылки"
            type="password"
            reveal
            hint="От 4 знаков"
            value={password}
            maxLength={100}
            autoComplete="off"
            onChange={(event) => setPassword(event.target.value)}
          />
        )}
        <Button variant="fill" disabled={busy || badPassword} onClick={make}>
          Сделать ссылку
        </Button>
        {createLink.isError && <Note tone="bad">{say(createLink.error)}</Note>}
        {bare && (
          <Field
            ref={field}
            label="Скопируйте ссылку отсюда"
            value={bare}
            readOnly
            onFocus={(event) => event.target.select()}
          />
        )}
      </div>
      <div className="drive-share-list">
        {links.isError && <Note tone="bad">{say(links.error)}</Note>}
        {closeLink.isError && <Note tone="bad">{say(closeLink.error)}</Note>}
        {data && data.items.length === 0 && <p className="drive-share-empty">Ссылок пока нет</p>}
        {data && data.items.length > 0 && (
          <ul className="drive-share-links" aria-label="Действующие ссылки">
            {data.items.map((link) => (
              <DriveLinkCard
                key={link.id}
                link={link}
                disabled={busy}
                onCopy={(address) => void copy(address)}
                onClose={close}
              />
            ))}
          </ul>
        )}
      </div>
    </div>
  );
}
