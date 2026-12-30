import { LookProvider } from '@qubite/ui';
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { act } from 'react';
import { afterEach, expect, it, vi } from 'vitest';
import { DEVICE_CHANGED, type AppUpdate, type DeviceState, type QubiteAndroid } from '../android';
import { DeviceGroup } from './DeviceGroup';

afterEach(() => {
  cleanup();
  delete window.QubiteAndroid;
});

const show = () =>
  render(
    <LookProvider>
      <DeviceGroup />
    </LookProvider>,
  );

const app = (state: DeviceState) => {
  const bridge = {
    device: () => JSON.stringify(state),
    setNotices: vi.fn(),
    openPhoneInbox: vi.fn(),
    pinSection: vi.fn(),
    pinWidget: vi.fn(),
    checkUpdate: vi.fn(),
    installUpdate: vi.fn(),
  };
  window.QubiteAndroid = bridge as unknown as QubiteAndroid;
  return bridge;
};

it('в браузере и в старом приложении блока нет', () => {
  const { container } = show();
  expect(container).toBeEmptyDOMElement();
  window.QubiteAndroid = { version: () => '0.2.14' } as unknown as QubiteAndroid;
  show();
  expect(screen.queryByText('Уведомления Qubite')).toBeNull();
});

it('включает уведомления, выносит раздел и видит, что ответил Android', () => {
  const state: DeviceState = { notices: 'off', phone: { apps: 0, allowed: false }, pins: true };
  const bridge = app(state);
  show();
  fireEvent.click(screen.getByRole('switch', { name: 'Уведомления Qubite' }));
  expect(bridge.setNotices).toHaveBeenCalledWith(true);
  fireEvent.click(screen.getByRole('button', { name: 'Рисование' }));
  expect(bridge.pinSection).toHaveBeenCalledWith('/ink');

  state.notices = 'denied';
  state.phone = { apps: 2, allowed: false };
  act(() => void window.dispatchEvent(new Event(DEVICE_CHANGED)));
  expect(screen.getByText(/Android запретил/)).toBeInTheDocument();
  expect(screen.getByText(/ещё не дал доступ/)).toBeInTheDocument();
});

it('обновляет приложение одной кнопкой и показывает ход', () => {
  const quiet = { version: '0.2.21', latest: null, step: 'quiet', part: 0, problem: null } as const;
  const state: DeviceState = {
    notices: 'on',
    phone: { apps: 0, allowed: false },
    pins: false,
    app: quiet,
  };
  const bridge = app(state);
  const change = (next: AppUpdate) => {
    state.app = next;
    act(() => void window.dispatchEvent(new Event(DEVICE_CHANGED)));
  };
  show();
  fireEvent.click(screen.getByRole('button', { name: 'Проверить' }));
  expect(bridge.checkUpdate).toHaveBeenCalled();

  change({ ...quiet, latest: '0.2.30', step: 'found' });
  expect(screen.getByText('стоит 0.2.21, вышла 0.2.30')).toBeInTheDocument();
  // старое приложение не умеет ставить на Xiaomi — рядом обычная ссылка на файл
  expect(screen.getByRole('link', { name: /Скачать файлом/ })).toHaveAttribute(
    'href',
    expect.stringMatching(/android-v0\.2\.30\/qubite-0\.2\.30-arm64-v8a\.apk$/),
  );
  // чужие уведомления уже идут во «Входящие» — файл той же сборки, иначе они пропали бы
  state.phone = { apps: 2, allowed: true };
  change({ ...quiet, latest: '0.2.30', step: 'found' });
  expect(screen.getByRole('link', { name: /Скачать файлом/ })).toHaveAttribute(
    'href',
    expect.stringMatching(/qubite-0\.2\.30-arm64-v8a-full\.apk$/),
  );
  fireEvent.click(screen.getByRole('button', { name: 'Обновить' }));
  expect(bridge.installUpdate).toHaveBeenCalled();

  change({ ...quiet, latest: '0.2.30', step: 'loading', part: 0.456 });
  expect(screen.getByText('скачиваю 0.2.30: 46%')).toBeInTheDocument();
  expect(screen.queryByRole('button', { name: 'Обновить' })).toBeNull();

  // Связь пропала: видно почему, и можно нажать ещё раз.
  // Android показал своё окно, а человек передумал: качать второй раз не нужно
  change({ ...quiet, latest: '0.2.30', step: 'found', part: 1, ready: true });
  expect(screen.getByText('0.2.30 скачана: осталось поставить')).toBeInTheDocument();
  expect(screen.getByRole('button', { name: 'Поставить' })).toBeEnabled();
  expect(screen.queryByRole('link', { name: /Скачать файлом/ })).toBeNull();

  change({ ...quiet, latest: '0.2.30', step: 'found', problem: 'Не скачалось: проверьте связь' });
  expect(screen.getByText('Не скачалось: проверьте связь')).toBeInTheDocument();
  expect(screen.getByRole('button', { name: 'Обновить' })).toBeEnabled();
});

it('меню для разработки открывает приложение, а в старом его нет', () => {
  const bridge = app({ notices: 'on', phone: { apps: 0, allowed: false }, pins: false });
  show();
  expect(screen.queryByText('Для разработки')).toBeNull();
  cleanup();
  const openLab = vi.fn();
  window.QubiteAndroid = { ...bridge, openLab } as unknown as QubiteAndroid;
  show();
  fireEvent.click(screen.getByRole('button', { name: 'Открыть' }));
  expect(openLab).toHaveBeenCalled();
});

it('рабочий стол не принимает значки — кнопок нет', () => {
  app({ notices: 'on', phone: { apps: 1, allowed: true }, pins: false });
  show();
  expect(screen.queryByText('Значки разделов')).toBeNull();
  expect(screen.getByText('приложений: 1')).toBeInTheDocument();
});

it('по нажатию на версию открывает «Что нового», показывает прошлые версии и даёт попробовать', () => {
  const openTour = vi.fn();
  const bridge = app({
    notices: 'on',
    phone: { apps: 0, allowed: false },
    pins: false,
    app: { version: '0.2.104', latest: null, step: 'quiet', part: 0, problem: null },
  });
  window.QubiteAndroid = { ...bridge, openTour } as unknown as QubiteAndroid;
  show();

  fireEvent.click(screen.getByRole('button', { name: /Приложение Qubite/ }));
  expect(screen.getByRole('dialog', { name: 'Что нового в Qubite' })).toBeInTheDocument();
  expect(screen.getByText(/Установлена версия/)).toBeInTheDocument();
  // Текущая версия 0.9 раскрыта сразу
  expect(screen.getByText('Нейт рисует прямо на листе')).toBeInTheDocument();
  // Предыдущая 0.8.3 свернута — раскрываем по клику и пробуем
  expect(screen.queryByText('Быстрый счёт на листе и палитра всегда на месте')).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: /Версия 0\.8\.3/ }));
  expect(screen.getByText('Быстрый счёт на листе и палитра всегда на месте')).toBeInTheDocument();

  const sumsItem = screen
    .getByText('Быстрый счёт на листе и палитра всегда на месте')
    .closest('[data-feature="fast-math-palette"]') as HTMLElement;
  fireEvent.click(sumsItem.querySelector('button')!);
  expect(openTour).toHaveBeenCalledWith('sums');
});
