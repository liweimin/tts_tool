package com.liweimin.ttsreader.trigger

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.widget.Toast
import com.liweimin.ttsreader.core.AppLogger
import com.liweimin.ttsreader.service.TtsPlaybackService

/**
 * 极简透明剪贴板读取页：
 * 在拿到窗口输入焦点的瞬间读取系统剪贴板并交给 TtsPlaybackService，随后立刻关闭。
 * 供下拉快捷磁贴以及悬浮球兜底路径使用。
 */
class ClipboardReadActivity : Activity() {

    private var handled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || handled) return
        handled = true

        val clipText = readClipboard()
        if (!clipText.isNullOrBlank()) {
            AppLogger.i("ClipboardRead", "Captured ${clipText.length} chars via transparent activity.")
            TtsPlaybackService.speak(this, clipText, source = "剪贴板")
        } else {
            com.liweimin.ttsreader.service.PlaybackStateStore.updateState {
                it.copy(phase = com.liweimin.ttsreader.service.PlaybackPhase.IDLE, statusText = "剪贴板无文字")
            }
            Toast.makeText(this, "剪贴板里还没有文字，先复制一段话吧", Toast.LENGTH_SHORT).show()
        }

        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    private fun readClipboard(): String? {
        return try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = cm.primaryClip ?: return null
            if (clip.itemCount == 0) return null
            clip.getItemAt(0).coerceToText(this)?.toString()?.trim()
        } catch (e: Exception) {
            AppLogger.w("ClipboardRead", "Failed to read clipboard", e)
            null
        }
    }
}
