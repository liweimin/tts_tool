package com.liweimin.ttsreader.core

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object AppLogger {
    private const val MAX_LINES = 400
    private val lock = Any()
    private val lines = ArrayDeque<String>(MAX_LINES)
    private val _logText = MutableStateFlow("")
    val logText: StateFlow<String> = _logText.asStateFlow()

    private var logFile: File? = null
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    fun init(context: Context) {
        synchronized(lock) {
            val dir = File(context.filesDir, "logs")
            if (!dir.exists()) dir.mkdirs()
            logFile = File(dir, "app.log")
            if (logFile?.exists() == true && (logFile?.length() ?: 0L) > 512 * 1024) {
                val backup = File(dir, "app.log.1")
                backup.delete()
                logFile?.renameTo(backup)
            }
        }
    }

    fun i(tag: String, message: String) {
        Log.i("TTSReader/$tag", message)
        append("INFO", tag, message)
    }

    fun w(tag: String, message: String, throwable: Throwable? = null) {
        if (throwable != null) {
            Log.w("TTSReader/$tag", message, throwable)
            append("WARN", tag, "$message (${throwable.javaClass.simpleName}: ${throwable.message})")
        } else {
            Log.w("TTSReader/$tag", message)
            append("WARN", tag, message)
        }
    }

    fun e(tag: String, message: String, throwable: Throwable? = null) {
        if (throwable != null) {
            Log.e("TTSReader/$tag", message, throwable)
            append("ERROR", tag, "$message (${throwable.javaClass.simpleName}: ${throwable.message})")
        } else {
            Log.e("TTSReader/$tag", message)
            append("ERROR", tag, message)
        }
    }

    fun clear() {
        synchronized(lock) {
            lines.clear()
            _logText.value = ""
            try {
                logFile?.writeText("")
            } catch (_: Exception) {
            }
        }
    }

    private fun append(level: String, tag: String, message: String) {
        val ts = synchronized(timeFormat) { timeFormat.format(Date()) }
        val line = "$ts [$level] $tag: $message"
        synchronized(lock) {
            if (lines.size >= MAX_LINES) {
                lines.removeFirst()
            }
            lines.addLast(line)
            _logText.value = lines.joinToString("\n")
            try {
                logFile?.appendText(line + "\n")
            } catch (_: Exception) {
            }
        }
    }
}
