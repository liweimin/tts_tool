package com.liweimin.ttsreader.service

import android.graphics.Bitmap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class PlaybackPhase {
    IDLE,
    PREPARING,
    SPEAKING,
}

data class PlaybackUiState(
    val phase: PlaybackPhase = PlaybackPhase.IDLE,
    val statusText: String = "就绪",
    val spokenText: String = "",
    val wasTranslated: Boolean = false,
    val currentChunk: Int = 0,
    val totalChunks: Int = 0,
)

object PlaybackStateStore {
    private val _uiState = MutableStateFlow(PlaybackUiState())
    val uiState: StateFlow<PlaybackUiState> = _uiState.asStateFlow()

    private val _floatingRunning = MutableStateFlow(false)
    val floatingRunning: StateFlow<Boolean> = _floatingRunning.asStateFlow()

    private val bitmapLock = Any()
    private var croppedOcrBitmap: Bitmap? = null

    fun updateState(transform: (PlaybackUiState) -> PlaybackUiState) {
        _uiState.value = transform(_uiState.value)
    }

    fun setFloatingRunning(running: Boolean) {
        _floatingRunning.value = running
    }

    fun setPendingOcrBitmap(bitmap: Bitmap?) {
        synchronized(bitmapLock) {
            val prev = croppedOcrBitmap
            croppedOcrBitmap = bitmap
            if (prev != null && prev !== bitmap && !prev.isRecycled) {
                prev.recycle()
            }
        }
    }

    fun consumePendingOcrBitmap(): Bitmap? = synchronized(bitmapLock) {
        val bmp = croppedOcrBitmap
        croppedOcrBitmap = null
        bmp?.takeIf { !it.isRecycled }
    }
}
