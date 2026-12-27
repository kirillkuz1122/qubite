//! Превью, дата съёмки и лёгкие копии видео. Делает их отдельная служба `qubite drive-media`:
//! тяжёлая картинка или кривое видео не должны задеть сам сервер.
//!
//! Очередь — столбцы `look` и `light` в `drive_blobs`. Работают программы системы: `vips`
//! (картинки, HEIC), `ffmpeg` и `ffprobe` (видео, звук), `pdftoppm` (первая страница PDF).

use super::Drive;

/// Работать, пока не остановят.
pub async fn serve(
    _pool: &sqlx::PgPool,
    _drive: &Drive,
    _stop: impl Future<Output = ()> + Send + 'static,
) -> anyhow::Result<()> {
    anyhow::bail!("ещё не написано")
}
