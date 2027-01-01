package com.liweimin.ttsreader.core

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/**
 * 真实本地 RFC 6455 WebSocket 服务端端到端测试：
 * 直接驱动生产代码 [EdgeTtsClient.synthesizeWithTimings] 走完真实 OkHttp WebSocket 协议栈，
 * 覆盖快响、慢连接不误杀、假死双路竞速救活、来流持续保活不断流、流中断止损、双路全死快速止损与 503 秒级切换。
 */
class EdgeTtsE2ETest {

    @After
    fun tearDown() {
        EdgeTtsClient.resetTestOverrides()
    }

    @Test
    fun fastPrimaryCompletesWithSingleConnectionAndSendsValidProtocolFrames() = runBlocking {
        val audioPayload = "FAST_PRIMARY_MP3_BYTES".toByteArray()
        LocalEdgeWsServer { _, session ->
            session.sendMetadataWord("你好", offsetMs = 50L, durationMs = 300L)
            session.sendAudioFrame(audioPayload)
            session.sendTurnEnd()
        }.use { server ->
            configureFastTestClient(
                server = server,
                cfg = EdgeTtsClient.TimingConfig(
                    firstChunkHedgeDelayMs = 250L,
                    firstChunkFirstAudioCapMs = 800L,
                    firstChunkAudioIdleTimeoutMs = 400L,
                    firstChunkPostAudioMaxMs = 2_000L,
                ),
            )

            val result = EdgeTtsClient.synthesizeWithTimings(
                text = "你好，测试微软语音。",
                voiceId = "zh-TW-HsiaoChenNeural",
                speechRate = 1.05f,
                requestBoundaries = true,
                isFirstChunk = true,
            )

            assertArrayEquals(audioPayload, result.mp3Bytes)
            assertEquals(1, server.connectionCount.get())
            assertTrue(server.receivedConfigBodies.first().contains("\"wordBoundaryEnabled\":\"true\""))
            assertTrue(server.receivedSsmlBodies.first().contains("zh-TW, HsiaoChenNeural"))
            assertTrue(server.receivedSsmlBodies.first().contains("rate='+5%'"))
        }
    }

    @Test
    fun backgroundChunkSerialRetrySucceedsOnSecondAttempt() = runBlocking {
        val audioPayload = "BG_SECOND_ATTEMPT_MP3".toByteArray()
        LocalEdgeWsServer { connIdx, session ->
            if (connIdx == 1) {
                // 第 1 次后台尝试假死不吐音频
                Thread.sleep(5_000L)
            } else {
                Thread.sleep(40L)
                session.sendAudioFrame(audioPayload)
                session.sendTurnEnd()
            }
        }.use { server ->
            configureFastTestClient(
                server = server,
                cfg = EdgeTtsClient.TimingConfig(
                    backgroundFirstAudioTimeoutMs = 220L,
                    backgroundRetryDelayMs = 40L,
                    backgroundAudioIdleTimeoutMs = 350L,
                    backgroundPostAudioMaxMs = 2_000L,
                ),
            )

            val result = EdgeTtsClient.synthesizeWithTimings(
                text = "后台后半屏大片串行重试测试",
                voiceId = "zh-TW-HsiaoChenNeural",
                speechRate = 1.05f,
                requestBoundaries = true,
                isFirstChunk = false,
            )

            assertArrayEquals(audioPayload, result.mp3Bytes)
            assertEquals(2, server.connectionCount.get())
        }
    }

    @Test
    fun slowButAlivePrimarySurvivesHedgeAndWinsWithoutFalseKill() = runBlocking {
        val primaryBytes = "SLOW_PRIMARY_SURVIVED".toByteArray()
        val backupBytes = "BACKUP_SLOWER".toByteArray()
        LocalEdgeWsServer { connIdx, session ->
            if (connIdx == 1) {
                // 超过 180ms 触发竞速，但仍在 750ms 首包上限内；主路不应被误杀，最终应由主路胜出
                Thread.sleep(300L)
                session.sendAudioFrame(primaryBytes)
                session.sendTurnEnd()
            } else {
                Thread.sleep(450L)
                session.sendAudioFrame(backupBytes)
                session.sendTurnEnd()
            }
        }.use { server ->
            configureFastTestClient(
                server = server,
                cfg = EdgeTtsClient.TimingConfig(
                    firstChunkHedgeDelayMs = 180L,
                    firstChunkFirstAudioCapMs = 900L,
                    firstChunkAudioIdleTimeoutMs = 400L,
                    firstChunkPostAudioMaxMs = 2_000L,
                ),
            )

            val result = EdgeTtsClient.synthesizeWithTimings(
                text = "晚高峰慢但活着的主连接",
                voiceId = "zh-CN-XiaoxiaoNeural",
                speechRate = 1.0f,
                requestBoundaries = false,
                isFirstChunk = true,
            )

            assertArrayEquals(primaryBytes, result.mp3Bytes)
            assertEquals(2, server.connectionCount.get())
        }
    }

