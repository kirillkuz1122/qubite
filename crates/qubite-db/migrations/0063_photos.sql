-- «Фото» (Этап 4, D-1253): пользовательские альбомы и компактные метаданные поверх файлов Диска.
-- Байты и превью общие с Диском (drive_blobs / storage-agent, дедупликация по SHA-256).
--
-- Откат: старый сервер эти таблицы не читает; удалять их при откате не нужно.

CREATE TABLE photo_albums (
    id            uuid PRIMARY KEY,
    owner_id      uuid NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    title         text NOT NULL CHECK (char_length(title) BETWEEN 1 AND 120),
    cover_item_id uuid REFERENCES drive_items (id) ON DELETE SET NULL,
    created_at    timestamptz NOT NULL DEFAULT now(),
    updated_at    timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX photo_albums_owner_idx ON photo_albums (owner_id, updated_at DESC);

CREATE TABLE photo_album_items (
    album_id uuid NOT NULL REFERENCES photo_albums (id) ON DELETE CASCADE,
    item_id  uuid NOT NULL REFERENCES drive_items (id) ON DELETE CASCADE,
    added_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (album_id, item_id)
);
CREATE INDEX photo_album_items_item_idx ON photo_album_items (item_id);

-- Компактные метаданные снимков: признаки скриншота, места (приватные, не отдаются гостю),
-- перцептивный хеш и резкость с устройства.
CREATE TABLE photo_meta (
    item_id       uuid PRIMARY KEY REFERENCES drive_items (id) ON DELETE CASCADE,
    owner_id      uuid NOT NULL REFERENCES accounts (id) ON DELETE CASCADE,
    place_label   text,
    phash         bigint,
    blur_score    real,
    is_screenshot boolean NOT NULL DEFAULT false,
    camera_model  text,
    updated_at    timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX photo_meta_owner_idx ON photo_meta (owner_id);

-- Быстрая выборка живых фото и видео аккаунта для ленты «Фото».
CREATE INDEX drive_items_media_idx ON drive_items (owner_id, modified_at DESC)
    WHERE kind = 'file' AND trashed_at IS NULL AND (mime LIKE 'image/%' OR mime LIKE 'video/%');
