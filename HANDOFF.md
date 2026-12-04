# TTS Reader Handoff（跨电脑 / AI Agent 交接指南）

> 本文档面向换电脑后的开发者或其他 AI Agent。接手前请先通读对应平台章节及「防踩坑约束」。

---

# 一、Windows 桌面版交接说明（v0.6.4）

## 1. 当前产品能力
- Win10 / Win11 轻量托盘常驻工具：
  - `Alt+Q`：划词朗读（UIA 优先 + 剪贴板兜底，新触发立即打断旧朗读）；
  - `Alt+R`：全屏内存级框选截图 + Windows 原生 OCR 朗读（不占系统剪贴板）；
  - `Alt+E`：框选截图保存 PNG 到指定目录，并将图片绝对路径写入剪贴板。
- **微软 Edge 神经网络语音**（默认 `zh-CN-XiaoxiaoNeural`，已迁移至 `api.msedgeservices.com` 双端点容灾）+ 本地 SAPI5 无缝离线降级。
- **智能中英防误翻**：纯中文或中文夹杂英文专有名词（如 `Visual Studio`、`Tabbit Browser`）直接原生混读；大段英文自动免 Key 翻译为中文朗读（Google + MyMemory 双通道）。
- **开机自启加固**：绝对路径解析 `config.json`（避免开机工作目录在 `System32` 权限报错），支持 Win11 `StartupApproved` 重置与 `shell:startup` 快捷方式兜底。

## 2. 核心架构
- `src/tts_reader/app.py`：主调度与请求抢占
- `src/tts_reader/selection.py`：UIA + 剪贴板取词链路
- `src/tts_reader/screen_ocr.py` & `overlay.py`：全屏透明框选与 Windows 原生 OCR
- `src/tts_reader/translator.py`：语言检测（`is_mostly_english`）与双通道免 Key 翻译
- `src/tts_reader/speaker.py`：Edge-TTS 与 SAPI5 离线降级播放
- `src/tts_reader/control_panel.py` & `tray.py`：Fluent Design 控制面板与托盘菜单
- `src/tts_reader/config.py` & `autostart.py`：配置持久化与开机自启

