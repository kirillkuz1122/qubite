-- Копия телефона на Диске: переиспользование такого же файла без дублей (`same`)
-- и обновление изменившегося файла на месте с сохранением старого в корзине (`replaces`).
ALTER TABLE drive_uploads
    ADD COLUMN same boolean NOT NULL DEFAULT false,
    ADD COLUMN replaces uuid REFERENCES drive_items(id) ON DELETE SET NULL;
