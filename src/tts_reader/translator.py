from __future__ import annotations

import json
import logging
import re
import urllib.parse
import urllib.request

LOGGER = logging.getLogger(__name__)

_ENGLISH_CHAR_RE = re.compile(r"[a-zA-Z]")
_ENGLISH_WORD_RE = re.compile(r"\b[a-zA-Z]{2,}\b")
_CHINESE_CHAR_RE = re.compile(r"[\u4e00-\u9fff]")
_ENGLISH_PHRASE_RE = re.compile(r"\b[a-zA-Z]{2,}(?:\s+[a-zA-Z]+)+\b")


def is_english_paragraph(paragraph: str) -> bool:
    """
    判断单个段落是否属于需要自动英译中的「英文主干段」（同步 Android v0.3.6 规则）：
    - 纯英文段（0 汉字）：含 >= 2 个英文单词或 >= 5 个英文字母即翻译（覆盖短英文标题如 "Quick Start"，跳过孤立缩写如 "PDF"）；
    - 混排段（含汉字）：按 1 汉字 ≈ 3 英文字母语义当量加权，仅当英文单词 >= 4、英文字母 >= 24 且语义占比 >= 70% 时判定为英文段，
      彻底保护“中文技术文章夹杂 SAP / QACP / Visual Studio / General Agent System 等专有名词”不被误翻。
    """
    if not paragraph or not paragraph.strip():
        return False

    english_chars = len(_ENGLISH_CHAR_RE.findall(paragraph))
    if english_chars < 3:
        return False

    chinese_chars = len(_CHINESE_CHAR_RE.findall(paragraph))
    english_words = len(_ENGLISH_WORD_RE.findall(paragraph))

    if chinese_chars == 0:
        return english_words >= 2 or english_chars >= 5

    if english_words >= 4 and english_chars >= 24 and _ENGLISH_PHRASE_RE.search(paragraph):
        weighted_ratio = english_chars / (english_chars + chinese_chars * 3)
        if weighted_ratio >= 0.70:
            return True

    return False


def is_mostly_english(text: str) -> bool:
    """
    判断文本是否包含需要自动英译中的英文主干段落。
    若所有段落均为主体中文（含技术术语/产品名），返回 False，由 Edge-TTS 直接自然中英混读。
    """
    if not text or not text.strip():
        return False
    paragraphs = [line.strip() for line in text.splitlines() if line.strip()]
    if not paragraphs:
        return False
    return any(is_english_paragraph(p) for p in paragraphs)


def translate_mixed_text(text: str, timeout: float = 5.0) -> tuple[str, bool]:
    """
    按段落粒度智能英译中（同步 Android v0.3.6 策略）：
    - 中文主干段原样保留（0 延迟、0 误翻）；
    - 相邻英文段合并发一次显式 sl=en 翻译请求，保留跨段上下文；
    - 无英文段时直接返回 (text, False)，零网络请求。
    """
    if not text or not text.strip():
        return text, False

    paragraphs = [line.strip() for line in text.splitlines() if line.strip()]
    if not paragraphs:
        return text, False

    flags = [is_english_paragraph(p) for p in paragraphs]
    if not any(flags):
        return text, False

    if all(flags):
        translated = translate_to_chinese(text, timeout=timeout, source_lang="en")
        if translated:
            return translated, True
        return text, False

    out_parts: list[str] = []
    translated_any = False
    i = 0
    n = len(paragraphs)
    while i < n:
        if not flags[i]:
            out_parts.append(paragraphs[i])
            i += 1
            continue

        group_end = i
        while group_end + 1 < n and flags[group_end + 1]:
            group_end += 1
        group_text = "\n".join(paragraphs[i : group_end + 1])
        translated = translate_to_chinese(group_text, timeout=timeout, source_lang="en")
        if translated:
            out_parts.append(translated)
            translated_any = True
        else:
            out_parts.append(group_text)
        i = group_end + 1

    return "\n".join(out_parts), translated_any


def translate_to_chinese(text: str, timeout: float = 5.0, source_lang: str = "en") -> str | None:
    """
    使用双通道免 Key 翻译接口将英文翻译为中文。
    通道 1: Google Translate API (POST 提交，已判定英文段显式传 sl=en)
    通道 2: MyMemory Translation API (分段 <= 340 字自动备用容灾)
    """
    if not text or not text.strip():
        return None

    res = _translate_google(text, timeout=timeout, source_lang=source_lang)
    if res:
        return res

    res = _translate_mymemory_chunked(text, timeout=timeout)
    if res:
        return res

    return None


def _translate_google(text: str, timeout: float = 5.0, source_lang: str = "en") -> str | None:
    try:
        url = "https://translate.googleapis.com/translate_a/single"
        data = urllib.parse.urlencode({
            "client": "gtx",
            "sl": source_lang,
            "tl": "zh-CN",
            "dt": "t",
            "q": text,
        }).encode("utf-8")

        req = urllib.request.Request(
            url,
            data=data,
            headers={"User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64)"},
        )

        with urllib.request.urlopen(req, timeout=timeout) as response:
            result = json.loads(response.read().decode("utf-8"))
            if result and isinstance(result, list) and len(result) > 0:
                parts = [part[0] for part in result[0] if part and part[0]]
                translated = "".join(parts).strip()
                if translated:
                    LOGGER.info(
                        "Google Translate(%s->zh-CN) success (%d chars -> %d chars)",
                        source_lang,
                        len(text),
                        len(translated),
                    )
                    return translated
    except Exception as exc:
        LOGGER.warning("Google translation failed (%s): %s", type(exc).__name__, exc)
    return None


def _split_for_mymemory(text: str, max_len: int = 340) -> list[str]:
    segments: list[str] = []
    for raw_para in text.splitlines():
        para = raw_para.strip()
        if not para:
            continue
        while len(para) > max_len:
            cut = max(para.rfind(". ", 0, max_len), para.rfind(" ", 0, max_len))
            if cut < max_len // 3:
                cut = max_len
            segments.append(para[:cut].strip())
            para = para[cut:].strip()
        if para:
            segments.append(para)
    return segments


def _translate_mymemory_chunked(text: str, timeout: float = 5.0) -> str | None:
    segments = _split_for_mymemory(text, max_len=340)
    if not segments:
        return None
    translated_parts: list[str] = []
    any_ok = False
    for seg in segments:
        piece = _translate_mymemory_single(seg, timeout=timeout)
        if piece:
            translated_parts.append(piece)
            any_ok = True
        else:
            translated_parts.append(seg)
    if not any_ok:
        return None
    joined = "\n".join(translated_parts).strip()
    LOGGER.info("MyMemory Translate fallback success (%d segments, %d -> %d chars)", len(segments), len(text), len(joined))
    return joined


def _translate_mymemory_single(segment: str, timeout: float = 5.0) -> str | None:
    try:
        query_text = segment[:450]
        url = f"https://api.mymemory.translated.net/get?q={urllib.parse.quote(query_text)}&langpair=en|zh-CN"
        req = urllib.request.Request(
            url,
            headers={"User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64)"},
        )

        with urllib.request.urlopen(req, timeout=timeout) as response:
            result = json.loads(response.read().decode("utf-8"))
            if result.get("responseStatus") == 200:
                translated = result.get("responseData", {}).get("translatedText", "").strip()
                if translated and not translated.startswith("MYMEMORY WARNING"):
                    return translated
    except Exception as exc:
        LOGGER.warning("MyMemory translation failed (%s): %s", type(exc).__name__, exc)
    return None
