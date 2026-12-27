package online.qubiteapp.app.ink.lesson

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

/** Звук без перекодирования: из потока — в файл, из файла — кусок. Кадры AAC просто переносятся, поэтому быстро и без потерь. */
object Sound {
    /**
     * Перенести кадры с [from] по [to] мкс в новый m4a. Поток записи (`.aac`) переживает внезапное закрытие, но мотать его нельзя —
     * поэтому после урока он становится обычным файлом. Возвращает длину, мс.
     */
    fun copy(source: File, target: File, from: Long = 0, to: Long = Long.MAX_VALUE): Long {
        val input = MediaExtractor(); var output: MediaMuxer? = null; var last = 0L; var first = -1L
        try {
            input.setDataSource(source.path)
            val track = (0 until input.trackCount).firstOrNull { input.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true } ?: throw IOException("В записи нет звука")
            input.selectTrack(track)
            val muxer = MediaMuxer(target.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).also { output = it }
            val out = muxer.addTrack(input.getTrackFormat(track)); muxer.start()
            if (from > 0) input.seekTo(from, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            val buffer = ByteBuffer.allocate(256 * 1024); val info = MediaCodec.BufferInfo()
            while (true) {
                val size = input.readSampleData(buffer, 0); val time = input.sampleTime
                if (size < 0 || time > to) break
                if (time >= from) {
                    if (first < 0) first = time
                    last = time - first
                    info.set(0, size, last, MediaCodec.BUFFER_FLAG_KEY_FRAME)
                    muxer.writeSampleData(out, buffer, info)
                }
                if (!input.advance()) break
            }
            if (first < 0) throw IOException("Запись пустая")
            muxer.stop()
            return last / 1_000
        } catch (error: IllegalStateException) { target.delete(); throw IOException("Запись не читается", error) }
        catch (error: IllegalArgumentException) { target.delete(); throw IOException("Запись не читается", error) }
        catch (error: IOException) { target.delete(); throw error }
        finally { input.release(); try { output?.release() } catch (_: IllegalStateException) {} }
    }
}
