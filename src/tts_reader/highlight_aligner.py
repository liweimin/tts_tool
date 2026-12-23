"""Clause splitting, screen-coordinate mapping, and Edge-TTS WordBoundary timeline alignment.

Pure Python data models and alignment algorithms (zero UI dependency, fully unit-testable),
ported from Android v0.3.7-v0.3.9 ReadHighlightModels.kt & ReadHighlightAligner.kt.
"""

from __future__ import annotations

from dataclasses import dataclass
import math


@dataclass(frozen=True)
class TextBox:
    """Bounding box in full-screen screenshot pixel coordinates."""

    left: float
    top: float
    right: float
    bottom: float

    @property
    def width(self) -> float:
        return max(0.0, self.right - self.left)

    @property
    def height(self) -> float:
        return max(0.0, self.bottom - self.top)

    def offset(self, dx: float, dy: float) -> TextBox:
        return TextBox(self.left + dx, self.top + dy, self.right + dx, self.bottom + dy)

    def union(self, other: TextBox) -> TextBox:
        return TextBox(
            min(self.left, other.left),
            min(self.top, other.top),
            max(self.right, other.right),
            max(self.bottom, other.bottom),
        )


@dataclass(frozen=True)
class OcrDocument:
    """OCR text paired 1:1 with per-character screen bounding boxes and visual line indices."""

    text: str
    char_boxes: list[TextBox | None]
    line_indices: list[int]

    def boxes_for_range(self, start: int, end: int) -> list[TextBox]:
        safe_start = max(0, min(start, len(self.text)))
        safe_end = max(safe_start, min(end, len(self.text)))
        if safe_start >= safe_end:
            return []

        per_line: dict[int, TextBox] = {}
        for i in range(safe_start, safe_end):
            box = self.char_boxes[i] if i < len(self.char_boxes) else None
            if box is None:
                continue
            line_id = self.line_indices[i] if i < len(self.line_indices) else -1
            key = line_id if line_id >= 0 else i
            existing = per_line.get(key)
            per_line[key] = box if existing is None else existing.union(box)
        return list(per_line.values())

    def slice(self, start: int, end: int) -> OcrDocument:
        safe_start = max(0, min(start, len(self.text)))
        safe_end = max(safe_start, min(end, len(self.text)))
        return OcrDocument(
            text=self.text[safe_start:safe_end],
            char_boxes=self.char_boxes[safe_start:safe_end],
            line_indices=self.line_indices[safe_start:safe_end],
        )


@dataclass(frozen=True)
class WordTiming:
    """Single word/token timing returned by Edge-TTS WordBoundary metadata (ms)."""

    text: str
    offset_ms: int
    duration_ms: int

    @property
    def end_ms(self) -> int:
        return self.offset_ms + max(0, self.duration_ms)


@dataclass(frozen=True)
class HighlightClause:
    """A natural spoken clause inside a chunk, with merged per-line screen boxes."""

    start_in_chunk: int
    end_in_chunk: int
    text: str
    boxes: list[TextBox]


@dataclass(frozen=True)
class InteractiveClause:
    """Global clickable clause indexed across all chunks of an interactive reading session."""

    global_index: int
    chunk_index: int
    clause_index_in_chunk: int
    text: str
    boxes: list[TextBox]


@dataclass(frozen=True)
class TimedHighlightCue:
    """Millisecond-timed highlight frame for synchronized playback & click-to-seek."""

    start_ms: int
    end_ms: int
    boxes: list[TextBox]
    global_clause_index: int = -1


_HARD_BREAK_CHARS = frozenset("。！？!?\n…")
_SOFT_BREAK_CHARS = frozenset("，,；;：:")
_PAUSE_BREAK_CHARS = frozenset("、")
_CLOSING_QUOTE_CHARS = frozenset("”’」』）)】》\"'")
_PUNCT_SKIP = frozenset("，,。.！!？?；;：:、…—–-()（）[]【】{}「」『』《》\"'“”‘’·•/\\|")


def _is_punct_or_symbol(ch: str) -> bool:
    return ch in _PUNCT_SKIP or not (ch.isalnum() or _is_cjk_char(ch))


def _is_cjk_char(ch: str) -> bool:
    code = ord(ch)
    return 0x3400 <= code <= 0x9FFF or 0xF900 <= code <= 0xFAFF


def _skip_leading_spaces(text: str, idx: int) -> int:
    n = len(text)
    while idx < n and text[idx].isspace():
        idx += 1
    return idx


