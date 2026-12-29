import type { ColorName, CompanionKind } from '@qubite/ui';
import { createContext, useContext } from 'react';
import type { ShellSectionId } from './sections';

/** Что оболочка даёт разделам: помощник прыгает, точка летит в раздел, переход. */
export interface ShellApi {
  /** помощник радуется — если он сейчас на виду */
  cheer(kind: CompanionKind): void;
  /** точка долетает от from до пункта раздела в навигации */
  fly(
    from: { x: number; y: number },
    to: ShellSectionId,
    color: ColorName,
    done?: () => void,
  ): void;
  go(to: ShellSectionId): void;
  /** открыть строку Command, чтобы записать мысль или дело */
  write(): void;
  /** знакомство с Qubite: на телефоне жесты, на ПК — где что лежит */
  tour(): void;
  /** ПК (боковая панель) или телефон (капля снизу) */
  wide: boolean;
}

export const ShellCtx = createContext<ShellApi | null>(null);

export function useShell(): ShellApi {
  const v = useContext(ShellCtx);
  if (!v) throw new Error('useShell: только внутри оболочки');
  return v;
}
