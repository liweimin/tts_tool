package com.liweimin.ttsreader.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.TouchApp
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
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import com.liweimin.ttsreader.BuildConfig
import com.liweimin.ttsreader.core.AppLogger
import com.liweimin.ttsreader.core.AudioFocusMode
import com.liweimin.ttsreader.core.SettingsRepository
import com.liweimin.ttsreader.core.TtsEngineType
import com.liweimin.ttsreader.core.UserSettings
import com.liweimin.ttsreader.core.VoiceCatalog
import com.liweimin.ttsreader.service.FloatingTriggerService
import com.liweimin.ttsreader.service.HistoryEntry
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
                TtsReaderMainScreen(settingsRepository = settingsRepository)
            }
        }
    }
}

private val AppDarkColors = darkColorScheme(
    primary = Color(0xFF4FC3F7),
    onPrimary = Color(0xFF002433),
    primaryContainer = Color(0xFF0C3B54),
    onPrimaryContainer = Color(0xFFCDEEFF),
    secondary = Color(0xFF80CBC4),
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
private fun TtsReaderMainScreen(settingsRepository: SettingsRepository) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val settings by settingsRepository.settingsFlow.collectAsStateWithLifecycle(initialValue = UserSettings())
    val playbackState by PlaybackStateStore.uiState.collectAsStateWithLifecycle()
    val history by PlaybackStateStore.history.collectAsStateWithLifecycle()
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

    val notificationLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) {
        permissionRefreshTick++
    }

    val toggleFloating: (Boolean) -> Unit = { enable ->
        if (enable) {
            if (!XiaomiPermissionHelper.hasOverlayPermission(context)) {
                Toast.makeText(context, "请先允许「显示在其他应用的上层」悬浮窗权限", Toast.LENGTH_LONG).show()
                XiaomiPermissionHelper.openOverlaySettings(context)
            } else {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    !XiaomiPermissionHelper.hasNotificationPermission(context)
                ) {
                    notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
                FloatingTriggerService.start(context)
                scope.launch { settingsRepository.updateFloatingButtonEnabled(true) }
            }
        } else {
            FloatingTriggerService.stop(context)
            scope.launch { settingsRepository.updateFloatingButtonEnabled(false) }
        }
    }

    Scaffold(
        topBar = {
            CenterAlignedTopAppBar(
                title = {
                    Text(
                        text = when (selectedTab) {
                            0 -> "TTS 朗读"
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
                0 -> HomeReaderTab(
                    playbackState = playbackState,
                    history = history,
                    settings = settings,
                    floatingRunning = floatingRunning,
                    onToggleFloating = toggleFloating,
                    onReadClipboard = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                            !XiaomiPermissionHelper.hasNotificationPermission(context)
                        ) {
                            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                        val clip = readClipboard(context)
                        if (clip.isNullOrBlank()) {
                            Toast.makeText(context, "剪贴板里还没有文字，先复制一段话吧", Toast.LENGTH_SHORT).show()
                        } else {
                            TtsPlaybackService.speak(context, clip, source = "剪贴板")
                        }
                    },
                    onSpeakManual = { text ->
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                            !XiaomiPermissionHelper.hasNotificationPermission(context)
                        ) {
                            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                        TtsPlaybackService.speak(context, text, source = "手动输入")
                    },
                )

                1 -> SettingsTab(
                    settings = settings,
                    permissionRefreshTick = permissionRefreshTick,
                    settingsRepository = settingsRepository,
                    onRequestNotificationPermission = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    },
                    onTestVoice = {
                        TtsPlaybackService.speak(
                            context = context,
                            text = "你好，这是当前音色试听。你可以边听音乐边用我朗读 ChatGPT 和 Gemini 的回复。",
                            source = "音色试听",
                            skipCleaning = true,
                        )
                    },
                )

                else -> LogsTab(logText = logText)
            }
        }
    }
}

