package com.gzl.aitranslator

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Records 16 kHz mono PCM and returns WAV bytes for the model. */
class AudioRecorder(context: Context) {
    private val lock = Any()
    private val pcm = ByteArrayOutputStream()
    private var record: AudioRecord? = null
    private var thread: Thread? = null

    @Volatile
    private var active = false

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (active) return true
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL, ENCODING)
        if (minBuf <= 0) return false
        val r = AudioRecord(
            MediaRecorder.AudioSource.MIC, SAMPLE_RATE, CHANNEL, ENCODING,
            maxOf(minBuf, SAMPLE_RATE)
        )
        if (r.state != AudioRecord.STATE_INITIALIZED) {
            r.release()
            return false
        }
        synchronized(lock) { pcm.reset() }
        active = true
        r.startRecording()
        record = r
        thread = Thread {
            val buf = ByteArray(minBuf)
            while (active) {
                val n = r.read(buf, 0, buf.size)
                if (n > 0) synchronized(lock) { pcm.write(buf, 0, n) }
            }
        }.apply { start() }
        return true
    }

    /** Stops recording and returns WAV bytes, or null if too short. */
    fun stop(): ByteArray? {
        if (!active) return null
        release()
        val data = synchronized(lock) { pcm.toByteArray() }
        return if (data.size < MIN_PCM_BYTES) null else toWav(data)
    }

    fun cancel() {
        release()
        synchronized(lock) { pcm.reset() }
    }

    private fun release() {
        active = false
        record?.let {
            try { it.stop() } catch (_: IllegalStateException) {}
            it.release()
        }
        record = null
        thread?.join(500)
        thread = null
    }

    private fun toWav(pcmData: ByteArray): ByteArray {
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray())
            putInt(36 + pcmData.size)
            put("WAVE".toByteArray())
            put("fmt ".toByteArray())
            putInt(16)
            putShort(1) // PCM
            putShort(1) // mono
            putInt(SAMPLE_RATE)
            putInt(SAMPLE_RATE * BYTES_PER_SAMPLE)
            putShort(BYTES_PER_SAMPLE.toShort())
            putShort(16)
            put("data".toByteArray())
            putInt(pcmData.size)
        }
        return header.array() + pcmData
    }

    companion object {
        const val SAMPLE_RATE = 16000
        private const val CHANNEL = AudioFormat.CHANNEL_IN_MONO
        private const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
        private const val BYTES_PER_SAMPLE = 2
        private const val MIN_PCM_BYTES = SAMPLE_RATE / 10 * BYTES_PER_SAMPLE // 100 ms
    }
}
