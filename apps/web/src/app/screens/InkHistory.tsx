import { Button, IconButton, Note, Sheet, useToast } from '@qubite/ui';
import { useState, type CSSProperties } from 'react';
import { changedAt } from '../ink';
import { useInkVersions, useRestoreVersion, versionPicture } from '../ink-share';

/**
 * Ширина картинки листа. Он нарисован шириной 1600 точек; уменьшенный ровно в 2, 4 или 8 раз, он
 * остаётся чётким, а при любом другом размере тонкие строчки рябят: одна есть, соседней нет.
 */
const thumb = () => {
  const dots = window.devicePixelRatio || 1;
  return ([200, 400, 800].find((width) => width / dots >= 118) ?? 800) / dots;
};

/** Лист, на который сейчас смотрят: его история и нужна. */
const inView = (pages: { id: string }[]) => {
  const middle = window.innerHeight / 2;
  const off = (id: string) => {
    const box = document.getElementById(`ink-${id}`)?.getBoundingClientRect();
    return box ? Math.max(box.top - middle, middle - box.bottom, 0) : Infinity;
  };
  return pages.reduce<string | null>(
    (best, { id }) => (best && off(best) <= off(id) ? best : id),
    null,
  );
};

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
  const [was, setWas] = useState(false);
  if (open !== was) {
    setWas(open);
    if (open) setChosen(inView(pages));
  }
  const at = Math.max(
    0,
    pages.findIndex((one) => one.id === chosen),
  );
  const page = pages[at]?.id ?? null;
  const versions = useInkVersions(id, open ? page : null);
  const restore = useRestoreVersion(id);
  const toast = useToast();
  const items = versions.data?.items ?? [];
  return (
    <Sheet open={open} onClose={onClose} title="История листа">
      <div className="ink-form">
        {pages.length > 1 && (
          <div className="ink-history-pages">
            <IconButton
              icon="back"
              label="Прошлый лист"
              disabled={at === 0}
              onClick={() => setChosen(pages[at - 1]!.id)}
            />
            <span aria-live="polite">{`Лист ${at + 1} из ${pages.length}`}</span>
            <IconButton
              icon="forward"
              label="Следующий лист"
              disabled={at === pages.length - 1}
              onClick={() => setChosen(pages[at + 1]!.id)}
            />
          </div>
        )}
        {versions.isSuccess && items.length === 0 && (
          <Note>
            Прошлых видов пока нет: они откладываются, пока лист правят, раз в десять минут.
          </Note>
        )}
        <ul
          className="ink-versions"
          aria-label="Прошлые виды"
          style={{ '--ink-thumb': `${thumb()}px` } as CSSProperties}
        >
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
