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

/** Bundled PP-OCRv5 mobile detection and recognition, run locally with ONNX Runtime. */
object ImageOcrHelper {
    private const val TAG = "ImageOCR"
    private val lock = Mutex()
    private var models: Models? = null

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
                val lines = mutableListOf<OcrTextFormatter.Line>()
                for (region in regions) {
                    coroutineContext.ensureActive()
                    val box = region.crop
                    val crop = Bitmap.createBitmap(bitmap, box.left, box.top, box.width, box.height)
                    try {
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
                            lines.add(
                                OcrTextFormatter.Line(
                                    text = lineRec.decoded.text,
                                    verticalBounds = region.lineBounds,
                                    horizontalBounds = box.left until box.right,
                                    charBoxes = charBoxes,
                                )
                            )
                        }
                    } finally {
                        if (crop !== bitmap) crop.recycle()
                    }
                }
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
            val scale = minOf(1f, 1536f / maxOf(bitmap.width, bitmap.height))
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
            val paddedWidth = maxOf(320, (width + 31) / 32 * 32)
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
