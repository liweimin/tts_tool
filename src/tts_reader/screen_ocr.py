from __future__ import annotations

import asyncio
import ctypes
import logging
import re
import threading
import time
from dataclasses import dataclass
from typing import Any, Callable, TYPE_CHECKING

from PIL import Image

from .highlight_aligner import OcrDocument, TextBox
from .overlay import ScreenshotOverlay
from .text_formatter import OcrLine, clean_single_line, join_ocr_lines_with_boxes

if TYPE_CHECKING:
    from .paddle_ocr import PaddleOcrEngine
    from .ui_host import TkUiHost

LOGGER = logging.getLogger(__name__)
_WINRT_MODULES: tuple[Any, Any, Any] | None = None
_WINRT_LOAD_LOCK = threading.Lock()


def _load_winrt_modules() -> tuple[Any, Any, Any]:
    """Lazily load WinRT OCR modules after preloading modern msvcp140.dll.

    Prevents winrt-runtime's legacy bundled msvcp140.dll (14.29) from shadowing
    the system/frozen 14.40+ msvcp140.dll required by ONNX Runtime.
    """
    global _WINRT_MODULES
    if _WINRT_MODULES is not None:
        return _WINRT_MODULES
    with _WINRT_LOAD_LOCK:
        if _WINRT_MODULES is not None:
            return _WINRT_MODULES
        try:
            ctypes.WinDLL("msvcp140.dll")
        except Exception:
            pass
        import winrt.windows.graphics.imaging as imaging
        import winrt.windows.media.ocr as ocr
        import winrt.windows.storage.streams as streams

        _WINRT_MODULES = (imaging, ocr, streams)
        return _WINRT_MODULES


@dataclass(frozen=True)
class ScreenOcrResult:
    text: str | None
    method: str
    capture_ms: int
    ocr_ms: int = 0
    image_pixels: int = 0


@dataclass(frozen=True)
class ScreenCaptureResult:
    image: Image.Image | None
    method: str
    capture_ms: int
    image_pixels: int = 0


