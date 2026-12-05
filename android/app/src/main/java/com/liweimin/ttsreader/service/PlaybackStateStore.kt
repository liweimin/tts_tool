package com.liweimin.ttsreader.service

import android.graphics.Bitmap
import com.liweimin.ttsreader.core.InteractiveClause
import com.liweimin.ttsreader.core.TextBox
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class PlaybackPhase {
    IDLE,
    PREPARING,
    SPEAKING,
    PAUSED,
}

data class PlaybackUiState(
    val phase: PlaybackPhase = PlaybackPhase.IDLE,
    val statusText: String = "就绪",
    val spokenText: String = "",
    val wasTranslated: Boolean = false,
    val currentChunk: Int = 0,
    val totalChunks: Int = 0,
)

data class PendingOcrRequest(
    val bitmap: Bitmap,
    val cropLeft: Int = 0,
    val cropTop: Int = 0,
    val trackHighlight: Boolean = false,
)

object PlaybackStateStore {
    private val _uiState = MutableStateFlow(PlaybackUiState())
    val uiState: StateFlow<PlaybackUiState> = _uiState.asStateFlow()

    private val _floatingRunning = MutableStateFlow(false)
    val floatingRunning: StateFlow<Boolean> = _floatingRunning.asStateFlow()

    private val _highlightBoxes = MutableStateFlow<List<TextBox>>(emptyList())
    val highlightBoxes: StateFlow<List<TextBox>> = _highlightBoxes.asStateFlow()

    private val _interactiveClauses = MutableStateFlow<List<InteractiveClause>>(emptyList())
    val interactiveClauses: StateFlow<List<InteractiveClause>> = _interactiveClauses.asStateFlow()

    private val _ocrMorePending = MutableStateFlow(false)
    val ocrMorePending: StateFlow<Boolean> = _ocrMorePending.asStateFlow()

    private val bitmapLock = Any()
    private var pendingOcrRequest: PendingOcrRequest? = null

    fun updateState(transform: (PlaybackUiState) -> PlaybackUiState) {
        _uiState.value = transform(_uiState.value)
    }

    fun setFloatingRunning(running: Boolean) {
        _floatingRunning.value = running
    }

    fun updateHighlightBoxes(boxes: List<TextBox>) {
        _highlightBoxes.value = boxes
    }

    fun updateInteractiveClauses(clauses: List<InteractiveClause>) {
        _interactiveClauses.value = clauses
    }

    fun setOcrMorePending(pending: Boolean) {
        _ocrMorePending.value = pending
    }

    fun clearHighlightBoxes() {
        if (_highlightBoxes.value.isNotEmpty()) {
            _highlightBoxes.value = emptyList()
        }
    }

    fun clearReadingSessionData() {
        clearHighlightBoxes()
        if (_interactiveClauses.value.isNotEmpty()) {
            _interactiveClauses.value = emptyList()
        }
        if (_ocrMorePending.value) {
            _ocrMorePending.value = false
        }
    }

    fun setPendingOcrRequest(request: PendingOcrRequest?) {
        synchronized(bitmapLock) {
            val prev = pendingOcrRequest?.bitmap
            pendingOcrRequest = request
            if (prev != null && prev !== request?.bitmap && !prev.isRecycled) {
                prev.recycle()
            }
        }
    }

    fun consumePendingOcrRequest(): PendingOcrRequest? = synchronized(bitmapLock) {
        val req = pendingOcrRequest
        pendingOcrRequest = null
        req?.takeIf { !it.bitmap.isRecycled }
    }
}
