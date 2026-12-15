"""TXT novel encoding detection, streaming load, and Chinese/English chapter parsing."""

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

# Secondary fallback pattern when primary matches nothing (e.g., "001 开始", "12、夜雨")
_NUMERIC_CHAPTER_RE = re.compile(
    r"^[ \t\u3000]*([0-9]{1,5}[ \t]*[、\.．:：\-—][ \t]*[^\n]{1,35})[ \t\u3000]*$",
    re.MULTILINE,
)

_MAX_TITLE_LEN = 64


def detect_and_decode(raw: bytes) -> tuple[str, str]:
    """Detect common Chinese/Unicode encodings and decode bytes to normalized text.

    Supported encodings: UTF-8 BOM, UTF-8, UTF-16, UTF-32, GBK, GB18030, Big5.
    """
    if not raw:
        return "", "utf-8"

    # 1. Explicit BOM checks
    if raw.startswith(b"\xef\xbb\xbf"):
        return raw.decode("utf-8-sig", errors="replace"), "utf-8-sig"
    if raw.startswith((b"\xff\xfe\x00\x00", b"\x00\x00\xfe\xff")):
        return raw.decode("utf-32", errors="replace"), "utf-32"
    if raw.startswith((b"\xff\xfe", b"\xfe\xff")):
        return raw.decode("utf-16", errors="replace"), "utf-16"

    # 2. Strict decoding attempts in reliability order
    for encoding in ("utf-8", "gbk", "gb18030", "big5"):
        try:
            return raw.decode(encoding, errors="strict"), encoding
        except UnicodeDecodeError:
            continue

    # 3. Best-effort fallback choosing minimal replacement characters
    candidates: list[tuple[int, str, str]] = []
    for encoding in ("gb18030", "utf-8", "big5"):
        decoded = raw.decode(encoding, errors="replace")
        bad_count = decoded.count("\ufffd")
        candidates.append((bad_count, encoding, decoded))
    candidates.sort(key=lambda item: item[0])
    _, best_enc, best_text = candidates[0]
    return best_text, best_enc


def normalize_newlines(text: str) -> str:
    if "\r" not in text:
        return text
    return text.replace("\r\n", "\n").replace("\r", "\n")


def parse_chapters(text: str) -> list[Chapter]:
    """Detect chapter boundaries in novel text.

    Returns an empty list if no reliable chapter headings are found; callers
    still display and scroll the entire text seamlessly.
    """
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
        # Only accept numeric headings if there are at least 3 distinct headings
        # separated across the document to avoid matching short inline lists.
        if len(fallback) >= 3:
            matches = fallback

    if not matches:
        return []

    chapters: list[Chapter] = []
    first_offset = matches[0][0]
    if first_offset > 0 and len(text[:first_offset].strip()) >= 40:
        chapters.append(
            Chapter(
                index=0,
                title="序 / 正文前",
                start_offset=0,
                end_offset=first_offset,
            )
        )

    total_len = len(text)
    for idx, (start_pos, title) in enumerate(matches):
        end_pos = matches[idx + 1][0] if idx + 1 < len(matches) else total_len
        chapters.append(
            Chapter(
                index=len(chapters),
                title=title,
                start_offset=start_pos,
                end_offset=end_pos,
            )
        )

    return chapters


def load_book(file_path: str | Path) -> BookDocument:
    """Load a local TXT novel from disk, detecting encoding and chapters."""
    path = Path(file_path).expanduser().resolve()
    raw = path.read_bytes()
    text, encoding = detect_and_decode(raw)
    text = normalize_newlines(text)
    chapters = parse_chapters(text)
    return BookDocument(
        file_path=str(path),
        title=path.stem or path.name,
        encoding=encoding,
        text=text,
        chapters=chapters,
    )
