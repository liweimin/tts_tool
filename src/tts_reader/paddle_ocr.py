"""Local offline PP-OCRv5_mobile engine using ONNX Runtime + NumPy + Pillow.

Zero OpenCV / Shapely / Pyclipper dependencies to keep single-file EXE slim.
Features:
- Lazy initialization: 0 MB extra RAM at startup until the first screenshot OCR call.
- Idle auto-unload: automatically releases ONNX Runtime sessions after `idle_unload_sec`
  (default 300s / 5 minutes) of inactivity so always-on tray RAM returns to baseline.
- Exact same PP-OCRv5_mobile models, BGR normalization, raised-superscript filtering,
  non-overlapping unclipping, ink-density bold heading cue, and CTC decoding as Android v0.3.7.
"""

from __future__ import annotations

from dataclasses import dataclass
import gc
import logging
import math
import os
from pathlib import Path
import sys
import threading
import time
from typing import Callable

import numpy as np
from PIL import Image

from .highlight_aligner import OcrDocument, TextBox
from .text_formatter import OcrLine, join_ocr_lines, join_ocr_lines_with_boxes

LOGGER = logging.getLogger(__name__)

_DET_MAX_SIDE = 1280.0
_DET_MEAN = np.array([0.485, 0.456, 0.406], dtype=np.float32).reshape(3, 1, 1)
_DET_STD = np.array([0.229, 0.224, 0.225], dtype=np.float32).reshape(3, 1, 1)
_REC_MEAN = 0.5
_REC_STD = 0.5

_PIXEL_THRESHOLD = 0.3
_BOX_THRESHOLD = 0.5
_UNCLIP_RATIO = 1.6
_MAX_BOXES = 500


@dataclass(frozen=True)
class Box:
    left: int
    top: int
    right: int
    bottom: int

    @property
    def width(self) -> int:
        return self.right - self.left

    @property
    def height(self) -> int:
        return self.bottom - self.top

    @property
    def center_y(self) -> int:
        return self.top + self.height // 2

    def overlaps_horizontally(self, other: Box) -> bool:
        return self.left < other.right and other.left < self.right

    def union(self, other: Box) -> Box:
        return Box(
            min(self.left, other.left),
            min(self.top, other.top),
            max(self.right, other.right),
            max(self.bottom, other.bottom),
        )


@dataclass(frozen=True)
class Region:
    crop: Box
    line_bounds: tuple[int, int]
    ink_horizontal_bounds: tuple[int, int]


def resolve_paddle_model_dir() -> Path | None:
    """Locate bundled or locally staged PP-OCRv5_mobile model directory."""
    candidates: list[Path] = []
    if getattr(sys, "frozen", False) and hasattr(sys, "_MEIPASS"):
        candidates.append(Path(sys._MEIPASS) / "paddleocr")
    repo_root = Path(__file__).resolve().parents[2]
    candidates.extend(
        [
            repo_root / "build" / "paddleocr",
            repo_root / "android" / "app" / "build" / "generated" / "paddleAssets" / "paddleocr",
            Path.cwd() / "build" / "paddleocr",
        ]
    )
    for path in candidates:
        if (path / "det.onnx").is_file() and (path / "rec.onnx").is_file() and (path / "dict.txt").is_file():
            return path
    return None


def _scale_end(value: int, target: int, source: int) -> int:
    return min(target, math.ceil(value * target / source))


def _align_dim(value: float) -> int:
    return max(1, round(value / 32.0)) * 32


