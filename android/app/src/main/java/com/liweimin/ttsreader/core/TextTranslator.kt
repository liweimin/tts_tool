package com.liweimin.ttsreader.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * 智能中英判断与按段精准英译中（双通道免 Key）：
 * - 按段落（\n）独立判断：中文主干段（含英文专有名词）0 延迟原样直读不进翻译，英文主干段显式走 sl=en 翻成中文；
 * - 通道 1：Google Translate（2.5s 快速连接超时，返回逐句对照坐标）；
 * - 通道 2：MyMemory 国内直连分段翻译（严格控制 <= 340 字/段避开 500 字符上限，单段失败保留原文不丢字）。
 */
object TextTranslator {

    private const val TAG = "Translator"

    private val englishCharRegex = Regex("[a-zA-Z]")
    private val englishWordRegex = Regex("\\b[a-zA-Z]{2,}\\b")
    private val chineseCharRegex = Regex("[\\u4e00-\\u9fff]")
    private val englishPhraseRegex = Regex("\\b[a-zA-Z]{2,}(?:\\s+[a-zA-Z]+)+\\b")

    private val googleClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(2500, TimeUnit.MILLISECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .writeTimeout(3, TimeUnit.SECONDS)
            .build()
    }

    private val myMemoryClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .writeTimeout(4, TimeUnit.SECONDS)
            .build()
    }

    /**
     * 判断单个段落是否属于需要自动翻译的「英文主干段」：
     * - 纯英文段（0 汉字）：含 >= 2 个英文单词或 >= 5 个英文字母即翻译（覆盖短英文标题如 "Quick Start"、"Summary"，跳过孤立缩写如 "PDF"）；
     * - 混排段（含汉字）：按 1 汉字 ≈ 3 英文字母语义当量加权，仅当英文单词 >= 4、英文字母 >= 24 且语义占比 >= 70% 时判定为英文段，
     *   彻底保护“中文技术文章夹杂 ChatGPT / Visual Studio / General Agent System 等专有名词”不被误翻。
     */
    fun isEnglishParagraph(paragraph: String): Boolean {
        if (paragraph.isBlank()) return false
        val englishChars = englishCharRegex.findAll(paragraph).count()
        if (englishChars < 3) return false
        val chineseChars = chineseCharRegex.findAll(paragraph).count()
        val englishWords = englishWordRegex.findAll(paragraph).count()

        if (chineseChars == 0) {
            return englishWords >= 2 || englishChars >= 5
        }

        if (englishWords >= 4 && englishChars >= 24 && englishPhraseRegex.containsMatchIn(paragraph)) {
            val weightedEnglishRatio = englishChars.toDouble() / (englishChars + chineseChars * 3).toDouble()
            if (weightedEnglishRatio >= 0.70) {
                return true
            }
        }
        return false
    }

    /** 判断整段文本是否包含需要自动英译中的英文内容（兼容旧调用与单测）。 */
    fun isMostlyEnglish(text: String): Boolean {
        if (text.isBlank()) return false
        val paragraphs = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (paragraphs.isEmpty()) return false
        return paragraphs.any { isEnglishParagraph(it) }
    }

    data class AlignedTranslation(
        val translatedText: String,
        val pairs: List<Pair<String, String>>,
    )

    data class DocumentTranslationResult(
        val document: OcrDocument,
        val translatedAny: Boolean,
    )

    suspend fun translateToChinese(text: String, sourceLang: String = "en"): String? =
        translateToChineseAligned(text, sourceLang)?.translatedText

    suspend fun translateToChineseAligned(
        text: String,
        sourceLang: String = "en",
    ): AlignedTranslation? = withContext(Dispatchers.IO) {
        if (text.isBlank()) return@withContext null

        // 通道 1：Google Translate（对已判定的英文段显式传 sl=en，防止混排汉字带偏 sl=auto）
        translateGoogleAligned(text, sourceLang)?.let { return@withContext it }

        // 通道 2：MyMemory 国内直连分段翻译（避开 500 字符上限）
        translateMyMemoryAligned(text)?.let { return@withContext it }

        null
    }

    /**
     * 按段落粒度翻译混合文档（核心方法）：
     * - 中文段原样保留文本与 1:1 原始屏幕坐标（0 延迟、0 误翻）；
     * - 连续的英文段合并发一次显式 sl=en 翻译请求，译文精确映射回各自英文原段的屏幕坐标；
     * - 若整屏无英文段，直接返回 null（0 网络开销）。
     */
    suspend fun translateMixedDocument(originalDoc: OcrDocument): DocumentTranslationResult? =
        withContext(Dispatchers.IO) {
            val fullText = originalDoc.text
            if (fullText.isBlank()) return@withContext null

            val paraRanges = splitParagraphRanges(fullText)
            if (paraRanges.isEmpty()) return@withContext null

            val isEnglishFlags = paraRanges.map { r ->
                isEnglishParagraph(fullText.substring(r.first, r.last + 1))
            }
            if (isEnglishFlags.none { it }) return@withContext null

            // 如果整份文档所有非空段都是英文，直接整份一次翻译（减少请求次数且保留跨段上下文）
            if (isEnglishFlags.all { it }) {
                val aligned = translateToChineseAligned(fullText, sourceLang = "en") ?: return@withContext null
                if (aligned.translatedText.isBlank()) return@withContext null
                val mapped = ReadHighlightAligner.mapTranslatedDocument(
                    originalDoc = originalDoc,
                    translatedText = aligned.translatedText,
                    alignedPairs = aligned.pairs,
                )
                return@withContext DocumentTranslationResult(mapped, translatedAny = true)
            }

            // 混合文档：中文段原样保留，相邻的英文段合组一次翻译并精确映射坐标
            val outText = StringBuilder(fullText.length)
            val outBoxes = ArrayList<TextBox?>(fullText.length)
            val outLines = ArrayList<Int>(fullText.length)
            var translatedAny = false

            var i = 0
            while (i < paraRanges.size) {
                if (outText.isNotEmpty()) {
                    outText.append('\n')
                    outBoxes.add(null)
                    outLines.add(-1)
                }

                if (!isEnglishFlags[i]) {
                    val r = paraRanges[i]
                    appendSlice(originalDoc, r.first, r.last + 1, outText, outBoxes, outLines)
                    i++
                    continue
                }

                // 合并连续的英文段落一起翻译
                val groupStart = paraRanges[i].first
                var groupEndIdx = i
                while (groupEndIdx + 1 < paraRanges.size && isEnglishFlags[groupEndIdx + 1]) {
                    groupEndIdx++
                }
                val groupEnd = paraRanges[groupEndIdx].last + 1
                val subDoc = sliceDocument(originalDoc, groupStart, groupEnd)
                val aligned = translateToChineseAligned(subDoc.text, sourceLang = "en")
                if (aligned != null && aligned.translatedText.isNotBlank()) {
                    val mappedSub = ReadHighlightAligner.mapTranslatedDocument(
                        originalDoc = subDoc,
                        translatedText = aligned.translatedText,
                        alignedPairs = aligned.pairs,
                    )
                    outText.append(mappedSub.text)
                    outBoxes.addAll(mappedSub.charBoxes)
                    outLines.addAll(mappedSub.lineIndices)
                    translatedAny = true
                } else {
                    appendSlice(originalDoc, groupStart, groupEnd, outText, outBoxes, outLines)
                }
                i = groupEndIdx + 1
            }

            if (!translatedAny) return@withContext null
            DocumentTranslationResult(
                document = OcrDocument(outText.toString(), outBoxes, outLines),
                translatedAny = true,
            )
        }

    /** 对纯文本（非 OCR 试听/文本朗读）执行按段智能翻译。 */
    suspend fun translateMixedPlainText(text: String): Pair<String, Boolean> = withContext(Dispatchers.IO) {
        if (text.isBlank()) return@withContext text to false
        val dummyDoc = OcrDocument(text, List(text.length) { null }, List(text.length) { -1 })
        val res = translateMixedDocument(dummyDoc)
        if (res != null && res.translatedAny) {
            res.document.text to true
        } else {
            text to false
        }
    }

    internal fun splitParagraphRanges(text: String): List<IntRange> {
        val result = mutableListOf<IntRange>()
        var lineStart = 0
        while (lineStart < text.length) {
            val nl = text.indexOf('\n', lineStart)
            val lineEnd = if (nl >= 0) nl else text.length
            var s = lineStart
            var e = lineEnd
            while (s < e && text[s].isWhitespace()) s++
            while (e > s && text[e - 1].isWhitespace()) e--
            if (e > s) {
                result.add(s until e)
            }
            lineStart = if (nl >= 0) nl + 1 else text.length
        }
        return result
    }

    private fun sliceDocument(doc: OcrDocument, start: Int, endExclusive: Int): OcrDocument = OcrDocument(
        text = doc.text.substring(start, endExclusive),
        charBoxes = doc.charBoxes.subList(start, endExclusive),
        lineIndices = doc.lineIndices.subList(start, endExclusive),
    )

    private fun appendSlice(
        doc: OcrDocument,
        start: Int,
        endExclusive: Int,
        outText: StringBuilder,
        outBoxes: MutableList<TextBox?>,
        outLines: MutableList<Int>,
    ) {
        outText.append(doc.text, start, endExclusive)
        for (idx in start until endExclusive) {
            outBoxes.add(doc.charBoxes.getOrNull(idx))
            outLines.add(doc.lineIndices.getOrElse(idx) { -1 })
        }
    }

    private fun translateGoogleAligned(text: String, sourceLang: String): AlignedTranslation? {
        return try {
            val formBody = FormBody.Builder()
                .add("client", "gtx")
                .add("sl", sourceLang)
                .add("tl", "zh-CN")
                .add("dt", "t")
                .add("q", text)
                .build()

            val request = Request.Builder()
                .url("https://translate.googleapis.com/translate_a/single")
                .post(formBody)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36")
                .build()

            googleClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    AppLogger.w(TAG, "Google Translate HTTP ${response.code}")
                    return null
                }
                val body = response.body?.string() ?: return null
                val root = JSONArray(body)
                if (root.length() == 0) return null
                val sentences = root.optJSONArray(0) ?: return null
                val sb = StringBuilder()
                val pairs = mutableListOf<Pair<String, String>>()
                for (i in 0 until sentences.length()) {
                    val part = sentences.optJSONArray(i)
                    val piece = part?.optString(0)
                    val orig = part?.optString(1).orEmpty()
                    if (!piece.isNullOrEmpty()) {
                        sb.append(piece)
                        pairs.add(piece to orig)
                    }
                }
                val translated = sb.toString().trim()
                if (translated.isNotEmpty()) {
                    AppLogger.i(TAG, "Google Translate($sourceLang->zh-CN) success (${text.length} -> ${translated.length} chars)")
                    AlignedTranslation(translated, pairs)
                } else {
                    null
                }
            }
        } catch (e: Exception) {
            AppLogger.w(TAG, "Google Translate failed", e)
            null
        }
    }

    private fun translateMyMemoryAligned(text: String): AlignedTranslation? {
        val segments = TextChunker.split(text, firstChunkTarget = 340, nextChunkTarget = 340)
        if (segments.isEmpty()) return null

        val resultParts = ArrayList<String>(segments.size)
        val pairs = ArrayList<Pair<String, String>>(segments.size)
        var anyTranslated = false

        for (seg in segments) {
            val piece = translateMyMemorySingle(seg)
            if (!piece.isNullOrBlank()) {
                resultParts.add(piece)
                pairs.add(piece to seg)
                anyTranslated = true
            } else {
                resultParts.add(seg)
                pairs.add(seg to seg)
            }
        }

        if (!anyTranslated) return null
        val joined = resultParts.joinToString("\n").trim()
        AppLogger.i(TAG, "MyMemory fallback success (${segments.size} segments, ${text.length} -> ${joined.length} chars)")
        return AlignedTranslation(joined, pairs)
    }

    private fun translateMyMemorySingle(segment: String): String? {
        return try {
            val safeSeg = segment.take(450)
            val encoded = URLEncoder.encode(safeSeg, "UTF-8")
            val url = "https://api.mymemory.translated.net/get?q=$encoded&langpair=en|zh-CN"
            val request = Request.Builder()
                .url(url)
                .get()
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36")
                .build()

            myMemoryClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val body = response.body?.string() ?: return null
                val json = JSONObject(body)
                if (json.optInt("responseStatus") != 200) return null
                val translated = json.optJSONObject("responseData")
                    ?.optString("translatedText")
                    ?.trim()
                    .orEmpty()
                if (translated.isNotEmpty() && !translated.startsWith("MYMEMORY WARNING")) {
                    translated
                } else {
                    null
                }
            }
        } catch (e: Exception) {
            AppLogger.w(TAG, "MyMemory segment failed", e)
            null
        }
    }
}
