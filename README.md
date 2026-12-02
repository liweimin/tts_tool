# TTS Reader (Windows & Android)

Win10/Win11 桌面常驻工具，现已同步提供 **Android 原生版（位于 [`android/`](android/README.md)）**。

> **Android 版亮点（v0.2.1，约 25 MB 纯 64 位）**：支持与网易云 / QQ 音乐等后台音频**同时播放**（不中断音乐、独立调节朗读音量）；边缘半隐身悬浮球**轻点读剪贴板、长按 0.4 秒原地局部框选截屏离线 OCR 识字朗读**（不写相册、零录屏弹窗）；支持划词「AI朗读」、Markdown 朗读清洗、微软 Edge 超自然语音与本地离线降级。详见 [`android/README.md`](android/README.md)，推送代码后由 [`.github/workflows/android-apk.yml`](.github/workflows/android-apk.yml) 自动编译出 APK。

---

## Windows 桌面版介绍

在任意应用里选中文本后按快捷键（默认 `Alt+Q`）即可朗读。
再次选中文本并触发快捷键时，会立即打断当前朗读并播放新文本。
也支持截图 OCR 朗读（默认 `Alt+R`），截图内容全程走内存链路，不占用系统剪贴板。
也支持截图保存（默认 `Alt+E`），截图会保存为 PNG 到指定目录，并把图片绝对路径写入系统剪贴板，方便直接粘贴给别人。

## 下载 EXE（Release）

- 稳定版本从 GitHub Releases 下载：
  - `https://github.com/liweimin/tts_tool/releases`
- `v0.6.4` 推荐下载资产：`tts-reader-uia.exe`

## v0.6.4 修复（中文技术文章夹杂英文专有名词误翻译问题）
- **修复中文夹杂英文专有名词被误翻译错乱问题（如“评测”读成“体育”）**：重构语言检测规则，避免中文技术文章因包含 `Tabbit Browser`、`General Agent System`、`Visual Studio` 等连贯英文专有名词而误触发翻译；移除源语言强制声明 `sl="en"`，确保中文直接交由 Edge-TTS 自然混读，不再被模型幻觉篡改。

## v0.6.3 修复（开机自启权限与跨设备自启兼容性修复）
- **修复开机自启报 `Permission denied: 'config.json'` 致命弹窗**：Windows 开机以 `System32` 为工作目录拉起应用时，相对路径导致在系统目录写入配置文件失败。现已全面升级为绝对路径解析，并在进程启动最前端校正工作目录，杜绝系统目录写入冲突。
- **修复 Windows 11 及升级后自启动失效**：加入注册表命令与当前路径精确一致性校验，换目录或升级版本时自启项自动更新；重置 Win11 `StartupApproved` 禁用标记，并加入 Windows 自启动文件夹快捷方式兜底机制，保障企业环境与限制策略下的自启可靠性。

## v0.6.2 修复（微软 Edge 语音新接口适配）
- **恢复微软晓晓超自然语音（修复 403 降级机器音问题）**：针对 2026年10月12日~13日微软停用旧版 `speech.platform.bing.com` 接口导致的 `403` 报错，已热迁移至微软最新 `api.msedgeservices.com` 语音合成端点，并加固跨语言环境下的时间校准解析。

## v0.6.1 修复（中英文混合翻译增强）
- **中英混合翻译支持**：解决了文本中只要夹杂一句中文说明（如邮件署名、提示语等）就导致整段英文不被翻译的问题。自动翻译英文部分，并完整保留已有的中文字句。
- **纯中文 0 延迟保真**：纯中文或仅包含孤立术语（如 `Python`、`Bug`）的内容依然保持 0 延迟直接秒读，不产生网络开销。

