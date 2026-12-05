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

# 二、Android 客户端交接说明（v0.3.5-paddle）

## 1. 当前版本与定位
- 版本：**AI朗读 Paddle `0.3.5-paddle`**（`versionCode = 11`，应用 ID `com.liweimin.ttsreader.paddle`，纯 ARM64 Release 包约 `46.3 MiB`）。
- 产品定位：**极简单功能**——「贴边小耳片（默认左侧 56% 高度）轻点自动截取中间 80% 屏幕（上下各留白 10%，右上角可原地切回手动框选）→ PP-OCRv5 两段式极速离线识字 + 52 字短首片抢跑 + 后半屏并行预合成 → 1:1 零抖动静止画面短句高亮跟读（点亮句暂停/继续、点他句跳读连播、侧滑返回或点耳片停止）」，支持与音乐软件同时混音播放，以及锁屏后保留耳片、主动点击原地 1 秒续期。
- 已移除所有不稳定或冗余入口：无障碍服务、划词菜单、剪贴板朗读、系统分享接收、下拉磁贴、首页历史记录、旧版 ML Kit 识别源码；用户亦明确不需要选框内长按复制。

## 2. 核心文件结构（`android/app/src/`）
- `service/MediaProjectionScreenCapturer.kt`：按次会话 `MediaProjection` 截屏管理器；空闲时主动 `virtualDisplay.surface = null`（0 帧渲染、极低耗电），仅轻点瞬间接通 `ImageReader` 抓取单帧后立即断开。
- `ui/EdgeHandleView.kt`：零发光、零动画贴边小耳片（视觉探出 `12dp × 52dp`，触控热区 `24dp × 60dp`）；待机雾灰蓝微显、朗读自动淡化隐身；接入 `systemGestureExclusionRects` 避免小米右滑返回误触。
- `ui/ProjectionRenewActivity.kt`：独立透明任务（`singleInstance` + `taskAffinity=""`）中转授权页；锁屏导致会话断开后，仅在用户主动轻点耳片时于当前应用原地弹出 1 秒确认窗，确认后自动进入朗读而不拉起 `MainActivity`。
- `service/FloatingTriggerService.kt`：`mediaProjection|specialUse` 双类型前台服务；会话断开时降级为 `SPECIAL_USE` 保活耳片不被 60 秒回收；开启耳片 1s 后触发 `ImageOcrHelper.prewarm()` 后台预热模型；监听 `ACTION_SCREEN_OFF` 息屏自动退出静止浮层并回收位图；轻点耳片（默认左侧 56% 高度）自动截取中间 80% 阅读区（上下各留白 10%、左右 1.5%）直读，并托管右上角「框选」原地切换与耳片置顶逻辑。
- `service/RegionOverlayController.kt` & `ui/RegionSelectionLayout.kt`：全屏静止跟读浮层与自由框选遮罩（移除 `FLAG_FULLSCREEN`，API 30+ 设 `fitInsetsTypes = 0` + `LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS`，1:1 像素锁死消除抖动）；自动 80% 框与手动框视觉统一（细边框 + 周边半暗灰调），支持右上角 **`框选`** 原地切回手动拖框、顶部状态胶囊/空白处辅助暂停、两段式识别期下半屏预点击坐标记忆、以及**屏幕任意处轻往上滑（留在原软件方便翻页）**/置顶耳片/侧滑返回退出。
- `core/ReadHighlightModels.kt` & `core/ReadHighlightAligner.kt`：纯 Kotlin 短句切分、CTC 逐字符坐标对齐、可点读短句模型（`InteractiveClause`）、Edge-TTS `WordBoundary` 毫秒级 `startMs/endMs` 精确对齐、无边界权重估算兜底与英译中逐句坐标映射。
- `paddle/java/.../ImageOcrHelper.kt` & `PaddleOcrPostProcessor.kt` & `core/OcrTextFormatter.kt`：ONNX Runtime（2 线程大核友好配置、`det=736`、`rec` 紧贴 32px 对齐）运行 `PP-OCRv5_mobile`，支持 `recognizeBitmapStaged` 两段式流水线抢跑、几何+文本双层 AI 上角标过滤、大标题字高跳变分段与基于满行右边界/基准行距的跨行同句精准判定。
- `service/TtsPlaybackService.kt` & `core/TextChunker.kt` & `core/AudioPlaybackManager.kt` & `core/EdgeTtsClient.kt` & `core/TextTranslator.kt`：52 字超短首片抢跑 + 动态追加分片播放器（第 2 段 OCR 到达后立即顺序后台预合成后半屏全部分片进内存缓存，0ms 无缝衔接与秒切跳读）+ 「点亮句暂停/继续 + 点他句跳读连播」+ 5 分钟暂停自动清理 + `ConnectivityManager` 无网 0ms 秒切离线 TTS + `AudioFocusMode.MIX` 混音与独立音量 + 中英智能翻译。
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
- **REDMI Turbo 5（HyperOS）真机**：连续 7 次 `MediaProjection` 截屏零弹窗、单次约 `130ms`；本地离线 TTS 降级就绪；关闭小米「屏幕共享防护」后微信截屏清晰识别；`v0.3.3` ~ `v0.3.5` 真机连续反馈驱动落地了自动 80% 截屏、默认左侧偏下耳片、点亮句暂停/继续、屏幕内轻往上滑停止、2 线程+736 det+后半屏 TTS 并行预合成与标题/角标/断句优化。
- **Android 15（API 35）模拟器端到端验收（`v0.3.5-paddle`）**：
  - 19 项 JVM 单元测试（含大标题与短标题分离、AI 上角标剥离与正常数字保护、小数点/缩写保护、句尾 `endMs`）100% 通过；
  - 实测耳片开启后 `2.14s` 完成 OCR 模型预热；移除 `allow_spinning=0` 并调优 `det=736` + 2 线程 + 去 320 补白后，局部单行 OCR 仅 `1.25s`（`det 824ms + rec 434ms`），80% 自动截屏热态 `~2.5s` 开口；
  - 实测 12 行设置页完整触发两段式 OCR + 后台并行 TTS 预合成（`Speaking stage1 58 chars (hasMore=true)` → `Appended stage2 87 chars` → `Stage2 TTS chunk #2/2 cached in RAM` 在第 1 段朗读期间即完成缓存）；
  - 实测「默认左侧 56% 偏下耳片（含升级自动迁移）→ 轻点进自动 80% 细边框+灰调遮罩朗读 → 点亮句暂停 → 再点亮句原位继续 → 点他句跳读连播 → 点右上角『框选』原地切回当前截屏手动拖框」全链路截屏与日志 100% 通过。

