package com.liweimin.ttsreader.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.InetAddress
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
import java.util.concurrent.atomic.AtomicLong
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
 * IPv4 优先 DNS 解析器：保留 IPv6 兜底能力，但优先尝试 IPv4，避免手机 Wi-Fi/5G 下 IPv6 劣化白耗建连时间。
 */
internal object Ipv4PreferredDns : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val addresses = Dns.SYSTEM.lookup(hostname)
        return sortAddressesIpv4First(addresses)
    }

    internal fun sortAddressesIpv4First(addresses: List<InetAddress>): List<InetAddress> {
        if (addresses.size <= 1) return addresses
        return addresses.sortedBy { if (it is Inet4Address) 0 else 1 }
    }
}

/**
 * 微软 Edge 神经网络语音 WebSocket 客户端（纯 Kotlin 实现，协议与最新版 edge-tts 完全一致）：
 * - 仅使用现行主端点 api.msedgeservices.com，并启用 IPv4 优先 DNS 避开移动端 IPv6 劣化；
 * - 移除 pingInterval(20s) 防止僵尸 WebSocket 被心跳无限续命；
 * - 首片采用「慢连接双路竞速（Hedged Request）+ 来流活跃保活」策略：
 *   1. 网好时（< 2.5s 首包）仅建 1 条连接，零额外开销；
 *   2. 若主连接 2.5s 仍未收到首包音频，不强杀主连接，并发拉起备用新连接竞速，谁先吐音用谁并立即取消另一条；
 *   3. 一旦收到首包音频即解除首包总上限，改为「每 2.5s 有新音频字节即保活（总上限 10s）」，彻底杜绝正在传 MP3 被硬掐断；
 *   4. 若双路均 5.5s 内无首包，则果断止损降级本地语音（比原 6.15s 更快）；
 * - 细分记录 open / firstAudio / total 阶段耗时，便于日志一眼定位慢在握手还是服务端推理。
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

    internal data class TimingConfig(
        val firstChunkHedgeDelayMs: Long = 2_500L,
        val firstChunkEarlyFailRetryDelayMs: Long = 150L,
        val firstChunkFirstAudioCapMs: Long = 5_500L,
        val firstChunkAudioIdleTimeoutMs: Long = 2_500L,
        val firstChunkPostAudioMaxMs: Long = 10_000L,
        val backgroundFirstAudioTimeoutMs: Long = 4_500L,
        val backgroundRetryDelayMs: Long = 250L,
        val backgroundAudioIdleTimeoutMs: Long = 3_500L,
        val backgroundPostAudioMaxMs: Long = 14_000L,
    )

    // 取消跨屏长冷却：单屏超时降级本地后，下一屏立即重新优先尝试微软自然语音
    internal val healthTracker = EdgeHealthTracker(failureThreshold = 2, cooldownMs = 0L)

    // 供本地 WebSocket 端到端测试注入的覆写开关（生产环境恒为默认值）
    @Volatile
    internal var primaryWssUrlOverride: String? = null

    @Volatile
    internal var okHttpClientOverride: OkHttpClient? = null

    @Volatile
    internal var timingConfig: TimingConfig = TimingConfig()

    internal fun resetTestOverrides() {
        primaryWssUrlOverride = null
        okHttpClientOverride = null
        timingConfig = TimingConfig()
        clockSkewSeconds = 0.0
    }

    fun shouldUseEdgeNow(): Boolean = healthTracker.shouldUseEdge()

    fun remainingCooldownSeconds(): Long = healthTracker.remainingCooldownSeconds()

    fun recordScreenSuccess() = healthTracker.recordSuccess()

    fun recordScreenFallback(): Boolean = healthTracker.recordScreenFailure()

    @Volatile
    private var clockSkewSeconds: Double = 0.0

    private val secureRandom = SecureRandom()

    private val defaultOkHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(Ipv4PreferredDns)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            // 严禁设置 pingInterval：短连接单次合成仅需数秒，心跳回包会给僵尸 WebSocket 续命导致读超时永远不触发
            .build()
    }

    private fun activeClient(): OkHttpClient = okHttpClientOverride ?: defaultOkHttpClient

    private fun activeBaseUrl(): String = primaryWssUrlOverride ?: WSS_URL_PRIMARY

    /** 在截屏跑 OCR 期间并行预热 Edge-TTS 域名 DNS 缓存，缩短首句合成等待时间。 */
    suspend fun prewarmConnection() = withContext(Dispatchers.IO) {
        if (!shouldUseEdgeNow()) return@withContext
        try {
            withTimeout(2_500L) {
                val req = Request.Builder()
                    .url("https://api.msedgeservices.com/")
                    .head()
                    .build()
                activeClient().newCall(req).execute().use { }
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

    private class LostRaceCancellationException : CancellationException("Lost hedged Edge-TTS race")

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
        val baseUrl = activeBaseUrl()
        val cfg = timingConfig

        if (isFirstChunk) {
            synthesizeFirstChunkHedged(
                baseUrl = baseUrl,
                text = cleaned,
                fullVoiceName = fullVoiceName,
                rateStr = rateStr,
                requestBoundaries = requestBoundaries,
                cfg = cfg,
            )
        } else {
            synthesizeBackgroundSerial(
                baseUrl = baseUrl,
                text = cleaned,
                fullVoiceName = fullVoiceName,
                rateStr = rateStr,
                requestBoundaries = requestBoundaries,
                cfg = cfg,
            )
        }
    }

    /**
     * 首片慢连接双路竞速（Hedged Request）：
     * - 主连接在 [TimingConfig.firstChunkHedgeDelayMs]（默认 2.5s）内吐出首包音频，则完全不发起第 2 条连接；
     * - 若主连接满 2.5s 仍未吐出首包音频，保留主连接并并发拉起备用新连接竞速；
     * - 任意一路抢先收到首包音频，立刻取消另一路，并切换为「活跃流保活」直到下载完成；
     * - 若主连接在 2.5s 前就提前报错（如断连/429/5xx），不等满 2.5s，短暂退避后立即启动备用连接；
     * - 双路均在 [TimingConfig.firstChunkFirstAudioCapMs]（默认 5.5s）内无首包，立刻双杀止损抛错降级本地。
     */
    private suspend fun synthesizeFirstChunkHedged(
        baseUrl: String,
        text: String,
        fullVoiceName: String,
        rateStr: String,
        requestBoundaries: Boolean,
        cfg: TimingConfig,
    ): SynthesisResult = coroutineScope {
        val raceStartMs = System.currentTimeMillis()
        val firstAudioClaimed = AtomicBoolean(false)
        val primaryDoneSignal = CompletableDeferred<Unit>()
        val winnerResult = CompletableDeferred<SynthesisResult>()
        val primaryOpenDurMs = AtomicLong(-1L)
        val backupOpenDurMs = AtomicLong(-1L)

        val stateLock = Any()
        var primaryError: Throwable? = null
        var backupError: Throwable? = null
        var primaryFinished = false
        var backupStarted = false
        var backupFinished = false
        var nonRetryableFailure = false
        var primaryJob: Job? = null
        var backupJob: Job? = null
        var capJob: Job? = null

        fun legOpenSummary(openDurMs: Long, started: Boolean): String = when {
            !started -> "not-started"
            openDurMs >= 0L -> "opened@${openDurMs}ms/no-audio"
            else -> "handshake-pending"
        }

        fun maybeCompleteFailureLocked(triggerError: Throwable? = null) {
            if (winnerResult.isCompleted) return
            if (nonRetryableFailure) {
                winnerResult.completeExceptionally(
                    triggerError ?: backupError ?: primaryError ?: IllegalStateException("Edge-TTS synthesis failed"),
                )
                return
            }
            if (primaryFinished && (!backupStarted || backupFinished)) {
                val chosen = triggerError ?: backupError ?: primaryError ?: IllegalStateException("Edge-TTS synthesis failed")
                winnerResult.completeExceptionally(chosen)
            }
        }

        fun onLegClaimedFirstAudio(legName: String): Boolean {
            if (!firstAudioClaimed.compareAndSet(false, true)) {
                return false
            }
            capJob?.cancel()
            if (legName == "primary") {
                backupJob?.cancel()
            } else {
                primaryJob?.cancel()
            }
            return true
        }

        // 首包总截止看门狗：只要尚未有任何一路吐出首包音频，到 5.5s 立即双路止损
        capJob = launch {
            delay(cfg.firstChunkFirstAudioCapMs)
            if (!firstAudioClaimed.get() && !winnerResult.isCompleted) {
                val elapsed = System.currentTimeMillis() - raceStartMs
                val bStarted = synchronized(stateLock) { backupStarted }
                val summary = "primary=${legOpenSummary(primaryOpenDurMs.get(), true)}, backup=${legOpenSummary(backupOpenDurMs.get(), bStarted)}"
                val err = TimeoutException(
                    "Edge-TTS stalled without first audio byte after ${cfg.firstChunkFirstAudioCapMs}ms ($summary)",
                )
                AppLogger.w(
                    TAG,
                    "Edge-TTS first-chunk hedged race timed out in ${elapsed}ms without first audio byte ($summary).",
                )
                primaryJob?.cancel()
                backupJob?.cancel()
                winnerResult.completeExceptionally(err)
            }
        }

        // 第 1 路主连接立即出发
        primaryJob = launch {
            val legStart = System.currentTimeMillis()
            try {
                val res = synthesizeWithClockRetry(
                    baseUrl = baseUrl,
                    text = text,
                    fullVoiceName = fullVoiceName,
                    rateStr = rateStr,
                    requestBoundaries = requestBoundaries,
                    legName = "primary",
                    firstAudioTimeoutMs = cfg.firstChunkFirstAudioCapMs,
                    audioIdleTimeoutMs = cfg.firstChunkAudioIdleTimeoutMs,
                    postAudioMaxMs = cfg.firstChunkPostAudioMaxMs,
                    onOpenRecorded = { dur -> primaryOpenDurMs.compareAndSet(-1L, dur) },
                    onFirstAudioClaimed = { onLegClaimedFirstAudio("primary") },
                )
                winnerResult.complete(res)
            } catch (_: LostRaceCancellationException) {
                // 已被备用连接抢先接管，正常退出
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                val elapsed = System.currentTimeMillis() - legStart
                val retryable = isRetryableError(e)
                synchronized(stateLock) {
                    primaryError = e
                    primaryFinished = true
                    if (!retryable || firstAudioClaimed.get()) {
                        nonRetryableFailure = true
                    }
                    if (!winnerResult.isCompleted) {
                        if (nonRetryableFailure) {
                            AppLogger.w(TAG, "Edge-TTS primary leg failed in ${elapsed}ms (${e.message}), not retrying.")
                            maybeCompleteFailureLocked(e)
                        } else {
                            AppLogger.w(TAG, "Edge-TTS primary leg failed in ${elapsed}ms (${e.message}), escalating backup leg...")
                            if (backupStarted && backupFinished) {
                                maybeCompleteFailureLocked(e)
                            }
                        }
                    }
                }
            } finally {
                primaryDoneSignal.complete(Unit)
            }
        }

        // 竞速调度器：2.5s 内主连接未吐音（或主连接提前报错且可重试），立即拉起第 2 路备用连接
        val hedgeLauncher = launch {
            val earlyFailed = kotlinx.coroutines.withTimeoutOrNull(cfg.firstChunkHedgeDelayMs) {
                primaryDoneSignal.await()
                true
            } ?: false

            if (firstAudioClaimed.get() || winnerResult.isCompleted) return@launch
            val shouldSkip = synchronized(stateLock) { nonRetryableFailure }
            if (shouldSkip) return@launch

            if (earlyFailed && cfg.firstChunkEarlyFailRetryDelayMs > 0L) {
                delay(cfg.firstChunkEarlyFailRetryDelayMs)
            }
            if (firstAudioClaimed.get() || winnerResult.isCompleted) return@launch

            val elapsedSoFar = System.currentTimeMillis() - raceStartMs
            val remainingCapMs = (cfg.firstChunkFirstAudioCapMs - elapsedSoFar).coerceAtLeast(1_200L)
            synchronized(stateLock) {
                backupStarted = true
            }
            AppLogger.i(
                TAG,
                if (earlyFailed) {
                    "Edge-TTS launching backup leg after primary failure at ${elapsedSoFar}ms (budget=${remainingCapMs}ms)..."
                } else {
                    "Edge-TTS primary slow (${elapsedSoFar}ms without first audio, ${legOpenSummary(primaryOpenDurMs.get(), true)}), hedging backup leg in parallel (remaining=${remainingCapMs}ms)..."
                },
            )

            backupJob = launch {
                val legStart = System.currentTimeMillis()
                try {
                    val res = synthesizeWithClockRetry(
                        baseUrl = baseUrl,
                        text = text,
                        fullVoiceName = fullVoiceName,
                        rateStr = rateStr,
                        requestBoundaries = requestBoundaries,
                        legName = "backup",
                        firstAudioTimeoutMs = remainingCapMs,
                        audioIdleTimeoutMs = cfg.firstChunkAudioIdleTimeoutMs,
                        postAudioMaxMs = cfg.firstChunkPostAudioMaxMs,
                        onOpenRecorded = { dur -> backupOpenDurMs.compareAndSet(-1L, dur) },
                        onFirstAudioClaimed = { onLegClaimedFirstAudio("backup") },
                    )
                    winnerResult.complete(res)
                } catch (_: LostRaceCancellationException) {
                    // 主连接已抢先吐音接管，正常退出
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    val elapsed = System.currentTimeMillis() - legStart
                    synchronized(stateLock) {
                        backupError = e
                        backupFinished = true
                        if (firstAudioClaimed.get()) {
                            nonRetryableFailure = true
                        }
                        if (!winnerResult.isCompleted) {
                            AppLogger.w(TAG, "Edge-TTS backup leg failed in ${elapsed}ms (${e.message}).")
                            if (nonRetryableFailure || primaryFinished) {
                                maybeCompleteFailureLocked(e)
                            }
                        }
                    }
                }
            }
        }

        try {
            winnerResult.await()
        } finally {
            capJob?.cancel()
            hedgeLauncher.cancel()
            primaryJob?.cancel()
            backupJob?.cancel()
        }
    }

    /**
     * 后台后半屏大片采用串行双次尝试（此时首片已在播，不占双连接），且两次均享有充足首包预算与来流活跃保活。
     */
    private suspend fun synthesizeBackgroundSerial(
        baseUrl: String,
        text: String,
        fullVoiceName: String,
        rateStr: String,
        requestBoundaries: Boolean,
        cfg: TimingConfig,
    ): SynthesisResult {
        val retryDelays = longArrayOf(0L, cfg.backgroundRetryDelayMs)
        var lastError: Throwable? = null
        for ((attempt, delayMs) in retryDelays.withIndex()) {
            if (delayMs > 0L) delay(delayMs)
            val attemptStart = System.currentTimeMillis()
            try {
                return synthesizeWithClockRetry(
                    baseUrl = baseUrl,
                    text = text,
                    fullVoiceName = fullVoiceName,
                    rateStr = rateStr,
                    requestBoundaries = requestBoundaries,
                    legName = "bg#${attempt + 1}",
                    firstAudioTimeoutMs = cfg.backgroundFirstAudioTimeoutMs,
                    audioIdleTimeoutMs = cfg.backgroundAudioIdleTimeoutMs,
                    postAudioMaxMs = cfg.backgroundPostAudioMaxMs,
                    onFirstAudioClaimed = null,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                val elapsed = System.currentTimeMillis() - attemptStart
                lastError = e
                if (!isRetryableError(e) || attempt == retryDelays.lastIndex) {
                    AppLogger.w(
                        TAG,
                        "Edge-TTS background attempt ${attempt + 1}/${retryDelays.size} failed in ${elapsed}ms (${e.message}).",
                    )
                    break
                }
                AppLogger.w(
                    TAG,
                    "Edge-TTS background attempt ${attempt + 1}/${retryDelays.size} failed in ${elapsed}ms (${e.message}), retrying fresh connection...",
                )
            }
        }
        throw lastError ?: IllegalStateException("Edge-TTS background synthesis failed")
    }

    private fun isRetryableError(e: Throwable): Boolean {
        return when (e) {
            is EdgeHttpStatusException -> e.code == 429 || e.code in 500..599
            else -> true
        }
    }

    private suspend fun synthesizeWithClockRetry(
        baseUrl: String,
        text: String,
        fullVoiceName: String,
        rateStr: String,
        requestBoundaries: Boolean,
        legName: String,
        firstAudioTimeoutMs: Long,
        audioIdleTimeoutMs: Long,
        postAudioMaxMs: Long,
        onOpenRecorded: ((Long) -> Unit)? = null,
        onFirstAudioClaimed: (() -> Boolean)? = null,
    ): SynthesisResult {
        return try {
            executeWebSocketSynthesis(
                baseUrl = baseUrl,
                text = text,
                fullVoiceName = fullVoiceName,
                rateStr = rateStr,
                requestBoundaries = requestBoundaries,
                legName = legName,
                firstAudioTimeoutMs = firstAudioTimeoutMs,
                audioIdleTimeoutMs = audioIdleTimeoutMs,
                postAudioMaxMs = postAudioMaxMs,
                onOpenRecorded = onOpenRecorded,
                onFirstAudioClaimed = onFirstAudioClaimed,
            )
        } catch (e: EdgeHttpStatusException) {
            if (e.code == 403 && adjustClockSkewFromHeader(e.serverDate)) {
                AppLogger.i(TAG, "Adjusted Edge-TTS clock skew to ${clockSkewSeconds.roundToInt()}s, retrying...")
                executeWebSocketSynthesis(
                    baseUrl = baseUrl,
                    text = text,
                    fullVoiceName = fullVoiceName,
                    rateStr = rateStr,
                    requestBoundaries = requestBoundaries,
                    legName = "$legName-skew",
                    firstAudioTimeoutMs = firstAudioTimeoutMs,
                    audioIdleTimeoutMs = audioIdleTimeoutMs,
                    postAudioMaxMs = postAudioMaxMs,
                    onOpenRecorded = onOpenRecorded,
                    onFirstAudioClaimed = onFirstAudioClaimed,
                )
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
        legName: String,
        firstAudioTimeoutMs: Long,
        audioIdleTimeoutMs: Long,
        postAudioMaxMs: Long,
        onOpenRecorded: ((Long) -> Unit)?,
        onFirstAudioClaimed: (() -> Boolean)?,
    ): SynthesisResult = coroutineScope {
        val parentScope = this
        val startMs = System.currentTimeMillis()
        val openAtMs = AtomicLong(-1L)
        val firstAudioAtMs = AtomicLong(-1L)
        val lastAudioActivityMs = AtomicLong(-1L)

        suspendCancellableCoroutine { cont ->
            val connectionId = uuidHex()
            val requestId = uuidHex()
            val sep = if (baseUrl.contains("?")) "&" else "?"
            val fullUrl = "$baseUrl${sep}ConnectionId=$connectionId" +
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
            var streamWatchdogJob: Job? = null

            fun cancelAllWatchdogs(firstAudioWatchdog: Job) {
                firstAudioWatchdog.cancel()
                streamWatchdogJob?.cancel()
            }

            // 首包看门狗：在收到首包音频前严格限期（区分“未连上握手”和“已连上无首包”）
            val firstAudioWatchdog = parentScope.launch(Dispatchers.IO) {
                delay(firstAudioTimeoutMs)
                if (!receivedFirstAudio.get() && finished.compareAndSet(false, true)) {
                    wsRef?.cancel()
                    val openTime = openAtMs.get()
                    val detail = if (openTime < 0L) {
                        "handshake not opened after ${firstAudioTimeoutMs}ms"
                    } else {
                        "opened in ${openTime - startMs}ms, no first audio after ${firstAudioTimeoutMs}ms"
                    }
                    if (cont.isActive) {
                        cont.resumeWithException(TimeoutException("Edge-TTS [$legName] $detail"))
                    }
                }
            }

            // 来流后活跃看门狗：只要持续有音频字节进入（间隔 < audioIdleTimeoutMs）就绝不误杀，仅限制总时长上限
            fun startPostAudioWatchdog() {
                streamWatchdogJob = parentScope.launch(Dispatchers.IO) {
                    val audioStart = firstAudioAtMs.get().takeIf { it > 0L } ?: System.currentTimeMillis()
                    val checkStepMs = (audioIdleTimeoutMs / 4L).coerceIn(50L, 400L)
                    while (!finished.get()) {
                        delay(checkStepMs)
                        if (finished.get()) return@launch
                        val now = System.currentTimeMillis()
                        val idleMs = now - lastAudioActivityMs.get()
                        val sinceFirstAudioMs = now - audioStart
                        if (idleMs >= audioIdleTimeoutMs) {
                            if (finished.compareAndSet(false, true)) {
                                wsRef?.cancel()
                                val openDur = openAtMs.get().let { if (it > 0L) it - startMs else -1L }
                                val ttfa = audioStart - startMs
                                if (cont.isActive) {
                                    cont.resumeWithException(
                                        TimeoutException(
                                            "Edge-TTS [$legName] audio stream stalled (${idleMs}ms idle, received=${audioBuffer.size()}B, open=${openDur}ms, firstAudio=${ttfa}ms)",
                                        ),
                                    )
                                }
                            }
                            return@launch
                        }
                        if (sinceFirstAudioMs >= postAudioMaxMs) {
                            if (finished.compareAndSet(false, true)) {
                                wsRef?.cancel()
                                val openDur = openAtMs.get().let { if (it > 0L) it - startMs else -1L }
                                val ttfa = audioStart - startMs
                                if (cont.isActive) {
                                    cont.resumeWithException(
                                        TimeoutException(
                                            "Edge-TTS [$legName] post-audio transfer exceeded ${postAudioMaxMs}ms (received=${audioBuffer.size()}B, open=${openDur}ms, firstAudio=${ttfa}ms)",
                                        ),
                                    )
                                }
                            }
                            return@launch
                        }
                    }
                }
            }

            val listener = object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (finished.get()) {
                        webSocket.cancel()
                        return
                    }
                    val now = System.currentTimeMillis()
                    if (openAtMs.compareAndSet(-1L, now)) {
                        onOpenRecorded?.invoke((now - startMs).coerceAtLeast(0L))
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
                        cancelAllWatchdogs(firstAudioWatchdog)
                        webSocket.close(1000, "done")
                        val bytes = audioBuffer.toByteArray()
                        val endMs = System.currentTimeMillis()
                        val openDur = openAtMs.get().let { if (it > 0L) it - startMs else -1L }
                        val ttfa = firstAudioAtMs.get().let { if (it > 0L) it - startMs else -1L }
                        val totalDur = endMs - startMs
                        if (cont.isActive) {
                            if (bytes.isNotEmpty()) {
                                AppLogger.i(
                                    TAG,
                                    "Edge-TTS [$legName] ready (${bytes.size}B, open=${openDur}ms, firstAudio=${ttfa}ms, total=${totalDur}ms).",
                                )
                                cont.resume(
                                    SynthesisResult(
                                        mp3Bytes = bytes,
                                        wordBoundaries = wordBoundaries.sortedBy { it.offsetMs },
                                        sentenceBoundaries = sentenceBoundaries.sortedBy { it.offsetMs },
                                    ),
                                )
                            } else {
                                cont.resumeWithException(
                                    IllegalStateException("Edge-TTS [$legName] returned empty audio (open=${openDur}ms, total=${totalDur}ms)"),
                                )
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
                        val now = System.currentTimeMillis()
                        lastAudioActivityMs.set(now)
                        if (receivedFirstAudio.compareAndSet(false, true)) {
                            firstAudioAtMs.set(now)
                            firstAudioWatchdog.cancel()
                            if (onFirstAudioClaimed != null && !onFirstAudioClaimed.invoke()) {
                                if (finished.compareAndSet(false, true)) {
                                    webSocket.cancel()
                                    if (cont.isActive) {
                                        cont.resumeWithException(LostRaceCancellationException())
                                    }
                                }
                                return
                            }
                            startPostAudioWatchdog()
                        }
                        audioBuffer.write(raw, audioOffset, raw.size - audioOffset)
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (!finished.compareAndSet(false, true)) return
                    cancelAllWatchdogs(firstAudioWatchdog)
                    if (!cont.isActive) return
                    val openDur = openAtMs.get().let { if (it > 0L) it - startMs else -1L }
                    if (response != null) {
                        val serverDate = response.header("Date")
                        cont.resumeWithException(
                            EdgeHttpStatusException(
                                code = response.code,
                                serverDate = serverDate,
                                message = "Edge-TTS [$legName] WebSocket HTTP ${response.code} (open=${openDur}ms): ${t.message}",
                            ),
                        )
                    } else {
                        val stage = if (openDur < 0L) "during handshake" else "after open=${openDur}ms"
                        cont.resumeWithException(
                            IllegalStateException("Edge-TTS [$legName] failed $stage: ${t.message}", t),
                        )
                    }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (!finished.compareAndSet(false, true)) return
                    cancelAllWatchdogs(firstAudioWatchdog)
                    if (!cont.isActive) return
                    val bytes = audioBuffer.toByteArray()
                    val endMs = System.currentTimeMillis()
                    val openDur = openAtMs.get().let { if (it > 0L) it - startMs else -1L }
                    val ttfa = firstAudioAtMs.get().let { if (it > 0L) it - startMs else -1L }
                    if (bytes.isNotEmpty()) {
                        AppLogger.i(
                            TAG,
                            "Edge-TTS [$legName] ready on close (${bytes.size}B, open=${openDur}ms, firstAudio=${ttfa}ms, total=${endMs - startMs}ms).",
                        )
                        cont.resume(
                            SynthesisResult(
                                mp3Bytes = bytes,
                                wordBoundaries = wordBoundaries.sortedBy { it.offsetMs },
                                sentenceBoundaries = sentenceBoundaries.sortedBy { it.offsetMs },
                            ),
                        )
                    } else {
                        cont.resumeWithException(
                            IllegalStateException("Edge-TTS [$legName] closed early ($code: $reason, open=${openDur}ms)"),
                        )
                    }
                }
            }

            val ws = activeClient().newWebSocket(request, listener)
            wsRef = ws
            cont.invokeOnCancellation {
                finished.set(true)
                cancelAllWatchdogs(firstAudioWatchdog)
                ws.cancel()
            }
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