## v0.6.0 新增（Edge 神经网络语音与开机自启大版本）
- **Edge 神经网络语音**：接入微软超自然神经网络语音引擎，默认采用高拟真女声“微软晓晓”，告别机械电音；同时支持云希（解说男声）、云健、晓伊、方言与美音等数十种高质量声音，并配有风格与场景特色说明。
- **离线无缝平滑降级**：具备智能容灾能力，无网络或网络波动时自动透明降级为系统本地 SAPI5 离线发音，保证 100% 可用。
- **开机自动启动**：支持开机静默启动并在托盘常驻，默认开启，可随时在控制面板一键开关。
- **中文截图 OCR 逐字卡顿修复**：彻底消除 Windows OCR 识别中文在字符间注入多余空格引起的断续单字朗读问题，朗读连贯自然。
- **英文截图 OCR 翻译稳定性加固**：网络翻译升级为高抗限流协议并接入 MyMemory 双通道备用，优化 OCR 杂字符容差，避免漏翻。
- **专属高分图标与任务栏标识**：托盘与设置面板全部换上专属高分图标，并通过 Windows AppUserModelID 保证任务栏独立图标清晰呈现。

## v0.5.1 修复
- **截图保存裁剪修复**：修复了在 Windows 显示缩放开启时，框选完整但保存结果缺失右侧或下侧区域的问题。
- **DPI 感知增强**：进程启动时启用 DPI 感知，提升截图保存与截图 OCR 在缩放显示器上的坐标一致性。

## v0.5.0 新增（截图保存版本）
- **截图保存**：新增独立截图保存链路，默认热键 `Alt+E`。框选后会将图片保存为 PNG 到指定目录。
- **路径直贴**：截图保存成功后，程序会把图片绝对路径写入系统剪贴板，方便直接粘贴给别人。
- **设置扩展**：控制面板新增截图保存热键与保存目录配置。
- **轻量打包修正**：UIA 打包脚本恢复为轻量 `.spec` 构建路径，避免误把旧 OCR 依赖打进 EXE。

## v0.4.0 新增（中英互译版本）
- **自动翻译**：引入了免 Key 的网络翻译机制。现在划选英文段落或截图截取大量英文内容后，工具会自动将英文翻译成流利的中文并进行朗读。
- **智能拦截**：极速语言检测器能精准识别纯中文内容，保证原生中文在取词时依旧 0 延迟即刻发声，不受翻译引擎阻塞。
- **设置扩展**：控制面板由于选项增多，默认尺寸得到了调整增大，并且内嵌了自动翻译开关。

## v0.3.7 新增 (极限瘦身版)
- **体积压缩**：将 PyInstaller 打包环境做了极限精简，并且应用了核心组件的 UPX 无损压缩技术。单体免安装包最终大小暴跌至 **约16MB**。
- 解决了一些可能存在的进程残留依赖问题。

## v0.3.0 新增（核心重构大版本）

- **极致轻量化**：移除了内置的 AI 模型库（`rapidocr` 与 `numpy`），直接调用 Windows 10/11 底层原生 OCR 接口。安装包体积从近百兆暴跌至 **约 20MB**。
- **全速秒出声**：抛弃了笨重的系统截图框。自研纯净内存级屏摄蒙层。按下快捷键后，彻底告别几秒钟的停顿感，鼠标送开瞬间立即发声。
- **剪贴板保护**：全新的截图读取逻辑全程在内存流转，不再写入和占用你的系统剪贴板（不再干扰 `Win+V` 的历史记录）。
- **微交互体验**：框选完毕后增加了一次清脆的“叮”提示音效，增强感知。

## v0.2.1 新增

- 全新现代化的 Fluent Design 控制面板 UI（基于 `sv_ttk`）。
- 控制面板的设置项更加清晰易懂，进行了卡片化的中文排版。

## v0.2.0 新增

- 新增截图 OCR 朗读（默认 `Alt+R`，支持设置页修改）
- 新增托盘 `Screenshot OCR` 菜单
- 朗读抢占更稳定：新触发会中断当前朗读，并优先执行最新请求
- 日志滚动保留优化：仅保留最近 `app.log` + `app.log.1`

## 支持范围

- 已按通用链路覆盖：Chrome/Edge、Word、PDF（可复制文本）、VSCode 等
- 取词策略：
  - 优先 `UI Automation`（若已安装 `uiautomation`）
  - 失败后自动退化到剪贴板复制链路（`WM_COPY` / `Ctrl+C` / `Ctrl+Insert`，并尽量恢复原剪贴板）
