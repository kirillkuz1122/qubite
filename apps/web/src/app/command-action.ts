import type { DockAction } from '@qubite/ui';
import { splitKind } from './command';
import type { VoiceSaved } from './inbox-context';
import { micLabel, useVoice } from './voice-context';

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
