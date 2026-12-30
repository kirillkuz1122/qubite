import {
  Button,
  COMPANION_COLOR,
  DEFAULT_LOOK,
  Note,
  Presence,
  Range,
  Segmented,
  Swap,
  SwipeTabs,
  Switch,
  useLook,
  type MotionChoice,
  type ThemeChoice,
} from '@qubite/ui';
import { Link, useNavigate, useRouterState } from '@tanstack/react-router';
import { useQuery } from '@tanstack/react-query';
import { useState } from 'react';
import { api } from '../../api';
import { builtLine, rollbackLine, updatedLine, versionLine } from '../../deploy-view';
import { useShell } from '../context';
import { HELPERS } from '../data';
import { SecHead } from '../parts';
import { useStore } from '../state';
import { must, useMe } from '../../auth/client';
import { AiSettings } from './AiSettings';
import { DeviceGroup } from './DeviceGroup';
import { VoiceSettings } from './VoiceSettings';
import { WhatsNewSheet } from './WhatsNewSheet';
import { useMyAi } from '../ai-me';
import { usd } from '../ai-view';
import { AccountContent } from '../../auth/Account';
import { forgetTour } from '../tour/seen';

/** Кто вошёл (AUTH-005): ссылка на «Аккаунт» или на вход. */
function AccountRow() {
  const me = useMe();
  const who = me.data;
  return (
    <Link className="set" data-obj="set-account" to={who ? '/account' : '/auth'}>
      <span className="lbl">
        {who ? 'Аккаунт' : 'Войти'}
        <small>
          {who
            ? `${who.display_name || who.email} · ${who.is_owner ? 'владелец · ' : ''}сессии, привязка входов, выход`
            : 'чтобы записи сохранялись на сервере и были на всех устройствах'}
        </small>
      </span>
      <span className="later">→</span>
    </Link>
  );
}

/** «Управление Qubite» — только owner (OWNER_CONSOLE: скрытый раздел настроек). */
function ConsoleRow() {
  const me = useMe();
  if (!me.data?.is_owner) return null;
  return (
    <Link className="set" data-obj="set-console" to="/console/$tab" params={{ tab: 'platform' }}>
      <span className="lbl">
        Управление Qubite
        <small>Owner Console: тумблеры, люди, модули, AI, журнал</small>
      </span>
      <span className="later">→</span>
    </Link>
  );
}

const PAGES = ['list', 'account', 'ai'] as const;

/** Настройки; по адресу `/settings/ai` — «AI и бюджет» (AI-003). */
export function SettingsScreen() {
  const path = useRouterState({ select: (s) => s.location.pathname });
  const navigate = useNavigate();
  const page = path === '/account' ? 'account' : path.startsWith('/settings/ai') ? 'ai' : 'list';
  return (
    <SwipeTabs>
      <Segmented
        swipeTabs
        label="Раздел настроек"
        value={page === 'account' ? 'account' : 'list'}
        onChange={(tab) => void navigate({ to: tab === 'account' ? '/account' : '/settings' })}
        options={[
          { value: 'list', label: 'Настройки' },
          { value: 'account', label: 'Аккаунт' },
        ]}
      />
      <Swap view={page} order={PAGES} className="settings-content">
        {page === 'account' ? (
          <AccountContent />
        ) : page === 'ai' ? (
          <AiSettings />
        ) : (
          <SettingsHome />
        )}
      </Swap>
    </SwipeTabs>
  );
}

/** Строка «AI и бюджет»: что подключено — коротко. */
function AiRow() {
  const me = useMe();
  const ai = useMyAi();
  const d = ai.data;
  const line = !me.data
    ? 'войдите, чтобы подключить AI'
    : !d
      ? 'расход, лимиты, «Подключить AI»'
      : d.source === 'chatgpt'
        ? `своя подписка ChatGPT · за 30 дн. ${usd(d.usage.total.usd)}`
        : d.source === 'own_key'
          ? `свой ключ OpenRouter · за 30 дн. ${usd(d.usage.total.usd)}`
          : d.is_owner
            ? `${d.owner_unlimited ? 'без личного лимита' : 'по лимитам'} · за 30 дн. ${usd(d.usage.total.usd)}`
            : d.owner_allows
              ? `owner разрешил · за 30 дн. ${usd(d.usage.total.usd)}`
              : 'AI не подключён — подключить';
  return (
    <Link className="set" data-obj="set-ai" to={me.data ? '/settings/ai' : '/auth'}>
      <span className="lbl">
        AI и бюджет<small>{line}</small>
      </span>
      <span className="later">→</span>
    </Link>
  );
}

