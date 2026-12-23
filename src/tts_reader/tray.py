"""Zero-lag native Windows system tray menu for TTS Reader.

Replaces the heavy Tkinter/sv_ttk control panel with instant native Win32
right-click menus for daily settings (speed, voice, OCR/TTS engine, auto-translate,
autostart) plus direct links to config.json, app.log, and screenshot folder.
"""

from __future__ import annotations

from dataclasses import replace
from pathlib import Path
import sys
import threading
from typing import Callable

from PIL import Image, ImageDraw
import pystray

from .config import AppConfig


SPEED_PRESETS: list[tuple[int, str]] = [
    (144, "0.8x (偏慢)"),
    (180, "1.0x (标准)"),
    (216, "1.2x (稍快)"),
    (270, "1.5x (快速)"),
    (324, "1.8x (极速)"),
]

VOICE_PRESETS: list[tuple[str, str]] = [
    ("zh-CN-XiaoxiaoNeural", "晓晓 (自然亲切女声 / 推荐)"),
    ("zh-CN-YunxiNeural", "云希 (磁性解说男声 / 推荐)"),
    ("zh-CN-YunjianNeural", "云健 (稳重大气男声)"),
    ("zh-CN-XiaoyiNeural", "晓伊 (温柔抒情女声)"),
    ("zh-CN-liaoning-XiaobeiNeural", "小北 (东北话女声)"),
    ("zh-TW-HsiaoChenNeural", "晓臻 (台湾女声)"),
    ("zh-HK-HiuMaanNeural", "晓曼 (粤语女声)"),
    ("en-US-JennyNeural", "Jenny (美式英语女声)"),
    ("en-US-GuyNeural", "Guy (美式英语男声)"),
]

OCR_ENGINE_PRESETS: list[tuple[str, str]] = [
    ("paddle", "PP-OCRv5 高精度 AI (离线推荐)"),
    ("windows", "Windows 系统原生 (极速备用)"),
]

TTS_ENGINE_PRESETS: list[tuple[str, str]] = [
    ("edge", "Edge 神经网络语音 (在线推荐)"),
    ("sapi5", "Windows 本地语音 (SAPI5 离线)"),
]


def _closest_speed_preset(rate: int) -> int:
    return min((preset_rate for preset_rate, _ in SPEED_PRESETS), key=lambda r: abs(r - rate))


def _speed_summary_label(rate: int) -> str:
    mult = round(rate / 180.0, 2)
    text = f"{mult:.2f}".rstrip("0").rstrip(".")
    if "." not in text:
        text += ".0"
    return f"语速 ({text}x)"


