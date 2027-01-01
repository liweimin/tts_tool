# TTS Reader Handoff（跨电脑 / AI Agent 交接指南）

> 本文档面向换电脑后的开发者或其他 AI Agent。接手前请先通读对应平台章节及「防踩坑约束」。

---

# 一、Windows 桌面版交接说明（v0.8.1）

## 1. 当前产品能力
- Win10 / Win11 单文件绿色托盘工具（本地未压缩约 `65 MB`，GitHub Actions UPX 正式包约 `58 MB`）：
  - `Alt+Q`：划词朗读（UIA 优先 + 剪贴板兜底，≤240 字一次性连贯合成，长文智能防孤儿尾句分段，新触发立即打断旧朗读）；
  - `Alt+R`：手动拖框截屏 + **离线 `PP-OCRv5_mobile` 流式识字 + 冻结画面柔和短句高亮跟读与「点哪读哪」**（默认开启，可在托盘一键切换回纯后台模式；按需懒加载 + 5 分钟空闲自动释放内存；支持 Windows 原生 OCR 备用兜底）；
    - 左键点当前亮句 / `Space` / 框内空白：暂停与毫秒级续播（暂停态切换为暖琥珀高亮）；
    - 左键点框内其他任意句：立刻跳读并连续往后播（同片缓存 `0ms` 瞬跳，鼠标悬停手形提示）；`←` / `→` 切上/下一句；
    - 左键点框外暗区 / 右键 / `Esc` / 鼠标滚轮 / 读完自然结束：立即退出冻结画面并停止朗读。
  - `Alt+E`：框选截图保存 PNG 到指定目录，并将图片绝对路径写入剪贴板；
  - **全局 `Esc` 秒停朗读**：复用主循环仅在朗读期间检测 `GetAsyncKeyState(VK_ESCAPE)`（0 新增线程/0 内存/不装钩子/不吞按键），无论 `Alt+Q` 还是后台 `Alt+R` 均可一键静音。
- **微软 Edge 神经网络语音（`v0.3.9` 同款稳态加固）**：仅使用 `api.msedgeservices.com`，严格「首包超时 + 整片总硬超时」（首片/跳读 `3.2s/5.0s → 2.8s/4.2s` 换全新连接重试 1 次），同次朗读降级后剩余分片连坐走本地 SAPI5（不锁多屏长冷却），支持 `WordBoundary` 毫秒时间轴。
- **统一排版、听觉降噪与段落级英译中**：同步 Android `v0.3.7` 段落重组与 1:1 坐标保持过滤，跳过裸网址、Markdown 符号、分隔线、装饰 Emoji、AI 上角标，并将 `1.`/`2.` 转为 `1、`、`2、`；按段落独立翻译纯英文并保护中文里的 `SAP`/`QACP`/`agent` 等专业词。
- **纯原生 Win32 托盘右键菜单**：右键直调倍速（`0.8x / 1.0x / 1.2x / 1.5x / 1.8x`）、发音人、识字/语音引擎、截屏高亮跟读开关、英文自动翻译、开机自启与「停止朗读 (`Esc`)」；「高级与排障」直达 `config.json`、`app.log`、截图目录与热重载。
- **开机自启加固**：绝对路径解析 `config.json`，支持 Win11 `StartupApproved` 重置与 `shell:startup` 快捷方式兜底。

