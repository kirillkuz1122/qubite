import { Button, Switch } from '@qubite/ui';
import { useSyncExternalStore } from 'react';
import { androidApp, DEVICE_CHANGED, type DeviceState } from '../android';
import { SecHead } from '../parts';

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

/** «Планшет»: что умеет само приложение. В браузере и в старом приложении блока нет. */
export function DeviceGroup() {
  const json = useSyncExternalStore(subscribe, snapshot);
  const app = androidApp();
  if (!app || !json) return null;
  const device = JSON.parse(json) as DeviceState;
  const { apps, allowed } = device.phone;
  return (
    <>
      <SecHead text="ПЛАНШЕТ" label="Планшет" />
      <div className="group panel">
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
            Уведомления планшета во «Входящие»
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
      </div>
    </>
  );
}