/** Публичные сведения о выкладке доступны и без входа. */
function ServerGroup({ onOpenChangelog }: { onOpenChangelog: () => void }) {
  const health = useQuery({
    queryKey: ['health'],
    queryFn: () => must(api.GET('/api/health')),
    retry: false,
  });
  const data = health.isSuccess ? health.data : undefined;
  const deploy = data?.deploy;
  const times = [updatedLine(deploy?.deployed_at), builtLine(deploy?.built_at)]
    .filter(Boolean)
    .join(' · ');
  const rollback = rollbackLine(deploy?.rollback);
  return (
    <>
      <SecHead text="СЕРВЕР" label="Сервер" />
      <div className="group panel">
        <div className="set" data-obj="set-version">
          <span className="lbl">
            <button type="button" className="set-ver-btn" onClick={onOpenChangelog}>
              <span className="set-ver-name">
                {health.isPending
                  ? 'Проверяем версию…'
                  : data
                    ? `Версия ${versionLine(data.version, deploy?.commit)}`
                    : 'Версия недоступна'}
              </span>
              {times && <small>{times}</small>}
            </button>
          </span>
        </div>
      </div>
      <Presence show={!!rollback} className="set-rollback" swap={rollback}>
        <Note tone="bad">{rollback}</Note>
      </Presence>
    </>
  );
}

/** Список изменений в Qubite. */
function TourGroup({ onOpenChangelog }: { onOpenChangelog: () => void }) {
  return (
    <>
      <SecHead text="КАК ЭТО РАБОТАЕТ" label="Как это работает" />
      <div className="group panel">
        <div className="set" data-obj="set-whats-new">
          <span className="lbl">
            Что нового в Qubite
            <small>что добавилось в этой и прошлых версиях, с кнопкой «Попробовать»</small>
          </span>
          <Button size="sm" onClick={onOpenChangelog}>
            Открыть
          </Button>
        </div>
      </div>
    </>
  );
}

/** Пункты для проверки интерфейса и разработки — свёрнуты, чтобы не мешать обычным настройкам. */
function DevGroup() {
  const shell = useShell();
  const me = useMe().data;
  return (
    <details className="group panel set-dev">
      <summary className="set" style={{ cursor: 'pointer', listStyle: 'none' }}>
        <span className="lbl">
          Для разработки
          <small>обучение, повторный показ разделов и первый вход</small>
        </span>
      </summary>
      <div className="set" data-obj="set-tour">
        <span className="lbl">
          {shell.wide ? 'Где что лежит' : 'Жесты'}
          <small>
            {shell.wide
              ? 'Элик пройдёт с тобой по разделам'
              : 'Элик покажет, как всё открывать одним движением'}
          </small>
        </span>
        <Button size="sm" onClick={shell.tour}>
          Показать
        </Button>
      </div>
      {me?.is_owner && (
        <div className="set" data-obj="set-first-visit">
          <span className="lbl">
            Первый вход
            <small>откроется Главная, будто ты только что зарегистрировался</small>
          </span>
          <Button
            size="sm"
            onClick={() => {
              forgetTour(me.id);
              shell.go('home');
            }}
          >
            Пройти
          </Button>
        </div>
      )}
    </details>
  );
}

/** Форма и размер точки, живость: закрепить, чтобы не сдвигались при прокрутке, и вернуть как задумано (D-1231). */
function LookLock() {
  const { look, set, reset } = useLook();
  const { round, size, tempo } = DEFAULT_LOOK;
  return (
    <>
      <div className="set" data-obj="set-lock">
        <span className="lbl">
          Закрепить ползунки<small>форма, размер и живость не сдвинутся при прокрутке</small>
        </span>
        <Switch
          label="Закрепить ползунки"
          checked={look.locked}
          onChange={(v) => set('locked', v)}
        />
      </div>
      <div className="set" data-obj="set-default">
        <span className="lbl">
          Как задумано
          <small>
            форма {round}%, размер {size}%, живость {tempo}%
          </small>
        </span>
        <Button
          size="sm"
          onClick={reset}
          disabled={look.round === round && look.size === size && look.tempo === tempo}
        >
          По умолчанию
        </Button>
      </div>
    </>
  );
}

function SettingsJump() {
  const sections = [
    { label: 'Вид', match: ['Вид'] },
    { label: 'Движение', match: ['Движение'] },
    { label: 'Помощники', match: ['Помощники'] },
    { label: 'Новое', match: ['Как это работает'] },
    { label: 'Голос', match: ['Голосовой ввод'] },
    { label: 'Устройство', match: ['Телефон', 'Планшет'] },
    { label: 'Аккаунт', match: ['Аккаунт'] },
    { label: 'Сервер', match: ['Сервер'] },
  ];
  const jump = (match: string[]) => {
    const headings = Array.from(document.querySelectorAll('.sec-h h2'));
    const target = headings.find((h) => match.includes(h.textContent?.trim() ?? ''));
    target?.closest('.sec-h')?.scrollIntoView({ behavior: 'smooth', block: 'start' });
  };
  return (
    <nav className="q-chips" aria-label="Переход по настройкам" style={{ marginBottom: 12 }}>
      {sections.map((s) => (
        <Button key={s.label} size="sm" variant="quiet" onClick={() => jump(s.match)}>
          {s.label}
        </Button>
      ))}
    </nav>
  );
}

