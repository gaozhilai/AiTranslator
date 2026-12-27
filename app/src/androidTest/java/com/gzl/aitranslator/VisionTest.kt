package com.gzl.aitranslator

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class VisionTest {
    @Test
    fun describeImage() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val image = File("/sdcard/AiTranslator/test.png").readBytes()
        val t0 = System.currentTimeMillis()
        TranslationManager.initialize(File(context.filesDir, "gemma4_4b.litertlm").absolutePath)
        Log.i("VisionTest", "INIT ${System.currentTimeMillis() - t0}ms")
        val sb = StringBuilder()
        val t1 = System.currentTimeMillis()
        val result = TranslationManager.sendImageStream(image, "请描述这张图片的内容") { sb.append(it) }
        Log.i("VisionTest", "RESULT=$result (${System.currentTimeMillis() - t1}ms) TEXT=$sb")
        TranslationManager.close()
    }
}
