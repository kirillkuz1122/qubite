import { useLexicalComposerContext } from '@lexical/react/LexicalComposerContext';
import { Button, EmptyState, Sheet } from '@qubite/ui';
import { useRouter } from '@tanstack/react-router';
import { useEffect } from 'react';
import { $getNearestNodeFromDOMNode } from 'lexical';
import { androidApp, DRAWING_CLOSED } from '../android';
import { coverPicture, pagePicture, useInkList } from '../ink';
import { $isInkNode } from './InkNode';
import '../ink.css';

/** Рисунки в документе: открыть по нажатию и показать свежую картинку, когда человек вернулся. */
export function Drawings() {
  const [editor] = useLexicalComposerContext();
  const router = useRouter({ warn: false });
  useEffect(() => {
    const click = (event: MouseEvent) => {
      if (!(event.target instanceof Element)) return;
      const remove = event.target.closest('.docs-ink-remove');
      if (remove) {
        // Из документа уходит только блок: сам рисунок остаётся в «Рисовании».
        editor.update(() => {
          const node = $getNearestNodeFromDOMNode(remove);
          if ($isInkNode(node)) node.remove();
        });
        return;
      }
      const link = event.target.closest<HTMLElement>('[data-ink]');
      const id = link?.dataset.ink;
      if (!id || event.ctrlKey || event.metaKey) return;
      event.preventDefault();
      const app = androidApp();
      if (app) app.openInk(id);
      else if (router) router.history.push(`/ink/${encodeURIComponent(id)}`);
      else window.location.assign(`/ink/${encodeURIComponent(id)}`);
    };
    const refresh = () => {
      if (document.visibilityState !== 'visible') return;
      editor
        .getRootElement()
        ?.querySelectorAll<HTMLImageElement>('[data-ink] img')
        .forEach((picture) => {
          const id = picture.closest<HTMLElement>('[data-ink]')?.dataset.ink;
          if (id) picture.src = coverPicture(id, Date.now());
        });
    };
    // Планшет отправляет рисунок через пару секунд после возвращения в документ.
    let later: ReturnType<typeof setTimeout> | undefined;
    const closed = () => {
      refresh();
      clearTimeout(later);
      later = setTimeout(refresh, 5_000);
    };
    const stopRoot = editor.registerRootListener((root, previous) => {
      previous?.removeEventListener('click', click);
      root?.addEventListener('click', click);
    });
    document.addEventListener('visibilitychange', closed);
    window.addEventListener(DRAWING_CLOSED, closed);
    return () => {
      stopRoot();
      clearTimeout(later);
      document.removeEventListener('visibilitychange', closed);
      window.removeEventListener(DRAWING_CLOSED, closed);
    };
  }, [editor, router]);
  return null;
}

/** Какой рисунок вставить: новый (в приложении) или один из готовых. */
export function InkPicker({
  open,
  onPick,
  onClose,
}: {
  open: boolean;
  onPick: (id: string) => void;
  onClose: () => void;
}) {
  const list = useInkList('');
  const items = list.data?.items ?? [];
  const app = androidApp();
  const create = () => {
    const id = crypto.randomUUID();
    onPick(id);
    app?.newInk(id, 'Рисунок', true);
  };
  return (
    <Sheet open={open} onClose={onClose} title="Рисунок в документ">
      {app && (
        <Button variant="fill" onClick={create}>
          Новый рисунок
        </Button>
      )}
      {list.isSuccess && items.length === 0 && !app && (
        <EmptyState
          kind="neit"
          title="Рисунков пока нет."
          hint="Нарисуйте что-нибудь в приложении Qubite на планшете, и рисунок появится здесь."
        />
      )}
      <ul className="ink-grid ink-picker">
        {items.map((item) => (
          <li key={item.id}>
            <Button className="ink-card" variant="quiet" onClick={() => onPick(item.id)}>
              <span className="ink-cover">
                {item.cover && (
                  <img
                    src={pagePicture(item.id, item.cover.page_id, item.cover.revision)}
                    alt=""
                    loading="lazy"
                  />
                )}
              </span>
              <span className="ink-card-title">{item.title}</span>
            </Button>
          </li>
        ))}
      </ul>
    </Sheet>
  );
}
