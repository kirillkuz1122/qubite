import { LookProvider } from '@qubite/ui';
import { act, cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  DEVICE_CHANGED,
  type DeviceState,
  type PhoneCopyState,
  type QubiteAndroid,
} from '../android';
import { PhotoBackup } from './PhotoBackup';
import type { PhotoCopyState } from './backup';

afterEach(() => {
  cleanup();
  delete window.QubiteAndroid;
});

const copy = (over: Partial<PhotoCopyState> = {}): PhotoCopyState => ({
  going: false,
  part: 0,
  stop: null,
  last: 0,
  auto: true,
  allowed: true,
  mobile: false,
  wait: false,
  failed: 0,
  fresh: 0,
  ...over,
});

const show = (copy?: PhoneCopyState) => {
  const state: DeviceState = {
    notices: 'on',
    phone: { apps: 0, allowed: false },
    pins: false,
    ...(copy ? { copy } : {}),
  };
  const bridge = {
    version: () => '0.3.0',
    openCopy: vi.fn(),
    disableCopyAuto: vi.fn(),
    device: () => JSON.stringify(state),
  };
  window.QubiteAndroid = bridge as unknown as QubiteAndroid;
  const view = render(
    <LookProvider>
      <PhotoBackup />
    </LookProvider>,
  );
  return { state, bridge, view };
};

describe('карточка резервной копии в «Фото»', () => {
  it('в браузере и в старом приложении её нет', () => {
    const { container } = render(
      <LookProvider>
        <PhotoBackup />
      </LookProvider>,
    );
    expect(container).toBeEmptyDOMElement();

    window.QubiteAndroid = { version: () => '0.2.14' } as unknown as QubiteAndroid;
    render(
      <LookProvider>
        <PhotoBackup />
      </LookProvider>,
    );
    expect(screen.queryByText('Резервная копия выключена')).toBeNull();

    const { view } = show({ going: false, part: 0, stop: null, last: 0 });
    expect(view.container).toBeEmptyDOMElement();
  });

  it('выключенная копия ведёт включать на устройстве', () => {
    const { bridge } = show(copy({ auto: false, allowed: false }));
    expect(screen.getByText('Резервная копия выключена')).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: 'Включить' }));
    expect(bridge.openCopy).toHaveBeenCalledTimes(1);
    expect(bridge.disableCopyAuto).not.toHaveBeenCalled();
    expect(screen.queryByRole('button', { name: 'Выключить' })).toBeNull();
  });

  it('включённая показывает состояние, открывает настройки и выключается', () => {
    const { bridge, state } = show(copy());
    expect(screen.getByText('Резервная копия включена')).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: 'Настройки' }));
    expect(bridge.openCopy).toHaveBeenCalledTimes(1);

    fireEvent.click(screen.getByRole('button', { name: 'Выключить' }));
    expect(bridge.disableCopyAuto).toHaveBeenCalledTimes(1);

    state.copy = copy({ auto: false });
    act(() => void window.dispatchEvent(new Event(DEVICE_CHANGED)));
    expect(screen.getByText('Резервная копия выключена')).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Выключить' })).toBeNull();
  });

  it('видит ход копирования и пропавший доступ', () => {
    const { state } = show(copy({ going: true, part: 0.42 }));
    expect(screen.getByText('Копирую фото и видео на Диск')).toBeInTheDocument();
    expect(screen.getByText('Скопировано 42%')).toBeInTheDocument();

    state.copy = copy({ allowed: false });
    act(() => void window.dispatchEvent(new Event(DEVICE_CHANGED)));
    expect(screen.getByText('Нужен доступ к файлам')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Разрешить' })).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Выключить' })).toBeInTheDocument();
  });
});