class ScreenOcrReader:
    def __init__(
        self,
        ocr_engine: str = "paddle",
        ui_host: TkUiHost | None = None,
        paddle_idle_unload_sec: float = 300.0,
    ) -> None:
        self._ocr_engine_mode = ocr_engine if ocr_engine in ("paddle", "windows") else "paddle"
        self._ui_host = ui_host
        self._paddle_idle_unload_sec = paddle_idle_unload_sec
        self._paddle_engine: PaddleOcrEngine | None = None
        self._paddle_lock = threading.Lock()
        self._win_engine: Any = None
        self._win_engine_lock = threading.Lock()
        self._loop = asyncio.new_event_loop()
        threading.Thread(target=self._run_loop, name="tts-win-ocr", daemon=True).start()

    def _get_paddle_engine(self) -> PaddleOcrEngine:
        with self._paddle_lock:
            if self._paddle_engine is None:
                from .paddle_ocr import PaddleOcrEngine

                self._paddle_engine = PaddleOcrEngine(idle_unload_sec=self._paddle_idle_unload_sec)
            return self._paddle_engine

    def _run_loop(self) -> None:
        asyncio.set_event_loop(self._loop)
        self._loop.run_forever()

    def set_ocr_engine(self, engine: str) -> None:
        normalized = engine.strip().lower()
        if normalized not in ("paddle", "windows"):
            return
        self._ocr_engine_mode = normalized
        if normalized == "windows" and self._paddle_engine is not None:
            # Immediately release ONNX memory if the user switches back to Windows OCR
            self._paddle_engine.unload()

    def shutdown(self) -> None:
        if self._paddle_engine is not None:
            self._paddle_engine.unload()
        try:
            self._loop.call_soon_threadsafe(self._loop.stop)
        except Exception:
            pass

    def capture_and_read(
        self,
        abort_if: Callable[[], bool] | None = None,
        on_chunk: Callable[[str], None] | None = None,
    ) -> ScreenOcrResult:
        capture_result = self.capture_image(abort_if=abort_if)
        if capture_result.method in {"overlay-aborted", "overlay-cancelled"}:
            return ScreenOcrResult(
                text=None,
                method=capture_result.method,
                capture_ms=capture_result.capture_ms,
            )
        if not capture_result.image:
            return ScreenOcrResult(
                text=None,
                method="overlay-empty",
                capture_ms=capture_result.capture_ms,
            )

        ocr_start = time.perf_counter()
        text, method = self.recognize_image(capture_result.image, on_chunk=on_chunk, abort_if=abort_if)
        ocr_ms = _elapsed_ms(ocr_start)
        pixels = capture_result.image_pixels

        if abort_if and abort_if():
            return ScreenOcrResult(
                text=None,
                method="overlay-aborted",
                capture_ms=capture_result.capture_ms,
                ocr_ms=ocr_ms,
                image_pixels=pixels,
            )

        if text:
            return ScreenOcrResult(
                text=text,
                method=method,
                capture_ms=capture_result.capture_ms,
                ocr_ms=ocr_ms,
                image_pixels=pixels,
            )

        return ScreenOcrResult(
            text=None,
            method=f"{method}-empty",
            capture_ms=capture_result.capture_ms,
            ocr_ms=ocr_ms,
            image_pixels=pixels,
        )

    def recognize_document(
        self,
        image: Image.Image,
        crop_origin: tuple[int, int] = (0, 0),
        on_doc_chunk: Callable[[OcrDocument], None] | None = None,
        abort_if: Callable[[], bool] | None = None,
    ) -> tuple[OcrDocument | None, str]:
        """Recognize text with per-character full-screen bounding boxes for highlight reading."""
        if self._ocr_engine_mode == "paddle":
            try:
                paddle_engine = self._get_paddle_engine()
            except Exception:
                LOGGER.exception("Failed to initialize PP-OCRv5 module; falling back to Windows Native OCR.")
                paddle_engine = None
            if paddle_engine is not None and paddle_engine.is_available():
                try:
                    doc = paddle_engine.recognize_document_streaming(
                        image,
                        crop_origin=crop_origin,
                        on_doc_chunk=on_doc_chunk,
                        abort_if=abort_if,
                    )
                    return doc, "overlay-paddle-ocr"
                except Exception:
                    LOGGER.exception("PP-OCRv5 document recognition failed; falling back to Windows Native OCR.")
            else:
                LOGGER.warning("PP-OCRv5 models or ONNX Runtime unavailable; falling back to Windows Native OCR.")

        doc = self._recognize_windows_doc_sync(image, crop_origin=crop_origin)
        if doc and doc.text and on_doc_chunk is not None and not (abort_if and abort_if()):
            on_doc_chunk(doc)
        return doc, "overlay-windows-ocr"

    def recognize_image(
        self,
        image: Image.Image,
        on_chunk: Callable[[str], None] | None = None,
        abort_if: Callable[[], bool] | None = None,
    ) -> tuple[str | None, str]:
        """Recognize text using configured OCR engine (PP-OCRv5 default, with Windows OCR fallback)."""
        doc, method = self.recognize_document(
            image,
            crop_origin=(0, 0),
            on_doc_chunk=(lambda d: on_chunk(d.text)) if on_chunk is not None else None,
            abort_if=abort_if,
        )
        return (doc.text if doc and doc.text else None), method

    def capture_image(
        self,
        abort_if: Callable[[], bool] | None = None,
    ) -> ScreenCaptureResult:
        started_at = time.perf_counter()

        if abort_if and abort_if():
            return ScreenCaptureResult(image=None, method="overlay-aborted", capture_ms=_elapsed_ms(started_at))

        event = threading.Event()
        captured_image: Image.Image | None = None

        def _on_capture(img: Image.Image | None) -> None:
            nonlocal captured_image
            captured_image = img
            event.set()

        overlay = ScreenshotOverlay(on_capture=_on_capture, ui_host=self._ui_host)
        overlay.start()

        while not event.is_set():
            time.sleep(0.05)

        capture_ms = _elapsed_ms(started_at)
        if captured_image is None:
            return ScreenCaptureResult(image=None, method="overlay-cancelled", capture_ms=capture_ms)
        if abort_if and abort_if():
            return ScreenCaptureResult(image=None, method="overlay-aborted", capture_ms=capture_ms)

        return ScreenCaptureResult(
            image=captured_image,
            method="overlay-captured",
            capture_ms=capture_ms,
            image_pixels=captured_image.width * captured_image.height,
        )

    def warmup_async(self) -> None:
        # Keep PP-OCRv5 strictly lazy (0 MB idle RAM at startup); only warm lightweight WinRT OCR handle if needed.
        if self._ocr_engine_mode != "windows":
            LOGGER.info("OCR mode is 'paddle' (lazy-loaded on demand with 5-min idle RAM auto-unload).")
            return
        with self._win_engine_lock:
            if not self._win_engine:
                try:
                    _, ocr_mod, _ = _load_winrt_modules()
                    self._win_engine = ocr_mod.OcrEngine.try_create_from_user_profile_languages()
                    LOGGER.info("Windows Native OCR engine initialized.")
                except Exception:
                    LOGGER.exception("Failed to init Windows OCR.")

    def _recognize_text_sync(self, image: Image.Image) -> str | None:
        """Backward-compatible helper running the currently configured recognizer."""
        text, _ = self.recognize_image(image)
        return text

    def _recognize_windows_doc_sync(
        self,
        image: Image.Image,
        crop_origin: tuple[int, int] = (0, 0),
    ) -> OcrDocument | None:
        future = asyncio.run_coroutine_threadsafe(
            self._recognize_windows_doc_async(image, crop_origin=crop_origin),
            self._loop,
        )
        try:
            return future.result(timeout=5.0)
        except Exception:
            LOGGER.exception("Failed to run Windows OCR document future.")
            return None

    async def _recognize_windows_doc_async(
        self,
        image: Image.Image,
        crop_origin: tuple[int, int] = (0, 0),
    ) -> OcrDocument | None:
        offset_x, offset_y = crop_origin
        try:
            imaging, ocr_mod, streams = _load_winrt_modules()
            with self._win_engine_lock:
                if not self._win_engine:
                    self._win_engine = ocr_mod.OcrEngine.try_create_from_user_profile_languages()
                if not self._win_engine:
                    LOGGER.error("Windows OCR engine could not be created from user profile.")
                    return None

            rgba = image.convert("RGBA")
            b, g, r, a = rgba.split()
            bgra_image = Image.merge("RGBA", (b, g, r, a))

            software_bitmap = imaging.SoftwareBitmap(
                imaging.BitmapPixelFormat.BGRA8,
                rgba.width,
                rgba.height,
                imaging.BitmapAlphaMode.PREMULTIPLIED,
            )

            buf = bgra_image.tobytes()
            data_writer = streams.DataWriter()
            data_writer.write_bytes(buf)
            buffer = data_writer.detach_buffer()
            software_bitmap.copy_from_buffer(buffer)

            result = await self._win_engine.recognize_async(software_bitmap)
            if not result or not result.lines:
                return None

            ocr_lines: list[OcrLine] = []
            for win_line in result.lines:
                words = list(win_line.words) if getattr(win_line, "words", None) else []
                if not words:
                    if win_line.text.strip():
                        ocr_lines.append(OcrLine(text=win_line.text))
                    continue
                line_chars: list[str] = []
                line_boxes: list[TextBox] = []
                min_top = float("inf")
                max_bottom = 0.0
                min_left = float("inf")
                max_right = 0.0
                for w_idx, word in enumerate(words):
                    w_text = word.text or ""
                    if not w_text:
                        continue
                    rect = word.bounding_rect
                    wl = float(rect.x) + offset_x
                    wt = float(rect.y) + offset_y
                    wr = wl + max(1.0, float(rect.width))
                    wb = wt + max(1.0, float(rect.height))
                    min_left = min(min_left, wl)
                    min_top = min(min_top, wt)
                    max_right = max(max_right, wr)
                    max_bottom = max(max_bottom, wb)

                    if w_idx > 0 and line_chars:
                        prev_ch = line_chars[-1]
                        if prev_ch.isascii() and w_text[0].isascii():
                            line_chars.append(" ")
                            line_boxes.append(TextBox(line_boxes[-1].right, wt, max(wl, line_boxes[-1].right + 1.0), wb))

                    n = len(w_text)
                    step = (wr - wl) / float(n)
                    for k, ch in enumerate(w_text):
                        line_chars.append(ch)
                        line_boxes.append(TextBox(wl + k * step, wt, wl + (k + 1) * step, wb))

                if line_chars and min_top < float("inf"):
                    ocr_lines.append(
                        OcrLine(
                            text="".join(line_chars),
                            v_bounds=(int(min_top - offset_y), int(max_bottom - offset_y)),
                            h_bounds=(int(min_left - offset_x), int(max_right - offset_x)),
                            char_boxes=line_boxes,
                        )
                    )

            doc = join_ocr_lines_with_boxes(ocr_lines)
            return doc if doc.text else None
        except Exception:
            LOGGER.exception("Error during Windows Native OCR document execution.")
            return None

    def _recognize_windows_sync(self, image: Image.Image) -> str | None:
        doc = self._recognize_windows_doc_sync(image)
        return doc.text if doc and doc.text else None


