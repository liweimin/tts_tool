package com.liweimin.ttsreader.core

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore(name = "tts_reader_settings")

enum class TtsEngineType(val key: String, val label: String) {
    EDGE("edge", "Edge 神经网络语音（推荐，自动离线降级）"),
    LOCAL("local", "手机本地系统语音（完全离线）");

    companion object {
        fun fromKey(key: String?): TtsEngineType =
            entries.firstOrNull { it.key.equals(key, ignoreCase = true) } ?: EDGE
    }
}

enum class AudioFocusMode(val key: String, val title: String, val description: String) {
    MIX(
        key = "mix",
        title = "与背景音乐同时播放（推荐）",
        description = "不抢占音频焦点，网易云/QQ音乐等持续播放不中断，也不会顶掉音乐卡片",
    ),
    DUCK(
        key = "duck",
        title = "朗读时轻微压低音乐",
        description = "朗读期间适当降低背景音乐音量，读完自动恢复",
    ),
    EXCLUSIVE(
        key = "exclusive",
        title = "朗读时暂停其他音频",
        description = "传统独占模式，朗读时暂停正在播放的音乐或视频",
    );

    companion object {
        fun fromKey(key: String?): AudioFocusMode =
            entries.firstOrNull { it.key.equals(key, ignoreCase = true) } ?: MIX
    }
}

data class VoiceOption(
    val id: String,
    val name: String,
    val description: String,
)

object VoiceCatalog {
    val options: List<VoiceOption> = listOf(
        VoiceOption("zh-CN-XiaoxiaoNeural", "晓晓", "自然亲切女声（推荐）"),
        VoiceOption("zh-CN-YunxiNeural", "云希", "解说磁性男声（推荐）"),
        VoiceOption("zh-CN-YunjianNeural", "云健", "稳重大气男声"),
        VoiceOption("zh-CN-XiaoyiNeural", "晓伊", "温柔抒情女声"),
        VoiceOption("zh-CN-liaoning-XiaobeiNeural", "小北", "东北话幽默女声"),
        VoiceOption("zh-CN-shaanxi-XiaoniNeural", "晓妮", "陕西话女声"),
        VoiceOption("zh-TW-HsiaoChenNeural", "晓臻", "台湾自然女声"),
        VoiceOption("zh-HK-HiuMaanNeural", "晓曼", "粤语自然女声"),
        VoiceOption("en-US-JennyNeural", "Jenny", "自然美式英语女声"),
        VoiceOption("en-US-GuyNeural", "Guy", "自然美式英语男声"),
    )

    fun findById(id: String): VoiceOption =
        options.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: options.first()
}

data class UserSettings(
    val engine: TtsEngineType = TtsEngineType.EDGE,
    val edgeVoice: String = "zh-CN-XiaoxiaoNeural",
    val speechRate: Float = 1.05f, // 0.6f ~ 2.0f
    val speechVolume: Float = 0.90f, // 0.1f ~ 1.0f independent gain
    val audioFocusMode: AudioFocusMode = AudioFocusMode.MIX,
    val enableAutoTranslation: Boolean = true,
    val enableMarkdownClean: Boolean = true,
    val skipCodeBlocks: Boolean = true,
    val maxChars: Int = 12000,
    val floatingButtonEnabled: Boolean = false,
    val floatingHalfHide: Boolean = true,
    val floatingTapToSelect: Boolean = false,
    val floatingButtonYFraction: Float = 0.42f,
    val floatingButtonOnRight: Boolean = true,
)

class SettingsRepository(private val context: Context) {

    private object Keys {
        val ENGINE = stringPreferencesKey("tts_engine")
        val EDGE_VOICE = stringPreferencesKey("edge_voice")
        val SPEECH_RATE = floatPreferencesKey("speech_rate")
        val SPEECH_VOLUME = floatPreferencesKey("speech_volume")
        val AUDIO_FOCUS_MODE = stringPreferencesKey("audio_focus_mode")
        val AUTO_TRANSLATION = booleanPreferencesKey("enable_auto_translation")
        val MARKDOWN_CLEAN = booleanPreferencesKey("enable_markdown_clean")
        val SKIP_CODE_BLOCKS = booleanPreferencesKey("skip_code_blocks")
        val MAX_CHARS = intPreferencesKey("max_chars")
        val FLOATING_ENABLED = booleanPreferencesKey("floating_enabled")
        val FLOATING_HALF_HIDE = booleanPreferencesKey("floating_half_hide")
        val FLOATING_TAP_TO_SELECT = booleanPreferencesKey("floating_tap_to_select")
        val FLOATING_Y_FRACTION = floatPreferencesKey("floating_y_fraction")
        val FLOATING_ON_RIGHT = booleanPreferencesKey("floating_on_right")
    }

