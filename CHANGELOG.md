# Changelog

All notable changes to this project are documented in this file.

## [Unreleased]

## [0.8.2] - 2027-01-01

### Android (`0.3.10-paddle`, `versionCode = 16`)
- **首片慢连接双路竞速（Hedged Request）+ 来流活跃保活，消除慢网误杀**：
  - [EdgeTtsClient.kt](android/app/src/main/java/com/liweimin/ttsreader/core/EdgeTtsClient.kt) 将首片由“3.2s 掐断重连 + 2.8s 倒挂重试”升级为“2.5s 无首包时保留主路并并发拉起备用新连接竞速，谁先吐音用谁并立即取消另一路，双路 5.5s 果断止损”；
  - 一旦收到首包音频，撤掉 3.8s/4.5s 整片硬超时，切换为「每 2.5s 有新音频字节即保活（总上限 10s）」，彻底杜绝正在下载 MP3 被强行掐断；
  - 新增 **IPv4 优先 DNS**（保留 IPv6 兜底）以及 **`open / firstAudio / total` 分阶段耗时日志**。
- **暂停切倍速改为本地 0ms 原生变速，保留缓存零重连**：
  - [AudioPlaybackManager.kt](android/app/src/main/java/com/liweimin/ttsreader/core/AudioPlaybackManager.kt) 与 [TtsPlaybackService.kt](android/app/src/main/java/com/liweimin/ttsreader/service/TtsPlaybackService.kt) 支持按 `targetRate / synthesizedRate` 在当前已缓存微软 MP3 上直接本地 `PlaybackParams.setSpeed()` 0ms 续播，并按倍速自动换算高亮事件调度间隔；不再清空当前屏缓存与重新联网，下一屏起自动按新语速由微软原生合成。
- **设置页音色试听实时状态与降级提示**：
  - [TtsPlaybackService.kt](android/app/src/main/java/com/liweimin/ttsreader/service/TtsPlaybackService.kt) 与 [MainActivity.kt](android/app/src/main/java/com/liweimin/ttsreader/ui/MainActivity.kt) 在音色试听超时或无网降级本地语音时弹出 Toast 并在设置页音色列表上方显示实时状态，不再误导用户以为切换音色失效。
- **本地 WebSocket 端到端测试套件**：
  - 新增 [EdgeTtsE2ETest.kt](android/app/src/test/java/com/liweimin/ttsreader/core/EdgeTtsE2ETest.kt)（9 项真实本地 RFC 6455 WebSocket 端到端用例），Android 自动化测试扩展至 33 项全绿通过。

### Windows
- 与 `v0.8.1` 保持一致，同步随本版打包发布 `tts-reader-uia.exe`。

## [0.8.1] - 2026-12-23

### Improved
- **取消截屏松手时的系统提示音**：移除 [overlay.py](src/tts_reader/overlay.py) 中的 `MessageBeep(0)`，框选松手后全程静音直接进入高亮跟读。
- **小幅降低 `Alt+R` 截屏呼出延迟**：跳过 `ImageGrab` 已为 `RGB` 时的多余整图拷贝，并将 [ui_host.py](src/tts_reader/ui_host.py) 队列唤醒间隔从 `20ms` 缩至 `10ms`。

## [0.8.0] - 2026-12-23

### Added & Improved
- **Windows 端截屏静止画面 + 短句实时高亮跟读 + 「点哪读哪」与「点亮句暂停」**：
  - 新增 [highlight_aligner.py](src/tts_reader/highlight_aligner.py) 与 `HighlightReadingOverlay`（[overlay.py](src/tts_reader/overlay.py)），移植安卓端 `PP-OCRv5` CTC 逐字屏幕坐标映射（Voronoi 中点切分 + 1:1 噪声清洗坐标保持）、短句切分及 Edge-TTS 毫秒级 `WordBoundary` 时间轴对齐（同时支持 Windows 原生 OCR 词框与 SAPI5 离线逐句高亮）。
  - 按 `Alt+R` 手动拖框松手后原地保持 1:1 清晰静止画面（框外轻微压暗、框内原画清晰、零悬浮按钮/文字遮挡），仅对当前 1～2 行局部矩形做 `< 1ms` 柔和圆角半透明合成（播放态清透天青色、暂停态暖琥珀色，自动适配浅/深底色，零闪屏、不增第三方依赖）。
  - 完整键鼠交互：**左键点当前高亮句（或 `Space` / 框内空白）**原地暂停/毫秒级继续；**左键点框内其他任意句**立刻跳读连播（悬停手形提示，同片内缓存 `0ms` 瞬跳）；**`←` / `→` 方向键**切换上/下一句；**左键点框外暗区 / 右键任意处 / `Esc` / 鼠标滚轮 / 读完自然结束**立即关闭画面并停读。
  - 托盘右键菜单（[tray.py](src/tts_reader/tray.py)）新增 **`截屏高亮跟读 (点哪读哪)`** 总开关（`enable_screenshot_highlight`，默认开启，可一键切回纯后台朗读）。
