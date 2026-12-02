package com.liweimin.ttsreader

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import com.liweimin.ttsreader.core.AppLogger

class TtsReaderApp : Application() {

    override fun onCreate() {
        super.onCreate()
        AppLogger.init(this)
        createNotificationChannels()
        AppLogger.i("App", "TTS Reader Android initialized.")
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return

        val playbackChannel = NotificationChannel(
            CHANNEL_PLAYBACK,
            "语音朗读控制",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "显示正在朗读的进度并提供暂停、重播与停止按钮"
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }

        val floatingChannel = NotificationChannel(
            CHANNEL_FLOATING,
            "悬浮朗读按钮",
            NotificationManager.IMPORTANCE_MIN,
        ).apply {
            description = "保持边缘悬浮朗读按钮在后台运行"
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }

        manager.createNotificationChannel(playbackChannel)
        manager.createNotificationChannel(floatingChannel)
    }

    companion object {
        const val CHANNEL_PLAYBACK = "tts_playback_channel"
        const val CHANNEL_FLOATING = "tts_floating_channel"
    }
}
