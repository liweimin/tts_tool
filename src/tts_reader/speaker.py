"""Speech synthesis and playback engine (Edge-TTS + SAPI5 offline fallback).

Features:
- Streaming chunked playback with smart anti-orphan splitting (<=240 chars single-shot).
- Hardened Edge-TTS client (primary api.msedgeservices.com only, strict first-audio &
  total hard timeouts tuned from Android v0.3.9, single fresh-connection retry, and
  same-session fallback to SAPI5 without multi-screen lockout).
- Interactive Highlight Session support: collects Edge-TTS WordBoundary millisecond
  timings, syncs active clause highlights via MCI position polling, supports instant
  pause/resume, click-to-jump ("点哪读哪") with 0ms cached seek, and arrow-key stepping.
"""

from __future__ import annotations

import asyncio
import ctypes
from dataclasses import dataclass, field
from datetime import timezone as _tz
from email.utils import parsedate_to_datetime as _parsedate_to_datetime
import logging
import os
from pathlib import Path
import queue
import tempfile
import threading
import time
from typing import Callable

try:
    import pyttsx3
except ImportError:
    pyttsx3 = None
import pythoncom
import edge_tts
import edge_tts.communicate as _edge_communicate
import edge_tts.constants as _edge_constants
from edge_tts.drm import DRM as _EdgeDRM

from .highlight_aligner import (
    HighlightClause,
    InteractiveClause,
    TextBox,
    TimedHighlightCue,
    WordTiming,
    align_clauses_with_word_boundaries,
    build_translated_clause_cues,
    find_cue_at_ms,
)

_LOGGER = logging.getLogger(__name__)
_WINMM = ctypes.windll.winmm

_EDGE_TOKEN = getattr(_edge_constants, "TRUSTED_CLIENT_TOKEN", "6A5AA1D4EAFF4E9FB37E23D68491D6F4")
_EDGE_WSS_URL_PRIMARY = (
    "wss://api.msedgeservices.com/tts/cognitiveservices/websocket/v1"
    f"?Ocp-Apim-Subscription-Key={_EDGE_TOKEN}"
)


def _parse_rfc2616_date_safe(date: str) -> float | None:
    """Locale-independent RFC 2616 HTTP Date parser for Edge-TTS clock skew handling."""
    try:
        parsed = _parsedate_to_datetime(date)
    except (TypeError, ValueError, IndexError):
        return None
    if parsed is None:
        return None
    if parsed.tzinfo is None:
        parsed = parsed.replace(tzinfo=_tz.utc)
    return parsed.timestamp()


_EdgeDRM.parse_rfc2616_date = staticmethod(_parse_rfc2616_date_safe)
_edge_constants.WSS_URL = _EDGE_WSS_URL_PRIMARY
_edge_communicate.WSS_URL = _EDGE_WSS_URL_PRIMARY

# Strict v0.3.9-tuned budgets: (delay_before_sec, first_audio_timeout_sec, total_timeout_sec)
_URGENT_EDGE_BUDGETS: tuple[tuple[float, float, float], ...] = (
    (0.0, 3.2, 5.0),
    (0.15, 2.8, 4.2),
)
_BACKGROUND_EDGE_BUDGETS: tuple[tuple[float, float, float], ...] = (
    (0.0, 4.0, 9.0),
    (0.25, 3.5, 8.0),
)


def _format_edge_rate(rate: int) -> str:
    """Convert SAPI-style rate (~180 baseline) to Edge-TTS percentage format (e.g. +0%, +20%, -15%)."""
    if rate == 180:
        return "+0%"
    if rate > 180:
        pct = int(round((rate - 180) / 180.0 * 100))
        return f"+{pct}%"
    pct = int(round((180 - rate) / 180.0 * 100))
    return f"-{pct}%"


def _mci_send(cmd: str) -> tuple[int, str]:
    buf = ctypes.create_unicode_buffer(128)
    err = _WINMM.mciSendStringW(cmd, buf, 128, None)
    return err, buf.value


def _stop_and_close_mci(alias: str) -> None:
    _WINMM.mciSendStringW(f"stop {alias}", None, 0, None)
    _WINMM.mciSendStringW(f"close {alias}", None, 0, None)