## 2. 核心架构
- `src/tts_reader/app.py`：主调度、高亮跟读/后台流式 OCR→TTS 串联、请求抢占与零开销 `Esc` 停读检测
- `src/tts_reader/selection.py`：UIA + 剪贴板取词链路
- `src/tts_reader/paddle_ocr.py`：纯 `ONNX Runtime + NumPy + Pillow`（零 OpenCV）PP-OCRv5_mobile 流式识字、CTC Voronoi 逐字坐标映射、懒加载与 300s 空闲自动卸载
- `src/tts_reader/highlight_aligner.py`：纯 Python 短句切分、Edge-TTS `WordBoundary` 毫秒时间轴对齐、英译中比例高亮与点击命中检测
- `src/tts_reader/text_formatter.py`：版面感知自然段重组、1:1 坐标保持噪声清洗与列表序号规整
- `src/tts_reader/screen_ocr.py` & `overlay.py` & `ui_host.py`：单线程常驻 Tk 截屏框选与 `HighlightReadingOverlay` 局部 `<1ms` 半透明高亮渲染、双 OCR 引擎调度（`winrt` 懒加载）
- `src/tts_reader/translator.py`：段落级语言检测（`is_english_paragraph` / `translate_mixed_text`）与双通道免 Key 翻译
- `src/tts_reader/speaker.py`：流式分片 Edge-TTS、交互式高亮跟读会话（MCI 毫秒进度/暂停/缓存瞬跳 + SAPI5 逐句离线降级）与严格超时重试
- `src/tts_reader/tray.py`：零延迟 Windows 原生 `pystray` 托盘右键菜单
- `src/tts_reader/config.py` & `autostart.py`：配置持久化与开机自启
- `scripts/prepare_paddle_models.py`：自动下载/复用、校验 SHA-256 并注入 ArgMax 的 PP-OCRv5 模型准备脚本

## 3. Windows 端防踩坑清单（重要）
1. **`winrt` 与 `onnxruntime` 的 `msvcp140.dll` 冲突**：`winrt-runtime` 包内附带旧版 VS2019 `msvcp140.dll (14.29)`，若先于 `onnxruntime (VS2022 14.40+)` 加载会导致 `0xC0000005` 崩溃。
   - 运行时：`screen_ocr.py` 在懒加载 `winrt` 前会先 `ctypes.WinDLL("msvcp140.dll")` 预载新版运行库；
   - 打包时：`tts-reader-uia.spec` 固定了 PyInstaller 依赖扫描顺序（`onnxruntime` 先于 `winrt`）、过滤掉 `winrt/msvcp140.dll` 并内置系统新版 `msvcp140.dll` / `vcruntime140*.dll`，且从 UPX 排除 `onnxruntime.dll` / `msvcp140.dll` / `vcruntime140*.dll`。切勿随意还原为 `collect_all('onnxruntime')` 或移除该过滤逻辑。
2. **不要重新引入 `sv_ttk` / Tk 设置大窗**：用户明确偏好零卡顿原生托盘右键菜单 + 记事本改 `config.json`；且 `pystray.MenuItem` 回调签名严格限制 0～2 个参数（不可用第 3 个默认参数传值，须用外层闭包捕获）。
3. **Tk 线程析构安全**：`ui_host.py` 的 `_drain_queue` 必须保持为实例方法（不能是捕获 `root` 的嵌套递归闭包），且所有 `ImageTk.PhotoImage` 引用须在 Tk 线程清空后执行 `gc.collect()`，避免跨线程 GC 触发 `Tcl_AsyncDelete` 崩溃。
4. **不要用 `RegisterHotKey` 注册裸 `Esc`**：`RegisterHotKey` 会全局吞掉所有软件的 `Esc`；请保持当前的「仅朗读期间 `GetAsyncKeyState(VK_ESCAPE)` 非吞键轮询 + 启动排空旧位」设计。

