package com.liweimin.ttsreader.core

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.FloatBuffer
import kotlin.coroutines.coroutineContext
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Bundled PP-OCRv5 mobile detection and recognition, run locally with ONNX Runtime.
 * - 采用 2 线程大核友好配置（避免 8 核大小核架构下 4 线程被低频小核拖慢的木桶效应）并关闭自旋；
 * - 检测阶段采用 960 最大边长（截屏清晰无畸变，计算量比 1536 减少约 60%，识字仍裁原高清图）；
 * - 识别阶段取消短行 320px 强行补白浪费，并支持全屏两段式流水线抢跑（前 3~6 行先出声，剩余行后台并行补全）。
 */
object ImageOcrHelper {
    private const val TAG = "ImageOCR"
    private const val DET_MAX_SIDE = 736f
    private const val STAGED_LINE_THRESHOLD = 6
    private const val STAGE1_MIN_LINES = 3
    private const val STAGE1_MAX_LINES_CJK = 6
    private const val STAGE1_HARD_CAP_CJK = 8
    private const val STAGE1_MAX_LINES_EN = 8
    private const val STAGE1_HARD_CAP_EN = 10
    private const val STAGE1_TARGET_UNITS = 42f

    private val lock = Mutex()
    private var models: Models? = null

    /** 后台静默预热 ONNX 模型（开启耳片后调用），让首次截屏即享 0ms 模型加载热启动。 */
    suspend fun prewarm(context: Context) = withContext(Dispatchers.Default) {
        if (models != null) return@withContext
        lock.withLock {
            if (models != null) return@withLock
            val start = SystemClock.elapsedRealtime()
            try {
                models = Models(context.applicationContext)
                AppLogger.i(TAG, "PaddleOCR models prewarmed in ${SystemClock.elapsedRealtime() - start} ms.")
            } catch (e: Exception) {
                AppLogger.w(TAG, "PaddleOCR prewarm skipped: ${e.message}")
            }
        }
    }

    suspend fun recognizeText(context: Context, imageUri: Uri): String = withContext(Dispatchers.IO) {
        val bitmap = loadBitmap(context, imageUri)
        try {
            recognize(context, bitmap, joinWrappedLines = false)
        } finally {
            bitmap.recycle()
        }
    }

    suspend fun recognizeBitmap(context: Context, bitmap: Bitmap): String =
        recognizeWithLayout(context, bitmap, joinWrappedLines = true, offsetX = 0, offsetY = 0).text

    suspend fun recognizeBitmapWithLayout(
        context: Context,
        bitmap: Bitmap,
        offsetX: Int = 0,
        offsetY: Int = 0,
    ): OcrDocument = recognizeWithLayout(context, bitmap, joinWrappedLines = true, offsetX = offsetX, offsetY = offsetY)