def _trim_trailing_spaces(text: str, start: int, end: int) -> int:
    while end > start and text[end - 1].isspace():
        end -= 1
    return end


def _is_hard_boundary(text: str, i: int) -> bool:
    ch = text[i]
    if ch in _HARD_BREAK_CHARS:
        return True
    if ch == ".":
        prev_is_digit = i > 0 and text[i - 1].isdigit()
        next_is_digit = i + 1 < len(text) and text[i + 1].isdigit()
        if prev_is_digit and next_is_digit:
            return False
        if i + 1 >= len(text) or text[i + 1].isspace() or _is_cjk_char(text[i + 1]):
            return True
    return False


def _is_soft_boundary(text: str, i: int, non_punct_count: int) -> bool:
    ch = text[i]
    if ch not in _SOFT_BREAK_CHARS:
        return False
    if ch in (",", ":") and i > 0 and i + 1 < len(text) and text[i - 1].isdigit() and text[i + 1].isdigit():
        return False
    return non_punct_count >= 5


def _subdivide_long_clause(
    text: str,
    start: int,
    end: int,
    line_indices: list[int] | None,
) -> list[tuple[int, int]]:
    segment = text[start:end]
    cjk_count = sum(1 for c in segment if _is_cjk_char(c))
    is_english_heavy = len(segment) > 0 and cjk_count * 3 < len(segment)
    max_len = 86 if is_english_heavy else 38
    min_tail = 12 if is_english_heavy else 6

    if end - start <= max_len:
        return [(start, end)]

    out: list[tuple[int, int]] = []
    cursor = start
    while end - cursor > max_len:
        limit = cursor + max_len
        split_at = -1

        # 1. Prefer visual line break inside [cursor + min_tail, limit]
        if line_indices is not None and limit <= len(line_indices):
            for idx in range(limit - 1, cursor + min_tail - 1, -1):
                if idx + 1 < end and line_indices[idx] != line_indices[idx + 1]:
                    if end - (idx + 1) >= min_tail:
                        split_at = idx + 1
                        break

        # 2. Prefer space boundary for English
        if split_at < 0:
            for idx in range(limit - 1, cursor + min_tail - 1, -1):
                if text[idx].isspace() and end - (idx + 1) >= min_tail:
                    split_at = idx + 1
                    break

        # 3. Fallback hard split ensuring no tiny orphan tail
        if split_at < 0:
            split_at = min(limit, end - min_tail)
            if split_at <= cursor:
                break

        piece_end = _trim_trailing_spaces(text, cursor, split_at)
        if piece_end > cursor:
            out.append((cursor, piece_end))
        cursor = _skip_leading_spaces(text, split_at)

    tail_end = _trim_trailing_spaces(text, cursor, end)
    if tail_end > cursor:
        out.append((cursor, tail_end))
    return out


def split_into_clause_ranges(
    chunk_text: str,
    line_indices: list[int] | None = None,
) -> list[tuple[int, int]]:
    """Split chunk_text into comfortable clause (start, end) ranges for highlight reading."""
    if not chunk_text or not chunk_text.strip():
        return []

    raw_ranges: list[tuple[int, int]] = []
    n = len(chunk_text)
    start = _skip_leading_spaces(chunk_text, 0)
    non_punct_count = 0
    i = start

    while i < n:
        ch = chunk_text[i]
        if not ch.isspace() and not _is_punct_or_symbol(ch):
            non_punct_count += 1

        is_hard = _is_hard_boundary(chunk_text, i)
        is_soft = (not is_hard) and _is_soft_boundary(chunk_text, i, non_punct_count)
        is_pause = (not is_hard) and (not is_soft) and ch in _PAUSE_BREAK_CHARS and non_punct_count >= 8

        if is_hard or is_soft or is_pause:
            end = i + 1
            while end < n and chunk_text[end] in _CLOSING_QUOTE_CHARS:
                end += 1
            trimmed_end = _trim_trailing_spaces(chunk_text, start, end)
            if trimmed_end > start:
                raw_ranges.append((start, trimmed_end))
            start = _skip_leading_spaces(chunk_text, end)
            i = start
            non_punct_count = 0
            continue
        i += 1

    if start < n:
        trimmed_end = _trim_trailing_spaces(chunk_text, start, n)
        if trimmed_end > start:
            raw_ranges.append((start, trimmed_end))

    final_ranges: list[tuple[int, int]] = []
    for r_start, r_end in raw_ranges:
        final_ranges.extend(_subdivide_long_clause(chunk_text, r_start, r_end, line_indices))
    return final_ranges