## 3. 默认配置（`config.example.json`）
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
  "enable_auto_translation": true,
  "tts_engine": "edge",
  "edge_voice": "zh-CN-XiaoxiaoNeural",
  "autostart": true
}
```

## 4. 最小回归与打包命令
- 语法检查：`python -m compileall src`
- 单元测试：`$env:PYTHONPATH="src"; python -m unittest discover -s tests`
- 冒烟测试：`.\scripts\smoke_test.ps1`
- 打包 EXE：`.\scripts\build_exe_uia.ps1`（产物 `dist\tts-reader-uia.exe`）
- 日志位置：`%LOCALAPPDATA%\tts-reader\logs\app.log`（滚动保留 `app.log` + `app.log.1`）
- 历史调研归档：`doc/archive/`（早期 `v0.3.x` 优化记录，**请勿将其中的旧结构当作当前现状**）

---

# 二、Android 客户端交接说明（v0.3.3-paddle）

## 1. 当前版本与定位
- 版本：**AI朗读 Paddle `0.3.3-paddle`**（`versionCode = 9`，应用 ID `com.liweimin.ttsreader.paddle`，纯 ARM64 Release 包约 `46.26 MiB`）。
- 产品定位：**极简单功能**——只做「贴边小耳片轻点截屏 → 全屏框选 → PP-OCRv5 离线高精度识字 → 静止画面短句高亮跟读（轻点暂停/继续、点耳片停止）」，支持与音乐软件同时混音播放，以及锁屏后保留耳片、主动点击原地 1 秒续期。
- 已移除所有不稳定或冗余入口：无障碍服务、划词菜单、剪贴板朗读、系统分享接收、下拉磁贴、首页朗读历史、旧版 ML Kit 识别源码。

## 2. 核心文件结构（`android/app/src/`）
- `service/MediaProjectionScreenCapturer.kt`：按次会话 `MediaProjection` 截屏管理器；空闲时主动 `virtualDisplay.surface = null`（0 帧渲染、极低耗电），仅轻点瞬间接通 `ImageReader` 抓取单帧后立即断开。
- `ui/EdgeHandleView.kt`：零发光、零动画贴边小耳片（视觉探出 `12dp × 52dp`，触控热区 `24dp × 60dp`）；待机雾灰蓝微显、朗读自动淡化隐身；接入 `systemGestureExclusionRects` 避免小米右滑返回误触。
- `ui/ProjectionRenewActivity.kt`：独立透明任务（`singleInstance` + `taskAffinity=""`）中转授权页；锁屏导致会话断开后，仅在用户主动轻点耳片时于当前应用原地弹出 1 秒确认窗，确认后自动进入框选而不拉起 `MainActivity`。
- `service/FloatingTriggerService.kt`：`mediaProjection|specialUse` 双类型前台服务；会话断开时降级为 `SPECIAL_USE` 保活耳片不被 60 秒回收，同时托管耳片拖拽/吸边/点击逻辑、截屏会话与全屏框选遮罩。
- `service/RegionOverlayController.kt` & `ui/RegionSelectionLayout.kt`：全屏框选遮罩与静止高亮跟读浮层；开启高亮跟读（默认）时松手原地保持画面静止，自动采样深浅底色并绘制无下划线圆角短句高亮（清透天青 / 暖琥珀荧光），轻点画面暂停/继续，置顶耳片或返回手势停止退出。
- `core/ReadHighlightModels.kt` & `core/ReadHighlightAligner.kt`：纯 Kotlin 短句切分、CTC 逐字符坐标对齐、Edge-TTS `WordBoundary` 毫秒级时间轴匹配、无边界权重估算兜底与英译中逐句坐标映射。
- `paddle/java/.../ImageOcrHelper.kt` & `PaddleOcrPostProcessor.kt` & `core/OcrTextFormatter.kt`：ONNX Runtime 运行 `PP-OCRv5_mobile` 检测与识别模型（构建期自动下载、SHA-256 校验并为 `rec.onnx` 注入 ArgMax 输出节点），在 CTC 解码循环中顺带输出逐字符屏幕坐标。
- `service/TtsPlaybackService.kt` & `core/AudioPlaybackManager.kt` & `core/EdgeTtsClient.kt` & `core/TextTranslator.kt`：Edge-TTS 合成（含 `WordBoundary` 边界解析）+ 事件驱动低功耗高亮调度 + 暂停/续播 + 本地离线 TTS 降级 + `AudioFocusMode.MIX` 混音与独立音量 + 中英智能翻译（逐句对照）。
- `ui/MainActivity.kt` & `ui/XiaomiPermissionHelper.kt`：3 标签极简界面（`朗读台` / `设置` / `日志`），授权 `MediaProjection` 后自动 `moveTaskToBack(true)` 返回桌面。

## 3. AI 接手防踩坑清单（重要）
1. **不要改回无障碍服务（AccessibilityService）**：小米手机开启无障碍每次有 10 秒安全倒计时，且上滑清理后台后会被系统自动关闭，用户明确拒绝该方案。
2. **微信截屏变模糊不是代码 Bug**：这是小米 HyperOS 自带的「屏幕共享防护 / 电诈防护」策略；用户在系统设置关闭该开关后已真机验证微信 100% 清晰。
3. **不要随意请求 `POST_NOTIFICATIONS` 权限**：Android 13+ 允许未授权通知权限时正常启动 `MediaProjection` 前台服务（通知静默抑制），保持仅需「悬浮窗」1 项常驻权限。
4. **顶部「屏幕共享中」胶囊是系统强制提示**：属于 Android 14/15 与小米超级岛系统级隐私提示，应用层无法隐藏，关闭耳片或划掉应用即消失。
5. **Windows 非 ASCII 路径构建限制**：若本地仓库路径含中文（如 `D:\00容器\00\tts`），AGP 路径校验或 Gradle 测试器可能异常，建议先 `subst T: "<仓库路径>"` 并在 `T:\android` 下执行构建。
6. **覆盖安装必须保持同一应用 ID 与签名密钥**：应用 ID 固定为 `com.liweimin.ttsreader.paddle`；换电脑构建可覆盖真机旧版的安装包时，需按安全渠道迁移本地 `.jks` 密钥并配置环境变量 `TTS_KEYSTORE_PATH`、`TTS_KEYSTORE_PASSWORD`、`TTS_KEY_ALIAS`、`TTS_KEY_PASSWORD`（**切勿提交密钥文件到 Git**，`.gitignore` 已拦截 `*.jks` / `*.keystore`）。

## 4. 构建与验证命令（Android）
- 环境要求：JDK 17、Gradle 8.9、Android SDK 35（在 `android/` 目录下执行）。
- 手机 ARM64 正式包（含单元测试）：
  ```bash
  gradle testDebugUnitTest assembleRelease -PabiFilter=arm64 --no-daemon
  ```
- 模拟器测试包：将 `-PabiFilter=arm64` 换为 `-PabiFilter=x86_64`。
- 离线复用模型缓存：可附加 `-PpaddleAssetCache=<包含 det.onnx、rec.onnx、dict-source.txt 的目录>`。
- CI 构建：GitHub Actions `.github/workflows/android-apk.yml` 默认构建纯 ARM64 包并输出 `tts-reader-android.apk`。

## 5. 最近真机与模拟器验证记录
- **REDMI Turbo 5（HyperOS）真机**：连续 7 次 `MediaProjection` 截屏零弹窗、单次约 `130ms`；ChatGPT 185 字 12 行离线识别 `1.4s`；本地离线 TTS 降级就绪；关闭小米「屏幕共享防护」后微信截屏清晰识别。
- **Android 15（API 35）模拟器 & REDMI 真机（v0.3.3-paddle）**：验证 16 项 JVM 单元测试全通、白底跨行短句高亮与段落切换、深色底小字冒号短句高亮、轻点屏幕暂停（静置保留当前高亮色块）/再点继续、置顶耳片一键停止退出、以及读完自动收起全链路通过；真机实测通过。

## 6. 后续演进建议与候选优化清单（待真机使用后按需挑做）

> 设计约束：所有优化均需延续「极简、零干扰、轻快省电、不堆砌常驻按钮」原则，按真机日常体验反馈逐步叠加，切勿盲目一次全上。

### 优先推荐（下一版最值得优先考虑的 3 项）
1. **息屏自动退出暂停画面 + 无网秒切离线 TTS**（稳健兜底，改动最小）
   - 监听 `ACTION_SCREEN_OFF` 息屏广播（或暂停超 5 分钟超时保护），自动关闭静止浮层并回收全屏 `Bitmap`，防止锁屏残留旧画面或久占内存；
   - 在 `EdgeTtsClient.kt` / `TtsPlaybackService.kt` 中增加 `ConnectivityManager` 瞬时检查，地铁/电梯/无网环境下 0ms 秒切本地离线 TTS，跳过主备端点多次连接超时等待。
2. **「指哪读哪」点读跳转 + 暂停长按复制当前句**（把静止高亮的价值拉满、零新增常驻按钮）
   - 复用当前已在内存中的各短句屏幕矩形 `HighlightClause.boxes` 与当次 MP3 缓存（~150 KB）：暂停状态下轻点另一句文字直接 0 延迟跳转续播（点空白处继续原位续播）；
   - 暂停状态下长按当前高亮短句，一键仅复制该句到剪贴板并弹轻量 Toast，解决微信图片、小红书等无法复制文字场景的金句摘抄痛点。
3. **耳片开启后静默预热 OCR + 自适应线程数加速**（日常体感提速最直接）
   - 点击「开启朗读耳片」退回桌面后延迟 ~1s 异步预加载 `det.onnx` / `rec.onnx`，让首次框选即享热启动速度；
   - 将 `ImageOcrHelper.kt` 中写死的 `setIntraOpNumThreads(2)` 改为按设备核心数自适应（如 8 核机取 `4` 线程，仅在 ~1s 识别瞬间爆发，算完更快休眠）。

### 其他候选优化池（视后续真实需求按需取用）
- **交互与体验**：
  - **暂停态极简语速药丸**：朗读中完全隐藏，仅在暂停后于顶部提示旁浮现小标签，点按循环切换 `1.0x / 1.25x / 1.5x`；
  - **上滑顶部胶囊收起画面后台继续听**：兼顾专注跟读与临时回消息/刷屏；
  - **英译中底部极淡单行中文译文字幕**：读英文长文时眼看高亮原句 + 余光扫译文。
- **速度与听感**：
  - **OCR 与 Edge-TTS 边识别边合成流水线**：前 2~3 行凑出首句后立刻异步请求 Edge-TTS，将首字出声延迟从 ~2s 压进 ~1s 内；
  - **截屏朗读接入轻度噪声清洗**：在保持字符坐标映射的前提下复用 `MarkdownCleaner.kt`，跳过长 URL 网址、纯符号分隔线或大段代码块。
- **兼容性**：
  - 补充横屏应用（如横屏 PDF / 视频评论区）下的框选与高亮比例真机/模拟器回归验证。