- 截图朗读策略（`v0.3.0` 重构）：
  - 调用程序自绘的全屏极速透明遮罩，取代笨重缓慢的系统自带截图。
  - 获取的选区图像直接在内存中转化为二进制缓冲区，通过 `winrt` 底层接口传给 `Windows.Media.Ocr`。
  - 全程不再读写剪贴板，彻底保护用户原始数据和隐私，实现几毫秒级的截图到发声转换。

如需额外启用 UIA 取词能力：

```powershell
pip install uiautomation
```

## 快速启动

```powershell
python -m venv .venv
.venv\Scripts\Activate.ps1
pip install -r requirements.txt
python src\main.py
```

首次运行会自动生成 `config.json`（也可参考 `config.example.json` 手动创建）。

## 配置项

`config.json` 示例：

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

- `hotkey`: 全局快捷键（默认 `alt+q`）
- `screenshot_hotkey`: 截图朗读快捷键（默认 `alt+r`）
- `save_screenshot_hotkey`: 截图保存快捷键（默认 `alt+e`）
- `screenshot_save_dir`: 截图保存目录，默认桌面
- `copy_delay_ms`: 复制兜底等待时长
- `copy_retry_count`: 复制链路重试次数（建议 2）
- `max_chars`: 单次朗读最大字符数
- `tts_rate`: 语速
- `tts_voice_contains`: 本地 SAPI5 按关键词匹配语音（可留空）
- `skip_if_no_text`: `false` 时取词失败会语音提示“未获取到选中文本”
- `enable_auto_translation`: 是否开启智能转译。截取大段英文时，自动网络翻译为中文朗读
- `tts_engine`: 发音引擎，可选 `"edge"` (推荐) 或 `"sapi5"`
- `edge_voice`: 微软 Edge 神经网络声音 ID（默认 `"zh-CN-XiaoxiaoNeural"`）
- `autostart`: 是否开机自动启动并在系统托盘常驻（默认 `true`）

## 控制面板

- 托盘菜单支持中文，包含 `朗读选中文本 (Alt+Q)`、`截图 OCR 朗读 (Alt+R)`、`系统设置`、`运行日志`、`退出`，双击托盘图标可直达设置。
- `系统设置` 可修改热键、发音引擎、音色风格、开机自启等并即时生效。
- `系统设置` 可配置截图保存快捷键和保存目录。
- 保存热键时会检查是否和系统/其他软件冲突，冲突会弹窗提示
- `Logs` 页可直接复制日志文本，便于反馈问题

## 打包 EXE

```powershell
pip install pyinstaller
pyinstaller --noconfirm --onefile --windowed --name tts-reader src\main.py
```

产物在 `dist\tts-reader.exe`。

或直接执行：

```powershell
.\scripts\build_exe.ps1
```

打包内置 UI Automation 增强版（更适合 VSCode/浏览器等复杂控件）：

```powershell
.\scripts\build_exe_uia.ps1
```

产物在 `dist\tts-reader-uia.exe`。

如果你在 VSCode / Chrome 里偶发“按了热键没声音”，优先使用 `tts-reader-uia.exe`。

## 冒烟测试

```powershell
.\scripts\smoke_test.ps1
```

## 日志位置

运行 EXE 后，日志固定写入：

`%LOCALAPPDATA%\tts-reader\logs\app.log`

例如：

`C:\Users\<用户名>\AppData\Local\tts-reader\logs\app.log`

查看最近日志：

```powershell
.\scripts\show_logs.ps1
```

日志文件已改为仅保留最近滚动日志（`app.log` + `app.log.1`）。

## 版本发布

- 当前版本：`v0.5.1`
- 仓库内置 GitHub Actions 发布流：推送 `v*` tag 后会自动构建并上传以下 Release 资产：
  - `tts-reader-uia.exe`
  - `SHA256SUMS.txt`

## 注意事项

- 某些高权限窗口（管理员权限）可能无法被普通权限进程读取选区。
- PDF 若是扫描图片不可复制文本，需要额外 OCR 才能完整支持。
- 若使用 `Alt+Q` 偶发取词失败，建议改成 `Ctrl+Alt+Q`。
- 在复杂网页（自定义前端控件）里，偶发会出现“未获取到选中文本”；当前已做 UIA + 剪贴板兜底与重试，若仍复现请在 `Logs` 页面复制日志反馈。
