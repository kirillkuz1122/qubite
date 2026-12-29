/** «Диск» (DRIVE-001): верх экрана — поиск, вид списка, что добавить — и строка выбранного. */
import {
  Button,
  Field,
  IconButton,
  Menu,
  WIDE,
  useMedia,
  type IconName,
  type MenuItem,
} from '@qubite/ui';
import { useEffect, useState, type ReactNode } from 'react';
import type { DriveSort } from './api';

export type DriveLayout = 'grid' | 'list';

const SORTS: { value: DriveSort; label: string }[] = [
  { value: 'name', label: 'По имени' },
  { value: 'modified', label: 'По дате' },
  { value: 'size', label: 'По размеру' },
];
/** Выбранное в меню — с галочкой. */
const ticked = (label: string, on: boolean) => (on ? `${label} ✓` : label);

/** Поле поиска живёт отдельно: буква не перерисовывает список карточек. */
function DriveSearch({ q, onSearch }: { q: string; onSearch: (next: string) => void }): ReactNode {
  const [state, setState] = useState<{ q: string; text: string; sent: string | null }>({
    q,
    text: q,
    sent: null,
  });
  let text = state.text;
  if (state.q !== q) {
    // Адрес сменили снаружи (назад, чип раздела) — поле показывает новый поиск.
    // Свой же переход не сбрасывает недописанное: человек мог продолжить печатать.
    const keep = state.sent === q;
    text = keep ? state.text : q;
    setState({ q, text, sent: null });
  }
  useEffect(() => {
    const next = text.trim();
    if (next === q.trim()) return;
    const timer = setTimeout(() => {
      setState((prev) => ({ ...prev, sent: next }));
      onSearch(next);
    }, 250);
    return () => clearTimeout(timer);
  }, [text, q, onSearch]);
  return (
    <Field
      className="drive-search"
      type="search"
      label="Поиск"
      placeholder="Найти файл"
      value={text}
      onChange={(event) => {
        const value = event.target.value;
        setState((prev) => ({ ...prev, text: value }));
      }}
    />
  );
}

/** Поиск, вид и «Добавить» одной строкой. Вид и порядок трогают редко: им хватает одной кнопки. */
export function DriveTop({
  q,
  onSearch,
  layout,
  sort,
  onLayout,
  onSort,
  add,
}: {
  q: string;
  onSearch: (next: string) => void;
  layout: DriveLayout;
  sort: DriveSort;
  onLayout: (next: DriveLayout) => void;
  onSort: (next: DriveSort) => void;
  /** Что можно добавить сюда; в корзину — ничего, и кнопки нет. */
  add: MenuItem[];
}): ReactNode {
  return (
    <div className="drive-top">
      <DriveSearch q={q} onSearch={onSearch} />
      <div className="drive-top-actions">
        <Menu
          label="Вид"
          icon={layout === 'grid' ? 'board' : 'list'}
          items={[
            { label: ticked('Сеткой', layout === 'grid'), onPick: () => onLayout('grid') },
            { label: ticked('Строками', layout === 'list'), onPick: () => onLayout('list') },
            ...SORTS.map(({ value, label }) => ({
              label: ticked(label, sort === value),
              onPick: () => onSort(value),
            })),
          ]}
        />
        {add.length > 0 && <Menu label="Добавить" icon="plus" variant="fill" items={add} />}
      </div>
    </div>
  );
}

/** Что сделать с выбранным: на ПК словами, на телефоне значками — всё одной строкой. */
export function DriveSelection({
  count,
  actions,
  onClear,
}: {
  count: number;
  actions: { label: string; icon: IconName; onPick: () => void }[];
  onClear: () => void;
}): ReactNode {
  const wide = useMedia(WIDE);
  return (
    <div className="drive-sel" role="region" aria-label="Выбранное">
      <IconButton icon="close" label="Снять выделение" onClick={onClear} />
      <span className="drive-sel-count">Выбрано {count}</span>
      {actions.map(({ label, icon, onPick }) =>
        wide ? (
          <Button key={label} size="sm" onClick={onPick}>
            {label}
          </Button>
        ) : (
          <IconButton key={label} icon={icon} label={label} onClick={onPick} />
        ),
      )}
    </div>
  );
}