- **零额外内存的全局 `Esc` 立即停止朗读**：
  - [app.py](src/tts_reader/app.py) 复用主循环在**仅朗读期间**检测 `Esc`（0 新增线程、0 KB 额外内存、不装全局键盘钩子、不吞其他软件 `Esc`），解决 `Alt+Q` 划词朗读与后台 `Alt+R` 朗读无法一键停读的痛点；托盘菜单同步增加 **`停止朗读 (Esc)`**。
- **同步 Android `v0.3.9` Edge-TTS 稳定性加固与句末安全流式切分**：
  - [speaker.py](src/tts_reader/speaker.py) 移除已废弃的 `speech.platform.bing.com` 旧域名与全局 URL 竞态，接入严格「首包音频超时 + 整片总硬超时」（首片/跳读 `3.2s/5.0s → 2.8s/4.2s` 换全新连接重试 1 次）及同一次朗读内连坐降级本地 SAPI5（不锁多屏长冷却，下次触发自动恢复微软语音）。
  - [paddle_ocr.py](src/tts_reader/paddle_ocr.py) 升级首段流式切分为句末安全策略，避免跨行句子被从中间劈断。

## [Android 0.3.9-paddle] - 2026-12-20

### Fixed & Improved
- **晚高峰微软语音稳态调优 + 取消 2 分钟长冷却锁死**：
  - [EdgeTtsClient.kt](android/app/src/main/java/com/liweimin/ttsreader/core/EdgeTtsClient.kt) 结合真机晚高峰日志，将首片第 1 次首包等待从 `2.6s` 放宽至 `3.2s`（失败换全新连接重试 `2.8s`，总首包上限仍控制在 `~6.15s`），后台大片首包放宽至 `4.0s / 3.5s`，大幅减少晚高峰误杀正常微软连接；
  - 默认取消跨屏 2 分钟冷却锁死（`cooldownMs = 0L`）：单屏超时降级本地后，下一屏立即重新优先使用微软自然语音，避免被迫连续多屏听本地机器音。
- **首段 `110 字` 内不再多劈“20 字小尾巴”**：
  - [TtsPlaybackService.kt](android/app/src/main/java/com/liweimin/ttsreader/service/TtsPlaybackService.kt) 与 [TextChunker.kt](android/app/src/main/java/com/liweimin/ttsreader/core/TextChunker.kt) 将 Stage 1 首片目标调优至 `82`（`maxLen = 110`）并增加 `< 24` 字防孤儿尾巴合并，解决真机 `71~94 字` 高频拆出第 3 片的问题，一屏稳稳只连 2 次微软（真机连续 25 屏 100% 微软人声零降级）。
- **本地自带语音改为按短句入队连播 + 真实 `onStart` 精准高亮**：
  - [AudioPlaybackManager.kt](android/app/src/main/java/com/liweimin/ttsreader/core/AudioPlaybackManager.kt) 新增 `speakLocalClausesQueued`（`QUEUE_FLUSH` + `QUEUE_ADD` + `UtteranceProgressListener.onStart`），[TtsPlaybackService.kt](android/app/src/main/java/com/liweimin/ttsreader/service/TtsPlaybackService.kt) 移除盲猜 `235ms/字` 定时器，彻底解决手机自带 TTS 高亮跟不上语速、越拖越偏的问题。

## [Android 0.3.8-paddle] - 2026-12-19

### Fixed & Improved
- **彻底解决微软 Edge-TTS 偶发“僵尸连接”干等数十秒不发声问题**：
  - [EdgeTtsClient.kt](android/app/src/main/java/com/liweimin/ttsreader/core/EdgeTtsClient.kt) 移除会给僵尸 WebSocket 续命的 `pingInterval(20s)` 心跳与已废弃旧端点 `speech.platform.bing.com`；
  - 每次合成增加严格的**首包音频看门狗超时 + 协程总硬超时**（首片 `2.6s` 无首包 / `3.6s` 总硬超时 → 换全新连接抢救重试 1 次，总上限约 `~6s`；后台大片 `3.5s / 8s`），超时立刻强制掐断并无缝降级本地离线语音；
  - 新增 `EdgeHealthTracker` 熔断冷却：单屏降级本地后，下一屏截屏自动恢复试探微软语音；若**连续 2 屏**均超时/失败，自动静默冷却 **2 分钟**直走本地，冷却到期自动探回微软。
- **串行排队合成 + 等待期点句秒响应**：
  - [TtsPlaybackService.kt](android/app/src/main/java/com/liweimin/ttsreader/service/TtsPlaybackService.kt) 给 `DynamicPlaylist` 增加 `synthesisMutex` 严格串行化在线合成，同一时刻最多 1 条微软连接（前半屏刚开口播的同时后台自动接力预合成后半屏），从源头消除 0.3s 内双线并发触发的静默限流；
  - 本屏任意分片降级本地后，剩余分片直接走本地不反复白等；等待合成期间点击其他短句立即打断旧等待直奔目标句。

## [0.7.1] - 2026-12-17

