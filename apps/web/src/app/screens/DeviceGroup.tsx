import { Button, Switch } from '@qubite/ui';
import { useState, useSyncExternalStore } from 'react';
import {
  androidApp,
  DEVICE_CHANGED,
  type AppUpdate,
  type DeviceState,
  type PhoneCopyState,
  type QubiteAndroid,
} from '../android';
import { SecHead } from '../parts';
import { WhatsNewSheet } from './WhatsNewSheet';

/** Разделы, которые можно вынести отдельным значком: те же, что в меню. */
const SECTIONS = [
  { path: '/today', name: 'Сегодня' },
  { path: '/planner', name: 'Planner' },
  { path: '/calendar', name: 'Календарь' },
  { path: '/inbox', name: 'Входящие' },
  { path: '/docs', name: 'Docs' },
  { path: '/ink', name: 'Рисование' },
  { path: '/agent', name: 'Агент' },
  { path: '/english', name: 'Английский' },
];

const NOTICES: Record<DeviceState['notices'], string> = {
  on: 'напоминания о делах и сообщения агента, вовремя и без сети',
  off: 'напоминания о делах и сообщения агента',
  denied: 'Android запретил: разрешите уведомления в настройках приложения Qubite',
};

const subscribe = (changed: () => void) => {
  window.addEventListener(DEVICE_CHANGED, changed);
  return () => window.removeEventListener(DEVICE_CHANGED, changed);
};
const snapshot = () => androidApp()?.device?.() ?? '';

const whatNow = ({ version, latest, step, part, ready, problem }: AppUpdate): string => {
  if (problem) return problem;
  switch (step) {
    case 'asking':
      return 'ищу новую версию…';
    case 'fresh':
      return `версия ${version}, новее нет`;
    case 'found':
      return ready ? `${latest} скачана: осталось поставить` : `стоит ${version}, вышла ${latest}`;
    case 'loading':
      return `скачиваю ${latest}: ${Math.round(part * 100)}%`;
    case 'installing':
      return `ставлю ${latest}: Qubite закроется на несколько секунд`;
    default:
      return `версия ${version}`;
  }
};

/** Файл выпуска. Уведомления других приложений читает только сборка `full`: без неё они пропали бы. */
const apkOf = (version: string, full: boolean) =>
  `https://github.com/kirillkuz1122/qubite/releases/download/android-v${version}/qubite-${version}-arm64-v8a${full ? '-full' : ''}.apk`;

/** Новая версия одной кнопкой: приложение само скачает и поставит её, на GitHub ходить не нужно. */
function AppVersion({
  app,
  now,
  full,
  onChangelog,
}: {
  app: QubiteAndroid;
  now: AppUpdate;
  /** Стоит сборка, которая читает чужие уведомления, и человек этим пользуется. */
  full: boolean;
  onChangelog: () => void;
}) {
  const busy = now.step === 'asking' || now.step === 'loading' || now.step === 'installing';
  return (
    <div className="set" data-obj="set-app">
      <span className="lbl" aria-live="polite">
        <button type="button" className="set-ver-btn" onClick={onChangelog}>
          <span className="set-ver-name">Приложение Qubite</span>
          <small>
            <span>{whatNow(now)}</span>
            <span className="set-ver-link"> · что нового →</span>
          </small>
        </button>
        {/* До 0.2.50 кнопка на Xiaomi не срабатывает: там выручает обычное скачивание в браузере. */}
        {now.latest && now.ready === undefined && (
          <a className="set-file" href={apkOf(now.latest, full)} target="_blank" rel="noreferrer">
            Не ставится? Скачать файлом
          </a>
        )}
      </span>
      {now.latest && !busy ? (
        <Button size="sm" variant="fill" onClick={() => app.installUpdate?.()}>
          {now.ready ? 'Поставить' : 'Обновить'}
        </Button>
      ) : (
        <Button size="sm" disabled={busy} onClick={() => app.checkUpdate?.()}>
          Проверить
        </Button>
      )}
    </div>
  );
}