def clean_ocr_text(lines: list[str]) -> str:
    """Clean and reassemble raw Windows OCR lines into coherent, fluent speech-friendly text."""
    if not lines:
        return ""

    raw_text = "\n".join(lines).strip()
    if not raw_text:
        return ""

    text = raw_text.replace("\r\n", "\n").replace("\r", "\n")
    text = re.sub(r"([a-zA-Z]+)-\s*\n\s*([a-zA-Z]+)", r"\1\2", text)

    cleaned_lines: list[str] = []
    for raw_line in text.split("\n"):
        cleaned = clean_single_line(raw_line)
        if not cleaned:
            continue
        if cleaned_lines:
            prev_line = cleaned_lines[-1]
            if re.search(r"[\u4e00-\u9fff\u3400-\u4dbf]$", prev_line) and re.search(
                r"^[\u4e00-\u9fff\u3400-\u4dbf]", cleaned
            ):
                cleaned_lines[-1] = prev_line + cleaned
                continue
            if re.search(r"[a-zA-Z0-9,]$", prev_line) and re.search(r"^[a-zA-Z0-9]", cleaned):
                cleaned_lines[-1] = prev_line + " " + cleaned
                continue
        cleaned_lines.append(cleaned)

    text = "\n".join(cleaned_lines)

    def _merge_single_letters(m: re.Match) -> str:
        return m.group(0).replace(" ", "")

    text = re.sub(r"\b(?:[a-zA-Z]\s+){2,}[a-zA-Z]\b", _merge_single_letters, text)
    return text.strip()


def _elapsed_ms(started_at: float) -> int:
    return int((time.perf_counter() - started_at) * 1000)