### Fixed & Improved
- **彻底修复短中段文本「最后一句延迟 30 秒才读出或未读出」问题**：
  - [speaker.py](src/tts_reader/speaker.py) 优化分片策略：划词朗读 `<= 240 字` 直接整段单次请求合成（恢复 `v0.6.4` 对中短段落的一次性连贯体验并减少一半 Edge-TTS 连接频次）；长文本与流式分片增加 **55 字防孤儿尾句合并**，避免把最后二三十字拆成单独请求。
  - **收紧 Edge-TTS 超时并同步安卓端主端点退避重试**：显式设置 `connect_timeout=6s`、`receive_timeout=12s`（替代 `edge-tts` 默认 60 秒静默干等），主端点遇到临时 `1013` 限流/超时后间隔 `0.45s` 自动用全新连接重试一次再回退备用节点与本地 SAPI5。
  - 新增每片合成耗时日志（`Edge-TTS chunk #N ready (X chars in Yms)`），便于排查网络抖动。

## [0.7.0] - 2026-12-17

### Added & Improved
- **Windows 端默认升级为离线 `PP-OCRv5_mobile` 高精度识字引擎（零 OpenCV 冗余）**：
  - 新增纯 `ONNX Runtime + NumPy + Pillow` 实现的 [paddle_ocr.py](src/tts_reader/paddle_ocr.py)，彻底根治 Windows 原生 OCR 在中文密集表格/截图中的高频错别字问题；保留 `Windows 原生 OCR` 作为备用选项，失败自动兜底。
  - **按需懒加载 + 5 分钟空闲自动释放内存**：启动常驻时不加载模型（0 MB 额外模型内存）；闲置 5 分钟自动卸载释放约 100+ MB 内存，兼顾全天托盘常驻。
  - **流式「边认边合成边读」流水线**：多核自适应线程（最多 8 线程）+ 整屏先识前 2～3 行即刻推送 Edge-TTS 抢跑播报 + `Speaker` 提前 1～2 段预合成音频，1000+ 字整屏截屏从松手到开口由 6～7 秒缩短至约 1 秒，长文本划词（`Alt+Q`）同步受益。
- **同步 Android `v0.3.7` 智能排版、朗读降噪与段落级翻译**：
  - 新增 [text_formatter.py](src/tts_reader/text_formatter.py)，引入同字号行距步进、局部列边界与加粗标题字重识别，自动重组自然段；划词与截屏统一跳过裸网址、Markdown 符号、分隔线、装饰 Emoji 与 AI 引用上角标（`[1]`、`¹²³`、`。1`），并将列表序号 `1.` / `2.` 自动转为 `1、` / `2、` 消除中文语音读成「一点 / 二点」，同时完整保护 `v0.3.7`、`3.14`、`1.5`、`¥9.9`、`25℃`。
  - [translator.py](src/tts_reader/translator.py) 升级为段落级独立语种判定（`is_english_paragraph` + `translate_mixed_text`），精准翻译纯英文段落并保护中文里的 `SAP`、`QACP`、`agent` 等专业术语。
- **移除卡顿的 Tk/`sv_ttk` 控制面板，升级为「零延迟 Windows 原生托盘右键菜单」**：
  - 移除 `control_panel.py` 与 `sv_ttk` 依赖，在 [tray.py](src/tts_reader/tray.py) 直接提供原生 Win32 右键菜单：一键切换倍速（`0.8x` / `1.0x` / `1.2x` / `1.5x` / `1.8x`）、发音人、识字引擎、语音引擎、英文自动翻译与开机自启，并提供「高级与排障」直达 `config.json`、`app.log`、截图目录与热重载。
- **构建与兼容性加固**：
  - 新增 [prepare_paddle_models.py](scripts/prepare_paddle_models.py) 校验并自动打包固定版本 `PP-OCRv5` 模型，单文件 `tts-reader-uia.exe` 体积精简控制在约 `65 MB`；
  - 修复 `winrt-runtime` 内置旧版 `msvcp140.dll (14.29)` 与 `ONNX Runtime (14.40+)` 的 ABI 冲突（打包剔除旧 DLL、内置现代系统运行库并将 `winrt` 改为按需懒加载）。

## [Android 0.3.7-paddle] - 2026-12-06

### Added & Improved
- **统一版面几何 + 字重 + 轻语义自然段重组引擎（借鉴 `Umi-OCR` 段落解析架构并针对手机阅读强化）**：
  - [OcrTextFormatter.kt](android/app/src/main/java/com/liweimin/ttsreader/core/OcrTextFormatter.kt) 重构为统一多信号综合打分模型：采用**同字号行中心步进（Line Pitch，±22% 字高内独立统计，免疫短尾行框高抖动与顶部小字弹窗干扰）**、**按列/聊天气泡局部右边界的「物理放不下定律」**、**原图文字墨水密度（字重加粗识别）**、居中标题信号及轻语义连续性特征，同时根治「跨行句/短尾词（如“看起来”）被劈断」与「同字号加粗二级小标题与正文首句粘连」；
  - [ImageOcrHelper.kt](android/app/src/paddle/java/com/liweimin/ttsreader/core/ImageOcrHelper.kt) 改用真实墨水水平边界 `inkHorizontalBounds` 消除 unclip 边距偏差，并在单行裁剪图上零依赖计算轻量字重密度（单行 `< 0.3ms`，兼容深浅色模式）；两段式抢跑在达到软行数上限时若正处于跨行句中间，自动顺延 1~2 行至句末/段末落刀，杜绝句中断气；
  - [ReadHighlightAligner.kt](android/app/src/main/java/com/liweimin/ttsreader/core/ReadHighlightAligner.kt) 尊重真实标点，将无标点强切上限放宽至 38 中文字 / 86 英文字符，且超长句兜底切分绝不留下 `< 6` 字孤儿尾巴。
