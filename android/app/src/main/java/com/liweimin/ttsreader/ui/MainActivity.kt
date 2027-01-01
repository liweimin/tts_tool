package com.liweimin.ttsreader.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.liweimin.ttsreader.core.AppLogger
import com.liweimin.ttsreader.core.AudioFocusMode
import com.liweimin.ttsreader.core.HighlightColorTheme
import com.liweimin.ttsreader.core.SettingsRepository
import com.liweimin.ttsreader.core.TtsEngineType
import com.liweimin.ttsreader.core.UserSettings
import com.liweimin.ttsreader.core.VoiceCatalog
import com.liweimin.ttsreader.service.FloatingTriggerService
import com.liweimin.ttsreader.service.PlaybackPhase
import com.liweimin.ttsreader.service.PlaybackStateStore
import com.liweimin.ttsreader.service.PlaybackUiState
import com.liweimin.ttsreader.service.TtsPlaybackService
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {

    private lateinit var settingsRepository: SettingsRepository

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.parseColor("#FF151C26")),
        )
        settingsRepository = SettingsRepository(applicationContext)

        setContent {
            TtsReaderTheme {
                TtsReaderMainScreen(
                    settingsRepository = settingsRepository,
                    onMoveToBackground = { moveTaskToBack(true) },
                )
            }
        }
    }
}

private val AppDarkColors = darkColorScheme(
    primary = Color(0xFF4FC3F7),
    onPrimary = Color(0xFF002433),
    primaryContainer = Color(0xFF0C3B54),
    onPrimaryContainer = Color(0xFFCDEEFF),
    secondary = Color(0xFFFFB74D),
    background = Color(0xFF0F141B),
    surface = Color(0xFF151C26),
    surfaceVariant = Color(0xFF1E2734),
    onBackground = Color(0xFFEAF1F8),
    onSurface = Color(0xFFEAF1F8),
    onSurfaceVariant = Color(0xFFA7B4C4),
)

@Composable
private fun TtsReaderTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = AppDarkColors,
        content = content,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TtsReaderMainScreen(
    settingsRepository: SettingsRepository,
    onMoveToBackground: () -> Unit,
) {
    val context = LocalContext.current
    val settings by settingsRepository.settingsFlow.collectAsStateWithLifecycle(initialValue = UserSettings())
    val playbackState by PlaybackStateStore.uiState.collectAsStateWithLifecycle()
    val floatingRunning by PlaybackStateStore.floatingRunning.collectAsStateWithLifecycle()
    val logText by AppLogger.logText.collectAsStateWithLifecycle()

    var selectedTab by remember { mutableIntStateOf(0) }
    var permissionRefreshTick by remember { mutableIntStateOf(0) }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                permissionRefreshTick++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val screenCaptureLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            FloatingTriggerService.start(context, result.resultCode, data)
            // 授权开启后自动退回桌面，直接去 ChatGPT / Gemini / 微信里使用光彩球
            onMoveToBackground()
        } else {
            Toast.makeText(context, "已取消屏幕共享授权", Toast.LENGTH_SHORT).show()
        }
    }

    val startOrStopOrb: () -> Unit = {
        if (floatingRunning) {
            TtsPlaybackService.stop(context)
            FloatingTriggerService.stop(context)
        } else if (!XiaomiPermissionHelper.hasOverlayPermission(context)) {
            Toast.makeText(context, "请先允许「显示在其他应用的上层」悬浮窗权限", Toast.LENGTH_LONG).show()
            XiaomiPermissionHelper.openOverlaySettings(context)
        } else {
            val mpManager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val captureIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                // Android 14+ 默认锁定「整个屏幕」，直接点一下「开始」1 秒进入
                mpManager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            } else {
                mpManager.createScreenCaptureIntent()
            }
            screenCaptureLauncher.launch(captureIntent)
        }
    }

    Scaffold(
        topBar = {
            CenterAlignedTopAppBar(
                title = {
                    Text(
                        text = when (selectedTab) {
                            0 -> "AI朗读"
                            1 -> "系统设置"
                            else -> "运行日志"
                        },
                        fontWeight = FontWeight.SemiBold,
                    )
                },
            )
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = { Icon(Icons.Rounded.GraphicEq, contentDescription = "朗读台") },
                    label = { Text("朗读台") },
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = { Icon(Icons.Rounded.Settings, contentDescription = "设置") },
                    label = { Text("设置") },
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    icon = { Icon(Icons.Rounded.Description, contentDescription = "日志") },
                    label = { Text("日志") },
                )
            }
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            when (selectedTab) {
                0 -> HomeOrbTab(
                    playbackState = playbackState,
                    settings = settings,
                    floatingRunning = floatingRunning,
                    permissionRefreshTick = permissionRefreshTick,
                    onToggleOrb = startOrStopOrb,
                    onStopPlayback = { TtsPlaybackService.stop(context) },
                )

                1 -> SettingsTab(
                    settings = settings,
                    playbackState = playbackState,
                    permissionRefreshTick = permissionRefreshTick,
                    settingsRepository = settingsRepository,
                    onTestVoice = {
                        TtsPlaybackService.speak(
                            context = context,
                            text = "你好，这是当前音色试听。你可以边听音乐边用贴边小耳片框选朗读屏幕上的文字。",
                            source = "音色试听",
                        )
                    },
                )

                else -> LogsTab(logText = logText)
            }
        }
    }
}

