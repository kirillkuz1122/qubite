import { IconButton, Swap, type DockAction } from '@qubite/ui';
import { useEffect, useRef, type KeyboardEvent, type RefObject } from 'react';
import { splitKind } from './command';
import type { VoiceSaved } from './inbox-context';
import { CommandVoiceLive, micLabel } from './VoiceCapture';
import { useVoice } from './voice-context';

/** Поле или запись голоса: запись въезжает справа, поле возвращается слева. */
const VIEWS = ['text', 'voice'] as const;

export interface CommandFieldProps {
  inputRef: RefObject<HTMLInputElement | null>;
  /** Строка целиком, вместе с командой чипа: «/д купить хлеб». */
  value: string;
  wide: boolean;
  /** список подсказок под строкой и выбранный пункт — для экранного диктора */
  listId: string;
  expanded: boolean;
  activeId?: string | undefined;
  onChange: (v: string) => void;
  onKeyDown: (e: KeyboardEvent<HTMLInputElement>) => void;
  onFocus: () => void;
  onBlur: () => void;
  /** Кнопка в конце строки; на телефоне её роль у оранжевой кнопки дока. */
  action?: DockAction;
  busy?: boolean;
}

/**
 * Что делает кнопка строки Command (D-1236): пусто — записать голосом, есть текст — отправить,
 * идёт запись — остановить.
 */
export function useCommandAction({
  value,
  busy,
  onSend,
  onSaved,
  onText,
}: {
  value: string;
  busy: boolean;
  onSend: () => void;
  onSaved: (saved: VoiceSaved) => void;
  onText: ((text: string) => void) | undefined;
}): DockAction {
  const voice = useVoice();
  if (voice.phase !== 'idle') {
    const recording = voice.phase === 'recording';
    return {
      icon: recording ? 'stop' : 'mic',
      label: micLabel(voice),
      onClick: voice.stop,
      disabled: !recording,
    };
  }
  return splitKind(value).text.trim()
    ? { icon: 'send', label: 'Отправить', onClick: onSend, disabled: busy }
    : {
        icon: 'mic',
        label: micLabel(voice),
        onClick: () => voice.start('command', onSaved, onText),
        disabled: busy,
      };
}

/** Содержимое строки Command: поле, а пока идёт запись голоса — таймер и «Отменить». */
export function CommandField({
  inputRef,
  value,
  wide,
  listId,
  expanded,
  activeId,
  onChange,
  onKeyDown,
  onFocus,
  onBlur,
  action,
  busy = false,
}: CommandFieldProps) {
  const voice = useVoice();
  const live = voice.phase !== 'idle';
  const { kind, text } = splitKind(value);
  /* запись отменили или она не удалась — вернуть человека в поле; сохранили или сказал с зажатой
     кнопки — строка закрывается сама, и клавиатура не нужна */
  const was = useRef(voice.phase);
  useEffect(() => {
    const before = was.current;
    was.current = voice.phase;
    if (before === 'idle' || voice.phase !== 'idle' || voice.origin !== 'command') return;
    if (before === 'sending' && !voice.error) return;
    requestAnimationFrame(() => {
      if (!inputRef.current?.closest('[aria-hidden="true"]')) inputRef.current?.focus();
    });
  }, [voice.phase, voice.origin, voice.error, inputRef]);
  return (
    <>
      <Swap view={live ? 'voice' : 'text'} order={VIEWS} className="cmd-swap">
        {live ? (
          <CommandVoiceLive wide={wide} />
        ) : (
          <>
            {wide && <span className="q-caret" aria-hidden="true" />}
            <input
              ref={inputRef}
              className="q-cmd-input"
              type="text"
              role="combobox"
              aria-autocomplete="list"
              aria-controls={expanded ? listId : undefined}
              aria-expanded={expanded}
              aria-activedescendant={activeId}
              value={text}
              readOnly={busy}
              aria-busy={busy}
              placeholder={kind?.ask ?? 'Спроси или запиши…'}
              aria-label="Строка Command"
              enterKeyHint="send"
              onChange={(e) => onChange((kind?.id ?? '') + e.target.value)}
              onKeyDown={(e) => {
                // Стёр всё и нажал ещё раз — снял и чип.
                if (e.key === 'Backspace' && kind && !text) onChange('');
                onKeyDown(e);
              }}
              onFocus={onFocus}
              onBlur={onBlur}
            />
          </>
        )}
      </Swap>
      {wide && !value && !live && <kbd>Ctrl K</kbd>}
      {action && (
        <IconButton
          variant="fill"
          icon={action.icon}
          label={action.label}
          disabled={action.disabled}
          // Фокус остаётся в строке: на планшете клавиатура не прячется.
          onMouseDown={(e) => e.preventDefault()}
          onClick={action.onClick}
        />
      )}
    </>
  );
}
