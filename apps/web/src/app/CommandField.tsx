import { IconButton, Swap, type DockAction } from '@qubite/ui';
import { useEffect, useRef, type FocusEvent, type KeyboardEvent, type RefObject } from 'react';
import { splitKind } from './command';
import { CommandVoiceLive } from './VoiceCapture';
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
  onBlur: (e: FocusEvent<HTMLInputElement>) => void;
  /** Говорят, пока держат оранжевую кнопку. */
  held?: boolean;
  /** Кнопка в конце строки; на телефоне её роль у оранжевой кнопки дока. */
  action?: DockAction;
  busy?: boolean;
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
  held = false,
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
          <CommandVoiceLive wide={wide} held={held} />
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
