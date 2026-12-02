package com.liweimin.ttsreader.core

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 本地离线中英文 OCR（Google ML Kit Chinese bundled 模型，不依赖 GMS，小米手机离线可用）。
 * 用于当用户在微信/相册/AI 对话里分享图片到「TTS 朗读」时自动识字朗读。
 */
object ImageOcrHelper {

    private const val TAG = "ImageOCR"

    // 消除中文字符间偶发多余空格（延续桌面版 v0.6.0 的中文 OCR 流畅修复）
    private val cjkSpaceRegex = Regex("([\\u4e00-\\u9fff\\u3000-\\u303f\\uff00-\\uffef])\\s+(?=[\\u4e00-\\u9fff\\u3000-\\u303f\\uff00-\\uffef])")

    suspend fun recognizeText(context: Context, imageUri: Uri): String = withContext(Dispatchers.IO) {
        val inputImage = InputImage.fromFilePath(context, imageUri)
        recognizeInputImage(inputImage, "shared image")
    }

    suspend fun recognizeBitmap(bitmap: Bitmap): String = withContext(Dispatchers.IO) {
        val inputImage = InputImage.fromBitmap(bitmap, 0)
        recognizeInputImage(inputImage, "screen region bitmap")
    }

    private suspend fun recognizeInputImage(inputImage: InputImage, label: String): String {
        val recognizer = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
        return try {
            val rawText = suspendCancellableCoroutine<String> { cont ->
                recognizer.process(inputImage)
                    .addOnSuccessListener { result ->
                        if (cont.isActive) cont.resume(result.text.orEmpty())
                    }
                    .addOnFailureListener { exc ->
                        if (cont.isActive) cont.resumeWithException(exc)
                    }
            }
            val cleaned = cleanOcrText(rawText)
            AppLogger.i(TAG, "Recognized ${cleaned.length} chars from $label.")
            cleaned
        } finally {
            recognizer.close()
        }
    }

    private fun cleanOcrText(raw: String): String {
        if (raw.isBlank()) return ""
        return raw.lines()
            .map { line -> cjkSpaceRegex.replace(line.trim(), "$1") }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
    }
}