## 6. 后续演进建议与候选优化清单（已合并去重，待真机使用后按需挑做）

> 设计约束：所有优化均需延续「极简、零干扰、轻快省电、不堆砌常驻按钮」原则，按真机日常体验反馈逐步叠加，切勿盲目一次全上。

### 已在 `v0.3.4` ~ `v0.3.5-paddle` 落地（已毕业）
- ~~1:1 物理像素锁死 + 自动 80% 截屏直读 + 右上角「框选」原地切换 + 默认左侧偏下耳片（升级自动迁移）~~
- ~~「点亮句暂停/继续 + 点他句跳读连播 + 屏幕内轻往上滑停止留在原软件」（已按用户要求不做长按复制）~~
- ~~息屏自动退出 + 暂停 5 分钟清理 + 无网 0ms 秒切离线 TTS~~
- ~~OCR 后台预热 + 2 大核线程 + `det=736` + 去 320 补白 + 两段式流水线 + 52 字超短首片 + 后半屏 TTS 后台并行预合成~~
- ~~大标题字高跳变分段 + 跨行同句右边界硬换行判定 + AI 上角标几何/文本双层过滤~~

### 已知遗留小问题（待下次顺手修复）
- **英译中场景偶发「前面那句读英文，后面突然切回中文」**（`v0.3.5-paddle` 真机反馈，已定位根因）：
  - **根因**：两段式流水线的 `stage1`（`STAGE1_TARGET_CHARS = 45`，对英文仅约 5~8 个词）与 `stage2` 在 `TtsPlaybackService.kt` 中各自独立调用 `TextTranslator.isMostlyEnglish()`；若顶部裁进少量中文 UI/标题字导致 `stage1` 汉字 > 4 且英文字母 < 40，则 `stage1` 被误判不翻译而直读英文，后半屏 `stage2` 英文够长又触发翻译变中文；且混有少量汉字时 Google `sl=auto` 偶尔被带偏。
  - **既定优雅解法**：
    1. `ImageOcrHelper.kt`：`stage1` 切分改按「阅读当量」计数（汉字 `1.0` / 英文字母 `0.35`），英文自动攒够 `~110–130` 字符（1~2 句完整英文）再进首段；
    2. `TextTranslator.kt` & `TtsPlaybackService.kt`：升级为**按段落（`\n`）独立判定 + 仅把英文主干段打包显式走 `sl=en -> zh-CN` 翻译**，中文主干段（含 `ChatGPT`/`Visual Studio` 等英文术语）0 延迟原样直读不进翻译，彻底解决混排漏翻与前后割裂。

### 下一阶段优先推荐（投入产出比最高，优先考虑）
1. **全屏杂音轻度净化（复用字符掩码、保持 1:1 高亮坐标对齐）**
   - 沿用上角标字符掩码机制，在保持每个保留字屏幕坐标精准不变的前提下，自动跳过全屏直读容易框进的**长 URL 网址（`https://...`）、纯符号分隔线、孤立聊天时间戳（如 `昨天 14:20`）、AI 回答末尾固定灰字提示（如 `内容由AI生成仅供参考`）与大段代码块**，让自动全屏听感更干净不出戏。
2. **微交互质感打磨（轻触震动 + 顶部胶囊渐隐 + 离线轻提示）**
   - 轻点耳片截屏、点亮句暂停、轻往上滑停止时触发极克制的线性马达微震反馈（Haptic），提升单手盲操确认感；
   - 朗读稳定 2 秒后顶部状态胶囊进一步淡化（降低对最上方首行文字的视觉遮挡），暂停时再清晰浮现；
   - 无网秒切本地离线 TTS 时顶栏轻提示「离线语音中」，避免用户误以为音色异常。
3. **点击耳片瞬间并行预热 Edge-TTS 网络 TLS 连接**
   - 在跑 OCR 的前 `~0.5s` 同步预热到 `api.msedgeservices.com` 的连接，首句出声可再省 `~200–350ms`。

### 按需演进池（视后续真实需求取用）
- **交互增强**：
  - **暂停态极简语速药丸**：朗读中完全隐藏，仅暂停后在顶部提示旁浮现小标签，点按循环切换 `1.0x / 1.25x / 1.5x`；
  - **英译中底部极淡单行译文条**：读英文长文自动译中时，在画面底部极淡显示当前高亮英文句对应的中文译文。
- **深度性能**：
  - **`rec.onnx` 批量合并推理（Batch=4）**：将宽度相近的 3~4 行打包成单次 Batch 推理，进一步缩短满屏 10+ 行的后半屏识别耗时并降低 CPU 峰值功耗。
- **兼容性**：
  - **横屏 / 分屏阅读适配**：针对横屏 PDF、平板或分屏场景自适应调整耳片高度与自动截屏留白比例，并补充真机/模拟器回归验证。
