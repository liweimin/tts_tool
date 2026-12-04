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
import com.liweimin.ttsreader.core.HighlightClause
import com.liweimin.ttsreader.core.ImageOcrHelper
import com.liweimin.ttsreader.core.OcrDocument
import com.liweimin.ttsreader.core.ReadHighlightAligner
import com.liweimin.ttsreader.core.SettingsRepository
import com.liweimin.ttsreader.core.TextChunker
import com.liweimin.ttsreader.core.TextTranslator
import com.liweimin.ttsreader.core.TtsEngineType
import com.liweimin.ttsreader.core.UserSettings
import com.liweimin.ttsreader.core.WordTiming
import com.liweimin.ttsreader.ui.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 极简语音合成与混音播放前台服务：
 * - 接收框选裁剪后的内存 Bitmap → 本地 PP-OCRv5 识别（含逐字符屏幕坐标）→ 智能中英判断/译读 → Edge-TTS 混音播报；
 * - 同步下发短句级高亮坐标，驱动静止截屏浮层实时跟读高亮；
 * - 支持设置页音色试听；任何时刻轻点屏幕/耳片即可立刻停止关闭。
 */
class TtsPlaybackService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var settingsRepository: SettingsRepository
    private lateinit var audioPlayer: AudioPlaybackManager

    private val generationCounter = AtomicLong(0L)
    private var currentJob: Job? = null
    private val pausedFlow = MutableStateFlow(false)
    @Volatile
    private var statusBeforePause: String = "正在朗读"

    @Volatile
    private var latestSettings: UserSettings = UserSettings()

    private data class SynthesizedChunk(
        val index: Int,
        val text: String,
        val clauses: List<HighlightClause>,
        val mp3Bytes: ByteArray?,
        val wordBoundaries: List<WordTiming>,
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
                val request = PlaybackStateStore.consumePendingOcrRequest()
                if (request != null) {
                    startBitmapOcrPipeline(request, source)
                } else {
                    stopGracefullyAfterForegroundStart("未获取到框选图片")
                }
            }

            ACTION_TOGGLE_PAUSE -> togglePausePlayback()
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
        pausedFlow.value = false
        currentJob?.cancel()
        audioPlayer.release()
        serviceScope.cancel()
        PlaybackStateStore.clearHighlightBoxes()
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
        PlaybackStateStore.clearHighlightBoxes()
        PlaybackStateStore.updateState { it.copy(phase = PlaybackPhase.IDLE, statusText = statusMessage) }
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        stopSelf()
    }

    private fun startBitmapOcrPipeline(request: PendingOcrRequest, sourceLabel: String) {
        val gen = generationCounter.incrementAndGet()
        pausedFlow.value = false
        currentJob?.cancel()
        audioPlayer.stopCurrentPlayback()
        PlaybackStateStore.clearHighlightBoxes()

        ensureForeground("正在离线识别框选文字…")
        PlaybackStateStore.updateState {
            it.copy(
                phase = PlaybackPhase.PREPARING,
                statusText = "正在识别框选文字…",
            )
        }

        currentJob = serviceScope.launch(Dispatchers.IO) {
            try {
                val ocrDoc = ImageOcrHelper.recognizeBitmapWithLayout(
                    context = applicationContext,
                    bitmap = request.bitmap,
                    offsetX = request.cropLeft,
                    offsetY = request.cropTop,
                )
                if (!isGenActive(gen)) return@launch
                if (ocrDoc.text.isBlank()) {
                    AppLogger.w(TAG, "No text recognized from cropped region.")
                    finishToIdle(gen, "框选区域未识别到文字")
                    return@launch
                }
                val highlightDoc = if (request.trackHighlight) ocrDoc else null
                runSpeakFlow(gen, ocrDoc.text, sourceLabel, highlightDoc)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e(TAG, "Region OCR pipeline failed", e)
                finishToIdle(gen, "框选识字失败")
            } finally {
                if (!request.bitmap.isRecycled) {
                    request.bitmap.recycle()
                }
            }
        }
    }

    private fun startSpeakPipeline(rawText: String, sourceLabel: String) {
        val gen = generationCounter.incrementAndGet()
        pausedFlow.value = false
        currentJob?.cancel()
        audioPlayer.stopCurrentPlayback()
        PlaybackStateStore.clearHighlightBoxes()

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
            runSpeakFlow(gen, rawText, sourceLabel, ocrDocument = null)
        }
    }

    private suspend fun runSpeakFlow(
        gen: Long,
        rawText: String,
        sourceLabel: String,
        ocrDocument: OcrDocument?,
    ) {
        try {
            val settings = settingsRepository.getCurrent()
            latestSettings = settings

            var activeDoc = ocrDocument?.let { trimAndCapDocument(it, settings.maxChars) }
            var processed = activeDoc?.text ?: rawText.trim().let {
                if (it.length > settings.maxChars) {
                    AppLogger.i(TAG, "Text truncated to ${settings.maxChars} chars.")
                    it.take(settings.maxChars)
                } else {
                    it
                }
            }

            if (!isGenActive(gen)) return

            var wasTranslated = false
            if (settings.enableAutoTranslation && TextTranslator.isMostlyEnglish(processed)) {
                PlaybackStateStore.updateState {
                    it.copy(phase = PlaybackPhase.PREPARING, statusText = "检测到英文，正在翻译…")
                }
                val aligned = TextTranslator.translateToChineseAligned(processed)
                if (!isGenActive(gen)) return
                if (aligned != null && aligned.translatedText.isNotBlank()) {
                    activeDoc = activeDoc?.let { origDoc ->
                        ReadHighlightAligner.mapTranslatedDocument(origDoc, aligned.translatedText, aligned.pairs)
                    }
                    processed = aligned.translatedText
                    wasTranslated = true
                } else {
                    AppLogger.w(TAG, "Translation failed, falling back to original English text.")
                }
            }

            val chunks = TextChunker.splitWithOffsets(processed)
            if (chunks.isEmpty()) {
                finishToIdle(gen, "没有可朗读的文字")
                return
            }

            val chunkClauses = chunks.map { chunk ->
                if (activeDoc != null) {
                    ReadHighlightAligner.buildClausesForChunk(activeDoc, chunk.text, chunk.startOffset)
                } else {
                    emptyList()
                }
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
                    "voice=${settings.edgeVoice}, focus=${settings.audioFocusMode.key}, " +
                    "highlight=${activeDoc != null}, source=$sourceLabel",
            )

            audioPlayer.acquireAudioFocusIfNeeded(settings.audioFocusMode)

            if (settings.engine == TtsEngineType.EDGE) {
                playChunksWithEdgePipeline(gen, chunks, chunkClauses, settings, requestBoundaries = activeDoc != null)
            } else {
                playChunksLocal(gen, chunks, chunkClauses, settings)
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

    private fun trimAndCapDocument(doc: OcrDocument, maxChars: Int): OcrDocument {
        var start = 0
        while (start < doc.text.length && doc.text[start].isWhitespace()) start++
        var end = doc.text.length
        while (end > start && doc.text[end - 1].isWhitespace()) end--
        if (end - start > maxChars) {
            end = start + maxChars
            AppLogger.i(TAG, "Text truncated to $maxChars chars.")
        }
        return OcrDocument(
            text = doc.text.substring(start, end),
            charBoxes = doc.charBoxes.subList(start, end),
            lineIndices = doc.lineIndices.subList(start, end),
        )
    }

    private suspend fun playChunksWithEdgePipeline(
        gen: Long,
        chunks: List<TextChunker.TextChunk>,
        chunkClauses: List<List<HighlightClause>>,
        settings: UserSettings,
        requestBoundaries: Boolean,
    ) {
        val channel = Channel<SynthesizedChunk>(capacity = 1)
        val producer = serviceScope.launch(Dispatchers.IO) {
            try {
                for ((idx, chunk) in chunks.withIndex()) {
                    if (!isGenActive(gen)) break
                    val result = try {
                        EdgeTtsClient.synthesizeWithTimings(
                            text = chunk.text,
                            voiceId = settings.edgeVoice,
                            speechRate = settings.speechRate,
                            requestBoundaries = requestBoundaries,
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        AppLogger.w(TAG, "Edge-TTS failed on chunk ${idx + 1}, will fallback to local TTS", e)
                        null
                    }
                    channel.send(
                        SynthesizedChunk(
                            index = idx,
                            text = chunk.text,
                            clauses = chunkClauses[idx],
                            mp3Bytes = result?.mp3Bytes,
                            wordBoundaries = result?.wordBoundaries.orEmpty(),
                        )
                    )
                }
            } finally {
                channel.close()
            }
        }

        try {
            for (item in channel) {
                if (!isGenActive(gen)) break
                awaitIfPaused()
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
                        val hasClauses = item.clauses.any { it.boxes.isNotEmpty() }
                        audioPlayer.playMp3Bytes(
                            mp3Bytes = item.mp3Bytes,
                            volume = latestSettings.speechVolume,
                            buildTimeline = if (hasClauses) {
                                { durationMs ->
                                    ReadHighlightAligner.buildTimedCues(
                                        chunkText = item.text,
                                        clauses = item.clauses,
                                        wordBoundaries = item.wordBoundaries,
                                        audioDurationMs = durationMs,
                                    )
                                }
                            } else {
                                null
                            },
                            onHighlightBoxes = if (hasClauses) {
                                { boxes ->
                                    if (isGenActive(gen)) {
                                        PlaybackStateStore.updateHighlightBoxes(boxes)
                                    }
                                }
                            } else {
                                null
                            },
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        AppLogger.w(TAG, "MP3 playback failed on chunk ${item.index + 1}, using local fallback", e)
                        if (isGenActive(gen)) {
                            speakChunkViaLocalFallback(gen, item.text, item.clauses, progress, chunks.size, item.index + 1)
                        }
                    }
                } else {
                    speakChunkViaLocalFallback(gen, item.text, item.clauses, progress, chunks.size, item.index + 1)
                }
            }
        } finally {
            producer.cancel()
        }
    }

    private suspend fun speakChunkViaLocalFallback(
        gen: Long,
        chunkText: String,
        clauses: List<HighlightClause>,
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
        speakLocalWithHighlight(gen, chunkText, clauses, latestSettings.speechRate, latestSettings.speechVolume)
    }

    private suspend fun playChunksLocal(
        gen: Long,
        chunks: List<TextChunker.TextChunk>,
        chunkClauses: List<List<HighlightClause>>,
        settings: UserSettings,
    ) {
        for ((idx, chunk) in chunks.withIndex()) {
            if (!isGenActive(gen)) break
            awaitIfPaused()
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
            speakLocalWithHighlight(gen, chunk.text, chunkClauses[idx], settings.speechRate, latestSettings.speechVolume)
        }
    }

    private suspend fun speakLocalWithHighlight(
        gen: Long,
        chunkText: String,
        clauses: List<HighlightClause>,
        speechRate: Float,
        volume: Float,
    ) {
        val visibleClauses = clauses.filter { it.boxes.isNotEmpty() }
        if (visibleClauses.isEmpty()) {
            while (isGenActive(gen)) {
                awaitIfPaused()
                if (!isGenActive(gen)) return
                val res = audioPlayer.speakLocalFallback(chunkText, speechRate, volume)
                if (res == AudioPlaybackManager.LocalTtsResult.COMPLETED) return
            }
            return
        }

        var clauseIdx = 0
        while (clauseIdx < visibleClauses.size && isGenActive(gen)) {
            awaitIfPaused()
            if (!isGenActive(gen)) return

            val sliceStart = visibleClauses[clauseIdx].startInChunk.coerceIn(0, chunkText.length)
            val subText = chunkText.substring(sliceStart)
            if (subText.isBlank()) return

            val remainingClauses = visibleClauses.subList(clauseIdx, visibleClauses.size).map { c ->
                c.copy(
                    startInChunk = (c.startInChunk - sliceStart).coerceAtLeast(0),
                    endInChunk = (c.endInChunk - sliceStart).coerceAtLeast(0),
                )
            }

            val currentRelativeIdx = AtomicInteger(0)
            PlaybackStateStore.updateHighlightBoxes(remainingClauses.first().boxes)
            val receivedRangeCallback = AtomicBoolean(false)

            // 若部分国产系统本地 TTS 引擎不触发 onRangeStart，则用语速估算温和推进高亮
            val fallbackTimerJob = if (remainingClauses.size > 1) {
                serviceScope.launch(Dispatchers.Default) {
                    val estimatedTotalMs = ((subText.length * 235L) / speechRate.coerceAtLeast(0.6f))
                        .toLong()
                        .coerceAtLeast(900L)
                    val cues = ReadHighlightAligner.buildTimedCues(
                        chunkText = subText,
                        clauses = remainingClauses,
                        wordBoundaries = emptyList(),
                        audioDurationMs = estimatedTotalMs,
                    )
                    delay(650L)
                    if (receivedRangeCallback.get() || pausedFlow.value || !isGenActive(gen)) return@launch
                    var elapsed = 650L
                    for (i in 1 until cues.size) {
                        if (receivedRangeCallback.get() || pausedFlow.value || !isGenActive(gen)) break
                        val wait = (cues[i].startMs - elapsed).coerceAtLeast(0L)
                        if (wait > 0L) delay(wait)
                        elapsed = maxOf(elapsed, cues[i].startMs)
                        if (!receivedRangeCallback.get() && !pausedFlow.value && isGenActive(gen)) {
                            currentRelativeIdx.set(i)
                            PlaybackStateStore.updateHighlightBoxes(cues[i].boxes)
                        }
                    }
                }
            } else {
                null
            }

            val result = try {
                audioPlayer.speakLocalFallback(
                    text = subText,
                    speechRate = speechRate,
                    volume = volume,
                    onRangeStart = { start, _ ->
                        receivedRangeCallback.set(true)
                        if (!pausedFlow.value && isGenActive(gen)) {
                            val idx = remainingClauses.indexOfFirst { start in it.startInChunk until it.endInChunk }
                                .takeIf { it >= 0 }
                                ?: remainingClauses.indexOfLast { it.startInChunk <= start }.coerceAtLeast(0)
                            currentRelativeIdx.set(idx)
                            PlaybackStateStore.updateHighlightBoxes(remainingClauses[idx].boxes)
                        }
                    },
                )
            } finally {
                fallbackTimerJob?.cancel()
            }

            if (result == AudioPlaybackManager.LocalTtsResult.COMPLETED) {
                return
            }
            // 暂停后再继续：从当前停留的短句位置重新朗读
            clauseIdx = (clauseIdx + currentRelativeIdx.get()).coerceIn(0, visibleClauses.lastIndex)
        }
    }

    private suspend fun awaitIfPaused() {
        if (pausedFlow.value) {
            pausedFlow.first { !it }
        }
    }

    private fun togglePausePlayback() {
        val state = PlaybackStateStore.uiState.value
        when (state.phase) {
            PlaybackPhase.SPEAKING -> {
                statusBeforePause = state.statusText
                pausedFlow.value = true
                val pausedMp3 = audioPlayer.pause()
                if (!pausedMp3) {
                    audioPlayer.pauseLocalTts()
                }
                PlaybackStateStore.updateState {
                    it.copy(phase = PlaybackPhase.PAUSED, statusText = "已暂停")
                }
                AppLogger.i(TAG, "Playback paused (mp3=$pausedMp3).")
            }

            PlaybackPhase.PAUSED -> {
                pausedFlow.value = false
                val resumedMp3 = audioPlayer.resume()
                PlaybackStateStore.updateState {
                    it.copy(
                        phase = PlaybackPhase.SPEAKING,
                        statusText = statusBeforePause.ifBlank { "正在朗读" },
                    )
                }
                AppLogger.i(TAG, "Playback resumed (mp3=$resumedMp3).")
            }

            PlaybackPhase.PREPARING, PlaybackPhase.IDLE -> Unit
        }
    }

    private fun stopPlaybackAndIdle() {
        val gen = generationCounter.incrementAndGet()
        pausedFlow.value = false
        currentJob?.cancel()
        audioPlayer.stopCurrentPlayback()
        audioPlayer.abandonAudioFocus()
        finishToIdle(gen, "已关闭")
    }

    private fun finishToIdle(gen: Long, statusMessage: String) {
        if (!isGenActive(gen)) return
        pausedFlow.value = false
        audioPlayer.abandonAudioFocus()
        PlaybackStateStore.clearHighlightBoxes()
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
        const val ACTION_TOGGLE_PAUSE = "com.liweimin.ttsreader.action.TOGGLE_PAUSE"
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

        fun speakBitmap(
            context: Context,
            bitmap: Bitmap,
            cropLeft: Int = 0,
            cropTop: Int = 0,
            trackHighlight: Boolean = false,
            source: String = "框选朗读",
        ) {
            PlaybackStateStore.clearHighlightBoxes()
            // 同步切到 PREPARING，避免静止朗读浮层在 Service 启动前短暂看到 IDLE 而误关
            PlaybackStateStore.updateState {
                it.copy(phase = PlaybackPhase.PREPARING, statusText = "正在识别框选文字…")
            }
            PlaybackStateStore.setPendingOcrRequest(
                PendingOcrRequest(
                    bitmap = bitmap,
                    cropLeft = cropLeft,
                    cropTop = cropTop,
                    trackHighlight = trackHighlight,
                )
            )
            val intent = Intent(context, TtsPlaybackService::class.java).apply {
                action = ACTION_SPEAK_BITMAP
                putExtra(EXTRA_SOURCE, source)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun togglePause(context: Context) {
            val intent = Intent(context, TtsPlaybackService::class.java).setAction(ACTION_TOGGLE_PAUSE)
            context.startService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, TtsPlaybackService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }
    }
}
