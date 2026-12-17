"""Unified layout-aware OCR paragraph reassembly and spoken-text noise filtering.

Ported from Android v0.3.7-paddle (OcrTextFormatter.kt):
- Reassembles OCR lines into natural paragraphs using same-font-size line pitch,
  local column bounds ("physical won't-fit" rule), stroke ink density (bold headings),
  centered-heading detection, and lightweight punctuation/semantic continuity.
- Strips non-spoken noise (bare URLs, Markdown syntax, table dividers, decorative
  Emoji/arrows/box-drawing symbols, and AI citation superscripts like [1], ¹²³, 。1)
  while preserving real numbers, versions (v0.3.7), decimals (3.14), currencies (¥9.9),
  temperatures (25℃), and list item indices (1., 2、, ①).
"""

from __future__ import annotations

from dataclasses import dataclass
import re


@dataclass(frozen=True)
class OcrLine:
    text: str
    v_bounds: tuple[int, int] | None = None
    h_bounds: tuple[int, int] | None = None
    ink_density: float | None = None


@dataclass(frozen=True)
class _PitchSample:
    avg_height: float
    center_y: float
    left: int
    pitch: float


@dataclass(frozen=True)
class _LayoutContext:
    body_height: float
    normal_pitch: float | None
    pitch_samples: list[_PitchSample]
    page_left: int
    page_right: int
    body_ink_density: float | None
    reference_lines: list[OcrLine]


_LIST_ITEM_START = re.compile(
    r"^(?:[•●▪◆◇■□▸▹►▶]\s*|[-*]\s+|\d{1,3}(?:[、．)）]|\.\s+|\.(?=[\u4e00-\u9fffA-Za-z]))|"
    r"[（(][\d一二三四五六七八九十]+[)）]|[一二三四五六七八九十]+、|[①-⑳]|"
    r"第[一二三四五六七八九十\d]+[、.：:，,])"
)

_UNICODE_SUPERSCRIPT_RE = re.compile(r"[⁰¹²³⁴⁵⁶⁷⁸⁹⁺⁻⁽⁾]+")
_BRACKET_CITATION_RE = re.compile(
    r"(?:\[\s*\d{1,3}(?:\s*[,，\-–~]\s*\d{1,3})*\s*]|【\s*\d{1,3}(?:\s*[,，\-–~]\s*\d{1,3})*\s*】)"
)
_INLINE_CIRCLED_CITATION_RE = re.compile(r"(?<=[^\s])[①-⑳]+")
_POST_PUNCT_CITATION_RE = re.compile(
    r"(?<=[。！？…；”」』）】])(\s*\d{1,2})(?=$|\s|[\u4e00-\u9fff，,。！？；：”」』）])"
)

_BARE_URL_RE = re.compile(r"(?i)(?:https?://|ftp://)[^\s\u4e00-\u9fff，。！？；：）)】」』》]+")
_WWW_URL_RE = re.compile(
    r"(?i)\bwww\.[a-z0-9-]+(?:\.[a-z0-9-]+)+(?:/[^\s\u4e00-\u9fff，。！？；：）)】」』》]*)?"
)
_MD_LINK_RE = re.compile(r"\[([^\]]+)\]\((?:https?://|www\.)[^)]+\)")
_MD_HEADING_PREFIX_RE = re.compile(r"^#{1,6}\s+")
_MD_QUOTE_PREFIX_RE = re.compile(r"^>{1,3}\s+")
_UNORDERED_BULLET_PREFIX_RE = re.compile(r"^(?:[•●▪▫◆◇■□▸▹►▶➤➢➣➜➡➔★☆✓✔✕✖✗✘]\s*|[-*]\s+)")
_MD_INLINE_MARKERS_RE = re.compile(r"\*{2,3}|__|~~|`+")
_REPEATED_DIVIDER_RE = re.compile(r"[-=_~*#·•—–─━═|]{3,}")
_STANDALONE_PIPE_RE = re.compile(r"(?:^|(?<=\s))\|+(?=$|\s)")
_ABBREVIATION_END_RE = re.compile(r"(?i)(?:^|[\s(])(?:Mr|Mrs|Ms|Dr|Prof|Jr|Sr|St|vs|etc|e\.g|i\.e)\.$")
_DECIMAL_OR_VERSION_END_RE = re.compile(r"\d\.\d+$")
_FENCED_CODE_BLOCK_RE = re.compile(r"```[\s\S]*?```")
_HYPHEN_LINE_BREAK_RE = re.compile(r"([a-zA-Z]+)-\s*\n\s*([a-zA-Z]+)")
# Convert "1.向内推广" / "2. 上线..." / "定位：1.迭代..." to "1、..." so Chinese TTS
# pauses naturally instead of pronouncing the dot as "一点 / 二点".
# Strictly preserves decimals (3.14), prices (¥9.9), versions (v0.3.7), and 4-digit years.
_LIST_NUMBER_DOT_RE = re.compile(r"(^|[：:；;。！？!?]\s*)(\d{1,2})[.．](?=\s*[^\d\s.．])\s*")

