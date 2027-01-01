package com.liweimin.ttsreader.core

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 音频播放管理器：
 * - 默认 MIX 模式不申请音频焦点，与后台音乐无缝混音；
 * - 支持毫秒级暂停/继续、片内实时跳转连读（「指哪读哪」顺序模式）与单句点读自动停住；
 * - 事件驱动高亮调度（零高频轮询、极低耗电）；
 * - 内置 Android 原生 TextToSpeech 离线无缝降级。
 */
class AudioPlaybackManager(private val context: Context) {

    companion object {
        private const val TAG = "AudioPlayer"

        internal fun computeRelativePlaybackSpeed(targetRate: Float, synthesizedRate: Float): Float {
            val safeTarget = targetRate.coerceIn(0.6f, 2.0f)
            val safeBase = synthesizedRate.coerceIn(0.6f, 2.0f)
            return (safeTarget / safeBase).coerceIn(0.5f, 2.0f)
        }

        internal fun computeHighlightWallDelayMs(
            mediaDeltaMs: Long,
            playbackSpeed: Float,
            minMs: Long = 25L,
            maxMs: Long = 4_000L,
        ): Long {
            val safeSpeed = playbackSpeed.coerceIn(0.5f, 2.0f)
            return (mediaDeltaMs.coerceAtLeast(0L) / safeSpeed).toLong().coerceIn(minMs, maxMs)
        }
    }

    enum class LocalTtsResult {
        COMPLETED,
        INTERRUPTED,
    }

    enum class Mp3PlayResult {
        COMPLETED,
        INTERRUPTED_FOR_JUMP,
    }

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val playerLock = Any()

    private var mediaPlayer: MediaPlayer? = null
    private var currentTempFile: File? = null
    private var activePlayCont: CancellableContinuation<Mp3PlayResult>? = null
    private var activeFocusRequest: AudioFocusRequest? = null

    @Volatile
    private var currentVolume: Float = 0.90f

    @Volatile
    private var currentPlaybackSpeed: Float = 1.0f

    @Volatile
    private var paused: Boolean = false

    private class LocalClauseBatch(
        val utteranceToClauseIndex: Map<String, Int>,
        val lastUtteranceId: String,
        val onClauseStarted: (Int) -> Unit,
        val done: CompletableDeferred<LocalTtsResult>,
        var startedAny: Boolean = false,
    )

    private var localTts: TextToSpeech? = null
    private val localTtsReady = CompletableDeferred<Boolean>()
    private val ttsListeners = mutableMapOf<String, CompletableDeferred<LocalTtsResult>>()
    private val ttsRangeListeners = mutableMapOf<String, (Int, Int) -> Unit>()
    private var activeLocalUtteranceId: String? = null
    private var activeLocalBatch: LocalClauseBatch? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeCueRunnable: Runnable? = null
    private var activeAuditionRunnable: Runnable? = null
    private var activeCuePlayer: MediaPlayer? = null
    private var activeCues: List<TimedHighlightCue> = emptyList()
    private var activeCueCallback: ((TimedHighlightCue) -> Unit)? = null
    private var activeAuditionFinishedCallback: ((TimedHighlightCue) -> Unit)? = null
    private var activeSingleAuditionCue: TimedHighlightCue? = null

    init {
        initLocalTts()
    }

