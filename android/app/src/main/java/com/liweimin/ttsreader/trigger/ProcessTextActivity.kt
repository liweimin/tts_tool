package com.liweimin.ttsreader.trigger

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.liweimin.ttsreader.core.AppLogger
import com.liweimin.ttsreader.service.TtsPlaybackService

/**
 * 系统划词菜单入口（ACTION_PROCESS_TEXT）：
 * 在 ChatGPT / Gemini / 浏览器 / 微信中选中一段文字，直接点弹出菜单里的「朗读」，
 * 不跳页面、后台立刻开播。
 */
class ProcessTextActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val selectedText = intent?.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString()?.trim()
        if (!selectedText.isNullOrEmpty()) {
            AppLogger.i("ProcessText", "Triggered via selection menu (${selectedText.length} chars).")
            TtsPlaybackService.speak(this, selectedText, source = "划词朗读")
        }
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }
}