- **1:1 坐标掩码不朗读噪声清洗（借鉴 Legado / NVDA / edge-tts 规范化实践）**：
  - 截屏 OCR 链路自动剥离行内与整行裸网址（`https://` / `http://` / `www.`）、Markdown 符号（`###` / `>` / `**` / `__` / `~~` / `` ` ``）、纯分隔线与表格框线（`---` / `===` / `|---|---|`）、以及 Emoji / 箭头 / 制表框线 / 无序圆点等装饰图标（保留无序列表另起一行分段结构及 `1.`/`2、`/`①` 序号，严格保护 `v0.3.7` / `3.14` / `1.5x` / `100%` / `25℃` / `¥9.9` 等正常正文符号），同时 100% 保持剩余字符屏幕高亮坐标 1:1 对齐。
- **多场景对比评测与验证**：新增 8 大类 25 项综合排版与过滤测试套件（`OcrLayoutComparisonTest`），评测通过率由 `v0.3.6` 的 `11/25 (44%)` 提升至 `v0.3.7` 的 `25/25 (100%)`；APK 体积仅 `46.32 MiB`（零新增模型与依赖）。

## [Android 0.3.6-paddle] - 2026-12-05

### Added & Improved
- **彻底修复英译中“第一句读英文、后面突然变中文”与指哪读哪首句漏翻**：
  - `TextTranslator` 升级为**按段落独立语种判定 + 显式 `sl=en` 精准翻译**（`isEnglishParagraph` + `translateMixedDocument`）：短英文标题（如 `Welcome to Chrome`、`Quick Start`）也能稳定翻译，纯英文缩写（`PDF`/`API`）不乱翻，中英夹杂的中文技术段落保持原生混读不被破坏；
  - `ImageOcrHelper.recognizeBitmapStaged` 升级为**阅读量等效截断单位**（中文 `1.0` / 英文 `0.35`，首段目标 `42` 单位），让英文页第 1 阶段与第 2 阶段都完整按句翻译并无缝衔接。
- **零干扰纯净朗读态 + 暂停极简小齿轮菜单**：
  - 进入朗读态（`SPEAKING`）后**隐藏所有顶部操作提示文字并移除常驻右上角「框选」按钮**，画面仅保留高亮色块；仅在约 1 秒识别/合成过渡期极简提示（无网时明确提示「无网 · 离线语音准备中…」）；
  - 点击高亮句暂停后，顶部居中静默浮现一枚 `40dp` 矢量圆齿轮图标（零文字），轻点展开极简胶囊 **`0.9x | 1.2x | 1.5x | 框选`**：点选倍速自动收起、清旧倍速缓存并**立即从当前暂停句按新原生语速续读**；点「框选」原地切回手动拖框。
- **彻底修复静止/LTPO 屏点击耳片偶发无反应（截屏超时）**：
  - `MediaProjectionScreenCapturer` 接通 `VirtualDisplay` 瞬间于屏幕左上角自动发出 1 次肉眼不可见的 `1×1`（`alpha=1/255`）SurfaceFlinger 合成脉冲（350ms 兜底二次唤醒，截完立刻移除），彻底消除小米/澎湃 OS LTPO 1Hz 静止页等帧超时；
  - `EdgeHandleView` 隐形触控热区放宽至 `28dp × 64dp`（视觉宽度仍为 `12dp × 52dp`）、微滑防误判容差提升至 `14dp`，边缘轻点更跟手。
- **朗读时防暗屏/防锁屏 + 极轻触感反馈 + Edge-TTS 并发预热**：
  - 识别与朗读期间自动开启悬浮窗 `FLAG_KEEP_SCREEN_ON` 保持屏幕常亮不暗屏不锁屏，暂停、切回手动框选或退出后立即释放省电（零额外权限）；
  - 耳片点击、高亮句暂停/继续、上滑退出与齿轮切换接入系统原生 `CLOCK_TICK` 轻震动反馈；
  - OCR 启动瞬间并发预热 Edge-TTS HTTPS 连接池，缩短联网首句起播等待。

## [Android 0.3.5-paddle] - 2026-12-05

### Added & Improved
- **自动 80% 黄金阅读区一键直读 + 右上角「框选」原地切换（合并免开关）**：
  - 轻点贴边小耳片（默认停靠**左侧中间偏下 56% 高度**，贴合左手单手操作，仍可自由拖动吸边）无需手动拖框，自动截取屏幕中间 80% 黄金阅读区（上下各自动留白 10%、左右微留 1.5%，精准避开状态栏、App 返回顶栏与底部输入/导航栏），保留与手动框选一致的细边框和周边半暗灰调遮罩，1 步直接开读；
  - 右上角内置轻巧 **`框选`** 胶囊按钮，需要局部精框时轻点即可停止朗读并**原地切回当前静止截屏的自由拖框模式**（无需重新截屏），设置页零冗余开关。
- **更符合直觉的「点亮句暂停 / 点他句跳读连播」交互**：
  - **轻点正在高亮的当前句** = 立即暂停（保持高亮），再点一下该句 = 从精确毫秒位置无缝继续往下读（无需找空白或抬头找按钮；同时空白处与顶部状态胶囊也保留辅助暂停/继续）；
  - **轻点其他任意未高亮短句**（无论当前在播或暂停）= 立刻跳过去并从该句持续往后连读；**屏幕任意处轻轻往上滑**（方便立刻翻下一屏）、侧滑返回、点置顶耳片或锁屏息屏彻底停止并留在原软件。
- **OCR + 语音合成全链路真提速（两段式流水线抢跑）**：
  - 修复移动 8 核大小核架构下 4 线程落入小核导致反向变慢的问题，回调为大核友好的 `2` 线程默认高性能同步（经真机级模拟器实测避开 `allow_spinning=0` 的 3 倍休眠退化坑）；
  - `PP-OCRv5` 检测最大边长从 `1536` 调优至 **`736`**（计算量大幅下降，识字 `rec` 仍从原始高清截屏裁剪）并取消短行强行补白到 `320px` 的浪费；
  - 新增**两段式全屏流水线 + 后半屏并行预合成**：整屏做 1 次极速 `det`，若超过 6 行则先认前 3~6 行（优先在句末/标题处落刀）立刻发 **52 字超短首片 Edge-TTS** 抢跑开播，同时后台并行认完下半屏并**立即顺序预合成后半屏全部分片进内存缓存**（顺读至后半屏与跳读均 0ms 无缝衔接）；支持下半屏预点击坐标记忆。
- **读句精准度三项升级**：
  - **标题与正文分离**：相邻行字高跳变 ≥ 22% 强制分段换行，消除大标题与正文首句混读；
  - **跨行同句与硬换行判定**：结合整块正文的基准字高、中位行距与满行右边界，短标题/提前留白行自动硬分段，排满无句末标点则顺滑拼成同一句，并保护 `1.5`、`v0.3`、`Mr.` 不误断句；
  - **AI 引用上角标两层过滤**：几何层过滤行末极矮偏上的微型上角标检测框 + 文本层剥离 `[1]`、`[1,2]`、`【3】`、`¹²³`、句中/句尾 `①②` 与紧贴句末标点后的孤立引用数字（如 `。1`），同步维护 1:1 高亮坐标且不误伤正文正常数字与行首序号。

## [Android 0.3.4-paddle] - 2026-12-05

### Added & Improved
- **分区暂停 + 统一「点句单读（指哪读哪）」交互**：
  - 静止高亮跟读态下，**轻点选区外侧（或选区内空白处）** 控制整体连续朗读的暂停/继续；
  - 无论当前处于播放态还是暂停态，**轻点选区内的任意短句** 都会立即高亮并仅单句朗读该句，读完自动停在当前句并保持暂停高亮（不自动往下跳，适合随时回听重点句）；之后轻点外侧继续时，自动从**下一句（`K + 1`）** 接着连续往后读（若正在单读中途点外侧，则无缝升级为连续播放），内置 `8dp` 纵向防误触热区外扩，复用内存音频缓存 0 延迟跳转。
- **1:1 物理像素锁死（消除进出画面抖动）+ 底部上滑直接退出**：
  - 移除浮层 `FLAG_FULLSCREEN` 并在 Android 11+ 配置 `fitInsetsTypes = 0` 与 `LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS`，截屏底图按窗口真实屏幕偏移 1:1 物理像素绘制，彻底消除进入/退出静止截屏时的画面上下抖动与底部双导航栏问题；
  - 静止跟读态下**从底部上滑回桌面 / 呼出多任务 / 窗口失焦**将与轻点置顶耳片、返回手势保持一致，立即停止朗读并彻底退出静止浮层。
- **稳健兜底三件套（息屏清理 / 暂停超时保护 / 无网 0ms 秒切离线）**：
  - 监听 `ACTION_SCREEN_OFF` 息屏广播，锁屏瞬间自动停止播放、关闭静止浮层并回收全屏 `Bitmap`；
  - 暂停停留超过 5 分钟自动清理浮层与内存；
  - 播放前通过 `ConnectivityManager` 瞬时检测网络状态，地铁/电梯/飞行模式等无网环境下 0ms 秒切 Android 本地离线语音，跳过在线端点超时等待。
- **OCR 静默预热与多核自适应提速**：
  - 开启贴边耳片退回桌面 1 秒后，后台静默异步预加载 `PP-OCRv5` 检测与识别模型（首次框选即享 `0 ms` 模型加载热启动）；
  - ONNX Runtime 线程数由固定 `2` 升级为按 CPU 核心数自适应 `(cores / 2).coerceIn(2, 4)`，缩短识字等待时间。

## [Android 0.3.3-paddle] - 2026-12-04

### Added & Improved
- **截屏朗读静止画面 + 短句实时高亮跟读（默认开启，可关闭）**：
  - 框选松手后保持截屏画面静止，复用 PP-OCRv5 CTC 解码时间步与紧贴字高外扩算法，零额外模型推理即可精准对齐跨行及逗号级短句像素区域，采用无下划线的纯柔和圆角色块高亮正在朗读的短句。
  - 接入 Edge-TTS WebSocket 毫秒级 `WordBoundary` 时间边界与事件驱动调度器（零 60fps 轮询、极低耗电），并支持 Android 本地离线 TTS `onRangeStart`、时长权重估算兜底，以及英译中场景下的逐句英文原句联动高亮。
  - 新增设置项「朗读时静止画面并高亮跟读」开关及双配色选择（**清透天青** / **暖琥珀荧光**），自动采样选区深浅底色适配微信浅底与 ChatGPT 暗黑模式。
- **轻点屏幕暂停/继续 + 置顶耳片一键停止**：
  - 静止跟读态下轻点屏幕任意位置即可暂停朗读（保留静止画面与当前短句高亮色块，暂停期间零定时任务耗电），再点一下从精确位置无缝继续；
  - 贴边小耳片在静止跟读态自动置顶并适度提亮，轻点耳片或系统返回手势即可彻底停止并退出静止画面，朗读自然结束也会自动收起。

## [Android 0.3.2-paddle] - 2026-12-03

### Added & Improved
- **锁屏保留耳片 + 原地 1 秒无缝续期**：当 Android 15 / 澎湃 OS 锁屏自动终止 `MediaProjection` 时，`FloatingTriggerService` 撤掉录屏前台态并平滑降级为 `SPECIAL_USE` 前台保活（避免系统 60 秒 app-idle 回收，同时顶栏「屏幕共享中」黑条正常消失且解锁零弹窗）。
- **透明中转授权页（`ProjectionRenewActivity`）**：锁屏后用户主动轻点贴边小耳片时，直接在微信 / ChatGPT 等当前应用上方弹出 1 秒系统「开始」窗（不拉起主界面），确认后自动无缝进入框选。
- **小米适配设置**：设置页「权限与小米适配」新增「后台弹出界面（锁屏后原地续期）」一键跳转入口。

## [Android 0.3.1-paddle] - 2026-12-03

### Changed
- **零干扰贴边小耳片（`EdgeHandleView`）**：取消大圆球、发光光晕、呼吸动画与朗读时弹出机制，改为紧贴屏幕边缘的微弧耳片（视觉探出 `12dp × 52dp`，触控热区 `24dp × 60dp`），并接入 Android 10+ 系统边缘手势豁免（`systemGestureExclusionRects`），防止小米全面屏右滑返回误触。
- **反向存在感配色**：待机未播放时呈克制雾灰蓝（约 62% 不透明度）便于一眼定位；朗读中自动褪色淡化为极淡半透明中性雾灰（约 21% 不透明度），不打扰屏幕阅读。
- **滑轨式上下拖动**：按住小耳片上下拖动时贴边平稳调高度并自动记忆位置，横向拖过阈值可吸附到左侧边缘。
- **仓库与文档整理**：清理旧版 ML Kit 识别源码及历史临时依赖文件 `requirements.tmp.txt`，归档桌面端早期分析文档至 `doc/archive/`，更新双端 `README.md` 与 `HANDOFF.md`，并在 `.gitignore` 增加 `*.jks` / `*.keystore` 密钥防误推规则。

## [Android 0.3.0-paddle] - 2026-12-03

### Added & Changed
- **MediaProjection 按需单帧截屏替代无障碍服务**：彻底移除无障碍服务与小米 10 秒安全倒计时，仅保留「悬浮窗权限」1 项常驻权限；点击「开启朗读耳片」1 秒确认后自动退回桌面，整个会话期间无限次截屏零二次弹窗；空闲时主动断开 `VirtualDisplay` Surface 做到极低耗电，上滑划掉应用即可彻底退出。
- **极简单功能聚焦**：移除选字直读浮层、剪贴板朗读、系统分享接收、下拉快捷磁贴、首页历史记录与手动输入框，专注「框选 PP-OCRv5 离线高精度识字 → 松手自动朗读 → 轻点即停」闭环，保留背景音乐混音、独立音量、Edge-TTS 与本地离线降级及英译中能力。
- **小米适配提示**：在设置页「权限与小米适配」补充关闭系统「屏幕共享防护」解决微信截屏模糊及「音助手」多应用同时播放指引。

## [0.6.4] - 2026-11-23

### Fixed
- **修复中文技术文章夹杂英文专有名词被误翻译成错词问题（如“评测”被读成“体育”）**：
  - 优化文本语言检测算法 `is_mostly_english`：移除“只要包含连续英文短语且字母>=8即判定为英文”的激进规则，强化中文主体保护机制。当文本中汉字占主导地位（如中文文章中包含 `Tabbit Browser`、`General Agent System`、`Visual Studio` 等专有名词）时，直接保留原文由 Edge-TTS 进行自然流畅的中英混读，杜绝误触发翻译导致原文被篡改。
  - 修复 Google 翻译源语言参数陷阱：移除对包含中文文本强制指定 `sl="en"` 的逻辑，统一采用 `sl="auto"` 自动检测，彻底消除模型在英文解码下将中文汉字错位幻觉翻译（如将“评测”误翻成“体育”）的问题。

## [0.6.3] - 2026-11-13

### Fixed
- **修复开机自启动时报 `PermissionError: [Errno 13] Permission denied: 'config.json'` 弹窗崩溃问题**：
  - 根因：Windows 开机通过注册表 `Run` 启动应用时，默认当前工作目录为 `C:\Windows\System32`。原有代码中 `DEFAULT_CONFIG_PATH = Path("config.json")` 使用相对路径，导致程序在开机自启时尝试在系统 `System32` 目录创建或写入 `config.json`，因普通用户无写入权限触发未捕获异常弹窗。
  - 修复：
    - `config.py` 中重构配置路径解析为绝对路径 `(get_app_dir() / "config.json").resolve()`；若程序目录不可写（如受保护目录），平滑降级至 `%LOCALAPPDATA%\tts-reader\config.json`，杜绝任何相对路径指向 `System32` 的风险。
    - `cli.py` 程序入口处增加自动修正当前工作目录机制（`os.chdir(get_app_dir())`），彻底保证后续所有组件运行于正确的程序目录上下文。
- **修复 Windows 11 及版本升级后开机自启动失效问题**：
  - 根因：
    - `autostart.py` 原逻辑仅检查注册表项是否存在，未比对注册路径与当前 exe 路径。当用户下载新版本或移动 exe 位置后，注册表仍指向失效的旧路径，`sync_autostart` 误判“已开启”从而不会更新注册表，导致系统启动时静默失败。
    - Win11 的任务管理器“启动应用”状态记录于 `HKCU\...\StartupApproved\Run`，若此前被系统或用户禁用过，普通注册表 `Run` 项会被 Win11 忽略。
    - 部分办公电脑组策略禁止写入注册表 Run 项，静默抛错导致自启写入失败。
  - 修复：
    - `is_autostart_enabled()` 增加执行目标与路径一致性比对，路径不匹配时由 `sync_autostart()` 自动修正更新为当前运行 exe 的最新路径。
    - 启用自启动时自动清理 Windows 11 `StartupApproved\Run` 中的禁用残留状态。
    - 增加 Windows 用户自启动文件夹（`shell:startup` 快捷方式）双重兜底保障机制：若公司策略禁止修改注册表，自动 fallback 在启动文件夹生成指定工作目录的快捷方式。


## [0.6.2] - 2026-10-13

### Fixed
- **修复微软旧版 Edge-TTS 域名停用导致的 403 报错与机器声回退问题**：
  - 微软于 2026年10月12日~13日关闭了旧版 `speech.platform.bing.com` 合成接口（返回 HTTP 403），导致在线语音失败并自动触发 SAPI5 离线机器音降级。
  - 现已将默认合成端点切换至微软最新域名 `wss://api.msedgeservices.com/tts/cognitiveservices/websocket/v1`（采用 `Ocp-Apim-Subscription-Key` 鉴权），并保留双端点自动容灾重试，彻底恢复“微软晓晓”等超自然神经网络语音。
  - 修复 `edge-tts` 在非英文系统 Locale 下解析服务器 `Date` 响应头可能失败的问题（改用 `email.utils.parsedate_to_datetime`）。

