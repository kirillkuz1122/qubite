import { expect, it } from 'vitest';
import { buildPdf } from './ink-pdf';

const jpeg = new Uint8Array([0xff, 0xd8, 0xff, 0xe0, 1, 2, 3, 0xff, 0xd9]);

it('PDF: листы, размеры, русское название и верная таблица адресов', async () => {
  const file = buildPdf(
    [
      { jpeg, pixels: [1600, 2262], points: [595.28, 841.73] },
      { jpeg, pixels: [800, 600], points: [400, 300] },
    ],
    'Физика «9»',
  );
  expect(file.type).toBe('application/pdf');
  const bytes = new Uint8Array(await file.arrayBuffer());
  const body = new TextDecoder('latin1').decode(bytes);
  expect(body.startsWith('%PDF-1.4')).toBe(true);
  expect(body.trimEnd().endsWith('%%EOF')).toBe(true);
  expect(body).toContain('/Count 2');
  expect(body).toContain('/MediaBox [0 0 595.28 841.73]');
  expect(body).toContain('/Title <FEFF04240438043704380' /* «Физи» */);
  // Каждый адрес в таблице показывает на свой объект.
  const table = body.slice(Number(/startxref\n(\d+)/.exec(body)![1]));
  const rows = [...table.matchAll(/^(\d{10}) 00000 n /gm)].map((row) => Number(row[1]));
  expect(rows).toHaveLength(9);
  rows.forEach((offset, i) => expect(body.slice(offset, offset + 8)).toContain(`${i + 1} 0 obj`));
  // Картинка лежит целиком.
  const start = body.indexOf('/Length 9 >>\nstream\n') + '/Length 9 >>\nstream\n'.length;
  expect([...bytes.slice(start, start + 9)]).toEqual([...jpeg]);
});