def detect_boxes_from_score_map(scores: np.ndarray) -> list[Box]:
    """Exact 8-connected components on DBNet probability map via fast scanline-run Union-Find."""
    height, width = scores.shape
    mask = scores > _PIXEL_THRESHOLD
    if not mask.any():
        return []

    # Extract horizontal runs per row quickly
    parent: list[int] = []
    min_x: list[int] = []
    max_x: list[int] = []
    min_y: list[int] = []
    max_y: list[int] = []
    sum_score: list[float] = []
    pixel_count: list[int] = []

    def find(i: int) -> int:
        while parent[i] != i:
            parent[i] = parent[parent[i]]
            i = parent[i]
        return i

    def union(a: int, b: int) -> int:
        ra, rb = find(a), find(b)
        if ra == rb:
            return ra
        if ra > rb:
            ra, rb = rb, ra
        parent[rb] = ra
        if min_x[rb] < min_x[ra]:
            min_x[ra] = min_x[rb]
        if max_x[rb] > max_x[ra]:
            max_x[ra] = max_x[rb]
        if min_y[rb] < min_y[ra]:
            min_y[ra] = min_y[rb]
        if max_y[rb] > max_y[ra]:
            max_y[ra] = max_y[rb]
        sum_score[ra] += sum_score[rb]
        pixel_count[ra] += pixel_count[rb]
        return ra

    prev_runs: list[tuple[int, int, int]] = []  # (start_x, end_x_excl, node_id)
    padded = np.zeros((height, width + 2), dtype=np.int8)
    padded[:, 1:-1] = mask
    diffs = np.diff(padded, axis=1)

    for y in range(height):
        row_diff = diffs[y]
        starts = np.flatnonzero(row_diff == 1)
        if starts.size == 0:
            prev_runs = []
            continue
        ends = np.flatnonzero(row_diff == -1)
        row_scores = scores[y]

        curr_runs: list[tuple[int, int, int]] = []
        p_idx = 0
        p_len = len(prev_runs)

        for sx_np, ex_np in zip(starts, ends):
            sx = int(sx_np)
            ex = int(ex_np)
            nid = len(parent)
            parent.append(nid)
            min_x.append(sx)
            max_x.append(ex - 1)
            min_y.append(y)
            max_y.append(y)
            sum_score.append(float(row_scores[sx:ex].sum()))
            pixel_count.append(ex - sx)

            # 8-connectivity: overlap if prev_end >= sx (i.e. prev_ex - 1 >= sx - 1) and prev_sx <= ex
            while p_idx < p_len and prev_runs[p_idx][1] < sx:
                p_idx += 1
            scan = p_idx
            while scan < p_len and prev_runs[scan][0] <= ex:
                nid = union(nid, prev_runs[scan][2])
                scan += 1
            curr_runs.append((sx, ex, nid))

        prev_runs = curr_runs

    boxes: list[Box] = []
    for i in range(len(parent)):
        if parent[i] != i:
            continue
        w = max_x[i] - min_x[i] + 1
        h = max_y[i] - min_y[i] + 1
        cnt = pixel_count[i]
        if min(w, h) >= 3 and cnt > 0 and (sum_score[i] / cnt) >= _BOX_THRESHOLD:
            boxes.append(Box(min_x[i], min_y[i], max_x[i] + 1, max_y[i] + 1))
            if len(boxes) >= _MAX_BOXES:
                break
    return boxes


def filter_raised_superscript_boxes(boxes: list[Box]) -> list[Box]:
    if len(boxes) < 2:
        return boxes
    kept: list[Box] = []
    for candidate in boxes:
        is_sup = False
        for host in boxes:
            if host is candidate or host.height < 6:
                continue
            clearly_shorter = candidate.height * 10 <= host.height * 6
            compact_width = candidate.width * 10 <= host.height * 16
            raised_upper = (
                candidate.center_y < host.top + (host.height * 42) // 100
                and candidate.bottom <= host.top + (host.height * 68) // 100
                and candidate.top >= host.top - host.height // 2
            )
            horiz_adjacent = (
                candidate.left >= host.left
                and candidate.left <= host.right + (host.height * 13) // 10
            )
            if clearly_shorter and compact_width and raised_upper and horiz_adjacent:
                is_sup = True
                break
        if not is_sup:
            kept.append(candidate)
    return kept


