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

# 二、Android 客户端交接说明（v0.3.7-paddle）

## 1. 当前版本与定位
- 版本：**AI朗读 Paddle `0.3.7-paddle`**（`versionCode = 13`，应用 ID `com.liweimin.ttsreader.paddle`，纯 ARM64 Release 包约 `46.32 MiB`）。
- 产品定位：**极简单功能**——「贴边小耳片（默认左侧 56% 高度）轻点自动截取中间 80% 屏幕 → PP-OCRv5 两段式极速离线识字 + 段落级中英精准翻译 + 52 字短首片抢跑 + 后半屏并行预合成 → 零干扰 1:1 静止画面短句高亮跟读（朗读时零顶部文字按钮且防暗屏/防锁屏；点亮句暂停浮现顶部小齿轮展开 `0.9x/1.2x/1.5x` 与 `框选`；点他句跳读连播；轻往上滑、侧滑返回或点耳片停止）」，支持与音乐软件同时混音播放，以及锁屏后保留耳片、主动点击原地 1 秒续期。
- 已移除所有不稳定或冗余入口：无障碍服务、划词菜单、剪贴板朗读、系统分享接收、下拉磁贴、首页历史记录、旧版 ML Kit 识别源码；用户亦明确不需要选框内长按复制。

## 2. 核心文件结构（`android/app/src/`）
- `service/MediaProjectionScreenCapturer.kt`：按次会话 `MediaProjection` 截屏管理器；空闲时主动 `virtualDisplay.surface = null`（0 帧渲染、极低耗电），仅轻点瞬间接通 `ImageReader` 并发起 `1×1`（`alpha=1/255`）SurfaceFlinger 合成脉冲（350ms 兜底二次唤醒）确保静止/LTPO 屏秒出帧，抓完立即断开并移除脉冲层。
- `ui/EdgeHandleView.kt`：零发光、零动画贴边小耳片（视觉探出 `12dp × 52dp`，触控热区 `28dp × 64dp`）；待机雾灰蓝微显、朗读自动淡化隐身；接入 `systemGestureExclusionRects` 避免小米右滑返回误触。
- `ui/ProjectionRenewActivity.kt`：独立透明任务（`singleInstance` + `taskAffinity=""`）中转授权页；锁屏导致会话断开后，仅在用户主动轻点耳片时于当前应用原地弹出 1 秒确认窗，确认后自动进入朗读而不拉起 `MainActivity`。
- `service/FloatingTriggerService.kt`：`mediaProjection|specialUse` 双类型前台服务；会话断开时降级为 `SPECIAL_USE` 保活耳片不被 60 秒回收；开启耳片 1s 后触发 `ImageOcrHelper.prewarm()` 后台预热模型；监听 `ACTION_SCREEN_OFF` 息屏自动退出静止浮层并回收位图；轻点耳片（默认左侧 56% 高度）自动截取中间 80% 阅读区（上下各留白 10%、左右 1.5%）直读，并托管右上角「框选」原地切换与耳片置顶逻辑。
- `service/RegionOverlayController.kt` & `ui/RegionSelectionLayout.kt`：全屏静止跟读浮层与自由框选遮罩（移除 `FLAG_FULLSCREEN`，API 30+ 设 `fitInsetsTypes = 0` + `LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS`，1:1 像素锁死消除抖动）；朗读与准备期自动开启 `FLAG_KEEP_SCREEN_ON` 防暗屏锁屏，暂停或退出后立刻释放；朗读态零文字零按钮干扰，暂停态顶部居中显示 `40dp` 矢量圆齿轮图标，点开展开 `0.9x | 1.2x | 1.5x | 框选` 极简胶囊，支持**屏幕任意处轻往上滑（留在原软件方便翻页）**/置顶耳片/侧滑返回退出与 `CLOCK_TICK` 轻震动反馈。
- `core/ReadHighlightModels.kt` & `core/ReadHighlightAligner.kt`：纯 Kotlin 短句切分、CTC 逐字符坐标对齐、可点读短句模型（`InteractiveClause`）、Edge-TTS `WordBoundary` 毫秒级 `startMs/endMs` 精确对齐、无边界权重估算兜底与英译中逐句坐标映射。
- `paddle/java/.../ImageOcrHelper.kt` & `PaddleOcrPostProcessor.kt` & `core/OcrTextFormatter.kt`：ONNX Runtime（2 线程大核友好配置、`det=736`、`rec` 紧贴 32px 对齐）运行 `PP-OCRv5_mobile`，输出真实 `inkHorizontalBounds` 与 `< 0.3ms` 原图字重密度（`inkDensity`）；`OcrTextFormatter` 借鉴 `Umi-OCR` 段落解析骨架，融合**同字号行中心步进（Line Pitch）**、**列/气泡局部右边界物理放不下定律**、**加粗字重/字号**与**轻语义特征**统一综合判定自然段与标题，并在 1:1 字符坐标掩码下剥离裸网址、Markdown 符号、纯分隔线、Emoji/装饰图标与 AI 上角标；两段式流水线自动顺延至句末/段末安全切分。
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
- **REDMI Turbo 5（HyperOS）真机**：连续 `MediaProjection` 截屏零弹窗、OCR 首段 `~0.35s`（`det 110~138ms + stage1 rec 220~320ms`）、全屏 300 字 `~1.7s`；`v0.3.6-paddle` 已真机覆盖安装验证通过（解决了静止/LTPO 屏截屏超时、防锁屏/防暗屏、零干扰界面与暂停小齿轮、英译中首句漏翻等问题）。
- **Android 15（API 35）模拟器端到端验收（`v0.3.7-paddle`）**：
  - 45 项自动化用例（20 项核心单测 + 8 大类 25 项排版/过滤 A/B 对比测试：`v0.3.6` 通过 `11/25 (44%)` → `v0.3.7` 通过 `25/25 (100%)`）全绿通过；
  - 在 Chrome 渲染的多场景中文测试页上同屏实拍对比 `v0.3.6` vs `v0.3.7`：实测跨 3 行含 2 字尾行整句合为 1 个高亮块不断气、同字号加粗二级小标题与正文首句彻底分离、裸网址 `https://...` 与 `----` 分隔线完全跳过、右侧窄聊天气泡跨行连读，且顶部出现 Chrome 小字弹窗时大字正文步进不受污染；
  - 延续验证静止屏 1×1 SurfaceFlinger 脉冲秒截帧、朗读期 `FLAG_KEEP_SCREEN_ON` 防锁屏、暂停矢量小齿轮展开 `0.9x | 1.2x | 1.5x | 框选` 及英文页双阶段翻译。

