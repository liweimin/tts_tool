package com.liweimin.ttsreader.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToInt

/**
 * 微软 Edge 神经网络语音 WebSocket 客户端（纯 Kotlin 实现，协议与最新版 edge-tts 完全一致）：
 * - 主端点：api.msedgeservices.com（支持 2026-10 微软迁移后的新接口）
 * - 备用端点：speech.platform.bing.com
 * - 自动处理 Sec-MS-GEC DRM 签名与 403 时钟偏移校准
 */
object EdgeTtsClient {

    private const val TAG = "EdgeTTS"
    private const val TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
    private const val CHROMIUM_FULL_VERSION = "143.0.3650.75"
    private const val CHROMIUM_MAJOR_VERSION = "143"
    private const val SEC_MS_GEC_VERSION = "1-$CHROMIUM_FULL_VERSION"
    private const val WIN_EPOCH_SECONDS = 11644473600.0

    private const val WSS_URL_PRIMARY =
        "wss://api.msedgeservices.com/tts/cognitiveservices/websocket/v1?Ocp-Apim-Subscription-Key=$TRUSTED_CLIENT_TOKEN"
    private const val WSS_URL_LEGACY =
        "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1?TrustedClientToken=$TRUSTED_CLIENT_TOKEN"

    @Volatile
    private var clockSkewSeconds: Double = 0.0

    private val secureRandom = SecureRandom()