def build_clauses_for_document(document: OcrDocument) -> list[HighlightClause]:
    """Build clickable/highlightable clauses with per-line merged screen boxes."""
    ranges = split_into_clause_ranges(document.text, document.line_indices)
    clauses: list[HighlightClause] = []
    for start, end in ranges:
        sub_text = document.text[start:end].strip()
        if not sub_text:
            continue
        boxes = document.boxes_for_range(start, end)
        clauses.append(
            HighlightClause(
                start_in_chunk=start,
                end_in_chunk=end,
                text=sub_text,
                boxes=boxes,
            )
        )
    return clauses


def _char_weight(ch: str) -> float:
    if ch.isspace():
        return 0.25
    if ch in "。！？!?\n…":
        return 2.6
    if ch in "，,；;：:、":
        return 1.5
    if _is_cjk_char(ch):
        return 1.0
    if ch.isalnum():
        return 0.42
    return 0.25


def _text_speech_weight(text: str) -> float:
    return max(1.0, sum(_char_weight(c) for c in text))


def estimate_duration_ms(text: str, rate: int = 180) -> int:
    """Rough millisecond duration estimate for SAPI5 fallback when audio length is unknown."""
    if not text:
        return 0
    speed_mult = max(0.5, min(2.5, rate / 180.0))
    # ~240ms per CJK weight unit at 1.0x
    ms = int(_text_speech_weight(text) * 235.0 / speed_mult)
    return max(400, ms)


def _normalize_match_token(s: str) -> str:
    return "".join(ch.lower() for ch in s if ch.isalnum() or _is_cjk_char(ch))


