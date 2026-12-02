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

# Android 客户端交接说明

## 当前版本

从 `main` 继续开发 **AI朗读 Paddle 0.2.3**。默认构建的应用 ID 是 `com.liweimin.ttsreader.paddle`，versionCode 为 5，适用于 ARM64 手机上安装的 APK 约 46.25 MiB。框选截屏功能需要 Android 11 或更高版本。电脑端和 Android 的构建入口相互独立。

## 本轮修改

1. 悬浮球和控制中心磁贴复用 `ui/RegionSelectionLayout.kt`。拖动框住文字，松手后自动识别并朗读。默认长按悬浮球打开选区，设置里可以打开「轻点悬浮球直接框选」。
2. Android 默认使用 `android/app/src/paddle/` 下的 PP-OCRv5_mobile 检测与识别模型，通过 ONNX Runtime 在本机识别。构建任务校验上游模型的 SHA-256，识别模型保留原权重并在输出端加入 ArgMax，应用每行只接收字的编号。`core/OcrTextFormatter.kt` 根据文字边界、标点和列表项处理跨行，合并段内折行并保留段落间隔。
3. `service/SelectionReadOverlay.kt` 增加了读取安卓无障碍选字事件的位置范围，点击「读选区」前重新验证选区。能否出现按钮依赖当前应用把选区交给系统。
4. `service/ScreenCaptureAccessibilityService.kt` 和 `ui/XiaomiPermissionHelper.kt` 分开读取系统开关和服务连接状态。系统开关已启用时，悬浮球和磁贴会短暂等待重连。仍未连接时只提示暂不可用，检测到开关关闭时才打开系统设置。相关日志为 `Screenshot unavailable: enabled=..., connected=false`。

## 验证记录

- Paddle 0.2.2 在 Android 15 模拟器完成两种选字方式、悬浮球轻点框选和松手朗读测试。跨行测试确认同一句合并并保留真实段落。两组单行对照的识别输出一致，模拟器测得识别时间下降。
- REDMI Turbo 5 的实际日志显示，一次框选识别了 102 字、5 行，模型加载、检测、识别和排版合计约 1 秒，随后已开始朗读。未取得同设备同样例的旧版对照耗时。
- Paddle 0.2.3 的 ARM64 和 x86_64 APK 已构建，11 个 Kotlin 单元测试通过。Android 15 模拟器覆盖安装后，回桌面再打开，系统无障碍开关保持开启。ARM64 APK 与上一版 Paddle 使用同一证书，可覆盖原先使用该证书安装的版本。

## 遗留问题

- REDMI Turbo 5 在最近任务画面里上滑清理后，用户实测「AI朗读 Paddle」的系统无障碍开关变成关闭。小米文档将该操作归类为主动结束进程。系统开关一旦关闭，需要用户重新开启。应用可以处理已开启时的重连，无法自行重开系统授权。下一次真机测试建议区分「按返回或回桌面」「在最近任务里上滑清理」并记录操作前后的开关状态。普通使用时可以直接返回桌面，保留后台悬浮球。 [小米进程管理说明](https://dev.mi.com/xiaomihyperos/documentation/detail?pId=1607) · [Android 无障碍服务生命周期](https://developer.android.com/reference/android/accessibilityservice/AccessibilityService)
- 真机在多个应用中仍未出现「读选区」。当前可用入口是悬浮球框选，也可以将手机系统截图作为图片分享到「TTS 朗读」。若继续排查选字，使用测试文字记录事件是否抵达和选区起止位置，避免记录正文。 [安卓选区事件说明](https://developer.android.com/reference/android/view/accessibility/AccessibilityRecord#getFromIndex())
- 控制中心磁贴在慢速模拟器上有过截到尚未收起的下拉面板的情况。`trigger/OcrCaptureTriggerActivity.kt` 目前等 280 毫秒后截图。若真机复现，优先检查面板收起和截图的顺序。

## 换电脑构建

- 拉取仓库 `main` 后在 `android/` 工作。使用 JDK 17、Gradle 8.9、Android SDK 35。本地手机包命令为 `gradle testDebugUnitTest assembleRelease -PabiFilter=arm64 --no-daemon`。模拟器可将 `arm64` 换为 `x86_64`。
- GitHub Actions 的 `Build Android APK` 使用同一默认构建，产物 `tts-reader-android.apk` 在对应运行的 Artifacts 中。首次构建需要下载 Gradle 依赖和模型。本地已有校验通过的模型可传 `-PpaddleAssetCache=<模型目录>`，其中包含 `det.onnx`、`rec.onnx` 和 `dict-source.txt`。
- 在另一台电脑覆盖真机上已安装的版本，需要同一个签名密钥。使用 `TTS_KEYSTORE_PATH`、`TTS_KEYSTORE_PASSWORD`、`TTS_KEY_ALIAS`、`TTS_KEY_PASSWORD` 配置本地签名。按安全渠道迁移密钥，GitHub Actions 产物的调试签名可以与本地包使用不同证书。
