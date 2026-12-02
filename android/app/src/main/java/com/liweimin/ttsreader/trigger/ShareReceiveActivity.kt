package com.liweimin.ttsreader.trigger

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import com.liweimin.ttsreader.core.AppLogger
import com.liweimin.ttsreader.service.TtsPlaybackService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 系统「分享」菜单入口（ACTION_SEND）：
 * - 分享文本：直接清洗、判语种并朗读；
 * - 分享图片：在后台 IO 线程拷贝到临时缓存（限制 25MB 防 OOM/卡顿）后交给后台服务离线 OCR 朗读。
 */
class ShareReceiveActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleShareIntent(intent)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun handleShareIntent(incoming: Intent?) {
        if (incoming?.action != Intent.ACTION_SEND) {
            finishQuietly()
            return
        }
        val mime = incoming.type.orEmpty()

        when {
            mime.startsWith("text/") -> {
                val sharedText = incoming.getStringExtra(Intent.EXTRA_TEXT)?.trim()
                if (!sharedText.isNullOrEmpty()) {
                    AppLogger.i("ShareReceive", "Received shared text (${sharedText.length} chars).")
                    TtsPlaybackService.speak(this, sharedText, source = "分享文本")
                }
                finishQuietly()
            }

            mime.startsWith("image/") -> {
                val imageUri: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    incoming.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    incoming.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                if (imageUri == null) {
                    Toast.makeText(this, "未获取到分享的图片", Toast.LENGTH_SHORT).show()
                    finishQuietly()
                    return
                }
                // 在后台线程完成拷贝后再结束 Activity，保持 URI 读取授权有效且不阻塞界面线程
                scope.launch {
                    val copiedFile = withContext(Dispatchers.IO) { copyUriToCache(imageUri) }
                    if (copiedFile != null) {
                        AppLogger.i("ShareReceive", "Copied shared image to cache for OCR (${copiedFile.length() / 1024} KB).")
                        TtsPlaybackService.speakImageFile(this@ShareReceiveActivity, copiedFile.absolutePath, source = "分享图片识字")
                    } else {
                        Toast.makeText(this@ShareReceiveActivity, "无法读取或图片过大（上限 25MB）", Toast.LENGTH_SHORT).show()
                    }
                    finishQuietly()
                }
            }

            else -> finishQuietly()
        }
    }

    private fun copyUriToCache(uri: Uri): File? {
        return try {
            val dir = File(cacheDir, "shared_images").apply { if (!exists()) mkdirs() }
            val outFile = File(dir, "share_${System.currentTimeMillis()}.img")
            val maxBytes = 25L * 1024L * 1024L
            var totalBytes = 0L

            contentResolver.openInputStream(uri)?.use { input ->
                outFile.outputStream().use { output ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        totalBytes += read
                        if (totalBytes > maxBytes) {
                            output.close()
                            outFile.delete()
                            AppLogger.w("ShareReceive", "Shared image exceeded 25MB limit.")
                            return null
                        }
                        output.write(buffer, 0, read)
                    }
                }
            } ?: return null

            if (totalBytes == 0L) {
                outFile.delete()
                return null
            }
            outFile
        } catch (e: Exception) {
            AppLogger.e("ShareReceive", "Failed to copy shared image URI", e)
            null
        }
    }

    private fun finishQuietly() {
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }
}
