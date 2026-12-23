from __future__ import annotations

import ctypes
from datetime import datetime
import logging
import os
from pathlib import Path
import subprocess
import sys
import threading
import time

import win32clipboard
import win32con

from .config import AppConfig, DEFAULT_CONFIG_PATH, parse_hotkey, read_config, validate_config, write_config
from .highlight_aligner import OcrDocument, build_clauses_for_document
from .hotkey import GlobalHotkeyListener
from .overlay import HighlightReadingOverlay
from .screen_ocr import ScreenOcrReader
from .selection import get_selected_text
from .speaker import Speaker
from .text_formatter import clean_spoken_text
from .tray import TrayIcon
from .ui_host import TkUiHost
from . import translator
from . import autostart


LOGGER = logging.getLogger(__name__)
_USER32 = ctypes.windll.user32
_VK_ESCAPE = 0x1B


class ReaderApp:
    def __init__(
        self,
        config: AppConfig,
        log_file: Path | None = None,
        config_path: Path = DEFAULT_CONFIG_PATH,
    ) -> None:
        validate_config(config)
        self._config = config
        self._config_path = config_path
        self._config_mtime = _get_file_mtime(config_path)

        text_modifiers, text_vk = parse_hotkey(config.hotkey)
        screenshot_modifiers, screenshot_vk = parse_hotkey(config.screenshot_hotkey)
        save_screenshot_modifiers, save_screenshot_vk = parse_hotkey(config.save_screenshot_hotkey)
        self._ui_host = TkUiHost()
        self._speaker = Speaker(
            rate=config.tts_rate,
            voice_contains=config.tts_voice_contains,
            engine=config.tts_engine,
            edge_voice=config.edge_voice,
        )
        self._screen_ocr = ScreenOcrReader(
            ocr_engine=config.ocr_engine,
            ui_host=self._ui_host,
        )
        self._text_hotkey = GlobalHotkeyListener(
            modifiers=text_modifiers,
            vk=text_vk,
            on_trigger=self._on_hotkey,
        )
        self._screenshot_hotkey = GlobalHotkeyListener(
            modifiers=screenshot_modifiers,
            vk=screenshot_vk,
            on_trigger=self._on_screenshot_hotkey,
        )
        self._save_screenshot_hotkey = GlobalHotkeyListener(
            modifiers=save_screenshot_modifiers,
            vk=save_screenshot_vk,
            on_trigger=self._on_save_screenshot_hotkey,
        )
        self._log_file = log_file or (Path.home() / "AppData" / "Local" / "tts-reader" / "logs" / "app.log")
        self._state_lock = threading.RLock()
        self._tray = TrayIcon(
            get_config=self.get_config,
            on_update_config=self.apply_config,
            on_replay=self._on_replay,
            on_stop_speech=self._on_stop_speech,
            on_read_screenshot=self._on_screenshot_hotkey,
            on_open_config=self._open_config_file,
            on_reload_config=self._force_reload_config,
            on_open_logs=self._open_log_file,
            on_open_screenshot_dir=self._open_screenshot_dir,
            on_exit=self.request_stop,
        )
        self._shutdown_event = threading.Event()
        self._last_text_lock = threading.Lock()
        self._last_text: str | None = None
        self._request_lock = threading.Lock()
        self._request_seq = 0
        self._overlay_lock = threading.Lock()
        self._active_highlight_overlay: HighlightReadingOverlay | None = None
        self._esc_armed = False

    def start(self) -> None:
        LOGGER.info("Starting app.")
        self._ui_host.start()
        self._speaker.start()
        self._screen_ocr.warmup_async()
        self._text_hotkey.start()
        self._screenshot_hotkey.start()
        self._save_screenshot_hotkey.start()
        self._tray.start()
        try:
            autostart.sync_autostart(self._config.autostart)
        except Exception:
            LOGGER.exception("Failed to sync autostart setting on launch.")
        LOGGER.info(
            "App started. Use '%s' for selected text, '%s' for screenshot OCR (%s), '%s' for saving screenshot.",
            self._config.hotkey,
            self._config.screenshot_hotkey,
            self._config.ocr_engine,
            self._config.save_screenshot_hotkey,
        )

        next_config_check = time.monotonic() + 0.5
        while not self._shutdown_event.is_set():
            if time.monotonic() >= next_config_check:
                self._reload_config_if_needed()
                next_config_check = time.monotonic() + 0.5
            speaking = self._poll_esc_stop_if_speaking()
            time.sleep(0.035 if speaking else 0.12)

        self.stop()

    def _poll_esc_stop_if_speaking(self) -> bool:
        """Zero-hook, zero-RAM Esc detector active strictly while speaking (never swallows Esc)."""
        if not self._speaker.is_speaking:
            self._esc_armed = False
            return False

        try:
            state = int(_USER32.GetAsyncKeyState(_VK_ESCAPE))
        except Exception:
            return True

        if not self._esc_armed:
            # First poll when speech starts: drain any stale pre-speech 0x0001 bit;
            # stay unarmed until Esc is released if the user was holding it.
            if not (state & 0x8000):
                self._esc_armed = True
            return True

        if state & 0x8001:
            self._esc_armed = False
            self._stop_current_speech(source="esc_key")
            return False
        return True

    def _stop_current_speech(self, source: str = "manual") -> None:
        self._next_request_id()
        self._close_active_highlight_overlay()
        self._speaker.interrupt()
        LOGGER.info("Speech stopped via %s.", source)

    def _on_stop_speech(self) -> None:
        self._stop_current_speech(source="tray_menu")

    def stop(self) -> None:
        LOGGER.info("Stopping app.")
        self._close_active_highlight_overlay()
        self._tray.stop()
        self._text_hotkey.stop()
        self._screenshot_hotkey.stop()
        self._save_screenshot_hotkey.stop()
        self._screen_ocr.shutdown()
        self._speaker.stop()
        self._ui_host.stop()
        LOGGER.info("App stopped.")

    def _close_active_highlight_overlay(self) -> None:
        with self._overlay_lock:
            overlay = self._active_highlight_overlay
            self._active_highlight_overlay = None
        if overlay is not None:
            overlay.close()

    def request_stop(self) -> None:
        self._shutdown_event.set()

    def _on_hotkey(self) -> None:
        with self._state_lock:
            config = self._config
            speaker = self._speaker
        request_id = self._next_request_id()
        self._close_active_highlight_overlay()
        speaker.interrupt()

        window_title = _active_window_title()
        LOGGER.info("Hotkey triggered on window: %s (request_id=%s)", window_title, request_id)

        started_at = time.perf_counter()
        text, method = get_selected_text(
            copy_delay_ms=config.copy_delay_ms,
            copy_retry_count=config.copy_retry_count,
        )
        capture_ms = int((time.perf_counter() - started_at) * 1000)
        if not self._is_latest_request(request_id):
            LOGGER.info("Discarding stale text request id=%s.", request_id)
            return
        if not text:
            LOGGER.warning(
                "No selected text captured (method=%s, window=%s, capture_ms=%s, request_id=%s).",
                method,
                window_title,
                capture_ms,
                request_id,
            )
            if not config.skip_if_no_text:
                speaker.speak("未获取到选中文本")
            return

        text = clean_spoken_text(text)
        if len(text) > config.max_chars:
            text = text[: config.max_chars]
            LOGGER.info("Text truncated to %s chars by max_chars setting.", config.max_chars)

        LOGGER.info(
            "Captured selected text: %s chars via %s (window=%s, capture_ms=%s, preview=%r).",
            len(text),
            method,
            window_title,
            capture_ms,
            _text_preview(text),
        )
        if not self._is_latest_request(request_id):
            LOGGER.info("Discarding stale text request id=%s before speak.", request_id)
            return

        if config.enable_auto_translation:
            translated_text, translated_any = translator.translate_mixed_text(text)
            if translated_any:
                LOGGER.info("Paragraph-level EN->ZH translation applied.")
                text = translated_text

        with self._last_text_lock:
            self._last_text = text
        speaker.speak(text)

    def _on_screenshot_hotkey(self) -> None:
        with self._state_lock:
            config = self._config
            speaker = self._speaker
        request_id = self._next_request_id()
        self._close_active_highlight_overlay()
        speaker.interrupt()

        window_title = _active_window_title()
        LOGGER.info(
            "Screenshot hotkey triggered on window: %s (request_id=%s, highlight=%s)",
            window_title,
            request_id,
            config.enable_screenshot_highlight,
        )

        if config.enable_screenshot_highlight:
            self._start_highlight_screenshot_reading(
                request_id=request_id,
                config=config,
                speaker=speaker,
                window_title=window_title,
            )
            return

        stream_gen: int | None = None
        spoken_parts: list[str] = []
        emitted_chars = 0
        translated_any_chunk = False
        max_chars = config.max_chars

        def _on_ocr_chunk(chunk_text: str) -> None:
            nonlocal stream_gen, emitted_chars, translated_any_chunk
            if not self._is_latest_request(request_id):
                return
            remaining = max_chars - emitted_chars
            if remaining <= 0:
                return
            piece = chunk_text[:remaining]
            emitted_chars += len(piece)

            if config.enable_auto_translation:
                translated_piece, translated = translator.translate_mixed_text(piece)
                if translated:
                    translated_any_chunk = True
                    piece = translated_piece

            if not piece.strip() or not self._is_latest_request(request_id):
                return

            if stream_gen is None:
                stream_gen = speaker.begin_stream()
            spoken_parts.append(piece)
            speaker.push_stream_chunk(stream_gen, piece)

        result = self._screen_ocr.capture_and_read(
            abort_if=lambda: not self._is_latest_request(request_id),
            on_chunk=_on_ocr_chunk,
        )
        if stream_gen is not None:
            speaker.end_stream(stream_gen)

        if not self._is_latest_request(request_id):
            LOGGER.info("Discarding stale screenshot request id=%s.", request_id)
            return
        if result.method == "overlay-aborted":
            LOGGER.info("Screenshot request aborted (window=%s, request_id=%s).", window_title, request_id)
            return
        if result.method == "overlay-cancelled":
            LOGGER.info("Screenshot capture cancelled by user (window=%s).", window_title)
            return

        if not result.text and not spoken_parts:
            LOGGER.warning(
                "No text recognized from screenshot (method=%s, window=%s, capture_ms=%s, ocr_ms=%s, pixels=%s).",
                result.method,
                window_title,
                result.capture_ms,
                result.ocr_ms,
                result.image_pixels,
            )
            if not config.skip_if_no_text:
                speaker.speak("截图未识别到文本")
            return

        full_spoken = "\n".join(spoken_parts) if spoken_parts else (result.text or "")[:max_chars]
        if translated_any_chunk:
            LOGGER.info("Paragraph-level EN->ZH translation applied to screenshot text.")
        if result.text and len(result.text) > max_chars:
            LOGGER.info("Screenshot text truncated to %s chars by max_chars setting.", max_chars)

        LOGGER.info(
            "Captured screenshot text: %s chars via %s (window=%s, capture_ms=%s, ocr_ms=%s, pixels=%s, preview=%r).",
            len(full_spoken),
            result.method,
            window_title,
            result.capture_ms,
            result.ocr_ms,
            result.image_pixels,
            _text_preview(full_spoken),
        )
        with self._last_text_lock:
            self._last_text = full_spoken

    def _start_highlight_screenshot_reading(
        self,
        request_id: int,
        config: AppConfig,
        speaker: Speaker,
        window_title: str,
    ) -> None:
        capture_started_at = time.perf_counter()
        session_holder: dict[str, int | bool | None] = {"gen": None, "dismissed": False}
        holder_lock = threading.Lock()

        def _is_aborted() -> bool:
            with holder_lock:
                if session_holder["dismissed"]:
                    return True
            return not self._is_latest_request(request_id)

        def _clear_overlay_ref(target: HighlightReadingOverlay) -> None:
            with self._overlay_lock:
                if self._active_highlight_overlay is target:
                    self._active_highlight_overlay = None

        def _on_toggle_pause() -> None:
            with holder_lock:
                gen = session_holder["gen"]
            if isinstance(gen, int):
                speaker.toggle_pause(gen)

        def _on_jump_clause(global_idx: int) -> None:
            with holder_lock:
                gen = session_holder["gen"]
            if isinstance(gen, int):
                speaker.jump_to_clause(gen, global_idx)

        def _on_step_clause(delta: int) -> None:
            with holder_lock:
                gen = session_holder["gen"]
            if isinstance(gen, int):
                speaker.step_clause(gen, delta)

        def _on_dismiss() -> None:
            with holder_lock:
                session_holder["dismissed"] = True
                gen = session_holder["gen"]
            _clear_overlay_ref(overlay)
            if isinstance(gen, int):
                speaker.stop_interactive_session(gen)
            LOGGER.info("Highlight reading dismissed by user (request_id=%s).", request_id)

        def _on_cancel_selection() -> None:
            with holder_lock:
                session_holder["dismissed"] = True
            _clear_overlay_ref(overlay)
            LOGGER.info("Highlight screenshot capture cancelled by user (window=%s).", window_title)

        def _on_crop_confirmed(cropped, crop_origin: tuple[int, int], ov: HighlightReadingOverlay) -> None:
            capture_ms = int((time.perf_counter() - capture_started_at) * 1000)
            ocr_started = time.perf_counter()
            spoken_parts: list[str] = []
            emitted_chars = 0
            translated_any_chunk = False
            max_chars = config.max_chars

            def _ensure_session() -> int | None:
                with holder_lock:
                    if session_holder["dismissed"] or not self._is_latest_request(request_id):
                        return None
                    existing = session_holder["gen"]
                    if isinstance(existing, int):
                        return existing

                    def _on_session_finished() -> None:
                        _clear_overlay_ref(ov)
                        ov.close()

                    new_gen = speaker.begin_interactive_session(
                        on_highlight=ov.set_highlight,
                        on_pause_changed=ov.set_paused,
                        on_finished=_on_session_finished,
                    )
                    session_holder["gen"] = new_gen
                    return new_gen

            def _on_doc_chunk(doc_chunk: OcrDocument) -> None:
                nonlocal emitted_chars, translated_any_chunk
                if _is_aborted():
                    return
                remaining = max_chars - emitted_chars
                if remaining <= 0:
                    return
                trimmed_doc = doc_chunk.slice(0, remaining) if len(doc_chunk.text) > remaining else doc_chunk
                if not trimmed_doc.text.strip():
                    return
                emitted_chars += len(trimmed_doc.text)

                clauses = build_clauses_for_document(trimmed_doc)
                if not clauses:
                    return

                spoken_text = trimmed_doc.text
                is_translated = False
                if config.enable_auto_translation:
                    translated_piece, translated = translator.translate_mixed_text(spoken_text)
                    if translated:
                        translated_any_chunk = True
                        spoken_text = translated_piece
                        is_translated = True

                if not spoken_text.strip() or _is_aborted():
                    return

                gen = _ensure_session()
                if gen is None:
                    return
                spoken_parts.append(spoken_text)
                interactive_clauses = speaker.append_interactive_chunk(
                    gen=gen,
                    spoken_text=spoken_text,
                    clauses=clauses,
                    is_translated=is_translated,
                )
                if interactive_clauses:
                    ov.add_clauses(interactive_clauses)

            doc, method = self._screen_ocr.recognize_document(
                cropped,
                crop_origin=crop_origin,
                on_doc_chunk=_on_doc_chunk,
                abort_if=_is_aborted,
            )
            ocr_ms = int((time.perf_counter() - ocr_started) * 1000)

            with holder_lock:
                gen = session_holder["gen"]
            if isinstance(gen, int):
                speaker.finish_interactive_input(gen)

            if _is_aborted():
                return

            if (not doc or not doc.text) and not spoken_parts:
                LOGGER.warning(
                    "No text recognized from highlight screenshot (method=%s, window=%s, capture_ms=%s, ocr_ms=%s).",
                    method,
                    window_title,
                    capture_ms,
                    ocr_ms,
                )
                _clear_overlay_ref(ov)
                ov.close()
                if not config.skip_if_no_text:
                    speaker.speak("截图未识别到文本")
                return

            full_spoken = "\n".join(spoken_parts) if spoken_parts else (doc.text if doc else "")[:max_chars]
            if translated_any_chunk:
                LOGGER.info("Paragraph-level EN->ZH translation applied to highlight screenshot text.")
            LOGGER.info(
                "Captured highlight screenshot text: %s chars via %s (window=%s, capture_ms=%s, ocr_ms=%s, pixels=%s, preview=%r).",
                len(full_spoken),
                method,
                window_title,
                capture_ms,
                ocr_ms,
                cropped.width * cropped.height,
                _text_preview(full_spoken),
            )
            with self._last_text_lock:
                self._last_text = full_spoken

        overlay = HighlightReadingOverlay(
            ui_host=self._ui_host,
            on_crop_confirmed=_on_crop_confirmed,
            on_cancel_selection=_on_cancel_selection,
            on_toggle_pause=_on_toggle_pause,
            on_jump_clause=_on_jump_clause,
            on_step_clause=_on_step_clause,
            on_dismiss=_on_dismiss,
        )
        with self._overlay_lock:
            self._active_highlight_overlay = overlay
        overlay.start()

    def _on_save_screenshot_hotkey(self) -> None:
        with self._state_lock:
            config = self._config
            speaker = self._speaker
        request_id = self._next_request_id()
        self._close_active_highlight_overlay()
        speaker.interrupt()

        window_title = _active_window_title()
        LOGGER.info(
            "Save screenshot hotkey triggered on window: %s (request_id=%s)",
            window_title,
            request_id,
        )

        capture_result = self._screen_ocr.capture_image(
            abort_if=lambda: not self._is_latest_request(request_id),
        )
        if not self._is_latest_request(request_id):
            LOGGER.info("Discarding stale save screenshot request id=%s.", request_id)
            return
        if capture_result.method == "overlay-aborted":
            LOGGER.info("Save screenshot request aborted (window=%s, request_id=%s).", window_title, request_id)
            return
        if capture_result.method == "overlay-cancelled":
            LOGGER.info("Save screenshot cancelled by user (window=%s).", window_title)
            return
        if not capture_result.image:
            LOGGER.warning("Save screenshot returned no image (window=%s, request_id=%s).", window_title, request_id)
            speaker.speak("截图未保存成功")
            return

        try:
            save_dir = _resolve_screenshot_save_dir(config.screenshot_save_dir)
            save_dir.mkdir(parents=True, exist_ok=True)
            save_path = _build_screenshot_file_path(save_dir)
            capture_result.image.save(save_path, format="PNG")
            absolute_path = str(save_path.resolve())
            _write_text_to_clipboard(absolute_path)
        except Exception:
            LOGGER.exception("Failed to save screenshot to configured directory.")
            speaker.speak("截图保存失败")
            return

        LOGGER.info(
            "Screenshot saved to %s (window=%s, capture_ms=%s, pixels=%s).",
            absolute_path,
            window_title,
            capture_result.capture_ms,
            capture_result.image_pixels,
        )

    def _on_replay(self) -> None:
        with self._last_text_lock:
            text = self._last_text
        if text:
            with self._state_lock:
                speaker = self._speaker
            self._next_request_id()
            self._close_active_highlight_overlay()
            speaker.interrupt()
            speaker.speak(text)

    def get_config(self) -> AppConfig:
        with self._state_lock:
            return self._config

    def apply_config(self, new_config: AppConfig) -> tuple[bool, str]:
        return self._apply_config_internal(
            new_config=new_config,
            persist=True,
            source="tray_menu",
        )

    def _apply_config_internal(
        self,
        new_config: AppConfig,
        persist: bool,
        source: str,
    ) -> tuple[bool, str]:
        with self._state_lock:
            try:
                validate_config(new_config)
            except Exception as exc:
                return False, f"配置校验失败: {exc}"

            old_config = self._config
            old_text_hotkey = self._text_hotkey
            old_screenshot_hotkey = self._screenshot_hotkey
            old_save_screenshot_hotkey = self._save_screenshot_hotkey
            old_speaker = self._speaker

            text_hotkey_changed = new_config.hotkey.strip().lower() != old_config.hotkey.strip().lower()
            screenshot_hotkey_changed = (
                new_config.screenshot_hotkey.strip().lower()
                != old_config.screenshot_hotkey.strip().lower()
            )
            save_screenshot_hotkey_changed = (
                new_config.save_screenshot_hotkey.strip().lower()
                != old_config.save_screenshot_hotkey.strip().lower()
            )
            speaker_changed = (
                new_config.tts_rate != old_config.tts_rate
                or new_config.tts_voice_contains != old_config.tts_voice_contains
                or new_config.tts_engine != old_config.tts_engine
                or new_config.edge_voice != old_config.edge_voice
            )

            started_listeners: list[GlobalHotkeyListener] = []

            try:
                if text_hotkey_changed:
                    old_text_hotkey.stop()
                if screenshot_hotkey_changed:
                    old_screenshot_hotkey.stop()
                if save_screenshot_hotkey_changed:
                    old_save_screenshot_hotkey.stop()

                new_text_hotkey = old_text_hotkey
                if text_hotkey_changed:
                    text_modifiers, text_vk = parse_hotkey(new_config.hotkey)
                    new_text_hotkey = GlobalHotkeyListener(
                        modifiers=text_modifiers,
                        vk=text_vk,
                        on_trigger=self._on_hotkey,
                    )
                    new_text_hotkey.start()
                    started_listeners.append(new_text_hotkey)

                new_screenshot_hotkey = old_screenshot_hotkey
                if screenshot_hotkey_changed:
                    screenshot_modifiers, screenshot_vk = parse_hotkey(new_config.screenshot_hotkey)
                    new_screenshot_hotkey = GlobalHotkeyListener(
                        modifiers=screenshot_modifiers,
                        vk=screenshot_vk,
                        on_trigger=self._on_screenshot_hotkey,
                    )
                    new_screenshot_hotkey.start()
                    started_listeners.append(new_screenshot_hotkey)

                new_save_screenshot_hotkey = old_save_screenshot_hotkey
                if save_screenshot_hotkey_changed:
                    save_screenshot_modifiers, save_screenshot_vk = parse_hotkey(
                        new_config.save_screenshot_hotkey
                    )
                    new_save_screenshot_hotkey = GlobalHotkeyListener(
                        modifiers=save_screenshot_modifiers,
                        vk=save_screenshot_vk,
                        on_trigger=self._on_save_screenshot_hotkey,
                    )
                    new_save_screenshot_hotkey.start()
                    started_listeners.append(new_save_screenshot_hotkey)

                self._text_hotkey = new_text_hotkey
                self._screenshot_hotkey = new_screenshot_hotkey
                self._save_screenshot_hotkey = new_save_screenshot_hotkey
                if speaker_changed:
                    old_speaker.update_settings(
                        rate=new_config.tts_rate,
                        voice_contains=new_config.tts_voice_contains,
                        engine=new_config.tts_engine,
                        edge_voice=new_config.edge_voice,
                    )
                if old_config.ocr_engine != new_config.ocr_engine:
                    self._screen_ocr.set_ocr_engine(new_config.ocr_engine)
                    LOGGER.info("OCR engine switched to '%s'.", new_config.ocr_engine)
                if old_config.autostart != new_config.autostart:
                    try:
                        autostart.sync_autostart(new_config.autostart)
                    except Exception:
                        LOGGER.exception("Failed to sync autostart setting on config reload.")
                self._config = new_config
                if persist:
                    write_config(new_config, self._config_path)
                    self._config_mtime = _get_file_mtime(self._config_path)
            except Exception as exc:
                for listener in started_listeners:
                    listener.stop()
                if text_hotkey_changed:
                    try:
                        old_text_hotkey.start()
                        self._text_hotkey = old_text_hotkey
                    except Exception:
                        LOGGER.exception("Failed to restore previous text hotkey listener.")
                if screenshot_hotkey_changed:
                    try:
                        old_screenshot_hotkey.start()
                        self._screenshot_hotkey = old_screenshot_hotkey
                    except Exception:
                        LOGGER.exception("Failed to restore previous screenshot hotkey listener.")
                if save_screenshot_hotkey_changed:
                    try:
                        old_save_screenshot_hotkey.start()
                        self._save_screenshot_hotkey = old_save_screenshot_hotkey
                    except Exception:
                        LOGGER.exception("Failed to restore previous save screenshot hotkey listener.")
                return False, f"应用配置失败: {exc}"

        LOGGER.info(
            "Config updated from %s: hotkey=%s screenshot_hotkey=%s save_screenshot_hotkey=%s save_dir=%s",
            source,
            new_config.hotkey,
            new_config.screenshot_hotkey,
            new_config.save_screenshot_hotkey,
            new_config.screenshot_save_dir,
        )
        return True, "配置已保存并生效。"

    def _reload_config_if_needed(self) -> None:
        latest_mtime = _get_file_mtime(self._config_path)
        if latest_mtime is None or latest_mtime == self._config_mtime:
            return
        self._config_mtime = latest_mtime
        try:
            config = read_config(self._config_path)
        except Exception:
            LOGGER.exception("Failed to reload config file.")
            return
        if config == self.get_config():
            return
        ok, message = self._apply_config_internal(config, persist=False, source="config_file")
        if ok:
            self._tray.refresh_menu()
            LOGGER.info(message)
        else:
            LOGGER.warning(message)

    def _force_reload_config(self) -> None:
        self._config_mtime = None
        self._reload_config_if_needed()

    def _open_config_file(self) -> None:
        try:
            if not self._config_path.exists():
                write_config(self.get_config(), self._config_path)
            _open_path_with_shell(self._config_path)
        except Exception:
            LOGGER.exception("Failed to open config file %s.", self._config_path)

    def _open_log_file(self) -> None:
        try:
            if self._log_file.exists():
                _open_path_with_shell(self._log_file)
            else:
                self._log_file.parent.mkdir(parents=True, exist_ok=True)
                _open_path_with_shell(self._log_file.parent)
        except Exception:
            LOGGER.exception("Failed to open log file %s.", self._log_file)

    def _open_screenshot_dir(self) -> None:
        try:
            save_dir = _resolve_screenshot_save_dir(self.get_config().screenshot_save_dir)
            save_dir.mkdir(parents=True, exist_ok=True)
            _open_path_with_shell(save_dir)
        except Exception:
            LOGGER.exception("Failed to open screenshot directory.")

    def _next_request_id(self) -> int:
        with self._request_lock:
            self._request_seq += 1
            return self._request_seq

    def _is_latest_request(self, request_id: int) -> bool:
        with self._request_lock:
            return request_id == self._request_seq


