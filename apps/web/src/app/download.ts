import { saveInApp } from './android';

/** Имя файла без знаков, которые запрещены в Windows и Android. */
export function fileName(title: string, kind: string, empty = 'Документ'): string {
  const clean = Array.from(title)
    .filter((character) => {
      const code = character.codePointAt(0)!;
      return code >= 32 && (code < 127 || code > 159) && !'\\/:*?"<>|'.includes(character);
    })
    .join('')
    .trim();
  return `${Array.from(clean || empty)
    .slice(0, 80)
    .join('')}.${kind}`;
}

/** Скачать файл, собранный на странице; в приложении он уходит в «Загрузки» через мост. */
export function download(file: Blob, name: string): void {
  if (saveInApp(file, name)) return;
  const url = URL.createObjectURL(file);
  const anchor = document.createElement('a');
  anchor.href = url;
  anchor.download = name;
  document.body.append(anchor);
  try {
    anchor.click();
  } finally {
    anchor.remove();
    // Браузер должен успеть начать скачивание до освобождения Blob.
    setTimeout(() => URL.revokeObjectURL(url), 1000);
  }
}