function SettingsHome() {
  const { look, set } = useLook();
  const { state, dispatch } = useStore();
  const shell = useShell();
  const [changelogOpen, setChangelogOpen] = useState(false);
  const openChangelog = () => setChangelogOpen(true);
  return (
    <>
      <SettingsJump />
      <SecHead text="ВИД" label="Вид" />
      <div className="group panel">
        <div className="set" data-obj="set-theme">
          <span className="lbl">Тема</span>
          <Segmented<ThemeChoice>
            label="Тема"
            value={look.theme}
            onChange={(v, origin) => set('theme', v, origin)}
            options={[
              { value: 'dark', label: 'Тёмная' },
              { value: 'light', label: 'Светлая' },
              { value: 'auto', label: 'Авто' },
            ]}
          />
        </div>
        <div className="set col" data-obj="set-shape">
          <Range
            label="Форма точки"
            value={look.round}
            min={0}
            max={100}
            locked={look.locked}
            onChange={(v) => set('round', v)}
          >
            <span className="preview" aria-hidden="true">
              <i />
              <i />
              <i />
              <i />
              <small>квадрат ← → круг</small>
            </span>
          </Range>
        </div>
        <div className="set col" data-obj="set-size">
          <Range
            label="Размер точки"
            value={look.size}
            min={60}
            max={125}
            locked={look.locked}
            onChange={(v) => set('size', v)}
          />
        </div>
        <LookLock />
      </div>

      <SecHead text="ДВИЖЕНИЕ" label="Движение" />
      <div className="group panel">
        <div className="set col" data-obj="set-tempo">
          <Range
            label="Живость"
            value={look.tempo}
            min={50}
            max={150}
            locked={look.locked}
            onChange={(v) => set('tempo', v)}
          >
            <small className="hint">спокойнее ← → живее</small>
          </Range>
        </div>
        <div className="set" data-obj="set-lite">
          <span className="lbl">
            Облегчённый режим<small>меньше эффектов — для слабых телефонов</small>
          </span>
          <Switch label="Облегчённый режим" checked={look.lite} onChange={(v) => set('lite', v)} />
        </div>
        <div className="set col" data-obj="set-motion">
          <span className="lbl">
            Меньше движения<small>всё встаёт на место сразу</small>
          </span>
          <span className="ctl">
            <Segmented<MotionChoice>
              label="Меньше движения"
              value={look.motion}
              onChange={(v) => set('motion', v)}
              options={[
                { value: 'auto', label: 'Как в системе' },
                { value: 'less', label: 'Да' },
                { value: 'full', label: 'Нет' },
              ]}
            />
          </span>
        </div>
      </div>

      <SecHead text="ПОМОЩНИКИ" label="Помощники" />
      <div className="group panel">
        {HELPERS.map((h) => (
          <div className="set" data-obj={`set-helper-${h.kind}`} key={h.kind}>
            <span
              className="q-dot mav"
              style={{ background: `var(--q-${COMPANION_COLOR[h.kind]})` }}
            />
            <span className="lbl">
              {h.name}
              <small>{h.role}</small>
            </span>
            <Switch
              label={h.name}
              checked={state.helpers[h.kind]}
              onChange={(on) => {
                dispatch({ type: 'helper', kind: h.kind, on });
                if (on) setTimeout(() => shell.cheer(h.kind), 300);
              }}
            />
          </div>
        ))}
      </div>

      <TourGroup onOpenChangelog={openChangelog} />
      <VoiceSettings />
      <DeviceGroup onOpenChangelog={openChangelog} />

      <SecHead text="АККАУНТ" label="Аккаунт" />
      <div className="group panel">
        <AccountRow />
        <ConsoleRow />
        <AiRow />
        <div className="set" data-obj="set-backup" aria-disabled="true">
          <span className="lbl">
            Экспорт и бэкапы
            <small>
              скоро: выгрузка своих данных и бэкап сервера — задача OPS-002. Пока всё хранится на
              сервере, в базе PostgreSQL
            </small>
          </span>
          <span className="later">скоро</span>
        </div>
      </div>
      <ServerGroup onOpenChangelog={openChangelog} />
      <DevGroup />
      <WhatsNewSheet open={changelogOpen} onClose={() => setChangelogOpen(false)} />
      <p className="foot">
        Тестовые данные · сбрасываются при перезагрузке · <Link to="/">лендинг →</Link> ·{' '}
        <Link to="/design">дизайн-система →</Link>
      </p>
    </>
  );
}
