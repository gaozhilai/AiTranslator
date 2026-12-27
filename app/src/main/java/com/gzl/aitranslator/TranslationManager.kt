package com.gzl.aitranslator

import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.LogSeverity
import kotlinx.coroutines.sync.Mutex

enum class SendResult { Success, Busy, NotInitialized }

object TranslationManager {
    private var engine: Engine? = null
    private val mutex = Mutex()

    @Volatile
    var isInitialized = false
        private set

    @Volatile
    var isBusy = false
        private set

    suspend fun initialize(modelPath: String) {
        if (isInitialized) return
        Engine.setNativeMinLogSeverity(LogSeverity.ERROR)
        val engineConfig = EngineConfig(
            modelPath = modelPath,
            audioBackend = Backend.CPU(),
            visionBackend = Backend.CPU()
        )
        engine = Engine(engineConfig)
        engine!!.initialize()
        isInitialized = true
    }

    suspend fun sendMessageStream(message: String, onToken: suspend (String) -> Unit): SendResult =
        send(Contents.of(message), onToken)

    /** Sends a WAV recording directly to the model as audio content. */
    suspend fun sendAudioStream(
        audioWav: ByteArray,
        instruction: String,
        onToken: suspend (String) -> Unit
    ): SendResult = send(
        Contents.of(Content.AudioBytes(audioWav), Content.Text(instruction)),
        onToken
    )

    /** Sends an image (JPEG/PNG bytes) with a text instruction to the model. */
    suspend fun sendImageStream(
        imageBytes: ByteArray,
        instruction: String,
        onToken: suspend (String) -> Unit
    ): SendResult = send(
        Contents.of(Content.ImageBytes(imageBytes), Content.Text(instruction)),
        onToken
    )

    private suspend fun send(contents: Contents, onToken: suspend (String) -> Unit): SendResult {
        if (!isInitialized) return SendResult.NotInitialized
        if (!mutex.tryLock()) return SendResult.Busy
        try {
            isBusy = true
            val conv = engine!!.createConversation()
            try {
                conv.sendMessageStream(contents).collect { msg ->
                    val text = msg.contents.contents
                        .filterIsInstance<Content.Text>()
                        .joinToString("") { it.text }
                    onToken(text)
                }
            } finally {
                conv.close()
            }
            return SendResult.Success
        } finally {
            isBusy = false
            mutex.unlock()
        }
    }

    fun close() {
        engine?.close()
        engine = null
        isInitialized = false
    }
}
