"""Full-screen screenshot region selection and frozen-screen highlight reading overlay.

Supports two modes on the persistent TkUiHost thread:
1. `ScreenshotOverlay`: lightweight drag-to-capture overlay (used by Alt+E save screenshot
   and Alt+R when highlight reading is disabled).
2. `HighlightReadingOverlay`: manual drag-to-capture that seamlessly transitions in-place
   into a 1:1 razor-sharp frozen-screen reading layer with:
   - Sub-millisecond soft translucent rounded-pill clause highlights (alpha-compositing
     only the tiny 1-2 line strip via Pillow + ImageTk, zero full-screen redraw lag).
   - Click active highlighted clause (or Space / empty space inside box) -> pause / resume.
   - Click any other clause -> instant jump & continue reading ("点哪读哪").
   - Left / Right arrow keys -> step previous / next clause.
   - Click outside crop box / Right-click / Esc / MouseWheel / natural finish -> instant exit.
"""

from __future__ import annotations

import ctypes
import logging
import threading
import tkinter as tk
from typing import Callable, TYPE_CHECKING

from PIL import Image, ImageDraw, ImageGrab, ImageTk

from .highlight_aligner import InteractiveClause, TextBox, hit_test_clause

if TYPE_CHECKING:
    from .ui_host import TkUiHost

LOGGER = logging.getLogger(__name__)
_USER32 = ctypes.windll.user32
_SM_XVIRTUALSCREEN = 76
_SM_YVIRTUALSCREEN = 77
_SM_CXVIRTUALSCREEN = 78
_SM_CYVIRTUALSCREEN = 79


