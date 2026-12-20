package com.liweimin.ttsreader.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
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
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToInt

/**
 * 微软 Edge 神经网络语音健康与熔断追踪器：
 * - 默认 [cooldownMs] = 0L（不锁死多屏冷却），单屏超时降级本地后，下一屏立即重新优先尝试微软自然语音；
 * - 若显式配置正数 [cooldownMs]，则连续 [failureThreshold] 屏失败后进入冷却期，到期自动恢复试探。
 */
internal class EdgeHealthTracker(
    private val failureThreshold: Int = 2,
    private val cooldownMs: Long = 0L,
) {
    private var consecutiveFailures: Int = 0
    private var cooldownUntilMs: Long = 0L

    @Synchronized
    fun shouldUseEdge(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (cooldownMs <= 0L || cooldownUntilMs <= 0L) return true
        if (nowMs >= cooldownUntilMs) {
            cooldownUntilMs = 0L
            return true
        }
        return false
    }

    @Synchronized
    fun remainingCooldownSeconds(nowMs: Long = System.currentTimeMillis()): Long {
        if (cooldownMs <= 0L || cooldownUntilMs <= nowMs) return 0L
        return ((cooldownUntilMs - nowMs) + 999L) / 1000L
    }

    @Synchronized
    fun recordSuccess() {
        consecutiveFailures = 0
        cooldownUntilMs = 0L
    }

    /** 返回 true 表示本次失败已触发冷却期。 */
    @Synchronized
    fun recordScreenFailure(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (cooldownMs <= 0L) return false
        consecutiveFailures++
        if (consecutiveFailures >= failureThreshold) {
            cooldownUntilMs = nowMs + cooldownMs
            return true
        }
        return false
    }
}

