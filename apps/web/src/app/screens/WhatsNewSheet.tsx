import { Button, DotIcon, Presence, Sheet } from '@qubite/ui';
import { useContext, useState, useSyncExternalStore } from 'react';
import { androidApp, DEVICE_CHANGED, type AppUpdate, type DeviceState } from '../android';
import { ShellCtx } from '../context';
import {
  RELEASES,
  actionLabel,
  releaseStatuses,
  runTryAction,
  type ReleaseBadge,
  type TryAction,
} from '../whats-new';

const subscribeDevice = (changed: () => void) => {
  window.addEventListener(DEVICE_CHANGED, changed);
  return () => window.removeEventListener(DEVICE_CHANGED, changed);
};
const snapshotDevice = () => androidApp()?.device?.() ?? '';

function liveAppUpdate(): AppUpdate | undefined {
  const raw = snapshotDevice();
  if (!raw) return undefined;
  try {
    return (JSON.parse(raw) as DeviceState).app;
  } catch {
    return undefined;
  }
}

function updateStatusText(now: AppUpdate): string {
  if (now.problem) return now.problem;
  switch (now.step) {
    case 'asking':
      return 'ищу новую версию…';
    case 'loading':
      return `скачиваю ${now.latest ?? ''}: ${Math.round(now.part * 100)}%`;
    case 'installing':
      return `ставлю ${now.latest ?? ''}: Qubite закроется на несколько секунд`;
    case 'found':
      return now.latest ? `вышла ${now.latest}` : '';
    case 'fresh':
      return 'новее нет';
    default:
      return '';
  }
}

const BADGE_TEXT: Record<ReleaseBadge, { app: string; web: string; tone: string }> = {
  current: { app: 'Установлена', web: 'Актуальная', tone: 'good' },
  upcoming: { app: 'В новом обновлении', web: 'Скоро', tone: 'accent' },
  past: { app: 'Ранее', web: 'Ранее', tone: 'muted' },
};

/**
 * Окно «Что нового в Qubite»: понятный список изменений по текущей и прошлым версиям.
 * На любое новшество можно нажать — и сразу открыть раздел или запустить пробу на листе.
 */
export function WhatsNewSheet({ open, onClose }: { open: boolean; onClose: () => void }) {
  const shell = useContext(ShellCtx);
  const app = androidApp();
  const inAndroid = Boolean(app);
  // Живая подписка на состояние обновления Android: прогресс, кнопка и ошибки обновляются прямо в открытом окне.
  useSyncExternalStore(subscribeDevice, snapshotDevice);
  const appUpdate = liveAppUpdate();
  const version = appUpdate?.version ?? app?.version?.();
  const statuses = releaseStatuses(RELEASES, version);
  const [overrides, setOverrides] = useState<Record<string, boolean>>({});

  const isExpanded = (id: string) => {
    if (id in overrides) return overrides[id]!;
    const badge = statuses[id];
    if (badge === 'current' || badge === 'upcoming') return true;
    return (
      !Object.values(statuses).some((b) => b === 'current' || b === 'upcoming') &&
      id === RELEASES[0]?.id
    );
  };

  const closeSheet = () => {
    setOverrides({});
    onClose();
  };

  const toggle = (id: string) =>
    setOverrides((prev) => ({
      ...prev,
      [id]: !(id in prev ? prev[id]! : isExpanded(id)),
    }));

  const tryFeature = (action: TryAction) => {
    closeSheet();
    runTryAction(action, { shell, app });
  };

  const busy =
    appUpdate?.step === 'asking' ||
    appUpdate?.step === 'loading' ||
    appUpdate?.step === 'installing';
  const canInstall = Boolean(appUpdate?.latest) && !busy;
  const extraStatus = appUpdate ? updateStatusText(appUpdate) : '';

  return (
    <Sheet open={open} onClose={closeSheet} title="Что нового в Qubite" className="wn-sheet">
      <div className="wn-wrap" data-obj="whats-new">
        {version && (
          <div className="wn-head" aria-live="polite">
            <span className="wn-head-text">
              <span className="wn-dot wn-dot-good" aria-hidden="true" />
              <span>
                Установлена версия <strong>{version}</strong>
                {extraStatus ? ` · ${extraStatus}` : ''}
              </span>
            </span>
            {canInstall && app?.installUpdate && (
              <Button size="sm" variant="fill" onClick={() => app.installUpdate?.()}>
                {appUpdate?.ready ? 'Поставить' : 'Обновить'}
              </Button>
            )}
          </div>
        )}

        <div className="wn-list">
          {RELEASES.map((note) => {
            const badge = statuses[note.id] ?? 'past';
            const badgeInfo = BADGE_TEXT[badge];
            const isOpen = isExpanded(note.id);
            return (
              <section
                key={note.id}
                className={`wn-release${badge === 'current' ? ' is-current' : ''}`}
                data-release={note.release}
              >
                <button
                  type="button"
                  className="wn-rel-head"
                  aria-expanded={isOpen}
                  onClick={() => toggle(note.id)}
                >
                  <span className="wn-rel-main">
                    <span className="wn-rel-top">
                      <span className="wn-rel-ver">Версия {note.release}</span>
                      <span className={`wn-badge wn-badge-${badgeInfo.tone}`}>
                        <span className={`wn-dot wn-dot-${badgeInfo.tone}`} aria-hidden="true" />
                        {version ? badgeInfo.app : badgeInfo.web}
                      </span>
                    </span>
                    <span className="wn-rel-title">{note.title}</span>
                    <span className="wn-rel-meta">
                      {note.date} · сборка {note.apk} · {note.items.length}{' '}
                      {note.items.length === 1
                        ? 'изменение'
                        : note.items.length < 5
                          ? 'изменения'
                          : 'изменений'}
                    </span>
                  </span>
                  <span className="wn-chevron" aria-hidden="true">
                    <DotIcon name={isOpen ? 'up' : 'down'} size={14} />
                  </span>
                </button>

                <Presence show={isOpen}>
                  <div className="wn-items">
                    {note.items.map((item) => (
                      <div className="wn-item" key={item.id} data-feature={item.id}>
                        <div className="wn-item-body">
                          <div className="wn-item-top">
                            <span className="wn-item-title">{item.title}</span>
                            <span className="wn-item-place">{item.place}</span>
                          </div>
                          <p className="wn-item-summary">{item.summary}</p>
                        </div>
                        {item.tryIt && (
                          <div className="wn-item-act">
                            <Button
                              size="sm"
                              variant="outline"
                              onClick={() => tryFeature(item.tryIt!)}
                            >
                              {actionLabel(item.tryIt, inAndroid)}
                            </Button>
                          </div>
                        )}
                      </div>
                    ))}
                  </div>
                </Presence>
              </section>
            );
          })}
        </div>
      </div>
    </Sheet>
  );
}
