import { LookProvider } from '@qubite/ui';
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { act } from 'react';
import { afterEach, expect, it, vi } from 'vitest';
import { DEVICE_CHANGED, type DeviceState, type QubiteAndroid } from '../android';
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

it('рабочий стол не принимает значки — кнопок нет', () => {
  app({ notices: 'on', phone: { apps: 1, allowed: true }, pins: false });
  show();
  expect(screen.queryByText('Значки разделов')).toBeNull();
  expect(screen.getByText('приложений: 1')).toBeInTheDocument();
});
