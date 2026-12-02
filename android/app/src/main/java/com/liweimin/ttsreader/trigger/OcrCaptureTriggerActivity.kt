package com.liweimin.ttsreader.trigger

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.liweimin.ttsreader.service.PlaybackStateStore
import com.liweimin.ttsreader.service.ScreenCaptureAccessibilityService
import com.liweimin.ttsreader.ui.XiaomiPermissionHelper

/**
 * 透明过渡触发页：供下拉快捷磁贴「框选识字」收起通知栏后静默截屏并打开框选确认页。
 */
class OcrCaptureTriggerActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val a11y = ScreenCaptureAccessibilityService.instance
        if (a11y == null) {
            Toast.makeText(this, "请先在「设置」中开启无障碍服务以使用框选识字", Toast.LENGTH_LONG).show()
            XiaomiPermissionHelper.openAccessibilitySettings(this)
            finishQuietly()
            return
        }

        // 等待通知面板完全收起后再静默截取底层画面
        handler.postDelayed({
            a11y.captureScreenToMemory { bitmap ->
                if (bitmap != null) {
                    PlaybackStateStore.setCapturedScreenBitmap(bitmap)
                    val selectIntent = Intent(this, RegionSelectActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                    }
                    startActivity(selectIntent)
                } else {
                    Toast.makeText(this, "截屏失败，当前页面可能禁止截屏", Toast.LENGTH_SHORT).show()
                }
                finishQuietly()
            }
        }, 280L)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun finishQuietly() {
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }
}
