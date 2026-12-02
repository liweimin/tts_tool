# TTS Reader Handoff (Minimal, v0.5.1)

## 1. 当前产品能力
- Win10/Win11 常驻工具，选中文本后按 `Alt+Q` 朗读。
- 截图 OCR 朗读：`Alt+R`，截图结果全程走内存链路，不占用系统剪贴板。
- 截图保存：`Alt+E`，保存 PNG 到指定目录，并把图片绝对路径写入剪贴板。
- **(NEW)** 英译中能力：支持智能拦截检测，选中或截图英文内容，将自动进行免 Key 网络翻译为中文然后朗读。
- 新请求会抢占旧请求：
  - 文本/截图互相抢占。
  - 旧截图请求会被中止，只执行最新请求。

## 2. 当前架构
- `ReaderApp` 主调度：`src/tts_reader/app.py`
- 文本取词链路：`src/tts_reader/selection.py`
- 截图 OCR 链路：`src/tts_reader/screen_ocr.py`
- 智能网络翻译引擎：`src/tts_reader/translator.py`
- 语音播放与中断：`src/tts_reader/speaker.py`
- 全局热键监听：`src/tts_reader/hotkey.py`
- 控制面板（独立进程）：`src/tts_reader/control_panel.py`

## 3. 关键配置（默认）
```json
{
  "hotkey": "alt+q",
  "screenshot_hotkey": "alt+r",
  "save_screenshot_hotkey": "alt+e",
  "screenshot_save_dir": "C:\\Users\\<用户名>\\Desktop",
  "copy_delay_ms": 260,
  "copy_retry_count": 2,
  "max_chars": 4000,
  "tts_rate": 180,
  "tts_voice_contains": "",
  "skip_if_no_text": false,
  "enable_auto_translation": true
}
```

## 4. 日志与发布
- 日志路径：`%LOCALAPPDATA%\tts-reader\logs\app.log`
- 日志滚动：仅保留 `app.log` 和 `app.log.1`
- Release 构建：`.github/workflows/release.yml`
- 本地打包：`scripts/build_exe_uia.ps1`

## 5. 下次迭代优先点
- 继续优化截图 OCR 到发声延迟（复杂截图仍有体感延迟）。
- 增加 OCR 参数可配置（速度/精度模式切换）。

## 6. 最小回归命令
- `python -m compileall src`
- `.\scripts\smoke_test.ps1`
- `.\scripts\build_exe_uia.ps1`

---

# Android 客户端交接说明 (v0.2.1, `android/`)

## 1. 当前状态与定位
- 原生 **Kotlin + Jetpack Compose** 实现（包名 `com.liweimin.ttsreader`，minSdk 26 / targetSdk 35，versionCode 3 / versionName `0.2.1`）。
- 核心场景：小米手机（HyperOS / MIUI）上在 ChatGPT、Gemini、微信、小红书等 App 中**边听后台音乐边朗读**（默认混音模式不抢音频焦点，不顶掉音乐锁屏卡片）。
- 产物：纯 64 位瘦身包（`arm64-v8a`）约 **25 MB**（内置离线中英文 ML Kit OCR 模型）。

## 2. 核心模块地图 (`android/app/src/main/java/com/liweimin/ttsreader/`)
- **语音与音频**：
  - `core/EdgeTtsClient.kt`：微软 Edge 神经网络语音 WebSocket 客户端（主端点 `api.msedgeservices.com`、`Sec-MS-GEC` 精确整数计算、403 时钟偏移校准、429 换新令牌退避重试）。
  - `core/AudioPlaybackManager.kt`：默认 `MIX` 混音播放（不申请音频焦点）、独立音量实时生效、本地 Android `TextToSpeech` 离线降级与超时保护。
  - `core/TextChunker.kt`：首段 ~110 字、后续 ~320 字自然句界分片，配合单段预合成兼顾低延迟与防微软 429 限流。
- **文本处理与翻译 / OCR**：
  - `core/MarkdownCleaner.kt`：去除 ChatGPT / Gemini 回复中的 `#`、`**`、URL、表格线，默认跳过大段代码块。
  - `core/TextTranslator.kt`：复刻桌面版 `v0.6.4` 中英混排防误翻规则；双通道免 Key 翻译（Google 2.5s 快超时 → MyMemory ≤340 字分段直连，避开 500 字符上限）。
  - `core/ImageOcrHelper.kt`：ML Kit Chinese bundled 离线 OCR（支持 `Uri` 与内存 `Bitmap`，自动消除中文字符间多余空格）。
