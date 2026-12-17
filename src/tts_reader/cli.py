from __future__ import annotations

import argparse
import ctypes
import logging
import msvcrt
import os
from pathlib import Path
import signal

from .app import ReaderApp
from .config import DEFAULT_CONFIG_PATH, get_app_dir, read_config, write_default_config_if_missing
from .logging_setup import setup_logging

_INSTANCE_LOCK_FILE = None


def main() -> int:
    _enable_dpi_awareness()
    args = _parse_args()
    # Resolve caller-supplied CLI paths BEFORE switching cwd to app_dir
    ocr_file_path = Path(args.ocr_file).resolve() if args.ocr_file else None
    ocr_out_path = Path(args.ocr_out).resolve() if args.ocr_out else None
    cli_config_path = Path(args.config_path).resolve() if args.config_path else None

    try:
        app_dir = get_app_dir()
        if app_dir.exists():
            os.chdir(app_dir)
    except Exception:
        pass

    config_path = cli_config_path or DEFAULT_CONFIG_PATH
    if ocr_file_path is not None:
        return _run_ocr_file_cli(ocr_file_path, ocr_out_path, args.ocr_engine)

    log_file = setup_logging()
    logger = logging.getLogger(__name__)
    logger.info("Logging to %s", log_file)

    if not _acquire_instance_lock():
        logger.error("Another instance is already running. Exit this instance.")
        return 2

    write_default_config_if_missing(config_path)
    config = read_config(config_path)
    logger.info(
        "Loaded config: hotkey=%s screenshot_hotkey=%s save_screenshot_hotkey=%s screenshot_save_dir=%s ocr_engine=%s max_chars=%s copy_delay_ms=%s copy_retry_count=%s",
        config.hotkey,
        config.screenshot_hotkey,
        config.save_screenshot_hotkey,
        config.screenshot_save_dir,
        config.ocr_engine,
        config.max_chars,
        config.copy_delay_ms,
        config.copy_retry_count,
    )
    hotkey_lower = config.hotkey.lower()
    if hotkey_lower.startswith("alt+") and "ctrl+" not in hotkey_lower:
        logger.info(
            "Current hotkey '%s' is active. If conflicts happen, change it in Settings.",
            config.hotkey,
        )
    app = ReaderApp(config=config, log_file=log_file, config_path=config_path)

    def _signal_handler(_signum: int, _frame: object) -> None:
        app.request_stop()

    signal.signal(signal.SIGINT, _signal_handler)
    signal.signal(signal.SIGTERM, _signal_handler)

    try:
        app.start()
    except Exception:
        logger.exception("Fatal error.")
        return 1
    return 0


def _parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(add_help=False)
    parser.add_argument("--config-path")
    parser.add_argument("--ocr-file")
    parser.add_argument("--ocr-out")
    parser.add_argument("--ocr-engine", choices=["paddle", "windows"], default="paddle")
    return parser.parse_args()


def _run_ocr_file_cli(image_path: Path, out_path: Path | None, ocr_engine: str) -> int:
    """Headless OCR self-test / diagnostic helper for verifying frozen EXE builds."""
    import json
    import time
    from PIL import Image
    from .screen_ocr import ScreenOcrReader

    reader = ScreenOcrReader(ocr_engine=ocr_engine)
    try:
        img = Image.open(image_path).convert("RGB")
        t0 = time.perf_counter()
        text, method = reader.recognize_image(img)
        elapsed_ms = int((time.perf_counter() - t0) * 1000)
        payload = {
            "ok": bool(text),
            "method": method,
            "ocr_ms": elapsed_ms,
            "chars": len(text or ""),
            "text": text or "",
        }
        rendered = json.dumps(payload, ensure_ascii=False, indent=2)
        if out_path is not None:
            out_path.write_text(rendered, encoding="utf-8")
        else:
            print(rendered)
        return 0 if text else 1
    except Exception as exc:
        err = f"ERROR: {type(exc).__name__}: {exc}"
        if out_path is not None:
            out_path.write_text(err, encoding="utf-8")
        else:
            print(err)
        return 1
    finally:
        reader.shutdown()


def _acquire_instance_lock() -> bool:
    global _INSTANCE_LOCK_FILE
    local_app_data = os.getenv("LOCALAPPDATA")
    base_dir = Path(local_app_data) if local_app_data else Path.home() / "AppData" / "Local"
    lock_dir = base_dir / "tts-reader"
    lock_dir.mkdir(parents=True, exist_ok=True)
    lock_path = lock_dir / "instance.lock"
    if not lock_path.exists():
        lock_path.write_text("0", encoding="utf-8")

    lock_file = lock_path.open("r+", encoding="utf-8")
    lock_file.seek(0)
    try:
        msvcrt.locking(lock_file.fileno(), msvcrt.LK_NBLCK, 1)
    except OSError:
        lock_file.close()
        return False
    _INSTANCE_LOCK_FILE = lock_file
    return True


def _enable_dpi_awareness() -> None:
    try:
        user32 = ctypes.windll.user32
        shcore = getattr(ctypes.windll, "shcore", None)
    except Exception:
        return

    try:
        # PER_MONITOR_AWARE_V2 keeps Tk root coordinates aligned with modern
        # Windows scaling behavior on mixed-DPI and multi-monitor setups.
        if user32.SetProcessDpiAwarenessContext(ctypes.c_void_p(-4)):
            return
    except Exception:
        pass

    if shcore is not None:
        try:
            if shcore.SetProcessDpiAwareness(2) == 0:
                return
        except Exception:
            pass

    try:
        user32.SetProcessDPIAware()
    except Exception:
        pass