@Composable
private fun HomeReaderTab(
    playbackState: PlaybackUiState,
    history: List<HistoryEntry>,
    settings: UserSettings,
    floatingRunning: Boolean,
    onToggleFloating: (Boolean) -> Unit,
    onReadClipboard: () -> Unit,
    onSpeakManual: (String) -> Unit,
) {
    val context = LocalContext.current
    var manualText by remember { mutableStateOf("") }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // 1. 当前朗读状态与播放控制卡片
        item {
            PlaybackStatusCard(
                state = playbackState,
                audioFocusMode = settings.audioFocusMode,
                onPauseResume = { TtsPlaybackService.togglePause(context) },
                onReplay = { TtsPlaybackService.replay(context) },
                onStop = { TtsPlaybackService.stop(context) },
                onCopySpoken = {
                    if (playbackState.spokenText.isNotBlank()) {
                        copyTextToClipboard(context, playbackState.spokenText)
                        Toast.makeText(context, "已复制朗读文本", Toast.LENGTH_SHORT).show()
                    }
                },
            )
        }

        // 2. 主动作：一键朗读剪贴板 + 边缘悬浮按钮开关
        item {
            Button(
                onClick = onReadClipboard,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp),
                shape = RoundedCornerShape(16.dp),
            ) {
                Icon(Icons.Rounded.ContentPaste, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("朗读剪贴板文字", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            }
        }

        item {
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.TouchApp,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(28.dp),
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "屏幕边缘悬浮朗读球",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = if (BuildConfig.PADDLE_OCR && settings.floatingTapToSelect) {
                                "轻点框选，松手自动朗读。播放中轻点停止。"
                            } else {
                                "轻点读剪贴板（播放中轻点即停），长按 0.4 秒框选屏幕文字。"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Switch(
                        checked = floatingRunning,
                        onCheckedChange = onToggleFloating,
                    )
                }
            }
        }

        // 3. 使用小提示（划词 / 分享 / 快捷磁贴）
        item {
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)),
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = "更多顺手触发方式",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = "• 长按悬浮球框选：拖动选出屏幕上的文字，松手自动朗读。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = if (BuildConfig.PADDLE_OCR) {
                            "• 划词直读：出现「读选区」或「AI朗读」时，点一下就能读选中文字。"
                        } else {
                            "• 划词直读：选中文字后，点系统菜单里的「AI朗读」。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "• 下拉磁贴：下拉小米控制中心 → 添加「朗读剪贴板」或「框选识字」",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "• 分享文字/图片：系统分享到「TTS 朗读」即可朗读或离线识图朗读",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        // 4. 手动粘贴试听区
        item {
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "快速粘贴 / 试听",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    OutlinedTextField(
                        value = manualText,
                        onValueChange = { manualText = it },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 3,
                        maxLines = 6,
                        placeholder = { Text("在这里粘贴任意中英文或 Markdown 段落进行测试…") },
                        shape = RoundedCornerShape(12.dp),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        OutlinedButton(
                            onClick = { manualText = "" },
                            enabled = manualText.isNotEmpty(),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("清空")
                        }
                        Button(
                            onClick = {
                                if (manualText.isNotBlank()) onSpeakManual(manualText)
                            },
                            enabled = manualText.isNotBlank(),
                            modifier = Modifier.weight(2f),
                        ) {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = null)
                            Spacer(Modifier.width(4.dp))
                            Text("立即朗读")
                        }
                    }
                }
            }
        }

        // 5. 最近朗读记录
        if (history.isNotEmpty()) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "最近朗读记录",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "清空",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .clickable { PlaybackStateStore.clearHistory() }
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }

            items(history, key = { it.id }) { entry ->
                Card(
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            TtsPlaybackService.speak(context, entry.originalText, source = "历史重播")
                        },
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = if (entry.wasTranslated) "${entry.sourceLabel} · 已译为中文" else entry.sourceLabel,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Text(
                                text = "点此重播",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = entry.spokenText,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PlaybackStatusCard(
    state: PlaybackUiState,
    audioFocusMode: AudioFocusMode,
    onPauseResume: () -> Unit,
    onReplay: () -> Unit,
    onStop: () -> Unit,
    onCopySpoken: () -> Unit,
) {
    val isActive = state.phase != PlaybackPhase.IDLE
    Card(
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (isActive) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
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
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = state.statusText,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                AssistChip(
                    onClick = {},
                    label = {
                        Text(
                            text = when (audioFocusMode) {
                                AudioFocusMode.MIX -> "与音乐混音"
                                AudioFocusMode.DUCK -> "压低音乐"
                                AudioFocusMode.EXCLUSIVE -> "独占焦点"
                            },
                            fontSize = 11.sp,
                        )
                    },
                )
            }

            if (state.spokenText.isNotBlank()) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.background.copy(alpha = 0.55f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        if (state.wasTranslated) {
                            Text(
                                text = "已自动翻译为中文朗读",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.secondary,
                            )
                            Spacer(Modifier.height(4.dp))
                        }
                        Text(
                            text = state.spokenText,
                            maxLines = 4,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilledTonalButton(
                    onClick = onPauseResume,
                    enabled = state.canPause && (state.phase == PlaybackPhase.SPEAKING || state.phase == PlaybackPhase.PAUSED),
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                ) {
                    Icon(
                        imageVector = if (state.phase == PlaybackPhase.PAUSED) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(if (state.phase == PlaybackPhase.PAUSED) "继续" else "暂停", fontSize = 13.sp)
                }

                FilledTonalButton(
                    onClick = onReplay,
                    enabled = state.originalText.isNotBlank(),
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                ) {
                    Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("重播", fontSize = 13.sp)
                }

                FilledTonalButton(
                    onClick = onStop,
                    enabled = isActive,
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = Color(0xFF4A2028),
                        contentColor = Color(0xFFFFB4C0),
                    ),
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                ) {
                    Icon(Icons.Rounded.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("停止", fontSize = 13.sp)
                }
            }

            if (state.spokenText.isNotBlank()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    Text(
                        text = "复制当前朗读文本",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .clickable(onClick = onCopySpoken)
                            .padding(vertical = 2.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsTab(
    settings: UserSettings,
    permissionRefreshTick: Int,
    settingsRepository: SettingsRepository,
    onRequestNotificationPermission: () -> Unit,
    onTestVoice: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val hasOverlay = remember(permissionRefreshTick) { XiaomiPermissionHelper.hasOverlayPermission(context) }
    val hasNotif = remember(permissionRefreshTick) { XiaomiPermissionHelper.hasNotificationPermission(context) }
    val ignoreBattery = remember(permissionRefreshTick) { XiaomiPermissionHelper.isIgnoringBatteryOptimizations(context) }
    val hasA11y = remember(permissionRefreshTick) { XiaomiPermissionHelper.isAccessibilityServiceEnabled(context) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // 1. 音乐共存与独立音量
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

        // 3. ChatGPT / Gemini 智能处理
        SettingsSectionCard(title = "AI 文本与翻译处理") {
            SwitchSettingRow(
                title = "Markdown 朗读清洗",
                subtitle = "自动过滤 ChatGPT / Gemini 回复中的 #、**、链接网址和表格线",
                checked = settings.enableMarkdownClean,
                onCheckedChange = { v -> scope.launch { settingsRepository.updateMarkdownClean(v) } },
            )
            SwitchSettingRow(
                title = "跳过大段代码块",
                subtitle = "遇到多行代码块时以「此处略过一段代码」带过，听感更流畅",
                checked = settings.skipCodeBlocks,
                enabled = settings.enableMarkdownClean,
                onCheckedChange = { v -> scope.launch { settingsRepository.updateSkipCodeBlocks(v) } },
            )
            SwitchSettingRow(
                title = "英文自动翻译为中文朗读",
                subtitle = "中文夹杂英文专有名词（如 ChatGPT、Agent）保持原样秒读，大段英文自动译读",
                checked = settings.enableAutoTranslation,
                onCheckedChange = { v -> scope.launch { settingsRepository.updateAutoTranslation(v) } },
            )
            SwitchSettingRow(
                title = "悬浮球待机半隐身贴边",
                subtitle = "没在朗读时半缩进屏幕边缘，降低存在感，平时手机截屏更不突兀",
                checked = settings.floatingHalfHide,
                onCheckedChange = { v -> scope.launch { settingsRepository.updateFloatingHalfHide(v) } },
            )
            if (BuildConfig.PADDLE_OCR) {
                SwitchSettingRow(
                    title = "轻点悬浮球直接框选",
                    subtitle = "其他 App 里点一下悬浮球，框住文字后松手即读",
                    checked = settings.floatingTapToSelect,
                    onCheckedChange = { v -> scope.launch { settingsRepository.updateFloatingTapToSelect(v) } },
                )
            }
        }

        // 4. 小米手机权限自检
        SettingsSectionCard(title = "小米手机（HyperOS / MIUI）权限自检") {
            PermissionCheckRow(
                title = "悬浮窗权限",
                subtitle = "用于显示屏幕边缘「读」字小圆点",
                granted = hasOverlay,
                onFix = { XiaomiPermissionHelper.openOverlaySettings(context) },
            )
            PermissionCheckRow(
                title = "无障碍服务（局部框选识字）",
                subtitle = "开启后长按悬浮球 0.4 秒可零弹窗静默截屏框选局部文字，不脏相册",
                granted = hasA11y,
                onFix = { XiaomiPermissionHelper.openAccessibilitySettings(context) },
            )
            PermissionCheckRow(
                title = "通知权限",
                subtitle = "用于锁屏持续朗读与通知栏暂停/停止按钮",
                granted = hasNotif,
                onFix = onRequestNotificationPermission,
            )
            PermissionCheckRow(
                title = "省电策略设为无限制",
                subtitle = "防止小米系统在后台清理悬浮球或中断长文朗读",
                granted = ignoreBattery,
                onFix = { XiaomiPermissionHelper.openBatteryOptimizationSettings(context) },
            )
            Spacer(Modifier.height(6.dp))
            OutlinedButton(
                onClick = { XiaomiPermissionHelper.openXiaomiPermissionsEditor(context) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("打开小米应用权限页（可选开自启动/后台弹出界面）")
            }
            Spacer(Modifier.height(4.dp))
            Text(
                text = "小贴士：小米「设置 → 声音与触感 → 音助手」里开启「多应用媒体音同时播放」，和本 App 的混音模式配合更稳。",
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

private fun readClipboard(context: Context): String? {
    return try {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = cm.primaryClip ?: return null
        if (clip.itemCount == 0) return null
        clip.getItemAt(0).coerceToText(context)?.toString()?.trim()
    } catch (_: Exception) {
        null
    }
}

private fun copyTextToClipboard(context: Context, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText("TTS Reader", text))
}
