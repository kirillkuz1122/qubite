import { Button, DotIcon, Presence, Sheet } from '@qubite/ui';
import { useContext, useState } from 'react';
import { androidApp, type AppUpdate } from '../android';
import { ShellCtx } from '../context';
import {
  RELEASES,
  actionLabel,
  releaseStatuses,
  runTryAction,
  type ReleaseBadge,
  type TryAction,
} from '../whats-new';

const BADGE_TEXT: Record<ReleaseBadge, { app: string; web: string; tone: string }> = {
  current: { app: 'Установлена', web: 'Актуальная', tone: 'good' },
  upcoming: { app: 'В новом обновлении', web: 'Скоро', tone: 'accent' },
  past: { app: 'Ранее', web: 'Ранее', tone: 'muted' },
};

/**
 * Окно «Что нового в Qubite»: понятный список изменений по текущей и прошлым версиям.
 * На любое новшество можно нажать — и сразу открыть раздел или запустить пробу на листе.
 */
export function WhatsNewSheet({
  open,
  onClose,
  installedVersion,
  appUpdate,
}: {
  open: boolean;
  onClose: () => void;
  /** Версия Android-приложения (например «0.2.104»); в браузере не задана. */
  installedVersion?: string | undefined;
  /** Состояние обновления Android-приложения — если вышла новая версия, можно обновиться прямо здесь. */
  appUpdate?: AppUpdate | undefined;
}) {
  const shell = useContext(ShellCtx);
  const app = androidApp();
  const inAndroid = Boolean(app);
  const version = installedVersion ?? appUpdate?.version ?? app?.version?.();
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

  const canInstall =
    Boolean(appUpdate?.latest) &&
    appUpdate?.step !== 'asking' &&
    appUpdate?.step !== 'loading' &&
    appUpdate?.step !== 'installing';

  return (
    <Sheet open={open} onClose={closeSheet} title="Что нового в Qubite" className="wn-sheet">
      <div className="wn-wrap" data-obj="whats-new">
        {version && (
          <div className="wn-head">
            <span className="wn-head-text">
              <span className="wn-dot wn-dot-good" aria-hidden="true" />
              <span>
                Установлена версия <strong>{version}</strong>
                {appUpdate?.latest ? ` · вышла ${appUpdate.latest}` : ''}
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
