import { Button, Note, Segmented, Sheet, useToast } from '@qubite/ui';
import { useState } from 'react';
import { changedAt } from '../ink';
import { useInkVersions, useRestoreVersion, versionPicture } from '../ink-share';

/** История листа: прошлые виды, до 60 на лист. Вернуть можно любой, нынешний тоже останется. */
export function InkHistory({
  id,
  pages,
  open,
  onClose,
}: {
  id: string;
  pages: { id: string }[];
  open: boolean;
  onClose: () => void;
}) {
  const [chosen, setChosen] = useState<string | null>(null);
  const page = pages.some((one) => one.id === chosen) ? chosen : (pages[0]?.id ?? null);
  const versions = useInkVersions(id, open ? page : null);
  const restore = useRestoreVersion(id);
  const toast = useToast();
  const items = versions.data?.items ?? [];
  return (
    <Sheet open={open} onClose={onClose} title="История листа">
      <div className="ink-form">
        {pages.length > 1 && (
          <div className="ink-history-pages">
            <Segmented
              label="Лист"
              value={page ?? ''}
              options={pages.map((one, i) => ({ value: one.id, label: `${i + 1}` }))}
              onChange={setChosen}
            />
          </div>
        )}
        {versions.isSuccess && items.length === 0 && (
          <Note>
            Прошлых видов пока нет: они откладываются, пока лист правят, раз в десять минут.
          </Note>
        )}
        <ul className="ink-versions" aria-label="Прошлые виды">
          {items.map((one) => (
            <li key={one.revision}>
              {one.has_preview && (
                <a href={versionPicture(id, page!, one.revision)} target="_blank" rel="noreferrer">
                  <img
                    src={versionPicture(id, page!, one.revision)}
                    alt={`Лист, каким был ${changedAt(one.saved_at)}`}
                    loading="lazy"
                  />
                </a>
              )}
              <span>{changedAt(one.saved_at)}</span>
              <Button
                size="sm"
                variant="quiet"
                disabled={restore.isPending}
                onClick={() =>
                  restore.mutate(
                    { page: page!, revision: one.revision },
                    {
                      onSuccess: () => {
                        toast.show('Лист вернулся к прошлому виду');
                        onClose();
                      },
                      onError: () => toast.show('Не получилось вернуть', { tone: 'bad' }),
                    },
                  )
                }
              >
                Вернуть
              </Button>
            </li>
          ))}
        </ul>
      </div>
    </Sheet>
  );
}