    @Test
    fun stalledPrimaryIsRescuedByBackupLegInHedgedRace() = runBlocking {
        val backupBytes = "BACKUP_RESCUED_MP3".toByteArray()
        LocalEdgeWsServer { connIdx, session ->
            if (connIdx == 1) {
                // 主连接握手成功但永久假死不吐音频
                Thread.sleep(5_000L)
            } else {
                Thread.sleep(50L)
                session.sendAudioFrame(backupBytes)
                session.sendTurnEnd()
            }
        }.use { server ->
            configureFastTestClient(
                server = server,
                cfg = EdgeTtsClient.TimingConfig(
                    firstChunkHedgeDelayMs = 180L,
                    firstChunkFirstAudioCapMs = 1_200L,
                    firstChunkAudioIdleTimeoutMs = 400L,
                    firstChunkPostAudioMaxMs = 2_000L,
                ),
            )

            val startMs = System.currentTimeMillis()
            val result = EdgeTtsClient.synthesizeWithTimings(
                text = "主连接假死测试",
                voiceId = "zh-CN-YunxiNeural",
                speechRate = 1.2f,
                requestBoundaries = false,
                isFirstChunk = true,
            )
            val elapsed = System.currentTimeMillis() - startMs

            assertArrayEquals(backupBytes, result.mp3Bytes)
            assertEquals(2, server.connectionCount.get())
            assertTrue("Expected backup rescue well below cap, elapsed=${elapsed}ms", elapsed < 900L)
        }
    }

    @Test
    fun activeAudioStreamExceedingOldHardCapFinishesCleanly() = runBlocking {
        val chunks = (1..6).map { "CHUNK_${it}_AUDIO_".toByteArray() }
        val expected = ByteArrayOutputStream().apply { chunks.forEach { write(it) } }.toByteArray()
        LocalEdgeWsServer { _, session ->
            // 复现真实日志 00:16:51 / 00:44:36：首包很快到达，随后持续缓慢下发音频总耗时超过首包上限（600ms）
            Thread.sleep(60L)
            for (part in chunks) {
                session.sendAudioFrame(part)
                Thread.sleep(140L)
            }
            session.sendTurnEnd()
        }.use { server ->
            configureFastTestClient(
                server = server,
                cfg = EdgeTtsClient.TimingConfig(
                    firstChunkHedgeDelayMs = 250L,
                    firstChunkFirstAudioCapMs = 550L,
                    firstChunkAudioIdleTimeoutMs = 350L,
                    firstChunkPostAudioMaxMs = 2_500L,
                ),
            )

            val result = EdgeTtsClient.synthesizeWithTimings(
                text = "持续缓慢传流绝不误杀测试",
                voiceId = "zh-TW-HsiaoChenNeural",
                speechRate = 1.0f,
                requestBoundaries = false,
                isFirstChunk = true,
            )

            assertArrayEquals(expected, result.mp3Bytes)
            assertEquals(1, server.connectionCount.get())
        }
    }

