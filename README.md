# TTS Reader / AI朗读（Windows & Android）

跨平台极简朗读工具，专为阅读 **ChatGPT / Gemini / 微信 / 网页 / 文档** 时“边看边听、不打断背景音乐”打造，同时提供 **Windows 桌面版** 与 **Android 原生极简版**。

- 完整版本更新历史见 [CHANGELOG.md](CHANGELOG.md)
- 跨电脑开发与 AI Agent 交接指南见 [HANDOFF.md](HANDOFF.md)

---

## 项目目录地图

```text
tts/
├── src/                  # Windows 桌面版源码（Python）
├── tests/                # Windows 桌面版单元测试
├── scripts/              # Windows 打包与冒烟测试脚本
├── android/              # Android 原生极简客户端（Kotlin + Compose + PP-OCRv5）
├── .github/workflows/    # GitHub Actions 自动构建（Windows EXE / Android ARM64 APK）
├── doc/archive/          # 早期桌面端性能与体积优化历史归档文档（仅供参考）
├── CHANGELOG.md          # 双端版本变更记录
└── HANDOFF.md            # 跨设备开发 / AI 接手交接手册
```

---

## Android 原生极简版（`v0.3.10-paddle`）

面向手机阅读场景（尤其是小米 HyperOS / MIUI）打造的轻量单功能版本，详细说明与构建方式见 [`android/README.md`](android/README.md)。

### 核心亮点
- **彻底告别无障碍服务与 10 秒倒计时**：采用按次会话的 `MediaProjection` 按需单帧截屏，**常驻权限仅需「悬浮窗权限」1 项**（无需无障碍、无需通知权限、无需后台自启动）。
  - 打开 App 点「开启朗读耳片」→ 系统弹窗点一下「开始」（约 1 秒）即启用并自动退回桌面；
  - 开启期间**连续无限次框选零二次弹窗**，空闲时自动断开画面流、几乎零额外耗电；
  - **锁屏后耳片安静留存 + 原地 1 秒续期**：锁屏导致系统切断屏幕共享时，耳片仍安静留在边缘且不主动弹窗；解锁后在微信 / ChatGPT 内主动轻点耳片即可原地弹出 1 秒确认窗，点「开始」立刻无缝进入框选；
  - 用完直接点「关闭朗读耳片」或上滑划掉应用即可彻底退出。
- **一键自动 80% 截屏直读 + 零干扰纯净朗读态 + 暂停小齿轮控制**：
  - 轻点耳片（默认停靠**左侧中间偏下**，贴合左手单手操作，可自由拖动吸边）无需手动拖框，自动截取屏幕中间 80% 黄金阅读区（上下各留白 10%，静止/LTPO 屏内建 SurfaceFlinger 合成脉冲秒出帧）；
  - 朗读中**隐藏所有顶部文字与常驻按钮**，仅保留高亮色块并开启**防暗屏/防锁屏**；**点正在高亮的当前句**立即暂停并释放防锁屏，顶部居中浮现一枚矢量圆齿轮，点开展开 **`0.9x | 1.2x | 1.5x | 框选`**（切倍速立刻按新原生语速续读，点「框选」原地切回手动拖框）；
  - **点其他任意短句**立刻跳过去从该句连续往后读；**屏幕内轻往上滑（留在原软件方便翻页）、侧滑返回、轻点置顶耳片或锁屏息屏**均可立即停止并干净退出，读完自动收起。
- **PP-OCRv5_mobile 两段式极速离线识字 + 智能排版与噪声净化**：后台静默预热 + 2 大核线程 + `736` 检测优化 + 句末安全两段式流水线抢跑；借鉴 `Umi-OCR` 段落解析思路融合「同字号行中心步进 + 列/气泡右边界物理放不下定律 + 原图加粗字重」，精准合并跨行长句并分离同字号加粗标题；自动跳过裸网址、Markdown 符号、分隔线、Emoji/装饰图标与 AI 上角标且保持 1:1 高亮坐标对齐，并支持段落级中英精准翻译。
- **背景音乐混音 + 微软超自然语音（无网秒切离线）**：默认与网易云 / QQ 音乐同时播放且支持独立朗读音量；内置晓晓、云希等 10 款 Edge 神经网络语音，无网环境 0ms 秒切本地离线语音，并支持智能英译中。

### 小米手机（HyperOS / MIUI）使用提示
1. 首次使用仅需按引导开启 **悬浮窗权限**；
2. 如在**微信**里截屏画面变模糊，去小米 **设置 → 搜索「屏幕共享防护」（电诈防护）→ 关闭**即可恢复清晰；
3. 建议在小米 **设置 → 声音与触感 → 音助手** 中开启 **「多应用媒体音同时播放」**，与混音模式配合更稳。

