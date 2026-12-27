package com.gzl.aitranslator

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.PhotoCamera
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.max

private const val VOICE_TRANSCRIBE_PROMPT = "请把这段语音原样转写为文字，只输出转写内容，不要添加任何解释。"
private const val VOICE_PROMPT = "请理解这段语音并直接回答"
private const val MAX_IMAGE_DIMENSION = 1280

private data class PhotoAttachment(val bitmap: Bitmap, val jpegBytes: ByteArray)

/** Decodes a captured photo, applies EXIF rotation, downscales it and re-encodes as JPEG. */
private fun loadPhotoAttachment(file: File): PhotoAttachment? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sampleSize = 1
    while (max(bounds.outWidth, bounds.outHeight) / (sampleSize * 2) >= MAX_IMAGE_DIMENSION) {
        sampleSize *= 2
    }
    val decoded = BitmapFactory.decodeFile(
        file.absolutePath,
        BitmapFactory.Options().apply { inSampleSize = sampleSize }
    ) ?: return null
    val orientation = runCatching {
        ExifInterface(file.absolutePath).getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_NORMAL
        )
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
    val matrix = Matrix().apply {
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { postRotate(90f); postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_TRANSVERSE -> { postRotate(270f); postScale(-1f, 1f) }
        }
    }
    val oriented = if (matrix.isIdentity) decoded else
        Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
    val longest = max(oriented.width, oriented.height)
    val bitmap = if (longest > MAX_IMAGE_DIMENSION) {
        val scale = MAX_IMAGE_DIMENSION.toFloat() / longest
        Bitmap.createScaledBitmap(
            oriented,
            (oriented.width * scale).toInt().coerceAtLeast(1),
            (oriented.height * scale).toInt().coerceAtLeast(1),
            true
        )
    } else {
        oriented
    }
    val out = ByteArrayOutputStream()
    bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)
    return PhotoAttachment(bitmap, out.toByteArray())
}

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
    var photo by remember { mutableStateOf<PhotoAttachment?>(null) }
    var cameraFile by remember { mutableStateOf<File?>(null) }
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    DisposableEffect(Unit) {
        onDispose {
            recorder.cancel()
            speaker.release()
        }
    }

    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { success ->
        val file = cameraFile
        if (!success || file == null || file.length() <= 0) return@rememberLauncherForActivityResult
        scope.launch(Dispatchers.IO) {
            val attachment = runCatching { loadPhotoAttachment(file) }.getOrNull()
            withContext(Dispatchers.Main) {
                if (attachment != null) {
                    photo = attachment
                } else {
                    messages.add(TerminalMessage("model", "无法读取照片"))
                }
            }
        }
    }

    fun takePhoto() {
        val file = File(context.cacheDir, "camera/capture.jpg").apply { parentFile?.mkdirs() }
        cameraFile = file
        try {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            cameraLauncher.launch(uri)
        } catch (e: Exception) {
            messages.add(TerminalMessage("model", "无法打开相机: ${e.message}"))
        }
    }

    fun submit(label: String, request: suspend (suspend (String) -> Unit) -> SendResult) {
        if (loading) return
        speaker.stop()
        val streamingSpeaker = StreamingSpeaker(speaker)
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
                        streamingSpeaker.onToken(token)
                    }
                }
                errorText(sendResult)?.let {
                    withContext(Dispatchers.Main) { messages[modelIdx] = TerminalMessage("model", it) }
                }
                if (sendResult == SendResult.Success) {
                    withContext(Dispatchers.Main) { streamingSpeaker.flush() }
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
                val streamingSpeaker = StreamingSpeaker(speaker)
                val answer = StringBuilder()
                val answerResult = TranslationManager.sendAudioStream(wav, VOICE_PROMPT) { token ->
                    answer.append(token)
                    val current = answer.toString()
                    withContext(Dispatchers.Main) {
                        messages[modelIdx] = TerminalMessage("model", current)
                        streamingSpeaker.onToken(token)
                    }
                }
                errorText(answerResult)?.let {
                    withContext(Dispatchers.Main) { messages[modelIdx] = TerminalMessage("model", it) }
                }
                if (answerResult == SendResult.Success) {
                    withContext(Dispatchers.Main) { streamingSpeaker.flush() }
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

    fun submitImageVoice(image: PhotoAttachment, wav: ByteArray) {
        if (loading) return
        speaker.stop()
        messages.add(TerminalMessage("user", "[图片][语音] 识别中..."))
        val userIdx = messages.lastIndex
        messages.add(TerminalMessage("model", ""))
        val modelIdx = messages.lastIndex
        loading = true
        scope.launch(Dispatchers.IO) {
            try {
                // 1. Transcribe the spoken question so the user sees it and the image prompt is text.
                val transcript = StringBuilder()
                val transcribeResult = TranslationManager.sendAudioStream(wav, VOICE_TRANSCRIBE_PROMPT) { token ->
                    transcript.append(token)
                    val text = transcript.toString().trim()
                    withContext(Dispatchers.Main) {
                        messages[userIdx] = TerminalMessage(
                            "user",
                            if (text.isEmpty()) "[图片][语音]" else "[图片][语音] $text"
                        )
                    }
                }
                errorText(transcribeResult)?.let {
                    withContext(Dispatchers.Main) {
                        messages[userIdx] = TerminalMessage("user", "[图片][语音]")
                        messages[modelIdx] = TerminalMessage("model", it)
                    }
                    return@launch
                }

                // 2. Ask the model about the attached photo using the transcribed question.
                val question = transcript.toString().trim().ifBlank { "请描述这张图片的内容" }
                val streamingSpeaker = StreamingSpeaker(speaker)
                val answer = StringBuilder()
                val answerResult = TranslationManager.sendImageStream(image.jpegBytes, question) { token ->
                    answer.append(token)
                    val current = answer.toString()
                    withContext(Dispatchers.Main) {
                        messages[modelIdx] = TerminalMessage("model", current)
                        streamingSpeaker.onToken(token)
                    }
                }
                errorText(answerResult)?.let {
                    withContext(Dispatchers.Main) { messages[modelIdx] = TerminalMessage("model", it) }
                }
                if (answerResult == SendResult.Success) {
                    withContext(Dispatchers.Main) { streamingSpeaker.flush() }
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
                        val image = photo
                        if (image != null) {
                            photo = null
                            submitImageVoice(image, wav)
                        } else {
                            submitVoice(wav)
                        }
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

        photo?.let { attachment ->
            Row(
                modifier = Modifier.fillMaxWidth().background(inputBg).padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
            ) {
                Image(
                    bitmap = remember(attachment) { attachment.bitmap.asImageBitmap() },
                    contentDescription = "待发送图片",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size(56.dp)
                )
                Text(
                    "  已选择图片",
                    color = Color.White,
                    style = TextStyle(fontSize = 12.sp),
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = { photo = null }) {
                    Icon(Icons.Filled.Close, contentDescription = "移除图片", tint = Color.White)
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
                                when {
                                    recording -> "录音中，点击停止..."
                                    photo != null -> ">>> 输入关于图片的问题..."
                                    else -> ">>> 输入要翻译的文字..."
                                },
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
            IconButton(onClick = { takePhoto() }, enabled = !loading && !recording) {
                Icon(
                    Icons.Filled.PhotoCamera,
                    contentDescription = "拍照输入",
                    tint = MaterialTheme.colorScheme.primary
                )
            }
            Button(
                onClick = {
                    val text = input.trim()
                    val image = photo
                    if (loading || (text.isBlank() && image == null)) return@Button
                    input = ""
                    photo = null
                    if (image != null) {
                        val prompt = text.ifBlank { "请描述这张图片的内容" }
                        val label = if (text.isBlank()) "[图片]" else "[图片] $text"
                        submit(label) { cb -> TranslationManager.sendImageStream(image.jpegBytes, prompt, cb) }
                    } else {
                        submit(text) { cb -> TranslationManager.sendMessageStream(text, cb) }
                    }
                },
                enabled = !loading && !recording && (input.isNotBlank() || photo != null)
            ) {
                Text(if (loading) "..." else "发送")
            }
        }
    }
}
