package com.liweimin.ttsreader.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.liweimin.ttsreader.R
import com.liweimin.ttsreader.TtsReaderApp
import com.liweimin.ttsreader.core.AppLogger
import com.liweimin.ttsreader.core.AudioPlaybackManager
import com.liweimin.ttsreader.core.EdgeTtsClient
import com.liweimin.ttsreader.core.ImageOcrHelper
import com.liweimin.ttsreader.core.MarkdownCleaner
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
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * 核心朗读前台服务：
 * - 抢占式任务调度：新文本立即打断旧合成与旧播放；
 * - 流水线预合成：第一句秒出声，边播边合成后续片段；
 * - 支持与后台音乐并行混音播放，不抢占系统音乐媒体卡片；
 * - 严格遵守前台服务生命周期契约，彻底杜绝无内容触发重播时的超时崩溃。
 */
class TtsPlaybackService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var settingsRepository: SettingsRepository
    private lateinit var audioPlayer: AudioPlaybackManager

    private val generationCounter = AtomicLong(0L)
    private var currentJob: Job? = null

    @Volatile
    private var latestSettings: UserSettings = UserSettings()

    @Volatile
    private var lastOriginalText: String? = null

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
                val source = intent.getStringExtra(EXTRA_SOURCE) ?: "文本"
                val skipCleaning = intent.getBooleanExtra(EXTRA_SKIP_CLEANING, false)
                if (text.isNotEmpty()) {
                    startSpeakPipeline(text, source, skipCleaning)
                } else {
                    stopGracefullyAfterForegroundStart("没有可朗读的文字")
                }
            }

            ACTION_SPEAK_IMAGE -> {
                val filePath = intent.getStringExtra(EXTRA_IMAGE_FILE_PATH)
                val source = intent.getStringExtra(EXTRA_SOURCE) ?: "图片识字"
                if (!filePath.isNullOrBlank()) {
                    startImageOcrPipeline(filePath, source)
                } else {
                    stopGracefullyAfterForegroundStart("图片文件不可用")
                }
            }

            ACTION_SPEAK_BITMAP -> {
                val source = intent.getStringExtra(EXTRA_SOURCE) ?: "框选识字"
                val bitmap = PlaybackStateStore.consumePendingOcrBitmap()
                if (bitmap != null) {
                    startBitmapOcrPipeline(bitmap, source)
                } else {
                    stopGracefullyAfterForegroundStart("未获取到框选图片")
                }
            }

            ACTION_TOGGLE_PAUSE -> togglePauseResume()
            ACTION_STOP -> stopPlaybackAndIdle()
            ACTION_REPLAY -> {
                // 优先取实例缓存，服务重启后自动从全局 PlaybackStateStore / 历史记录恢复，杜绝重播崩溃
                val prev = lastOriginalText?.takeIf { it.isNotBlank() }
                    ?: PlaybackStateStore.uiState.value.originalText.takeIf { it.isNotBlank() }
                    ?: PlaybackStateStore.history.value.firstOrNull()?.originalText?.takeIf { it.isNotBlank() }
                if (!prev.isNullOrBlank()) {
                    startSpeakPipeline(prev, "重播", skipCleaning = false)
                } else {
                    stopGracefullyAfterForegroundStart("暂无可重播内容")
                }
            }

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
                it.copy(phase = PlaybackPhase.IDLE, statusText = "已停止")
            } else {
                it
            }
        }
        super.onDestroy()
    }

    /**
     * 防止通过 startForegroundService 启动但无有效任务时触发系统 5 秒 ForegroundServiceDidNotStartInTimeException。
     */
    private fun stopGracefullyAfterForegroundStart(statusMessage: String) {
        ensureForeground(statusMessage)
        PlaybackStateStore.updateState { it.copy(phase = PlaybackPhase.IDLE, statusText = statusMessage) }
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        stopSelf()
    }

    private fun startImageOcrPipeline(imageFilePath: String, sourceLabel: String) {
        val gen = generationCounter.incrementAndGet()
        currentJob?.cancel()
        audioPlayer.stopCurrentPlayback()

        ensureForeground("正在离线识别图片文字…")
        PlaybackStateStore.updateState {
            it.copy(
                phase = PlaybackPhase.PREPARING,
                statusText = "正在离线识别图片文字…",
                sourceLabel = sourceLabel,
                canPause = false,
            )
        }

        currentJob = serviceScope.launch(Dispatchers.IO) {
            val tempImage = File(imageFilePath)
            try {
                if (!tempImage.exists()) {
                    finishToIdle(gen, "图片文件不可用")
                    return@launch
                }
                val text = ImageOcrHelper.recognizeText(applicationContext, Uri.fromFile(tempImage))
                if (!isGenActive(gen)) return@launch
                if (text.isBlank()) {
                    AppLogger.w(TAG, "No text recognized from shared image.")
                    finishToIdle(gen, "图片中未识别到文字")
                    return@launch
                }
                runSpeakFlow(gen, text, sourceLabel, skipCleaning = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e(TAG, "Image OCR pipeline failed", e)
                finishToIdle(gen, "图片识别失败")
            } finally {
                try {
                    if (tempImage.exists()) tempImage.delete()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun startBitmapOcrPipeline(bitmap: Bitmap, sourceLabel: String) {
        val gen = generationCounter.incrementAndGet()
        currentJob?.cancel()
        audioPlayer.stopCurrentPlayback()

        ensureForeground("正在离线识别框选文字…")
        PlaybackStateStore.updateState {
            it.copy(
                phase = PlaybackPhase.PREPARING,
                statusText = "正在离线识别框选文字…",
                sourceLabel = sourceLabel,
                canPause = false,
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
                runSpeakFlow(gen, text, sourceLabel, skipCleaning = false)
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

    private fun startSpeakPipeline(rawText: String, sourceLabel: String, skipCleaning: Boolean) {
        val gen = generationCounter.incrementAndGet()
        currentJob?.cancel()
        audioPlayer.stopCurrentPlayback()

        ensureForeground("准备朗读…")
        PlaybackStateStore.updateState {
            it.copy(
                phase = PlaybackPhase.PREPARING,
                statusText = "正在准备朗读…",
                originalText = rawText.trim(),
                sourceLabel = sourceLabel,
                canPause = true,
                currentChunk = 0,
                totalChunks = 0,
            )
        }

        currentJob = serviceScope.launch(Dispatchers.IO) {
            runSpeakFlow(gen, rawText, sourceLabel, skipCleaning)
        }
    }

    private suspend fun runSpeakFlow(
        gen: Long,
        rawText: String,
        sourceLabel: String,
        skipCleaning: Boolean,
    ) {
        try {
            val settings = settingsRepository.getCurrent()
            latestSettings = settings

            var processed = rawText.trim()
            var wasTruncated = false
            if (processed.length > settings.maxChars) {
                processed = processed.take(settings.maxChars)
                wasTruncated = true
                AppLogger.i(TAG, "Text truncated to ${settings.maxChars} chars.")
            }

            if (!skipCleaning && settings.enableMarkdownClean) {
                val cleaned = MarkdownCleaner.clean(processed, skipCodeBlocks = settings.skipCodeBlocks)
                if (cleaned.isNotBlank()) {
                    processed = cleaned
                }
            }

            if (!isGenActive(gen)) return

            var wasTranslated = false
            if (settings.enableAutoTranslation && TextTranslator.isMostlyEnglish(processed)) {
                PlaybackStateStore.updateState {
                    it.copy(phase = PlaybackPhase.PREPARING, statusText = "检测到英文，正在翻译…")
                }
                updateNotification("正在翻译英文…")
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

            lastOriginalText = rawText.trim()

            PlaybackStateStore.recordHistory(
                originalText = rawText.trim(),
                spokenText = processed,
                wasTranslated = wasTranslated,
                sourceLabel = sourceLabel,
            )

            val initialStatus = buildString {
                append(if (settings.engine == TtsEngineType.EDGE) "正在合成语音…" else "正在本地朗读…")
                if (wasTruncated) append("（已截取前 ${settings.maxChars} 字）")
            }

            PlaybackStateStore.updateState {
                it.copy(
                    phase = PlaybackPhase.PREPARING,
                    statusText = initialStatus,
                    originalText = rawText.trim(),
                    spokenText = processed,
                    wasTranslated = wasTranslated,
                    canPause = settings.engine == TtsEngineType.EDGE,
                    currentChunk = 1,
                    totalChunks = chunks.size,
                    sourceLabel = sourceLabel,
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
                val doneMsg = if (wasTruncated) "朗读完成（已截取前 ${settings.maxChars} 字）" else "朗读完成"
                finishToIdle(gen, doneMsg)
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
        // 缓冲 1 片（最多预合成下 1 句），避免多连接同时冲击微软接口引发 429 限流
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
                val preview = item.text.replace("\n", " ").take(36)

                if (item.mp3Bytes != null) {
                    PlaybackStateStore.updateState {
                        it.copy(
                            phase = PlaybackPhase.SPEAKING,
                            statusText = "正在朗读 ($progress)",
                            canPause = true,
                            currentChunk = item.index + 1,
                            totalChunks = chunks.size,
                        )
                    }
                    updateNotification("朗读中 ($progress)：$preview")
                    try {
                        audioPlayer.playMp3Bytes(item.mp3Bytes, latestSettings.speechVolume)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        AppLogger.w(TAG, "MP3 playback failed on chunk ${item.index + 1}, using local fallback", e)
                        if (isGenActive(gen)) {
                            speakChunkViaLocalFallback(item.text, progress, preview, chunks.size, item.index + 1)
                        }
                    }
                } else {
                    speakChunkViaLocalFallback(item.text, progress, preview, chunks.size, item.index + 1)
                }
            }
        } finally {
            producer.cancel()
        }
    }

    private suspend fun speakChunkViaLocalFallback(
        chunkText: String,
        progress: String,
        preview: String,
        totalChunks: Int,
        currentChunk: Int,
    ) {
        PlaybackStateStore.updateState {
            it.copy(
                phase = PlaybackPhase.SPEAKING,
                statusText = "离线降级朗读 ($progress)",
                canPause = false,
                currentChunk = currentChunk,
                totalChunks = totalChunks,
            )
        }
        updateNotification("离线朗读 ($progress)：$preview")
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
            val preview = chunkText.replace("\n", " ").take(36)
            PlaybackStateStore.updateState {
                it.copy(
                    phase = PlaybackPhase.SPEAKING,
                    statusText = "本地朗读中 ($progress)",
                    canPause = false,
                    currentChunk = idx + 1,
                    totalChunks = chunks.size,
                )
            }
            updateNotification("本地朗读 ($progress)：$preview")
            audioPlayer.speakLocalFallback(chunkText, settings.speechRate, latestSettings.speechVolume)
        }
    }

    private fun togglePauseResume() {
        val state = PlaybackStateStore.uiState.value
        if (!state.canPause) return
        when (state.phase) {
            PlaybackPhase.SPEAKING -> {
                if (audioPlayer.pause()) {
                    PlaybackStateStore.updateState {
                        it.copy(phase = PlaybackPhase.PAUSED, statusText = "已暂停")
                    }
                    updateNotification("已暂停朗读")
                }
            }

            PlaybackPhase.PAUSED -> {
                if (audioPlayer.resume()) {
                    PlaybackStateStore.updateState {
                        it.copy(
                            phase = PlaybackPhase.SPEAKING,
                            statusText = "正在朗读 (${state.currentChunk}/${state.totalChunks})",
                        )
                    }
                    updateNotification("继续朗读中…")
                }
            }

            else -> Unit
        }
    }

    private fun stopPlaybackAndIdle() {
        val gen = generationCounter.incrementAndGet()
        currentJob?.cancel()
        audioPlayer.stopCurrentPlayback()
        audioPlayer.abandonAudioFocus()
        finishToIdle(gen, "已停止")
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

    private fun updateNotification(contentText: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIFICATION_ID, buildNotification(contentText))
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

        val state = PlaybackStateStore.uiState.value
        val isPaused = state.phase == PlaybackPhase.PAUSED
        val pauseResumeIntent = PendingIntent.getService(
            this,
            101,
            Intent(this, TtsPlaybackService::class.java).setAction(ACTION_TOGGLE_PAUSE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            102,
            Intent(this, TtsPlaybackService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val replayIntent = PendingIntent.getService(
            this,
            103,
            Intent(this, TtsPlaybackService::class.java).setAction(ACTION_REPLAY),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = NotificationCompat.Builder(this, TtsReaderApp.CHANNEL_PLAYBACK)
            .setSmallIcon(R.drawable.ic_tile_read)
            .setContentTitle("TTS 朗读")
            .setContentText(contentText)
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)

        if (state.canPause) {
            builder.addAction(0, if (isPaused) "继续" else "暂停", pauseResumeIntent)
        }
        builder.addAction(0, "重播", replayIntent)
        builder.addAction(0, "停止", stopIntent)

        return builder.build()
    }

    companion object {
        private const val TAG = "PlaybackService"
        private const val NOTIFICATION_ID = 2001

        const val ACTION_SPEAK = "com.liweimin.ttsreader.action.SPEAK"
        const val ACTION_SPEAK_IMAGE = "com.liweimin.ttsreader.action.SPEAK_IMAGE"
        const val ACTION_SPEAK_BITMAP = "com.liweimin.ttsreader.action.SPEAK_BITMAP"
        const val ACTION_TOGGLE_PAUSE = "com.liweimin.ttsreader.action.TOGGLE_PAUSE"
        const val ACTION_STOP = "com.liweimin.ttsreader.action.STOP"
        const val ACTION_REPLAY = "com.liweimin.ttsreader.action.REPLAY"

        const val EXTRA_TEXT = "extra_text"
        const val EXTRA_SOURCE = "extra_source"
        const val EXTRA_SKIP_CLEANING = "extra_skip_cleaning"
        const val EXTRA_IMAGE_FILE_PATH = "extra_image_file_path"

        fun speak(
            context: Context,
            text: String,
            source: String = "文本",
            skipCleaning: Boolean = false,
        ) {
            val intent = Intent(context, TtsPlaybackService::class.java).apply {
                action = ACTION_SPEAK
                putExtra(EXTRA_TEXT, text)
                putExtra(EXTRA_SOURCE, source)
                putExtra(EXTRA_SKIP_CLEANING, skipCleaning)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun speakImageFile(context: Context, imageFilePath: String, source: String = "图片识字") {
            val intent = Intent(context, TtsPlaybackService::class.java).apply {
                action = ACTION_SPEAK_IMAGE
                putExtra(EXTRA_IMAGE_FILE_PATH, imageFilePath)
                putExtra(EXTRA_SOURCE, source)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun speakBitmap(context: Context, bitmap: Bitmap, source: String = "框选识字") {
            PlaybackStateStore.setPendingOcrBitmap(bitmap)
            val intent = Intent(context, TtsPlaybackService::class.java).apply {
                action = ACTION_SPEAK_BITMAP
                putExtra(EXTRA_SOURCE, source)
            }
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (e: RuntimeException) {
                PlaybackStateStore.discardPendingOcrBitmap(bitmap)
                AppLogger.e(TAG, "Failed to start region OCR playback", e)
                Toast.makeText(context, "无法启动截图朗读，请重试", Toast.LENGTH_SHORT).show()
            }
        }

        fun togglePause(context: Context) {
            val intent = Intent(context, TtsPlaybackService::class.java).setAction(ACTION_TOGGLE_PAUSE)
            context.startService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, TtsPlaybackService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }

        fun replay(context: Context) {
            val text = PlaybackStateStore.uiState.value.originalText.takeIf { it.isNotBlank() }
                ?: PlaybackStateStore.history.value.firstOrNull()?.originalText?.takeIf { it.isNotBlank() }
            if (!text.isNullOrBlank()) {
                speak(context, text, source = "重播")
            }
        }
    }
}
