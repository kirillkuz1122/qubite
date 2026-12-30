package online.qubiteapp.app.ink.lesson

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.util.Log
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Запись звука с микрофона (16 кГц моно) сразу в два места:
 * 1) в crash-safe файл `.aac` (кадры AAC-LC с ADTS-заголовками — [Sound.copy] потом без перекодирования
 *    собирает из него `.m4a`);
 * 2) в живой коллбек [onPcm] (`FloatArray`, 16 кГц, `[-1, 1]`) для потокового распознавания TinyASR.
 *
 * Запись в файл никогда не ждёт распознавание: [onPcm] обязан быть быстрым (например, класть буфер в ограниченный канал).
 */
class AudioCapturer(
    private val outFile: File,
    private val maxDurationMs: Long,
    private val onPcm: (FloatArray, Long) -> Unit,
    private val onMaxDuration: () -> Unit,
    private val onError: (String) -> Unit,
) {
    private val running = AtomicBoolean(false)
    private var worker: Thread? = null

    @Volatile private var recorder: AudioRecord? = null

    /** Открывает микрофон и кодек синхронно, чтобы сразу узнать, если микрофон занят или нет прав. */
    @SuppressLint("MissingPermission")
    fun start() {
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) throw IOException("Микрофон не поддерживает запись 16 кГц")
        val recBuf = maxOf(minBuf * 2, CHUNK_SAMPLES * 2 * 4)
        val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, recBuf)
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            throw IOException("Микрофон занят или недоступен")
        }

        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, CHUNK_SAMPLES * 2 * 2)
        }
        val codec = try {
            MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }
        } catch (error: Exception) {
            rec.release()
            throw IOException("Не удалось запустить кодек AAC: ${error.message}", error)
        }

        val stream = try {
            BufferedOutputStream(FileOutputStream(outFile), 32 * 1024)
        } catch (error: IOException) {
            codec.release()
            rec.release()
            throw error
        }

        try {
            rec.startRecording()
        } catch (error: Exception) {
            stream.close()
            codec.release()
            rec.release()
            throw IOException("Не удалось начать запись с микрофона", error)
        }

        recorder = rec
        running.set(true)
        worker = Thread({ loop(rec, codec, stream) }, "QubiteLessonAudio").apply {
            priority = Thread.NORM_PRIORITY + 1
            start()
        }
    }

    /** Остановить запись и дождаться, пока последние кадры AAC допишутся на диск. */
    fun stop() {
        running.set(false)
        try { recorder?.stop() } catch (_: IllegalStateException) {}
        val t = worker
        if (t != null && t !== Thread.currentThread()) {
            try { t.join(5_000) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        }
        worker = null
    }

    private fun loop(rec: AudioRecord, codec: MediaCodec, stream: BufferedOutputStream) {
        val pcm = ShortArray(CHUNK_SAMPLES)
        val info = MediaCodec.BufferInfo()
        var totalSamples = 0L
        var lastFlushSamples = 0L
        var hitLimit = false
        try {
            while (running.get()) {
                val read = rec.read(pcm, 0, pcm.size)
                if (read <= 0) {
                    if (read == AudioRecord.ERROR_INVALID_OPERATION || read == AudioRecord.ERROR_BAD_VALUE) {
                        if (running.get()) onError("Микрофон прервал запись")
                        break
                    }
                    continue
                }
                val chunkStartMs = totalSamples * 1_000L / SAMPLE_RATE
                val floats = FloatArray(read) { i -> pcm[i] / 32768f }
                onPcm(floats, chunkStartMs)

                feedEncoder(codec, info, stream, pcm, read, totalSamples, eos = false)
                drainEncoder(codec, info, stream, wait = false)

                totalSamples += read
                if (totalSamples - lastFlushSamples >= SAMPLE_RATE) {
                    stream.flush()
                    lastFlushSamples = totalSamples
                }
                if (totalSamples * 1000L / SAMPLE_RATE >= maxDurationMs) {
                    hitLimit = true
                    running.set(false)
                    break
                }
            }
            // Дожать хвост кодека с EOS.
            feedEncoder(codec, info, stream, pcm, 0, totalSamples, eos = true)
            drainEncoder(codec, info, stream, wait = true)
            stream.flush()
        } catch (error: Exception) {
            Log.e(TAG, "ошибка записи урока", error)
            if (running.get()) onError("Ошибка записи звука: ${error.message}")
        } finally {
            try { stream.close() } catch (_: IOException) {}
            try { codec.stop() } catch (_: Exception) {}
            try { codec.release() } catch (_: Exception) {}
            try { rec.stop() } catch (_: Exception) {}
            try { rec.release() } catch (_: Exception) {}
            recorder = null
        }
        if (hitLimit) onMaxDuration()
    }

    private fun feedEncoder(codec: MediaCodec, info: MediaCodec.BufferInfo, stream: BufferedOutputStream, pcm: ShortArray, count: Int, sampleOffset: Long, eos: Boolean) {
        var sent = 0
        var stalls = 0
        while (sent < count || eos) {
            val idx = codec.dequeueInputBuffer(10_000)
            if (idx < 0) {
                drainEncoder(codec, info, stream, wait = false)
                if ((!running.get() && !eos) || ++stalls > 100) return
                continue
            }
            stalls = 0
            val buf = codec.getInputBuffer(idx) ?: return
            buf.clear()
            if (eos && sent >= count) {
                codec.queueInputBuffer(idx, 0, 0, sampleOffset * 1_000_000L / SAMPLE_RATE, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                return
            }
            val take = minOf(count - sent, buf.remaining() / 2)
            val byteBuf = ByteBuffer.allocate(take * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until take) byteBuf.putShort(pcm[sent + i])
            buf.put(byteBuf.array())
            val ptsUs = (sampleOffset + sent) * 1_000_000L / SAMPLE_RATE
            codec.queueInputBuffer(idx, 0, take * 2, ptsUs, 0)
            sent += take
            if (sent >= count && !eos) return
        }
    }

    private fun drainEncoder(codec: MediaCodec, info: MediaCodec.BufferInfo, stream: BufferedOutputStream, wait: Boolean) {
        var tries = 0
        while (true) {
            val idx = codec.dequeueOutputBuffer(info, if (wait) 10_000L else 0L)
            if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!wait || ++tries > 50) return
                continue
            }
            if (idx < 0) continue
            try {
                val out = codec.getOutputBuffer(idx)
                val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                if (out != null && info.size > 0 && !isConfig) {
                    out.position(info.offset)
                    out.limit(info.offset + info.size)
                    val frame = ByteArray(info.size)
                    out.get(frame)
                    stream.write(Sound.adtsHeader(frame.size, Sound.ADTS_16KHZ, 1))
                    stream.write(frame)
                }
            } finally {
                codec.releaseOutputBuffer(idx, false)
            }
            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return
        }
    }

    companion object {
        private const val TAG = "QubiteLessonAudio"
        const val SAMPLE_RATE = 16_000
        private const val BIT_RATE = 48_000
        /** ~160 мс на один кусок — комфортная задержка для потокового TinyASR. */
        private const val CHUNK_SAMPLES = 2_560
    }
}