_STRONG_SENTENCE_END = frozenset("。！？!?…")
_CLOSING_WRAPPERS = frozenset("”’」』）)】》\"'")
_CONTINUATION_END_CHARS = frozenset("，,、；;（(“「『《【—–-")
_NO_LINE_START_PUNCT = frozenset("，,。.！!？?；;：:、）)”’」』】]》")
_CLAUSE_INTERNAL_PUNCT = frozenset("，,。.！!？?；;")
_UNFINISHED_CHINESE_ENDING_CHARS = frozenset(
    "的了着过在和与及或并且而但把被将使让给向对从于为以"
    "很更最也都就才会能要可没不这那其所若如比像到得地"
)

_BREAK_SCORE_THRESHOLD = 2.0


def _is_cjk(ch: str) -> bool:
    code = ord(ch)
    return (
        0x3400 <= code <= 0x9FFF
        or 0xF900 <= code <= 0xFAFF
        or 0x3000 <= code <= 0x303F
        or 0xFF01 <= code <= 0xFF60
    )


def _is_cjk_clean_target(ch: str) -> bool:
    code = ord(ch)
    return 0x4E00 <= code <= 0x9FFF or 0x3000 <= code <= 0x303F or 0xFF00 <= code <= 0xFFEF


def _is_decorative_non_spoken(ch: str) -> bool:
    cp = ord(ch)
    if 0x2460 <= cp <= 0x2473:  # ①-⑳ list numbers
        return False
    if cp in (0x00B0, 0x2103, 0x2109, 0x00A5, 0x20AC, 0x00A3):  # ° ℃ ℉ ¥ € £
        return False
    if cp in (0x00D7, 0x00F7, 0x00B1, 0x2248, 0x2264, 0x2265, 0x2030):  # × ÷ ± ≈ ≤ ≥ ‰
        return False
    return (
        0x1F000 <= cp <= 0x1FAFF
        or 0x2500 <= cp <= 0x257F
        or 0x2580 <= cp <= 0x259F
        or 0x25A0 <= cp <= 0x25FF
        or 0x2600 <= cp <= 0x26FF
        or 0x2700 <= cp <= 0x27BF
        or 0x2190 <= cp <= 0x21FF
        or 0x2B00 <= cp <= 0x2BFF
        or cp in (0xFE0E, 0xFE0F, 0x200D, 0x20E3)
    )


def clean_single_line(raw: str) -> str:
    """Strip non-spoken URLs, Markdown markers, dividers, emojis, and AI citations from one line."""
    trimmed = raw.strip()
    if not trimmed:
        return ""

    # Convert Markdown links [label](https://...) to readable label first
    text = _MD_LINK_RE.sub(r"\1", trimmed)
    text = _BARE_URL_RE.sub("", text)
    text = _WWW_URL_RE.sub("", text)
    text = _MD_HEADING_PREFIX_RE.sub("", text)
    text = _MD_QUOTE_PREFIX_RE.sub("", text)
    text = _UNORDERED_BULLET_PREFIX_RE.sub("", text)
    text = _MD_INLINE_MARKERS_RE.sub("", text)
    text = _REPEATED_DIVIDER_RE.sub("", text)
    text = _STANDALONE_PIPE_RE.sub("", text)
    text = _UNICODE_SUPERSCRIPT_RE.sub("", text)
    text = _BRACKET_CITATION_RE.sub("", text)
    text = _INLINE_CIRCLED_CITATION_RE.sub("", text)
    text = _POST_PUNCT_CITATION_RE.sub("", text)
    text = _LIST_NUMBER_DOT_RE.sub(r"\1\2、", text)

    chars: list[str] = []
    has_readable = False
    for ch in text:
        if _is_decorative_non_spoken(ch):
            continue
        chars.append(ch)
        if not has_readable and (ch.isalnum() or _is_cjk(ch)):
            has_readable = True

    if not has_readable:
        return ""

    filtered = "".join(chars).strip()
    if not filtered:
        return ""

    out: list[str] = []
    i = 0
    n = len(filtered)
    while i < n:
        ch = filtered[i]
        if ch.isspace():
            ws_end = i
            while ws_end < n and filtered[ws_end].isspace():
                ws_end += 1
            left_ch = out[-1] if out else None
            right_ch = filtered[ws_end] if ws_end < n else None
            if left_ch and right_ch and _is_cjk_clean_target(left_ch) and _is_cjk_clean_target(right_ch):
                i = ws_end
                continue
            out.append(" ")
            i = ws_end
        else:
            out.append(ch)
            i += 1

    return "".join(out).strip()