def align_clauses_with_word_boundaries(
    clauses: list[HighlightClause],
    global_indices: list[int],
    word_timings: list[WordTiming],
    total_duration_ms: int,
) -> list[TimedHighlightCue]:
    """Align clauses onto a millisecond playback timeline using Edge-TTS WordBoundary metadata."""
    if not clauses:
        return []

    total_ms = max(
        total_duration_ms,
        word_timings[-1].end_ms if word_timings else 0,
        len(clauses) * 120,
    )

    if not word_timings:
        return _build_weighted_cues(clauses, global_indices, total_ms)

    # Flatten normalized stream of WordBoundary events for monotonic prefix matching
    norm_words: list[tuple[str, int, int]] = []
    for wt in word_timings:
        tok = _normalize_match_token(wt.text)
        if tok:
            norm_words.append((tok, max(0, wt.offset_ms), max(wt.offset_ms, wt.end_ms)))

    if not norm_words:
        return _build_weighted_cues(clauses, global_indices, total_ms)

    # Build character-level timeline from WordBoundary tokens
    flat_chars: list[str] = []
    char_start_ms: list[int] = []
    char_end_ms: list[int] = []
    for tok, start_ms, end_ms in norm_words:
        span = max(0, end_ms - start_ms)
        tlen = len(tok)
        for k, ch in enumerate(tok):
            flat_chars.append(ch)
            c0 = start_ms + (span * k) // tlen
            c1 = start_ms + (span * (k + 1)) // tlen
            char_start_ms.append(c0)
            char_end_ms.append(max(c0, c1))

    flat_str = "".join(flat_chars)
    flat_len = len(flat_str)

    # Monotonically match each clause's normalized text into flat_str
    clause_starts: list[int | None] = []
    cursor = 0
    for clause in clauses:
        norm_clause = _normalize_match_token(clause.text)
        if not norm_clause or cursor >= flat_len:
            clause_starts.append(None)
            continue

        # Try matching first 1..6 chars inside a forward search window
        anchor_len = min(6, len(norm_clause))
        search_limit = min(flat_len, cursor + max(60, len(norm_clause) * 3))
        pos = -1
        for k in range(anchor_len, 0, -1):
            needle = norm_clause[:k]
            found = flat_str.find(needle, cursor, search_limit)
            if found >= 0:
                pos = found
                break

        if pos >= 0:
            clause_starts.append(char_start_ms[pos])
            cursor = min(flat_len, pos + max(1, len(norm_clause) // 2))
        else:
            clause_starts.append(None)

    # Interpolate any unmatched clauses smoothly between neighbors
    matched_count = sum(1 for s in clause_starts if s is not None)
    if matched_count == 0:
        return _build_weighted_cues(clauses, global_indices, total_ms)

    resolved_starts: list[int] = [0] * len(clauses)
    for idx in range(len(clauses)):
        if clause_starts[idx] is not None:
            resolved_starts[idx] = clause_starts[idx]  # type: ignore[assignment]
        else:
            # Find previous and next matched anchors
            prev_i = next((j for j in range(idx - 1, -1, -1) if clause_starts[j] is not None), -1)
            next_i = next((j for j in range(idx + 1, len(clauses)) if clause_starts[j] is not None), -1)
            t0 = clause_starts[prev_i] if prev_i >= 0 else 0
            t1 = clause_starts[next_i] if next_i >= 0 else total_ms
            span_start = prev_i + 1 if prev_i >= 0 else 0
            span_end = next_i if next_i >= 0 else len(clauses)
            weights = [_text_speech_weight(clauses[k].text) for k in range(span_start, span_end)]
            total_w = max(1.0, sum(weights))
            before_w = sum(weights[: idx - span_start])
            resolved_starts[idx] = int(t0 + (t1 - t0) * (before_w / total_w))

    # Guarantee monotonic non-decreasing starts; clause 0 starts at 0 for immediate highlight
    resolved_starts[0] = 0
    for idx in range(1, len(resolved_starts)):
        if resolved_starts[idx] < resolved_starts[idx - 1]:
            resolved_starts[idx] = resolved_starts[idx - 1]

    cues: list[TimedHighlightCue] = []
    for idx, clause in enumerate(clauses):
        start_ms = resolved_starts[idx]
        end_ms = resolved_starts[idx + 1] if idx + 1 < len(clauses) else total_ms
        end_ms = max(start_ms + 40, end_ms)
        cues.append(
            TimedHighlightCue(
                start_ms=start_ms,
                end_ms=end_ms,
                boxes=clause.boxes,
                global_clause_index=global_indices[idx],
            )
        )
    return cues


def build_translated_clause_cues(
    original_clauses: list[HighlightClause],
    global_indices: list[int],
    total_duration_ms: int,
) -> list[TimedHighlightCue]:
    """Proportional timeline mapping for EN->ZH translated chunks."""
    if not original_clauses:
        return []
    return _build_weighted_cues(original_clauses, global_indices, max(total_duration_ms, len(original_clauses) * 150))


def _build_weighted_cues(
    clauses: list[HighlightClause],
    global_indices: list[int],
    total_ms: int,
) -> list[TimedHighlightCue]:
    weights = [_text_speech_weight(c.text) for c in clauses]
    total_w = max(1.0, sum(weights))
    cues: list[TimedHighlightCue] = []
    acc = 0.0
    for idx, clause in enumerate(clauses):
        s_ms = int(round(total_ms * (acc / total_w)))
        acc += weights[idx]
        e_ms = total_ms if idx == len(clauses) - 1 else int(round(total_ms * (acc / total_w)))
        e_ms = max(s_ms + 40, e_ms)
        cues.append(
            TimedHighlightCue(
                start_ms=s_ms,
                end_ms=e_ms,
                boxes=clause.boxes,
                global_clause_index=global_indices[idx],
            )
        )
    return cues


def find_cue_at_ms(cues: list[TimedHighlightCue], pos_ms: int) -> TimedHighlightCue | None:
    if not cues:
        return None
    active = cues[0]
    for cue in cues:
        if pos_ms >= cue.start_ms:
            active = cue
        else:
            break
    return active


def hit_test_clause(
    clauses: list[InteractiveClause],
    x: float,
    y: float,
    v_pad: float = 6.0,
    h_pad: float = 4.0,
) -> InteractiveClause | None:
    """Return the InteractiveClause under full-screen bitmap pixel point (x, y), if any."""
    best: InteractiveClause | None = None
    best_dist = math.inf
    for clause in clauses:
        for box in clause.boxes:
            if (box.left - h_pad) <= x <= (box.right + h_pad) and (box.top - v_pad) <= y <= (box.bottom + v_pad):
                cy = (box.top + box.bottom) * 0.5
                cx = (box.left + box.right) * 0.5
                dist = abs(y - cy) * 4.0 + abs(x - cx) * 0.01
                if dist < best_dist:
                    best_dist = dist
                    best = clause
    return best
