package com.gzl.aitranslator

import android.content.Context
import android.media.AudioAttributes
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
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
    private val queue = ArrayDeque<String>()
    private var speaking = false
    private var activeUtteranceId: String? = null
    private var appliedLocale: Locale? = null
    private val unsupportedLocales = mutableSetOf<Locale>()
    private val mainHandler = Handler(Looper.getMainLooper())

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            mainHandler.post {
                ready = status == TextToSpeech.SUCCESS
                if (!ready) {
                    queue.clear()
                    return@post
                }
                tts?.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) = Unit

                    override fun onDone(utteranceId: String?) {
                        mainHandler.post { onUtteranceFinished(utteranceId) }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        mainHandler.post { onUtteranceFinished(utteranceId) }
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        mainHandler.post { onUtteranceFinished(utteranceId) }
                    }

                    override fun onStop(utteranceId: String?, interrupted: Boolean) {
                        mainHandler.post { onUtteranceFinished(utteranceId) }
                    }
                })
                pump()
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
        if (flush) {
            queue.clear()
            if (speaking) {
                speaking = false
                activeUtteranceId = null
                tts?.stop()
            }
        }
        queue.addLast(content)
        if (ready) pump()
    }

    /** Speaks one utterance at a time, avoiding engine-level QUEUE_ADD bursts that crackle. */
    private fun pump() {
        if (!ready || muted || speaking) return
        val next = queue.removeFirstOrNull() ?: return
        val engine = tts ?: return
        val id = "reply-${utteranceId++}"
        activeUtteranceId = id
        speaking = true
        applyLocale(engine, next)
        val result = engine.speak(next, TextToSpeech.QUEUE_FLUSH, null, id)
        if (result != TextToSpeech.SUCCESS) {
            speaking = false
            activeUtteranceId = null
        }
    }

    private fun onUtteranceFinished(utteranceId: String?) {
        if (utteranceId != activeUtteranceId) return
        speaking = false
        activeUtteranceId = null
        if (!muted && queue.isNotEmpty()) {
            // A short pause between sentences keeps boundaries clean on engines that click when chained.
            mainHandler.postDelayed({ pump() }, SENTENCE_GAP_MS)
        }
    }

    private fun applyLocale(engine: TextToSpeech, text: String) {
        val desired = if (text.any { it in '\u4e00'..'\u9fff' }) Locale.SIMPLIFIED_CHINESE else Locale.US
        val target = if (desired in unsupportedLocales) Locale.getDefault() else desired
        if (target == appliedLocale) return
        val result = engine.setLanguage(target)
        if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
            unsupportedLocales.add(target)
            val fallback = Locale.getDefault()
            if (fallback != target) engine.setLanguage(fallback)
            appliedLocale = fallback
        } else {
            appliedLocale = target
        }
    }

    fun stop() {
        queue.clear()
        speaking = false
        activeUtteranceId = null
        tts?.stop()
    }

    fun release() {
        queue.clear()
        speaking = false
        activeUtteranceId = null
        mainHandler.removeCallbacksAndMessages(null)
        tts?.stop()
        tts?.shutdown()
        tts = null
        ready = false
    }

    private companion object {
        const val SENTENCE_GAP_MS = 60L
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