    @Test
    fun midStreamStallAfterFirstAudioTriggersIdleTimeout() = runBlocking {
        LocalEdgeWsServer { _, session ->
            Thread.sleep(40L)
            session.sendAudioFrame("FIRST_FRAME_ONLY".toByteArray())
            // 发完第 1 帧后永久断流
            Thread.sleep(5_000L)
        }.use { server ->
            configureFastTestClient(
                server = server,
                cfg = EdgeTtsClient.TimingConfig(
                    firstChunkHedgeDelayMs = 250L,
                    firstChunkFirstAudioCapMs = 800L,
                    firstChunkAudioIdleTimeoutMs = 260L,
                    firstChunkPostAudioMaxMs = 3_000L,
                ),
            )

            val startMs = System.currentTimeMillis()
            try {
                EdgeTtsClient.synthesizeWithTimings(
                    text = "中途断流止损测试",
                    voiceId = "zh-CN-XiaoxiaoNeural",
                    speechRate = 1.0f,
                    requestBoundaries = false,
                    isFirstChunk = true,
                )
                fail("Expected TimeoutException on mid-stream stall")
            } catch (e: TimeoutException) {
                val elapsed = System.currentTimeMillis() - startMs
                assertTrue("Expected idle stall message, got: ${e.message}", e.message.orEmpty().contains("audio stream stalled"))
                assertTrue("Expected prompt stall cut-off, elapsed=${elapsed}ms", elapsed < 1_000L)
            }
        }
    }

    @Test
    fun bothLegsStalledHitFirstAudioCapPromptlyWithStageDiagnostics() = runBlocking {
        LocalEdgeWsServer { _, _ ->
            // 双路均握手成功但永不发音频
            Thread.sleep(5_000L)
        }.use { server ->
            configureFastTestClient(
                server = server,
                cfg = EdgeTtsClient.TimingConfig(
                    firstChunkHedgeDelayMs = 160L,
                    firstChunkFirstAudioCapMs = 460L,
                    firstChunkAudioIdleTimeoutMs = 300L,
                    firstChunkPostAudioMaxMs = 2_000L,
                ),
            )

            val startMs = System.currentTimeMillis()
            try {
                EdgeTtsClient.synthesizeWithTimings(
                    text = "双路假死总上限止损测试",
                    voiceId = "zh-CN-XiaoxiaoNeural",
                    speechRate = 1.0f,
                    requestBoundaries = false,
                    isFirstChunk = true,
                )
                fail("Expected TimeoutException when both legs stall")
            } catch (e: TimeoutException) {
                val elapsed = System.currentTimeMillis() - startMs
                assertTrue("Expected diagnostic open state in error: ${e.message}", e.message.orEmpty().contains("opened@"))
                assertEquals(2, server.connectionCount.get())
                assertTrue("Expected prompt cut-off near 460ms, elapsed=${elapsed}ms", elapsed in 380L..1_100L)
            }
        }
    }

    @Test
    fun earlyPrimaryHttp503EscalatesBackupImmediatelyWithoutWaitingHedgeDelay() = runBlocking {
        val backupBytes = "RECOVERED_AFTER_503".toByteArray()
        LocalEdgeWsServer(
            httpRejectStatus = { connIdx -> if (connIdx == 1) 503 else null },
        ) { _, session ->
            session.sendAudioFrame(backupBytes)
            session.sendTurnEnd()
        }.use { server ->
            configureFastTestClient(
                server = server,
                cfg = EdgeTtsClient.TimingConfig(
                    firstChunkHedgeDelayMs = 1_500L,
                    firstChunkEarlyFailRetryDelayMs = 40L,
                    firstChunkFirstAudioCapMs = 2_000L,
                    firstChunkAudioIdleTimeoutMs = 400L,
                    firstChunkPostAudioMaxMs = 2_000L,
                ),
            )

            val startMs = System.currentTimeMillis()
            val result = EdgeTtsClient.synthesizeWithTimings(
                text = "503 秒切备用连接测试",
                voiceId = "zh-CN-XiaoyiNeural",
                speechRate = 1.0f,
                requestBoundaries = false,
                isFirstChunk = true,
            )
            val elapsed = System.currentTimeMillis() - startMs

            assertArrayEquals(backupBytes, result.mp3Bytes)
            assertEquals(2, server.connectionCount.get())
            assertTrue("Should escalate before 1500ms hedge delay, elapsed=${elapsed}ms", elapsed < 800L)
        }
    }