### 获取 / 构建 Android APK
- 推送代码到 `main` 后由 [`.github/workflows/android-apk.yml`](.github/workflows/android-apk.yml) 自动编译 ARM64 APK（约 `46 MB`）。
- 本地构建命令（JDK 17 + Gradle 8.9 + Android SDK 35，在 `android/` 目录下执行）：

```bash
gradle testDebugUnitTest assembleRelease -PabiFilter=arm64 --no-daemon
```

---

## Windows 桌面版（`v0.8.1`）

Win10 / Win11 轻量常驻托盘工具，单文件离线部署（UPX 发布包约 `58 MB`），支持全局热键极速朗读与截屏高亮跟读。

### 核心能力
- **截屏静止高亮跟读 + 点哪读哪（`Alt+R`，默认开启，可托盘关闭）**：
  - 手动拖框松手后原地保持 1:1 清晰静止画面（框外微暗、框内原画清晰、零遮挡按钮），实时柔和圆角高亮当前朗读短句（播放态天青色 / 暂停态琥珀色）；
  - **左键点当前亮句 / `Space`**：原地暂停/毫秒级继续；**左键点任意其他句**：立刻跳过去连续往后读；**`←` / `→`**：跳上/下一句；**左键点框外暗区 / 右键 / `Esc` / 滚轮 / 读完自动**：瞬间退出并停读。
- **离线高精度截屏识字 + 流式秒开口**：默认内置 `PP-OCRv5_mobile`（ONNX Runtime，零 OpenCV 冗余），大幅消除中文表格/小字错别字；句末安全流式「边认边合成边读」让整屏千字截图松手约 1 秒开口；**按需懒加载 + 5 分钟空闲自动释放内存**，全天挂托盘依然轻量；同时保留 Windows 原生 OCR 备用兜底。
- **划词朗读（`Alt+Q`）+ 全局 `Esc` 秒停**：任意应用选中文本即刻朗读（UIA 优先 + 剪贴板兜底）；**任何模式下朗读中途按一下 `Esc` 立即停止朗读**（零额外内存、不吞其他软件 `Esc`）。
- **智能排版与听觉降噪**：同步 Android `v0.3.7` 段落重组与清洗引擎，自动跳过裸网址、Markdown 符号、表格分隔线、装饰 Emoji 与 AI 上角标（`[1]` 等），并将列表序号 `1.` / `2.` 自动转为 `1、` / `2、` 避免念成「一点 / 二点」，同时完整保护小数、金额与版本号。
- **截图保存（`Alt+E`）**：框选保存 PNG 到指定目录，并自动把绝对路径写入剪贴板。
- **Edge 神经网络语音 + 离线降级**：默认微软晓晓等超自然语音，接入 `WordBoundary` 毫秒级时间轴与严格首包/总硬超时（超时换全新连接重试 1 次，失败平滑降级本地 SAPI5）。
- **段落级智能英译中**：纯中文或中文夹杂 `SAP`/`QACP`/`agent` 等术语 0 延迟直读，英文段落自动免 Key 翻译为中文朗读。
- **零延迟原生托盘右键菜单**：彻底告别卡顿设置窗口，右键托盘直接秒切倍速（`0.8x / 1.0x / 1.2x / 1.5x / 1.8x`）、发音人、识字/语音引擎、截屏高亮跟读开关、自动翻译、开机自启与「停止朗读 (`Esc`)」；高级排障支持一键打开 `config.json`、`app.log` 与截图目录。

### 下载 EXE（GitHub Releases）
- 稳定版前往 Releases 下载：`https://github.com/liweimin/tts_tool/releases`
- 推荐下载资产：`tts-reader-uia.exe`（单文件绿色版，内置离线 PP-OCRv5 与 UI Automation 增强）

### 本地运行（源码）

```powershell
python -m venv .venv
.venv\Scripts\Activate.ps1
pip install -r requirements.txt
python scripts\prepare_paddle_models.py
python src\main.py
```

如需启用 UIA 增强取词：

```powershell
pip install uiautomation
```

### 配置项示例（`config.json`）

首次运行会自动生成 `config.json`（参考 `config.example.json`）：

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

### 打包、测试与日志

```powershell
# 打包 UIA 增强版 EXE（产物：dist\tts-reader-uia.exe）
.\scripts\build_exe_uia.ps1

# 冒烟测试
.\scripts\smoke_test.ps1

# 查看最近滚动日志（%LOCALAPPDATA%\tts-reader\logs\app.log）
.\scripts\show_logs.ps1
```

### 自动发布（GitHub Actions）
- 推送 `v*` 标签后自动触发：
  - [`.github/workflows/release.yml`](.github/workflows/release.yml)：构建并上传 `tts-reader-uia.exe` 与 `SHA256SUMS.txt`；
  - [`.github/workflows/android-apk.yml`](.github/workflows/android-apk.yml)：构建并附带 `tts-reader-android.apk` 与校验文件。