    private fun initLocalTts() {
        try {
            localTts = TextToSpeech(context.applicationContext) { status ->
                val ok = status == TextToSpeech.SUCCESS
                if (ok) {
                    localTts?.language = Locale.CHINA
                    localTts?.setAudioAttributes(buildAudioAttributes())
                    localTts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {
                            if (utteranceId == null) return
                            val pair = synchronized(ttsListeners) {
                                val batch = activeLocalBatch ?: return@synchronized null
                                val idx = batch.utteranceToClauseIndex[utteranceId] ?: return@synchronized null
                                batch.startedAny = true
                                batch.onClauseStarted to idx
                            }
                            if (pair != null) {
                                try {
                                    pair.first(pair.second)
                                } catch (_: Exception) {
                                }
                            }
                        }

                        override fun onRangeStart(utteranceId: String?, start: Int, end: Int, frame: Int) {
                            val cb = utteranceId?.let { id ->
                                synchronized(ttsListeners) { ttsRangeListeners[id] }
                            }
                            cb?.invoke(start, end)
                        }

                        override fun onDone(utteranceId: String?) {
                            utteranceId?.let { id ->
                                val batchDone = synchronized(ttsListeners) {
                                    val batch = activeLocalBatch
                                    if (batch != null && id == batch.lastUtteranceId) {
                                        activeLocalBatch = null
                                        batch.done
                                    } else {
                                        null
                                    }
                                }
                                if (batchDone != null) {
                                    batchDone.complete(LocalTtsResult.COMPLETED)
                                    return
                                }
                                synchronized(ttsListeners) {
                                    if (activeLocalUtteranceId == id) activeLocalUtteranceId = null
                                    ttsRangeListeners.remove(id)
                                    ttsListeners.remove(id)
                                }?.complete(LocalTtsResult.COMPLETED)
                            }
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            handleLocalUtteranceError(utteranceId, "本地语音合成出错")
                        }

                        override fun onError(utteranceId: String?, errorCode: Int) {
                            handleLocalUtteranceError(utteranceId, "本地语音合成失败 (code=$errorCode)")
                        }
                    })
                    AppLogger.i(TAG, "Local Android TextToSpeech ready for offline fallback.")
                } else {
                    AppLogger.w(TAG, "Local Android TextToSpeech init returned status=$status")
                }
                if (!localTtsReady.isCompleted) {
                    localTtsReady.complete(ok)
                }
            }
        } catch (e: Exception) {
            AppLogger.w(TAG, "Failed to initialize local TextToSpeech", e)
            if (!localTtsReady.isCompleted) {
                localTtsReady.complete(false)
            }
        }
    }

    private fun buildAudioAttributes(): AudioAttributes {
        return AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }

    fun setVolume(volume: Float) {
        val clamped = volume.coerceIn(0.05f, 1.0f)
        currentVolume = clamped
        synchronized(playerLock) {
            try {
                mediaPlayer?.setVolume(clamped, clamped)
            } catch (_: Exception) {
            }
        }
    }

    fun acquireAudioFocusIfNeeded(mode: AudioFocusMode) {
        abandonAudioFocus()
        if (mode == AudioFocusMode.MIX) {
            return
        }
        val focusGain = when (mode) {
            AudioFocusMode.DUCK -> AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
            AudioFocusMode.EXCLUSIVE -> AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
            AudioFocusMode.MIX -> return
        }
        val request = AudioFocusRequest.Builder(focusGain)
            .setAudioAttributes(buildAudioAttributes())
            .setWillPauseWhenDucked(false)
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener { }
            .build()

        val result = audioManager.requestAudioFocus(request)
        if (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            activeFocusRequest = request
        }
    }

    fun abandonAudioFocus() {
        val req = activeFocusRequest ?: return
        activeFocusRequest = null
        try {
            audioManager.abandonAudioFocusRequest(req)
        } catch (_: Exception) {
        }
    }

    fun hasActiveMp3(): Boolean = synchronized(playerLock) { mediaPlayer != null }

    /**
     * 更新当前 MP3 播放器的本地播放倍速（相对该片合成时语速的倍率）：
     * - 若正在播放中，立即生效并重新计算高亮调度间隔；
     * - 若处于暂停态，仅记录目标倍速，待 resume()/seek 时再施加，避免 Android MediaPlayer.setPlaybackParams 在暂停态误触发自动播放。
     */
    fun setPlaybackSpeed(speed: Float): Boolean {
        val clamped = speed.coerceIn(0.5f, 2.0f)
        var reschedulePlayer: MediaPlayer? = null
        var rescheduleCues: List<TimedHighlightCue> = emptyList()
        var rescheduleCb: ((TimedHighlightCue) -> Unit)? = null

        val hasPlayer = synchronized(playerLock) {
            currentPlaybackSpeed = clamped
            val mp = mediaPlayer ?: return false
            if (!paused && runCatching { mp.isPlaying }.getOrDefault(false)) {
                applyPlaybackSpeedLocked(mp, clamped)
                if (activeCuePlayer === mp && activeCues.isNotEmpty() && activeCueCallback != null) {
                    reschedulePlayer = mp
                    rescheduleCues = activeCues
                    rescheduleCb = activeCueCallback
                }
            }
            true
        }

        val p = reschedulePlayer
        val cb = rescheduleCb
        if (p != null && cb != null) {
            startEventDrivenCueScheduler(p, rescheduleCues, cb)
        }
        return hasPlayer
    }

    private fun applyPlaybackSpeedLocked(player: MediaPlayer, speed: Float) {
        val clamped = speed.coerceIn(0.5f, 2.0f)
        runCatching {
            val params = player.playbackParams
            if (kotlin.math.abs(params.speed - clamped) >= 0.005f) {
                player.playbackParams = params.setSpeed(clamped)
            }
        }.onFailure { e ->
            AppLogger.w(TAG, "Failed to apply MediaPlayer playback speed=${clamped}x", e)
        }
    }

    fun pause(): Boolean {
        synchronized(playerLock) {
            val mp = mediaPlayer ?: return false
            return try {
                cancelCueScheduler()
                cancelAuditionScheduler()
                activeSingleAuditionCue = null
                if (!paused) {
                    if (mp.isPlaying) {
                        mp.pause()
                    }
                    paused = true
                }
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    fun resume(): Boolean {
        var resumePlayer: MediaPlayer? = null
        var resumeCues: List<TimedHighlightCue> = emptyList()
        var resumeCallback: ((TimedHighlightCue) -> Unit)? = null

        val resumed = synchronized(playerLock) {
            val mp = mediaPlayer ?: return false
            try {
                cancelAuditionScheduler()
                activeSingleAuditionCue = null
                if (paused || !mp.isPlaying) {
                    mp.start()
                    applyPlaybackSpeedLocked(mp, currentPlaybackSpeed)
                    paused = false
                    if (activeCuePlayer === mp && activeCues.isNotEmpty() && activeCueCallback != null) {
                        resumePlayer = mp
                        resumeCues = activeCues
                        resumeCallback = activeCueCallback
                    }
                    true
                } else {
                    false
                }
            } catch (_: Exception) {
                false
            }
        }

        val p = resumePlayer
        val cb = resumeCallback
        if (resumed && p != null && cb != null) {
            startEventDrivenCueScheduler(p, resumeCues, cb)
        }
        return resumed
    }

    /**
     * 片内零延迟跳转顺序连读（若目标句在当前已加载的 MP3 片中，直接 seekTo 无需重载文件或网络请求）。
     */
    fun seekToCueContinuous(globalClauseIndex: Int): Boolean {
        var targetPlayer: MediaPlayer? = null
        var targetCues: List<TimedHighlightCue> = emptyList()
        var targetCb: ((TimedHighlightCue) -> Unit)? = null
        var matchedCue: TimedHighlightCue? = null

        val ok = synchronized(playerLock) {
            val mp = mediaPlayer ?: return false
            if (activeCuePlayer !== mp) return false
            val cue = activeCues.firstOrNull { it.globalClauseIndex == globalClauseIndex } ?: return false
            try {
                cancelCueScheduler()
                cancelAuditionScheduler()
                activeSingleAuditionCue = null
                paused = false
                mp.seekTo(cue.startMs.toInt().coerceAtLeast(0))
                if (!mp.isPlaying) {
                    mp.start()
                }
                applyPlaybackSpeedLocked(mp, currentPlaybackSpeed)
                targetPlayer = mp
                targetCues = activeCues
                targetCb = activeCueCallback
                matchedCue = cue
                true
            } catch (_: Exception) {
                false
            }
        }

        val p = targetPlayer
        val cb = targetCb
        val cue = matchedCue
        if (ok && p != null && cb != null && cue != null) {
            mainHandler.post { cb(cue) }
            startEventDrivenCueScheduler(p, targetCues, cb)
        }
        return ok
    }

    /**
     * 片内零延迟单句点读：只播放目标短句 [startMs .. endMs]，读完自动暂停并保留该句高亮，不往下顺读。
     */
    fun playSingleCueOnCurrentPlayer(globalClauseIndex: Int): Boolean {
        var targetPlayer: MediaPlayer? = null
        var targetCue: TimedHighlightCue? = null
        var cueCb: ((TimedHighlightCue) -> Unit)? = null
        var doneCb: ((TimedHighlightCue) -> Unit)? = null

        val ok = synchronized(playerLock) {
            val mp = mediaPlayer ?: return false
            if (activeCuePlayer !== mp) return false
            val cue = activeCues.firstOrNull { it.globalClauseIndex == globalClauseIndex } ?: return false
            try {
                cancelCueScheduler()
                cancelAuditionScheduler()
                paused = false
                activeSingleAuditionCue = cue
                mp.seekTo(cue.startMs.toInt().coerceAtLeast(0))
                if (!mp.isPlaying) {
                    mp.start()
                }
                applyPlaybackSpeedLocked(mp, currentPlaybackSpeed)
                targetPlayer = mp
                targetCue = cue
                cueCb = activeCueCallback
                doneCb = activeAuditionFinishedCallback
                true
            } catch (_: Exception) {
                false
            }
        }

        val p = targetPlayer
        val cue = targetCue
        if (ok && p != null && cue != null) {
            cueCb?.let { cb -> mainHandler.post { cb(cue) } }
            startSingleAuditionStopScheduler(p, cue, doneCb)
        }
        return ok
    }

    /** 若当前正在单句点读中途，用户点击选区外恢复顺序连读，无缝撤掉单句停止定时器并接续往下读。 */
    fun promoteSingleAuditionToContinuous(): Boolean {
        var targetPlayer: MediaPlayer? = null
        var targetCues: List<TimedHighlightCue> = emptyList()
        var targetCb: ((TimedHighlightCue) -> Unit)? = null

        val promoted = synchronized(playerLock) {
            val mp = mediaPlayer ?: return false
            if (activeSingleAuditionCue == null) return false
            try {
                cancelAuditionScheduler()
                activeSingleAuditionCue = null
                paused = false
                if (!mp.isPlaying) {
                    mp.start()
                }
                applyPlaybackSpeedLocked(mp, currentPlaybackSpeed)
                targetPlayer = mp
                targetCues = activeCues
                targetCb = activeCueCallback
                true
            } catch (_: Exception) {
                false
            }
        }

        val p = targetPlayer
        val cb = targetCb
        if (promoted && p != null && cb != null && targetCues.isNotEmpty()) {
            startEventDrivenCueScheduler(p, targetCues, cb)
        }
        return promoted
    }

    /** 中断当前 MP3 分片播放以便切换至其他分片（不抛异常、不终止整次朗读会话）。 */
    fun interruptCurrentChunkForJump() {
        val contToResume: CancellableContinuation<Mp3PlayResult>?
        synchronized(playerLock) {
            contToResume = activePlayCont
            activePlayCont = null
            paused = false
            releaseMediaPlayerLocked()
        }
        clearCueState()
        if (contToResume != null && contToResume.isActive) {
            contToResume.resume(Mp3PlayResult.INTERRUPTED_FOR_JUMP)
        }
    }

    /** 中断当前本地 TTS 发声以便暂停或跳句。 */
    fun interruptLocalTts(): Boolean {
        val batchToCancel: LocalClauseBatch?
        val deferred = synchronized(ttsListeners) {
            batchToCancel = activeLocalBatch
            activeLocalBatch = null
            val id = activeLocalUtteranceId
            activeLocalUtteranceId = null
            if (id != null) {
                ttsRangeListeners.remove(id)
                ttsListeners.remove(id)
            } else {
                null
            }
        }
        if (batchToCancel == null && deferred == null) return false
        try {
            localTts?.stop()
        } catch (_: Exception) {
        }
        batchToCancel?.done?.complete(LocalTtsResult.INTERRUPTED)
        deferred?.complete(LocalTtsResult.INTERRUPTED)
        return true
    }

    fun stopCurrentPlayback() {
        paused = false
        synchronized(playerLock) {
            activePlayCont = null
            releaseMediaPlayerLocked()
        }
        try {
            localTts?.stop()
        } catch (_: Exception) {
        }
        val batchToCancel = synchronized(ttsListeners) {
            val b = activeLocalBatch
            activeLocalBatch = null
            activeLocalUtteranceId = null
            ttsListeners.values.forEach { it.cancel() }
            ttsListeners.clear()
            ttsRangeListeners.clear()
            b
        }
        batchToCancel?.done?.cancel()
        clearCueState()
    }

    suspend fun playMp3Bytes(
        mp3Bytes: ByteArray,
        volume: Float,
        playbackSpeed: Float = 1.0f,
        startCueIndex: Int = 0,
        singleCueOnly: Boolean = false,
        buildTimeline: ((durationMs: Long) -> List<TimedHighlightCue>)? = null,
        onCueChanged: ((TimedHighlightCue) -> Unit)? = null,
        onSingleAuditionFinished: ((TimedHighlightCue) -> Unit)? = null,
    ): Mp3PlayResult = withContext(Dispatchers.IO) {
        currentVolume = volume.coerceIn(0.05f, 1.0f)
        val initialSpeed = playbackSpeed.coerceIn(0.5f, 2.0f)
        val cacheDir = File(context.cacheDir, "tts_audio").apply { if (!exists()) mkdirs() }
        val tempFile = File(cacheDir, "chunk_${System.nanoTime()}.mp3")
        tempFile.writeBytes(mp3Bytes)

        try {
            suspendCancellableCoroutine { cont ->
                val mp = MediaPlayer()
                synchronized(playerLock) {
                    releaseMediaPlayerLocked()
                    mediaPlayer = mp
                    currentTempFile = tempFile
                    activePlayCont = cont
                    currentPlaybackSpeed = initialSpeed
                    paused = false
                    activeSingleAuditionCue = null
                }

                try {
                    mp.setAudioAttributes(buildAudioAttributes())
                    mp.setDataSource(tempFile.absolutePath)
                    mp.setVolume(currentVolume, currentVolume)

                    mp.setOnPreparedListener { player ->
                        if (!cont.isActive) {
                            synchronized(playerLock) { releaseMediaPlayerLocked() }
                            return@setOnPreparedListener
                        }
                        player.setVolume(currentVolume, currentVolume)
                        val durationMs = runCatching { player.duration.toLong() }.getOrDefault(0L)
                        val cues = if (buildTimeline != null) buildTimeline(durationMs) else emptyList()
                        val initialCue = cues.getOrNull(startCueIndex.coerceIn(0, (cues.size - 1).coerceAtLeast(0)))

                        val startContinuous: Boolean
                        val auditionCue: TimedHighlightCue?
                        val speedToApply: Float
                        synchronized(playerLock) {
                            activeCuePlayer = player
                            activeCues = cues
                            activeCueCallback = onCueChanged
                            activeAuditionFinishedCallback = onSingleAuditionFinished
                            speedToApply = currentPlaybackSpeed
                            if (singleCueOnly && initialCue != null) {
                                activeSingleAuditionCue = initialCue
                                auditionCue = initialCue
                                startContinuous = false
                            } else {
                                activeSingleAuditionCue = null
                                auditionCue = null
                                startContinuous = !paused
                            }
                        }

                        if (auditionCue != null) {
                            if (auditionCue.startMs > 0L) {
                                runCatching { player.seekTo(auditionCue.startMs.toInt()) }
                            }
                            player.start()
                            synchronized(playerLock) { applyPlaybackSpeedLocked(player, speedToApply) }
                            onCueChanged?.let { cb -> mainHandler.post { cb(auditionCue) } }
                            startSingleAuditionStopScheduler(player, auditionCue, onSingleAuditionFinished)
                        } else if (startContinuous) {
                            if (initialCue != null && initialCue.startMs > 0L) {
                                runCatching { player.seekTo(initialCue.startMs.toInt()) }
                            }
                            player.start()
                            synchronized(playerLock) { applyPlaybackSpeedLocked(player, speedToApply) }
                            if (cues.isNotEmpty() && onCueChanged != null) {
                                initialCue?.let { cue -> mainHandler.post { onCueChanged(cue) } }
                                startEventDrivenCueScheduler(player, cues, onCueChanged)
                            }
                        } else if (initialCue != null && onCueChanged != null) {
                            if (initialCue.startMs > 0L) {
                                runCatching { player.seekTo(initialCue.startMs.toInt()) }
                            }
                            mainHandler.post { onCueChanged(initialCue) }
                        }
                    }

                    mp.setOnCompletionListener {
                        // 若正处于单句点读最后一句，播放完毕不应关闭整片与退出浮层，而是停留在暂停态等待再次点选
                        val finishedAuditionCue: TimedHighlightCue?
                        val auditionDoneCb: ((TimedHighlightCue) -> Unit)?
                        synchronized(playerLock) {
                            finishedAuditionCue = activeSingleAuditionCue
                            auditionDoneCb = activeAuditionFinishedCallback
                            if (finishedAuditionCue != null) {
                                activeSingleAuditionCue = null
                                paused = true
                                cancelAuditionScheduler()
                            } else {
                                if (activePlayCont === cont) activePlayCont = null
                                if (mediaPlayer === mp) releaseMediaPlayerLocked()
                            }
                        }
                        if (finishedAuditionCue != null) {
                            auditionDoneCb?.let { cb -> mainHandler.post { cb(finishedAuditionCue) } }
                        } else {
                            clearCueState()
                            if (cont.isActive) cont.resume(Mp3PlayResult.COMPLETED)
                        }
                    }

                    mp.setOnErrorListener { _, what, extra ->
                        clearCueState()
                        synchronized(playerLock) {
                            if (activePlayCont === cont) activePlayCont = null
                            if (mediaPlayer === mp) releaseMediaPlayerLocked()
                        }
                        if (cont.isActive) {
                            cont.resumeWithException(IllegalStateException("MediaPlayer error what=$what extra=$extra"))
                        }
                        true
                    }

                    mp.prepareAsync()
                } catch (e: Exception) {
                    clearCueState()
                    synchronized(playerLock) {
                        if (activePlayCont === cont) activePlayCont = null
                        if (mediaPlayer === mp) {
                            releaseMediaPlayerLocked()
                        } else {
                            try {
                                mp.release()
                            } catch (_: Exception) {
                            }
                        }
                    }
                    if (cont.isActive) cont.resumeWithException(e)
                }

                cont.invokeOnCancellation {
                    clearCueState()
                    synchronized(playerLock) {
                        if (activePlayCont === cont) activePlayCont = null
                        if (mediaPlayer === mp) releaseMediaPlayerLocked()
                    }
                }
            }
        } finally {
            clearCueState()
            try {
                if (tempFile.exists()) tempFile.delete()
            } catch (_: Exception) {
            }
        }
    }

    /** 事件驱动顺序跟读调度器（零高频轮询、实时音频时钟防漂移，自动适配本地倍速）。 */
    private fun startEventDrivenCueScheduler(
        player: MediaPlayer,
        cues: List<TimedHighlightCue>,
        onCueChanged: (TimedHighlightCue) -> Unit,
    ) {
        cancelCueScheduler()
        if (cues.isEmpty()) return

        var lastEmittedIdx = -1
        val tick = object : Runnable {
            override fun run() {
                if (activeCueRunnable !== this) return
                val posMs = synchronized(playerLock) {
                    if (mediaPlayer !== player || paused || activeSingleAuditionCue != null) return
                    runCatching { player.currentPosition.toLong() }.getOrDefault(-1L)
                }
                if (posMs < 0L) return

                var currentIdx = 0
                for (i in cues.indices) {
                    if (cues[i].startMs <= posMs + 25L) {
                        currentIdx = i
                    } else {
                        break
                    }
                }
                if (currentIdx != lastEmittedIdx) {
                    lastEmittedIdx = currentIdx
                    onCueChanged(cues[currentIdx])
                }

                val nextIdx = currentIdx + 1
                if (nextIdx < cues.size) {
                    val delayMs = computeHighlightWallDelayMs(
                        mediaDeltaMs = cues[nextIdx].startMs - posMs,
                        playbackSpeed = currentPlaybackSpeed,
                        minMs = 25L,
                        maxMs = 4_000L,
                    )
                    mainHandler.postDelayed(this, delayMs)
                }
            }
        }

        activeCueRunnable = tick
        mainHandler.post(tick)
    }

    /** 单句点读精准停止调度器：到该句 endMs 立刻暂停 MediaPlayer 并保留高亮，不串到下一句。 */
    private fun startSingleAuditionStopScheduler(
        player: MediaPlayer,
        cue: TimedHighlightCue,
        onFinished: ((TimedHighlightCue) -> Unit)?,
    ) {
        cancelAuditionScheduler()
        val stopTick = object : Runnable {
            override fun run() {
                if (activeAuditionRunnable !== this) return
                val posMs = synchronized(playerLock) {
                    if (mediaPlayer !== player || activeSingleAuditionCue !== cue) return
                    runCatching { player.currentPosition.toLong() }.getOrDefault(-1L)
                }
                if (posMs < 0L) return

                val remaining = cue.endMs - posMs
                if (remaining <= 22L) {
                    val didPause = synchronized(playerLock) {
                        if (mediaPlayer !== player || activeSingleAuditionCue !== cue) return
                        activeSingleAuditionCue = null
                        paused = true
                        runCatching {
                            if (player.isPlaying) player.pause()
                        }
                        true
                    }
                    activeAuditionRunnable = null
                    if (didPause) {
                        onFinished?.invoke(cue)
                    }
                } else {
                    val wallDelay = computeHighlightWallDelayMs(
                        mediaDeltaMs = remaining,
                        playbackSpeed = currentPlaybackSpeed,
                        minMs = 20L,
                        maxMs = 1_500L,
                    )
                    mainHandler.postDelayed(this, wallDelay)
                }
            }
        }
        activeAuditionRunnable = stopTick
        val initialDelay = computeHighlightWallDelayMs(
            mediaDeltaMs = cue.endMs - cue.startMs,
            playbackSpeed = currentPlaybackSpeed,
            minMs = 40L,
            maxMs = 1_500L,
        )
        mainHandler.postDelayed(stopTick, initialDelay)
    }

    private fun cancelCueScheduler() {
        val runnable = activeCueRunnable
        activeCueRunnable = null
        if (runnable != null) {
            mainHandler.removeCallbacks(runnable)
        }
    }

    private fun cancelAuditionScheduler() {
        val runnable = activeAuditionRunnable
        activeAuditionRunnable = null
        if (runnable != null) {
            mainHandler.removeCallbacks(runnable)
        }
    }

    private fun clearCueState() {
        cancelCueScheduler()
        cancelAuditionScheduler()
        synchronized(playerLock) {
            activeCuePlayer = null
            activeCues = emptyList()
            activeCueCallback = null
            activeAuditionFinishedCallback = null
            activeSingleAuditionCue = null
        }
    }

    private fun handleLocalUtteranceError(utteranceId: String?, errorMessage: String) {
        if (utteranceId == null) return
        val batchOutcome: Pair<CompletableDeferred<LocalTtsResult>, Boolean>? = synchronized(ttsListeners) {
            val batch = activeLocalBatch
            if (batch != null && utteranceId in batch.utteranceToClauseIndex) {
                if (utteranceId == batch.lastUtteranceId) {
                    activeLocalBatch = null
                    batch.done to batch.startedAny
                } else {
                    null
                }
            } else {
                null
            }
        }
        if (batchOutcome != null) {
            if (batchOutcome.second) {
                batchOutcome.first.complete(LocalTtsResult.COMPLETED)
            } else {
                batchOutcome.first.completeExceptionally(IllegalStateException(errorMessage))
            }
            return
        }
        synchronized(ttsListeners) {
            if (activeLocalUtteranceId == utteranceId) activeLocalUtteranceId = null
            ttsRangeListeners.remove(utteranceId)
            ttsListeners.remove(utteranceId)
        }?.completeExceptionally(IllegalStateException(errorMessage))
    }

    /**
     * 本地自带语音按短句入队连播（QUEUE_ADD + onStart 精准同步高亮）：
     * - 彻底告别国产手机 TTS 不回调 onRangeStart 时盲猜 235ms/字导致的高亮越拖越偏问题；
     * - 每开始朗读下一句时由系统引擎实时触发 onStart，高亮与真实人声严丝合缝，且暂停/跳句可精确落位。
     */
    suspend fun speakLocalClausesQueued(
        clauseTexts: List<String>,
        speechRate: Float,
        volume: Float,
        onClauseStarted: (relativeIndex: Int) -> Unit,
    ): LocalTtsResult {
        val queuedItems = clauseTexts.mapIndexedNotNull { idx, raw ->
            val trimmed = raw.trim()
            if (trimmed.any { it.isLetterOrDigit() }) idx to trimmed else null
        }
        if (queuedItems.isEmpty()) return LocalTtsResult.COMPLETED

        val ready = withTimeoutOrNull(4_000L) { localTtsReady.await() } ?: false
        val tts = localTts
        if (!ready || tts == null) {
            AppLogger.e(TAG, "Local Android TTS is unavailable.")
            throw IllegalStateException("手机未安装可用的本地离线语音引擎")
        }

        val batchId = UUID.randomUUID().toString()
        val idToClauseIdx = LinkedHashMap<String, Int>(queuedItems.size)
        val queuePairs = ArrayList<Pair<String, String>>(queuedItems.size)
        for ((relIdx, text) in queuedItems) {
            val uttId = "${batchId}_$relIdx"
            idToClauseIdx[uttId] = relIdx
            queuePairs.add(uttId to text)
        }
        val lastUtteranceId = queuePairs.last().first
        val done = CompletableDeferred<LocalTtsResult>()
        val batch = LocalClauseBatch(
            utteranceToClauseIndex = idToClauseIdx,
            lastUtteranceId = lastUtteranceId,
            onClauseStarted = onClauseStarted,
            done = done,
        )

        synchronized(ttsListeners) {
            activeLocalBatch?.done?.complete(LocalTtsResult.INTERRUPTED)
            activeLocalBatch = batch
        }

        val params = Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, volume.coerceIn(0.05f, 1.0f))
        }
        tts.setSpeechRate(speechRate.coerceIn(0.6f, 2.0f))

        for ((i, pair) in queuePairs.withIndex()) {
            val (uttId, text) = pair
            val mode = if (i == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            val status = tts.speak(text, mode, params, uttId)
            if (status != TextToSpeech.SUCCESS) {
                synchronized(ttsListeners) {
                    if (activeLocalBatch === batch) activeLocalBatch = null
                }
                try {
                    tts.stop()
                } catch (_: Exception) {
                }
                AppLogger.e(TAG, "Local Android TTS queued speak() returned error code=$status at clause #$i")
                throw IllegalStateException("本地语音引擎启动失败，请检查系统文字转语音设置")
            }
        }

        val totalChars = queuedItems.sumOf { it.second.length }.coerceAtLeast(1)
        val timeoutMs = ((totalChars * 520L) / speechRate.coerceAtLeast(0.6f)).toLong().coerceIn(15_000L, 120_000L)
        return try {
            val result = withTimeoutOrNull(timeoutMs) {
                done.await()
            }
            if (result == null) {
                try {
                    tts.stop()
                } catch (_: Exception) {
                }
                throw IllegalStateException("本地语音播放超时未响应")
            }
            result
        } finally {
            val wasStillActive = synchronized(ttsListeners) {
                if (activeLocalBatch === batch) {
                    activeLocalBatch = null
                    true
                } else {
                    false
                }
            }
            if (wasStillActive && !done.isCompleted) {
                try {
                    tts.stop()
                } catch (_: Exception) {
                }
            }
        }
    }

    suspend fun speakLocalFallback(
        text: String,
        speechRate: Float,
        volume: Float,
        onRangeStart: ((start: Int, end: Int) -> Unit)? = null,
    ): LocalTtsResult {
        val ready = withTimeoutOrNull(4_000L) { localTtsReady.await() } ?: false
        val tts = localTts
        if (!ready || tts == null) {
            AppLogger.e(TAG, "Local Android TTS is unavailable.")
            throw IllegalStateException("手机未安装可用的本地离线语音引擎")
        }

        val utteranceId = UUID.randomUUID().toString()
        val done = CompletableDeferred<LocalTtsResult>()
        synchronized(ttsListeners) {
            activeLocalUtteranceId = utteranceId
            ttsListeners[utteranceId] = done
            if (onRangeStart != null) {
                ttsRangeListeners[utteranceId] = onRangeStart
            }
        }

        val params = Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, volume.coerceIn(0.05f, 1.0f))
        }
        tts.setSpeechRate(speechRate.coerceIn(0.6f, 2.0f))
        val queued = tts.speak(text, TextToSpeech.QUEUE_FLUSH, params, utteranceId)
        if (queued != TextToSpeech.SUCCESS) {
            synchronized(ttsListeners) {
                if (activeLocalUtteranceId == utteranceId) activeLocalUtteranceId = null
                ttsListeners.remove(utteranceId)
                ttsRangeListeners.remove(utteranceId)
            }
            AppLogger.e(TAG, "Local Android TTS speak() returned error code=$queued")
            throw IllegalStateException("本地语音引擎启动失败，请检查系统文字转语音设置")
        }

        val timeoutMs = ((text.length * 450L) / speechRate.coerceAtLeast(0.6f)).toLong().coerceIn(15_000L, 90_000L)
        return try {
            val result = withTimeoutOrNull(timeoutMs) {
                done.await()
            }
            if (result == null) {
                try {
                    tts.stop()
                } catch (_: Exception) {
                }
                throw IllegalStateException("本地语音播放超时未响应")
            }
            result
        } finally {
            synchronized(ttsListeners) {
                if (activeLocalUtteranceId == utteranceId) activeLocalUtteranceId = null
                ttsListeners.remove(utteranceId)
                ttsRangeListeners.remove(utteranceId)
            }
        }
    }

    fun release() {
        stopCurrentPlayback()
        abandonAudioFocus()
        try {
            localTts?.shutdown()
        } catch (_: Exception) {
        }
        localTts = null
    }

    private fun releaseMediaPlayerLocked() {
        val mp = mediaPlayer
        mediaPlayer = null
        if (mp != null) {
            try {
                if (mp.isPlaying) mp.stop()
            } catch (_: Exception) {
            }
            try {
                mp.reset()
            } catch (_: Exception) {
            }
            try {
                mp.release()
            } catch (_: Exception) {
            }
        }
        val file = currentTempFile
        currentTempFile = null
        if (file != null && file.exists()) {
            try {
                file.delete()
            } catch (_: Exception) {
            }
        }
    }
}
