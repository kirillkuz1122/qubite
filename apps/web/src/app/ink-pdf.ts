/**
 * PDF тетради из картинок её листов — прямо в браузере (D-1158, «Скачать PDF на компьютере»).
 * Формат для картинок простой, поэтому без библиотеки: страница — один JPEG во весь лист.
 */
export interface PdfSheet {
  jpeg: Uint8Array;
  /** Размер картинки в точках экрана. */
  pixels: [number, number];
  /** Размер листа в пунктах (1/72 дюйма). */
  points: [number, number];
}

const text = new TextEncoder();

/** Строка PDF: кириллица — в UTF-16BE шестнадцатеричной записью. */
const hex = (value: string) =>
  `<FEFF${Array.from({ length: value.length }, (_, i) =>
    value.charCodeAt(i).toString(16).padStart(4, '0'),
  )
    .join('')
    .toUpperCase()}>`;

export function buildPdf(sheets: PdfSheet[], title: string): Blob {
  const parts: Uint8Array[] = [];
  const at: number[] = [];
  let size = 0;
  const put = (piece: string | Uint8Array) => {
    const bytes = typeof piece === 'string' ? text.encode(piece) : piece;
    parts.push(bytes);
    size += bytes.length;
  };
  const object = (id: number, body: () => void) => {
    at[id] = size;
    put(`${id} 0 obj\n`);
    body();
    put('\nendobj\n');
  };
  // 1 — каталог, 2 — список страниц, 3 — название; дальше по три на лист.
  const first = 4;
  put('%PDF-1.4\n%âãÏÓ\n');
  object(1, () => put('<< /Type /Catalog /Pages 2 0 R >>'));
  object(2, () =>
    put(
      `<< /Type /Pages /Count ${sheets.length} /Kids [${sheets.map((_, i) => `${first + i * 3} 0 R`).join(' ')}] >>`,
    ),
  );
  object(3, () => put(`<< /Title ${hex(title)} /Producer (Qubite) >>`));
  sheets.forEach((sheet, i) => {
    const id = first + i * 3;
    const [w, h] = sheet.points.map((value) => Number(value.toFixed(2))) as [number, number];
    const draw = `q ${w} 0 0 ${h} 0 0 cm /I Do Q`;
    object(id, () =>
      put(
        `<< /Type /Page /Parent 2 0 R /MediaBox [0 0 ${w} ${h}] /Contents ${id + 1} 0 R /Resources << /XObject << /I ${id + 2} 0 R >> >> >>`,
      ),
    );
    object(id + 1, () => put(`<< /Length ${draw.length} >>\nstream\n${draw}\nendstream`));
    object(id + 2, () => {
      put(
        `<< /Type /XObject /Subtype /Image /Width ${sheet.pixels[0]} /Height ${sheet.pixels[1]} /ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode /Length ${sheet.jpeg.length} >>\nstream\n`,
      );
      put(sheet.jpeg);
      put('\nendstream');
    });
  });
  const table = size;
  const count = first + sheets.length * 3;
  put(`xref\n0 ${count}\n0000000000 65535 f \n`);
  for (let id = 1; id < count; id++) put(`${String(at[id]).padStart(10, '0')} 00000 n \n`);
  put(`trailer\n<< /Size ${count} /Root 1 0 R /Info 3 0 R >>\nstartxref\n${table}\n%%EOF\n`);
  return new Blob(parts as BlobPart[], { type: 'application/pdf' });
}

/** A4 шириной 1000 единиц — это 595 пунктов. */
const POINT = 595.28 / 1000;

export interface SheetPicture {
  url: string;
  width: number;
  height: number;
}

/** Картинки листов — в PDF. [onStep] — сколько листов готово. */
export async function pdfOf(
  sheets: SheetPicture[],
  title: string,
  endless: boolean,
  onStep: (done: number) => void = () => {},
): Promise<Blob> {
  const ready: PdfSheet[] = [];
  for (const sheet of sheets) {
    const response = await fetch(sheet.url, { credentials: 'include' });
    if (!response.ok) throw new Error('Лист не загрузился');
    const picture = await createImageBitmap(await response.blob());
    const canvas = document.createElement('canvas');
    canvas.width = picture.width;
    canvas.height = picture.height;
    const context = canvas.getContext('2d')!;
    context.fillStyle = '#fff';
    context.fillRect(0, 0, canvas.width, canvas.height);
    context.drawImage(picture, 0, 0);
    picture.close();
    const jpeg = await new Promise<Blob>((done, fail) =>
      canvas.toBlob(
        (blob) => (blob ? done(blob) : fail(new Error('Лист не собрался'))),
        'image/jpeg',
        0.92,
      ),
    );
    // У черновика без краёв размер — по картинке.
    const k = endless ? Math.min(0.75, 1190 / canvas.width) : 0;
    ready.push({
      jpeg: new Uint8Array(await jpeg.arrayBuffer()),
      pixels: [canvas.width, canvas.height],
      points: endless
        ? [canvas.width * k, canvas.height * k]
        : [sheet.width * POINT, sheet.height * POINT],
    });
    onStep(ready.length);
  }
  return buildPdf(ready, title);
}
