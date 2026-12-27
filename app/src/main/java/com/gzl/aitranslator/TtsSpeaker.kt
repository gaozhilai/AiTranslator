package com.gzl.aitranslator

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import java.util.Locale

/** Speaks reply text using the system TextToSpeech engine. */
class TtsSpeaker(context: Context) {
    var muted: Boolean = true
        set(value) {
            field = value
            if (value) stop()
        }

    private var tts: TextToSpeech? = null
    private var ready = false
    private var utteranceId = 0
    private val pending = ArrayDeque<String>()
    private val mainHandler = Handler(Looper.getMainLooper())

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            mainHandler.post {
                ready = status == TextToSpeech.SUCCESS
                if (ready) {
                    val queued = pending.toList()
                    pending.clear()
                    queued.forEachIndexed { index, text -> enqueue(text, flush = index == 0) }
                } else {
                    pending.clear()
                }
            }
        }
    }

    /**
     * Speaks [text]. When [flush] is true any current utterance and queued speech is dropped first;
     * otherwise the text is queued after what is already being spoken.
     */
    fun speak(text: String, flush: Boolean = true) {
        if (muted) return
        val content = cleanForSpeech(text)
        if (content.isEmpty()) return
        if (!ready) {
            pending.addLast(content)
            return
        }
        enqueue(content, flush)
    }

    private fun enqueue(content: String, flush: Boolean) {
        val chinese = content.any { it in '\u4e00'..'\u9fff' }
        val locale = if (chinese) Locale.SIMPLIFIED_CHINESE else Locale.getDefault()
        val result = tts?.setLanguage(locale)
        if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
            tts?.setLanguage(if (chinese) Locale.getDefault() else Locale.SIMPLIFIED_CHINESE)
        }
        tts?.speak(
            content,
            if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD,
            null,
            "reply-${utteranceId++}"
        )
    }

    fun stop() {
        pending.clear()
        tts?.stop()
    }

    fun release() {
        pending.clear()
        mainHandler.removeCallbacksAndMessages(null)
        tts?.stop()
        tts?.shutdown()
        tts = null
        ready = false
    }
}

/** Removes markdown formatting characters that should not be read aloud. */
private fun cleanForSpeech(text: String): String =
    text.replace(Regex("[`*#]+"), "")
        .replace(Regex("\\s+"), " ")
        .trim()

/**
 * Buffers streamed model tokens and hands each finished sentence to [TtsSpeaker] as soon as it
 * is complete, so speech starts while the model is still generating the rest of the reply.
 * All methods must be called from the main thread.
 */
class StreamingSpeaker(private val speaker: TtsSpeaker) {
    private val buffer = StringBuilder()
    private var started = false

    fun onToken(token: String) {
        for (ch in token) {
            // A '.' only ends a sentence when what follows is whitespace (not a decimal like 3.14).
            if (ch.isWhitespace() && endsWithSentencePeriod()) {
                emitCurrent()
            }
            buffer.append(ch)
            when {
                ch in SENTENCE_STOPS || ch == '\n' -> emitCurrent()
                buffer.length >= MAX_UTTERANCE_LENGTH -> cutLongBuffer()
            }
        }
    }

    fun flush() {
        if (buffer.isNotEmpty()) emitCurrent()
    }

    private fun endsWithSentencePeriod(): Boolean {
        val len = buffer.length
        if (len < 2 || buffer[len - 1] != '.') return false
        val prev = buffer[len - 2]
        return prev != '.' && !prev.isDigit()
    }

    private fun cutLongBuffer() {
        val text = buffer.toString()
        for (i in text.length - 1 downTo text.length / 2) {
            if (text[i] in SOFT_BREAKS || text[i].isWhitespace()) {
                val head = text.substring(0, i + 1)
                buffer.delete(0, i + 1)
                speakSegment(head)
                return
            }
        }
        emitCurrent()
    }

    private fun emitCurrent() {
        val segment = buffer.toString()
        buffer.setLength(0)
        speakSegment(segment)
    }

    private fun speakSegment(raw: String) {
        val segment = raw.trim()
        if (segment.isEmpty() || segment.none { it.isLetterOrDigit() }) return
        speaker.speak(segment, flush = !started)
        started = true
    }

    private companion object {
        const val MAX_UTTERANCE_LENGTH = 80
        val SENTENCE_STOPS = charArrayOf('。', '！', '？', '；', '!', '?', ';')
        val SOFT_BREAKS = charArrayOf('，', ',', '、', '：', ':')
    }
}