## 4. 默认配置（`config.example.json`）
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
  "ocr_engine": "paddle",
  "enable_screenshot_highlight": true,
  "autostart": true
}
```

## 5. 最小回归与打包命令
- 准备模型：`python scripts\prepare_paddle_models.py`
- 语法检查：`python -m compileall src`
- 单元测试：`$env:PYTHONPATH="src"; python -m unittest discover -s tests -v`（当前 32 项）
- 冒烟测试：`.\scripts\smoke_test.ps1`
- 打包 EXE：`.\scripts\build_exe_uia.ps1`（产物 `dist\tts-reader-uia.exe`）
- 成品 EXE 离线识字自检：`dist\tts-reader-uia.exe --ocr-file <img.png> --ocr-engine paddle --ocr-out out.json`
- 日志位置：`%LOCALAPPDATA%\tts-reader\logs\app.log`（滚动保留 `app.log` + `app.log.1`）
- 历史调研归档：`doc/archive/`（早期 `v0.3.x` 优化记录，**请勿将其中的旧结构当作当前现状**）

## 6. 已在 `v0.8.0` 落地（毕业记录）
- ~~Edge-TTS 移除废弃 `legacy` 旧域名、接入严格首包/整片总硬超时（首片 `3.2s/5.0s → 2.8s/4.2s`）与同次朗读连坐降级本地 SAPI5（不锁多屏长冷却）~~
- ~~截屏冻结画面短句柔和圆角高亮跟读 + 点亮句暂停/继续 + 点他句跳读连播 + 点击框外/右键/滚轮/`Esc` 瞬退~~
- ~~全局零额外内存 `Esc` 立即停止朗读（覆盖 `Alt+Q` 与后台 `Alt+R`）~~

---

# 二、Android 客户端交接说明（v0.3.10-paddle）

## 1. 当前版本与定位
- 版本：**AI朗读 Paddle `0.3.10-paddle`**（`versionCode = 16`，应用 ID `com.liweimin.ttsreader.paddle`，纯 ARM64 Release 包约 `46.4 MiB`）。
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
- `service/TtsPlaybackService.kt` & `core/TextChunker.kt` & `core/AudioPlaybackManager.kt` & `core/EdgeTtsClient.kt` & `core/TextTranslator.kt`：110 字内单片抢跑 + `< 24` 字防孤儿尾巴合并 + 动态追加分片播放器（`synthesisMutex` 严格串行排队预合成）+ `EdgeTtsClient` IPv4 优先 DNS、首片 `2.5s` 慢连接双路竞速（`5.5s` 双路首包总上限）、来流后 `2.5s` 活跃保活（`10s` 总上限）与 `open / firstAudio / total` 分阶段日志 + 暂停切倍速 `MediaPlayer` 本地 0ms 变速（免清缓存重连，下一屏自动微软原生新倍速）+ 设置页试听降级 Toast 与实时状态 + `speakLocalClausesQueued`（本地自带语音按短句 `QUEUE_ADD` + `onStart` 精准高亮同步）+ 「点亮句暂停/继续 + 点他句跳读连播」+ 5 分钟暂停自动清理 + `ConnectivityManager` 无网 0ms 秒切离线 TTS + `AudioFocusMode.MIX` 混音与独立音量 + 段落级中英智能翻译。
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
- **REDMI Turbo 5（HyperOS）真机**：连续 `MediaProjection` 截屏零弹窗、OCR 首段 `~0.35s`（`det 110~138ms + stage1 rec 220~320ms`）、全屏 300 字 `~1.7s`；`v0.3.10-paddle` 已真机验证通过（连续 18 次合成 100% 微软人声零降级、暂停切 `0.90x` 本地 0ms 无缝续播零重连、`open / firstAudio / total` 分阶段耗时日志清晰可读）。
- **Android 15（API 35）模拟器端到端验收（`v0.3.7-paddle`）**：
  - 45 项自动化用例（20 项核心单测 + 8 大类 25 项排版/过滤 A/B 对比测试：`v0.3.6` 通过 `11/25 (44%)` → `v0.3.7` 通过 `25/25 (100%)`）全绿通过；
  - 在 Chrome 渲染的多场景中文测试页上同屏实拍对比 `v0.3.6` vs `v0.3.7`：实测跨 3 行含 2 字尾行整句合为 1 个高亮块不断气、同字号加粗二级小标题与正文首句彻底分离、裸网址 `https://...` 与 `----` 分隔线完全跳过、右侧窄聊天气泡跨行连读，且顶部出现 Chrome 小字弹窗时大字正文步进不受污染；
  - 延续验证静止屏 1×1 SurfaceFlinger 脉冲秒截帧、朗读期 `FLAG_KEEP_SCREEN_ON` 防锁屏、暂停矢量小齿轮展开 `0.9x | 1.2x | 1.5x | 框选` 及英文页双阶段翻译。

## 6. 后续演进建议与候选优化清单（已合并去重，待真机使用后按需挑做）

> 设计约束：所有优化均需延续「极简、零干扰、轻快省电、不堆砌常驻按钮」原则，按真机日常体验反馈逐步叠加，切勿盲目一次全上。