## [0.6.1] - 2026-09-22

### Fixed
- **中英文混合文本（夹杂中文句子）翻译支持**：
  - 优化文本语言检测算法：重构判定规则，只要文本中包含实质性连贯英文内容（如英文从句或词组），即使开头、中间或结尾夹杂有一两句中文说明（如邮件署名、提示语等），也能准确判定并进入翻译链路。
  - 修复源语言自动检测陷阱：当文本中包含中文时，Google 翻译请求中将源语言明确指定为 `en`，避免 Google 因识别出前缀中文而误判整篇为 `zh-CN` 导致原样输出英文的问题；自动实现“翻译英文句子、完好保留中文字句”。
  - 纯中文文本保持 0 延迟秒读：纯中文句子或仅含有孤立术语（如 `用 Python 遇到了一个 Bug`）依然走本地/快速通道直接发声，不产生多余网络开销。

## [0.6.0] - 2026-09-17

### Added
- **Edge-TTS 神经网络语音支持**：接入微软 Edge 神经网络超自然语音合成，默认启用“微软晓晓”（`zh-CN-XiaoxiaoNeural`），彻底告别传统机械音；同时提供云希（阳光解说男声）、云健（影视解说男声）、晓伊（抒情女声）、方言以及高品质美式英语等丰富音色。
- **SAPI5 离线无缝降级**：具备网络容灾机制，若无网络或在线服务短暂不可用，自动平滑切换至本地 Windows SAPI5 语音引擎发声，保障基础可用性。
- **开机自动启动**：新增开机自启选项（注册于 `HKCU\Software\Microsoft\Windows\CurrentVersion\Run`），默认随系统静默常驻托盘，支持在设置面板中一键开启/关闭。
- **高清晰度专属图标与任务栏标识**：设计并嵌入了高分辨率专属发音波形图标（包含 256x256、128x128、64x64、48x48、32x32、16x16 多尺寸），托盘与设置窗口均换上全新视觉，并通过 `SetCurrentProcessExplicitAppUserModelID` 确保在 Windows 任务栏中正确聚合与高精度呈现。

