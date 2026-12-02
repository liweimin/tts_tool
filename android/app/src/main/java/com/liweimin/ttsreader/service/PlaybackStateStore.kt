package com.liweimin.ttsreader.service

import android.graphics.Bitmap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class PlaybackPhase {
    IDLE,
    PREPARING,
    SPEAKING,
    PAUSED,
}

data class HistoryEntry(
    val id: Long,
    val originalText: String,
    val spokenText: String,
    val wasTranslated: Boolean,
    val sourceLabel: String,
    val timestampMs: Long,
)

data class PlaybackUiState(
    val phase: PlaybackPhase = PlaybackPhase.IDLE,
    val statusText: String = "就绪",
    val originalText: String = "",
    val spokenText: String = "",
    val wasTranslated: Boolean = false,
    val canPause: Boolean = true,
    val currentChunk: Int = 0,
    val totalChunks: Int = 0,
    val sourceLabel: String = "",
)

object PlaybackStateStore {
    private val _uiState = MutableStateFlow(PlaybackUiState())
    val uiState: StateFlow<PlaybackUiState> = _uiState.asStateFlow()

    private val _history = MutableStateFlow<List<HistoryEntry>>(emptyList())
    val history: StateFlow<List<HistoryEntry>> = _history.asStateFlow()

    private val _floatingRunning = MutableStateFlow(false)
    val floatingRunning: StateFlow<Boolean> = _floatingRunning.asStateFlow()

    private val bitmapLock = Any()
    private var capturedScreenBitmap: Bitmap? = null
    private var croppedOcrBitmap: Bitmap? = null

    fun updateState(transform: (PlaybackUiState) -> PlaybackUiState) {
        _uiState.value = transform(_uiState.value)
    }

    fun setFloatingRunning(running: Boolean) {
        _floatingRunning.value = running
    }

    fun setCapturedScreenBitmap(bitmap: Bitmap?) {
        synchronized(bitmapLock) {
            val prev = capturedScreenBitmap
            capturedScreenBitmap = bitmap
            if (prev != null && prev !== bitmap && !prev.isRecycled) {
                prev.recycle()
            }
        }
    }

    fun peekCapturedScreenBitmap(): Bitmap? = synchronized(bitmapLock) {
        capturedScreenBitmap?.takeIf { !it.isRecycled }
    }

    fun releaseCapturedScreenBitmap(bitmap: Bitmap, recycleBitmap: Boolean = true) {
        synchronized(bitmapLock) {
            if (capturedScreenBitmap !== bitmap) return
            capturedScreenBitmap = null
            if (recycleBitmap && !bitmap.isRecycled) bitmap.recycle()
        }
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

    fun discardPendingOcrBitmap(bitmap: Bitmap) {
        synchronized(bitmapLock) {
            if (croppedOcrBitmap === bitmap) setPendingOcrBitmap(null)
        }
    }

    fun recordHistory(
        originalText: String,
        spokenText: String,
        wasTranslated: Boolean,
        sourceLabel: String,
    ) {
        val current = _history.value
        if (current.firstOrNull()?.spokenText == spokenText) return
        val entry = HistoryEntry(
            id = System.currentTimeMillis(),
            originalText = originalText,
            spokenText = spokenText,
            wasTranslated = wasTranslated,
            sourceLabel = sourceLabel,
            timestampMs = System.currentTimeMillis(),
        )
        _history.value = (listOf(entry) + current).take(15)
    }

    fun clearHistory() {
        _history.value = emptyList()
    }
}
