package online.qubiteapp.app.ink.lesson

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Звук без перекодирования: из потока — в файл, из файла — кусок, а также декодирование в 16 кГц float для TinyASR. */
object Sound {
    /** Индекс частоты 16 000 Гц в таблице ADTS (ISO/IEC 14496-3). */
    const val ADTS_16KHZ = 8
    const val TARGET_RATE = 16_000

    /**
     * 7-байтный ADTS-заголовок для одного кадра AAC-LC без CRC.
     * [sampleRateIndex]: 8 = 16 кГц, 4 = 44.1 кГц, 3 = 48 кГц.
     */
    fun adtsHeader(payloadBytes: Int, sampleRateIndex: Int = ADTS_16KHZ, channels: Int = 1): ByteArray {
        val len = payloadBytes + 7
        val profile = 1 // AAC-LC (objectType 2 - 1)
        return byteArrayOf(
            0xFF.toByte(),
            0xF1.toByte(), // MPEG-4, layer 0, protection_absent = 1
            ((profile shl 6) or ((sampleRateIndex and 0x0F) shl 2) or ((channels shr 2) and 1)).toByte(),
            (((channels and 3) shl 6) or ((len shr 11) and 3)).toByte(),
            ((len shr 3) and 0xFF).toByte(),
            (((len and 7) shl 5) or 0x1F).toByte(),
            0xFC.toByte(),
        )
    }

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

    /**
     * Декодировать аудиофайл (`.m4a` / `.aac` / `.mp3` / `.ogg`) потоком в 16 кГц моно float (`[-1, 1]`)
     * с линейным ресемплингом для офлайн-распознавания в TinyASR.
     */
    fun decodeTo16kFloat(source: File, onChunk: (FloatArray, Float) -> Unit) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(source.path)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw IOException("В записи нет звука")
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: throw IOException("Неизвестный формат звука")
            var srcRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION).coerceAtLeast(1L) else 1L

            codec = MediaCodec.createDecoderByType(mime).apply {
                configure(format, null, null, 0)
                start()
            }
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var phase = 0.0
            var prevSample = 0f
            var hasPrev = false

            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)!!
                        val size = extractor.readSampleData(buf, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = codec.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) srcRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                    }
                    outIdx >= 0 -> {
                        try {
                            val buf = codec.getOutputBuffer(outIdx)
                            if (buf != null && info.size > 0) {
                                buf.position(info.offset)
                                buf.limit(info.offset + info.size)
                                val bytes = ByteArray(info.size)
                                buf.get(bytes)
                                val shorts = ShortArray(bytes.size / 2)
                                ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(shorts)
                                val frames = shorts.size / channels
                                if (frames > 0) {
                                    val mono = FloatArray(frames) { f ->
                                        var sum = 0f
                                        for (c in 0 until channels) sum += shorts[f * channels + c] / 32768f
                                        sum / channels
                                    }
                                    val resampled = if (srcRate == TARGET_RATE) mono else {
                                        val step = srcRate.toDouble() / TARGET_RATE.toDouble()
                                        val out = ArrayList<Float>((frames / step).toInt() + 2)
                                        var pos = phase
                                        if (hasPrev) {
                                            while (pos < 0.0) {
                                                val t = (pos + 1.0).toFloat().coerceIn(0f, 1f)
                                                out += prevSample + (mono[0] - prevSample) * t
                                                pos += step
                                            }
                                        }
                                        while (pos < frames - 1) {
                                            val idx = pos.toInt()
                                            val frac = (pos - idx).toFloat()
                                            out += mono[idx] + (mono[idx + 1] - mono[idx]) * frac
                                            pos += step
                                        }
                                        phase = pos - frames
                                        prevSample = mono[frames - 1]
                                        hasPrev = true
                                        out.toFloatArray()
                                    }
                                    if (resampled.isNotEmpty()) {
                                        val progress = (info.presentationTimeUs.toFloat() / durationUs.toFloat()).coerceIn(0f, 1f)
                                        onChunk(resampled, progress)
                                    }
                                }
                            }
                        } finally {
                            codec.releaseOutputBuffer(outIdx, false)
                        }
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                    }
                }
            }
        } catch (error: IllegalStateException) {
            throw IOException("Не удалось декодировать запись", error)
        } finally {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            extractor.release()
        }
    }
}