    /**
     * 两段式全屏流水线识别：
     * 1. 整屏做 1 次极速 det（960px），拿到所有行框；
     * 2. 若总行数 <= 6，一次认完直接回调 onStage1Ready(fullDoc, hasMore = false)；
     * 3. 若总行数 > 6，先认前 3~6 行（优先在句末或标题/段距处落刀）立刻回调 onStage1Ready(stage1Doc, hasMore = true)
     *    让 Edge-TTS 抢跑合成开播，同时本协程无缝继续识别剩余行，最后返回剩余行构成的 stage2Doc 供追加。
     */
    suspend fun recognizeBitmapStaged(
        context: Context,
        bitmap: Bitmap,
        offsetX: Int = 0,
        offsetY: Int = 0,
        onStage1Ready: suspend (stage1Doc: OcrDocument, hasMore: Boolean) -> Unit,
    ): OcrDocument? = withContext(Dispatchers.Default) {
        lock.withLock {
            val start = SystemClock.elapsedRealtime()
            val engine = models ?: Models(context.applicationContext).also { models = it }
            val modelsReady = SystemClock.elapsedRealtime()
            val regions = engine.detect(bitmap)
            val detectionDone = SystemClock.elapsedRealtime()

            if (regions.isEmpty()) {
                AppLogger.i(
                    TAG,
                    "PaddleOCR detected 0 text regions. Models ${modelsReady - start} ms, detection ${detectionDone - modelsReady} ms.",
                )
                onStage1Ready(OcrDocument("", emptyList(), emptyList()), false)
                return@withLock null
            }

            // 预构造全屏行几何参考（使用真实墨水水平边界 inkHorizontalBounds，避免 unclip 边距拉偏列对齐）
            val allRegionGeomLines = regions.map { reg ->
                OcrTextFormatter.Line(
                    text = "placeholder",
                    verticalBounds = reg.lineBounds,
                    horizontalBounds = reg.inkHorizontalBounds,
                )
            }

            if (regions.size <= STAGED_LINE_THRESHOLD) {
                val lines = recognizeRegionSlice(engine, bitmap, regions, 0, regions.size, offsetX, offsetY)
                val fullDoc = OcrTextFormatter.formatLinesWithReference(lines, lines, startLineIdx = 0)
                val done = SystemClock.elapsedRealtime()
                AppLogger.i(
                    TAG,
                    "PaddleOCR single-stage recognized ${fullDoc.text.length} chars in ${lines.size} lines. " +
                        "Models ${modelsReady - start} ms, detection ${detectionDone - modelsReady} ms, " +
                        "rec+format ${done - detectionDone} ms (total ${done - start} ms).",
                )
                onStage1Ready(fullDoc, false)
                return@withLock null
            }

            // 大屏 / 全屏（>6 行）：两段式流水线抢跑（按阅读当量计：汉字 1.0，英文字母 0.35，英文自动攒够 1~2 整句避免截断半句）
            val stage1Lines = mutableListOf<OcrTextFormatter.Line>()
            var stage1Units = 0f
            var stage1AsciiLetters = 0
            var stage1CjkChars = 0
            var splitIndex = regions.size

            for (i in regions.indices) {
                coroutineContext.ensureActive()
                val recognized = recognizeSingleRegion(engine, bitmap, regions[i], offsetX, offsetY)
                if (recognized != null) {
                    stage1Lines.add(recognized)
                    for (ch in recognized.text) {
                        when {
                            ch in '\u4e00'..'\u9fff' -> {
                                stage1Units += 1.0f
                                stage1CjkChars++
                            }
                            ch in 'a'..'z' || ch in 'A'..'Z' -> {
                                stage1Units += 0.35f
                                stage1AsciiLetters++
                            }
                            ch.isWhitespace() -> stage1Units += 0.12f
                            else -> stage1Units += 0.45f
                        }
                    }
                }
                val consumedCount = i + 1
                val remainingCount = regions.size - consumedCount
                val isEnglishHeavy = stage1AsciiLetters > stage1CjkChars * 3
                val softMaxLines = if (isEnglishHeavy) STAGE1_MAX_LINES_EN else STAGE1_MAX_LINES_CJK
                val hardCapLines = if (isEnglishHeavy) STAGE1_HARD_CAP_EN else STAGE1_HARD_CAP_CJK
                if (remainingCount > 0 && consumedCount >= STAGE1_MIN_LINES && stage1Lines.isNotEmpty()) {
                    val hasEnoughUnits = stage1Units >= STAGE1_TARGET_UNITS
                    val safeBoundary = OcrTextFormatter.isSafeStageBreak(
                        currentLine = stage1Lines.last(),
                        nextGeomLine = allRegionGeomLines[consumedCount],
                        referenceLines = allRegionGeomLines,
                    )
                    // 优先在句末或版面段落边界落刀；到达软上限时若正处于跨行句中间，
                    // 允许顺延多认 1~2 行收尾直到碰见句末/段末（硬上限兜底），绝不劈断一句正在读的话。
                    val shouldCut = (hasEnoughUnits && safeBoundary) ||
                        (consumedCount >= softMaxLines && safeBoundary) ||
                        consumedCount >= hardCapLines
                    if (shouldCut) {
                        splitIndex = consumedCount
                        break
                    }
                }
            }

            if (splitIndex >= regions.size) {
                val fullDoc = OcrTextFormatter.formatLinesWithReference(stage1Lines, stage1Lines, startLineIdx = 0)
                val done = SystemClock.elapsedRealtime()
                AppLogger.i(
                    TAG,
                    "PaddleOCR recognized ${fullDoc.text.length} chars in ${stage1Lines.size} lines (all in stage1). " +
                        "Models ${modelsReady - start} ms, detection ${detectionDone - modelsReady} ms, " +
                        "rec+format ${done - detectionDone} ms.",
                )
                onStage1Ready(fullDoc, false)
                return@withLock null
            }

            val stage1Doc = OcrTextFormatter.formatLinesWithReference(
                lines = stage1Lines,
                referenceLines = allRegionGeomLines,
                startLineIdx = 0,
            )
            val stage1Done = SystemClock.elapsedRealtime()
            AppLogger.i(
                TAG,
                "PaddleOCR stage1 ready: ${stage1Doc.text.length} chars in ${stage1Lines.size}/${regions.size} lines. " +
                    "Models ${modelsReady - start} ms, det ${detectionDone - modelsReady} ms, " +
                    "stage1 rec ${stage1Done - detectionDone} ms (first-stage total ${stage1Done - start} ms).",
            )

            // 立刻把第 1 段交给 TTS 抢跑合成，同时下面紧接着识别剩余行
            onStage1Ready(stage1Doc, true)

            val stage2Lines = recognizeRegionSlice(engine, bitmap, regions, splitIndex, regions.size, offsetX, offsetY)
            val stage2Doc = if (stage2Lines.isNotEmpty()) {
                val allLines = stage1Lines + stage2Lines
                OcrTextFormatter.formatLinesWithReference(
                    lines = stage2Lines,
                    referenceLines = allLines,
                    startLineIdx = stage1Lines.size,
                )
            } else {
                null
            }
            val stage2Done = SystemClock.elapsedRealtime()
            AppLogger.i(
                TAG,
                "PaddleOCR stage2 done: ${stage2Doc?.text?.length ?: 0} chars in ${stage2Lines.size} lines, " +
                    "stage2 rec ${stage2Done - stage1Done} ms (full screen total ${stage2Done - start} ms).",
            )
            stage2Doc
        }
    }

