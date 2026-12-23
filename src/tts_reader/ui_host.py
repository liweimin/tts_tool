"""Minimal persistent Tk UI host thread for the screenshot region overlay.

All Tkinter Toplevel overlays live on one dedicated Tcl interpreter thread and are
torn down strictly on that thread to avoid cross-thread Tcl_AsyncDelete aborts.
"""

from __future__ import annotations

import gc
import logging
import queue
import threading
import tkinter as tk
from typing import Callable

LOGGER = logging.getLogger(__name__)


class TkUiHost:
    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._thread: threading.Thread | None = None
        self._root: tk.Tk | None = None
        self._ready = threading.Event()
        self._stopping = False
        self._tasks: queue.Queue[Callable[[tk.Tk], None] | None] = queue.Queue()
        self._cleanups: list[Callable[[], None]] = []

    def start(self) -> None:
        with self._lock:
            if self._thread is not None and self._thread.is_alive():
                return
            self._stopping = False
            self._ready.clear()
            self._thread = threading.Thread(target=self._run, name="tts-tk-ui", daemon=True)
            self._thread.start()
        self._ready.wait(timeout=5.0)

    def register_cleanup(self, callback: Callable[[], None]) -> None:
        with self._lock:
            self._cleanups.append(callback)

    def post(self, callback: Callable[[tk.Tk], None]) -> bool:
        if self._stopping:
            return False
        if self._thread is None or not self._thread.is_alive():
            self.start()
        if self._root is None:
            return False
        self._tasks.put(callback)
        return True

    def stop(self) -> None:
        with self._lock:
            thread = self._thread
            if self._stopping:
                return
            self._stopping = True
        if thread is not None and thread.is_alive():
            self._tasks.put(None)
            thread.join(timeout=3.0)

    def _run_cleanups_on_ui_thread(self) -> None:
        with self._lock:
            cleanups = list(self._cleanups)
            self._cleanups.clear()
        for fn in cleanups:
            try:
                fn()
            except Exception:
                LOGGER.debug("UI cleanup callback error ignored.", exc_info=True)
        gc.collect()

    def _drain_queue(self) -> None:
        root = self._root
        if root is None:
            return
        while True:
            try:
                task = self._tasks.get_nowait()
            except queue.Empty:
                break
            if task is None:
                self._run_cleanups_on_ui_thread()
                try:
                    root.quit()
                except Exception:
                    pass
                return
            try:
                task(root)
            except Exception:
                LOGGER.exception("Unhandled error in TkUiHost UI task.")
        if self._root is not None and not self._stopping:
            root.after(10, self._drain_queue)

    def _run(self) -> None:
        root: tk.Tk | None = None
        try:
            root = tk.Tk()
            root.withdraw()
            self._root = root
            self._ready.set()

            root.after(10, self._drain_queue)
            root.mainloop()
        except Exception:
            LOGGER.exception("TkUiHost loop exited with error.")
        finally:
            self._ready.set()
            self._run_cleanups_on_ui_thread()
            target = self._root or root
            self._root = None
            root = None
            if target is not None:
                try:
                    target.destroy()
                except Exception:
                    pass
                if getattr(tk, "_default_root", None) is target:
                    tk._default_root = None
                del target
            while True:
                try:
                    self._tasks.get_nowait()
                except queue.Empty:
                    break
            gc.collect()