def clean_spoken_text(raw_text: str) -> str:
    """Clean selected/copied text (Alt+Q) for fluent speech while keeping paragraph structure."""
    if not raw_text:
        return ""
    text = raw_text.replace("\r\n", "\n").replace("\r", "\n")
    # Skip large fenced code blocks to avoid reading raw code line-by-line
    text = _FENCED_CODE_BLOCK_RE.sub("", text)
    text = _HYPHEN_LINE_BREAK_RE.sub(r"\1\2", text)

    cleaned_lines: list[str] = []
    for line in text.split("\n"):
        c = clean_single_line(line)
        if c:
            cleaned_lines.append(c)

    result = "\n".join(cleaned_lines).strip()
    # If cleaning stripped everything (e.g., user intentionally selected a short code/symbol snippet),
    # fall back to the raw trimmed text so we never unexpectedly go silent.
    return result if result else raw_text.strip()


def ends_with_real_sentence_punct(text: str) -> bool:
    trimmed = text.rstrip()
    if not trimmed:
        return False
    idx = len(trimmed) - 1
    while idx > 0 and trimmed[idx] in _CLOSING_WRAPPERS:
        idx -= 1
    ch = trimmed[idx]
    if ch in _STRONG_SENTENCE_END:
        return True
    if ch == ".":
        prefix = trimmed[: idx + 1]
        if _DECIMAL_OR_VERSION_END_RE.search(prefix):
            return False
        if _ABBREVIATION_END_RE.search(prefix):
            return False
        return True
    return False


def _needs_space(left: str, right: str) -> bool:
    return (
        not _is_cjk(left)
        and not _is_cjk(right)
        and left not in "([{“‘-"
        and right not in ",.;:!?%)]}”’"
    )