def _merge_same_row(boxes: list[Box]) -> list[Box]:
    rows: list[Box] = []
    for box in boxes:
        match_idx = -1
        for idx in range(len(rows) - 1, -1, -1):
            row = rows[idx]
            h = min(row.height, box.height)
            gap = max(row.left, box.left) - min(row.right, box.right)
            if abs(row.center_y - box.center_y) * 2 <= h and gap <= h * 2:
                match_idx = idx
                break
        if match_idx >= 0:
            rows[match_idx] = rows[match_idx].union(box)
        else:
            rows.append(box)
    rows.sort(key=lambda b: (b.center_y, b.left))
    return rows


def extract_text_regions(scores: np.ndarray, image_width: int, image_height: int) -> list[Region]:
    height, width = scores.shape
    raw_boxes = detect_boxes_from_score_map(scores)
    raw_boxes.sort(key=lambda b: (b.center_y, b.left))
    boxes = filter_raised_superscript_boxes(raw_boxes)
    lines = _merge_same_row(boxes)

    regions: list[Region] = []
    for line in lines:
        margin = max(1, round((line.width * line.height * _UNCLIP_RATIO) / (2.0 * (line.width + line.height))))
        top = max(0, line.top - margin)
        bottom = min(height, line.bottom + margin)
        for other in lines:
            if other is line or not line.overlaps_horizontally(other):
                continue
            if other.bottom <= line.top:
                top = max(top, (other.bottom + line.top) // 2)
            if other.top >= line.bottom:
                bottom = min(bottom, (line.bottom + other.top) // 2)

        crop = Box(
            max(0, line.left - margin) * image_width // width,
            top * image_height // height,
            _scale_end(min(width, line.right + margin), image_width, width),
            _scale_end(bottom, image_height, height),
        )
        if crop.width < 2 or crop.height < 2:
            continue
        regions.append(
            Region(
                crop=crop,
                line_bounds=(line.top * image_height // height, _scale_end(line.bottom, image_height, height)),
                ink_horizontal_bounds=(line.left * image_width // width, _scale_end(line.right, image_width, width)),
            )
        )
    return regions


@dataclass(frozen=True)
class DecodedChar:
    text: str
    start_step: int
    end_step: int


@dataclass(frozen=True)
class CtcDecodeResult:
    text: str
    chars: list[DecodedChar]
    total_steps: int


def decode_ctc_with_steps(tokens: np.ndarray, alphabet: list[str]) -> CtcDecodeResult:
    flat = tokens.reshape(-1)
    total_steps = int(flat.shape[0])
    max_idx = len(alphabet)
    pieces: list[str] = []
    chars: list[DecodedChar] = []
    previous = 0
    for step, token in enumerate(flat.tolist()):
        label = int(token)
        if 0 < label <= max_idx:
            if label != previous:
                piece = alphabet[label - 1]
                pieces.append(piece)
                chars.append(DecodedChar(text=piece, start_step=step, end_step=step + 1))
            elif chars:
                last = chars[-1]
                chars[-1] = DecodedChar(text=last.text, start_step=last.start_step, end_step=step + 1)
        previous = label
    return CtcDecodeResult(text="".join(pieces), chars=chars, total_steps=total_steps)


def decode_ctc(tokens: np.ndarray, alphabet: list[str]) -> str:
    return decode_ctc_with_steps(tokens, alphabet).text


def _proportional_char_boxes(text: str, left: float, top: float, right: float, bottom: float) -> list[TextBox]:
    weights = [0.4 if ch.isspace() else (0.55 if ord(ch) <= 0x7F else 1.0) for ch in text]
    total = max(1.0, sum(weights))
    width = max(1.0, right - left)
    acc = 0.0
    out: list[TextBox] = []
    for w in weights:
        x0 = left + width * (acc / total)
        acc += w
        x1 = left + width * (acc / total)
        out.append(TextBox(x0, top, max(x1, x0 + 1.0), bottom))
    return out


def map_char_boxes(
    decoded: CtcDecodeResult,
    region: Region,
    resized_width: int,
    padded_width: int,
    offset_x: int = 0,
    offset_y: int = 0,
) -> list[TextBox]:
    """Map CTC character timesteps to full-screen TextBoxes using Voronoi midpoints."""
    if not decoded.text:
        return []
    raw_top = float(region.line_bounds[0] + offset_y)
    raw_bottom = max(raw_top + 2.0, float(region.line_bounds[1] + offset_y))
    raw_height = max(4.0, raw_bottom - raw_top)
    crop_top = float(region.crop.top + offset_y)
    crop_bottom = float(region.crop.bottom + offset_y)
    crop_left = float(region.crop.left + offset_x)
    crop_right = float(region.crop.right + offset_x)

    top = max(crop_top, raw_top - raw_height * 0.24)
    bottom = max(top + 2.0, min(crop_bottom, raw_bottom + raw_height * 0.28))
    h_margin = raw_height * 0.28
    ink_left = max(crop_left, float(region.ink_horizontal_bounds[0] + offset_x) - h_margin)
    ink_right = max(ink_left + 2.0, min(crop_right, float(region.ink_horizontal_bounds[1] + offset_x) + h_margin))
    crop_width = max(1.0, float(region.crop.width))
    line_height = max(4.0, bottom - top)

    if not decoded.chars or decoded.total_steps <= 0 or resized_width <= 0 or padded_width <= 0:
        return _proportional_char_boxes(decoded.text, ink_left, top, ink_right, bottom)

    active_steps = max(1.0, float(decoded.total_steps) * float(resized_width) / float(padded_width))
    centers: list[float] = []
    for dc in decoded.chars:
        mid_step = (dc.start_step + dc.end_step) * 0.5
        frac = max(0.0, min(1.0, mid_step / active_steps))
        centers.append(max(ink_left, min(ink_right, crop_left + frac * crop_width)))

    est_half_char = max(2.0, line_height * 0.48)
    max_half_span = max(4.0, line_height * 0.85)
    boxes: list[TextBox] = []
    last_idx = len(decoded.chars) - 1
    for i, dc in enumerate(decoded.chars):
        c = centers[i]
        if i == 0:
            left = min(ink_left, c)
        else:
            mid = (centers[i - 1] + c) * 0.5
            left = max(ink_left, max(mid, c - max_half_span))
        if i == last_idx:
            right = min(crop_right, max(ink_right, c + est_half_char * 0.5))
        else:
            mid = (c + centers[i + 1]) * 0.5
            right = min(ink_right, min(mid, c + max_half_span))
        safe_right = max(left + 1.0, right)

        sub_len = len(dc.text)
        if sub_len <= 1:
            boxes.append(TextBox(left, top, safe_right, bottom))
        else:
            step_w = (safe_right - left) / float(sub_len)
            for k in range(sub_len):
                boxes.append(TextBox(left + k * step_w, top, left + (k + 1) * step_w, bottom))
    return boxes


def _compute_line_ink_density(crop_rgb: np.ndarray) -> float | None:
    h, w = crop_rgb.shape[:2]
    if w < 8 or h < 6:
        return None
    step_x = max(1, w // 180)
    step_y = max(1, h // 24)
    sampled = crop_rgb[::step_y, ::step_x]
    # Rec.601 luma
    luma = (
        sampled[:, :, 0].astype(np.int32) * 77
        + sampled[:, :, 1].astype(np.int32) * 150
        + sampled[:, :, 2].astype(np.int32) * 29
    ) >> 8
    bg_luma = int((luma[0, :].sum() + luma[-1, :].sum()) // (2 * luma.shape[1]))
    ink_mask = np.abs(luma - bg_luma) >= 42
    col_ink = ink_mask.sum(axis=0)
    active_cols = int((col_ink > 0).sum())
    if active_cols < 4:
        return None
    return float(col_ink[col_ink > 0].sum()) / float(active_cols * luma.shape[0])


def _encode_det_input(image_rgb: Image.Image) -> np.ndarray:
    scale = min(1.0, _DET_MAX_SIDE / float(max(image_rgb.width, image_rgb.height)))
    width = _align_dim(image_rgb.width * scale)
    height = _align_dim(image_rgb.height * scale)
    resized = image_rgb.resize((width, height), Image.Resampling.BILINEAR)
    arr = np.asarray(resized, dtype=np.float32) / 255.0
    # Convert RGB -> BGR to match PaddleOCR training normalization
    bgr = arr[:, :, ::-1].transpose(2, 0, 1)
    norm = (bgr - _DET_MEAN) / _DET_STD
    return np.ascontiguousarray(norm[None, :, :, :], dtype=np.float32)


def _encode_rec_input_with_meta(crop_rgb: Image.Image) -> tuple[np.ndarray, int, int]:
    height = 48
    width = max(1, min(1536, math.ceil(crop_rgb.width * height / max(1, crop_rgb.height))))
    padded_width = max(64, ((width + 31) // 32) * 32)
    resized = crop_rgb.resize((width, height), Image.Resampling.BILINEAR)
    arr = np.asarray(resized, dtype=np.float32) / 255.0
    bgr = (arr[:, :, ::-1].transpose(2, 0, 1) - _REC_MEAN) / _REC_STD
    tensor = np.zeros((1, 3, height, padded_width), dtype=np.float32)
    tensor[0, :, :, :width] = bgr
    return tensor, width, padded_width


def _encode_rec_input(crop_rgb: Image.Image) -> np.ndarray:
    tensor, _, _ = _encode_rec_input_with_meta(crop_rgb)
    return tensor


class PaddleOcrEngine:
    """Lazy-loaded PP-OCRv5_mobile ONNX engine with idle auto-unload."""

    def __init__(
        self,
        model_dir: Path | None = None,
        idle_unload_sec: float = 300.0,
    ) -> None:
        self._explicit_model_dir = model_dir
        self._idle_unload_sec = max(0.0, float(idle_unload_sec))
        self._lock = threading.Lock()
        self._det_session = None
        self._det_input_name: str | None = None
        self._rec_session = None
        self._rec_input_name: str | None = None
        self._alphabet: list[str] | None = None
        self._unload_timer: threading.Timer | None = None

    @property
    def is_loaded(self) -> bool:
        with self._lock:
            return self._det_session is not None and self._rec_session is not None

    def is_available(self) -> bool:
        model_dir = self._explicit_model_dir or resolve_paddle_model_dir()
        if model_dir is None:
            return False
        try:
            import onnxruntime  # noqa: F401
        except Exception:
            return False
        return True

    def _ensure_loaded_locked(self) -> None:
        if self._det_session is not None and self._rec_session is not None and self._alphabet is not None:
            return

        model_dir = self._explicit_model_dir or resolve_paddle_model_dir()
        if model_dir is None:
            raise FileNotFoundError("PP-OCRv5 model files (det.onnx, rec.onnx, dict.txt) not found.")

        import onnxruntime as ort

        try:
            ort.set_default_logger_severity(3)
        except Exception:
            pass

        t0 = time.perf_counter()
        sess_opts = ort.SessionOptions()
        sess_opts.log_severity_level = 3
        cpu_count = os.cpu_count() or 4
        # Use up to 8 threads on modern multi-core CPUs (~39% faster rec on 12-thread CPUs)
        sess_opts.intra_op_num_threads = min(8, max(4, (cpu_count * 2) // 3))
        sess_opts.inter_op_num_threads = 1
        sess_opts.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_ALL

        providers = ["CPUExecutionProvider"]
        alphabet = (model_dir / "dict.txt").read_text(encoding="utf-8").splitlines()
        alphabet.append(" ")

        det_session = ort.InferenceSession(str(model_dir / "det.onnx"), sess_options=sess_opts, providers=providers)
        try:
            rec_session = ort.InferenceSession(
                str(model_dir / "rec.onnx"),
                sess_options=sess_opts,
                providers=providers,
            )
        except Exception:
            del det_session
            raise

        self._det_session = det_session
        self._det_input_name = det_session.get_inputs()[0].name
        self._rec_session = rec_session
        self._rec_input_name = rec_session.get_inputs()[0].name
        self._alphabet = alphabet

        load_ms = int((time.perf_counter() - t0) * 1000)
        LOGGER.info(
            "PP-OCRv5_mobile models loaded from %s in %dms (threads=%d).",
            model_dir,
            load_ms,
            sess_opts.intra_op_num_threads,
        )

    def _reset_idle_timer_locked(self) -> None:
        if self._unload_timer is not None:
            self._unload_timer.cancel()
            self._unload_timer = None
        if self._idle_unload_sec > 0:
            timer = threading.Timer(self._idle_unload_sec, self._on_idle_timeout)
            timer.daemon = True
            timer.start()
            self._unload_timer = timer

    def _on_idle_timeout(self) -> None:
        with self._lock:
            if self._det_session is None and self._rec_session is None:
                return
            self._unload_locked()
            LOGGER.info("PP-OCRv5 idle timeout (%.0fs) reached; unloaded models to free RAM.", self._idle_unload_sec)

    def _unload_locked(self) -> None:
        if self._unload_timer is not None:
            self._unload_timer.cancel()
            self._unload_timer = None
        self._det_session = None
        self._det_input_name = None
        self._rec_session = None
        self._rec_input_name = None
        self._alphabet = None
        gc.collect()

    def unload(self) -> None:
        with self._lock:
            self._unload_locked()

    def recognize(self, image: Image.Image) -> str | None:
        return self.recognize_streaming(image, on_chunk=None, abort_if=None)

    def recognize_streaming(
        self,
        image: Image.Image,
        on_chunk: Callable[[str], None] | None = None,
        abort_if: Callable[[], bool] | None = None,
    ) -> str | None:
        doc = self.recognize_document_streaming(
            image,
            crop_origin=(0, 0),
            on_doc_chunk=(lambda d: on_chunk(d.text)) if on_chunk is not None else None,
            abort_if=abort_if,
        )
        return doc.text if doc and doc.text else None

    def recognize_document_streaming(
        self,
        image: Image.Image,
        crop_origin: tuple[int, int] = (0, 0),
        on_doc_chunk: Callable[[OcrDocument], None] | None = None,
        abort_if: Callable[[], bool] | None = None,
    ) -> OcrDocument | None:
        """Recognize text top-to-bottom with 1:1 per-char full-screen boxes, emitting chunks early."""
        offset_x, offset_y = crop_origin
        with self._lock:
            t_start = time.perf_counter()
            self._ensure_loaded_locked()
            t_loaded = time.perf_counter()
            if abort_if and abort_if():
                self._reset_idle_timer_locked()
                return None

            # Composite transparent images on white background and ensure RGB
            if image.mode == "RGBA":
                bg = Image.new("RGB", image.size, (255, 255, 255))
                bg.paste(image, mask=image.split()[3])
                rgb_img = bg
            elif image.mode != "RGB":
                rgb_img = image.convert("RGB")
            else:
                rgb_img = image

            det_input = _encode_det_input(rgb_img)
            det_out = self._det_session.run(None, {self._det_input_name: det_input})[0]
            scores = np.squeeze(det_out, axis=(0, 1))
            regions = extract_text_regions(scores, rgb_img.width, rgb_img.height)
            t_det = time.perf_counter()

            all_lines: list[OcrLine] = []
            pending_lines: list[OcrLine] = []
            emitted_docs: list[OcrDocument] = []
            first_chunk_ms: int | None = None
            line_idx_cursor = 0

            def _flush_pending() -> None:
                nonlocal first_chunk_ms, line_idx_cursor
                if not pending_lines:
                    return
                doc_chunk = join_ocr_lines_with_boxes(pending_lines, start_line_index=line_idx_cursor)
                line_idx_cursor += len(pending_lines)
                pending_lines.clear()
                if not doc_chunk.text:
                    return
                emitted_docs.append(doc_chunk)
                if first_chunk_ms is None:
                    first_chunk_ms = int((time.perf_counter() - t_start) * 1000)
                if on_doc_chunk is not None:
                    on_doc_chunk(doc_chunk)

            for reg in regions:
                if abort_if and abort_if():
                    self._reset_idle_timer_locked()
                    return None
                box = reg.crop
                crop = rgb_img.crop((box.left, box.top, box.right, box.bottom))
                rec_input, resized_w, padded_w = _encode_rec_input_with_meta(crop)
                rec_out = self._rec_session.run(None, {self._rec_input_name: rec_input})[0]
                if rec_out.ndim == 3:
                    tokens = np.argmax(rec_out, axis=2)
                else:
                    tokens = rec_out
                decoded = decode_ctc_with_steps(tokens, self._alphabet)
                if not decoded.text.strip():
                    continue
                char_boxes = map_char_boxes(
                    decoded=decoded,
                    region=reg,
                    resized_width=resized_w,
                    padded_width=padded_w,
                    offset_x=offset_x,
                    offset_y=offset_y,
                )
                ink_density = _compute_line_ink_density(np.asarray(crop, dtype=np.uint8))
                ocr_line = OcrLine(
                    text=decoded.text,
                    v_bounds=reg.line_bounds,
                    h_bounds=reg.ink_horizontal_bounds,
                    ink_density=ink_density,
                    char_boxes=char_boxes,
                )
                all_lines.append(ocr_line)

                if on_doc_chunk is not None:
                    pending_lines.append(ocr_line)
                    pending_chars = sum(len(item.text) for item in pending_lines)
                    tail = decoded.text.rstrip()
                    ends_sentence = tail.endswith(("。", "！", "？", "!", "?", "；", ";", "：", ":"))
                    ends_clause = ends_sentence or tail.endswith(("，", ",", "、"))
                    if first_chunk_ms is None:
                        # Sentence-safe fast first chunk: wait 1-2 extra lines if mid-sentence
                        if (
                            (ends_sentence and pending_chars >= 12)
                            or (ends_clause and pending_chars >= 45)
                            or pending_chars >= 95
                            or len(pending_lines) >= 4
                        ):
                            _flush_pending()
                    else:
                        if (
                            (ends_sentence and pending_chars >= 90)
                            or (ends_clause and pending_chars >= 160)
                            or pending_chars >= 240
                            or len(pending_lines) >= 7
                        ):
                            _flush_pending()

            if on_doc_chunk is not None:
                if not (abort_if and abort_if()):
                    _flush_pending()
                merged_doc = _concat_ocr_documents(emitted_docs)
            else:
                merged_doc = join_ocr_lines_with_boxes(all_lines)

            t_done = time.perf_counter()
            self._reset_idle_timer_locked()

            LOGGER.info(
                "PP-OCRv5 recognized %d chars in %d lines (load=%dms, det=%dms, ttft=%dms, rec+fmt=%dms, total=%dms).",
                len(merged_doc.text),
                len(all_lines),
                int((t_loaded - t_start) * 1000),
                int((t_det - t_loaded) * 1000),
                first_chunk_ms if first_chunk_ms is not None else int((t_done - t_start) * 1000),
                int((t_done - t_det) * 1000),
                int((t_done - t_start) * 1000),
            )
            return merged_doc if merged_doc.text else None


def _concat_ocr_documents(docs: list[OcrDocument]) -> OcrDocument:
    if not docs:
        return OcrDocument("", [], [])
    if len(docs) == 1:
        return docs[0]
    chars: list[str] = []
    boxes: list[TextBox | None] = []
    line_indices: list[int] = []
    for idx, d in enumerate(docs):
        if idx > 0 and chars:
            chars.append("\n")
            boxes.append(None)
            line_indices.append(-1)
        chars.extend(d.text)
        boxes.extend(d.char_boxes)
        line_indices.extend(d.line_indices)
    return OcrDocument("".join(chars), boxes, line_indices)