    private suspend fun recognizeRegionSlice(
        engine: Models,
        bitmap: Bitmap,
        regions: List<PaddleOcrPostProcessor.Region>,
        fromIndex: Int,
        toIndex: Int,
        offsetX: Int,
        offsetY: Int,
    ): List<OcrTextFormatter.Line> {
        val lines = ArrayList<OcrTextFormatter.Line>((toIndex - fromIndex).coerceAtLeast(0))
        for (i in fromIndex until toIndex) {
            coroutineContext.ensureActive()
            recognizeSingleRegion(engine, bitmap, regions[i], offsetX, offsetY)?.let { lines.add(it) }
        }
        return lines
    }

    private fun recognizeSingleRegion(
        engine: Models,
        bitmap: Bitmap,
        region: PaddleOcrPostProcessor.Region,
        offsetX: Int,
        offsetY: Int,
    ): OcrTextFormatter.Line? {
        val box = region.crop
        val crop = Bitmap.createBitmap(bitmap, box.left, box.top, box.width, box.height)
        return try {
            val lineRec = engine.readLineWithSteps(crop)
            if (lineRec.decoded.text.isNotBlank()) {
                val charBoxes = PaddleOcrPostProcessor.mapCharBoxes(
                    decoded = lineRec.decoded,
                    region = region,
                    resizedWidth = lineRec.resizedWidth,
                    paddedWidth = lineRec.paddedWidth,
                    offsetX = offsetX,
                    offsetY = offsetY,
                )
                val inkDensity = computeLineInkDensity(crop)
                OcrTextFormatter.Line(
                    text = lineRec.decoded.text,
                    verticalBounds = region.lineBounds,
                    horizontalBounds = region.inkHorizontalBounds,
                    charBoxes = charBoxes,
                    inkDensity = inkDensity,
                )
            } else {
                null
            }
        } finally {
            if (crop !== bitmap) crop.recycle()
        }
    }

