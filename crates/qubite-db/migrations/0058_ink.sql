-- «Рисование» (INK-005): тетради и холсты с планшета.
--
-- Объект `ink.notebook` лежит в общем конверте `objects`; здесь — его страницы.
-- Штрихи — сжатый двоичный блок устройства (формат QINK, docs/engineering/INK_FORMAT.md),
-- сервер его не разбирает. Рядом — готовая картинка страницы: её показывает сайт.
-- Исходный PDF — обычное вложение объекта (`attachments`, имя `source.pdf`).
--
-- Откат: старый сервер эти таблицы не читает; удалять их при откате не нужно.

CREATE TABLE ink_notebooks (
    object_id   uuid PRIMARY KEY REFERENCES objects (id) ON DELETE CASCADE,
    -- pages — тетрадь из листов, canvas — черновик без краёв (один лист).
    kind        text NOT NULL CHECK (kind IN ('pages', 'canvas'))
);

CREATE TABLE ink_pages (
    notebook_id  uuid NOT NULL REFERENCES ink_notebooks (object_id) ON DELETE CASCADE,
    page_id      uuid NOT NULL,
    position     double precision NOT NULL,
    width        real NOT NULL CHECK (width > 0 AND width <= 100000),
    height       real NOT NULL CHECK (height > 0 AND height <= 100000),
    paper        text NOT NULL CHECK (paper IN ('blank', 'lines', 'grid', 'dots')),
    -- Номер страницы исходного PDF (с нуля), если лист — страница PDF.
    pdf_page     integer CHECK (pdf_page >= 0),
    revision     bigint NOT NULL DEFAULT 1 CHECK (revision >= 1),
    data         bytea NOT NULL,
    preview      bytea,
    preview_mime text CHECK (preview_mime IN ('image/webp', 'image/png', 'image/jpeg')),
    -- Распознанный на планшете рукописный текст — только для поиска.
    text         text NOT NULL DEFAULT '',
    search       tsvector GENERATED ALWAYS AS (to_tsvector('russian', text)) STORED,
    updated_at   timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (notebook_id, page_id),
    CHECK ((preview IS NULL) = (preview_mime IS NULL))
);

CREATE INDEX ink_pages_search_idx ON ink_pages USING gin (search);

-- Картинки и штрихи уже сжаты: не тратить время на повторное сжатие.
ALTER TABLE ink_pages ALTER COLUMN data SET STORAGE EXTERNAL;
ALTER TABLE ink_pages ALTER COLUMN preview SET STORAGE EXTERNAL;

-- Код модуля теперь есть на сервере; доступ по-прежнему по гранту (owner — сам по себе).
UPDATE modules SET installed = true, readiness = 'beta', title = 'Рисование', version = version + 1
WHERE id = 'ink';