### Changed
- **控制面板体验升级**：
  - 语音设置卡片新增“语音引擎”选项（Edge 神经网络 / Windows 系统语音）。
  - 新增“Edge 声音风格”下拉选单，清晰标注各声音的名字与特色（如温柔亲切、阳光活泼等），方便用户快速直观切换。
  - 新增“开机自动启动”复选框。
  - 系统托盘菜单全面汉化，支持双击托盘图标快捷打开控制面板。

### Fixed
- **中文截图 OCR 逐字停顿朗读问题**：针对 Windows 原生 OCR 识别中文汉字时在每字间硬编码插入空格导致 TTS 变成“逐字蹦字”朗读的现象，增加智能汉字与标点去空格及折行自然拼接算法，恢复行云流水般的流畅朗读。
- **英文截图 OCR 翻译稳定性提升**：翻译服务采用更具容错性的 POST 链路，并追加 MyMemory 双通道备选容灾；优化语言检测容差，消除 OCR 零星杂字符引起的英文误识别与漏翻。

## [0.5.1] - 2026-04-02

### Fixed
- Fixed screenshot selection cropping on Windows systems with display scaling enabled by mapping overlay coordinates to the captured image's physical pixel space.
- Enabled DPI awareness at process startup so screenshot save/OCR coordinates stay aligned more reliably across scaled displays.