def _split_speech_chunks(
    text: str,
    first_max: int = 120,
    next_max: int = 280,
    single_shot_max: int = 0,
    min_tail_chars: int = 55,
) -> list[str]:
    """Split long text into natural sentence chunks while avoiding tiny orphan tail chunks."""
    remaining = text.strip()
    if not remaining:
        return []
    if single_shot_max > 0 and len(remaining) <= single_shot_max:
        return [remaining]
    chunks: list[str] = []
    limit = first_max
    while remaining:
        if len(remaining) <= limit or len(remaining) <= limit + min_tail_chars:
            chunks.append(remaining)
            break
        window = remaining[:limit]
        cut = -1
        for markers in ("\n", "。！？!?", "；;", "，,、", " "):
            pos = max((window.rfind(ch) for ch in markers), default=-1)
            if pos >= max(16, limit // 4):
                cut = pos + 1
                break
        if cut <= 0:
            cut = limit
        if len(remaining) - cut < min_tail_chars:
            chunks.append(remaining)
            break
        piece = remaining[:cut].strip()
        if piece:
            chunks.append(piece)
        remaining = remaining[cut:].strip()
        limit = next_max
    return chunks


@dataclass
class _InteractiveChunk:
    chunk_index: int
    spoken_text: str
    clauses: list[HighlightClause]
    global_indices: list[int]
    is_translated: bool
    synth_done: threading.Event = field(default_factory=threading.Event)
    mp3_path: Path | None = None
    word_timings: list[WordTiming] = field(default_factory=list)
    duration_ms: int = 0
    cues: list[TimedHighlightCue] | None = None
    failed_edge: bool = False


class _InteractiveSessionState:
    def __init__(
        self,
        gen: int,
        on_highlight: Callable[[int, list[TextBox]], None],
        on_pause_changed: Callable[[bool], None],
        on_finished: Callable[[], None],
    ) -> None:
        self.gen = gen
        self.on_highlight = on_highlight
        self.on_pause_changed = on_pause_changed
        self.on_finished = on_finished
        self.lock = threading.Lock()
        self.cond = threading.Condition(self.lock)
        self.chunks: list[_InteractiveChunk] = []
        self.clause_map: dict[int, tuple[int, int]] = {}  # global_idx -> (chunk_idx, clause_idx_in_chunk)
        self.next_global_idx = 0
        self.input_finished = False
        self.paused = False
        self.edge_degraded = False
        self.pending_jump: tuple[int, int] | None = None  # (chunk_idx, clause_idx_in_chunk)
        self.priority_chunk_idx: int = 0
        self.current_global_clause: int = -1
        self.cancelled = False


class Speaker:
    def __init__(
        self,
        rate: int = 180,
        voice_contains: str = "",
        engine: str = "edge",
        edge_voice: str = "zh-CN-XiaoxiaoNeural",
    ) -> None:
        self._rate = rate
        self._voice_contains = voice_contains.strip().lower()
        self._engine_type = engine.strip().lower() or "edge"
        self._edge_voice = edge_voice.strip() or "zh-CN-XiaoxiaoNeural"

        self._thread: threading.Thread | None = None
        self._stop_event = threading.Event()
        self._ready_event = threading.Event()
        self._request_event = threading.Event()
        self._state_lock = threading.Lock()

        self._pending_stream_queue: queue.Queue[str | None] | None = None
        self._active_stream_queue: queue.Queue[str | None] | None = None
        self._pending_interactive: _InteractiveSessionState | None = None
        self._active_interactive: _InteractiveSessionState | None = None

        self._pending_rate: int | None = None
        self._pending_voice_contains: str | None = None
        self._pending_engine: str | None = None
        self._pending_edge_voice: str | None = None

        self._interrupt_only = False
        self._is_speaking = False
        self._generation = 0
        self._startup_error: Exception | None = None

        # SAPI COM objects
        self._sapi_engine: pyttsx3.Engine | None = None
        self._default_voice_id: str | None = None

        # Active async task for Edge-TTS
        self._active_loop: asyncio.AbstractEventLoop | None = None
        self._active_async_task: asyncio.Task | None = None

        # Temp directory for Edge-TTS audio files
        self._temp_dir = Path(tempfile.gettempdir()) / "tts_reader"
        try:
            self._temp_dir.mkdir(parents=True, exist_ok=True)
        except Exception:
            _LOGGER.warning("Could not create temp dir %s", self._temp_dir, exc_info=True)

        self._mci_alias = f"tts_reader_mci_{os.getpid()}"

    @property
    def is_speaking(self) -> bool:
        with self._state_lock:
            return self._is_speaking

    def start(self) -> None:
        if self._thread and self._thread.is_alive():
            return
        self._thread = threading.Thread(target=self._run, name="speaker", daemon=True)
        self._thread.start()
        self._ready_event.wait(timeout=5.0)
        if self._startup_error:
            raise RuntimeError("Failed to start speech engine") from self._startup_error

    # ------------------------------------------------------------------
    # Classic streaming API (Alt+Q selected text & non-highlight Alt+R)
    # ------------------------------------------------------------------

    def begin_stream(self) -> int:
        with self._state_lock:
            self._generation += 1
            gen = self._generation
            self._close_old_sessions_locked()
            q: queue.Queue[str | None] = queue.Queue()
            self._pending_stream_queue = q
            self._active_stream_queue = q
            self._interrupt_only = False
            self._is_speaking = True
            self._stop_active_playback_locked()
        self._request_event.set()
        return gen

    def push_stream_chunk(self, gen: int, text: str, single_shot_max: int = 0) -> None:
        if not text or not text.strip():
            return
        pieces = _split_speech_chunks(
            text,
            first_max=120,
            next_max=280,
            single_shot_max=single_shot_max,
            min_tail_chars=55,
        )
        if not pieces:
            return
        with self._state_lock:
            if gen != self._generation or self._active_stream_queue is None:
                return
            target_q = self._active_stream_queue
            for piece in pieces:
                target_q.put(piece)

    def end_stream(self, gen: int) -> None:
        with self._state_lock:
            if gen != self._generation or self._active_stream_queue is None:
                return
            self._active_stream_queue.put(None)

    def speak(self, text: str) -> None:
        if not text or not text.strip():
            return
        gen = self.begin_stream()
        self.push_stream_chunk(gen, text, single_shot_max=240)
        self.end_stream(gen)
        _LOGGER.info("Speech request received (gen=%s): %s chars.", gen, len(text))

    # ------------------------------------------------------------------
    # Interactive Highlight Reading API (Alt+R frozen highlight & jump)
    # ------------------------------------------------------------------

    def begin_interactive_session(
        self,
        on_highlight: Callable[[int, list[TextBox]], None],
        on_pause_changed: Callable[[bool], None],
        on_finished: Callable[[], None],
    ) -> int:
        with self._state_lock:
            self._generation += 1
            gen = self._generation
            self._close_old_sessions_locked()
            session = _InteractiveSessionState(
                gen=gen,
                on_highlight=on_highlight,
                on_pause_changed=on_pause_changed,
                on_finished=on_finished,
            )
            self._pending_interactive = session
            self._active_interactive = session
            self._interrupt_only = False
            self._is_speaking = True
            self._stop_active_playback_locked()
        self._request_event.set()
        _LOGGER.info("Interactive reading session started (gen=%s).", gen)
        return gen

    def append_interactive_chunk(
        self,
        gen: int,
        spoken_text: str,
        clauses: list[HighlightClause],
        is_translated: bool = False,
    ) -> list[InteractiveClause]:
        if not spoken_text.strip() or not clauses:
            return []
        with self._state_lock:
            session = self._active_interactive
            if session is None or session.gen != gen:
                return []

        created: list[InteractiveClause] = []
        with session.cond:
            if session.cancelled:
                return []
            chunk_idx = len(session.chunks)
            global_indices: list[int] = []
            for c_idx, clause in enumerate(clauses):
                g_idx = session.next_global_idx
                session.next_global_idx += 1
                global_indices.append(g_idx)
                session.clause_map[g_idx] = (chunk_idx, c_idx)
                created.append(
                    InteractiveClause(
                        global_index=g_idx,
                        chunk_index=chunk_idx,
                        clause_index_in_chunk=c_idx,
                        text=clause.text,
                        boxes=clause.boxes,
                    )
                )
            session.chunks.append(
                _InteractiveChunk(
                    chunk_index=chunk_idx,
                    spoken_text=spoken_text,
                    clauses=clauses,
                    global_indices=global_indices,
                    is_translated=is_translated,
                )
            )
            session.cond.notify_all()
        return created

    def finish_interactive_input(self, gen: int) -> None:
        with self._state_lock:
            session = self._active_interactive
            if session is None or session.gen != gen:
                return
        with session.cond:
            session.input_finished = True
            session.cond.notify_all()

    def toggle_pause(self, gen: int) -> bool | None:
        with self._state_lock:
            session = self._active_interactive
            if session is None or session.gen != gen:
                return None
        with session.cond:
            if session.cancelled:
                return None
            session.paused = not session.paused
            new_state = session.paused
            session.cond.notify_all()
        try:
            session.on_pause_changed(new_state)
        except Exception:
            _LOGGER.debug("on_pause_changed callback error.", exc_info=True)
        return new_state

    def jump_to_clause(self, gen: int, global_clause_index: int) -> bool:
        with self._state_lock:
            session = self._active_interactive
            if session is None or session.gen != gen:
                return False
        with session.cond:
            if session.cancelled or global_clause_index not in session.clause_map:
                return False
            chunk_idx, clause_idx = session.clause_map[global_clause_index]
            was_paused = session.paused
            session.paused = False
            session.pending_jump = (chunk_idx, clause_idx)
            session.priority_chunk_idx = chunk_idx
            session.current_global_clause = global_clause_index
            target_boxes = session.chunks[chunk_idx].clauses[clause_idx].boxes
            session.cond.notify_all()

        # Immediately update highlight & pause state for zero-latency visual feedback
        if was_paused:
            try:
                session.on_pause_changed(False)
            except Exception:
                pass
        try:
            session.on_highlight(global_clause_index, target_boxes)
        except Exception:
            pass
        return True

    def step_clause(self, gen: int, delta: int) -> bool:
        with self._state_lock:
            session = self._active_interactive
            if session is None or session.gen != gen:
                return False
        with session.cond:
            total = session.next_global_idx
            if total <= 0:
                return False
            cur = session.current_global_clause if session.current_global_clause >= 0 else 0
            target = max(0, min(total - 1, cur + delta))
        return self.jump_to_clause(gen, target)

    def stop_interactive_session(self, gen: int) -> None:
        with self._state_lock:
            session = self._active_interactive
            if session is None or session.gen != gen:
                return
        self.interrupt()

    # ------------------------------------------------------------------
    # Interrupt / Lifecycle / Settings
    # ------------------------------------------------------------------

    def interrupt(self) -> None:
        with self._state_lock:
            self._generation += 1
            self._close_old_sessions_locked()
            self._pending_stream_queue = None
            self._active_stream_queue = None
            self._pending_interactive = None
            self._active_interactive = None
            self._interrupt_only = True
            self._is_speaking = False
            self._stop_active_playback_locked()
        self._request_event.set()
        _LOGGER.info("Speech interrupt requested (gen=%s).", self._generation)

    def _close_old_sessions_locked(self) -> None:
        for old_q in (self._pending_stream_queue, self._active_stream_queue):
            if old_q is not None:
                try:
                    old_q.put_nowait(None)
                except Exception:
                    pass
        for old_sess in (self._pending_interactive, self._active_interactive):
            if old_sess is not None:
                with old_sess.cond:
                    old_sess.cancelled = True
                    old_sess.cond.notify_all()

    def stop(self) -> None:
        self._stop_event.set()
        self.interrupt()
        if self._thread and self._thread.is_alive():
            self._thread.join(timeout=3.0)

    def update_settings(
        self,
        rate: int,
        voice_contains: str,
        engine: str = "edge",
        edge_voice: str = "zh-CN-XiaoxiaoNeural",
    ) -> None:
        with self._state_lock:
            self._pending_rate = rate
            self._pending_voice_contains = voice_contains.strip().lower()
            self._pending_engine = engine.strip().lower() or "edge"
            self._pending_edge_voice = edge_voice.strip() or "zh-CN-XiaoxiaoNeural"
        self._request_event.set()
        _LOGGER.info(
            "Speaker settings update requested: rate=%s voice_contains=%s engine=%s edge_voice=%s",
            rate,
            voice_contains,
            engine,
            edge_voice,
        )

    def _stop_active_playback_locked(self) -> None:
        _stop_and_close_mci(self._mci_alias)
        if self._active_loop and self._active_async_task and not self._active_async_task.done():
            try:
                self._active_loop.call_soon_threadsafe(self._active_async_task.cancel)
            except Exception:
                pass
        if self._sapi_engine:
            try:
                self._sapi_engine.stop()
            except Exception:
                pass

    # ------------------------------------------------------------------
    # Speaker Thread Loop
    # ------------------------------------------------------------------

    def _run(self) -> None:
        pythoncom.CoInitialize()
        try:
            self._init_sapi()
        except Exception as exc:
            _LOGGER.warning("SAPI init failed (offline speech may not work): %s", exc)

        self._ready_event.set()
        _LOGGER.info(
            "Speaker thread started. engine=%s edge_voice=%s rate=%s",
            self._engine_type,
            self._edge_voice,
            self._rate,
        )

        while not self._stop_event.is_set():
            self._apply_pending_settings()

            stream_q: queue.Queue[str | None] | None = None
            interactive: _InteractiveSessionState | None = None
            gen = 0
            with self._state_lock:
                if self._request_event.is_set():
                    self._request_event.clear()
                    if not self._interrupt_only:
                        stream_q = self._pending_stream_queue
                        interactive = self._pending_interactive
                        gen = self._generation
                        self._pending_stream_queue = None
                        self._pending_interactive = None
                    self._interrupt_only = False

            if interactive is not None:
                self._handle_interactive_session(interactive)
            elif stream_q is not None:
                self._handle_stream_request(stream_q, gen)

            self._request_event.wait(timeout=0.05)

        self._cleanup()
        pythoncom.CoUninitialize()
        _LOGGER.info("Speaker stopped.")

    def _init_sapi(self) -> None:
        if pyttsx3 is None:
            _LOGGER.warning("pyttsx3 is not installed, SAPI offline fallback unavailable.")
            return
        engine = pyttsx3.init()
        self._default_voice_id = str(engine.getProperty("voice"))
        engine.setProperty("rate", self._rate)
        self._apply_sapi_voice_preference(engine, self._voice_contains)
        self._sapi_engine = engine
        _LOGGER.info("SAPI engine initialized. default_voice=%s", self._default_voice_id)

    def _apply_pending_settings(self) -> None:
        with self._state_lock:
            pending_rate = self._pending_rate
            pending_voice = self._pending_voice_contains
            pending_engine = self._pending_engine
            pending_edge_voice = self._pending_edge_voice
            self._pending_rate = None
            self._pending_voice_contains = None
            self._pending_engine = None
            self._pending_edge_voice = None

        if all(x is None for x in (pending_rate, pending_voice, pending_engine, pending_edge_voice)):
            return

        if pending_rate is not None:
            self._rate = pending_rate
            if self._sapi_engine:
                try:
                    self._sapi_engine.setProperty("rate", pending_rate)
                except Exception:
                    pass

        if pending_voice is not None:
            self._voice_contains = pending_voice
            if self._sapi_engine:
                self._apply_sapi_voice_preference(self._sapi_engine, pending_voice)

        if pending_engine is not None:
            self._engine_type = pending_engine

        if pending_edge_voice is not None:
            self._edge_voice = pending_edge_voice

        _LOGGER.info(
            "Speaker settings applied: rate=%s engine=%s edge_voice=%s sapi_voice_contains=%s",
            self._rate,
            self._engine_type,
            self._edge_voice,
            self._voice_contains,
        )

    def _apply_sapi_voice_preference(self, engine: pyttsx3.Engine, voice_contains: str) -> None:
        if voice_contains:
            for voice in engine.getProperty("voices"):
                content = f"{voice.id} {voice.name}".lower()
                if voice_contains in content:
                    engine.setProperty("voice", voice.id)
                    return
        elif self._default_voice_id:
            engine.setProperty("voice", self._default_voice_id)

    def _is_gen_active(self, gen: int) -> bool:
        with self._state_lock:
            return gen == self._generation and not self._stop_event.is_set()

    # ------------------------------------------------------------------
    # Classic Stream Execution
    # ------------------------------------------------------------------

    def _handle_stream_request(self, stream_q: queue.Queue[str | None], gen: int) -> None:
        if not self._is_gen_active(gen):
            with self._state_lock:
                if gen == self._generation:
                    self._is_speaking = False
            return

        with self._state_lock:
            self._is_speaking = True
        _LOGGER.info("Speech stream starting for gen=%s, engine=%s", gen, self._engine_type)

        try:
            if self._engine_type == "edge":
                self._speak_edge_stream(stream_q, gen)
            else:
                self._speak_sapi_stream(stream_q, gen)
        finally:
            with self._state_lock:
                if gen == self._generation:
                    self._is_speaking = False
            _LOGGER.info("Speech playback completed or interrupted for gen=%s", gen)

    def _speak_sapi_stream(self, stream_q: queue.Queue[str | None], gen: int) -> None:
        while self._is_gen_active(gen):
            try:
                chunk = stream_q.get(timeout=0.05)
            except queue.Empty:
                continue
            if chunk is None:
                break
            self._speak_sapi(chunk, gen)

    def _speak_edge_stream(self, stream_q: queue.Queue[str | None], gen: int) -> None:
        rate_str = _format_edge_rate(self._rate)
        edge_voice = self._edge_voice
        ready_q: queue.Queue[tuple[str, Path | None] | None] = queue.Queue(maxsize=2)
        degraded_to_sapi = False

        def _put_ready(item: tuple[str, Path | None] | None) -> bool:
            while self._is_gen_active(gen):
                try:
                    ready_q.put(item, timeout=0.05)
                    return True
                except queue.Full:
                    continue
            return False

        def _synth_worker() -> None:
            nonlocal degraded_to_sapi
            loop = asyncio.new_event_loop()
            asyncio.set_event_loop(loop)
            with self._state_lock:
                if gen == self._generation:
                    self._active_loop = loop

            chunk_idx = 0
            try:
                while self._is_gen_active(gen):
                    try:
                        chunk_text = stream_q.get(timeout=0.05)
                    except queue.Empty:
                        continue
                    if chunk_text is None:
                        break
                    chunk_idx += 1
                    if degraded_to_sapi:
                        if not _put_ready((chunk_text, None)):
                            break
                        continue

                    edge_file = self._temp_dir / f"tts_{os.getpid()}_{gen}_{chunk_idx}.mp3"
                    synthesized = False
                    synth_t0 = time.perf_counter()
                    budgets = _URGENT_EDGE_BUDGETS if chunk_idx == 1 else _BACKGROUND_EDGE_BUDGETS
                    try:
                        task = loop.create_task(
                            self._async_edge_synthesize(
                                chunk_text,
                                edge_voice,
                                rate_str,
                                edge_file,
                                gen,
                                budgets=budgets,
                                capture_word_boundaries=False,
                            )
                        )
                        with self._state_lock:
                            if gen == self._generation:
                                self._active_async_task = task
                        synthesized, _ = loop.run_until_complete(task)
                    except asyncio.CancelledError:
                        _cleanup_file(edge_file)
                        break
                    except Exception as exc:
                        _LOGGER.warning("Edge-TTS synthesis failed on chunk #%d (%s: %s)", chunk_idx, type(exc).__name__, exc)
                        _cleanup_file(edge_file)
                        synthesized = False
                    finally:
                        with self._state_lock:
                            if gen == self._generation:
                                self._active_async_task = None

                    if not self._is_gen_active(gen):
                        _cleanup_file(edge_file)
                        break

                    if synthesized:
                        synth_ms = int((time.perf_counter() - synth_t0) * 1000)
                        _LOGGER.info(
                            "Edge-TTS chunk #%d ready for gen=%s (%d chars in %dms).",
                            chunk_idx,
                            gen,
                            len(chunk_text),
                            synth_ms,
                        )
                    else:
                        # Same-session fallback: avoid hanging remaining chunks in this request
                        degraded_to_sapi = True

                    if not _put_ready((chunk_text, edge_file if synthesized else None)):
                        _cleanup_file(edge_file)
                        break
            finally:
                with self._state_lock:
                    if self._active_loop is loop:
                        self._active_loop = None
                        self._active_async_task = None
                try:
                    loop.close()
                except Exception:
                    pass
                try:
                    ready_q.put_nowait(None)
                except Exception:
                    pass

        worker = threading.Thread(target=_synth_worker, name=f"tts-edge-synth-{gen}", daemon=True)
        worker.start()

        try:
            while self._is_gen_active(gen):
                try:
                    item = ready_q.get(timeout=0.05)
                except queue.Empty:
                    if not worker.is_alive() and ready_q.empty():
                        break
                    continue
                if item is None:
                    break
                chunk_text, edge_file = item
                if not self._is_gen_active(gen):
                    if edge_file is not None:
                        _cleanup_file(edge_file)
                    break
                if edge_file is not None:
                    try:
                        played = self._play_audio_mci(edge_file, gen)
                    finally:
                        _cleanup_file(edge_file)
                    if not played and self._is_gen_active(gen):
                        _LOGGER.warning("MCI playback failed, falling back to SAPI5 for gen=%s", gen)
                        self._speak_sapi(chunk_text, gen)
                else:
                    _LOGGER.warning("Edge-TTS unsuccessful on chunk, falling back to SAPI5 for gen=%s", gen)
                    self._speak_sapi(chunk_text, gen)
        finally:
            while True:
                try:
                    leftover = ready_q.get_nowait()
                except queue.Empty:
                    break
                if leftover is not None and leftover[1] is not None:
                    _cleanup_file(leftover[1])
            worker.join(timeout=1.5)

    # ------------------------------------------------------------------
    # Interactive Highlight Session Execution (Pause / Resume / Click-to-Jump)
    # ------------------------------------------------------------------

    def _handle_interactive_session(self, session: _InteractiveSessionState) -> None:
        gen = session.gen
        if not self._is_gen_active(gen):
            return

        with self._state_lock:
            self._is_speaking = True

        use_edge = self._engine_type == "edge"
        rate_str = _format_edge_rate(self._rate)
        edge_voice = self._edge_voice
        synth_worker: threading.Thread | None = None

        if use_edge:
            synth_worker = threading.Thread(
                target=self._interactive_synth_worker,
                args=(session, edge_voice, rate_str),
                name=f"tts-interactive-synth-{gen}",
                daemon=True,
            )
            synth_worker.start()

        completed_naturally = False
        try:
            chunk_idx = 0
            start_clause_idx = 0

            while self._is_gen_active(gen):
                # 1. Resolve any pending jump & wait for chunk_idx to arrive from streaming OCR
                with session.cond:
                    if session.cancelled:
                        break
                    if session.pending_jump is not None:
                        chunk_idx, start_clause_idx = session.pending_jump
                        session.pending_jump = None
                        session.priority_chunk_idx = chunk_idx
                        session.cond.notify_all()

                    while (
                        not session.cancelled
                        and self._is_gen_active(gen)
                        and session.pending_jump is None
                        and chunk_idx >= len(session.chunks)
                        and not session.input_finished
                    ):
                        session.cond.wait(timeout=0.05)

                    if session.cancelled or not self._is_gen_active(gen):
                        break
                    if session.pending_jump is not None:
                        continue
                    if chunk_idx >= len(session.chunks) and session.input_finished:
                        # If paused right at the tail, wait until unpaused/jumped/cancelled
                        if session.paused:
                            session.cond.wait(timeout=0.05)
                            continue
                        completed_naturally = True
                        break

                    chunk = session.chunks[chunk_idx]
                    session.priority_chunk_idx = chunk_idx
                    session.cond.notify_all()

                # 2. If paused before starting this chunk, wait cleanly without burning CPU
                if not self._wait_while_paused(session):
                    continue  # either jumped or cancelled

                # 3. Ensure audio is synthesized (Edge) or fall back to SAPI5
                played_with_edge = False
                if use_edge:
                    # Wait for this chunk's synthesis to finish (waking immediately on jump/cancel)
                    while self._is_gen_active(gen):
                        with session.cond:
                            if session.cancelled or session.pending_jump is not None:
                                break
                            if chunk.synth_done.is_set() or session.edge_degraded:
                                break
                            session.cond.wait(timeout=0.04)

                    with session.cond:
                        if session.cancelled or session.pending_jump is not None:
                            continue
                        mp3_path = chunk.mp3_path if (chunk.synth_done.is_set() and not chunk.failed_edge) else None

                    if mp3_path is not None and mp3_path.exists():
                        played_with_edge = self._play_mci_interactive(session, chunk, start_clause_idx)

                if not played_with_edge:
                    with session.cond:
                        if session.cancelled or session.pending_jump is not None or not self._is_gen_active(gen):
                            continue
                    self._play_sapi_interactive(session, chunk, start_clause_idx)

                # 4. Advance sequentially unless a jump took over
                with session.cond:
                    if session.cancelled:
                        break
                    if session.pending_jump is not None:
                        continue
                chunk_idx += 1
                start_clause_idx = 0
        finally:
            with session.cond:
                session.cancelled = True
                session.cond.notify_all()
            if synth_worker is not None:
                synth_worker.join(timeout=1.5)
            # Clean up all cached MP3 files created for this interactive session
            for chunk in session.chunks:
                if chunk.mp3_path is not None:
                    _cleanup_file(chunk.mp3_path)
                    chunk.mp3_path = None
            with self._state_lock:
                if gen == self._generation:
                    self._is_speaking = False
            _LOGGER.info(
                "Interactive reading session ended (gen=%s, completed=%s).",
                gen,
                completed_naturally,
            )
            if completed_naturally and self._is_gen_active(gen):
                try:
                    session.on_finished()
                except Exception:
                    _LOGGER.debug("on_finished callback error.", exc_info=True)

    def _interactive_synth_worker(
        self,
        session: _InteractiveSessionState,
        edge_voice: str,
        rate_str: str,
    ) -> None:
        gen = session.gen
        loop = asyncio.new_event_loop()
        asyncio.set_event_loop(loop)
        with self._state_lock:
            if gen == self._generation:
                self._active_loop = loop

        try:
            while self._is_gen_active(gen):
                target: _InteractiveChunk | None = None
                is_urgent = False
                with session.cond:
                    while not session.cancelled and self._is_gen_active(gen):
                        if session.edge_degraded:
                            return
                        # Pick priority_chunk_idx first, then next unsynthesized chunk from priority onwards, then earlier ones
                        n = len(session.chunks)
                        if n > 0:
                            p = max(0, min(session.priority_chunk_idx, n - 1))
                            order = list(range(p, n)) + list(range(0, p))
                            for idx in order:
                                c = session.chunks[idx]
                                if not c.synth_done.is_set():
                                    target = c
                                    is_urgent = idx == p
                                    break
                        if target is not None:
                            break
                        if session.input_finished:
                            return
                        session.cond.wait(timeout=0.05)

                if target is None or session.cancelled or not self._is_gen_active(gen):
                    break

                edge_file = self._temp_dir / f"tts_hi_{os.getpid()}_{gen}_{target.chunk_index}.mp3"
                synth_t0 = time.perf_counter()
                budgets = _URGENT_EDGE_BUDGETS if is_urgent else _BACKGROUND_EDGE_BUDGETS
                synthesized = False
                word_timings: list[WordTiming] = []
                try:
                    task = loop.create_task(
                        self._async_edge_synthesize(
                            target.spoken_text,
                            edge_voice,
                            rate_str,
                            edge_file,
                            gen,
                            budgets=budgets,
                            capture_word_boundaries=True,
                        )
                    )
                    with self._state_lock:
                        if gen == self._generation:
                            self._active_async_task = task
                    synthesized, word_timings = loop.run_until_complete(task)
                except asyncio.CancelledError:
                    _cleanup_file(edge_file)
                    break
                except Exception as exc:
                    _LOGGER.warning(
                        "Interactive Edge-TTS failed on chunk #%d (%s: %s)",
                        target.chunk_index,
                        type(exc).__name__,
                        exc,
                    )
                    _cleanup_file(edge_file)
                    synthesized = False
                finally:
                    with self._state_lock:
                        if gen == self._generation:
                            self._active_async_task = None

                with session.cond:
                    if session.cancelled or not self._is_gen_active(gen):
                        _cleanup_file(edge_file)
                        break
                    if synthesized:
                        target.mp3_path = edge_file
                        target.word_timings = word_timings
                        target.failed_edge = False
                        target.synth_done.set()
                        synth_ms = int((time.perf_counter() - synth_t0) * 1000)
                        _LOGGER.info(
                            "Interactive Edge-TTS chunk #%d ready (%d chars, %d boundaries in %dms).",
                            target.chunk_index,
                            len(target.spoken_text),
                            len(word_timings),
                            synth_ms,
                        )
                    else:
                        target.failed_edge = True
                        target.synth_done.set()
                        session.edge_degraded = True
                        _LOGGER.warning(
                            "Interactive Edge-TTS degraded to SAPI5 for remaining chunks of gen=%s.",
                            gen,
                        )
                    session.cond.notify_all()
        finally:
            with self._state_lock:
                if self._active_loop is loop:
                    self._active_loop = None
                    self._active_async_task = None
            try:
                loop.close()
            except Exception:
                pass

    def _wait_while_paused(self, session: _InteractiveSessionState) -> bool:
        """Block while paused. Returns True to continue current chunk, False if jumped/cancelled."""
        gen = session.gen
        with session.cond:
            while session.paused and not session.cancelled and self._is_gen_active(gen):
                if session.pending_jump is not None:
                    return False
                session.cond.wait(timeout=0.05)
            return (not session.cancelled) and self._is_gen_active(gen) and (session.pending_jump is None)

    def _play_mci_interactive(
        self,
        session: _InteractiveSessionState,
        chunk: _InteractiveChunk,
        start_clause_idx: int,
    ) -> bool:
        gen = session.gen
        mp3_path = chunk.mp3_path
        if mp3_path is None or not mp3_path.exists() or not self._is_gen_active(gen):
            return False

        _stop_and_close_mci(self._mci_alias)
        abs_path = str(mp3_path.resolve())
        err, _ = _mci_send(f'open "{abs_path}" type mpegvideo alias {self._mci_alias}')
        if err != 0:
            _LOGGER.error("Failed to open interactive audio via MCI (error code %s)", err)
            return False

        _mci_send(f"set {self._mci_alias} time format milliseconds")
        _, length_raw = _mci_send(f"status {self._mci_alias} length")
        try:
            total_ms = int(length_raw.strip())
        except Exception:
            total_ms = 0
        if total_ms > 0:
            chunk.duration_ms = total_ms

        # Build & cache millisecond-aligned highlight cues for this chunk
        if chunk.cues is None:
            if chunk.is_translated:
                chunk.cues = build_translated_clause_cues(chunk.clauses, chunk.global_indices, chunk.duration_ms)
            else:
                chunk.cues = align_clauses_with_word_boundaries(
                    chunk.clauses,
                    chunk.global_indices,
                    chunk.word_timings,
                    chunk.duration_ms,
                )

        cues = chunk.cues or []
        safe_clause_idx = max(0, min(start_clause_idx, len(cues) - 1)) if cues else 0
        start_ms = cues[safe_clause_idx].start_ms if cues else 0

        # Emit initial highlight right as playback begins
        last_emitted = -1
        if cues:
            init_cue = cues[safe_clause_idx]
            last_emitted = init_cue.global_clause_index
            with session.cond:
                session.current_global_clause = last_emitted
            try:
                session.on_highlight(last_emitted, init_cue.boxes)
            except Exception:
                pass

        play_cmd = f"play {self._mci_alias} from {start_ms}" if start_ms > 0 else f"play {self._mci_alias}"
        play_err, _ = _mci_send(play_cmd)
        if play_err != 0:
            _LOGGER.error("Failed to play interactive audio via MCI (error code %s)", play_err)
            _stop_and_close_mci(self._mci_alias)
            return False

        mci_paused = False
        try:
            while self._is_gen_active(gen):
                with session.cond:
                    if session.cancelled or session.pending_jump is not None:
                        break
                    want_pause = session.paused

                if want_pause and not mci_paused:
                    _mci_send(f"pause {self._mci_alias}")
                    mci_paused = True
                elif not want_pause and mci_paused:
                    _mci_send(f"resume {self._mci_alias}")
                    mci_paused = False

                if mci_paused:
                    time.sleep(0.03)
                    continue

                _, mode = _mci_send(f"status {self._mci_alias} mode")
                if mode.strip().lower() in ("stopped", ""):
                    break

                if cues:
                    _, pos_raw = _mci_send(f"status {self._mci_alias} position")
                    try:
                        pos_ms = int(pos_raw.strip())
                    except Exception:
                        pos_ms = start_ms
                    cue = find_cue_at_ms(cues, pos_ms)
                    if cue is not None and cue.global_clause_index != last_emitted:
                        last_emitted = cue.global_clause_index
                        with session.cond:
                            session.current_global_clause = last_emitted
                        try:
                            session.on_highlight(last_emitted, cue.boxes)
                        except Exception:
                            pass

                time.sleep(0.03)
        finally:
            _stop_and_close_mci(self._mci_alias)
        return True

    def _play_sapi_interactive(
        self,
        session: _InteractiveSessionState,
        chunk: _InteractiveChunk,
        start_clause_idx: int,
    ) -> None:
        """Offline SAPI5 interactive fallback: speaks clause-by-clause for accurate highlighting & pause/jump."""
        gen = session.gen
        if not self._sapi_engine:
            return
        total_clauses = len(chunk.clauses)
        idx = max(0, min(start_clause_idx, total_clauses - 1)) if total_clauses > 0 else 0

        while idx < total_clauses and self._is_gen_active(gen):
            if not self._wait_while_paused(session):
                return
            clause = chunk.clauses[idx]
            g_idx = chunk.global_indices[idx]
            with session.cond:
                session.current_global_clause = g_idx
            try:
                session.on_highlight(g_idx, clause.boxes)
            except Exception:
                pass

            spoken = clause.text if not chunk.is_translated else chunk.spoken_text
            interrupted_for_pause = False
            try:
                self._sapi_engine.say(spoken)
                self._sapi_engine.startLoop(False)
                while self._is_gen_active(gen):
                    with session.cond:
                        if session.cancelled or session.pending_jump is not None:
                            return
                        if session.paused:
                            interrupted_for_pause = True
                            break
                    self._sapi_engine.iterate()
                    time.sleep(0.015)
                    if not self._sapi_engine.isBusy():
                        break
            except Exception:
                _LOGGER.exception("SAPI interactive speech error")
            finally:
                try:
                    self._sapi_engine.stop()
                except Exception:
                    pass
                try:
                    self._sapi_engine.endLoop()
                except Exception:
                    pass

            if interrupted_for_pause:
                # Stay on the same clause index so resume restarts cleanly from this clause
                continue
            if chunk.is_translated:
                # Translated chunk text spoken once
                return
            idx += 1

    # ------------------------------------------------------------------
    # Edge-TTS Synthesis with Strict First-Audio & Total Hard Timeouts
    # ------------------------------------------------------------------

    async def _async_edge_synthesize(
        self,
        text: str,
        voice: str,
        rate: str,
        output_file: Path,
        gen: int,
        budgets: tuple[tuple[float, float, float], ...] = _URGENT_EDGE_BUDGETS,
        capture_word_boundaries: bool = False,
    ) -> tuple[bool, list[WordTiming]]:
        last_exc: Exception | None = None
        boundary_mode = "WordBoundary" if capture_word_boundaries else "SentenceBoundary"

        for idx, (delay_sec, first_audio_timeout, total_timeout) in enumerate(budgets):
            if not self._is_gen_active(gen):
                return False, []
            if delay_sec > 0:
                await asyncio.sleep(delay_sec)
                if not self._is_gen_active(gen):
                    return False, []

            try:
                word_timings = await asyncio.wait_for(
                    self._stream_once_with_first_audio_timeout(
                        text=text,
                        voice=voice,
                        rate=rate,
                        output_file=output_file,
                        gen=gen,
                        first_audio_timeout=first_audio_timeout,
                        boundary_mode=boundary_mode,
                        capture_word_boundaries=capture_word_boundaries,
                    ),
                    timeout=total_timeout,
                )
                if output_file.exists() and output_file.stat().st_size > 0:
                    return True, word_timings
            except asyncio.CancelledError:
                _cleanup_file(output_file)
                raise
            except Exception as exc:
                last_exc = exc
                _cleanup_file(output_file)
                if idx < len(budgets) - 1 and self._is_gen_active(gen):
                    _LOGGER.warning(
                        "Edge-TTS attempt #%d failed (%s: %s), retrying with fresh connection...",
                        idx + 1,
                        type(exc).__name__,
                        exc,
                    )

        if last_exc is not None:
            raise last_exc
        return False, []

    async def _stream_once_with_first_audio_timeout(
        self,
        text: str,
        voice: str,
        rate: str,
        output_file: Path,
        gen: int,
        first_audio_timeout: float,
        boundary_mode: str,
        capture_word_boundaries: bool,
    ) -> list[WordTiming]:
        communicate = edge_tts.Communicate(
            text,
            voice,
            rate=rate,
            boundary=boundary_mode,
            connect_timeout=max(2, int(first_audio_timeout)),
            receive_timeout=max(4, int(first_audio_timeout) + 2),
        )
        word_timings: list[WordTiming] = []
        got_first_audio = False
        started_at = time.monotonic()

        stream_iter = communicate.stream().__aiter__()
        with open(output_file, "wb") as fh:
            while True:
                if not self._is_gen_active(gen):
                    return []
                if not got_first_audio:
                    remaining_first = first_audio_timeout - (time.monotonic() - started_at)
                    if remaining_first <= 0.05:
                        raise TimeoutError(f"Edge-TTS first audio timed out after {first_audio_timeout:.1f}s")
                    try:
                        chunk = await asyncio.wait_for(stream_iter.__anext__(), timeout=remaining_first)
                    except StopAsyncIteration:
                        break
                else:
                    try:
                        chunk = await stream_iter.__anext__()
                    except StopAsyncIteration:
                        break

                chunk_type = chunk.get("type")
                if chunk_type == "audio":
                    got_first_audio = True
                    fh.write(chunk["data"])
                elif capture_word_boundaries and chunk_type == "WordBoundary":
                    wt_text = str(chunk.get("text") or "")
                    if wt_text:
                        word_timings.append(
                            WordTiming(
                                text=wt_text,
                                offset_ms=int(chunk.get("offset", 0)) // 10_000,
                                duration_ms=int(chunk.get("duration", 0)) // 10_000,
                            )
                        )
        return word_timings

    # ------------------------------------------------------------------
    # Classic MCI & SAPI5 Playback
    # ------------------------------------------------------------------

    def _play_audio_mci(self, audio_path: Path, gen: int) -> bool:
        if not self._is_gen_active(gen):
            return False

        _stop_and_close_mci(self._mci_alias)
        abs_path = str(audio_path.resolve())

        open_cmd = f'open "{abs_path}" type mpegvideo alias {self._mci_alias}'
        err, _ = _mci_send(open_cmd)
        if err != 0:
            _LOGGER.error("Failed to open audio via MCI (error code %s)", err)
            return False

        play_err, _ = _mci_send(f"play {self._mci_alias}")
        if play_err != 0:
            _LOGGER.error("Failed to play audio via MCI (error code %s)", play_err)
            _stop_and_close_mci(self._mci_alias)
            return False

        while self._is_gen_active(gen):
            _, mode = _mci_send(f"status {self._mci_alias} mode")
            if mode.strip().lower() in ("stopped", ""):
                break
            time.sleep(0.02)

        _stop_and_close_mci(self._mci_alias)
        return True

    def _speak_sapi(self, text: str, gen: int) -> None:
        if not self._sapi_engine:
            _LOGGER.error("SAPI engine not available for speech")
            return

        if not self._is_gen_active(gen):
            return

        try:
            self._sapi_engine.say(text)
            self._sapi_engine.startLoop(False)
            while self._is_gen_active(gen):
                self._sapi_engine.iterate()
                time.sleep(0.01)
                if not self._sapi_engine.isBusy():
                    break
        except Exception:
            _LOGGER.exception("SAPI speech error")
        finally:
            try:
                self._sapi_engine.stop()
            except Exception:
                pass
            try:
                self._sapi_engine.endLoop()
            except Exception:
                pass

    def _cleanup(self) -> None:
        _stop_and_close_mci(self._mci_alias)
        if self._sapi_engine:
            try:
                self._sapi_engine.stop()
            except Exception:
                pass


def _cleanup_file(file_path: Path) -> None:
    try:
        if file_path.exists():
            file_path.unlink()
    except Exception:
        pass