const copySummary = (copy?: PhoneCopyState): string => {
  if (!copy) return 'фото, видео и папки с телефона в ваш Диск';
  if (copy.going) return `копируется: ${Math.round(copy.part * 100)}%`;
  if (copy.stop) return copy.stop;
  if (copy.last > 0) {
    return `последняя копия: ${new Date(copy.last).toLocaleDateString('ru-RU')}`;
  }
  return 'фото, видео и папки с телефона в ваш Диск';
};

/** «Планшет» или «Телефон»: что умеет само приложение. В браузере и в старом приложении блока нет. */
export function DeviceGroup({
  onOpenChangelog,
}: {
  onOpenChangelog?: (appUpdate?: AppUpdate) => void;
} = {}) {
  const json = useSyncExternalStore(subscribe, snapshot);
  const [localChangelog, setLocalChangelog] = useState(false);
  const app = androidApp();
  if (!app || !json) return null;
  const device = JSON.parse(json) as DeviceState;
  const { apps, allowed } = device.phone;
  const phone = Math.min(screen.width, screen.height) < 600;
  const openChangelog = () => {
    if (onOpenChangelog) onOpenChangelog(device.app);
    else setLocalChangelog(true);
  };
  return (
    <>
      <SecHead text={phone ? 'ТЕЛЕФОН' : 'ПЛАНШЕТ'} label={phone ? 'Телефон' : 'Планшет'} />
      <div className="group panel">
        {device.app && (
          <AppVersion
            app={app}
            now={device.app}
            full={apps > 0 && allowed}
            onChangelog={openChangelog}
          />
        )}
        <div className="set" data-obj="set-notices">
          <span className="lbl">
            Уведомления Qubite<small>{NOTICES[device.notices]}</small>
          </span>
          <Switch
            label="Уведомления Qubite"
            checked={device.notices === 'on'}
            onChange={(on) => app.setNotices?.(on)}
          />
        </div>
        <div className="set" data-obj="set-phone-inbox">
          <span className="lbl">
            Чужие уведомления во «Входящие»
            <small>
              {apps === 0
                ? 'выберите приложения: их уведомления станут мыслями во «Входящих»'
                : allowed
                  ? `приложений: ${apps}`
                  : `выбрано приложений: ${apps}, но Android ещё не дал доступ`}
            </small>
          </span>
          <Button size="sm" onClick={() => app.openPhoneInbox?.()}>
            Выбрать
          </Button>
        </div>
        {app.openCopy && (
          <div className="set" data-obj="set-phone-copy">
            <span className="lbl">
              Копия телефона на Диске<small>{copySummary(device.copy)}</small>
            </span>
            <Button size="sm" onClick={() => app.openCopy?.()}>
              Открыть
            </Button>
          </div>
        )}
        {device.pins && (
          <div className="set" data-obj="set-widget">
            <span className="lbl">
              Виджет быстрой записи<small>черновик или мысль одним касанием</small>
            </span>
            <Button size="sm" onClick={() => app.pinWidget?.()}>
              Поставить
            </Button>
          </div>
        )}
        {device.pins && (
          <div className="set col" data-obj="set-pins">
            <span className="lbl">
              Значки разделов<small>раздел отдельным значком на рабочем столе</small>
            </span>
            <span className="device-pins">
              {SECTIONS.map((one) => (
                <Button
                  key={one.path}
                  size="sm"
                  variant="quiet"
                  onClick={() => app.pinSection?.(one.path)}
                >
                  {one.name}
                </Button>
              ))}
            </span>
          </div>
        )}
        {app.openLab && (
          <div className="set" data-obj="set-lab">
            <span className="lbl">
              Для разработки
              <small>показать программе свои щипки, чтобы она понимала их лучше</small>
            </span>
            <Button size="sm" onClick={() => app.openLab?.()}>
              Открыть
            </Button>
          </div>
        )}
      </div>
      {!onOpenChangelog && (
        <WhatsNewSheet
          open={localChangelog}
          onClose={() => setLocalChangelog(false)}
          installedVersion={device.app?.version}
          appUpdate={device.app}
        />
      )}
    </>
  );
}