/**
 * 微软 Edge 神经网络语音 WebSocket 客户端（纯 Kotlin 实现，协议与最新版 edge-tts 完全一致）：
 * - 仅使用现行主端点 api.msedgeservices.com（已移除废弃旧端点，避免额外超时拖延）；
 * - 移除 pingInterval(20s) 防止僵尸 WebSocket 被心跳无限续命；
 * - 每次合成均有严格「首包音频超时 + 协程总硬超时」，首片第 1 次 3.2s 无首包（兼容晚高峰波动）失败后
 *   立即换全新连接抢救 1 次（2.8s），总首包等待上限约 6.15s，超时立刻抛错供本屏秒切本地离线语音，
 *   下一屏自动重新优先使用微软语音（不锁定长冷却）。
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

    private data class AttemptBudget(
        val delayBeforeMs: Long,
        val firstAudioTimeoutMs: Long,
        val totalTimeoutMs: Long,
    )

    // 首片预算（结合晚高峰真机日志调优）：第 1 次 3.2s 无首包 / 4.5s 总硬超时 → 换全新连接抢救 1 次（2.8s / 3.8s），首包假死总上限 ~6.15s
    private val FIRST_CHUNK_BUDGETS = listOf(
        AttemptBudget(delayBeforeMs = 0L, firstAudioTimeoutMs = 3_200L, totalTimeoutMs = 4_500L),
        AttemptBudget(delayBeforeMs = 150L, firstAudioTimeoutMs = 2_800L, totalTimeoutMs = 3_800L),
    )

    // 后台后半屏大片预算（此时首片正在朗读，无需焦虑，但同样严禁无限挂死）
    private val BACKGROUND_CHUNK_BUDGETS = listOf(
        AttemptBudget(delayBeforeMs = 0L, firstAudioTimeoutMs = 4_000L, totalTimeoutMs = 9_000L),
        AttemptBudget(delayBeforeMs = 250L, firstAudioTimeoutMs = 3_500L, totalTimeoutMs = 8_000L),
    )

    // 取消跨屏长冷却：单屏超时降级本地后，下一屏立即重新优先尝试微软自然语音
    internal val healthTracker = EdgeHealthTracker(failureThreshold = 2, cooldownMs = 0L)

    fun shouldUseEdgeNow(): Boolean = healthTracker.shouldUseEdge()

    fun remainingCooldownSeconds(): Long = healthTracker.remainingCooldownSeconds()

    fun recordScreenSuccess() = healthTracker.recordSuccess()

    fun recordScreenFallback(): Boolean = healthTracker.recordScreenFailure()

    @Volatile
    private var clockSkewSeconds: Double = 0.0

    private val secureRandom = SecureRandom()

    private val okHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            // 严禁设置 pingInterval：短连接单次合成仅需数秒，心跳回包会给僵尸 WebSocket 续命导致读超时永远不触发
            .build()
    }

    /** 在截屏跑 OCR 期间并行预热 Edge-TTS 域名 DNS/TLS 连接，缩短首句合成等待时间。 */
    suspend fun prewarmConnection() = withContext(Dispatchers.IO) {
        if (!shouldUseEdgeNow()) return@withContext
        try {
            withTimeout(2_500L) {
                val req = Request.Builder()
                    .url("https://api.msedgeservices.com/")
                    .head()
                    .build()
                okHttpClient.newCall(req).execute().use { }
            }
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
        isFirstChunk = true,
    ).mp3Bytes

    suspend fun synthesizeWithTimings(
        text: String,
        voiceId: String,
        speechRate: Float,
        requestBoundaries: Boolean = true,
        isFirstChunk: Boolean = false,
    ): SynthesisResult = withContext(Dispatchers.IO) {
        val cleaned = removeIncompatibleChars(text).trim()
        require(cleaned.isNotEmpty()) { "Text is empty after cleaning" }

        val rateStr = formatRatePercent(speechRate)
        val fullVoiceName = formatVoiceName(voiceId)
        val budgets = if (isFirstChunk) FIRST_CHUNK_BUDGETS else BACKGROUND_CHUNK_BUDGETS
        var lastError: Throwable? = null

        for ((attempt, budget) in budgets.withIndex()) {
            if (budget.delayBeforeMs > 0L) {
                delay(budget.delayBeforeMs)
            }
            val attemptStart = System.currentTimeMillis()
            try {
                return@withContext synthesizeWithClockRetry(
                    baseUrl = WSS_URL_PRIMARY,
                    text = cleaned,
                    fullVoiceName = fullVoiceName,
                    rateStr = rateStr,
                    requestBoundaries = requestBoundaries,
                    firstAudioTimeoutMs = budget.firstAudioTimeoutMs,
                    totalTimeoutMs = budget.totalTimeoutMs,
                )
            } catch (e: TimeoutCancellationException) {
                val elapsed = System.currentTimeMillis() - attemptStart
                lastError = TimeoutException("Edge-TTS total timeout after ${elapsed}ms (limit=${budget.totalTimeoutMs}ms)")
                AppLogger.w(
                    TAG,
                    "Edge-TTS attempt ${attempt + 1}/${budgets.size} hit hard timeout (${elapsed}ms/${budget.totalTimeoutMs}ms, firstChunk=$isFirstChunk).",
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: EdgeHttpStatusException) {
                lastError = e
                if (e.code == 429 && attempt < budgets.lastIndex) {
                    AppLogger.w(TAG, "Edge-TTS HTTP 429 on attempt ${attempt + 1}, retrying with fresh MUID...")
                    continue
                }
                AppLogger.w(TAG, "Edge-TTS endpoint failed (HTTP ${e.code})", e)
                if (e.code !in 500..599 && e.code != 429) {
                    break
                }
            } catch (e: Throwable) {
                val elapsed = System.currentTimeMillis() - attemptStart
                lastError = e
                if (attempt < budgets.lastIndex) {
                    AppLogger.w(TAG, "Edge-TTS attempt ${attempt + 1}/${budgets.size} failed in ${elapsed}ms (${e.message}), retrying fresh connection...")
                } else {
                    AppLogger.w(TAG, "Edge-TTS final attempt ${attempt + 1}/${budgets.size} failed in ${elapsed}ms (${e.message}).")
                }
            }
        }

        throw lastError ?: IllegalStateException("Edge-TTS synthesis failed")
    }

    private suspend fun synthesizeWithClockRetry(
        baseUrl: String,
        text: String,
        fullVoiceName: String,
        rateStr: String,
        requestBoundaries: Boolean,
        firstAudioTimeoutMs: Long,
        totalTimeoutMs: Long,
    ): SynthesisResult {
        return try {
            withTimeout(totalTimeoutMs) {
                executeWebSocketSynthesis(
                    baseUrl = baseUrl,
                    text = text,
                    fullVoiceName = fullVoiceName,
                    rateStr = rateStr,
                    requestBoundaries = requestBoundaries,
                    firstAudioTimeoutMs = firstAudioTimeoutMs,
                )
            }
        } catch (e: EdgeHttpStatusException) {
            if (e.code == 403 && adjustClockSkewFromHeader(e.serverDate)) {
                AppLogger.i(TAG, "Adjusted Edge-TTS clock skew to ${clockSkewSeconds.roundToInt()}s, retrying...")
                withTimeout(totalTimeoutMs) {
                    executeWebSocketSynthesis(
                        baseUrl = baseUrl,
                        text = text,
                        fullVoiceName = fullVoiceName,
                        rateStr = rateStr,
                        requestBoundaries = requestBoundaries,
                        firstAudioTimeoutMs = firstAudioTimeoutMs,
                    )
                }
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
        firstAudioTimeoutMs: Long,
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
        val finished = AtomicBoolean(false)
        val receivedFirstAudio = AtomicBoolean(false)
        val boundaryFlag = if (requestBoundaries) "true" else "false"
        var wsRef: WebSocket? = null

        // 首包看门狗：如果在 firstAudioTimeoutMs 内完全没收到任何音频字节（典型“接通但假死”），立刻强制掐断连接
        val firstAudioWatchdog = CoroutineScope(Dispatchers.IO).launch {
            delay(firstAudioTimeoutMs)
            if (!receivedFirstAudio.get() && finished.compareAndSet(false, true)) {
                wsRef?.cancel()
                if (cont.isActive) {
                    cont.resumeWithException(
                        TimeoutException("Edge-TTS stalled without first audio byte after ${firstAudioTimeoutMs}ms"),
                    )
                }
            }
        }

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (finished.get()) {
                    webSocket.cancel()
                    return
                }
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
                if (finished.get()) return
                if (requestBoundaries && textMessage.contains("Path:audio.metadata")) {
                    parseMetadataFrame(textMessage, wordBoundaries, sentenceBoundaries)
                    return
                }
                if (textMessage.contains("Path:turn.end")) {
                    if (!finished.compareAndSet(false, true)) return
                    firstAudioWatchdog.cancel()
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
                if (finished.get()) return
                val raw = bytes.toByteArray()
                if (raw.size < 2) return
                val headerLength = ((raw[0].toInt() and 0xFF) shl 8) or (raw[1].toInt() and 0xFF)
                val audioOffset = 2 + headerLength
                if (audioOffset > raw.size) return

                val headerText = String(raw, 2, headerLength, Charsets.UTF_8)
                if (headerText.contains("Path:audio") && audioOffset < raw.size) {
                    if (receivedFirstAudio.compareAndSet(false, true)) {
                        firstAudioWatchdog.cancel()
                    }
                    audioBuffer.write(raw, audioOffset, raw.size - audioOffset)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!finished.compareAndSet(false, true)) return
                firstAudioWatchdog.cancel()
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
                if (!finished.compareAndSet(false, true)) return
                firstAudioWatchdog.cancel()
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
        wsRef = ws
        cont.invokeOnCancellation {
            finished.set(true)
            firstAudioWatchdog.cancel()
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
