package com.gzl.aitranslator

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val VOICE_TRANSCRIBE_PROMPT = "请把这段语音原样转写为文字，只输出转写内容，不要添加任何解释。"
private const val VOICE_PROMPT = "请理解这段语音并直接回答"

private fun errorText(result: SendResult): String? = when (result) {
    SendResult.NotInitialized -> "错误: 模型未就绪"
    SendResult.Busy -> "模型资源等待中..."
    SendResult.Success -> null
}

data class TerminalMessage(val role: String, val content: String)

@Composable
fun TerminalScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val recorder = remember { AudioRecorder(context) }
    val speaker = remember { TtsSpeaker(context) }
    val messages = remember { mutableStateListOf<TerminalMessage>() }
    var input by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var recording by remember { mutableStateOf(false) }
    var muted by remember { mutableStateOf(true) }
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    DisposableEffect(Unit) {
        onDispose {
            recorder.cancel()
            speaker.release()
        }
    }

    fun submit(label: String, request: suspend (suspend (String) -> Unit) -> SendResult) {
        if (loading) return
        speaker.stop()
        messages.add(TerminalMessage("user", label))
        messages.add(TerminalMessage("model", ""))
        val modelIdx = messages.lastIndex
        loading = true
        scope.launch(Dispatchers.IO) {
            try {
                val result = StringBuilder()
                val sendResult = request { token ->
                    result.append(token)
                    val current = result.toString()
                    withContext(Dispatchers.Main) {
                        messages[modelIdx] = TerminalMessage("model", current)
                    }
                }
                errorText(sendResult)?.let {
                    withContext(Dispatchers.Main) { messages[modelIdx] = TerminalMessage("model", it) }
                }
                if (sendResult == SendResult.Success) {
                    withContext(Dispatchers.Main) { speaker.speak(result.toString()) }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    messages[modelIdx] = TerminalMessage("model", "错误: ${e.message}")
                }
            } finally {
                withContext(Dispatchers.Main) { loading = false }
            }
        }
    }

    fun submitVoice(wav: ByteArray) {
        if (loading) return
        speaker.stop()
        messages.add(TerminalMessage("user", "[语音] 识别中..."))
        val userIdx = messages.lastIndex
        messages.add(TerminalMessage("model", ""))
        val modelIdx = messages.lastIndex
        loading = true
        scope.launch(Dispatchers.IO) {
            try {
                // 1. Transcribe the audio for display only; the answer still uses the original audio.
                val transcript = StringBuilder()
                val transcribeResult = TranslationManager.sendAudioStream(wav, VOICE_TRANSCRIBE_PROMPT) { token ->
                    transcript.append(token)
                    val text = transcript.toString().trim()
                    withContext(Dispatchers.Main) {
                        messages[userIdx] = TerminalMessage("user", if (text.isEmpty()) "[语音]" else "[语音] $text")
                    }
                }
                errorText(transcribeResult)?.let {
                    withContext(Dispatchers.Main) {
                        messages[userIdx] = TerminalMessage("user", "[语音]")
                        messages[modelIdx] = TerminalMessage("model", it)
                    }
                    return@launch
                }

                // 2. Send the same audio again to get the actual reply.
                val answer = StringBuilder()
                val answerResult = TranslationManager.sendAudioStream(wav, VOICE_PROMPT) { token ->
                    answer.append(token)
                    val current = answer.toString()
                    withContext(Dispatchers.Main) {
                        messages[modelIdx] = TerminalMessage("model", current)
                    }
                }
                errorText(answerResult)?.let {
                    withContext(Dispatchers.Main) { messages[modelIdx] = TerminalMessage("model", it) }
                }
                if (answerResult == SendResult.Success) {
                    withContext(Dispatchers.Main) { speaker.speak(answer.toString()) }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    messages[modelIdx] = TerminalMessage("model", "错误: ${e.message}")
                }
            } finally {
                withContext(Dispatchers.Main) { loading = false }
            }
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            recording = recorder.start()
            if (!recording) messages.add(TerminalMessage("model", "无法启动录音"))
        }
    }

    fun toggleRecording() {
        if (loading) return
        speaker.stop()
        if (recording) {
            recording = false
            scope.launch(Dispatchers.IO) {
                val wav = recorder.stop()
                withContext(Dispatchers.Main) {
                    if (wav != null) {
                        submitVoice(wav)
                    } else {
                        messages.add(TerminalMessage("model", "录音太短或失败"))
                    }
                }
            }
        } else if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            recording = recorder.start()
            if (!recording) messages.add(TerminalMessage("model", "无法启动录音"))
        } else {
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    val bgColor = Color(0xFF1E1E1E)
    val promptColor = Color(0xFF00FF00)
    val responseColor = Color(0xFFFFFFFF)
    val inputBg = Color(0xFF2D2D2D)

    Column(modifier = Modifier.fillMaxSize().background(bgColor)) {
        Row(
            modifier = Modifier.fillMaxWidth().background(Color(0xFF333333)).padding(horizontal = 8.dp, vertical = 4.dp)
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "返回",
                    tint = Color.White
                )
            }
            Text(
                "命令行翻译",
                color = Color.White,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(start = 8.dp).align(androidx.compose.ui.Alignment.CenterVertically)
            )
            Spacer(Modifier.weight(1f))
            IconButton(
                onClick = {
                    muted = !muted
                    speaker.muted = muted
                }
            ) {
                Icon(
                    if (muted) Icons.Filled.VolumeOff else Icons.Filled.VolumeUp,
                    contentDescription = if (muted) "开启朗读" else "静音",
                    tint = Color.White
                )
            }
        }

        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            state = listState
        ) {
            items(messages) { msg ->
                if (msg.role == "user") {
                    Text(
                        ">>> ${msg.content}",
                        color = promptColor,
                        style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 14.sp),
                        modifier = Modifier.padding(vertical = 4.dp)
                    )
                } else {
                    Text(
                        msg.content,
                        color = responseColor,
                        style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 14.sp),
                        modifier = Modifier.padding(vertical = 4.dp)
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth().background(inputBg).padding(horizontal = 12.dp, vertical = 8.dp)
        ) {
            BasicTextField(
                value = input,
                onValueChange = { input = it },
                enabled = !loading && !recording,
                textStyle = TextStyle(
                    color = promptColor,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 14.sp
                ),
                modifier = Modifier.weight(1f).padding(8.dp),
                decorationBox = { inner ->
                    Box {
                        if (input.isEmpty()) {
                            Text(
                                if (recording) "录音中，点击停止..." else ">>> 输入要翻译的文字...",
                                color = Color.Gray,
                                style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 14.sp)
                            )
                        }
                        inner()
                    }
                }
            )
            Spacer(Modifier.width(8.dp))
            IconButton(onClick = { toggleRecording() }, enabled = !loading) {
                Icon(
                    if (recording) Icons.Filled.Stop else Icons.Filled.Mic,
                    contentDescription = if (recording) "停止录音" else "语音输入",
                    tint = if (recording) Color(0xFFEF5350) else MaterialTheme.colorScheme.primary
                )
            }
            Button(
                onClick = {
                    val text = input.trim()
                    if (text.isBlank() || loading) return@Button
                    input = ""
                    submit(text) { cb -> TranslationManager.sendMessageStream(text, cb) }
                },
                enabled = !loading && !recording
            ) {
                Text(if (loading) "..." else "发送")
            }
        }
    }
}