@Composable
private fun HomeOrbTab(
    playbackState: PlaybackUiState,
    settings: UserSettings,
    floatingRunning: Boolean,
    permissionRefreshTick: Int,
    onToggleOrb: () -> Unit,
    onStopPlayback: () -> Unit,
) {
    val context = LocalContext.current
    val hasOverlay = remember(permissionRefreshTick) { XiaomiPermissionHelper.hasOverlayPermission(context) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // 1. 核心光彩球开关主卡片
        Card(
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            border = BorderStroke(
                1.dp,
                if (floatingRunning) Color(0x884FC3F7) else Color(0x22FFFFFF),
            ),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(22.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                // 静谧状态徽章
                Box(
                    modifier = Modifier
                        .size(68.dp)
                        .clip(CircleShape)
                        .background(
                            Brush.radialGradient(
                                colors = when {
                                    playbackState.phase == PlaybackPhase.SPEAKING -> listOf(
                                        Color(0xFF566374),
                                        Color(0xFF2B3442),
                                    )

                                    floatingRunning -> listOf(
                                        Color(0xFF6EA3BE),
                                        Color(0xFF3A6782),
                                    )

                                    else -> listOf(
                                        Color(0xFF324861),
                                        Color(0xFF1A2535),
                                    )
                                },
                            ),
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.GraphicEq,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(30.dp),
                    )
                }

                Text(
                    text = if (floatingRunning) "贴边朗读耳片已开启" else "贴边朗读耳片未开启",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                )

                Text(
                    text = if (floatingRunning) {
                        "切到任意应用，轻点屏幕右侧微显雾灰蓝小耳片即可框选即读；朗读时自动淡化隐身，再点即关。"
                    } else if (!hasOverlay) {
                        "首次使用仅需开启「悬浮窗权限」，无需无障碍和通知权限。"
                    } else {
                        "点击下方按钮后在系统小窗点「开始」即可启用，授权后自动返回桌面。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Button(
                    onClick = onToggleOrb,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp),
                    shape = RoundedCornerShape(16.dp),
                    colors = if (floatingRunning) {
                        ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF4A2028),
                            contentColor = Color(0xFFFFC5CE),
                        )
                    } else {
                        ButtonDefaults.buttonColors()
                    },
                ) {
                    Icon(Icons.Rounded.PowerSettingsNew, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = when {
                            floatingRunning -> "关闭朗读耳片"
                            !hasOverlay -> "先开启悬浮窗权限"
                            else -> "开启朗读耳片"
                        },
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }

        // 2. 当前朗读状态与预览卡片
        val isActive = playbackState.phase != PlaybackPhase.IDLE
        Card(
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(
                containerColor = if (isActive) {
                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                } else {
                    MaterialTheme.colorScheme.surface
                },
            ),
            border = if (isActive) BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)) else null,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.VolumeUp,
                            contentDescription = null,
                            tint = if (playbackState.phase == PlaybackPhase.SPEAKING) {
                                MaterialTheme.colorScheme.secondary
                            } else {
                                MaterialTheme.colorScheme.primary
                            },
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = playbackState.statusText,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    AssistChip(
                        onClick = {},
                        label = {
                            Text(
                                text = when (settings.audioFocusMode) {
                                    AudioFocusMode.MIX -> "与音乐混音"
                                    AudioFocusMode.DUCK -> "压低音乐"
                                    AudioFocusMode.EXCLUSIVE -> "独占焦点"
                                },
                                fontSize = 11.sp,
                            )
                        },
                    )
                }

                if (playbackState.spokenText.isNotBlank()) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.background.copy(alpha = 0.55f),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            if (playbackState.wasTranslated) {
                                Text(
                                    text = "已自动翻译为中文朗读",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.secondary,
                                )
                                Spacer(Modifier.height(4.dp))
                            }
                            Text(
                                text = playbackState.spokenText,
                                maxLines = 5,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }

                if (isActive) {
                    FilledTonalButton(
                        onClick = onStopPlayback,
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = Color(0xFF4A2028),
                            contentColor = Color(0xFFFFB4C0),
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Rounded.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("关闭朗读")
                    }
                }
            }
        }

        // 3. 极简三步说明
        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)),
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Text(
                    text = "极简用法",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = "• 待机（默认左侧偏下）：轻点贴边小耳片自动截取中间 80% 屏幕纯净朗读，全程零按钮干扰",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "• 朗读中：点亮句暂停（顶部浮现小齿轮可切 0.9x/1.2x/1.5x 语速或手动框选），点他句跳读，轻往上滑即停",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "• 按住小耳片上下拖动可调高度（拖向对侧可贴左边）；用完关闭或划掉应用即零后台",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun SettingsTab(
    settings: UserSettings,
    playbackState: PlaybackUiState,
    permissionRefreshTick: Int,
    settingsRepository: SettingsRepository,
    onTestVoice: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val hasOverlay = remember(permissionRefreshTick) { XiaomiPermissionHelper.hasOverlayPermission(context) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // 1. 背景音乐共存与音量
        SettingsSectionCard(title = "背景音乐共存与音量") {
            AudioFocusMode.entries.forEach { mode ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { scope.launch { settingsRepository.updateAudioFocusMode(mode) } }
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    RadioButton(
                        selected = settings.audioFocusMode == mode,
                        onClick = { scope.launch { settingsRepository.updateAudioFocusMode(mode) } },
                    )
                    Column(modifier = Modifier.padding(top = 6.dp)) {
                        Text(mode.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                        Text(
                            mode.description,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("朗读独立音量（不影响音乐音量）", style = MaterialTheme.typography.bodyMedium)
                Text("${(settings.speechVolume * 100).roundToInt()}%", color = MaterialTheme.colorScheme.primary)
            }
            Slider(
                value = settings.speechVolume,
                onValueChange = { vol -> scope.launch { settingsRepository.updateSpeechVolume(vol) } },
                valueRange = 0.1f..1.0f,
            )
        }

        // 2. 语音引擎、音色与语速
        SettingsSectionCard(title = "语音引擎与音色") {
            TtsEngineType.entries.forEach { eng ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { scope.launch { settingsRepository.updateEngine(eng) } }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(
                        selected = settings.engine == eng,
                        onClick = { scope.launch { settingsRepository.updateEngine(eng) } },
                    )
                    Text(eng.label, style = MaterialTheme.typography.bodyMedium)
                }
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("朗读语速", style = MaterialTheme.typography.bodyMedium)
                Text(String.format(Locale.US, "%.2fx", settings.speechRate), color = MaterialTheme.colorScheme.primary)
            }
            Slider(
                value = settings.speechRate,
                onValueChange = { r -> scope.launch { settingsRepository.updateSpeechRate(r) } },
                valueRange = 0.6f..2.0f,
            )

            if (settings.engine == TtsEngineType.EDGE) {
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Edge 神经网络音色", style = MaterialTheme.typography.titleSmall)
                    OutlinedButton(
                        onClick = onTestVoice,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    ) {
                        Text("试听当前音色", fontSize = 12.sp)
                    }
                }
                if (playbackState.phase != PlaybackPhase.IDLE) {
                    val isFallback = playbackState.statusText.contains("超时") ||
                        playbackState.statusText.contains("本地") ||
                        playbackState.statusText.contains("离线") ||
                        playbackState.statusText.contains("无网")
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = if (isFallback) "⚠ ${playbackState.statusText}" else "● ${playbackState.statusText}",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (isFallback) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary,
                    )
                }
                Spacer(Modifier.height(6.dp))
                VoiceCatalog.options.forEach { voice ->
                    val selected = voice.id.equals(settings.edgeVoice, ignoreCase = true)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { scope.launch { settingsRepository.updateEdgeVoice(voice.id) } }
                            .padding(vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = selected,
                            onClick = { scope.launch { settingsRepository.updateEdgeVoice(voice.id) } },
                        )
                        Column {
                            Text(voice.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            Text(
                                voice.description,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }

        // 3. 偏好设置（含静止截屏与短句高亮跟读）
        SettingsSectionCard(title = "偏好设置") {
            SwitchSettingRow(
                title = "朗读时静止画面并高亮跟读",
                subtitle = "自动截屏纯净高亮跟读，点亮句暂停后可通过顶部小齿轮切换语速或手动框选",
                checked = settings.enableReadHighlight,
                onCheckedChange = { v -> scope.launch { settingsRepository.updateReadHighlight(v) } },
            )
            if (settings.enableReadHighlight) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "高亮配色",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                HighlightColorTheme.entries.forEach { theme ->
                    val swatchColor = when (theme) {
                        HighlightColorTheme.CYAN -> Color(0xFF38BDF8)
                        HighlightColorTheme.AMBER -> Color(0xFFFFCA28)
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { scope.launch { settingsRepository.updateHighlightColorTheme(theme) } }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = settings.highlightColorTheme == theme,
                            onClick = { scope.launch { settingsRepository.updateHighlightColorTheme(theme) } },
                        )
                        Box(
                            modifier = Modifier
                                .size(14.dp)
                                .clip(CircleShape)
                                .background(swatchColor),
                        )
                        Spacer(Modifier.width(10.dp))
                        Column {
                            Text(theme.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            Text(
                                theme.description,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

            SwitchSettingRow(
                title = "英文自动翻译为中文朗读",
                subtitle = "中文夹杂英文术语保持原样秒读，大段英文自动译成中文朗读",
                checked = settings.enableAutoTranslation,
                onCheckedChange = { v -> scope.launch { settingsRepository.updateAutoTranslation(v) } },
            )
        }

        // 4. 极简权限状态与小米适配
        SettingsSectionCard(title = "权限与小米适配") {
            PermissionCheckRow(
                title = "悬浮窗权限（唯一必需权限）",
                subtitle = "用于在微信、ChatGPT 等应用边缘显示贴边小耳片和框选画面",
                granted = hasOverlay,
                onFix = { XiaomiPermissionHelper.openOverlaySettings(context) },
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "后台弹出界面（锁屏后原地续期）",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        "锁屏后耳片会继续留在边缘；小米手机开启此权限后，解锁轻点耳片即可在微信/ChatGPT 原地弹出 1 秒确认窗",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.width(8.dp))
                FilledTonalButton(
                    onClick = { XiaomiPermissionHelper.openBackgroundPopupSettings(context) },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                ) {
                    Text("去设置", fontSize = 12.sp)
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(
                text = "• 微信截屏模糊：在小米「设置」搜索并关闭「屏幕共享防护」（电诈防护）即可恢复清晰。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = "• 音乐混音双保险：小米「设置 → 声音与触感 → 音助手」中开启「多应用媒体音同时播放」。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun LogsTab(logText: String) {
    val context = LocalContext.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            FilledTonalButton(
                onClick = {
                    copyTextToClipboard(context, logText)
                    Toast.makeText(context, "日志已复制", Toast.LENGTH_SHORT).show()
                },
                enabled = logText.isNotBlank(),
                modifier = Modifier.weight(1f),
            ) {
                Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("复制日志")
            }
            OutlinedButton(
                onClick = { AppLogger.clear() },
                enabled = logText.isNotBlank(),
                modifier = Modifier.weight(1f),
            ) {
                Icon(Icons.Rounded.DeleteOutline, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("清空")
            }
        }

        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surface,
            modifier = Modifier.fillMaxSize(),
        ) {
            Text(
                text = logText.ifBlank { "暂无运行日志。" },
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                lineHeight = 18.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(12.dp),
            )
        }
    }
}

@Composable
private fun SettingsSectionCard(
    title: String,
    content: @Composable () -> Unit,
) {
    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.height(2.dp))
            content()
        }
    }
}

@Composable
private fun SwitchSettingRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            enabled = enabled,
            onCheckedChange = onCheckedChange,
        )
    }
}

@Composable
private fun PermissionCheckRow(
    title: String,
    subtitle: String,
    granted: Boolean,
    onFix: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = if (granted) Icons.Rounded.CheckCircle else Icons.Rounded.WarningAmber,
            contentDescription = null,
            tint = if (granted) Color(0xFF4CAF50) else Color(0xFFFFB74D),
            modifier = Modifier.size(22.dp),
        )
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(8.dp))
        if (granted) {
            Text("已就绪", color = Color(0xFF4CAF50), style = MaterialTheme.typography.labelMedium)
        } else {
            FilledTonalButton(
                onClick = onFix,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
            ) {
                Text("去开启", fontSize = 12.sp)
            }
        }
    }
}

private fun copyTextToClipboard(context: Context, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText("TTS Reader", text))
}