    @Test
    fun ipv4PreferredDnsAndLocalPlaybackSpeedMathAreAccurate() {
        val v6 = InetAddress.getByName("2606:2800:220:1:248:1893:25c8:1946")
        val v4 = InetAddress.getByName("93.184.216.34")
        val sorted = Ipv4PreferredDns.sortAddressesIpv4First(listOf(v6, v4))
        assertEquals(listOf(v4, v6), sorted)

        assertEquals(1.0f, AudioPlaybackManager.computeRelativePlaybackSpeed(1.2f, 1.2f), 0.001f)
        assertEquals(1.2f / 1.05f, AudioPlaybackManager.computeRelativePlaybackSpeed(1.2f, 1.05f), 0.001f)
        assertEquals(1.5f, AudioPlaybackManager.computeRelativePlaybackSpeed(1.5f, 1.0f), 0.001f)
        assertEquals(0.75f, AudioPlaybackManager.computeRelativePlaybackSpeed(0.9f, 1.2f), 0.001f)

        // 1.5x 倍速下，1500ms 音频距离只需 1000ms 真实墙钟等待；0.75x 倍速下需 2000ms
        assertEquals(1_000L, AudioPlaybackManager.computeHighlightWallDelayMs(1_500L, 1.5f))
        assertEquals(2_000L, AudioPlaybackManager.computeHighlightWallDelayMs(1_500L, 0.75f))
        assertEquals(25L, AudioPlaybackManager.computeHighlightWallDelayMs(10L, 1.5f))
    }

    private fun configureFastTestClient(
        server: LocalEdgeWsServer,
        cfg: EdgeTtsClient.TimingConfig,
    ) {
        EdgeTtsClient.primaryWssUrlOverride = server.wsUrl
        EdgeTtsClient.okHttpClientOverride = OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .writeTimeout(2, TimeUnit.SECONDS)
            .build()
        EdgeTtsClient.timingConfig = cfg
    }

    /**
     * 轻量零依赖本地 RFC 6455 WebSocket 测试服务器，完整实现 Edge-TTS 握手、帧解析与音频/元数据帧封装。
     */
    private class LocalEdgeWsServer(
        private val httpRejectStatus: (connIdx: Int) -> Int? = { null },
        private val handler: (connIdx: Int, session: WsSession) -> Unit,
    ) : AutoCloseable {
        private val serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        private val executor = Executors.newCachedThreadPool()
        private val sockets = CopyOnWriteArrayList<Socket>()
        @Volatile
        private var closed = false

        val connectionCount = AtomicInteger(0)
        val receivedConfigBodies = CopyOnWriteArrayList<String>()
        val receivedSsmlBodies = CopyOnWriteArrayList<String>()
        val wsUrl: String get() = "ws://127.0.0.1:${serverSocket.localPort}/tts/cognitiveservices/websocket/v1?Ocp-Apim-Subscription-Key=TEST"

        init {
            executor.submit {
                while (!closed) {
                    val socket = try {
                        serverSocket.accept()
                    } catch (_: Exception) {
                        break
                    }
                    sockets.add(socket)
                    val connIdx = connectionCount.incrementAndGet()
                    executor.submit { handleClient(connIdx, socket) }
                }
            }
        }

        private fun handleClient(connIdx: Int, socket: Socket) {
            try {
                socket.tcpNoDelay = true
                val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
                val output = socket.getOutputStream()

                val headers = readHttpHeaders(input)
                val rejectCode = httpRejectStatus(connIdx)
                if (rejectCode != null) {
                    val resp = "HTTP/1.1 $rejectCode Error\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    output.write(resp.toByteArray(Charsets.US_ASCII))
                    output.flush()
                    socket.close()
                    return
                }

                val wsKey = headers["sec-websocket-key"] ?: return
                val accept = computeWsAccept(wsKey)
                val upgradeResp = buildString {
                    append("HTTP/1.1 101 Switching Protocols\r\n")
                    append("Upgrade: websocket\r\n")
                    append("Connection: Upgrade\r\n")
                    append("Sec-WebSocket-Accept: ").append(accept).append("\r\n\r\n")
                }
                output.write(upgradeResp.toByteArray(Charsets.US_ASCII))
                output.flush()

                // 读取客户端发送的 speech.config 与 ssml 两帧文本消息
                val configFrame = readWsTextFrame(input)
                if (configFrame != null) {
                    receivedConfigBodies.add(configFrame)
                }
                val ssmlFrame = readWsTextFrame(input)
                if (ssmlFrame != null) {
                    receivedSsmlBodies.add(ssmlFrame)
                }

                handler(connIdx, WsSession(output))
            } catch (_: Exception) {
                // 客户端主动取消或测试结束关闭 socket，属正常现象
            } finally {
                runCatching { socket.close() }
            }
        }

        private fun readHttpHeaders(input: DataInputStream): Map<String, String> {
            val headers = LinkedHashMap<String, String>()
            val lineBuf = ByteArrayOutputStream()
            var firstLine = true
            while (true) {
                lineBuf.reset()
                var prev = -1
                while (true) {
                    val b = input.read()
                    if (b == -1) return headers
                    if (prev == '\r'.code && b == '\n'.code) break
                    if (prev != -1) lineBuf.write(prev)
                    prev = b
                }
                val line = lineBuf.toString(Charsets.UTF_8.name())
                if (line.isEmpty()) break
                if (firstLine) {
                    firstLine = false
                } else {
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                    }
                }
            }
            return headers
        }

