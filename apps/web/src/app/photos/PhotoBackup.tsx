/** Карточка резервной копии телефона в «Фото»: состояние, переход в настройки и отключение. */
import { Button, DotIcon } from '@qubite/ui';
import { useSyncExternalStore, type ReactNode } from 'react';
import { androidApp, DEVICE_CHANGED, type DeviceState, type QubiteAndroid } from '../android';
import { backupSummary, type PhotoCopyState } from './backup';
import './PhotoBackup.css';

type BackupApp = QubiteAndroid & { disableCopyAuto?(): void };

const bridge = (): BackupApp | undefined => androidApp() as BackupApp | undefined;

const subscribe = (changed: () => void) => {
  window.addEventListener(DEVICE_CHANGED, changed);
  return () => window.removeEventListener(DEVICE_CHANGED, changed);
};

const snapshot = () => bridge()?.device?.() ?? '';

/** Видна только в приложении Qubite для Android: в браузере копировать с телефона нечем. */
export function PhotoBackup(): ReactNode {
  const json = useSyncExternalStore(subscribe, snapshot);
  const app = bridge();
  if (!app?.openCopy || !json) return null;
  let device: DeviceState;
  try {
    device = JSON.parse(json) as DeviceState;
  } catch {
    return null;
  }
  const copy: PhotoCopyState | undefined = device.copy;
  if (!copy || typeof copy.auto !== 'boolean') return null;
  const view = backupSummary(copy);
  const canDisable = view.canDisable && typeof app.disableCopyAuto === 'function';
  return (
    <section
      className="photos-backup"
      data-obj="photos-backup"
      data-kind={view.kind}
      aria-label="Резервная копия с телефона"
    >
      <div className="photos-backup-main">
        <span className="photos-backup-icon" aria-hidden="true">
          <DotIcon name="upload" size={18} />
        </span>
        <div className="photos-backup-text" aria-live="polite">
          <p className="photos-backup-title">{view.title}</p>
          <p className="photos-backup-detail">{view.detail}</p>
        </div>
      </div>
      <div className="photos-backup-actions">
        {canDisable && (
          <Button size="sm" variant="quiet" onClick={() => app.disableCopyAuto?.()}>
            Выключить
          </Button>
        )}
        <Button size="sm" onClick={() => app.openCopy?.()}>
          {view.action}
        </Button>
      </div>
    </section>
  );
}