    private val okHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }

    /** 在截屏跑 OCR 期间并行预热 Edge-TTS 域名 DNS/TLS 连接，缩短首句合成等待时间。 */
    suspend fun prewarmConnection() = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url("https://api.msedgeservices.com/")
                .head()
                .build()
            okHttpClient.newCall(req).execute().use { }
        } catch (_: Exception) {
        }
    }

    data class SynthesisResult(
        val mp3Bytes: ByteArray,
        val wordBoundaries: List<WordTiming> = emptyList(),
        val sentenceBoundaries: List<WordTiming> = emptyList(),
    )

    private class EdgeHttpStatusException(
        val code: Int,
        val serverDate: String?,
        message: String,
    ) : Exception(message)

    suspend fun synthesizeMp3(
        text: String,
        voiceId: String,
        speechRate: Float,
    ): ByteArray = synthesizeWithTimings(
        text = text,
        voiceId = voiceId,
        speechRate = speechRate,
        requestBoundaries = false,
    ).mp3Bytes

    suspend fun synthesizeWithTimings(
        text: String,
        voiceId: String,
        speechRate: Float,
        requestBoundaries: Boolean = true,
    ): SynthesisResult = withContext(Dispatchers.IO) {
        val cleaned = removeIncompatibleChars(text).trim()
        require(cleaned.isNotEmpty()) { "Text is empty after cleaning" }

        val rateStr = formatRatePercent(speechRate)
        val fullVoiceName = formatVoiceName(voiceId)
        var lastError: Throwable? = null

        // 微软主端点遇到 429 限流或短暂抖动时，用全新 MUID / ConnectionId 退避重试，不再立刻跳去已停用的旧端点
        val retryDelaysMs = longArrayOf(0L, 450L, 1100L)
        for ((attempt, waitMs) in retryDelaysMs.withIndex()) {
            if (waitMs > 0L) {
                delay(waitMs)
            }
            try {
                return@withContext synthesizeWithClockRetry(
                    WSS_URL_PRIMARY,
                    cleaned,
                    fullVoiceName,
                    rateStr,
                    requestBoundaries,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: EdgeHttpStatusException) {
                lastError = e
                if (e.code == 429 && attempt < retryDelaysMs.lastIndex) {
                    AppLogger.w(TAG, "Edge-TTS HTTP 429 on attempt ${attempt + 1}, retrying primary endpoint after backoff...")
                    continue
                }
                AppLogger.w(TAG, "Primary Edge-TTS endpoint failed (HTTP ${e.code})", e)
                break
            } catch (e: Throwable) {
                lastError = e
                if (attempt < retryDelaysMs.lastIndex) {
                    AppLogger.w(TAG, "Primary Edge-TTS attempt ${attempt + 1} failed, retrying...", e)
                    continue
                }
            }
        }

        // 兜底尝试旧端点一次
        try {
            return@withContext synthesizeWithClockRetry(
                WSS_URL_LEGACY,
                cleaned,
                fullVoiceName,
                rateStr,
                requestBoundaries,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            lastError = e
        }

        throw lastError ?: IllegalStateException("Edge-TTS synthesis failed")
    }

    private suspend fun synthesizeWithClockRetry(
        baseUrl: String,
        text: String,
        fullVoiceName: String,
        rateStr: String,
        requestBoundaries: Boolean,
    ): SynthesisResult {
        return try {
            executeWebSocketSynthesis(baseUrl, text, fullVoiceName, rateStr, requestBoundaries)
        } catch (e: EdgeHttpStatusException) {
            if (e.code == 403 && adjustClockSkewFromHeader(e.serverDate)) {
                AppLogger.i(TAG, "Adjusted Edge-TTS clock skew to ${clockSkewSeconds.roundToInt()}s, retrying...")
                executeWebSocketSynthesis(baseUrl, text, fullVoiceName, rateStr, requestBoundaries)
            } else {
                throw e
            }
        }
    }

    private suspend fun executeWebSocketSynthesis(
        baseUrl: String,
        text: String,
        fullVoiceName: String,
        rateStr: String,
        requestBoundaries: Boolean,
    ): SynthesisResult = suspendCancellableCoroutine { cont ->
        val connectionId = uuidHex()
        val requestId = uuidHex()
        val fullUrl = "$baseUrl&ConnectionId=$connectionId" +
            "&Sec-MS-GEC=${generateSecMsGec()}" +
            "&Sec-MS-GEC-Version=$SEC_MS_GEC_VERSION"

        val request = Request.Builder()
            .url(fullUrl)
            .header("Pragma", "no-cache")
            .header("Cache-Control", "no-cache")
            .header("Origin", "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold")
            .header("Accept-Language", "en-US,en;q=0.9")
            .header(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/$CHROMIUM_MAJOR_VERSION.0.0.0 Safari/537.36 " +
                    "Edg/$CHROMIUM_MAJOR_VERSION.0.0.0",
            )
            .header("Cookie", "muid=${generateMuid()};")
            .build()

        val audioBuffer = ByteArrayOutputStream(32 * 1024)
        val wordBoundaries = mutableListOf<WordTiming>()
        val sentenceBoundaries = mutableListOf<WordTiming>()
        var finished = false
        val boundaryFlag = if (requestBoundaries) "true" else "false"

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val ts = jsUtcDateString()
                val configMsg = buildString {
                    append("X-Timestamp:").append(ts).append("\r\n")
                    append("Content-Type:application/json; charset=utf-8\r\n")
                    append("Path:speech.config\r\n\r\n")
                    append(
                        """{"context":{"synthesis":{"audio":{"metadataoptions":{"sentenceBoundaryEnabled":"$boundaryFlag","wordBoundaryEnabled":"$boundaryFlag"},"outputFormat":"audio-24khz-48kbitrate-mono-mp3"}}}}"""
                    )
                    append("\r\n")
                }

                val escapedText = escapeXml(text)
                val ssml = "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='en-US'>" +
                    "<voice name='$fullVoiceName'>" +
                    "<prosody pitch='+0Hz' rate='$rateStr' volume='+0%'>" +
                    escapedText +
                    "</prosody></voice></speak>"

                val ssmlMsg = buildString {
                    append("X-RequestId:").append(requestId).append("\r\n")
                    append("Content-Type:application/ssml+xml\r\n")
                    append("X-Timestamp:").append(ts).append("Z\r\n")
                    append("Path:ssml\r\n\r\n")
                    append(ssml)
                }

                webSocket.send(configMsg)
                webSocket.send(ssmlMsg)
            }

            override fun onMessage(webSocket: WebSocket, textMessage: String) {
                if (finished) return
                if (requestBoundaries && textMessage.contains("Path:audio.metadata")) {
                    parseMetadataFrame(textMessage, wordBoundaries, sentenceBoundaries)
                    return
                }
                if (textMessage.contains("Path:turn.end")) {
                    finished = true
                    webSocket.close(1000, "done")
                    val bytes = audioBuffer.toByteArray()
                    if (cont.isActive) {
                        if (bytes.isNotEmpty()) {
                            cont.resume(
                                SynthesisResult(
                                    mp3Bytes = bytes,
                                    wordBoundaries = wordBoundaries.sortedBy { it.offsetMs },
                                    sentenceBoundaries = sentenceBoundaries.sortedBy { it.offsetMs },
                                )
                            )
                        } else {
                            cont.resumeWithException(IllegalStateException("Edge-TTS returned empty audio"))
                        }
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (finished) return
                val raw = bytes.toByteArray()
                if (raw.size < 2) return
                val headerLength = ((raw[0].toInt() and 0xFF) shl 8) or (raw[1].toInt() and 0xFF)
                val audioOffset = 2 + headerLength
                if (audioOffset > raw.size) return

                val headerText = String(raw, 2, headerLength, Charsets.UTF_8)
                if (headerText.contains("Path:audio") && audioOffset < raw.size) {
                    audioBuffer.write(raw, audioOffset, raw.size - audioOffset)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (finished) return
                finished = true
                if (!cont.isActive) return
                if (response != null) {
                    val serverDate = response.header("Date")
                    cont.resumeWithException(
                        EdgeHttpStatusException(
                            code = response.code,
                            serverDate = serverDate,
                            message = "Edge-TTS WebSocket HTTP ${response.code}: ${t.message}",
                        )
                    )
                } else {
                    cont.resumeWithException(t)
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (finished) return
                finished = true
                if (!cont.isActive) return
                val bytes = audioBuffer.toByteArray()
                if (bytes.isNotEmpty()) {
                    cont.resume(
                        SynthesisResult(
                            mp3Bytes = bytes,
                            wordBoundaries = wordBoundaries.sortedBy { it.offsetMs },
                            sentenceBoundaries = sentenceBoundaries.sortedBy { it.offsetMs },
                        )
                    )
                } else {
                    cont.resumeWithException(IllegalStateException("Edge-TTS closed early ($code: $reason)"))
                }
            }
        }

        val ws = okHttpClient.newWebSocket(request, listener)
        cont.invokeOnCancellation {
            finished = true
            ws.cancel()
        }
    }

    internal fun parseMetadataFrame(
        textMessage: String,
        wordBoundaries: MutableList<WordTiming>,
        sentenceBoundaries: MutableList<WordTiming>,
    ) {
        val bodyIdx = textMessage.indexOf("\r\n\r\n")
        val jsonBody = if (bodyIdx >= 0) textMessage.substring(bodyIdx + 4).trim() else textMessage.trim()
        if (!jsonBody.startsWith("{")) return
        try {
            val root = JSONObject(jsonBody)
            val items = root.optJSONArray("Metadata") ?: return
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                val type = item.optString("Type")
                val data = item.optJSONObject("Data") ?: continue
                val textObj = data.optJSONObject("text") ?: continue
                val tokenText = textObj.optString("Text")
                if (tokenText.isEmpty()) continue
                val offsetMs = (data.optLong("Offset", 0L) / 10_000L).coerceAtLeast(0L)
                val durationMs = (data.optLong("Duration", 0L) / 10_000L).coerceAtLeast(0L)
                val timing = WordTiming(text = tokenText, offsetMs = offsetMs, durationMs = durationMs)
                when (type) {
                    "WordBoundary" -> wordBoundaries.add(timing)
                    "SentenceBoundary" -> sentenceBoundaries.add(timing)
                }
            }
        } catch (_: Exception) {
            // 忽略单帧异常元数据，不影响音频流合成
        }
    }

    private fun formatVoiceName(voiceId: String): String {
        val trimmed = voiceId.trim()
        if (trimmed.startsWith("Microsoft Server Speech Text to Speech Voice")) {
            return trimmed
        }
        val match = Regex("^([a-z]{2,})-([A-Z]{2,})-(.+Neural)$").matchEntire(trimmed)
        if (match != null) {
            val lang = match.groupValues[1]
            var region = match.groupValues[2]
            var name = match.groupValues[3]
            val dashIdx = name.indexOf('-')
            if (dashIdx != -1) {
                region = "$region-${name.substring(0, dashIdx)}"
                name = name.substring(dashIdx + 1)
            }
            return "Microsoft Server Speech Text to Speech Voice ($lang-$region, $name)"
        }
        return "Microsoft Server Speech Text to Speech Voice (zh-CN, XiaoxiaoNeural)"
    }

    private fun formatRatePercent(speechRate: Float): String {
        val pct = ((speechRate - 1.0f) * 100f).roundToInt().coerceIn(-50, 100)
        return if (pct >= 0) "+$pct%" else "$pct%"
    }

    private fun generateSecMsGec(): String {
        val unixSeconds = (System.currentTimeMillis() / 1000L) + clockSkewSeconds.toLong()
        val winSeconds = unixSeconds + WIN_EPOCH_SECONDS.toLong()
        val roundedSeconds = Math.floorDiv(winSeconds, 300L) * 300L
        val fileTimeTicks = roundedSeconds * 10_000_000L
        val toHash = "$fileTimeTicks$TRUSTED_CLIENT_TOKEN"
        val digest = MessageDigest.getInstance("SHA-256").digest(toHash.toByteArray(Charsets.US_ASCII))
        return digest.joinToString("") { "%02X".format(it) }
    }

    private fun adjustClockSkewFromHeader(serverDateHeader: String?): Boolean {
        if (serverDateHeader.isNullOrBlank()) return false
        return try {
            val fmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("GMT")
            }
            val parsedDate = fmt.parse(serverDateHeader) ?: return false
            val serverSec = parsedDate.time / 1000.0
            val clientSec = (System.currentTimeMillis() / 1000.0) + clockSkewSeconds
            clockSkewSeconds += (serverSec - clientSec)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun generateMuid(): String {
        val bytes = ByteArray(16)
        secureRandom.nextBytes(bytes)
        return bytes.joinToString("") { "%02X".format(it) }
    }

    private fun uuidHex(): String = UUID.randomUUID().toString().replace("-", "")

    private fun jsUtcDateString(): String {
        val fmt = SimpleDateFormat("EEE MMM dd yyyy HH:mm:ss 'GMT+0000 (Coordinated Universal Time)'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date())
    }

    private fun removeIncompatibleChars(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            val code = ch.code
            if ((code in 0..8) || (code in 11..12) || (code in 14..31)) {
                sb.append(' ')
            } else {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun escapeXml(input: String): String {
        val sb = StringBuilder(input.length + 16)
        for (ch in input) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&apos;")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }
}
