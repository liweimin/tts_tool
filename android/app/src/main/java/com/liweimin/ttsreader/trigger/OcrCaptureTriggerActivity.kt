package com.liweimin.ttsreader.trigger

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.liweimin.ttsreader.service.PlaybackStateStore
import com.liweimin.ttsreader.ui.XiaomiPermissionHelper
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 透明过渡触发页：供下拉快捷磁贴「框选识字」收起通知栏后静默截屏并打开框选页。
 */
class OcrCaptureTriggerActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lifecycleScope.launch {
            // 等待通知面板完全收起后再静默截取底层画面。
            delay(280L)
            val a11y = XiaomiPermissionHelper.screenCaptureServiceOrPrompt(this@OcrCaptureTriggerActivity)
            if (a11y == null) {
                finishQuietly()
                return@launch
            }

            a11y.captureScreenToMemory { bitmap ->
                if (isFinishing || isDestroyed) {
                    bitmap?.recycle()
                    return@captureScreenToMemory
                }
                if (bitmap != null) {
                    PlaybackStateStore.setCapturedScreenBitmap(bitmap)
                    val selectIntent = Intent(this@OcrCaptureTriggerActivity, RegionSelectActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                    }
                    startActivity(selectIntent)
                } else {
                    Toast.makeText(
                        this@OcrCaptureTriggerActivity,
                        "截屏失败，当前页面可能禁止截屏",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
                finishQuietly()
            }
        }
    }

    private fun finishQuietly() {
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }
}
