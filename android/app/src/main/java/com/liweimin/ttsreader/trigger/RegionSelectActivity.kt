package com.liweimin.ttsreader.trigger

import android.app.Activity
import android.graphics.Bitmap
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import com.liweimin.ttsreader.service.PlaybackStateStore
import com.liweimin.ttsreader.service.TtsPlaybackService
import com.liweimin.ttsreader.ui.RegionSelectionLayout

/** 下拉磁贴的全屏截图框选页，松手后自动朗读选区。 */
class RegionSelectActivity : Activity() {
    private var fullBitmap: Bitmap? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 全屏沉浸覆盖状态栏与导航栏，保证截图坐标 1:1 对齐
        window.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            )

        val bitmap = PlaybackStateStore.peekCapturedScreenBitmap()
        if (bitmap == null) {
            Toast.makeText(this, "未获取到屏幕画面，请重试", Toast.LENGTH_SHORT).show()
            finishQuietly()
            return
        }
        fullBitmap = bitmap
        setContentView(
            RegionSelectionLayout(
                context = this,
                screenBitmap = bitmap,
                onSelection = { cropped ->
                    PlaybackStateStore.releaseCapturedScreenBitmap(bitmap, recycleBitmap = cropped !== bitmap)
                    fullBitmap = null
                    TtsPlaybackService.speakBitmap(this, cropped, source = "框选识字")
                    finishQuietly()
                },
                onCancel = { finishQuietly() },
            ),
        )
    }

    override fun onDestroy() {
        if (isFinishing) {
            fullBitmap?.let { PlaybackStateStore.releaseCapturedScreenBitmap(it) }
        }
        super.onDestroy()
    }

    private fun finishQuietly() {
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }
}