- **悬浮交互与系统入口**：
  - `service/TtsPlaybackService.kt`：抢占式前台播放服务（已修复服务退出后点重播触发前台服务超时崩溃的问题）。
  - `service/FloatingTriggerService.kt`：贴边半隐身悬浮球（轻点读剪贴板/停止、拖动吸边、长按 0.36s 微震动触发框选 OCR）。
  - `service/ScreenCaptureAccessibilityService.kt`：Android 11+ 无障碍 `takeScreenshot()` 纯内存静默截屏（不写相册、不弹录屏确认框）。
  - `service/RegionOverlayController.kt`：基于 `WindowManager` 的全屏悬浮框选微调蒙层（绕开小米「后台弹出界面」静默拦截，支持四角微调与选框下方「重选 / 读」确认）。
  - `trigger/ProcessTextActivity.kt`（划词菜单「AI朗读」）、`trigger/ShareReceiveActivity.kt`（分享文本/异步拷贝图片 OCR）、`service/QuickReadTileService.kt` & `QuickOcrTileService.kt`（下拉控制中心双磁贴）。
- **界面与权限**：
  - `ui/MainActivity.kt` & `ui/XiaomiPermissionHelper.kt`：朗读台 / 设置 / 运行日志三 Tab + 小米权限自检页（悬浮窗、无障碍、通知、省电无限制、小米权限管理入口）。

## 3. 已排查并修复的小米真机关键坑
1. **其他 App 内长按弹不出框选**：已从启动 Activity 改为 `RegionOverlayController` 全屏悬浮窗直出，彻底免疫小米「后台弹出界面」拦截。
2. **小米本地离线语音初始化返回 `-1`**：已在 `AndroidManifest.xml` 补齐 `<queries>` 声明 `android.intent.action.TTS_SERVICE`。
3. **长文本框选偶发微软 `HTTP 429`**：已放大分片字数、降低预合成并发至 1、主端点遇 429 退避重试不再直跳废弃旧端点。
4. **国内无代理英文长图翻译失败**：Google 超时缩为 2.5s，MyMemory 严格按 ≤340 字分段直连（避开单次 500 字符硬限制）。
5. **播完点重播崩溃**：`TtsPlaybackService` 与首页重播统一从全局 `PlaybackStateStore` 恢复原文并严格满足前台服务生命周期。

## 4. 在另一台电脑上继续开发 / 打包
- **无需本地装环境**：直接修改 `android/` 后推送 `main`（或在 GitHub Actions 手动运行 `Build Android APK`），云端自动跑单元测试并生成 `tts-reader-android.apk` Artifact（路径见 `.github/workflows/android-apk.yml`）。
- **本地隔离构建命令**（若本地已配 JDK 17 + Gradle 8.9 + Android SDK 35，且路径含中文建议 `subst T: "<repo>"`）：
  - 跑单测并打 64 位手机瘦身包：`gradle testDebugUnitTest assembleRelease -PabiFilter=arm64 --no-daemon`
  - 打模拟器测试包：`gradle assembleRelease -PabiFilter=x86_64 --no-daemon`
  - 签名说明：若设置环境变量 `TTS_KEYSTORE_PATH / TTS_KEYSTORE_PASSWORD / TTS_KEY_ALIAS / TTS_KEY_PASSWORD` 则用固定密钥签名，否则自动回退到 debug 签名（注意不同电脑未共享同一 keystore 时，手机需先卸载旧签名版再装）。

## 5. 今晚小米真机重点验收清单
1. 在微信 / ChatGPT / Gemini 任意界面**长按悬浮球 0.4 秒** → 是否立刻弹出全屏框选蒙层（即使不开「后台弹出界面」）→ 拖动四角微调后点「读」→ 是否快速离线识字并用晓晓出声。
2. 框选 **200~600 字中文或英文长段** → 检查是否顺利播完、英文能否不开代理走 MyMemory 分段译读。
3. 观察 App「日志」页：确认已不再出现 `Local Android TextToSpeech init returned status=-1`（断网时小米本地语音可正常兜底）。
4. 边放音乐边朗读 + 锁屏续播 + 播完后点首页「重播」确认零闪退。

