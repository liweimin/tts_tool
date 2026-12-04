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
 * 智能中英判断与双通道免 Key 翻译：
 * - 通道 1：Google Translate (sl=auto，2.5s 快速连接超时，不开代理时迅速切换)
 * - 通道 2：MyMemory 国内直连分段翻译（严格控制在 <= 420 字/段以避开 500 字符上限，单段失败保留原文绝不丢字）
 */
object TextTranslator {

    private const val TAG = "Translator"

    private val englishCharRegex = Regex("[a-zA-Z]")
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

    fun isMostlyEnglish(text: String): Boolean {
        if (text.isBlank()) return false
        val stripped = text.filterNot { it.isWhitespace() }
        if (stripped.isEmpty()) return false

        val englishChars = englishCharRegex.findAll(text).count()
        val chineseChars = chineseCharRegex.findAll(text).count()

        if (englishChars < 3) return false
        if (chineseChars == 0) return true
        if (chineseChars <= 4 && englishChars >= 10) return true

        if (chineseChars <= 15 && englishChars >= 40) {
            val ratio = englishChars.toDouble() / (chineseChars + englishChars).toDouble()
            if (englishPhraseRegex.containsMatchIn(text) && ratio >= 0.75) {
                return true
            }
        }

        return false
    }

    data class AlignedTranslation(
        val translatedText: String,
        val pairs: List<Pair<String, String>>,
    )

    suspend fun translateToChinese(text: String): String? =
        translateToChineseAligned(text)?.translatedText

    suspend fun translateToChineseAligned(text: String): AlignedTranslation? = withContext(Dispatchers.IO) {
        if (text.isBlank()) return@withContext null

        // 通道 1：Google Translate (2.5s 快速连接超时)
        translateGoogleAligned(text)?.let { return@withContext it }

        // 通道 2：MyMemory 国内直连分段翻译（避开 500 字符上限）
        translateMyMemoryAligned(text)?.let { return@withContext it }

        null
    }

    private fun translateGoogleAligned(text: String): AlignedTranslation? {
        return try {
            val formBody = FormBody.Builder()
                .add("client", "gtx")
                .add("sl", "auto")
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
                    AppLogger.i(TAG, "Google Translate success (${text.length} -> ${translated.length} chars)")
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
        // MyMemory 免费接口严格限制单次 <= 500 字符，切到 <= 380 字符确保 100% 不超限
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
