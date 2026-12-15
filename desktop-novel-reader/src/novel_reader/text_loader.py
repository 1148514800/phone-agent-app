"""TXT novel encoding detection, manual override, and chapter parsing."""

from __future__ import annotations

from pathlib import Path
import re

from novel_reader.models import BookDocument, Chapter

# Primary chapter heading patterns (Chinese & English)
_PRIMARY_CHAPTER_RE = re.compile(
    r"^[ \t\u3000]*("
    r"(?:第[ \t\u3000]*[零〇一二三四五六七八九十百千万亿两0-9０-９]+[ \t\u3000]*[章节回卷部集篇幕节](?:[ \t\u3000:：\-—、\.][^\n]{0,45})?)"
    r"|(?:[序楔引前终尾][章子言幕声](?:[ \t\u3000:：\-—][^\n]{0,35})?)"
    r"|(?:(?:前言|后记|番外|终章|尾声|大结局|正文卷)(?:[ \t\u3000:：\-—0-9一二三四五六七八九十][^\n]{0,35})?)"
    r"|(?:(?:Chapter|CHAPTER|Part|PART|Volume|VOLUME|Prologue|Epilogue)[ \t]+[0-9IVXLCivxlc]+(?:[ \t:\-—\.][^\n]{0,45})?)"
    r")[ \t\u3000]*$",
    re.MULTILINE,
)

# Secondary fallback when primary finds nothing (e.g. "12、夜雨")
_NUMERIC_CHAPTER_RE = re.compile(
    r"^[ \t\u3000]*([0-9]{1,5}[ \t]*[、\.．:：\-—][ \t]*[^\n]{1,35})[ \t\u3000]*$",
    re.MULTILINE,
)

_MAX_TITLE_LEN = 64

# High-frequency Simplified + Traditional Chinese characters and punctuation used
# to disambiguate legacy encodings (e.g. GBK/GB18030 vs Big5) without external deps.
_COMMON_CJK_AND_PUNCT = frozenset(
    "的一是不了人我在有他这为之大来以个中上们到说国和地也子时道出而要于就下得可你年生自会那后能对着事其里所去行过家十用发天如然作方成者多日都三小军二无同么经法当起与好看学进种将还分此心前面又定见只主没公从"
    "這為來個們說國時出要於得生會後對裡去過發然方者多無同麼經法當起與學進種將還分面定見只主沒從"
    "，。！？、；：“”‘’（）《》【】「」『』—…\n\r\t "
)


def _readability_score(text: str) -> float:
    """Score decoded Chinese/ASCII text quality on a bounded prefix sample."""
    sample = text[:16_384]
    if not sample:
        return 0.0
    score = 0.0
    for ch in sample:
        code = ord(ch)
        if ch in _COMMON_CJK_AND_PUNCT:
            score += 3.0
        elif 0x4E00 <= code <= 0x9FFF:
            score += 1.0
        elif 0x20 <= code <= 0x7E:
            score += 0.5
        elif ch == "\ufffd" or (code < 0x20 and ch not in "\n\r\t"):
            score -= 8.0
        elif 0xE000 <= code <= 0xF8FF:  # Private Use Area (often mojibake)
            score -= 4.0
        else:
            score -= 0.5
    return score / len(sample)


def _detect_bomless_utf16(raw: bytes) -> str | None:
    """Detect BOM-less UTF-16LE/BE via null-byte parity on ASCII/newline positions."""
    sample = raw[:4096]
    if len(sample) < 4 or len(raw) % 2 != 0:
        return None
    even_zeros = sample[0::2].count(0)
    odd_zeros = sample[1::2].count(0)
    half = len(sample) // 2
    if odd_zeros > half * 0.25 and even_zeros < half * 0.05:
        return "utf-16-le"
    if even_zeros > half * 0.25 and odd_zeros < half * 0.05:
        return "utf-16-be"
    return None


