package com.gzl.aitranslator

import android.content.Context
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
    private var pending: String? = null

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
            ready = status == TextToSpeech.SUCCESS
            pending?.let { speak(it) }
            pending = null
        }
    }

    fun speak(text: String) {
        if (muted) return
        val content = text.trim()
        if (content.isEmpty()) return
        if (!ready) {
            pending = content
            return
        }
        val chinese = content.any { it in '\u4e00'..'\u9fff' }
        val locale = if (chinese) Locale.SIMPLIFIED_CHINESE else Locale.getDefault()
        val result = tts?.setLanguage(locale)
        if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
            tts?.setLanguage(if (chinese) Locale.getDefault() else Locale.SIMPLIFIED_CHINESE)
        }
        tts?.speak(content, TextToSpeech.QUEUE_FLUSH, null, "reply")
    }

    fun stop() {
        pending = null
        tts?.stop()
    }

    fun release() {
        pending = null
        tts?.stop()
        tts?.shutdown()
        tts = null
        ready = false
    }
}