def _build_layout_context(lines: list[OcrLine]) -> _LayoutContext:
    all_heights: list[int] = []
    wide_heights: list[int] = []
    wide_densities: list[float] = []
    lefts: list[int] = []
    rights: list[int] = []

    for line in lines:
        h: int | None = None
        if line.v_bounds is not None:
            h = max(1, line.v_bounds[1] - line.v_bounds[0])
            all_heights.append(h)
        if line.h_bounds is not None:
            lefts.append(line.h_bounds[0])
            rights.append(line.h_bounds[1])
            w = max(1, line.h_bounds[1] - line.h_bounds[0])
            if h is not None and w >= h * 4:
                wide_heights.append(h)
                if line.ink_density is not None:
                    wide_densities.append(line.ink_density)

    all_heights.sort()
    wide_heights.sort()
    wide_densities.sort()
    lefts.sort()
    rights.sort()

    raw_median_h = float(all_heights[len(all_heights) // 2]) if all_heights else 24.0
    body_height = float(wide_heights[len(wide_heights) // 2]) if wide_heights else raw_median_h
    body_ink_density = wide_densities[len(wide_densities) // 2] if wide_densities else None
    page_left = lefts[min(len(lefts) - 1, int(len(lefts) * 0.20))] if lefts else 0
    page_right = rights[min(len(rights) - 1, int(len(rights) * 0.85))] if rights else 0

    pitch_samples: list[_PitchSample] = []
    prev: OcrLine | None = None
    for line in lines:
        if line.v_bounds is not None and prev is not None and prev.v_bounds is not None:
            prev_cy = (prev.v_bounds[0] + prev.v_bounds[1]) * 0.5
            next_cy = (line.v_bounds[0] + line.v_bounds[1]) * 0.5
            pitch = next_cy - prev_cy
            prev_h = float(max(1, prev.v_bounds[1] - prev.v_bounds[0]))
            next_h = float(max(1, line.v_bounds[1] - line.v_bounds[0]))
            avg_h = (prev_h + next_h) * 0.5
            horiz_ok = (
                prev.h_bounds is None
                or line.h_bounds is None
                or (prev.h_bounds[1] >= line.h_bounds[0] and line.h_bounds[1] >= prev.h_bounds[0])
            )
            if (
                horiz_ok
                and avg_h * 0.65 < pitch < avg_h * 4.5
                and max(prev_h, next_h) / min(prev_h, next_h) < 1.35
            ):
                pitch_samples.append(
                    _PitchSample(
                        avg_height=avg_h,
                        center_y=(prev_cy + next_cy) * 0.5,
                        left=min(
                            prev.h_bounds[0] if prev.h_bounds else 0,
                            line.h_bounds[0] if line.h_bounds else 0,
                        ),
                        pitch=pitch,
                    )
                )
        prev = line

    all_pitches = sorted(s.pitch for s in pitch_samples)
    normal_pitch = all_pitches[min(len(all_pitches) - 1, int(len(all_pitches) * 0.25))] if len(all_pitches) >= 2 else None

    return _LayoutContext(
        body_height=body_height,
        normal_pitch=normal_pitch,
        pitch_samples=pitch_samples,
        page_left=page_left,
        page_right=page_right,
        body_ink_density=body_ink_density,
        reference_lines=lines,
    )


def _resolve_local_normal_pitch(prev_h: int, next_h: int, ctx: _LayoutContext) -> float | None:
    target_h = (prev_h + next_h) * 0.5
    matched = sorted(
        s.pitch
        for s in ctx.pitch_samples
        if max(s.avg_height, target_h) / max(1.0, min(s.avg_height, target_h)) <= 1.22
    )
    if len(matched) >= 2:
        return matched[min(len(matched) - 1, int(len(matched) * 0.25))]
    if len(matched) == 1:
        return matched[0]
    return ctx.normal_pitch


def _resolve_local_column_bounds(prev: OcrLine, nxt: OcrLine, ctx: _LayoutContext) -> tuple[int, int]:
    assert prev.h_bounds is not None and nxt.h_bounds is not None
    assert prev.v_bounds is not None and nxt.v_bounds is not None
    body_h = ctx.body_height
    anchor_left = min(prev.h_bounds[0], nxt.h_bounds[0])
    anchor_cy = (
        (prev.v_bounds[0] + prev.v_bounds[1]) * 0.5 + (nxt.v_bounds[0] + nxt.v_bounds[1]) * 0.5
    ) * 0.5
    max_v_span = (ctx.normal_pitch or (body_h * 1.6)) * 12.0

    aligned_lefts: list[int] = []
    aligned_rights: list[int] = []
    for ref in ctx.reference_lines:
        if ref.h_bounds is None or ref.v_bounds is None:
            continue
        ref_cy = (ref.v_bounds[0] + ref.v_bounds[1]) * 0.5
        if abs(ref_cy - anchor_cy) > max_v_span:
            continue
        if abs(ref.h_bounds[0] - anchor_left) <= body_h * 2.2:
            aligned_lefts.append(ref.h_bounds[0])
            aligned_rights.append(ref.h_bounds[1])

    if not aligned_rights:
        return anchor_left, max(prev.h_bounds[1], nxt.h_bounds[1])
    aligned_lefts.sort()
    aligned_rights.sort()
    col_left = aligned_lefts[min(len(aligned_lefts) - 1, int(len(aligned_lefts) * 0.25))]
    col_right = aligned_rights[min(len(aligned_rights) - 1, int(len(aligned_rights) * 0.85))]
    return col_left, max(col_right, prev.h_bounds[1], nxt.h_bounds[1])


def _is_horizontally_centered(line_x: tuple[int, int], col_left: int, col_right: int, body_h: float) -> bool:
    left_margin = line_x[0] - col_left
    right_margin = col_right - line_x[1]
    if left_margin < body_h * 1.5 or right_margin < body_h * 1.5:
        return False
    col_center = (col_left + col_right) * 0.5
    line_center = (line_x[0] + line_x[1]) * 0.5
    return abs(line_center - col_center) <= body_h * 1.25


def _is_heading_like_phrase(trimmed_text: str) -> bool:
    n = len(trimmed_text)
    if not (2 <= n <= 24):
        return False
    if any(ch in _CLAUSE_INTERNAL_PUNCT for ch in trimmed_text):
        return False
    last_ch = trimmed_text[-1]
    if last_ch in _CONTINUATION_END_CHARS or last_ch in _UNFINISHED_CHINESE_ENDING_CHARS:
        return False
    ascii_letters = sum(1 for ch in trimmed_text if ("a" <= ch <= "z") or ("A" <= ch <= "Z"))
    if ascii_letters > n / 2:
        words = [w for w in trimmed_text.split() if w]
        return 1 <= len(words) <= 7
    return n <= 20


def _estimate_avg_char_width(text: str, pixel_width: int, body_h: float) -> float:
    if not text:
        return body_h * 0.95
    cjk_units = 0.0
    for ch in text:
        if _is_cjk(ch):
            cjk_units += 1.0
        elif ch.isspace():
            cjk_units += 0.35
        else:
            cjk_units += 0.55
    measured = pixel_width / max(1.0, cjk_units)
    return max(body_h * 0.65, min(measured, body_h * 1.35))


def _estimate_first_token_width(next_text: str, char_height: float) -> float:
    trimmed = next_text.lstrip()
    if not trimmed:
        return char_height
    first = trimmed[0]
    if _is_cjk(first) or ("（" <= first <= "】"):
        if len(trimmed) >= 2 and trimmed[1] in _NO_LINE_START_PUNCT:
            return char_height * 1.65
        return char_height * 1.05
    length = 0
    while length < len(trimmed) and not trimmed[length].isspace() and not _is_cjk(trimmed[length]):
        length += 1
    return min(max(1, length) * char_height * 0.58, char_height * 12.0)


def _should_start_new_paragraph(
    prev: OcrLine,
    prev_text: str,
    nxt: OcrLine,
    next_text: str,
    ctx: _LayoutContext,
) -> bool:
    if prev.v_bounds is None or nxt.v_bounds is None:
        return ends_with_real_sentence_punct(prev_text)

    prev_y0, prev_y1 = prev.v_bounds
    next_y0, next_y1 = nxt.v_bounds
    prev_h = max(1, prev_y1 - prev_y0)
    next_h = max(1, next_y1 - next_y0)
    body_h = max(1.0, ctx.body_height)
    line_h = max(prev_h, next_h)
    gap = next_y0 - prev_y1

    if prev.h_bounds is None or nxt.h_bounds is None:
        return next_y0 <= prev_y0 or gap >= line_h

    prev_cy = (prev_y0 + prev_y1) * 0.5
    next_cy = (next_y0 + next_y1) * 0.5
    pitch = next_cy - prev_cy

    # Hard structural boundaries
    if next_cy <= prev_cy or gap >= 2.8 * body_h:
        return True
    if prev.h_bounds[1] < nxt.h_bounds[0] or nxt.h_bounds[1] < prev.h_bounds[0]:
        return True

    col_left, col_right = _resolve_local_column_bounds(prev, nxt, ctx)
    col_width = max(1, col_right - col_left)
    prev_width = max(1, prev.h_bounds[1] - prev.h_bounds[0])
    next_width = max(1, nxt.h_bounds[1] - nxt.h_bounds[0])

    local_normal_pitch = _resolve_local_normal_pitch(prev_h, next_h, ctx)
    pitch_ratio = (pitch / local_normal_pitch) if (local_normal_pitch and local_normal_pitch > 1.0) else None
    prev_char_w = _estimate_avg_char_width(prev_text, prev_width, body_h)
    trailing_space = float(max(0, col_right - prev.h_bounds[1]))

    # Clear first-line indent
    next_indent = nxt.h_bounds[0] - col_left
    prev_indent = prev.h_bounds[0] - col_left
    next_centered = _is_horizontally_centered(nxt.h_bounds, col_left, col_right, body_h)
    if not next_centered and next_indent >= body_h * 1.30 and prev_indent < body_h * 0.75:
        return True

    # Clear paragraph spacing jump
    if pitch_ratio is not None and pitch_ratio >= 1.28 and gap >= body_h * 0.55:
        return True

    # Previous line ends with real sentence punctuation
    if ends_with_real_sentence_punct(prev_text):
        if gap >= 2 * line_h:
            return True
        if pitch_ratio is not None and pitch_ratio >= 1.18 and gap >= body_h * 0.45:
            return True
        if nxt.h_bounds[0] - prev.h_bounds[0] > body_h * 0.5:
            return True
        if trailing_space >= prev_char_w * 1.8 and prev_width < col_width * 0.88:
            return True
        return False

    # Unified multi-signal scoring
    break_score = 0.0

    next_first_w = _estimate_first_token_width(next_text, body_h)
    excess_space = trailing_space - next_first_w
    if excess_space < prev_char_w * 0.85:
        break_score -= 1.4
    elif excess_space >= prev_char_w * 2.1 and prev_width < col_width * 0.88:
        break_score += 2.15
    elif excess_space >= prev_char_w * 1.25 and prev_width < col_width * 0.90:
        break_score += 0.95

    if pitch_ratio is not None:
        if pitch_ratio >= 1.15 and gap >= body_h * 0.35:
            break_score += 1.15
        elif pitch_ratio <= 1.08:
            break_score -= 0.5
    elif gap >= body_h * 1.25:
        break_score += 1.0

    next_very_short = next_width < body_h * 4.5 and len(next_text) <= 4
    prev_very_short = prev_width < body_h * 4.5 and len(prev_text) <= 4
    prev_clearly_taller = prev_h > body_h * 1.16 and prev_h > next_h * 1.16
    next_clearly_taller = next_h > body_h * 1.16 and next_h > prev_h * 1.16
    prev_noticeably_taller = (not next_very_short) and prev_h > next_h * 1.12 and prev_h > body_h * 1.08
    next_noticeably_taller = (not prev_very_short) and next_h > prev_h * 1.12 and next_h > body_h * 1.08

    if prev_clearly_taller or next_clearly_taller:
        break_score += 2.25
    elif prev_noticeably_taller or next_noticeably_taller:
        break_score += 1.05

    if (
        prev.ink_density is not None
        and nxt.ink_density is not None
        and prev.ink_density > 0.04
        and nxt.ink_density > 0.04
    ):
        if not next_very_short and (prev.ink_density / nxt.ink_density) >= 1.24:
            break_score += 1.85
        elif not prev_very_short and (nxt.ink_density / prev.ink_density) >= 1.24:
            break_score += 1.65

    if _is_horizontally_centered(prev.h_bounds, col_left, col_right, body_h) and not next_centered:
        break_score += 2.2

    trimmed_prev = prev_text.rstrip()
    if trimmed_prev:
        last_ch = trimmed_prev[-1]
        if last_ch in _CONTINUATION_END_CHARS:
            break_score -= 1.6
        elif last_ch in _UNFINISHED_CHINESE_ENDING_CHARS:
            break_score -= 0.85
        elif _is_heading_like_phrase(trimmed_prev):
            break_score += 0.65
        if last_ch in ("：", ":") and excess_space >= prev_char_w * 1.5:
            break_score += 0.5

    return break_score >= _BREAK_SCORE_THRESHOLD


def join_ocr_lines(lines: list[OcrLine]) -> str:
    """Reassemble OCR lines into natural paragraphs with noise stripped."""
    if not lines:
        return ""
    ctx = _build_layout_context(lines)
    parts: list[str] = []
    prev_line: OcrLine | None = None
    prev_cleaned = ""

    for line in lines:
        raw_trimmed = line.text.lstrip()
        starts_list = bool(_LIST_ITEM_START.search(raw_trimmed))
        cleaned = clean_single_line(line.text)
        if not cleaned:
            prev_line = None
            prev_cleaned = ""
            continue

        if parts:
            if (
                prev_line is None
                or starts_list
                or bool(_LIST_ITEM_START.search(cleaned))
                or _should_start_new_paragraph(prev_line, prev_cleaned, line, cleaned, ctx)
            ):
                parts.append("\n")
            else:
                prev_char = parts[-1][-1]
                if _needs_space(prev_char, cleaned[0]):
                    parts.append(" ")
        parts.append(cleaned)
        prev_line = line
        prev_cleaned = cleaned

    return "".join(parts).strip()
