import { act, fireEvent, render, screen, within } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { DriveItem } from './api';
import { DriveItems } from './DriveItems';
import { cardName, dayText } from './model';

const base = {
  created_at: '2026-12-27T10:00:00Z',
  kind: 'file',
  large: false,
  light: 'none',
  mime: 'application/octet-stream',
  modified_at: '2026-12-27T10:00:00Z',
  preview: 'none',
  shared: false,
  size: 0,
  starred: false,
};

const folder = (id: string, name: string): DriveItem => ({
  ...base,
  id,
  kind: 'folder',
  mime: '',
  name,
});
const image = (id: string, name: string): DriveItem => ({
  ...base,
  id,
  name,
  mime: 'image/jpeg',
  preview: 'ready',
  size: 1536,
});
const other = (id: string, name: string): DriveItem => ({
  ...base,
  id,
  name,
  mime: 'application/zip',
  size: 2048,
});

function makeSource() {
  return {
    content: vi.fn(() => '/content'),
    picture: vi.fn((item: DriveItem) =>
      item.preview === 'ready' ? `/api/picture/${item.id}?v=${item.size}` : null,
    ),
    light: vi.fn(() => '/light'),
    archive: vi.fn(() => '/archive'),
  };
}

afterEach(() => {
  vi.useRealTimers();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

describe('DriveItems', () => {
  it('показывает папку, картинку и файл в сетке и списке', () => {
    const items = [folder('f', 'Лето'), image('i', 'Отчёт.jpg'), other('o', 'Архив.zip')];
    const source = makeSource();
    const onOpen = vi.fn();
    const view = render(<DriveItems items={items} source={source} layout="grid" onOpen={onOpen} />);

    // Папки — своим списком сверху: строчкой, а не карточкой с пустой картинкой.
    const lists = view.getAllByRole('list');
    expect(lists).toHaveLength(2);
    for (const list of lists) expect(list).toHaveClass('drive-items', 'drive-items--grid');
    expect(lists[0]).toHaveClass('drive-folders');
    expect(lists[1]).not.toHaveClass('drive-folders');
    const rows = view.getAllByRole('listitem');
    expect(rows).toHaveLength(3);

    // Папка: значок, а не картинка; размера у неё нет.
    expect(rows[0]!).toHaveAttribute('data-kind', 'folder');
    expect(rows[0]!.querySelector('img')).toBeNull();
    expect(rows[0]!.querySelector('.drive-glyph [data-icon="folder"]')).toBeTruthy();
    expect(rows[0]!.querySelector('.drive-glyph svg')).toBeTruthy();
    expect(within(rows[0]!).getByText('Лето')).toBeInTheDocument();
    expect(rows[0]!.querySelector('.drive-size')).toBeNull();
    expect(rows[0]!.querySelector('.drive-date')?.textContent).toBeTruthy();

    // Картинка с готовым превью: <img> из source.picture.
    const pic = rows[1]!.querySelector('img.drive-thumb');
    expect(pic).toHaveAttribute('src', '/api/picture/i?v=1536');
    expect(pic).toHaveAttribute('alt', '');
    expect(pic).toHaveAttribute('loading', 'lazy');
    expect(rows[1]!.querySelector('.drive-glyph')).toBeNull();
    expect(within(rows[1]!).getByText('Отчёт.jpg')).toBeInTheDocument();
    expect(within(rows[1]!).getByText('1,5 КБ')).toBeInTheDocument();
    expect(rows[1]!.querySelector('.drive-size')?.textContent).toBe('1,5 КБ');

    // Прочий файл: точечный значок и размер.
    expect(rows[2]!.querySelector('img')).toBeNull();
    expect(rows[2]!.querySelector('.drive-glyph [data-icon="docs"]')).toBeTruthy();
    expect(within(rows[2]!).getByText('2 КБ')).toBeInTheDocument();

    // Картинку спрашивали только у файлов; байты и архив компонент не трогает.
    expect(source.picture.mock.calls.map(([item]) => item.id)).toEqual(['i', 'o']);
    expect(source.content).not.toHaveBeenCalled();
    expect(source.light).not.toHaveBeenCalled();
    expect(source.archive).not.toHaveBeenCalled();

    view.rerender(<DriveItems items={items} source={source} layout="list" onOpen={onOpen} />);
    for (const list of view.getAllByRole('list')) {
      expect(list).toHaveClass('drive-items--list');
      expect(list).not.toHaveClass('drive-items--grid');
    }
    expect(view.getAllByRole('listitem')).toHaveLength(3);
    // Смена вида не перерисовывает карточки: размеры значков задаёт CSS по классу списка.
    expect(view.getAllByRole('listitem')[0]!.querySelector('.drive-glyph svg')).toBeTruthy();
  });

  it('не делает запросов к сети', () => {
    const fetchSpy = vi.fn();
    vi.stubGlobal('fetch', fetchSpy);
    const onOpen = vi.fn();
    const items = [folder('f', 'Лето'), image('i', 'Отчёт.jpg')];
    const view = render(
      <DriveItems items={items} source={makeSource()} layout="grid" onOpen={onOpen} />,
    );
    const rows = view.getAllByRole('listitem');
    fireEvent.click(within(rows[0]!).getByRole('button'));
    fireEvent.click(within(rows[1]!).getByRole('button'));
    expect(onOpen).toHaveBeenCalledTimes(2);
    expect(fetchSpy).not.toHaveBeenCalled();
  });

  it('битая картинка превью заменяется точечным значком', () => {
    render(
      <DriveItems
        items={[image('i', 'Отчёт.jpg')]}
        source={makeSource()}
        layout="grid"
        onOpen={vi.fn()}
      />,
    );
    const img = screen.getByRole('listitem').querySelector('img.drive-thumb');
    expect(img).toBeTruthy();
    fireEvent.error(img!);
    expect(screen.getByRole('listitem').querySelector('img')).toBeNull();
    expect(
      screen.getByRole('listitem').querySelector('.drive-glyph [data-icon="image"]'),
    ).toBeTruthy();
  });

  it('пустой список — ни строк, ни пустых списков', () => {
    const view = render(
      <DriveItems items={[]} source={makeSource()} layout="grid" onOpen={vi.fn()} />,
    );
    expect(view.queryByRole('list')).toBeNull();
    expect(view.queryAllByRole('listitem')).toHaveLength(0);
  });

  it('большой список без размеров рисует первые 40 карточек', () => {
    const items = Array.from({ length: 1000 }, (_, n) => other(`o${n}`, `фото ${n + 1}.zip`));
    const view = render(
      <DriveItems items={items} source={makeSource()} layout="grid" onOpen={vi.fn()} />,
    );
    const rows = view.getAllByRole('listitem');
    expect(rows).toHaveLength(40);
    expect(rows[0]).toHaveAttribute('data-drive-id', 'o0');
    expect(rows[39]).toHaveAttribute('data-drive-id', 'o39');
  });

  it('список до 60 карточек рисуется целиком', () => {
    const items = Array.from({ length: 60 }, (_, n) => other(`o${n}`, `файл ${n + 1}.zip`));
    render(<DriveItems items={items} source={makeSource()} layout="list" onOpen={vi.fn()} />);
    expect(screen.getAllByRole('listitem')).toHaveLength(60);
  });

  it('без onSelect и onMenu: клик и Ctrl+клик открывают, кнопки «Ещё» нет', () => {
    const onOpen = vi.fn();
    const items = [folder('f', 'Лето'), other('o', 'Архив.zip')];
    render(<DriveItems items={items} source={makeSource()} layout="grid" onOpen={onOpen} />);
    const buttons = screen.getAllByRole('button');
    expect(buttons).toHaveLength(2);
    expect(screen.queryByRole('button', { name: /^Ещё:/ })).toBeNull();

    fireEvent.click(buttons[0]!);
    expect(onOpen).toHaveBeenCalledWith(items[0]);
    expect(() => fireEvent.click(buttons[1]!, { ctrlKey: true })).not.toThrow();
    expect(onOpen).toHaveBeenCalledWith(items[1]);
    expect(onOpen).toHaveBeenCalledTimes(2);
  });

  it('с onSelect: Ctrl, Shift, пробел и Ctrl+Enter выделяют, Enter открывает', () => {
    const items = [folder('f', 'Лето'), image('i', 'Отчёт.jpg')];
    const onOpen = vi.fn();
    const onSelect = vi.fn();
    render(
      <DriveItems
        items={items}
        source={makeSource()}
        layout="grid"
        selected={new Set(['i'])}
        onOpen={onOpen}
        onSelect={onSelect}
      />,
    );
    const rows = screen.getAllByRole('listitem');
    expect(rows[0]).not.toHaveClass('is-selected');
    expect(rows[0]).not.toHaveAttribute('data-selected');
    expect(rows[1]).toHaveClass('is-selected');
    expect(rows[1]).not.toHaveAttribute('data-selected');

    const first = within(rows[0]!).getByRole('button', { name: /^Лето/ });
    fireEvent.click(first, { ctrlKey: true });
    fireEvent.click(first, { metaKey: true });
    fireEvent.click(first, { shiftKey: true });
    expect(onSelect).toHaveBeenNthCalledWith(1, 'f');
    expect(onSelect).toHaveBeenNthCalledWith(2, 'f');
    expect(onSelect).toHaveBeenNthCalledWith(3, 'f');
    expect(onOpen).not.toHaveBeenCalled();

    fireEvent.keyDown(first, { key: ' ' });
    expect(onSelect).toHaveBeenCalledTimes(4);
    fireEvent.keyDown(first, { key: 'Spacebar' });
    expect(onSelect).toHaveBeenCalledTimes(5);
    expect(onOpen).not.toHaveBeenCalled();

    fireEvent.keyDown(first, { key: 'Enter' });
    expect(onOpen).toHaveBeenCalledWith(items[0]);
    expect(onOpen).toHaveBeenCalledTimes(1);

    fireEvent.keyDown(first, { key: 'Enter', ctrlKey: true });
    expect(onSelect).toHaveBeenCalledTimes(6);
    expect(onOpen).toHaveBeenCalledTimes(1);
  });

  it('долгое нажатие выделяет, а следующий клик не открывает', () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
    const item = folder('f', 'Лето');
    const onOpen = vi.fn();
    const onSelect = vi.fn();
    render(
      <DriveItems
        items={[item]}
        source={makeSource()}
        layout="grid"
        onOpen={onOpen}
        onSelect={onSelect}
      />,
    );
    const button = screen.getByRole('button', { name: /^Лето/ });

    fireEvent.pointerDown(button, { button: 0, clientX: 10, clientY: 10 });
    act(() => {
      vi.advanceTimersByTime(399);
    });
    expect(onSelect).not.toHaveBeenCalled();
    act(() => {
      vi.advanceTimersByTime(1);
    });
    expect(onSelect).toHaveBeenCalledWith('f');
    fireEvent.pointerUp(button);
    fireEvent.click(button);
    expect(onOpen).not.toHaveBeenCalled();

    onSelect.mockClear();
    // Сдвиг дальше 8 px — прокрутка, таймер отменяется.
    fireEvent.pointerDown(button, { button: 0, clientX: 10, clientY: 10 });
    fireEvent.pointerMove(button, { clientX: 10, clientY: 19 });
    act(() => {
      vi.advanceTimersByTime(400);
    });
    expect(onSelect).not.toHaveBeenCalled();
    fireEvent.pointerUp(button);

    // Отмена касания тоже снимает таймер.
    fireEvent.pointerDown(button, { button: 0, clientX: 10, clientY: 10 });
    fireEvent.pointerCancel(button);
    act(() => {
      vi.advanceTimersByTime(400);
    });
    expect(onSelect).not.toHaveBeenCalled();

    // Короткое нажатие и щелчок открывают файл.
    fireEvent.pointerDown(button, { button: 0, clientX: 10, clientY: 10 });
    act(() => {
      vi.advanceTimersByTime(100);
    });
    fireEvent.pointerUp(button);
    fireEvent.click(button);
    expect(onSelect).not.toHaveBeenCalled();
    expect(onOpen).toHaveBeenCalledWith(item);

    // Правая кнопка мыши долгое нажатие не запускает.
    fireEvent.pointerDown(button, { button: 2, pointerType: 'mouse', clientX: 10, clientY: 10 });
    act(() => {
      vi.advanceTimersByTime(400);
    });
    expect(onSelect).not.toHaveBeenCalled();
  });

  it('меню «Ещё»: кнопка с именем файла, пункты и их действия', () => {
    const pickRename = vi.fn();
    const pickTrash = vi.fn();
    const items = [folder('f', 'Лето')];
    render(
      <DriveItems
        items={items}
        source={makeSource()}
        layout="grid"
        onOpen={vi.fn()}
        onSelect={vi.fn()}
        onMenu={(item) => [
          { label: 'Переименовать', onPick: pickRename },
          { label: `Убрать ${item.name}`, onPick: pickTrash, tone: 'bad' },
        ]}
      />,
    );

    const more = screen.getByRole('button', { name: 'Ещё: Лето' });
    expect(screen.queryByRole('menuitem')).toBeNull();
    fireEvent.click(more);
    const rename = screen.getByRole('menuitem', { name: 'Переименовать' });
    fireEvent.click(rename);
    expect(pickRename).toHaveBeenCalledOnce();
    expect(pickTrash).not.toHaveBeenCalled();
    fireEvent.click(more);
    fireEvent.click(screen.getByRole('menuitem', { name: 'Убрать Лето' }));
    expect(pickTrash).toHaveBeenCalledOnce();
  });

  it('меню «Ещё» собирается при открытии, а не при отрисовке', () => {
    const source = makeSource();
    const onOpen = vi.fn();
    const onMenu = vi.fn(() => [{ label: 'Переименовать', onPick: vi.fn() }]);
    const items = [folder('f', 'Лето')];
    const view = render(
      <DriveItems items={items} source={source} layout="list" onOpen={onOpen} onMenu={onMenu} />,
    );
    expect(onMenu).not.toHaveBeenCalled();
    const more = screen.getByRole('button', { name: 'Ещё: Лето' });
    fireEvent.click(more);
    expect(onMenu).toHaveBeenCalledTimes(1);
    expect(onMenu).toHaveBeenCalledWith(items[0]);
    expect(screen.getByRole('menuitem', { name: 'Переименовать' })).toBeInTheDocument();

    // Повторная отрисовка списка с теми же данными меню не пересобирает.
    view.rerender(
      <DriveItems items={items} source={source} layout="list" onOpen={onOpen} onMenu={onMenu} />,
    );
    expect(onMenu).toHaveBeenCalledTimes(1);
  });

  it('выделение карточки перерисовывает только выбранные карточки', () => {
    const source = makeSource();
    const onOpen = vi.fn();
    const onSelect = vi.fn();
    const items = [image('a', 'А.jpg'), image('b', 'Б.jpg'), other('c', 'В.zip')];
    const view = render(
      <DriveItems
        items={items}
        source={source}
        layout="grid"
        selected={new Set()}
        onOpen={onOpen}
        onSelect={onSelect}
      />,
    );
    source.picture.mockClear();
    view.rerender(
      <DriveItems
        items={items}
        source={source}
        layout="grid"
        selected={new Set(['b'])}
        onOpen={onOpen}
        onSelect={onSelect}
      />,
    );
    expect(source.picture.mock.calls.map(([item]) => item.id)).toEqual(['b']);

    source.picture.mockClear();
    const chosen = new Set(['b', 'c']);
    view.rerender(
      <DriveItems
        items={items}
        source={source}
        layout="grid"
        selected={chosen}
        onOpen={onOpen}
        onSelect={onSelect}
      />,
    );
    expect(source.picture.mock.calls.map(([item]) => item.id)).toEqual(['b', 'c']);

    // Смена вида не перерисовывает карточки: размеры значков задаёт CSS по классу списка.
    source.picture.mockClear();
    view.rerender(
      <DriveItems
        items={items}
        source={source}
        layout="list"
        selected={chosen}
        onOpen={onOpen}
        onSelect={onSelect}
      />,
    );
    expect(source.picture).not.toHaveBeenCalled();
  });

  it('звёздочка видна на карточке, а без неё значка нет', () => {
    const source = makeSource();
    const onOpen = vi.fn();
    const item = { ...image('i', 'Важное.jpg'), starred: true };
    const view = render(
      <DriveItems items={[item]} source={source} layout="grid" onOpen={onOpen} />,
    );
    expect(view.getByRole('img', { name: 'Со звёздочкой' })).toBeInTheDocument();
    view.rerender(
      <DriveItems
        items={[{ ...item, starred: false }]}
        source={source}
        layout="grid"
        onOpen={onOpen}
      />,
    );
    expect(view.queryByRole('img', { name: 'Со звёздочкой' })).toBeNull();
  });

  it('перетаскивание: в данных выбранные id, папка подсвечивается под сброс', () => {
    const source = makeSource();
    const onOpen = vi.fn();
    const onSelect = vi.fn();
    const items = [folder('f', 'Лето'), folder('u', 'Учёба'), other('o', 'Архив.zip')];
    const view = render(
      <DriveItems
        items={items}
        source={source}
        layout="grid"
        selected={new Set(['o', 'f'])}
        onOpen={onOpen}
        onSelect={onSelect}
      />,
    );
    const rows = screen.getAllByRole('listitem');
    const file = within(rows[2]!).getByRole('button', { name: /Архив/ });
    const target = within(rows[1]!).getByRole('button', { name: /Учёба/ });
    const data = new Map<string, string>();
    const dataTransfer = {
      effectAllowed: '',
      dropEffect: '',
      types: ['application/x-qubite-drive-ids'],
      setData: (type: string, value: string) => data.set(type, value),
      getData: (type: string) => data.get(type) ?? '',
    };
    fireEvent.dragStart(file, { dataTransfer });
    // Выбранные перетаскиваются вместе: папка «Лето» и файл в порядке списка.
    expect(JSON.parse(data.get('application/x-qubite-drive-ids')!)).toEqual(['f', 'o']);
    fireEvent.dragOver(target, { dataTransfer });
    expect(rows[1]).toHaveClass('is-drop');
    fireEvent.drop(target, { dataTransfer });
    expect(rows[1]).not.toHaveClass('is-drop');

    // Без выбранных несётся только сама карточка; на файл бросать некуда.
    view.rerender(
      <DriveItems
        items={items}
        source={source}
        layout="grid"
        onOpen={onOpen}
        onSelect={onSelect}
      />,
    );
    const plain = new Map<string, string>();
    const soloData = {
      effectAllowed: '',
      dropEffect: '',
      types: ['application/x-qubite-drive-ids'],
      setData: (type: string, value: string) => plain.set(type, value),
      getData: (type: string) => plain.get(type) ?? '',
    };
    const solo = within(rows[2]!).getByRole('button', { name: /Архив/ });
    fireEvent.dragStart(solo, { dataTransfer: soloData });
    expect(JSON.parse(plain.get('application/x-qubite-drive-ids')!)).toEqual(['o']);
    fireEvent.dragOver(within(rows[0]!).getByRole('button', { name: /Лето/ }), {
      dataTransfer: soloData,
    });
    expect(rows[0]).toHaveClass('is-drop');
  });

  it('длинное имя: на карточке сокращено в середине, полное — в разметке и в title', () => {
    const name = `${'Очень длинное название снимка, сделанного на море '.repeat(3)}летом.jpg`;
    const view = render(
      <DriveItems
        items={[image('long', name)]}
        source={makeSource()}
        layout="grid"
        onOpen={vi.fn()}
      />,
    );
    const title = view.container.querySelector('.drive-name');
    expect(title).toHaveAttribute('title', name);
    expect(title?.textContent).toBe(name);
    expect(title).toHaveAttribute('data-short', 'Очень длинное\nназван… летом.jpg');
  });

  it('имя карточки — две строки: перенос по словам, а лишнее уходит из середины', () => {
    expect(cardName('Конспект.pdf')).toBe('Конспект.pdf');
    expect(cardName('IMG_20261219_1830.jpg')).toBe('IMG_20261219_\n1830.jpg');
    expect(cardName('Реферат по физике.docx')).toBe('Реферат по\nфизике.docx');
    // Одно длинное слово: рвём по краю строки, расширение на месте.
    expect(cardName('голосовоесообщение.wav')).toBe('голосовоесообщ\nение.wav');
    // По словам не влезло бы: рвём по краю строки, зато имя целиком.
    expect(cardName('видео_готовое_к_просмотру.webm')).toBe('видео_готовое_\nк_просмотру.webm');
    expect(cardName('скан паспортныхданных1234.pdf')).toBe('скан паспортны\nхданных1234.pdf');
    expect(cardName('отпускнаморе_без_пробелов_в_имени_утро.jpg')).toBe(
      'отпускнаморе_\nбез_пр…и_утро.jpg',
    );
    for (const name of ['архив без расширения с очень длинным именем', 'а'.repeat(200)]) {
      const lines = cardName(name).split('\n');
      expect(lines).toHaveLength(2);
      expect(Array.from(lines[0]!).length).toBeLessThanOrEqual(14);
      expect(Array.from(lines[1]!).length).toBeLessThanOrEqual(17);
    }
  });

  it('дата: сегодня, вчера, день этого года и прошлый год целиком', () => {
    const now = new Date(2026, 11, 29, 12);
    const at = (year: number, month: number, day: number) =>
      dayText(new Date(year, month, day, 9).toISOString(), now);
    expect(at(2026, 11, 29)).toBe('сегодня');
    expect(at(2026, 11, 28)).toBe('вчера');
    expect(at(2026, 10, 20)).toBe('20 ноя');
    expect(at(2025, 10, 20)).toBe('20.11.2025');
  });

  it('папки вперемешку с файлами остаются в своём порядке одним списком', () => {
    const items = [image('i', 'Отчёт.jpg'), folder('f', 'Лето')];
    const view = render(
      <DriveItems items={items} source={makeSource()} layout="grid" onOpen={vi.fn()} />,
    );
    expect(view.getAllByRole('list')).toHaveLength(1);
    expect(view.getAllByRole('listitem').map((row) => row.dataset.driveId)).toEqual(['i', 'f']);
  });
});