class TrayIcon:
    def __init__(
        self,
        get_config: Callable[[], AppConfig],
        on_update_config: Callable[[AppConfig], tuple[bool, str]],
        on_replay: Callable[[], None],
        on_read_screenshot: Callable[[], None],
        on_open_config: Callable[[], None],
        on_reload_config: Callable[[], None],
        on_open_logs: Callable[[], None],
        on_open_screenshot_dir: Callable[[], None],
        on_exit: Callable[[], None],
        on_stop_speech: Callable[[], None] | None = None,
    ) -> None:
        self._get_config = get_config
        self._on_update_config = on_update_config
        self._on_replay = on_replay
        self._on_stop_speech = on_stop_speech
        self._on_read_screenshot = on_read_screenshot
        self._on_open_config = on_open_config
        self._on_reload_config = on_reload_config
        self._on_open_logs = on_open_logs
        self._on_open_screenshot_dir = on_open_screenshot_dir
        self._on_exit = on_exit
        self._icon: pystray.Icon | None = None
        self._thread: threading.Thread | None = None

    def start(self) -> None:
        if self._thread and self._thread.is_alive():
            return
        self._thread = threading.Thread(target=self._run, name="tray-icon", daemon=True)
        self._thread.start()

    def stop(self) -> None:
        if self._icon is not None:
            self._icon.stop()
        if self._thread and self._thread.is_alive():
            self._thread.join(timeout=2.0)

    def refresh_menu(self) -> None:
        icon = self._icon
        if icon is not None:
            try:
                icon.update_menu()
            except Exception:
                pass

    def _mutate_config(self, **changes: object) -> None:
        current = self._get_config()
        updated = replace(current, **changes)
        self._on_update_config(updated)
        self.refresh_menu()

    def _build_menu(self) -> pystray.Menu:
        def _make_speed_item(rate_value: int, label: str) -> pystray.MenuItem:
            def _on_click(_icon: pystray.Icon, _item: pystray.MenuItem) -> None:
                self._mutate_config(tts_rate=rate_value)

            def _is_checked(_item: pystray.MenuItem) -> bool:
                return _closest_speed_preset(self._get_config().tts_rate) == rate_value

            return pystray.MenuItem(label, _on_click, checked=_is_checked, radio=True)

        def _make_voice_item(voice_id: str, label: str) -> pystray.MenuItem:
            def _on_click(_icon: pystray.Icon, _item: pystray.MenuItem) -> None:
                self._mutate_config(edge_voice=voice_id)

            def _is_checked(_item: pystray.MenuItem) -> bool:
                return self._get_config().edge_voice.strip().lower() == voice_id.lower()

            return pystray.MenuItem(label, _on_click, checked=_is_checked, radio=True)

        def _make_ocr_item(engine_id: str, label: str) -> pystray.MenuItem:
            def _on_click(_icon: pystray.Icon, _item: pystray.MenuItem) -> None:
                self._mutate_config(ocr_engine=engine_id)

            def _is_checked(_item: pystray.MenuItem) -> bool:
                return self._get_config().ocr_engine.strip().lower() == engine_id

            return pystray.MenuItem(label, _on_click, checked=_is_checked, radio=True)

        def _make_tts_engine_item(engine_id: str, label: str) -> pystray.MenuItem:
            def _on_click(_icon: pystray.Icon, _item: pystray.MenuItem) -> None:
                self._mutate_config(tts_engine=engine_id)

            def _is_checked(_item: pystray.MenuItem) -> bool:
                return self._get_config().tts_engine.strip().lower() == engine_id

            return pystray.MenuItem(label, _on_click, checked=_is_checked, radio=True)

        speed_menu = pystray.Menu(*[_make_speed_item(r, lbl) for r, lbl in SPEED_PRESETS])
        voice_menu = pystray.Menu(*[_make_voice_item(v, lbl) for v, lbl in VOICE_PRESETS])
        ocr_menu = pystray.Menu(*[_make_ocr_item(e, lbl) for e, lbl in OCR_ENGINE_PRESETS])
        tts_engine_menu = pystray.Menu(*[_make_tts_engine_item(e, lbl) for e, lbl in TTS_ENGINE_PRESETS])

        advanced_menu = pystray.Menu(
            pystray.MenuItem("打开配置文件 (config.json)", lambda _icon, _item: self._on_open_config()),
            pystray.MenuItem("重新加载配置", lambda _icon, _item: self._on_reload_config()),
            pystray.Menu.SEPARATOR,
            pystray.MenuItem("打开运行日志 (app.log)", lambda _icon, _item: self._on_open_logs()),
            pystray.MenuItem("打开截图保存目录", lambda _icon, _item: self._on_open_screenshot_dir()),
        )

        return pystray.Menu(
            pystray.MenuItem(
                lambda _item: f"重读上次内容 ({self._get_config().hotkey.upper()} 划词)",
                lambda _icon, _item: self._on_replay(),
            ),
            pystray.MenuItem(
                lambda _item: f"截图识字朗读 ({self._get_config().screenshot_hotkey.upper()})",
                lambda _icon, _item: self._on_read_screenshot(),
            ),
            pystray.MenuItem(
                "停止朗读 (Esc)",
                lambda _icon, _item: self._on_stop_speech() if self._on_stop_speech else None,
            ),
            pystray.Menu.SEPARATOR,
            pystray.MenuItem(lambda _item: _speed_summary_label(self._get_config().tts_rate), speed_menu),
            pystray.MenuItem("发音人 (Edge)", voice_menu),
            pystray.MenuItem("识字引擎 (OCR)", ocr_menu),
            pystray.MenuItem("语音合成引擎", tts_engine_menu),
            pystray.MenuItem(
                "截屏高亮跟读 (点哪读哪)",
                lambda _icon, _item: self._mutate_config(
                    enable_screenshot_highlight=not self._get_config().enable_screenshot_highlight
                ),
                checked=lambda _item: self._get_config().enable_screenshot_highlight,
            ),
            pystray.MenuItem(
                "英文段落自动翻译",
                lambda _icon, _item: self._mutate_config(
                    enable_auto_translation=not self._get_config().enable_auto_translation
                ),
                checked=lambda _item: self._get_config().enable_auto_translation,
            ),
            pystray.MenuItem(
                "开机自动启动",
                lambda _icon, _item: self._mutate_config(autostart=not self._get_config().autostart),
                checked=lambda _item: self._get_config().autostart,
            ),
            pystray.Menu.SEPARATOR,
            pystray.MenuItem("高级与排障", advanced_menu),
            pystray.Menu.SEPARATOR,
            pystray.MenuItem("退出", lambda _icon, _item: self._on_exit()),
        )

    def _run(self) -> None:
        image = _get_icon_image()
        menu = self._build_menu()
        self._icon = pystray.Icon(
            "tts-reader",
            image,
            "TTS Reader (右键设置 | Alt+R 截屏朗读 | Alt+Q 划词朗读)",
            menu,
        )
        self._icon.run()


def _get_icon_image() -> Image.Image:
    candidates = []
    if getattr(sys, "frozen", False) and hasattr(sys, "_MEIPASS"):
        candidates.append(Path(sys._MEIPASS) / "assets" / "icon.png")
    candidates.append(Path(__file__).resolve().parent.parent.parent / "assets" / "icon.png")
    candidates.append(Path("assets") / "icon.png")

    for p in candidates:
        if p.exists():
            try:
                return Image.open(p)
            except Exception:
                pass
    return _build_icon_image()


def _build_icon_image(size: int = 64) -> Image.Image:
    image = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    draw = ImageDraw.Draw(image)
    draw.rounded_rectangle((4, 4, size - 4, size - 4), radius=14, fill=(33, 115, 243))
    # Speaker cone and waves
    draw.polygon([(16, 24), (16, 40), (28, 40), (40, 48), (40, 16), (28, 24)], fill=(255, 255, 255))
    draw.arc([36, 20, 52, 44], start=-50, end=50, fill=(255, 255, 255), width=3)
    return image