        private fun readWsTextFrame(input: DataInputStream): String? {
            val b0 = input.read()
            if (b0 == -1) return null
            val b1 = input.read()
            if (b1 == -1) return null
            val masked = (b1 and 0x80) != 0
            var len = (b1 and 0x7F).toLong()
            if (len == 126L) {
                len = input.readUnsignedShort().toLong()
            } else if (len == 127L) {
                len = input.readLong()
            }
            val maskKey = ByteArray(4)
            if (masked) {
                input.readFully(maskKey)
            }
            val payload = ByteArray(len.toInt())
            input.readFully(payload)
            if (masked) {
                for (i in payload.indices) {
                    payload[i] = (payload[i].toInt() xor maskKey[i % 4].toInt()).toByte()
                }
            }
            return String(payload, Charsets.UTF_8)
        }

        private fun computeWsAccept(key: String): String {
            val magic = "${key.trim()}258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
            val sha1 = MessageDigest.getInstance("SHA-1").digest(magic.toByteArray(Charsets.US_ASCII))
            return Base64.getEncoder().encodeToString(sha1)
        }

        override fun close() {
            closed = true
            runCatching { serverSocket.close() }
            sockets.forEach { runCatching { it.close() } }
            executor.shutdownNow()
        }
    }

    private class WsSession(private val output: OutputStream) {
        @Synchronized
        fun sendAudioFrame(audioBytes: ByteArray) {
            val header = "X-RequestId:test\r\nContent-Type:audio/mpeg\r\nPath:audio\r\n"
            val headerBytes = header.toByteArray(Charsets.UTF_8)
            val payload = ByteArrayOutputStream(2 + headerBytes.size + audioBytes.size).apply {
                write((headerBytes.size shr 8) and 0xFF)
                write(headerBytes.size and 0xFF)
                write(headerBytes)
                write(audioBytes)
            }.toByteArray()
            writeServerFrame(opcode = 0x2, payload = payload)
        }

        @Synchronized
        fun sendMetadataWord(text: String, offsetMs: Long, durationMs: Long) {
            val body = """{"Metadata":[{"Type":"WordBoundary","Data":{"Offset":${offsetMs * 10_000L},"Duration":${durationMs * 10_000L},"text":{"Text":"$text"}}}]}"""
            val frameText = "X-RequestId:test\r\nContent-Type:application/json; charset=utf-8\r\nPath:audio.metadata\r\n\r\n$body"
            writeServerFrame(opcode = 0x1, payload = frameText.toByteArray(Charsets.UTF_8))
        }

        @Synchronized
        fun sendTurnEnd() {
            val frameText = "X-RequestId:test\r\nContent-Type:application/json; charset=utf-8\r\nPath:turn.end\r\n\r\n{}"
            writeServerFrame(opcode = 0x1, payload = frameText.toByteArray(Charsets.UTF_8))
        }

        private fun writeServerFrame(opcode: Int, payload: ByteArray) {
            val out = ByteArrayOutputStream(payload.size + 10)
            out.write(0x80 or (opcode and 0x0F))
            when {
                payload.size < 126 -> out.write(payload.size)
                payload.size <= 65_535 -> {
                    out.write(126)
                    out.write((payload.size shr 8) and 0xFF)
                    out.write(payload.size and 0xFF)
                }
                else -> {
                    out.write(127)
                    val len = payload.size.toLong()
                    for (shift in 56 downTo 0 step 8) {
                        out.write(((len ushr shift) and 0xFFL).toInt())
                    }
                }
            }
            out.write(payload)
            output.write(out.toByteArray())
            output.flush()
        }
    }
}