### 已在 `v0.3.4` ~ `v0.3.10-paddle` 落地（已毕业）
- ~~首片 `2.5s` 慢连接双路竞速（`5.5s` 双路止损）+ 来流后 `2.5s` 活跃保活不断流 + IPv4 优先 DNS + `open / firstAudio / total` 分阶段耗时日志 + 暂停切倍速本地 0ms 原生变速（免清缓存重连）+ 设置页试听降级提示~~
- ~~晚高峰首包超时调优（`3.2s + 2.8s`）+ 取消多屏冷却锁死（每屏优先恢复微软人声）+ 首段 110 字单片防 20 字孤儿尾巴 + 本地自带语音按句入队 `onStart` 精准高亮同步~~
- ~~Edge-TTS 串行防并发限流 + 首包/总硬超时彻底掐断僵尸连接 + 超时秒切本地 + 下屏自动切回微软 + 等待期点句秒跳转~~
- ~~统一版面几何 + 字重 + 轻语义自然段重组引擎（同字号行中心步进、列/气泡局部右边界物理放不下定律、原图加粗字重识别、两段式句末顺延、高亮防孤儿尾巴）~~
- ~~1:1 坐标掩码不朗读噪声清洗（自动跳过裸网址链接、Markdown 符号、纯分隔线/表格框线、Emoji 与装饰图标、AI 引用上角标，同时保护正常数字/温度/货币符号）~~
- ~~1:1 物理像素锁死 + 自动 80% 截屏直读 + 默认左侧偏下耳片（升级自动迁移）+ 静止/LTPO 屏 `1×1` SurfaceFlinger 脉冲秒截帧 + `28dp×64dp` 隐形热区~~
- ~~零干扰纯净朗读态 + 朗读防暗屏/防锁屏（`FLAG_KEEP_SCREEN_ON`，暂停/退出即释放）+ 暂停态顶部极简矢量小齿轮展开 `0.9x | 1.2x | 1.5x | 框选`~~
- ~~「点亮句暂停/继续 + 点他句跳读连播 + 屏幕内轻往上滑停止留在原软件」+ 原生 `CLOCK_TICK` 轻震动反馈~~
- ~~息屏自动退出 + 暂停 5 分钟清理 + 无网 0ms 秒切离线 TTS（带「无网 · 离线语音准备中…」提示）~~
- ~~OCR 后台预热 + 2 大核线程 + `det=736` + 去 320 补白 + 阅读量等效两段式流水线 + 52 字超短首片 + 后半屏 TTS 后台并行预合成 + Edge-TTS 并发连接预热~~
- ~~段落级独立中英判别与显式 `sl=en` 精准英译中（解决首句/指哪读哪漏翻且保护中文技术术语）+ 大标题分段 + 跨行同句判定 + AI 上角标双层过滤~~

### 按需演进池（视后续真实需求取用）
- **混音体验**：
  - **消除两段切换时背景音乐轻微顿挫（`AudioPlaybackManager.kt`）**：当前分片播完即 `release()` 销毁 `MediaPlayer`、几十毫秒后再为下一片新建 `MediaPlayer`（且 `CONTENT_TYPE_SPEECH`），在小米音助手/蓝牙耳机/Audio Offload 混音场景下切至第 2 段时会引起背景音乐轻微卡顿一下；后续可改用单条持久 `AudioTrack`（原生 `MediaCodec` 内存解 PCM 连续喂流，零临时文件、零音轨重建）或 `setNextMediaPlayer` 无缝交接 + `CONTENT_TYPE_MUSIC` 彻底消除。
- **内容净化（按需）**：
  - **全屏杂音轻度净化**：沿用字符掩码机制保持 1:1 高亮坐标对齐，可选自动跳过长 URL、纯符号分隔线、孤立聊天时间戳（如 `昨天 14:20`）与 AI 末尾固定灰字提示（暂未默认开启，避免误删正文）。
- **交互增强**：
  - **英译中底部极淡单行译文条**：读英文长文自动译中时，在画面底部极淡显示当前高亮英文句对应的中文译文。
- **深度性能**：
  - **`rec.onnx` 批量合并推理（Batch=4）**：将宽度相近的 3~4 行打包成单次 Batch 推理，进一步缩短满屏 10+ 行的后半屏识别耗时并降低 CPU 峰值功耗。
- **兼容性**：
  - **横屏 / 分屏阅读适配**：针对横屏 PDF、平板或分屏场景自适应调整耳片高度与自动截屏留白比例，并补充真机/模拟器回归验证。
