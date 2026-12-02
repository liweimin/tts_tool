package com.liweimin.ttsreader.service

import android.accessibilityservice.AccessibilityService
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.Toast
import com.liweimin.ttsreader.core.AppLogger
import com.liweimin.ttsreader.core.selectedTextInRange

internal class SelectionReadOverlay(
    private val service: AccessibilityService,
    private val onRead: (String) -> Unit,
) {
    private data class Selection(
        val node: AccessibilityNodeInfo,
        val text: String,
        val eventSourceText: String? = null,
    )

    private val windowManager = checkNotNull(service.getSystemService(WindowManager::class.java))
    private var selection: Selection? = null
    private var button: Button? = null

    fun onEvent(event: AccessibilityEvent) {
        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED -> updateSelection(event)
            AccessibilityEvent.TYPE_VIEW_FOCUSED,
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                if (event.windowId == selection?.node?.windowId) dismiss()
            }
            AccessibilityEvent.TYPE_VIEW_CLICKED,
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                val current = selection
                if (current?.eventSourceText != null && event.windowId == current.node.windowId) dismiss()
            }
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> dismissIfWindowChanged(event)
        }
    }

    private fun updateSelection(event: AccessibilityEvent) {
        if (event.isPassword) {
            dismiss()
            return
        }
        val node = event.source
        val next = node?.selectionFrom(event)
        if (next == null) {
            node?.release()
            dismiss()
            return
        }

        selection?.node?.release()
        selection = next
        if (button == null) showButton()
    }

    private fun AccessibilityNodeInfo.selectionFrom(event: AccessibilityEvent): Selection? {
        val sourceText = readableText() ?: return null
        // Honor an explicit collapse from the source app before considering a cached node range.
        if (event.fromIndex >= 0 && event.fromIndex == event.toIndex) return null
        val nodeSelection = selectedTextInRange(sourceText, textSelectionStart, textSelectionEnd)
        if (nodeSelection != null) return Selection(this, nodeSelection)

        // Some views put the offsets on the event only. Match them to this exact source text.
        if (event.itemCount != sourceText.length && event.text.none { sourceText.contentEquals(it) }) return null
        val eventSelection = selectedTextInRange(sourceText, event.fromIndex, event.toIndex) ?: return null
        return Selection(this, eventSelection, sourceText.toString())
    }

    private fun dismissIfWindowChanged(event: AccessibilityEvent) {
        val sourceWindow = selection?.node?.windowId ?: return
        if (event.windowId == sourceWindow) return

        if (!isActiveWindow(sourceWindow)) dismiss()
    }

    private fun isActiveWindow(windowId: Int): Boolean {
        val activeWindow = service.rootInActiveWindow ?: return false
        return (activeWindow.windowId == windowId).also { activeWindow.release() }
    }

    private fun AccessibilityNodeInfo.readableText(): CharSequence? {
        if (isPassword || !isVisibleToUser ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && isAccessibilityDataSensitive)
        ) return null
        return text
    }

    private fun showButton() {
        val readButton = Button(service).apply {
            text = "读选区"
            contentDescription = "朗读选中文字"
            isAllCaps = false
            setTextColor(Color.WHITE)
            setPadding(dp(16), 0, dp(16), 0)
            minHeight = dp(48)
            minimumHeight = dp(48)
            minWidth = 0
            minimumWidth = 0
            backgroundTintList = null
            background = GradientDrawable().apply {
                setColor(Color.rgb(29, 58, 95))
                cornerRadius = dp(24).toFloat()
            }
            setOnClickListener { readCurrentSelection() }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = dp(12)
            y = dp(100)
        }
        try {
            windowManager.addView(readButton, params)
            button = readButton
        } catch (e: RuntimeException) {
            AppLogger.w(TAG, "Could not show selection read button", e)
            dismiss()
        }
    }

    private fun readCurrentSelection() {
        val current = selection ?: return
        val text = try {
            current.confirmText()
        } catch (_: IllegalStateException) {
            null
        }
        try {
            if (text == current.text) {
                onRead(current.text)
            } else {
                Toast.makeText(service, "请重新选中文字", Toast.LENGTH_SHORT).show()
            }
        } finally {
            dismiss()
        }
    }

    private fun Selection.confirmText(): String? {
        if (!node.refresh()) return null
        val sourceText = node.readableText() ?: return null
        val current = selectedTextInRange(sourceText, node.textSelectionStart, node.textSelectionEnd)
        if (current != null) return current
        if (eventSourceText != null && eventSourceText.contentEquals(sourceText) && isActiveWindow(node.windowId)) {
            return text
        }
        return null
    }

    fun dismiss() {
        selection?.node?.release()
        selection = null
        val attached = button ?: return
        button = null
        try {
            windowManager.removeViewImmediate(attached)
        } catch (_: IllegalArgumentException) {
            // The system may already have removed accessibility windows on unbind.
        }
    }

    private fun dp(value: Int): Int =
        (value * service.resources.displayMetrics.density + 0.5f).toInt()

    @Suppress("DEPRECATION")
    private fun AccessibilityNodeInfo.release() = recycle()

    companion object {
        private const val TAG = "SelectionRead"
    }
}