## 6. 后续演进建议与候选优化清单（已合并去重，待真机使用后按需挑做）

> 设计约束：所有优化均需延续「极简、零干扰、轻快省电、不堆砌常驻按钮」原则，按真机日常体验反馈逐步叠加，切勿盲目一次全上。

### 已在 `v0.3.4` ~ `v0.3.7-paddle` 落地（已毕业）
- ~~统一版面几何 + 字重 + 轻语义自然段重组引擎（同字号行中心步进、列/气泡局部右边界物理放不下定律、原图加粗字重识别、两段式句末顺延、高亮防孤儿尾巴）~~
- ~~1:1 坐标掩码不朗读噪声清洗（自动跳过裸网址链接、Markdown 符号、纯分隔线/表格框线、Emoji 与装饰图标、AI 引用上角标，同时保护正常数字/温度/货币符号）~~
- ~~1:1 物理像素锁死 + 自动 80% 截屏直读 + 默认左侧偏下耳片（升级自动迁移）+ 静止/LTPO 屏 `1×1` SurfaceFlinger 脉冲秒截帧 + `28dp×64dp` 隐形热区~~
- ~~零干扰纯净朗读态 + 朗读防暗屏/防锁屏（`FLAG_KEEP_SCREEN_ON`，暂停/退出即释放）+ 暂停态顶部极简矢量小齿轮展开 `0.9x | 1.2x | 1.5x | 框选`~~
- ~~「点亮句暂停/继续 + 点他句跳读连播 + 屏幕内轻往上滑停止留在原软件」+ 原生 `CLOCK_TICK` 轻震动反馈~~
- ~~息屏自动退出 + 暂停 5 分钟清理 + 无网 0ms 秒切离线 TTS（带「无网 · 离线语音准备中…」提示）~~
- ~~OCR 后台预热 + 2 大核线程 + `det=736` + 去 320 补白 + 阅读量等效两段式流水线 + 52 字超短首片 + 后半屏 TTS 后台并行预合成 + Edge-TTS 并发连接预热~~
- ~~段落级独立中英判别与显式 `sl=en` 精准英译中（解决首句/指哪读哪漏翻且保护中文技术术语）+ 大标题分段 + 跨行同句判定 + AI 上角标双层过滤~~

### 按需演进池（视后续真实需求取用）
- **内容净化（按需）**：
  - **全屏杂音轻度净化**：沿用字符掩码机制保持 1:1 高亮坐标对齐，可选自动跳过长 URL、纯符号分隔线、孤立聊天时间戳（如 `昨天 14:20`）与 AI 末尾固定灰字提示（暂未默认开启，避免误删正文）。
- **交互增强**：
  - **英译中底部极淡单行译文条**：读英文长文自动译中时，在画面底部极淡显示当前高亮英文句对应的中文译文。
- **深度性能**：
  - **`rec.onnx` 批量合并推理（Batch=4）**：将宽度相近的 3~4 行打包成单次 Batch 推理，进一步缩短满屏 10+ 行的后半屏识别耗时并降低 CPU 峰值功耗。
- **兼容性**：
  - **横屏 / 分屏阅读适配**：针对横屏 PDF、平板或分屏场景自适应调整耳片高度与自动截屏留白比例，并补充真机/模拟器回归验证。
