package com.liweimin.ttsreader.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.liweimin.ttsreader.R
import com.liweimin.ttsreader.TtsReaderApp
import com.liweimin.ttsreader.core.AppLogger
import com.liweimin.ttsreader.core.AudioPlaybackManager
import com.liweimin.ttsreader.core.EdgeTtsClient
import com.liweimin.ttsreader.core.ImageOcrHelper
import com.liweimin.ttsreader.core.SettingsRepository
import com.liweimin.ttsreader.core.TextChunker
import com.liweimin.ttsreader.core.TextTranslator
import com.liweimin.ttsreader.core.TtsEngineType
import com.liweimin.ttsreader.core.UserSettings
import com.liweimin.ttsreader.ui.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/**
 * 极简语音合成与混音播放前台服务：
 * - 接收框选裁剪后的内存 Bitmap → 本地 PP-OCRv5 识别 → 智能中英判断/译读 → Edge-TTS 混音播报；
 * - 支持设置页音色试听；
 * - 任何时刻轻点光彩球即可立刻停止关闭。
 */
class TtsPlaybackService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var settingsRepository: SettingsRepository
    private lateinit var audioPlayer: AudioPlaybackManager

    private val generationCounter = AtomicLong(0L)
    private var currentJob: Job? = null

    @Volatile
    private var latestSettings: UserSettings = UserSettings()

    private data class SynthesizedChunk(
        val index: Int,
        val text: String,
        val mp3Bytes: ByteArray?,
    )

    override fun onCreate() {
        super.onCreate()
        settingsRepository = SettingsRepository(applicationContext)
        audioPlayer = AudioPlaybackManager(applicationContext)

        serviceScope.launch {
            settingsRepository.settingsFlow.collectLatest { settings ->
                latestSettings = settings
                audioPlayer.setVolume(settings.speechVolume)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_SPEAK -> {
                val text = intent.getStringExtra(EXTRA_TEXT).orEmpty().trim()
                val source = intent.getStringExtra(EXTRA_SOURCE) ?: "试听"
                if (text.isNotEmpty()) {
                    startSpeakPipeline(text, source)
                } else {
                    stopGracefullyAfterForegroundStart("没有可朗读的文字")
                }
            }

            ACTION_SPEAK_BITMAP -> {
                val source = intent.getStringExtra(EXTRA_SOURCE) ?: "框选朗读"
                val bitmap = PlaybackStateStore.consumePendingOcrBitmap()
                if (bitmap != null) {
                    startBitmapOcrPipeline(bitmap, source)
                } else {
                    stopGracefullyAfterForegroundStart("未获取到框选图片")
                }
            }

            ACTION_STOP -> stopPlaybackAndIdle()
            else -> {
                if (PlaybackStateStore.uiState.value.phase == PlaybackPhase.IDLE) {
                    stopGracefullyAfterForegroundStart("就绪")
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        currentJob?.cancel()
        audioPlayer.release()
        serviceScope.cancel()
        PlaybackStateStore.updateState {
            if (it.phase != PlaybackPhase.IDLE) {
                it.copy(phase = PlaybackPhase.IDLE, statusText = "已关闭")
            } else {
                it
            }
        }
        super.onDestroy()
    }

    private fun stopGracefullyAfterForegroundStart(statusMessage: String) {
        ensureForeground(statusMessage)
        PlaybackStateStore.updateState { it.copy(phase = PlaybackPhase.IDLE, statusText = statusMessage) }
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        stopSelf()
    }

    private fun startBitmapOcrPipeline(bitmap: Bitmap, sourceLabel: String) {
        val gen = generationCounter.incrementAndGet()
        currentJob?.cancel()
        audioPlayer.stopCurrentPlayback()

        ensureForeground("正在离线识别框选文字…")
        PlaybackStateStore.updateState {
            it.copy(
                phase = PlaybackPhase.PREPARING,
                statusText = "正在识别框选文字…",
            )
        }

        currentJob = serviceScope.launch(Dispatchers.IO) {
            try {
                val text = ImageOcrHelper.recognizeBitmap(applicationContext, bitmap)
                if (!isGenActive(gen)) return@launch
                if (text.isBlank()) {
                    AppLogger.w(TAG, "No text recognized from cropped region.")
                    finishToIdle(gen, "框选区域未识别到文字")
                    return@launch
                }
                runSpeakFlow(gen, text, sourceLabel)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e(TAG, "Region OCR pipeline failed", e)
                finishToIdle(gen, "框选识字失败")
            } finally {
                if (!bitmap.isRecycled) {
                    bitmap.recycle()
                }
            }
        }
    }

    private fun startSpeakPipeline(rawText: String, sourceLabel: String) {
        val gen = generationCounter.incrementAndGet()
        currentJob?.cancel()
        audioPlayer.stopCurrentPlayback()

        ensureForeground("准备朗读…")
        PlaybackStateStore.updateState {
            it.copy(
                phase = PlaybackPhase.PREPARING,
                statusText = "正在准备朗读…",
                currentChunk = 0,
                totalChunks = 0,
            )
        }

        currentJob = serviceScope.launch(Dispatchers.IO) {
            runSpeakFlow(gen, rawText, sourceLabel)
        }
    }

    private suspend fun runSpeakFlow(
        gen: Long,
        rawText: String,
        sourceLabel: String,
    ) {
        try {
            val settings = settingsRepository.getCurrent()
            latestSettings = settings

            var processed = rawText.trim()
            if (processed.length > settings.maxChars) {
                processed = processed.take(settings.maxChars)
                AppLogger.i(TAG, "Text truncated to ${settings.maxChars} chars.")
            }

            if (!isGenActive(gen)) return

            var wasTranslated = false
            if (settings.enableAutoTranslation && TextTranslator.isMostlyEnglish(processed)) {
                PlaybackStateStore.updateState {
                    it.copy(phase = PlaybackPhase.PREPARING, statusText = "检测到英文，正在翻译…")
                }
                val translated = TextTranslator.translateToChinese(processed)
                if (!isGenActive(gen)) return
                if (!translated.isNullOrBlank()) {
                    processed = translated
                    wasTranslated = true
                } else {
                    AppLogger.w(TAG, "Translation failed, falling back to original English text.")
                }
            }

            val chunks = TextChunker.split(processed)
            if (chunks.isEmpty()) {
                finishToIdle(gen, "没有可朗读的文字")
                return
            }

            PlaybackStateStore.updateState {
                it.copy(
                    phase = PlaybackPhase.PREPARING,
                    statusText = if (settings.engine == TtsEngineType.EDGE) "正在合成语音…" else "正在本地朗读…",
                    spokenText = processed,
                    wasTranslated = wasTranslated,
                    currentChunk = 1,
                    totalChunks = chunks.size,
                )
            }

            AppLogger.i(
                TAG,
                "Speaking ${processed.length} chars (${chunks.size} chunks) via ${settings.engine.key}, " +
                    "voice=${settings.edgeVoice}, focus=${settings.audioFocusMode.key}, source=$sourceLabel",
            )

            audioPlayer.acquireAudioFocusIfNeeded(settings.audioFocusMode)

            if (settings.engine == TtsEngineType.EDGE) {
                playChunksWithEdgePipeline(gen, chunks, settings)
            } else {
                playChunksLocal(gen, chunks, settings)
            }

            if (isGenActive(gen)) {
                finishToIdle(gen, "朗读完成")
            }
        } catch (e: CancellationException) {
            AppLogger.i(TAG, "Playback gen=$gen cancelled.")
            throw e
        } catch (e: Exception) {
            AppLogger.e(TAG, "Playback error on gen=$gen", e)
            if (isGenActive(gen)) {
                val readable = e.message?.takeIf { it.isNotBlank() } ?: "朗读出错，请查看日志"
                finishToIdle(gen, readable)
            }
        } finally {
            if (isGenActive(gen)) {
                audioPlayer.abandonAudioFocus()
            }
        }
    }

    private suspend fun playChunksWithEdgePipeline(
        gen: Long,
        chunks: List<String>,
        settings: UserSettings,
    ) {
        val channel = Channel<SynthesizedChunk>(capacity = 1)
        val producer = serviceScope.launch(Dispatchers.IO) {
            try {
                for ((idx, chunkText) in chunks.withIndex()) {
                    if (!isGenActive(gen)) break
                    val bytes = try {
                        EdgeTtsClient.synthesizeMp3(
                            text = chunkText,
                            voiceId = settings.edgeVoice,
                            speechRate = settings.speechRate,
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        AppLogger.w(TAG, "Edge-TTS failed on chunk ${idx + 1}, will fallback to local TTS", e)
                        null
                    }
                    channel.send(SynthesizedChunk(idx, chunkText, bytes))
                }
            } finally {
                channel.close()
            }
        }

        try {
            for (item in channel) {
                if (!isGenActive(gen)) break
                val progress = "${item.index + 1}/${chunks.size}"

                if (item.mp3Bytes != null) {
                    PlaybackStateStore.updateState {
                        it.copy(
                            phase = PlaybackPhase.SPEAKING,
                            statusText = "正在朗读 ($progress)",
                            currentChunk = item.index + 1,
                            totalChunks = chunks.size,
                        )
                    }
                    try {
                        audioPlayer.playMp3Bytes(item.mp3Bytes, latestSettings.speechVolume)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        AppLogger.w(TAG, "MP3 playback failed on chunk ${item.index + 1}, using local fallback", e)
                        if (isGenActive(gen)) {
                            speakChunkViaLocalFallback(item.text, progress, chunks.size, item.index + 1)
                        }
                    }
                } else {
                    speakChunkViaLocalFallback(item.text, progress, chunks.size, item.index + 1)
                }
            }
        } finally {
            producer.cancel()
        }
    }

    private suspend fun speakChunkViaLocalFallback(
        chunkText: String,
        progress: String,
        totalChunks: Int,
        currentChunk: Int,
    ) {
        PlaybackStateStore.updateState {
            it.copy(
                phase = PlaybackPhase.SPEAKING,
                statusText = "离线降级朗读 ($progress)",
                currentChunk = currentChunk,
                totalChunks = totalChunks,
            )
        }
        audioPlayer.speakLocalFallback(chunkText, latestSettings.speechRate, latestSettings.speechVolume)
    }

    private suspend fun playChunksLocal(
        gen: Long,
        chunks: List<String>,
        settings: UserSettings,
    ) {
        for ((idx, chunkText) in chunks.withIndex()) {
            if (!isGenActive(gen)) break
            val progress = "${idx + 1}/${chunks.size}"
            PlaybackStateStore.updateState {
                it.copy(
                    phase = PlaybackPhase.SPEAKING,
                    statusText = "本地朗读中 ($progress)",
                    currentChunk = idx + 1,
                    totalChunks = chunks.size,
                )
            }
            audioPlayer.speakLocalFallback(chunkText, settings.speechRate, latestSettings.speechVolume)
        }
    }

    private fun stopPlaybackAndIdle() {
        val gen = generationCounter.incrementAndGet()
        currentJob?.cancel()
        audioPlayer.stopCurrentPlayback()
        audioPlayer.abandonAudioFocus()
        finishToIdle(gen, "已关闭")
    }

    private fun finishToIdle(gen: Long, statusMessage: String) {
        if (!isGenActive(gen)) return
        audioPlayer.abandonAudioFocus()
        PlaybackStateStore.updateState {
            it.copy(phase = PlaybackPhase.IDLE, statusText = statusMessage)
        }
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        stopSelf()
    }

    private fun isGenActive(gen: Long): Boolean = generationCounter.get() == gen

    private fun ensureForeground(contentText: String) {
        val notification = buildNotification(contentText)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(contentText: String): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            100,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, TtsReaderApp.CHANNEL_PLAYBACK)
            .setSmallIcon(R.drawable.ic_tile_read)
            .setContentTitle("AI朗读")
            .setContentText(contentText)
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    companion object {
        private const val TAG = "PlaybackService"
        private const val NOTIFICATION_ID = 2001

        const val ACTION_SPEAK = "com.liweimin.ttsreader.action.SPEAK"
        const val ACTION_SPEAK_BITMAP = "com.liweimin.ttsreader.action.SPEAK_BITMAP"
        const val ACTION_STOP = "com.liweimin.ttsreader.action.STOP"

        const val EXTRA_TEXT = "extra_text"
        const val EXTRA_SOURCE = "extra_source"

        fun speak(context: Context, text: String, source: String = "试听") {
            val intent = Intent(context, TtsPlaybackService::class.java).apply {
                action = ACTION_SPEAK
                putExtra(EXTRA_TEXT, text)
                putExtra(EXTRA_SOURCE, source)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun speakBitmap(context: Context, bitmap: Bitmap, source: String = "框选朗读") {
            PlaybackStateStore.setPendingOcrBitmap(bitmap)
            val intent = Intent(context, TtsPlaybackService::class.java).apply {
                action = ACTION_SPEAK_BITMAP
                putExtra(EXTRA_SOURCE, source)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, TtsPlaybackService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }
    }
}