class ScreenshotOverlay:
    def __init__(
        self,
        on_capture: Callable[[Image.Image | None], None],
        ui_host: TkUiHost | None = None,
    ) -> None:
        self._on_capture = on_capture
        self._ui_host = ui_host
        self._window: tk.Tk | tk.Toplevel | None = None
        self._owns_root = False
        self._canvas: tk.Canvas | None = None
        self._full_image: Image.Image | None = None
        self._start_x = 0
        self._start_y = 0
        self._rect_id: int | None = None
        self._thread: threading.Thread | None = None
        self._lock = threading.Lock()
        self._finished = False
        self._virtual_left = 0
        self._virtual_top = 0
        self._virtual_width = 0
        self._virtual_height = 0
        self._scale_x = 1.0
        self._scale_y = 1.0

    def start(self) -> None:
        with self._lock:
            if self._thread and self._thread.is_alive():
                return
            self._thread = threading.Thread(target=self._capture_and_open, daemon=True)
            self._thread.start()

    def _capture_and_open(self) -> None:
        try:
            self._full_image = ImageGrab.grab(all_screens=True)
        except Exception:
            LOGGER.exception("Failed to grab full screen image.")
            self._invoke_callback(None)
            return

        self._virtual_left, self._virtual_top, self._virtual_width, self._virtual_height = (
            _get_virtual_screen_bounds()
        )
        if self._virtual_width <= 0 or self._virtual_height <= 0:
            self._virtual_left = 0
            self._virtual_top = 0
            self._virtual_width = self._full_image.width
            self._virtual_height = self._full_image.height

        self._scale_x = self._full_image.width / max(self._virtual_width, 1)
        self._scale_y = self._full_image.height / max(self._virtual_height, 1)
        LOGGER.info(
            "Screenshot overlay initialized: logical_bounds=(%s,%s,%s,%s) image_size=(%s,%s) scale=(%.3f, %.3f)",
            self._virtual_left,
            self._virtual_top,
            self._virtual_width,
            self._virtual_height,
            self._full_image.width,
            self._full_image.height,
            self._scale_x,
            self._scale_y,
        )

        if self._ui_host is not None:
            posted = self._ui_host.post(self._open_as_toplevel)
            if not posted:
                self._invoke_callback(None)
        else:
            self._open_standalone()

    def _open_as_toplevel(self, root: tk.Tk) -> None:
        try:
            win = tk.Toplevel(root)
            self._owns_root = False
            self._setup_window(win)
        except Exception:
            LOGGER.exception("Failed to open screenshot overlay on TkUiHost.")
            self._invoke_callback(None)

    def _open_standalone(self) -> None:
        try:
            root = tk.Tk()
            self._owns_root = True
            self._setup_window(root)
            root.mainloop()
        except Exception:
            LOGGER.exception("Failed to open standalone screenshot overlay.")
            self._invoke_callback(None)

    def _setup_window(self, win: tk.Tk | tk.Toplevel) -> None:
        self._window = win
        win.overrideredirect(True)
        win.attributes("-alpha", 0.3)
        win.configure(cursor="cross", bg="black")
        win.attributes("-topmost", True)
        win.geometry(
            f"{self._virtual_width}x{self._virtual_height}"
            f"{self._virtual_left:+d}{self._virtual_top:+d}"
        )

        win.lift()
        win.focus_force()

        self._canvas = tk.Canvas(win, highlightthickness=0, bg="black")
        self._canvas.pack(fill=tk.BOTH, expand=True)

        win.bind("<ButtonPress-1>", self._on_mouse_down)
        win.bind("<B1-Motion>", self._on_mouse_drag)
        win.bind("<ButtonRelease-1>", self._on_mouse_up)
        win.bind("<Escape>", lambda _e: self._cancel())

    def _on_mouse_down(self, event: tk.Event) -> None:
        self._start_x = event.x_root
        self._start_y = event.y_root
        if self._canvas:
            self._rect_id = self._canvas.create_rectangle(
                *self._to_canvas_point(self._start_x, self._start_y),
                *self._to_canvas_point(self._start_x, self._start_y),
                outline="red",
                width=2,
                fill="",
            )

    def _on_mouse_drag(self, event: tk.Event) -> None:
        if self._canvas and self._rect_id:
            cur_x, cur_y = event.x_root, event.y_root
            start_canvas_x, start_canvas_y = self._to_canvas_point(self._start_x, self._start_y)
            cur_canvas_x, cur_canvas_y = self._to_canvas_point(cur_x, cur_y)
            self._canvas.coords(
                self._rect_id,
                start_canvas_x,
                start_canvas_y,
                cur_canvas_x,
                cur_canvas_y,
            )

    def _on_mouse_up(self, event: tk.Event) -> None:
        end_x, end_y = event.x_root, event.y_root
        logical_x1 = min(self._start_x, end_x)
        logical_y1 = min(self._start_y, end_y)
        logical_x2 = max(self._start_x, end_x)
        logical_y2 = max(self._start_y, end_y)

        if (logical_x2 - logical_x1) < 10 or (logical_y2 - logical_y1) < 10:
            self._cancel()
            return

        if self._full_image is None:
            self._cancel()
            return

        x1, y1 = self._to_capture_point(logical_x1, logical_y1)
        x2, y2 = self._to_capture_point(logical_x2, logical_y2)
        region = (
            max(0, min(x1, self._full_image.width)),
            max(0, min(y1, self._full_image.height)),
            max(0, min(x2, self._full_image.width)),
            max(0, min(y2, self._full_image.height)),
        )
        try:
            cropped = self._full_image.crop(region)
            self._invoke_callback(cropped)
        except Exception:
            LOGGER.exception("Failed to crop image.")
            self._invoke_callback(None)
        finally:
            self._close_window()

    def _cancel(self) -> None:
        self._invoke_callback(None)
        self._close_window()

    def _close_window(self) -> None:
        win = self._window
        self._window = None
        if win is not None:
            try:
                if self._owns_root:
                    win.quit()
                else:
                    win.destroy()
            except Exception:
                pass
        self._full_image = None

    def _to_canvas_point(self, x_root: int, y_root: int) -> tuple[int, int]:
        return x_root - self._virtual_left, y_root - self._virtual_top

    def _to_capture_point(self, x_root: int, y_root: int) -> tuple[int, int]:
        logical_x = x_root - self._virtual_left
        logical_y = y_root - self._virtual_top
        return round(logical_x * self._scale_x), round(logical_y * self._scale_y)

    def _invoke_callback(self, image: Image.Image | None) -> None:
        with self._lock:
            if self._finished:
                return
            self._finished = True
        if image is not None:
            try:
                ctypes.windll.user32.MessageBeep(0)
            except Exception:
                pass

        threading.Thread(target=self._on_capture, args=(image,), daemon=True).start()