## [0.5.0] - 2026-03-25

### Added
- Added a dedicated screenshot save flow with default hotkey `Alt+E`.
- Added config field `save_screenshot_hotkey` for customizing the screenshot save hotkey.
- Added config field `screenshot_save_dir` for customizing where captured PNG files are stored.
- Saving a screenshot now writes the absolute file path to the clipboard for easy sharing.

### Changed
- The screenshot save feature now defaults to the Desktop folder and is configurable in the settings panel.
- The settings panel now exposes screenshot save hotkey and save directory controls.
- The UIA EXE build script now uses the lightweight `.spec` path again, avoiding accidental bundling of deprecated OCR dependencies.

### Fixed
- Fixed a regression in the screenshot OCR flow where `capture_ms` could raise `NameError` and break screenshot reading.
- Fixed screenshot cancellation handling by aligning the overlay result states across the app.

## [0.4.0] - 2026-03-02

### Added
- **Auto Translation**: Added a lightweight, key-less network translation mechanism to automatically translate selected English text (or OCR results) to Chinese before reading it aloud.
- Added language detection filter to bypass translation for purely Chinese text selections naturally, preserving zero latency.
- Added a new configuration toggle `enable_auto_translation` which is exposed on the settings panel.

### Changed
- Increased the default height of the UI control panel window so that settings at the bottom are not obscured.