def _open_path_with_shell(target: Path) -> None:
    try:
        os.startfile(str(target.resolve()))
    except Exception:
        subprocess.Popen(["explorer", str(target.resolve())])


def _text_preview(text: str, limit: int = 56) -> str:
    single = " ".join(text.split())
    return single if len(single) <= limit else single[:limit] + "…"


def _active_window_title() -> str:
    hwnd = _USER32.GetForegroundWindow()
    if not hwnd:
        return "<unknown>"
    buffer = ctypes.create_unicode_buffer(512)
    _USER32.GetWindowTextW(hwnd, buffer, 512)
    title = buffer.value.strip()
    return title or "<untitled>"


def _get_file_mtime(path: Path) -> float | None:
    try:
        return path.stat().st_mtime
    except Exception:
        return None


def _resolve_screenshot_save_dir(raw_path: str) -> Path:
    value = raw_path.strip()
    if value:
        return Path(value).expanduser()
    user_profile = os.getenv("USERPROFILE")
    base = Path(user_profile) if user_profile else Path.home()
    return base / "Desktop"


def _build_screenshot_file_path(save_dir: Path) -> Path:
    stamp = datetime.now().strftime("%Y%m%d_%H%M%S_%f")[:-3]
    return save_dir / f"tts_capture_{stamp}.png"


def _write_text_to_clipboard(text: str) -> None:
    for _ in range(30):
        try:
            win32clipboard.OpenClipboard()
            break
        except Exception:
            time.sleep(0.01)
    else:
        raise RuntimeError("Could not open clipboard to write screenshot path.")

    try:
        win32clipboard.EmptyClipboard()
        win32clipboard.SetClipboardData(win32con.CF_UNICODETEXT, text)
    finally:
        win32clipboard.CloseClipboard()
