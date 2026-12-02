package com.liweimin.ttsreader.core

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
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
 * - 默认 MIX 模式完全不申请音频焦点，确保与网易云/QQ音乐/Spotify 等后台音乐并行播放且不中断；
 * - 支持独立朗读音量滑块（播放过程中实时生效）；
 * - 支持暂停 / 继续 / 立即打断；
 * - 内置 Android 原生 TextToSpeech 离线无缝降级。
 */
class AudioPlaybackManager(private val context: Context) {

    companion object {
        private const val TAG = "AudioPlayer"
    }

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val playerLock = Any()

    private var mediaPlayer: MediaPlayer? = null
    private var currentTempFile: File? = null
    private var activeFocusRequest: AudioFocusRequest? = null

    @Volatile
    private var currentVolume: Float = 0.90f

    @Volatile
    private var paused: Boolean = false

    private var localTts: TextToSpeech? = null
    private val localTtsReady = CompletableDeferred<Boolean>()
    private val ttsListeners = mutableMapOf<String, CompletableDeferred<Unit>>()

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
                        override fun onStart(utteranceId: String?) {}
                        override fun onDone(utteranceId: String?) {
                            utteranceId?.let { id ->
                                synchronized(ttsListeners) { ttsListeners.remove(id) }?.complete(Unit)
                            }
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            utteranceId?.let { id ->
                                synchronized(ttsListeners) { ttsListeners.remove(id) }
                                    ?.completeExceptionally(IllegalStateException("本地语音合成出错"))
                            }
                        }

                        override fun onError(utteranceId: String?, errorCode: Int) {
                            utteranceId?.let { id ->
                                synchronized(ttsListeners) { ttsListeners.remove(id) }
                                    ?.completeExceptionally(IllegalStateException("本地语音合成失败 (code=$errorCode)"))
                            }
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
            // 关键：MIX 模式下不向系统申请音频焦点，后台音乐绝对不会被暂停或压低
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
            .setOnAudioFocusChangeListener { /* 不因短暂焦点变化中止混音朗读 */ }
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

    fun pause(): Boolean {
        synchronized(playerLock) {
            val mp = mediaPlayer ?: return false
            return try {
                if (mp.isPlaying) {
                    mp.pause()
                    paused = true
                    true
                } else {
                    false
                }
            } catch (_: Exception) {
                false
            }
        }
    }

    fun resume(): Boolean {
        synchronized(playerLock) {
            val mp = mediaPlayer ?: return false
            return try {
                if (paused) {
                    mp.start()
                    paused = false
                    true
                } else {
                    false
                }
            } catch (_: Exception) {
                false
            }
        }
    }

    fun stopCurrentPlayback() {
        paused = false
        synchronized(playerLock) {
            releaseMediaPlayerLocked()
        }
        try {
            localTts?.stop()
        } catch (_: Exception) {
        }
        synchronized(ttsListeners) {
            ttsListeners.values.forEach { it.cancel() }
            ttsListeners.clear()
        }
    }

    suspend fun playMp3Bytes(mp3Bytes: ByteArray, volume: Float) = withContext(Dispatchers.IO) {
        currentVolume = volume.coerceIn(0.05f, 1.0f)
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
                    paused = false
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
                        player.start()
                    }
                    mp.setOnCompletionListener {
                        synchronized(playerLock) {
                            if (mediaPlayer === mp) {
                                releaseMediaPlayerLocked()
                            }
                        }
                        if (cont.isActive) cont.resume(Unit)
                    }
                    mp.setOnErrorListener { _, what, extra ->
                        synchronized(playerLock) {
                            if (mediaPlayer === mp) {
                                releaseMediaPlayerLocked()
                            }
                        }
                        if (cont.isActive) {
                            cont.resumeWithException(IllegalStateException("MediaPlayer error what=$what extra=$extra"))
                        }
                        true
                    }

                    mp.prepareAsync()
                } catch (e: Exception) {
                    synchronized(playerLock) {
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
                    synchronized(playerLock) {
                        if (mediaPlayer === mp) {
                            releaseMediaPlayerLocked()
                        }
                    }
                }
            }
        } finally {
            try {
                if (tempFile.exists()) tempFile.delete()
            } catch (_: Exception) {
            }
        }
    }

    suspend fun speakLocalFallback(text: String, speechRate: Float, volume: Float): Boolean {
        val ready = withTimeoutOrNull(4_000L) { localTtsReady.await() } ?: false
        val tts = localTts
        if (!ready || tts == null) {
            AppLogger.e(TAG, "Local Android TTS is unavailable.")
            throw IllegalStateException("手机未安装可用的本地离线语音引擎")
        }

        val utteranceId = UUID.randomUUID().toString()
        val done = CompletableDeferred<Unit>()
        synchronized(ttsListeners) {
            ttsListeners[utteranceId] = done
        }

        val params = Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, volume.coerceIn(0.05f, 1.0f))
        }
        tts.setSpeechRate(speechRate.coerceIn(0.6f, 2.0f))
        val queued = tts.speak(text, TextToSpeech.QUEUE_FLUSH, params, utteranceId)
        if (queued != TextToSpeech.SUCCESS) {
            synchronized(ttsListeners) { ttsListeners.remove(utteranceId) }
            AppLogger.e(TAG, "Local Android TTS speak() returned error code=$queued")
            throw IllegalStateException("本地语音引擎启动失败，请检查系统文字转语音设置")
        }

        // 按文本长度设置兜底超时，避免底层不发 onDone/onError 时协程永久挂起
        val timeoutMs = ((text.length * 450L) / speechRate.coerceAtLeast(0.6f)).toLong().coerceIn(15_000L, 90_000L)
        return try {
            val completed = withTimeoutOrNull(timeoutMs) {
                done.await()
                true
            }
            if (completed != true) {
                try {
                    tts.stop()
                } catch (_: Exception) {
                }
                throw IllegalStateException("本地语音播放超时未响应")
            }
            true
        } finally {
            synchronized(ttsListeners) {
                ttsListeners.remove(utteranceId)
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
