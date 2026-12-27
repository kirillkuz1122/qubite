-- «Рисование 2» (INK-007…INK-010): папки, корзина, привязка к делу или проекту, версии
-- листов, места рукописных строк, комментарии, ссылки и доступ другим.
--
-- Откат: старый сервер новых столбцов и таблиц не читает. Листы из корзины он покажет
-- обычными — ничего не пропадёт.

ALTER TABLE ink_notebooks
    -- Папка одной строкой; пусто — без папки.
    ADD COLUMN folder     text NOT NULL DEFAULT '' CHECK (char_length(folder) <= 200),
    ADD COLUMN subject    text NOT NULL DEFAULT '' CHECK (char_length(subject) <= 100),
    -- Дело, проект или событие, к которому относится тетрадь.
    ADD COLUMN target_id  uuid REFERENCES objects (id) ON DELETE SET NULL,
    ADD COLUMN trashed_at timestamptz;

ALTER TABLE ink_pages
    ADD COLUMN trashed_at timestamptz,
    -- Прочитанные строки и где они на листе: [{"t": "текст", "b": [x, y, ширина, высота]}].
    ADD COLUMN lines      jsonb NOT NULL DEFAULT '[]',
    -- Тот же текст без пробелов и с обычными цифрами: так ищутся формулы (`v=v0+at`).
    ADD COLUMN squeezed   text NOT NULL DEFAULT '';

-- Прошлые состояния листа, не чаще раза в десять минут.
CREATE TABLE ink_versions (
    notebook_id  uuid NOT NULL,
    page_id      uuid NOT NULL,
    revision     bigint NOT NULL,
    data         bytea NOT NULL,
    preview      bytea,
    preview_mime text,
    -- Когда лист был таким.
    saved_at     timestamptz NOT NULL,
    kept_at      timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (notebook_id, page_id, revision),
    FOREIGN KEY (notebook_id, page_id) REFERENCES ink_pages (notebook_id, page_id) ON DELETE CASCADE
);
ALTER TABLE ink_versions ALTER COLUMN data SET STORAGE EXTERNAL;
ALTER TABLE ink_versions ALTER COLUMN preview SET STORAGE EXTERNAL;

-- Ссылка на тетрадь. Сам адрес показывается один раз, в базе — хеш.
CREATE TABLE ink_links (
    id            uuid PRIMARY KEY,
    notebook_id   uuid NOT NULL REFERENCES ink_notebooks (object_id) ON DELETE CASCADE,
    token_hash    bytea NOT NULL UNIQUE,
    access        text NOT NULL CHECK (access IN ('view', 'comment', 'edit')),
    password_hash text,
    expires_at    timestamptz,
    created_by    uuid NOT NULL REFERENCES accounts (id),
    created_at    timestamptz NOT NULL DEFAULT now(),
    revoked_at    timestamptz,
    opened        bigint NOT NULL DEFAULT 0
);
CREATE INDEX ink_links_notebook_idx ON ink_links (notebook_id);

-- Кто, кроме хозяина, открыл тетрадь у себя.
CREATE TABLE ink_members (
    notebook_id uuid NOT NULL REFERENCES ink_notebooks (object_id) ON DELETE CASCADE,
    account_id  uuid NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    access      text NOT NULL CHECK (access IN ('view', 'comment', 'edit')),
    link_id     uuid REFERENCES ink_links (id) ON DELETE SET NULL,
    joined_at   timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (notebook_id, account_id)
);
CREATE INDEX ink_members_account_idx ON ink_members (account_id);

-- Комментарий к месту на листе; ответ — с тем же местом и parent_id.
CREATE TABLE ink_comments (
    id          uuid PRIMARY KEY,
    notebook_id uuid NOT NULL REFERENCES ink_notebooks (object_id) ON DELETE CASCADE,
    page_id     uuid NOT NULL,
    parent_id   uuid REFERENCES ink_comments (id) ON DELETE CASCADE,
    x           real NOT NULL,
    y           real NOT NULL,
    -- NULL — гость по ссылке.
    author_id   uuid REFERENCES accounts (id) ON DELETE SET NULL,
    author_name text NOT NULL CHECK (char_length(author_name) BETWEEN 1 AND 60),
    body        text NOT NULL CHECK (char_length(body) BETWEEN 1 AND 2000),
    created_at  timestamptz NOT NULL DEFAULT now(),
    resolved_at timestamptz
);
CREATE INDEX ink_comments_notebook_idx ON ink_comments (notebook_id, created_at);
