-- «Диск» (DRIVE-001): папки и файлы, их содержимое по хешу, загрузка кусками, превью и ссылки.
--
-- Сами байты лежат не здесь, а в хранилище (docs/engineering/DRIVE.md); `drive_blobs` помнит,
-- что в нём есть. Файл Диска — не объект `objects`: их десятки тысяч, и общий поиск, связи
-- и обмен с устройствами они бы только засорили.
--
-- Откат: старый сервер эти таблицы не читает; удалять их при откате не нужно.

INSERT INTO modules (id, title, installed, readiness) VALUES ('drive', 'Диск', true, 'beta');

-- Имена по-русски и с числами по величине: «фото 2» раньше «фото 10», регистр не важен.
CREATE COLLATION drive_names (provider = icu, locale = 'ru-u-kn');

-- Содержимое. Один и тот же файл хранится один раз, сколько бы раз его ни положили.
-- Счётчика ссылок нет: содержимое не нужно, когда на него не смотрит ни одна строка
-- drive_items, и удалить его раньше не даст внешний ключ.
CREATE TABLE drive_blobs (
    sha256       bytea PRIMARY KEY CHECK (octet_length(sha256) = 32),
    size         bigint NOT NULL CHECK (size >= 0),
    created_at   timestamptz NOT NULL DEFAULT now(),
    -- Разбор: wait — в очереди, work — идёт, done — готов, none — разбирать нечего, error — не вышел.
    look         text NOT NULL DEFAULT 'wait' CHECK (look IN ('wait', 'work', 'done', 'none', 'error')),
    look_tries   smallint NOT NULL DEFAULT 0,
    -- До этого времени работу держит служба превью; прошло — её возьмут снова.
    look_until   timestamptz,
    look_error   text,
    -- Какие производные уже лежат в хранилище.
    small        boolean NOT NULL DEFAULT false,
    large        boolean NOT NULL DEFAULT false,
    -- Лёгкая копия видео: none — не нужна, wait — готовится, done — есть, error — не вышла.
    light        text NOT NULL DEFAULT 'none' CHECK (light IN ('none', 'wait', 'done', 'error')),
    width        integer CHECK (width > 0),
    height       integer CHECK (height > 0),
    duration_ms  bigint CHECK (duration_ms >= 0),
    -- Когда и где снято (EXIF или метаданные видео).
    taken_at     timestamptz,
    lat          double precision,
    lon          double precision
);
CREATE INDEX drive_blobs_look_idx ON drive_blobs (created_at) WHERE look IN ('wait', 'work');
CREATE INDEX drive_blobs_light_idx ON drive_blobs (created_at) WHERE light = 'wait';

CREATE TABLE drive_items (
    id           uuid PRIMARY KEY,
    owner_id     uuid NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    -- Папка, в которой лежит; NULL — корень Диска.
    parent_id    uuid REFERENCES drive_items (id) ON DELETE CASCADE,
    kind         text NOT NULL CHECK (kind IN ('folder', 'file')),
    name         text NOT NULL CHECK (char_length(name) BETWEEN 1 AND 255 AND name !~ '[/[:cntrl:]]'
                     AND name NOT IN ('.', '..')),
    sha256       bytea REFERENCES drive_blobs (sha256),
    size         bigint NOT NULL DEFAULT 0 CHECK (size >= 0),
    mime         text NOT NULL DEFAULT '',
    starred      boolean NOT NULL DEFAULT false,
    -- Дата самого файла (на компьютере или телефоне), а не загрузки.
    modified_at  timestamptz NOT NULL DEFAULT now(),
    created_at   timestamptz NOT NULL DEFAULT now(),
    updated_at   timestamptz NOT NULL DEFAULT now(),
    trashed_at   timestamptz,
    -- Что именно удалили руками: у содержимого удалённой папки — её id, у неё самой — свой.
    trashed_with uuid,
    CHECK ((kind = 'file') = (sha256 IS NOT NULL)),
    CHECK ((trashed_at IS NULL) = (trashed_with IS NULL)),
    CHECK (parent_id IS DISTINCT FROM id)
);
-- В одной папке нет двух живых тёзок; в корзине их сколько угодно.
CREATE UNIQUE INDEX drive_items_name_idx ON drive_items (owner_id, parent_id, name)
    NULLS NOT DISTINCT WHERE trashed_at IS NULL;
CREATE INDEX drive_items_parent_idx ON drive_items (parent_id);
CREATE INDEX drive_items_sha_idx ON drive_items (sha256);
CREATE INDEX drive_items_recent_idx ON drive_items (owner_id, created_at DESC) WHERE kind = 'file';
CREATE INDEX drive_items_trash_idx ON drive_items (trashed_with) WHERE trashed_at IS NOT NULL;

-- Загрузка кусками. Сколько байт уже лежит, знает хранилище; `received` — для списка.
CREATE TABLE drive_uploads (
    id           uuid PRIMARY KEY,
    owner_id     uuid NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    -- Папку успели удалить насовсем (сработает внешний ключ) или убрать в корзину
    -- (это проверяют add_file и folder_at) — файл ляжет в корень.
    parent_id    uuid REFERENCES drive_items (id) ON DELETE SET NULL,
    name         text NOT NULL,
    size         bigint NOT NULL CHECK (size >= 0),
    -- Что обещало устройство; не сошлось — загрузка не принята.
    sha256       bytea CHECK (octet_length(sha256) = 32),
    modified_at  timestamptz NOT NULL,
    received     bigint NOT NULL DEFAULT 0,
    state        text NOT NULL DEFAULT 'uploading'
                     CHECK (state IN ('uploading', 'checking', 'done', 'failed')),
    message      text,
    item_id      uuid REFERENCES drive_items (id) ON DELETE SET NULL,
    created_at   timestamptz NOT NULL DEFAULT now(),
    touched_at   timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX drive_uploads_owner_idx ON drive_uploads (owner_id, created_at);

-- Ссылка на файл или папку. Адрес хранится как есть: хозяин может скопировать его ещё раз.
CREATE TABLE drive_links (
    id            uuid PRIMARY KEY,
    item_id       uuid NOT NULL REFERENCES drive_items (id) ON DELETE CASCADE,
    token         text NOT NULL UNIQUE,
    password_hash text,
    expires_at    timestamptz,
    created_by    uuid NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    created_at    timestamptz NOT NULL DEFAULT now(),
    revoked_at    timestamptz,
    opened        bigint NOT NULL DEFAULT 0,
    downloads     bigint NOT NULL DEFAULT 0,
    -- Когда по ней приходили в последний раз.
    used_at       timestamptz
);
CREATE INDEX drive_links_item_idx ON drive_links (item_id);