## [0.3.7] - 2026-02-27

### Changed
- **Packaging Stability**: Reverted overly aggressive Python standard library exclusions that were causing PyInstaller `zipfile`/`urllib` hook missing module exceptions at startup.
- **Packaging**: Applied safe PyInstaller excludes (abandoned `numpy`) and deployed UPX binary compression. The single executable size plummeted from the initial ~100MB to an ultimate ~16MB.

## [0.3.0] - 2026-02-27

### Added
- Added a custom Tkinter transparent full-screen overlay for instant mouse-drag area selection.
- Added a subtle "ding" notification sound immediately upon screen capture release.

### Changed
- **Major**: Replaced `rapidocr-onnxruntime` with native `Windows.Media.Ocr` API via `winrt`. OCR is now instantaneously executed directly by the OS.
- **Major**: Executable packaging size was drastically reduced from ~60MB-100MB to ~20MB by stripping heavy ML model dependencies.
- Screen capturing entirely bypasses the system clipboard now, resolving previous data pollution and improving privacy and performance.

## [0.2.1] - 2026-02-27

### Changed
- Modernized the control panel UI with the `sv_ttk` Fluent Design dark theme.
- Grouped settings into logically separated cards with localized Chinese labels.
- Fixed UI layout to ensure action buttons are always visible at the bottom.

## [0.2.0] - 2026-02-26

### Added
- Screenshot OCR reading flow with default hotkey `Alt+R`.
- Tray shortcut `Screenshot OCR`.
- Config field `screenshot_hotkey` with conflict validation.
- Request preemption for screenshot OCR: stale screenshot requests are aborted when a newer request arrives.

### Changed
- Settings UI now supports independent text and screenshot hotkeys.
- Build/release scripts now bundle `rapidocr-onnxruntime` for screenshot OCR.
- Hotkey callback dispatch is now asynchronous to avoid blocking subsequent triggers.
- Speech interruption logic was hardened to reliably stop current playback before new playback.
- Logging policy now keeps only recent logs (`app.log` and `app.log.1`).

## [0.1.0] - 2026-02-26

### Added
- Global hotkey reading flow with default `Alt+Q`.
- System tray app with `Read Again`, `Settings`, `Logs`, and `Exit`.
- Settings UI for hotkey, copy/timing, TTS rate/voice, and no-text behavior.
- Hotkey conflict detection in Settings (warns when occupied by system/other apps).
- Logs UI with refresh and one-click copy.
- Build scripts for normal and UIA-enhanced EXE.

### Changed
- Text capture pipeline now prefers UI Automation and falls back to clipboard chain (`WM_COPY`, `Ctrl+C`, `Ctrl+Insert`) with retries.
- Speech engine supports preemption: a new hotkey request interrupts current playback.
- Config updates are hot-reloaded by the running app.

### Known Issues
- Some complex web pages may still occasionally return no selected text due to control implementation details.
- A small capture delay can occur in fallback paths when first attempt misses.