def detect_and_decode(raw: bytes, preferred_encoding: str = "auto") -> tuple[str, str]:
    """Decode raw TXT bytes using manual encoding override or automatic detection.

    Supports UTF-8, UTF-8 BOM, UTF-16 (with/without BOM), UTF-32, GBK, GB18030, Big5.
    """
    if not raw:
        return "", "utf-8" if preferred_encoding in ("", "auto") else preferred_encoding

    pref = (preferred_encoding or "auto").strip().lower()
    if pref != "auto":
        try:
            text = raw.decode(pref, errors="replace")
            if pref == "utf-8" and text.startswith("\ufeff"):
                text = text.lstrip("\ufeff")
            return text, pref
        except LookupError:
            pass  # Unknown override falls through to auto-detection

    # 1. Explicit BOM checks
    if raw.startswith(b"\xef\xbb\xbf"):
        return raw.decode("utf-8-sig", errors="replace"), "utf-8-sig"
    if raw.startswith((b"\xff\xfe\x00\x00", b"\x00\x00\xfe\xff")):
        return raw.decode("utf-32", errors="replace"), "utf-32"
    if raw.startswith((b"\xff\xfe", b"\xfe\xff")):
        return raw.decode("utf-16", errors="replace"), "utf-16"

    # 2. BOM-less UTF-16 heuristic
    utf16_guess = _detect_bomless_utf16(raw)
    if utf16_guess is not None:
        try:
            return raw.decode(utf16_guess, errors="strict"), utf16_guess
        except UnicodeDecodeError:
            pass

    # 3. Strict UTF-8 (near-zero false positive on legacy CJK byte streams)
    try:
        return raw.decode("utf-8", errors="strict"), "utf-8"
    except UnicodeDecodeError:
        pass

    # 4. Disambiguate legacy CJK encodings (GBK / GB18030 vs Big5)
    strict_candidates: list[tuple[float, str, str]] = []
    gb_enc = None
    gb_text = None
    for enc in ("gbk", "gb18030"):
        try:
            gb_text = raw.decode(enc, errors="strict")
            gb_enc = enc
            break
        except UnicodeDecodeError:
            continue
    if gb_enc is not None and gb_text is not None:
        strict_candidates.append((_readability_score(gb_text), gb_enc, gb_text))

    try:
        big5_text = raw.decode("big5", errors="strict")
        strict_candidates.append((_readability_score(big5_text), "big5", big5_text))
    except UnicodeDecodeError:
        pass

    if strict_candidates:
        strict_candidates.sort(key=lambda item: item[0], reverse=True)
        _, best_enc, best_text = strict_candidates[0]
        return best_text, best_enc

    # 5. Resilient fallback for files with partial byte corruption
    fallback: list[tuple[int, float, str, str]] = []
    for enc in ("gb18030", "utf-8", "big5"):
        decoded = raw.decode(enc, errors="replace")
        bad = decoded.count("\ufffd")
        fallback.append((bad, -_readability_score(decoded), enc, decoded))
    fallback.sort(key=lambda item: (item[0], item[1]))
    _, _, best_enc, best_text = fallback[0]
    return best_text, best_enc


def normalize_newlines(text: str) -> str:
    if "\r" not in text:
        return text
    return text.replace("\r\n", "\n").replace("\r", "\n")


def parse_chapters(text: str) -> list[Chapter]:
    """Detect chapter boundaries in novel text; empty list if none found."""
    if not text:
        return []

    matches = [
        (m.start(), m.group(1).strip())
        for m in _PRIMARY_CHAPTER_RE.finditer(text)
        if 0 < len(m.group(1).strip()) <= _MAX_TITLE_LEN
    ]

    if not matches:
        fallback = [
            (m.start(), m.group(1).strip())
            for m in _NUMERIC_CHAPTER_RE.finditer(text)
            if 0 < len(m.group(1).strip()) <= _MAX_TITLE_LEN
        ]
        if len(fallback) >= 3:
            matches = fallback

    if not matches:
        return []

    chapters: list[Chapter] = []
    first_offset = matches[0][0]
    if first_offset > 0 and len(text[:first_offset].strip()) >= 40:
        chapters.append(
            Chapter(index=0, title="序 / 正文前", start_offset=0, end_offset=first_offset)
        )

    total_len = len(text)
    for idx, (start_pos, title) in enumerate(matches):
        end_pos = matches[idx + 1][0] if idx + 1 < len(matches) else total_len
        chapters.append(
            Chapter(index=len(chapters), title=title, start_offset=start_pos, end_offset=end_pos)
        )

    return chapters


def load_book(file_path: str | Path, preferred_encoding: str = "auto") -> BookDocument:
    """Load a local TXT novel from disk, detecting (or applying manual) encoding and chapters."""
    path = Path(file_path).expanduser().resolve()
    raw = path.read_bytes()
    text, encoding = detect_and_decode(raw, preferred_encoding=preferred_encoding)
    text = normalize_newlines(text)
    chapters = parse_chapters(text)
    return BookDocument(
        file_path=str(path),
        title=path.stem or path.name,
        encoding=encoding,
        text=text,
        chapters=chapters,
    )