    /**
     * 轻量计算单行裁剪图的文字墨水密度（< 0.3ms，自动兼容浅色与深色模式）：
     * 对比边框背景亮度与字符墨水区域的前景像素占比，用于识别同字号加粗小标题。
     */
    private fun computeLineInkDensity(crop: Bitmap): Float? {
        val w = crop.width
        val h = crop.height
        if (w < 8 || h < 6) return null
        val stepX = (w / 180).coerceAtLeast(1)
        val stepY = (h / 24).coerceAtLeast(1)
        val pixels = IntArray(w * h)
        crop.getPixels(pixels, 0, w, 0, 0, w, h)

        // 采样上下边缘估计背景亮度（同时兼容白底黑字与暗黑模式黑底白字）
        var bgSum = 0L
        var bgCount = 0
        val topRow = 0
        val bottomRow = h - 1
        var x = 0
        while (x < w) {
            bgSum += pixelLuma(pixels[topRow * w + x])
            bgSum += pixelLuma(pixels[bottomRow * w + x])
            bgCount += 2
            x += stepX
        }
        if (bgCount == 0) return null
        val bgLuma = (bgSum / bgCount).toInt()

        var activeCols = 0
        var inkSamples = 0
        var rowSamplesPerCol = 0
        var yCheck = 0
        while (yCheck < h) {
            rowSamplesPerCol++
            yCheck += stepY
        }
        if (rowSamplesPerCol == 0) return null

        x = 0
        while (x < w) {
            var colHasInk = false
            var colInkCount = 0
            var y = 0
            while (y < h) {
                val luma = pixelLuma(pixels[y * w + x])
                val diff = kotlin.math.abs(luma - bgLuma)
                if (diff >= 42) {
                    colHasInk = true
                    colInkCount++
                }
                y += stepY
            }
            if (colHasInk) {
                activeCols++
                inkSamples += colInkCount
            }
            x += stepX
        }
        if (activeCols < 4) return null
        return inkSamples.toFloat() / (activeCols * rowSamplesPerCol).toFloat()
    }

    private fun pixelLuma(argb: Int): Int {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return (r * 77 + g * 150 + b * 29) ushr 8
    }

    private suspend fun recognize(context: Context, bitmap: Bitmap, joinWrappedLines: Boolean): String =
        recognizeWithLayout(context, bitmap, joinWrappedLines = joinWrappedLines, offsetX = 0, offsetY = 0).text

    private suspend fun recognizeWithLayout(
        context: Context,
        bitmap: Bitmap,
        joinWrappedLines: Boolean,
        offsetX: Int,
        offsetY: Int,
    ): OcrDocument =
        withContext(Dispatchers.Default) {
            lock.withLock {
                val start = SystemClock.elapsedRealtime()
                val engine = models ?: Models(context.applicationContext).also { models = it }
                val modelsReady = SystemClock.elapsedRealtime()
                val regions = engine.detect(bitmap)
                val detectionDone = SystemClock.elapsedRealtime()
                val lines = recognizeRegionSlice(engine, bitmap, regions, 0, regions.size, offsetX, offsetY)
                val doc = if (joinWrappedLines) {
                    OcrTextFormatter.joinScreenLinesWithBoxes(listOf(lines))
                } else {
                    val cleaned = OcrTextFormatter.cleanLines(lines.joinToString("\n") { it.text })
                    OcrDocument(cleaned, List(cleaned.length) { null }, List(cleaned.length) { -1 })
                }
                val done = SystemClock.elapsedRealtime()
                AppLogger.i(
                    TAG,
                    "PaddleOCR recognized ${doc.text.length} chars in ${lines.size} lines. " +
                        "Models ${modelsReady - start} ms, detection ${detectionDone - modelsReady} ms, " +
                        "recognition and formatting ${done - detectionDone} ms.",
                )
                doc
            }
        }

    private class Models(context: Context) {
        private val env = OrtEnvironment.getEnvironment()
        private val alphabet = context.assets.open("paddleocr/dict.txt")
            .bufferedReader(Charsets.UTF_8).use { it.readLines() } + " "

        private val detector = createSession(context, "det.onnx")
        private val recognizer = try {
            createSession(context, "rec.onnx")
        } catch (e: Exception) {
            detector.close()
            throw e
        }

        fun detect(bitmap: Bitmap): List<PaddleOcrPostProcessor.Region> {
            val scale = minOf(1f, DET_MAX_SIDE / maxOf(bitmap.width, bitmap.height))
            val width = alignDimension(bitmap.width * scale)
            val height = alignDimension(bitmap.height * scale)
            val input = encodeBitmap(bitmap, width, height, width, DET_MEAN, DET_STD)
            return runModel(detector, input, width, height) { output ->
                val shape = output.info.shape
                require(shape.size == 4 && shape[0] == 1L && shape[1] == 1L)
                PaddleOcrPostProcessor.textRegions(
                    checkNotNull(output.floatBuffer), shape[3].toInt(), shape[2].toInt(), bitmap.width, bitmap.height,
                )
            }
        }

        data class LineRecognition(
            val decoded: PaddleOcrPostProcessor.CtcDecodeResult,
            val resizedWidth: Int,
            val paddedWidth: Int,
        )

