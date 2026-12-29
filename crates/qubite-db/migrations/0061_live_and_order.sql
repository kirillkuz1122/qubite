-- Живые уведомления по WebSocket, общий порядок списков (Shelf) и ИИ-разбор тетрадей (Tidy).
--
-- Откат: старый сервер новых таблиц не читает; триггер `qubite_changes` на `notifications`
-- лишь будит уже существующий слушатель синхронизации.

-- Новое или прочитанное уведомление сразу будит `/api/v1/sync/ws`:
-- приложение на телефоне и открытые вкладки узнают о нём без ожидания опроса.
CREATE FUNCTION qubite_notify_account_change() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    PERFORM pg_notify('qubite_changes', NEW.account_id::text);
    RETURN NULL;
END;
$$;

CREATE TRIGGER notifications_notify_change
    AFTER INSERT OR UPDATE ON notifications
    FOR EACH ROW EXECUTE FUNCTION qubite_notify_account_change();

-- Общий порядок списков между устройствами (`GET/PUT /api/v1/shelf/{section}`).
-- Побеждает последнее изменение по `updated_at`.
CREATE TABLE shelf_layouts (
    account_id uuid NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    section    text NOT NULL CHECK (section IN ('ink', 'drive', 'docs', 'planner', 'inbox')),
    item_order jsonb NOT NULL DEFAULT '[]'::jsonb CHECK (jsonb_typeof(item_order) = 'array'),
    pinned     jsonb NOT NULL DEFAULT '[]'::jsonb CHECK (jsonb_typeof(pinned) = 'array'),
    folders    jsonb NOT NULL DEFAULT '[]'::jsonb CHECK (jsonb_typeof(folders) = 'array'),
    updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (account_id, section)
);

CREATE TRIGGER shelf_layouts_notify_change
    AFTER INSERT OR UPDATE ON shelf_layouts
    FOR EACH ROW EXECUTE FUNCTION qubite_notify_account_change();

-- Настройки «Навести порядок» в рисунках: что делать сам, что спросить, что не трогать.
CREATE TABLE ink_tidy_settings (
    account_id uuid PRIMARY KEY REFERENCES accounts (id) ON DELETE CASCADE,
    titles     text NOT NULL DEFAULT 'auto' CHECK (titles IN ('auto', 'ask', 'off')),
    folders    text NOT NULL DEFAULT 'ask' CHECK (folders IN ('auto', 'ask', 'off')),
    empties    text NOT NULL DEFAULT 'ask' CHECK (empties IN ('auto', 'ask', 'off')),
    when_done  boolean NOT NULL DEFAULT true,
    updated_at timestamptz NOT NULL DEFAULT now()
);

-- Последняя просмотренная версия тетради, чтобы не гонять ИИ повторно без правок.
CREATE TABLE ink_tidy_seen (
    account_id  uuid NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    notebook_id uuid NOT NULL REFERENCES ink_notebooks (object_id) ON DELETE CASCADE,
    revision    bigint NOT NULL,
    checked_at  timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (account_id, notebook_id)
);

-- Предложения «Навести порядок», ожидающие решения человека.
CREATE TABLE ink_tidy_items (
    id          uuid PRIMARY KEY,
    account_id  uuid NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    notebook_id uuid NOT NULL REFERENCES ink_notebooks (object_id) ON DELETE CASCADE,
    kind        text NOT NULL CHECK (kind IN ('title', 'folder', 'trash')),
    from_value  text NOT NULL DEFAULT '',
    to_value    text NOT NULL DEFAULT '',
    why         text NOT NULL DEFAULT '' CHECK (char_length(why) <= 500),
    revision    bigint NOT NULL,
    created_at  timestamptz NOT NULL DEFAULT now(),
    UNIQUE (account_id, notebook_id, kind)
);
CREATE INDEX ink_tidy_items_account_idx ON ink_tidy_items (account_id, created_at DESC);

-- Отказы «больше не предлагать» для конкретной тетради и вида действия.
CREATE TABLE ink_tidy_skips (
    account_id  uuid NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    notebook_id uuid NOT NULL REFERENCES ink_notebooks (object_id) ON DELETE CASCADE,
    kind        text NOT NULL CHECK (kind IN ('title', 'folder', 'trash')),
    revision    bigint NOT NULL,
    skipped_at  timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (account_id, notebook_id, kind)
);

-- Пакеты применённого разбора: по ним работает «Вернуть всё» (`POST /api/v1/ink/tidy/undo`).
CREATE TABLE ink_tidy_batches (
    batch_id    uuid PRIMARY KEY,
    account_id  uuid NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    agent_batch uuid,
    reverted_at timestamptz,
    created_at  timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX ink_tidy_batches_account_idx ON ink_tidy_batches (account_id, created_at DESC);

CREATE TABLE ink_tidy_batch_steps (
    id           bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    batch_id     uuid NOT NULL REFERENCES ink_tidy_batches (batch_id) ON DELETE CASCADE,
    notebook_id  uuid NOT NULL REFERENCES ink_notebooks (object_id) ON DELETE CASCADE,
    kind         text NOT NULL CHECK (kind IN ('title', 'folder', 'trash')),
    from_value   text NOT NULL DEFAULT '',
    to_value     text NOT NULL DEFAULT '',
    before_trash timestamptz
);
CREATE INDEX ink_tidy_batch_steps_batch_idx ON ink_tidy_batch_steps (batch_id);