class HighlightReadingOverlay:
    """Manual drag-box overlay that stays frozen for synchronized clause highlight & click-to-read."""

    def __init__(
        self,
        ui_host: TkUiHost,
        on_crop_confirmed: Callable[[Image.Image, tuple[int, int], HighlightReadingOverlay], None],
        on_cancel_selection: Callable[[], None],
        on_toggle_pause: Callable[[], None],
        on_jump_clause: Callable[[int], None],
        on_step_clause: Callable[[int], None],
        on_dismiss: Callable[[], None],
    ) -> None:
        self._ui_host = ui_host
        self._on_crop_confirmed = on_crop_confirmed
        self._on_cancel_selection = on_cancel_selection
        self._on_toggle_pause = on_toggle_pause
        self._on_jump_clause = on_jump_clause
        self._on_step_clause = on_step_clause
        self._on_dismiss = on_dismiss

        self._lock = threading.Lock()
        self._closed = False
        self._reading_mode = False
        self._window: tk.Toplevel | None = None
        self._canvas: tk.Canvas | None = None

        self._full_image: Image.Image | None = None
        self._display_image: Image.Image | None = None
        self._bg_photo: ImageTk.PhotoImage | None = None
        self._highlight_photos: list[ImageTk.PhotoImage] = []
        self._highlight_canvas_ids: list[int] = []

        self._virtual_left = 0
        self._virtual_top = 0
        self._virtual_width = 0
        self._virtual_height = 0
        self._scale_x = 1.0
        self._scale_y = 1.0

        self._start_x = 0
        self._start_y = 0
        self._rect_id: int | None = None
        self._crop_bitmap_rect: tuple[int, int, int, int] = (0, 0, 0, 0)
        self._is_dark_crop = False

        self._clauses: list[InteractiveClause] = []
        self._active_clause_idx: int = -1
        self._active_boxes: list[TextBox] = []
        self._paused = False
        self._current_cursor = "cross"

    def start(self) -> None:
        threading.Thread(target=self._capture_and_open, name="tts-highlight-grab", daemon=True).start()

    def add_clauses(self, new_clauses: list[InteractiveClause]) -> None:
        if not new_clauses:
            return
        with self._lock:
            if self._closed:
                return
            self._clauses.extend(new_clauses)

    def set_highlight(self, global_clause_idx: int, boxes: list[TextBox]) -> None:
        with self._lock:
            if self._closed or not self._reading_mode:
                return
            self._active_clause_idx = global_clause_idx
            self._active_boxes = list(boxes)
            paused = self._paused
        self._ui_host.post(lambda _r, b=list(boxes), p=paused: self._render_highlight_on_ui(b, p))

    def set_paused(self, paused: bool) -> None:
        with self._lock:
            if self._closed or not self._reading_mode:
                return
            self._paused = paused
            boxes = list(self._active_boxes)
        self._ui_host.post(lambda _r, b=boxes, p=paused: self._render_highlight_on_ui(b, p))

    def close(self) -> None:
        with self._lock:
            if self._closed:
                return
            self._closed = True
        self._ui_host.post(lambda _r: self._destroy_on_ui())

    # ------------------------------------------------------------------
    # Internal Capture & Window Setup
    # ------------------------------------------------------------------

    def _capture_and_open(self) -> None:
        try:
            full_img = ImageGrab.grab(all_screens=True).convert("RGB")
        except Exception:
            LOGGER.exception("Failed to grab full screen image for highlight overlay.")
            self._on_cancel_selection()
            return

        v_left, v_top, v_w, v_h = _get_virtual_screen_bounds()
        if v_w <= 0 or v_h <= 0:
            v_left, v_top, v_w, v_h = 0, 0, full_img.width, full_img.height

        with self._lock:
            if self._closed:
                return
            self._full_image = full_img
            self._virtual_left = v_left
            self._virtual_top = v_top
            self._virtual_width = v_w
            self._virtual_height = v_h
            self._scale_x = full_img.width / max(v_w, 1)
            self._scale_y = full_img.height / max(v_h, 1)

        LOGGER.info(
            "Highlight overlay initialized: logical_bounds=(%s,%s,%s,%s) image_size=(%s,%s) scale=(%.3f, %.3f)",
            v_left,
            v_top,
            v_w,
            v_h,
            full_img.width,
            full_img.height,
            self._scale_x,
            self._scale_y,
        )
        if not self._ui_host.post(self._open_selection_on_ui):
            self._on_cancel_selection()

    def _open_selection_on_ui(self, root: tk.Tk) -> None:
        with self._lock:
            if self._closed:
                return
        try:
            win = tk.Toplevel(root)
            self._window = win
            win.overrideredirect(True)
            win.attributes("-alpha", 0.3)
            win.configure(cursor="cross", bg="black")
            win.attributes("-topmost", True)
            win.geometry(
                f"{self._virtual_width}x{self._virtual_height}"
                f"{self._virtual_left:+d}{self._virtual_top:+d}"
            )
            win.lift()
            win.focus_force()

            canvas = tk.Canvas(win, highlightthickness=0, bg="black")
            canvas.pack(fill=tk.BOTH, expand=True)
            self._canvas = canvas
            self._current_cursor = "cross"

            win.bind("<ButtonPress-1>", self._on_left_down)
            win.bind("<B1-Motion>", self._on_left_drag)
            win.bind("<ButtonRelease-1>", self._on_left_up)
            win.bind("<ButtonPress-3>", lambda _e: self._handle_exit_action())
            win.bind("<Escape>", lambda _e: self._handle_exit_action())
            win.bind("<MouseWheel>", self._on_mouse_wheel)
            win.bind("<Motion>", self._on_mouse_move)
            win.bind("<space>", self._on_space_key)
            win.bind("<Left>", self._on_left_key)
            win.bind("<Right>", self._on_right_key)
        except Exception:
            LOGGER.exception("Failed to open highlight overlay window.")
            self._destroy_on_ui()
            self._on_cancel_selection()

    # ------------------------------------------------------------------
    # Mouse & Keyboard Handlers
    # ------------------------------------------------------------------

    def _on_left_down(self, event: tk.Event) -> None:
        if self._reading_mode:
            self._handle_reading_click(event)
            return
        self._start_x = event.x_root
        self._start_y = event.y_root
        if self._canvas:
            cx, cy = self._to_canvas_point(self._start_x, self._start_y)
            self._rect_id = self._canvas.create_rectangle(
                cx, cy, cx, cy,
                outline="#38BDF8",
                width=2,
                fill="",
            )

    def _on_left_drag(self, event: tk.Event) -> None:
        if self._reading_mode or not self._canvas or not self._rect_id:
            return
        sx, sy = self._to_canvas_point(self._start_x, self._start_y)
        cx, cy = self._to_canvas_point(event.x_root, event.y_root)
        self._canvas.coords(self._rect_id, sx, sy, cx, cy)

    def _on_left_up(self, event: tk.Event) -> None:
        if self._reading_mode:
            return
        logical_x1 = min(self._start_x, event.x_root)
        logical_y1 = min(self._start_y, event.y_root)
        logical_x2 = max(self._start_x, event.x_root)
        logical_y2 = max(self._start_y, event.y_root)

        if (logical_x2 - logical_x1) < 10 or (logical_y2 - logical_y1) < 10 or self._full_image is None:
            self._handle_exit_action()
            return

        x1, y1 = self._to_capture_point(logical_x1, logical_y1)
        x2, y2 = self._to_capture_point(logical_x2, logical_y2)
        x1 = max(0, min(x1, self._full_image.width))
        y1 = max(0, min(y1, self._full_image.height))
        x2 = max(0, min(x2, self._full_image.width))
        y2 = max(0, min(y2, self._full_image.height))
        if (x2 - x1) < 8 or (y2 - y1) < 8:
            self._handle_exit_action()
            return

        try:
            cropped = self._full_image.crop((x1, y1, x2, y2))
        except Exception:
            LOGGER.exception("Failed to crop image in highlight overlay.")
            self._handle_exit_action()
            return

        self._enter_frozen_reading_mode(
            crop_bitmap_rect=(x1, y1, x2, y2),
            crop_canvas_rect=(
                *self._to_canvas_point(logical_x1, logical_y1),
                *self._to_canvas_point(logical_x2, logical_y2),
            ),
            cropped=cropped,
        )

        try:
            ctypes.windll.user32.MessageBeep(0)
        except Exception:
            pass

        threading.Thread(
            target=self._on_crop_confirmed,
            args=(cropped, (x1, y1), self),
            name="tts-highlight-ocr",
            daemon=True,
        ).start()

    def _enter_frozen_reading_mode(
        self,
        crop_bitmap_rect: tuple[int, int, int, int],
        crop_canvas_rect: tuple[int, int, int, int],
        cropped: Image.Image,
    ) -> None:
        if self._window is None or self._canvas is None or self._full_image is None:
            return

        self._crop_bitmap_rect = crop_bitmap_rect
        self._is_dark_crop = _estimate_is_dark(cropped)

        # Prepare crisp 1:1 display image matching canvas logical dimensions
        if (
            self._full_image.width == self._virtual_width
            and self._full_image.height == self._virtual_height
        ):
            display_img = self._full_image
        else:
            display_img = self._full_image.resize(
                (self._virtual_width, self._virtual_height),
                Image.Resampling.BILINEAR,
            )
        self._display_image = display_img

        # Bake dimmed exterior + 100% crisp interior once (~20ms)
        dim_lut = [int(v * 0.62) for v in range(256)] * 3
        bg_img = display_img.point(dim_lut)
        cx1 = max(0, min(crop_canvas_rect[0], self._virtual_width))
        cy1 = max(0, min(crop_canvas_rect[1], self._virtual_height))
        cx2 = max(cx1 + 1, min(crop_canvas_rect[2], self._virtual_width))
        cy2 = max(cy1 + 1, min(crop_canvas_rect[3], self._virtual_height))
        bg_img.paste(display_img.crop((cx1, cy1, cx2, cy2)), (cx1, cy1))

        # Subtle clean border around selected area (zero clutter text/buttons)
        draw = ImageDraw.Draw(bg_img)
        border_color = (56, 189, 248) if not self._is_dark_crop else (125, 211, 252)
        draw.rectangle((cx1, cy1, cx2 - 1, cy2 - 1), outline=border_color, width=2)

        self._bg_photo = ImageTk.PhotoImage(bg_img)
        self._canvas.delete("all")
        self._canvas.create_image(0, 0, anchor=tk.NW, image=self._bg_photo)
        self._window.attributes("-alpha", 1.0)
        self._set_cursor("arrow")
        self._window.lift()
        self._window.focus_force()

        with self._lock:
            self._reading_mode = True

    def _handle_reading_click(self, event: tk.Event) -> None:
        bx, by = self._to_capture_point(event.x_root, event.y_root)
        x1, y1, x2, y2 = self._crop_bitmap_rect
        # Choice 1.A: left-click outside the selected crop box -> immediately exit & stop reading
        if not (x1 <= bx <= x2 and y1 <= by <= y2):
            self._handle_exit_action()
            return

        with self._lock:
            clauses = list(self._clauses)
            active_idx = self._active_clause_idx

        hit = hit_test_clause(clauses, float(bx), float(by), v_pad=6.0, h_pad=4.0)
        if hit is not None:
            if hit.global_index == active_idx:
                threading.Thread(target=self._on_toggle_pause, daemon=True).start()
            else:
                threading.Thread(target=self._on_jump_clause, args=(hit.global_index,), daemon=True).start()
        else:
            # Clicking whitespace inside crop box toggles pause safely
            threading.Thread(target=self._on_toggle_pause, daemon=True).start()

    def _on_mouse_move(self, event: tk.Event) -> None:
        if not self._reading_mode:
            return
        bx, by = self._to_capture_point(event.x_root, event.y_root)
        x1, y1, x2, y2 = self._crop_bitmap_rect
        if not (x1 <= bx <= x2 and y1 <= by <= y2):
            self._set_cursor("arrow")
            return
        with self._lock:
            clauses = list(self._clauses)
        hit = hit_test_clause(clauses, float(bx), float(by), v_pad=6.0, h_pad=4.0)
        self._set_cursor("hand2" if hit is not None else "arrow")

    def _on_mouse_wheel(self, _event: tk.Event) -> None:
        if self._reading_mode:
            self._handle_exit_action()

    def _on_space_key(self, _event: tk.Event) -> None:
        if self._reading_mode:
            threading.Thread(target=self._on_toggle_pause, daemon=True).start()

    def _on_left_key(self, _event: tk.Event) -> None:
        if self._reading_mode:
            threading.Thread(target=self._on_step_clause, args=(-1,), daemon=True).start()

    def _on_right_key(self, _event: tk.Event) -> None:
        if self._reading_mode:
            threading.Thread(target=self._on_step_clause, args=(1,), daemon=True).start()

    def _handle_exit_action(self) -> None:
        was_reading = False
        with self._lock:
            if self._closed:
                return
            was_reading = self._reading_mode
            self._closed = True
        self._destroy_on_ui()
        cb = self._on_dismiss if was_reading else self._on_cancel_selection
        threading.Thread(target=cb, daemon=True).start()

    # ------------------------------------------------------------------
    # Sub-Millisecond Soft Translucent Highlight Strip Rendering
    # ------------------------------------------------------------------

    def _render_highlight_on_ui(self, boxes: list[TextBox], paused: bool) -> None:
        if self._canvas is None or self._display_image is None or self._window is None:
            return

        for item_id in self._highlight_canvas_ids:
            try:
                self._canvas.delete(item_id)
            except Exception:
                pass
        self._highlight_canvas_ids.clear()
        self._highlight_photos.clear()

        if not boxes:
            return

        if paused:
            fill_rgba = (245, 158, 11, 84)
            outline_rgba = (245, 158, 11, 165)
        elif self._is_dark_crop:
            fill_rgba = (56, 189, 248, 92)
            outline_rgba = (125, 211, 252, 160)
        else:
            fill_rgba = (56, 189, 248, 72)
            outline_rgba = (14, 165, 233, 135)

        disp_w, disp_h = self._display_image.size
        inv_sx = 1.0 / max(self._scale_x, 1e-6)
        inv_sy = 1.0 / max(self._scale_y, 1e-6)

        for box in boxes:
            x1 = max(0, int(box.left * inv_sx) - 3)
            y1 = max(0, int(box.top * inv_sy) - 2)
            x2 = min(disp_w, int(round(box.right * inv_sx)) + 3)
            y2 = min(disp_h, int(round(box.bottom * inv_sy)) + 2)
            sw = x2 - x1
            sh = y2 - y1
            if sw < 4 or sh < 4:
                continue

            strip = self._display_image.crop((x1, y1, x2, y2)).convert("RGBA")
            veil = Image.new("RGBA", (sw, sh), (0, 0, 0, 0))
            vdraw = ImageDraw.Draw(veil)
            radius = min(5, max(2, sh // 4))
            vdraw.rounded_rectangle(
                (0, 0, sw - 1, sh - 1),
                radius=radius,
                fill=fill_rgba,
                outline=outline_rgba,
                width=1,
            )
            composited = Image.alpha_composite(strip, veil).convert("RGB")
            photo = ImageTk.PhotoImage(composited)
            cid = self._canvas.create_image(x1, y1, anchor=tk.NW, image=photo)
            self._highlight_photos.append(photo)
            self._highlight_canvas_ids.append(cid)

    def _set_cursor(self, cursor_name: str) -> None:
        if self._window is not None and cursor_name != self._current_cursor:
            try:
                self._window.configure(cursor=cursor_name)
                self._current_cursor = cursor_name
            except Exception:
                pass

    def _destroy_on_ui(self) -> None:
        win = self._window
        self._window = None
        self._canvas = None
        self._highlight_canvas_ids.clear()
        self._highlight_photos.clear()
        self._bg_photo = None
        self._display_image = None
        self._full_image = None
        if win is not None:
            try:
                if win.winfo_exists():
                    win.destroy()
            except Exception:
                pass

    def _to_canvas_point(self, x_root: int, y_root: int) -> tuple[int, int]:
        return x_root - self._virtual_left, y_root - self._virtual_top

    def _to_capture_point(self, x_root: int, y_root: int) -> tuple[int, int]:
        logical_x = x_root - self._virtual_left
        logical_y = y_root - self._virtual_top
        return round(logical_x * self._scale_x), round(logical_y * self._scale_y)


def _estimate_is_dark(img: Image.Image) -> bool:
    small = img.resize((32, 32), Image.Resampling.BILINEAR).convert("L")
    raw = small.tobytes()
    if not raw:
        return False
    return (sum(raw) / len(raw)) < 118.0


def _get_virtual_screen_bounds() -> tuple[int, int, int, int]:
    return (
        _USER32.GetSystemMetrics(_SM_XVIRTUALSCREEN),
        _USER32.GetSystemMetrics(_SM_YVIRTUALSCREEN),
        _USER32.GetSystemMetrics(_SM_CXVIRTUALSCREEN),
        _USER32.GetSystemMetrics(_SM_CYVIRTUALSCREEN),
    )
