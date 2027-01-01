package com.liweimin.ttsreader.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.widget.Toast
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
import com.liweimin.ttsreader.core.InteractiveClause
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 语音合成与混音播放前台服务：
 * - 接收框选裁剪后的内存 Bitmap → 本地 PP-OCRv5 识别（含逐字符屏幕坐标）→ 智能中英判断/译读 → Edge-TTS 混音播报；
 * - 无网环境 0ms 秒切本地离线 TTS；
 * - 支持静止画面「指哪读哪」双模式：
 *   - 顺序播放中点任意句 → 立即跳到该句继续往后顺读；
 *   - 暂停状态中点任意句 → 单句点读该句，读完自动停住留在暂停态；再点外侧继续则从下一句接着往后顺读；
 * - 暂停超 5 分钟自动清理兜底，防内存残留。
 */
class TtsPlaybackService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var settingsRepository: SettingsRepository
    private lateinit var audioPlayer: AudioPlaybackManager

    private val generationCounter = AtomicLong(0L)
    private var currentJob: Job? = null
    private var pauseTimeoutJob: Job? = null

    private val pausedFlow = MutableStateFlow(false)
    private val commandVersion = MutableStateFlow(0L)

    @Volatile
    private var statusBeforePause: String = "正在朗读"

    @Volatile
    private var activeGlobalClauses: List<InteractiveClause> = emptyList()

    @Volatile
    private var currentActiveClauseIndex: Int = -1

    @Volatile
    private var lastAuditionedClauseIndex: Int = -1

    @Volatile
    private var pendingJump: JumpRequest? = null

    @Volatile
    private var latestSettings: UserSettings = UserSettings()

    @Volatile
    private var activeDynamicPlaylist: DynamicPlaylist? = null

    @Volatile
    private var activeMp3SynthesizedRate: Float = 1.0f

    private data class JumpRequest(
        val globalClauseIndex: Int,
        val continuous: Boolean,
    )

    private data class ChunkEntry(
        val chunk: TextChunker.TextChunk,
        val clauses: List<HighlightClause>,
        val globalStartIndex: Int,
    )

    private class DynamicPlaylist(
        val useEdgeEngine: Boolean,
        val requestBoundaries: Boolean,
    ) {
        private val lock = Any()
        // 严格串行化同一屏的微软 WebSocket 合成：同一时刻最多只有 1 条在线合成连接，
        // 彻底避免 300ms 内双线并发触发微软免费端点的静默挂起限流。
        private val synthesisMutex = Mutex()
        private val entries = mutableListOf<ChunkEntry>()
        private val synthesisJobs = mutableListOf<CompletableDeferred<SynthesizedChunk>?>()
        private val globalClauses = mutableListOf<InteractiveClause>()
        val isComplete = AtomicBoolean(false)
        private val degradedToLocal = AtomicBoolean(false)
        private val recordedScreenFallback = AtomicBoolean(false)

        fun isEdgeActive(): Boolean = useEdgeEngine && !degradedToLocal.get()

        fun appendStage(
            chunks: List<TextChunker.TextChunk>,
            activeDoc: OcrDocument?,
        ): List<InteractiveClause> = synchronized(lock) {
            for (chunk in chunks) {
                val chunkIdx = entries.size
                val globalStart = globalClauses.size
                val visible = if (activeDoc != null) {
                    ReadHighlightAligner.buildClausesForChunk(activeDoc, chunk.text, chunk.startOffset)
                        .filter { it.boxes.isNotEmpty() }
                } else {
                    emptyList()
                }
                entries.add(ChunkEntry(chunk, visible, globalStart))
                synthesisJobs.add(null)
                for ((localIdx, clause) in visible.withIndex()) {
                    globalClauses.add(
                        InteractiveClause(
                            globalIndex = globalClauses.size,
                            chunkIndex = chunkIdx,
                            clauseIndexInChunk = localIdx,
                            text = clause.text,
                            boxes = clause.boxes,
                        )
                    )
                }
            }
            globalClauses.toList()
        }

        fun size(): Int = synchronized(lock) { entries.size }

        fun getOrNull(index: Int): ChunkEntry? = synchronized(lock) { entries.getOrNull(index) }

        /** 切换语速后清空旧语速合成缓存，确保当前屏立刻按新语速重新原生合成发声。 */
        fun invalidateSynthesisCache() = synchronized(lock) {
            for (i in synthesisJobs.indices) {
                synthesisJobs[i]?.cancel()
                synthesisJobs[i] = null
            }
        }

        fun getOrStartSynthesis(
            idx: Int,
            scope: CoroutineScope,
            voiceId: String,
            speechRate: Float,
            isOnline: () -> Boolean,
            isFirstChunk: Boolean = (idx == 0),
        ): CompletableDeferred<SynthesizedChunk>? = synchronized(lock) {
            if (idx !in entries.indices) return null
            synthesisJobs[idx]?.let { return it }
            val chunkText = entries[idx].chunk.text
            val deferred = CompletableDeferred<SynthesizedChunk>()
            synthesisJobs[idx] = deferred
            scope.launch(Dispatchers.IO) {
                val result = try {
                    synthesisMutex.withLock {
                        if (!isEdgeActive() || !isOnline()) {
                            SynthesizedChunk(null, emptyList())
                        } else {
                            val res = EdgeTtsClient.synthesizeWithTimings(
                                text = chunkText,
                                voiceId = voiceId,
                                speechRate = speechRate,
                                requestBoundaries = requestBoundaries,
                                isFirstChunk = isFirstChunk,
                            )
                            EdgeTtsClient.recordScreenSuccess()
                            SynthesizedChunk(res.mp3Bytes, res.wordBoundaries, synthesizedRate = speechRate)
                        }
                    }
                } catch (e: CancellationException) {
                    deferred.cancel(e)
                    throw e
                } catch (e: Exception) {
                    // 本屏一旦出现微软超时/故障，立即降级本屏剩余分片走本地离线语音，避免每段反复卡 6 秒；
                    // 下一屏截屏会自动恢复尝试微软（若连续 2 屏均超时则自动冷却 2 分钟）。
                    degradedToLocal.set(true)
                    val enteredCooldown = if (recordedScreenFallback.compareAndSet(false, true) && isOnline()) {
                        EdgeTtsClient.recordScreenFallback()
                    } else {
                        false
                    }
                    if (enteredCooldown) {
                        AppLogger.w(TAG, "Edge-TTS failed on chunk ${idx + 1} (${e.message}); falling back to local TTS and entering 2-min cooldown.")
                    } else {
                        AppLogger.w(TAG, "Edge-TTS failed on chunk ${idx + 1} (${e.message}); falling back to local TTS for this screen.")
                    }
                    SynthesizedChunk(null, emptyList())
                }
                deferred.complete(result)
            }
            deferred
        }
    }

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
            ACTION_TAP_CLAUSE -> {
                val idx = intent.getIntExtra(EXTRA_CLAUSE_INDEX, -1)
                if (idx >= 0) {
                    handleTapClause(idx)
                }
            }

            ACTION_SET_SPEECH_RATE -> {
                val rate = intent.getFloatExtra(EXTRA_SPEECH_RATE, -1f)
                if (rate in 0.6f..2.0f) {
                    handleSetSpeechRateAndResume(rate)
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
        cancelPauseTimeout()
        resetInteractiveState()
        currentJob?.cancel()
        audioPlayer.release()
        serviceScope.cancel()
        PlaybackStateStore.clearReadingSessionData()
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
        cancelPauseTimeout()
        resetInteractiveState()
        PlaybackStateStore.clearReadingSessionData()
        PlaybackStateStore.updateState { it.copy(phase = PlaybackPhase.IDLE, statusText = statusMessage) }
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        stopSelf()
    }

    private data class SynthesizedChunk(
        val mp3Bytes: ByteArray?,
        val wordBoundaries: List<WordTiming>,
        val synthesizedRate: Float = 1.0f,
    )

    private fun startBitmapOcrPipeline(request: PendingOcrRequest, sourceLabel: String) {
        val gen = generationCounter.incrementAndGet()
        cancelPauseTimeout()
        resetInteractiveState()
        currentJob?.cancel()
        audioPlayer.stopCurrentPlayback()
        PlaybackStateStore.clearReadingSessionData()

        ensureForeground("正在离线识别屏幕文字…")
        PlaybackStateStore.updateState {
            it.copy(
                phase = PlaybackPhase.PREPARING,
                statusText = "正在极速识别屏幕文字…",
            )
        }

        currentJob = serviceScope.launch(Dispatchers.IO) {
            var playbackJob: Job? = null
            var bitmapRecycled = false
            try {
                val settings = settingsRepository.getCurrent()
                latestSettings = settings
                val online = isNetworkAvailable()
                val edgeAllowedByHealth = EdgeTtsClient.shouldUseEdgeNow()
                val useEdgeEngine = settings.engine == TtsEngineType.EDGE && online && edgeAllowedByHealth
                if (useEdgeEngine) {
                    // 截屏跑 OCR 期间并行预热 Edge-TTS DNS/TLS 连接，首句合成再快一拍
                    launch(Dispatchers.IO) { EdgeTtsClient.prewarmConnection() }
                } else if (settings.engine == TtsEngineType.EDGE && !online) {
                    AppLogger.i(TAG, "No active internet connection detected; switching immediately to local offline TTS.")
                } else if (settings.engine == TtsEngineType.EDGE && !edgeAllowedByHealth) {
                    AppLogger.i(
                        TAG,
                        "Edge-TTS in cooldown (${EdgeTtsClient.remainingCooldownSeconds()}s left); using local offline TTS directly.",
                    )
                }

                val playlist = DynamicPlaylist(
                    useEdgeEngine = useEdgeEngine,
                    requestBoundaries = request.trackHighlight,
                )
                activeDynamicPlaylist = playlist
                var remainingMaxChars = settings.maxChars
                val accumulatedSpoken = StringBuilder()
                var anyTranslated = false

                suspend fun prepareAndAppendStage(rawDoc: OcrDocument, isStage1: Boolean): Int {
                    if (!isGenActive(gen) || rawDoc.text.isBlank() || remainingMaxChars <= 0) return 0
                    var activeDoc: OcrDocument = trimAndCapDocument(rawDoc, remainingMaxChars)
                    var processed = activeDoc.text
                    if (processed.isBlank()) return 0
                    remainingMaxChars = (remainingMaxChars - processed.length).coerceAtLeast(0)

                    if (online && settings.enableAutoTranslation && TextTranslator.isMostlyEnglish(processed)) {
                        if (isStage1) {
                            PlaybackStateStore.updateState {
                                it.copy(phase = PlaybackPhase.PREPARING, statusText = "检测到英文，正在翻译…")
                            }
                        }
                        val translated = TextTranslator.translateMixedDocument(activeDoc)
                        if (!isGenActive(gen)) return 0
                        if (translated != null && translated.translatedAny && translated.document.text.isNotBlank()) {
                            activeDoc = translated.document
                            processed = translated.document.text
                            anyTranslated = true
                        }
                    }

                    // 第 1 段采用精简整片抢跑（110 字内不拆小尾巴，避免 71~95 字多劈出 20 字孤儿片多连微软与多一次切段音乐微顿）；
                    // 第 2 段采用完整大段减少网络请求次数
                    val chunks = if (isStage1) {
                        TextChunker.splitWithOffsets(processed, firstChunkTarget = 82, nextChunkTarget = 300)
                    } else {
                        TextChunker.splitWithOffsets(processed, firstChunkTarget = 300, nextChunkTarget = 300)
                    }
                    if (chunks.isEmpty()) return 0

                    val addedStartIdx = playlist.size()
                    val allClauses = playlist.appendStage(chunks, if (request.trackHighlight) activeDoc else null)
                    activeGlobalClauses = allClauses
                    PlaybackStateStore.updateInteractiveClauses(allClauses)

                    if (accumulatedSpoken.isNotEmpty()) accumulatedSpoken.append('\n')
                    accumulatedSpoken.append(processed)
                    val totalNow = playlist.size()
                    PlaybackStateStore.updateState {
                        it.copy(
                            spokenText = accumulatedSpoken.toString(),
                            wasTranslated = anyTranslated,
                            totalChunks = totalNow,
                        )
                    }
                    // 后台第 2 段 OCR 到达时顺序排入串行合成队列（受 synthesisMutex 保护，等第 1 片完成后立即自动接力预合成，绝不同时双连微软）
                    if (!isStage1 && playlist.isEdgeActive() && chunks.isNotEmpty()) {
                        val stage2EndIdx = addedStartIdx + chunks.size
                        serviceScope.launch(Dispatchers.IO) {
                            for (prefetchIdx in addedStartIdx until stage2EndIdx) {
                                if (!isGenActive(gen) || !playlist.isEdgeActive()) break
                                val job = playlist.getOrStartSynthesis(
                                    idx = prefetchIdx,
                                    scope = serviceScope,
                                    voiceId = latestSettings.edgeVoice,
                                    speechRate = latestSettings.speechRate,
                                    isOnline = ::isNetworkAvailable,
                                    isFirstChunk = false,
                                )
                                AppLogger.i(TAG, "Queued stage2 TTS chunk #${prefetchIdx + 1}/$stage2EndIdx for serial background prefetch.")
                                try {
                                    val res = job?.await()
                                    if (isGenActive(gen) && res?.mp3Bytes != null) {
                                        AppLogger.i(TAG, "Stage2 TTS chunk #${prefetchIdx + 1}/$stage2EndIdx cached in RAM.")
                                    }
                                } catch (_: CancellationException) {
                                    break
                                } catch (_: Exception) {
                                }
                            }
                        }
                    }
                    signalCommand()
                    return chunks.size
                }

                val stage2Doc = ImageOcrHelper.recognizeBitmapStaged(
                    context = applicationContext,
                    bitmap = request.bitmap,
                    offsetX = request.cropLeft,
                    offsetY = request.cropTop,
                    onStage1Ready = { stage1Doc, hasMore ->
                        if (!isGenActive(gen)) return@recognizeBitmapStaged
                        PlaybackStateStore.setOcrMorePending(hasMore)
                        val added = prepareAndAppendStage(stage1Doc, isStage1 = true)
                        if (added > 0 && isGenActive(gen)) {
                            PlaybackStateStore.updateState {
                                it.copy(
                                    phase = PlaybackPhase.PREPARING,
                                    statusText = when {
                                        useEdgeEngine -> "正在合成语音…"
                                        !online -> "无网 · 离线语音准备中…"
                                        !edgeAllowedByHealth -> "本地语音准备中…"
                                        else -> "离线语音准备中…"
                                    },
                                    currentChunk = 1,
                                    totalChunks = playlist.size(),
                                )
                            }
                            AppLogger.i(
                                TAG,
                                "Speaking stage1 ${stage1Doc.text.length} chars (chunks=${playlist.size()}, clauses=${activeGlobalClauses.size}, hasMore=$hasMore) " +
                                    "via ${if (useEdgeEngine) "edge" else "local"}, voice=${settings.edgeVoice}, " +
                                    "focus=${settings.audioFocusMode.key}, highlight=${request.trackHighlight}, online=$online, source=$sourceLabel",
                            )
                            audioPlayer.acquireAudioFocusIfNeeded(settings.audioFocusMode)
                            // 立刻并发启动第 1 段合成与播放，与后台第 2 段 OCR 识别完全并行重叠！
                            playbackJob = launch(Dispatchers.IO) {
                                playDynamicPlaylist(gen, playlist, settings)
                            }
                        }
                    },
                )

                // OCR 已全部用完裁剪图，立即释放内存（无需等到播放结束）
                if (!request.bitmap.isRecycled) {
                    request.bitmap.recycle()
                }
                bitmapRecycled = true

                if (!isGenActive(gen)) {
                    playbackJob?.cancel()
                    return@launch
                }

                if (stage2Doc != null && stage2Doc.text.isNotBlank()) {
                    val added2 = prepareAndAppendStage(stage2Doc, isStage1 = false)
                    AppLogger.i(
                        TAG,
                        "Appended stage2 ${stage2Doc.text.length} chars (+$added2 chunks, totalChunks=${playlist.size()}, totalClauses=${activeGlobalClauses.size}).",
                    )
                }

                playlist.isComplete.set(true)
                PlaybackStateStore.setOcrMorePending(false)
                signalCommand()

                if (playbackJob == null) {
                    if (playlist.size() > 0 && isGenActive(gen)) {
                        audioPlayer.acquireAudioFocusIfNeeded(settings.audioFocusMode)
                        playbackJob = launch(Dispatchers.IO) {
                            playDynamicPlaylist(gen, playlist, settings)
                        }
                    } else {
                        AppLogger.w(TAG, "No text recognized from captured region.")
                        val emptyMsg = if (sourceLabel == "框选朗读") "框选区域未识别到文字" else "当前屏幕未识别到文字"
                        finishToIdle(gen, emptyMsg)
                        return@launch
                    }
                }

                playbackJob?.join()
                if (isGenActive(gen)) {
                    finishToIdle(gen, "朗读完成")
                }
            } catch (e: CancellationException) {
                playbackJob?.cancel()
                AppLogger.i(TAG, "Playback gen=$gen cancelled.")
                throw e
            } catch (e: Exception) {
                playbackJob?.cancel()
                AppLogger.e(TAG, "Region OCR pipeline failed", e)
                if (isGenActive(gen)) {
                    finishToIdle(gen, "截屏识字失败")
                }
            } finally {
                PlaybackStateStore.setOcrMorePending(false)
                if (!bitmapRecycled && !request.bitmap.isRecycled) {
                    request.bitmap.recycle()
                }
                if (isGenActive(gen)) {
                    audioPlayer.abandonAudioFocus()
                }
            }
        }
    }

    /**
     * 支持两段式动态追加分片的可跳转播放器：
     * - 顺序播放时自动预合成下一片；
     * - 无论播放中还是暂停态，点任意句子都立刻无缝跳到该句并连续往后读；
     * - 若第 1 段已播完而后台第 2 段还在最后几百毫秒收尾，则安静等待唤醒后继续无缝衔接。
     */
    private suspend fun playDynamicPlaylist(
        gen: Long,
        playlist: DynamicPlaylist,
        settings: UserSettings,
    ) {
        var currentChunkIdx = 0
        var startClauseLocalIdx = 0

        while (isGenActive(gen)) {
            val jump = consumePendingJump()
            if (jump != null) {
                val target = activeGlobalClauses.getOrNull(jump.globalClauseIndex)
                if (target != null) {
                    currentChunkIdx = target.chunkIndex
                    startClauseLocalIdx = target.clauseIndexInChunk
                }
            }

            if (pausedFlow.value) {
                awaitResumeOrCommand()
                continue
            }
            if (!isGenActive(gen)) break

            val entry = playlist.getOrNull(currentChunkIdx)
            if (entry == null) {
                if (!playlist.isComplete.get()) {
                    awaitPlaylistUpdateOrCommand(playlist, currentChunkIdx)
                    continue
                }
                if (pausedFlow.value) {
                    awaitResumeOrCommand()
                    continue
                }
                break
            }

            val totalNow = playlist.size()
            val progress = "${currentChunkIdx + 1}/$totalNow"
            val chunk = entry.chunk
            val clauses = entry.clauses
            val globalStart = entry.globalStartIndex

            // 仅先合成当前待播分片（串行队列会在当前片一完成后立刻自动接力预合成下一片，避免首句发声前并发双连）
            val synthesized = if (playlist.isEdgeActive()) {
                val deferred = playlist.getOrStartSynthesis(
                    idx = currentChunkIdx,
                    scope = serviceScope,
                    voiceId = latestSettings.edgeVoice,
                    speechRate = latestSettings.speechRate,
                    isOnline = ::isNetworkAvailable,
                    isFirstChunk = (currentChunkIdx == 0),
                )
                if (deferred != null) {
                    awaitSynthesisOrJump(deferred, gen)
                } else {
                    null
                }
            } else {
                null
            }
            if (!isGenActive(gen)) break

            // 合成等待期间如果用户触发了跳句，立刻切去目标句
            if (pendingJump != null) {
                continue
            }
            if (pausedFlow.value) {
                awaitResumeOrCommand()
                continue
            }

            // 当前片已合成完毕即将开口：立刻排入下一片后台串行预合成（此时零并发，且提前 10 秒缓好）
            if (playlist.isEdgeActive() && currentChunkIdx + 1 < totalNow) {
                playlist.getOrStartSynthesis(
                    idx = currentChunkIdx + 1,
                    scope = serviceScope,
                    voiceId = latestSettings.edgeVoice,
                    speechRate = latestSettings.speechRate,
                    isOnline = ::isNetworkAvailable,
                    isFirstChunk = false,
                )
            }

            val mp3Bytes = synthesized?.mp3Bytes
            if (mp3Bytes != null) {
                activeMp3SynthesizedRate = synthesized.synthesizedRate
                val relativeSpeed = AudioPlaybackManager.computeRelativePlaybackSpeed(
                    targetRate = latestSettings.speechRate,
                    synthesizedRate = synthesized.synthesizedRate,
                )
                PlaybackStateStore.updateState {
                    it.copy(
                        phase = PlaybackPhase.SPEAKING,
                        statusText = "正在朗读 ($progress)",
                        currentChunk = currentChunkIdx + 1,
                        totalChunks = playlist.size(),
                    )
                }
                val result = try {
                    val hasClauses = clauses.isNotEmpty()
                    audioPlayer.playMp3Bytes(
                        mp3Bytes = mp3Bytes,
                        volume = latestSettings.speechVolume,
                        playbackSpeed = relativeSpeed,
                        startCueIndex = startClauseLocalIdx,
                        singleCueOnly = false,
                        buildTimeline = if (hasClauses) {
                            { durationMs ->
                                ReadHighlightAligner.buildTimedCues(
                                    chunkText = chunk.text,
                                    clauses = clauses,
                                    wordBoundaries = synthesized.wordBoundaries,
                                    audioDurationMs = durationMs,
                                    globalStartIndex = globalStart,
                                )
                            }
                        } else {
                            null
                        },
                        onCueChanged = if (hasClauses) {
                            { cue ->
                                if (isGenActive(gen)) {
                                    currentActiveClauseIndex = cue.globalClauseIndex
                                    PlaybackStateStore.updateHighlightBoxes(cue.boxes)
                                }
                            }
                        } else {
                            null
                        },
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLogger.w(TAG, "MP3 playback failed on chunk ${currentChunkIdx + 1}, using local fallback", e)
                    if (isGenActive(gen)) {
                        playLocalChunkRange(
                            gen = gen,
                            chunkText = chunk.text,
                            clauses = clauses,
                            globalStartIndex = globalStart,
                            startClauseLocalIdx = startClauseLocalIdx,
                            singleClauseOnly = false,
                            progress = progress,
                            currentChunk = currentChunkIdx + 1,
                            totalChunks = playlist.size(),
                            labelPrefix = "离线降级朗读",
                        )
                    } else {
                        AudioPlaybackManager.Mp3PlayResult.COMPLETED
                    }
                }

                if (result == AudioPlaybackManager.Mp3PlayResult.INTERRUPTED_FOR_JUMP) {
                    startClauseLocalIdx = 0
                    continue
                }
            } else {
                val localResult = playLocalChunkRange(
                    gen = gen,
                    chunkText = chunk.text,
                    clauses = clauses,
                    globalStartIndex = globalStart,
                    startClauseLocalIdx = startClauseLocalIdx,
                    singleClauseOnly = false,
                    progress = progress,
                    currentChunk = currentChunkIdx + 1,
                    totalChunks = playlist.size(),
                    labelPrefix = if (settings.engine == TtsEngineType.LOCAL) "本地朗读中" else "离线直读",
                )
                if (localResult == AudioPlaybackManager.Mp3PlayResult.INTERRUPTED_FOR_JUMP) {
                    startClauseLocalIdx = 0
                    continue
                }
            }

            currentChunkIdx++
            startClauseLocalIdx = 0
        }
    }

    /**
     * 等待指定分片合成完成；若等待期间用户点击了其他句子（触发跳句）或暂停/停止，则 0ms 立刻唤醒不死等旧分片。
     */
    private suspend fun awaitSynthesisOrJump(
        deferred: CompletableDeferred<SynthesizedChunk>,
        gen: Long,
    ): SynthesizedChunk? {
        if (deferred.isCompleted) {
            return runCatching { deferred.await() }.getOrNull()
        }
        val cmdSnapshot = commandVersion.value
        val jumpSignal = CompletableDeferred<Unit>()
        val watcher = serviceScope.launch {
            try {
                commandVersion.first {
                    it != cmdSnapshot && (pendingJump != null || pausedFlow.value || !isGenActive(gen))
                }
                jumpSignal.complete(Unit)
            } catch (_: CancellationException) {
            }
        }
        return try {
            select<SynthesizedChunk?> {
                deferred.onAwait { it }
                jumpSignal.onAwait { null }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } finally {
            watcher.cancel()
        }
    }

    private suspend fun awaitPlaylistUpdateOrCommand(playlist: DynamicPlaylist, neededIdx: Int) {
        val snapshot = commandVersion.value
        if (playlist.size() > neededIdx || playlist.isComplete.get() || pendingJump != null) return
        commandVersion.first {
            it != snapshot || playlist.size() > neededIdx || playlist.isComplete.get() || pendingJump != null
        }
    }

    private fun startSpeakPipeline(rawText: String, sourceLabel: String) {
        val gen = generationCounter.incrementAndGet()
        cancelPauseTimeout()
        resetInteractiveState()
        currentJob?.cancel()
        audioPlayer.stopCurrentPlayback()
        PlaybackStateStore.clearReadingSessionData()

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

            val online = isNetworkAvailable()
            var wasTranslated = false
            if (online && settings.enableAutoTranslation && TextTranslator.isMostlyEnglish(processed)) {
                PlaybackStateStore.updateState {
                    it.copy(phase = PlaybackPhase.PREPARING, statusText = "检测到英文，正在翻译…")
                }
                if (activeDoc != null) {
                    val translated = TextTranslator.translateMixedDocument(activeDoc)
                    if (!isGenActive(gen)) return
                    if (translated != null && translated.translatedAny && translated.document.text.isNotBlank()) {
                        activeDoc = translated.document
                        processed = translated.document.text
                        wasTranslated = true
                    } else {
                        AppLogger.w(TAG, "Translation failed, falling back to original English text.")
                    }
                } else {
                    val (translatedPlain, didTranslate) = TextTranslator.translateMixedPlainText(processed)
                    if (!isGenActive(gen)) return
                    if (didTranslate && translatedPlain.isNotBlank()) {
                        processed = translatedPlain
                        wasTranslated = true
                    } else {
                        AppLogger.w(TAG, "Translation failed, falling back to original English text.")
                    }
                }
            }

            val chunks = TextChunker.splitWithOffsets(processed)
            if (chunks.isEmpty()) {
                finishToIdle(gen, "没有可朗读的文字")
                return
            }

            // 为每个分片构建短句，并扁平化生成全局可点击短句索引（供「指哪读哪」命中）
            val chunkVisibleClauses = ArrayList<List<HighlightClause>>(chunks.size)
            val chunkGlobalStartIndices = IntArray(chunks.size)
            val flatInteractive = mutableListOf<InteractiveClause>()

            for ((chunkIdx, chunk) in chunks.withIndex()) {
                chunkGlobalStartIndices[chunkIdx] = flatInteractive.size
                val visible = if (activeDoc != null) {
                    ReadHighlightAligner.buildClausesForChunk(activeDoc, chunk.text, chunk.startOffset)
                        .filter { it.boxes.isNotEmpty() }
                } else {
                    emptyList()
                }
                chunkVisibleClauses.add(visible)
                for ((localIdx, clause) in visible.withIndex()) {
                    flatInteractive.add(
                        InteractiveClause(
                            globalIndex = flatInteractive.size,
                            chunkIndex = chunkIdx,
                            clauseIndexInChunk = localIdx,
                            text = clause.text,
                            boxes = clause.boxes,
                        )
                    )
                }
            }
            activeGlobalClauses = flatInteractive
            PlaybackStateStore.updateInteractiveClauses(flatInteractive)

            val isVoiceAudition = sourceLabel == "音色试听"
            val edgeAllowedByHealth = EdgeTtsClient.shouldUseEdgeNow()
            val useEdgeEngine = settings.engine == TtsEngineType.EDGE && online && edgeAllowedByHealth
            if (settings.engine == TtsEngineType.EDGE && !online) {
                AppLogger.i(TAG, "No active internet connection detected; switching immediately to local offline TTS.")
                if (isVoiceAudition) {
                    showShortToast("当前无网，已使用手机本地音色试听")
                }
            } else if (settings.engine == TtsEngineType.EDGE && !edgeAllowedByHealth) {
                AppLogger.i(
                    TAG,
                    "Edge-TTS in cooldown (${EdgeTtsClient.remainingCooldownSeconds()}s left); using local offline TTS directly.",
                )
            }

            PlaybackStateStore.updateState {
                it.copy(
                    phase = PlaybackPhase.PREPARING,
                    statusText = when {
                        useEdgeEngine && isVoiceAudition -> "正在连接微软音色试听…"
                        useEdgeEngine -> "正在合成语音…"
                        !online && isVoiceAudition -> "无网 · 本地音色试听"
                        else -> "离线直读准备中…"
                    },
                    spokenText = processed,
                    wasTranslated = wasTranslated,
                    currentChunk = 1,
                    totalChunks = chunks.size,
                )
            }

            AppLogger.i(
                TAG,
                "Speaking ${processed.length} chars (${chunks.size} chunks, ${flatInteractive.size} clauses) " +
                    "via ${if (useEdgeEngine) "edge" else "local"}, voice=${settings.edgeVoice}, " +
                    "focus=${settings.audioFocusMode.key}, highlight=${activeDoc != null}, online=$online, source=$sourceLabel",
            )

            audioPlayer.acquireAudioFocusIfNeeded(settings.audioFocusMode)

            playIndexedChunks(
                gen = gen,
                chunks = chunks,
                chunkClauses = chunkVisibleClauses,
                chunkGlobalStartIndices = chunkGlobalStartIndices,
                settings = settings,
                useEdgeEngine = useEdgeEngine,
                requestBoundaries = activeDoc != null,
                isVoiceAudition = isVoiceAudition,
            )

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

    /**
     * 可跳转、带片内音频缓存的分片播放器：
     * - 顺序播放时自动预合成下一片（保持零停顿体验）；
     * - 支持任意向前/向后跨片跳转连读与暂停态单句点读；
     * - 无网或 Edge 失败时自动回退本地离线 TTS，且同样支持单句点读与跳读。
     */
    private suspend fun playIndexedChunks(
        gen: Long,
        chunks: List<TextChunker.TextChunk>,
        chunkClauses: List<List<HighlightClause>>,
        chunkGlobalStartIndices: IntArray,
        settings: UserSettings,
        useEdgeEngine: Boolean,
        requestBoundaries: Boolean,
        isVoiceAudition: Boolean = false,
    ) {
        val cacheLock = Any()
        val synthesisJobs = arrayOfNulls<CompletableDeferred<SynthesizedChunk>>(chunks.size)
        val auditionFallbackNotified = AtomicBoolean(false)

        fun getOrStartSynthesis(idx: Int): CompletableDeferred<SynthesizedChunk> {
            synchronized(cacheLock) {
                synthesisJobs[idx]?.let { return it }
                val deferred = CompletableDeferred<SynthesizedChunk>()
                synthesisJobs[idx] = deferred
                serviceScope.launch(Dispatchers.IO) {
                    val result = try {
                        if (!useEdgeEngine || !isNetworkAvailable()) {
                            SynthesizedChunk(null, emptyList())
                        } else {
                            val res = EdgeTtsClient.synthesizeWithTimings(
                                text = chunks[idx].text,
                                voiceId = settings.edgeVoice,
                                speechRate = settings.speechRate,
                                requestBoundaries = requestBoundaries,
                                isFirstChunk = (idx == 0),
                            )
                            EdgeTtsClient.recordScreenSuccess()
                            SynthesizedChunk(res.mp3Bytes, res.wordBoundaries, synthesizedRate = settings.speechRate)
                        }
                    } catch (e: CancellationException) {
                        deferred.cancel(e)
                        throw e
                    } catch (e: Exception) {
                        AppLogger.w(TAG, "Edge-TTS failed on chunk ${idx + 1}, will fallback to local TTS", e)
                        if (isVoiceAudition && isGenActive(gen) && auditionFallbackNotified.compareAndSet(false, true)) {
                            showShortToast("微软语音超时，当前为手机本地音色")
                        }
                        SynthesizedChunk(null, emptyList())
                    }
                    deferred.complete(result)
                }
                return deferred
            }
        }

        var currentChunkIdx = 0
        var startClauseLocalIdx = 0
        var singleClauseOnly = false

        while (isGenActive(gen)) {
            // 先检查是否有待处理的跳句请求
            val jump = consumePendingJump()
            if (jump != null) {
                val target = activeGlobalClauses.getOrNull(jump.globalClauseIndex)
                if (target != null) {
                    currentChunkIdx = target.chunkIndex
                    startClauseLocalIdx = target.clauseIndexInChunk
                    singleClauseOnly = !jump.continuous
                }
            }

            if (currentChunkIdx !in chunks.indices) {
                // 若当前处于暂停单句点读状态，留在循环等待用户再点或继续，不提前退出
                if (pausedFlow.value) {
                    awaitResumeOrCommand()
                    continue
                }
                break
            }

            if (!singleClauseOnly && pausedFlow.value) {
                awaitResumeOrCommand()
                continue
            }
            if (!isGenActive(gen)) break

            val chunk = chunks[currentChunkIdx]
            val clauses = chunkClauses[currentChunkIdx]
            val globalStart = chunkGlobalStartIndices[currentChunkIdx]
            val progress = "${currentChunkIdx + 1}/${chunks.size}"

            // 预合成下一片（保持零间隔流水线）
            if (useEdgeEngine && !singleClauseOnly && currentChunkIdx + 1 < chunks.size) {
                getOrStartSynthesis(currentChunkIdx + 1)
            }

            val synthesized = if (useEdgeEngine) getOrStartSynthesis(currentChunkIdx).await() else null
            if (!isGenActive(gen)) break

            val mp3Bytes = synthesized?.mp3Bytes
            if (mp3Bytes != null) {
                activeMp3SynthesizedRate = synthesized.synthesizedRate
                val relativeSpeed = AudioPlaybackManager.computeRelativePlaybackSpeed(
                    targetRate = latestSettings.speechRate,
                    synthesizedRate = synthesized.synthesizedRate,
                )
                if (!singleClauseOnly) {
                    PlaybackStateStore.updateState {
                        it.copy(
                            phase = PlaybackPhase.SPEAKING,
                            statusText = if (isVoiceAudition) "微软音色试听中 ($progress)" else "正在朗读 ($progress)",
                            currentChunk = currentChunkIdx + 1,
                            totalChunks = chunks.size,
                        )
                    }
                }
                val result = try {
                    val hasClauses = clauses.isNotEmpty()
                    audioPlayer.playMp3Bytes(
                        mp3Bytes = mp3Bytes,
                        volume = latestSettings.speechVolume,
                        playbackSpeed = relativeSpeed,
                        startCueIndex = startClauseLocalIdx,
                        singleCueOnly = singleClauseOnly,
                        buildTimeline = if (hasClauses) {
                            { durationMs ->
                                ReadHighlightAligner.buildTimedCues(
                                    chunkText = chunk.text,
                                    clauses = clauses,
                                    wordBoundaries = synthesized.wordBoundaries,
                                    audioDurationMs = durationMs,
                                    globalStartIndex = globalStart,
                                )
                            }
                        } else {
                            null
                        },
                        onCueChanged = if (hasClauses) {
                            { cue ->
                                if (isGenActive(gen)) {
                                    currentActiveClauseIndex = cue.globalClauseIndex
                                    PlaybackStateStore.updateHighlightBoxes(cue.boxes)
                                }
                            }
                        } else {
                            null
                        },
                        onSingleAuditionFinished = { cue ->
                            if (isGenActive(gen)) {
                                lastAuditionedClauseIndex = cue.globalClauseIndex
                                pausedFlow.value = true
                                schedulePauseTimeout()
                                PlaybackStateStore.updateState {
                                    it.copy(phase = PlaybackPhase.PAUSED, statusText = "已暂停")
                                }
                            }
                        },
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLogger.w(TAG, "MP3 playback failed on chunk ${currentChunkIdx + 1}, using local fallback", e)
                    if (isGenActive(gen)) {
                        playLocalChunkRange(
                            gen = gen,
                            chunkText = chunk.text,
                            clauses = clauses,
                            startClauseLocalIdx = startClauseLocalIdx,
                            singleClauseOnly = singleClauseOnly,
                            progress = progress,
                            currentChunk = currentChunkIdx + 1,
                            totalChunks = chunks.size,
                            labelPrefix = "离线降级朗读",
                        )
                    } else {
                        AudioPlaybackManager.Mp3PlayResult.COMPLETED
                    }
                }

                if (result == AudioPlaybackManager.Mp3PlayResult.INTERRUPTED_FOR_JUMP) {
                    startClauseLocalIdx = 0
                    singleClauseOnly = false
                    continue
                }
            } else {
                val fallbackLabel = when {
                    settings.engine == TtsEngineType.LOCAL -> "本地朗读中"
                    isVoiceAudition && useEdgeEngine -> "微软超时 · 本地音色"
                    isVoiceAudition -> "无网 · 本地音色"
                    else -> "离线直读"
                }
                val localResult = playLocalChunkRange(
                    gen = gen,
                    chunkText = chunk.text,
                    clauses = clauses,
                    startClauseLocalIdx = startClauseLocalIdx,
                    singleClauseOnly = singleClauseOnly,
                    progress = progress,
                    currentChunk = currentChunkIdx + 1,
                    totalChunks = chunks.size,
                    labelPrefix = fallbackLabel,
                )
                if (localResult == AudioPlaybackManager.Mp3PlayResult.INTERRUPTED_FOR_JUMP) {
                    startClauseLocalIdx = 0
                    singleClauseOnly = false
                    continue
                }
            }

            if (singleClauseOnly) {
                // 单句点读结束（本地 TTS 分支）：回到暂停态等待下次操作
                singleClauseOnly = false
                pausedFlow.value = true
                schedulePauseTimeout()
                PlaybackStateStore.updateState {
                    it.copy(phase = PlaybackPhase.PAUSED, statusText = "已暂停")
                }
                awaitResumeOrCommand()
                continue
            }

            currentChunkIdx++
            startClauseLocalIdx = 0
        }
    }

    private suspend fun playLocalChunkRange(
        gen: Long,
        chunkText: String,
        clauses: List<HighlightClause>,
        globalStartIndex: Int = 0,
        startClauseLocalIdx: Int,
        singleClauseOnly: Boolean,
        progress: String,
        currentChunk: Int,
        totalChunks: Int,
        labelPrefix: String,
    ): AudioPlaybackManager.Mp3PlayResult {
        if (!singleClauseOnly) {
            PlaybackStateStore.updateState {
                it.copy(
                    phase = PlaybackPhase.SPEAKING,
                    statusText = "$labelPrefix ($progress)",
                    currentChunk = currentChunk,
                    totalChunks = totalChunks,
                )
            }
        }

        if (clauses.isEmpty()) {
            while (isGenActive(gen)) {
                if (pendingJump != null) return AudioPlaybackManager.Mp3PlayResult.INTERRUPTED_FOR_JUMP
                if (pausedFlow.value) {
                    awaitResumeOrCommand()
                    continue
                }
                val res = audioPlayer.speakLocalFallback(chunkText, latestSettings.speechRate, latestSettings.speechVolume)
                if (res == AudioPlaybackManager.LocalTtsResult.COMPLETED) return AudioPlaybackManager.Mp3PlayResult.COMPLETED
            }
            return AudioPlaybackManager.Mp3PlayResult.COMPLETED
        }

        // 单句点读模式（本地 TTS）：仅朗读这 1 句并停住
        if (singleClauseOnly) {
            val targetClause = clauses.getOrNull(startClauseLocalIdx.coerceIn(0, clauses.lastIndex))
                ?: return AudioPlaybackManager.Mp3PlayResult.COMPLETED
            PlaybackStateStore.updateHighlightBoxes(targetClause.boxes)
            val res = audioPlayer.speakLocalFallback(
                text = targetClause.text,
                speechRate = latestSettings.speechRate,
                volume = latestSettings.speechVolume,
            )
            return if (res == AudioPlaybackManager.LocalTtsResult.INTERRUPTED && pendingJump != null) {
                AudioPlaybackManager.Mp3PlayResult.INTERRUPTED_FOR_JUMP
            } else {
                AudioPlaybackManager.Mp3PlayResult.COMPLETED
            }
        }

        var clauseIdx = startClauseLocalIdx.coerceIn(0, clauses.lastIndex)
        while (clauseIdx < clauses.size && isGenActive(gen)) {
            if (pendingJump != null) return AudioPlaybackManager.Mp3PlayResult.INTERRUPTED_FOR_JUMP
            if (pausedFlow.value) {
                awaitResumeOrCommand()
                continue
            }
            if (!isGenActive(gen)) return AudioPlaybackManager.Mp3PlayResult.COMPLETED

            val remainingClauses = clauses.subList(clauseIdx, clauses.size)
            val currentRelativeIdx = AtomicInteger(0)
            currentActiveClauseIndex = globalStartIndex + clauseIdx
            PlaybackStateStore.updateHighlightBoxes(remainingClauses.first().boxes)

            AppLogger.i(
                TAG,
                "Local TTS queued ${remainingClauses.size} clauses (from global #${globalStartIndex + clauseIdx}) for exact onStart highlight sync.",
            )

            val result = audioPlayer.speakLocalClausesQueued(
                clauseTexts = remainingClauses.map { it.text },
                speechRate = latestSettings.speechRate,
                volume = latestSettings.speechVolume,
                onClauseStarted = { relIdx ->
                    if (!pausedFlow.value && isGenActive(gen) && relIdx in remainingClauses.indices) {
                        currentRelativeIdx.set(relIdx)
                        currentActiveClauseIndex = globalStartIndex + clauseIdx + relIdx
                        PlaybackStateStore.updateHighlightBoxes(remainingClauses[relIdx].boxes)
                    }
                },
            )

            if (result == AudioPlaybackManager.LocalTtsResult.COMPLETED) {
                return AudioPlaybackManager.Mp3PlayResult.COMPLETED
            }
            if (pendingJump != null) {
                return AudioPlaybackManager.Mp3PlayResult.INTERRUPTED_FOR_JUMP
            }
            clauseIdx = (clauseIdx + currentRelativeIdx.get()).coerceIn(0, clauses.lastIndex)
        }
        return AudioPlaybackManager.Mp3PlayResult.COMPLETED
    }

    /** 点击选区外/空白处：切换总体暂停与顺序连读。 */
    private fun togglePausePlayback() {
        val state = PlaybackStateStore.uiState.value
        when (state.phase) {
            PlaybackPhase.SPEAKING -> {
                statusBeforePause = state.statusText
                lastAuditionedClauseIndex = -1
                pausedFlow.value = true
                val pausedMp3 = audioPlayer.pause()
                if (!pausedMp3) {
                    audioPlayer.interruptLocalTts()
                }
                schedulePauseTimeout()
                PlaybackStateStore.updateState {
                    it.copy(phase = PlaybackPhase.PAUSED, statusText = "已暂停")
                }
                AppLogger.i(TAG, "Playback paused (mp3=$pausedMp3).")
            }

            PlaybackPhase.PAUSED -> {
                cancelPauseTimeout()
                // 情况 1：正处于单句点读中途，直接无缝转为继续顺序连读
                if (audioPlayer.promoteSingleAuditionToContinuous()) {
                    lastAuditionedClauseIndex = -1
                    pausedFlow.value = false
                    PlaybackStateStore.updateState {
                        it.copy(phase = PlaybackPhase.SPEAKING, statusText = statusBeforePause.ifBlank { "正在朗读" })
                    }
                    AppLogger.i(TAG, "Promoted single-clause audition to continuous playback.")
                    return
                }

                // 情况 2：刚刚完成了单句点读（比如第 3 句读完停住），按确认逻辑从下一句（第 4 句）继续顺序连读
                val auditionedIdx = lastAuditionedClauseIndex
                lastAuditionedClauseIndex = -1
                if (auditionedIdx >= 0 && activeGlobalClauses.isNotEmpty()) {
                    val nextIdx = if (auditionedIdx + 1 < activeGlobalClauses.size) auditionedIdx + 1 else auditionedIdx
                    pausedFlow.value = false
                    PlaybackStateStore.updateState {
                        it.copy(phase = PlaybackPhase.SPEAKING, statusText = statusBeforePause.ifBlank { "正在朗读" })
                    }
                    if (!audioPlayer.seekToCueContinuous(nextIdx)) {
                        requestJump(nextIdx, continuous = true)
                    }
                    AppLogger.i(TAG, "Resumed continuous playback from next clause idx=$nextIdx (after audition=$auditionedIdx).")
                    return
                }

                // 情况 3：普通顺序播放中途暂停，原毫秒位置无缝续播
                pausedFlow.value = false
                val resumedMp3 = audioPlayer.resume()
                signalCommand()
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

    /**
     * 点击屏幕内任意一句文字：
     * - 点「正在高亮的当前句」→ 切换暂停 / 原位无缝继续（无需抬头找按钮或找空白）；
     * - 点「其他任意未高亮的句子」→ 无论当前播放或暂停，立刻跳过去并从该句持续往后连读。
     */
    private fun handleTapClause(globalClauseIndex: Int) {
        val clauses = activeGlobalClauses
        if (globalClauseIndex !in clauses.indices) return
        val phase = PlaybackStateStore.uiState.value.phase
        if (phase != PlaybackPhase.SPEAKING && phase != PlaybackPhase.PAUSED && phase != PlaybackPhase.PREPARING) return

        if ((phase == PlaybackPhase.SPEAKING || phase == PlaybackPhase.PAUSED) &&
            globalClauseIndex == currentActiveClauseIndex
        ) {
            AppLogger.i(TAG, "Tapped active highlighted clause #$globalClauseIndex -> toggle pause/resume (from phase=$phase)")
            togglePausePlayback()
            return
        }

        cancelPauseTimeout()
        lastAuditionedClauseIndex = -1
        pausedFlow.value = false
        currentActiveClauseIndex = globalClauseIndex
        PlaybackStateStore.updateHighlightBoxes(clauses[globalClauseIndex].boxes)
        val soughtInPlace = audioPlayer.seekToCueContinuous(globalClauseIndex)
        if (soughtInPlace || phase != PlaybackPhase.PREPARING) {
            PlaybackStateStore.updateState {
                it.copy(
                    phase = PlaybackPhase.SPEAKING,
                    statusText = statusBeforePause.ifBlank { "正在朗读" },
                )
            }
        }
        if (!soughtInPlace) {
            requestJump(globalClauseIndex, continuous = true)
        }
        AppLogger.i(TAG, "Tap-to-read continuous -> clause #$globalClauseIndex (from phase=$phase, inPlace=$soughtInPlace)")
    }

    private fun requestJump(globalClauseIndex: Int, continuous: Boolean) {
        pendingJump = JumpRequest(globalClauseIndex, continuous)
        signalCommand()
        audioPlayer.interruptCurrentChunkForJump()
        audioPlayer.interruptLocalTts()
    }

    private fun consumePendingJump(): JumpRequest? {
        val j = pendingJump
        pendingJump = null
        return j
    }

    private fun signalCommand() {
        commandVersion.value = commandVersion.value + 1L
    }

    private suspend fun awaitResumeOrCommand() {
        val snapshot = commandVersion.value
        if (!pausedFlow.value || pendingJump != null) return
        commandVersion.first { it != snapshot || !pausedFlow.value || pendingJump != null }
    }

    private fun schedulePauseTimeout() {
        cancelPauseTimeout()
        pauseTimeoutJob = serviceScope.launch {
            delay(PAUSE_AUTO_CLEANUP_MS)
            if (PlaybackStateStore.uiState.value.phase == PlaybackPhase.PAUSED) {
                AppLogger.i(TAG, "Paused for 5 minutes; auto-stopping and releasing frozen screen.")
                stopPlaybackAndIdle()
            }
        }
    }

    private fun cancelPauseTimeout() {
        pauseTimeoutJob?.cancel()
        pauseTimeoutJob = null
    }

    /**
     * 暂停态齿轮面板切换语速（0.9x / 1.2x / 1.5x）：
     * 1. 立即保存为新的默认语速（下一屏起继续由微软云端按新语速原生合成）；
     * 2. 当前屏若正在播放/暂停微软 MP3，直接通过 MediaPlayer 本地倍速 0ms 生效，保留已缓存分片、不清空缓存、不重新联网；
     * 3. 当前屏若为本地离线语音，直接按新语速从当前暂停句续读。
     */
    private fun handleSetSpeechRateAndResume(newRate: Float) {
        val clamped = newRate.coerceIn(0.6f, 2.0f)
        val oldRate = latestSettings.speechRate
        latestSettings = latestSettings.copy(speechRate = clamped)
        serviceScope.launch {
            settingsRepository.updateSpeechRate(clamped)
        }

        val phase = PlaybackStateStore.uiState.value.phase
        if (phase != PlaybackPhase.PAUSED && phase != PlaybackPhase.SPEAKING) return

        val resumeClauseIdx = currentActiveClauseIndex.coerceIn(0, (activeGlobalClauses.size - 1).coerceAtLeast(0))
        val rateChanged = kotlin.math.abs(oldRate - clamped) >= 0.01f

        cancelPauseTimeout()

        if (!rateChanged) {
            if (phase == PlaybackPhase.PAUSED) {
                togglePausePlayback()
            }
            return
        }

        if (audioPlayer.hasActiveMp3()) {
            val relativeSpeed = AudioPlaybackManager.computeRelativePlaybackSpeed(
                targetRate = clamped,
                synthesizedRate = activeMp3SynthesizedRate,
            )
            audioPlayer.setPlaybackSpeed(relativeSpeed)
            if (phase == PlaybackPhase.PAUSED) {
                togglePausePlayback()
            }
            AppLogger.i(
                TAG,
                String.format(
                    Locale.US,
                    "Speech rate switched to %.2fx locally (ratio=%.2fx on cached %.2fx MP3, zero reconnect).",
                    clamped,
                    relativeSpeed,
                    activeMp3SynthesizedRate,
                ),
            )
            return
        }

        // 本地离线语音分支：无需重连微软，直接按新语速从当前句续播
        if (phase == PlaybackPhase.PAUSED) {
            togglePausePlayback()
            AppLogger.i(TAG, "Speech rate switched to ${clamped}x on local TTS; resuming from clause #$resumeClauseIdx.")
        } else {
            lastAuditionedClauseIndex = -1
            pausedFlow.value = false
            if (activeGlobalClauses.isNotEmpty()) {
                currentActiveClauseIndex = resumeClauseIdx
                PlaybackStateStore.updateHighlightBoxes(activeGlobalClauses[resumeClauseIdx].boxes)
                requestJump(resumeClauseIdx, continuous = true)
            } else {
                signalCommand()
                audioPlayer.interruptLocalTts()
            }
            AppLogger.i(TAG, "Speech rate switched to ${clamped}x on active local TTS; restarting from clause #$resumeClauseIdx.")
        }
    }

    private fun showShortToast(message: String) {
        mainHandler.post {
            try {
                Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {
            }
        }
    }

    private fun resetInteractiveState() {
        pausedFlow.value = false
        currentActiveClauseIndex = -1
        lastAuditionedClauseIndex = -1
        pendingJump = null
        activeGlobalClauses = emptyList()
        activeDynamicPlaylist = null
        activeMp3SynthesizedRate = 1.0f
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

    private fun isNetworkAvailable(): Boolean {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Exception) {
            true
        }
    }

    private fun stopPlaybackAndIdle() {
        val gen = generationCounter.incrementAndGet()
        cancelPauseTimeout()
        resetInteractiveState()
        signalCommand()
        currentJob?.cancel()
        audioPlayer.stopCurrentPlayback()
        audioPlayer.abandonAudioFocus()
        finishToIdle(gen, "已关闭")
    }

    private fun finishToIdle(gen: Long, statusMessage: String) {
        if (!isGenActive(gen)) return
        cancelPauseTimeout()
        resetInteractiveState()
        audioPlayer.abandonAudioFocus()
        PlaybackStateStore.clearReadingSessionData()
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
        private const val PAUSE_AUTO_CLEANUP_MS = 5 * 60_000L

        const val ACTION_SPEAK = "com.liweimin.ttsreader.action.SPEAK"
        const val ACTION_SPEAK_BITMAP = "com.liweimin.ttsreader.action.SPEAK_BITMAP"
        const val ACTION_TOGGLE_PAUSE = "com.liweimin.ttsreader.action.TOGGLE_PAUSE"
        const val ACTION_TAP_CLAUSE = "com.liweimin.ttsreader.action.TAP_CLAUSE"
        const val ACTION_SET_SPEECH_RATE = "com.liweimin.ttsreader.action.SET_SPEECH_RATE"
        const val ACTION_STOP = "com.liweimin.ttsreader.action.STOP"

        const val EXTRA_TEXT = "extra_text"
        const val EXTRA_SOURCE = "extra_source"
        const val EXTRA_CLAUSE_INDEX = "extra_clause_index"
        const val EXTRA_SPEECH_RATE = "extra_speech_rate"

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
            PlaybackStateStore.clearReadingSessionData()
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

        fun tapClause(context: Context, globalClauseIndex: Int) {
            val intent = Intent(context, TtsPlaybackService::class.java).apply {
                action = ACTION_TAP_CLAUSE
                putExtra(EXTRA_CLAUSE_INDEX, globalClauseIndex)
            }
            context.startService(intent)
        }

        fun setSpeechRateAndResume(context: Context, speechRate: Float) {
            val intent = Intent(context, TtsPlaybackService::class.java).apply {
                action = ACTION_SET_SPEECH_RATE
                putExtra(EXTRA_SPEECH_RATE, speechRate)
            }
            context.startService(intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, TtsPlaybackService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }
    }
}