    val settingsFlow: Flow<UserSettings> = context.dataStore.data.map { prefs ->
        mapPreferences(prefs)
    }

    suspend fun getCurrent(): UserSettings = settingsFlow.first()

    suspend fun updateEngine(engine: TtsEngineType) {
        context.dataStore.edit { it[Keys.ENGINE] = engine.key }
    }

    suspend fun updateEdgeVoice(voiceId: String) {
        context.dataStore.edit { it[Keys.EDGE_VOICE] = voiceId }
    }

    suspend fun updateSpeechRate(rate: Float) {
        context.dataStore.edit { it[Keys.SPEECH_RATE] = rate.coerceIn(0.6f, 2.0f) }
    }

    suspend fun updateSpeechVolume(volume: Float) {
        context.dataStore.edit { it[Keys.SPEECH_VOLUME] = volume.coerceIn(0.1f, 1.0f) }
    }

    suspend fun updateAudioFocusMode(mode: AudioFocusMode) {
        context.dataStore.edit { it[Keys.AUDIO_FOCUS_MODE] = mode.key }
    }

    suspend fun updateAutoTranslation(enabled: Boolean) {
        context.dataStore.edit { it[Keys.AUTO_TRANSLATION] = enabled }
    }

    suspend fun updateMarkdownClean(enabled: Boolean) {
        context.dataStore.edit { it[Keys.MARKDOWN_CLEAN] = enabled }
    }

    suspend fun updateSkipCodeBlocks(enabled: Boolean) {
        context.dataStore.edit { it[Keys.SKIP_CODE_BLOCKS] = enabled }
    }

    suspend fun updateFloatingButtonEnabled(enabled: Boolean) {
        context.dataStore.edit { it[Keys.FLOATING_ENABLED] = enabled }
    }

    suspend fun updateFloatingHalfHide(enabled: Boolean) {
        context.dataStore.edit { it[Keys.FLOATING_HALF_HIDE] = enabled }
    }

    suspend fun updateFloatingTapToSelect(enabled: Boolean) {
        context.dataStore.edit { it[Keys.FLOATING_TAP_TO_SELECT] = enabled }
    }

    suspend fun updateFloatingPosition(yFraction: Float, onRight: Boolean) {
        context.dataStore.edit {
            it[Keys.FLOATING_Y_FRACTION] = yFraction.coerceIn(0.12f, 0.85f)
            it[Keys.FLOATING_ON_RIGHT] = onRight
        }
    }

    private fun mapPreferences(prefs: Preferences): UserSettings {
        return UserSettings(
            engine = TtsEngineType.fromKey(prefs[Keys.ENGINE]),
            edgeVoice = prefs[Keys.EDGE_VOICE] ?: "zh-CN-XiaoxiaoNeural",
            speechRate = (prefs[Keys.SPEECH_RATE] ?: 1.05f).coerceIn(0.6f, 2.0f),
            speechVolume = (prefs[Keys.SPEECH_VOLUME] ?: 0.90f).coerceIn(0.1f, 1.0f),
            audioFocusMode = AudioFocusMode.fromKey(prefs[Keys.AUDIO_FOCUS_MODE]),
            enableAutoTranslation = prefs[Keys.AUTO_TRANSLATION] ?: true,
            enableMarkdownClean = prefs[Keys.MARKDOWN_CLEAN] ?: true,
            skipCodeBlocks = prefs[Keys.SKIP_CODE_BLOCKS] ?: true,
            maxChars = (prefs[Keys.MAX_CHARS] ?: 12000).coerceIn(500, 30000),
            floatingButtonEnabled = prefs[Keys.FLOATING_ENABLED] ?: false,
            floatingHalfHide = prefs[Keys.FLOATING_HALF_HIDE] ?: true,
            floatingTapToSelect = prefs[Keys.FLOATING_TAP_TO_SELECT] ?: false,
            floatingButtonYFraction = (prefs[Keys.FLOATING_Y_FRACTION] ?: 0.42f).coerceIn(0.12f, 0.85f),
            floatingButtonOnRight = prefs[Keys.FLOATING_ON_RIGHT] ?: true,
        )
    }
}