        fun readLineWithSteps(bitmap: Bitmap): LineRecognition {
            val height = 48
            val width = ceil(bitmap.width.toDouble() * height / bitmap.height).toInt().coerceIn(1, 1536)
            // 取消原本对短行强行补白到 320px 的算力浪费，按 32px 紧贴对齐即可大幅提速短标题与短句识别
            val paddedWidth = maxOf(64, (width + 31) / 32 * 32)
            val input = encodeBitmap(bitmap, width, height, paddedWidth, REC_MEAN, REC_STD)
            val decoded = runModel(recognizer, input, paddedWidth, height) { output ->
                val tokens = checkNotNull(output.longBuffer)
                val shape = output.info.shape
                require(shape.size == 2 && shape[0] == 1L && shape[1] == tokens.remaining().toLong())
                PaddleOcrPostProcessor.decodeCtcWithSteps(tokens, alphabet)
            }
            return LineRecognition(decoded, resizedWidth = width, paddedWidth = paddedWidth)
        }

        private fun createSession(context: Context, name: String): OrtSession =
            OrtSession.SessionOptions().use { options ->
                // 固定 2 线程大核友好配置（保持默认高性能线程池同步，不禁用 spinning，避免小算子频繁 futex 休眠拖慢 3 倍）
                options.setIntraOpNumThreads(2)
                options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                val bytes = context.assets.open("paddleocr/$name").use { it.readBytes() }
                env.createSession(bytes, options)
            }

        private fun <T> runModel(
            session: OrtSession,
            input: FloatArray,
            width: Int,
            height: Int,
            decode: (OnnxTensor) -> T,
        ): T {
            val shape = longArrayOf(1, 3, height.toLong(), width.toLong())
            return OnnxTensor.createTensor(env, FloatBuffer.wrap(input), shape).use { tensor ->
                session.run(mapOf(session.inputNames.single() to tensor)).use { result ->
                    decode(result[0] as OnnxTensor)
                }
            }
        }
    }

    private fun alignDimension(value: Float): Int = (value / 32).roundToInt().coerceAtLeast(1) * 32

    private fun encodeBitmap(
        bitmap: Bitmap,
        width: Int,
        height: Int,
        paddedWidth: Int,
        mean: FloatArray,
        deviation: FloatArray,
    ): FloatArray {
        val scaled = Bitmap.createScaledBitmap(bitmap, width, height, true)
        val pixels = IntArray(width * height)
        try {
            scaled.getPixels(pixels, 0, width, 0, 0, width, height)
        } finally {
            if (scaled !== bitmap) scaled.recycle()
        }

        val plane = paddedWidth * height
        val tensor = FloatArray(plane * 3)
        for (row in 0 until height) {
            for (column in 0 until width) {
                val pixel = pixels[row * width + column]
                val offset = row * paddedWidth + column
                val alpha = pixel ushr 24
                tensor[offset] = normalize(pixel and 255, alpha, mean[0], deviation[0])
                tensor[plane + offset] = normalize(pixel ushr 8 and 255, alpha, mean[1], deviation[1])
                tensor[2 * plane + offset] = normalize(pixel ushr 16 and 255, alpha, mean[2], deviation[2])
            }
        }
        return tensor
    }

    private fun normalize(value: Int, alpha: Int, mean: Float, deviation: Float): Float {
        val onWhite = (255 - (255 - value) * alpha / 255) / 255f
        return (onWhite - mean) / deviation
    }

    private fun loadBitmap(context: Context, uri: Uri): Bitmap {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, _, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        }

        val bitmap = context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
            ?: throw IOException("Could not decode the OCR image")
        val orientation = try {
            context.contentResolver.openInputStream(uri)?.use {
                ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            }
        } catch (_: IOException) {
            null
        }
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.setScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { matrix.setRotate(90f); matrix.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> { matrix.setRotate(-90f); matrix.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(-90f)
        }
        if (matrix.isIdentity) return bitmap
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, false).also {
            if (it !== bitmap) bitmap.recycle()
        }
    }

    private val DET_MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
    private val DET_STD = floatArrayOf(0.229f, 0.224f, 0.225f)
    private val REC_MEAN = floatArrayOf(0.5f, 0.5f, 0.5f)
    private val REC_STD = floatArrayOf(0.5f, 0.5f, 0.5f)
}
