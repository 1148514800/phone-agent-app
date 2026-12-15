"""Unit tests for TXT encoding detection, manual override, chapter parsing, and UTF-16 index mapping."""

from __future__ import annotations

from pathlib import Path
import time

from novel_reader.text_loader import detect_and_decode, load_book, parse_chapters
from novel_reader.ui.text_view import Utf16IndexMapper


SAMPLE_NOVEL = """序章 风起青萍之末
那年秋天的风，吹过江南古镇的青石板路，卷起几片泛黄的梧桐叶。
少年站在桥头，望着远方的云层，心中默念着即将踏上的漫长旅途。

第一章 初入江湖
清晨的薄雾还未散尽，客栈门前已经停了两匹骏马。
掌柜擦了擦柜台，抬头看了看门外的天色。

第二章 夜雨孤舟
大雨倾盆而下，江面泛起层层白浪。
乌篷船在波涛间起伏，灯火摇曳不定。

第103章 剑指苍穹
山巅之上，寒风凛冽，长剑出鞘发出一声清越龙吟。

番外一 旧日时光
多年以后，故人重逢于西湖岸边。
"""

TRADITIONAL_BIG5_NOVEL = """第一章 江湖風雲起
這是一個關於劍與遠方的故事。他們在夜雨之中走過長街，心中默念著曾經的誓言。
「你還記得那年春天嗎？」少年望著遠方的雲層，輕聲問道。
"""


def test_detect_utf8_and_utf8_bom() -> None:
    utf8_bytes = SAMPLE_NOVEL.encode("utf-8")
    text, enc = detect_and_decode(utf8_bytes)
    assert enc == "utf-8"
    assert "初入江湖" in text

    bom_bytes = b"\xef\xbb\xbf" + utf8_bytes
    text_bom, enc_bom = detect_and_decode(bom_bytes)
    assert enc_bom == "utf-8-sig"
    assert not text_bom.startswith("\ufeff")
    assert "夜雨孤舟" in text_bom


def test_detect_gbk_gb18030_big5_and_utf16() -> None:
    gbk_bytes = SAMPLE_NOVEL.encode("gbk")
    text_gbk, enc_gbk = detect_and_decode(gbk_bytes)
    assert enc_gbk in ("gbk", "gb18030")
    assert "剑指苍穹" in text_gbk

    gb18030_sample = "第一章 测试生僻字\n正文包含扩展汉字：\U00020000 结束。\n"
    gb18030_bytes = gb18030_sample.encode("gb18030")
    text_18030, enc_18030 = detect_and_decode(gb18030_bytes)
    assert enc_18030 == "gb18030"
    assert "\U00020000" in text_18030

    # Big5 Traditional Chinese must not be misidentified as GBK/GB18030
    big5_bytes = TRADITIONAL_BIG5_NOVEL.encode("big5")
    text_big5, enc_big5 = detect_and_decode(big5_bytes)
    assert enc_big5 == "big5"
    assert "江湖風雲起" in text_big5

    # UTF-16 with BOM and BOM-less UTF-16LE
    utf16_bytes = SAMPLE_NOVEL.encode("utf-16")
    text_16, enc_16 = detect_and_decode(utf16_bytes)
    assert enc_16 == "utf-16"
    assert "初入江湖" in text_16

    bomless_utf16le = ("Chapter 1 Hello\n" * 8 + "第一章 测试\n").encode("utf-16-le")
    text_le, enc_le = detect_and_decode(bomless_utf16le)
    assert enc_le == "utf-16-le"
    assert "第一章 测试" in text_le


def test_manual_encoding_override() -> None:
    raw = TRADITIONAL_BIG5_NOVEL.encode("big5")
    text, enc = detect_and_decode(raw, preferred_encoding="big5")
    assert enc == "big5"
    assert "江湖風雲起" in text

    gbk_raw = SAMPLE_NOVEL.encode("gbk")
    text_gb, enc_gb = detect_and_decode(gbk_raw, preferred_encoding="gb18030")
    assert enc_gb == "gb18030"
    assert "初入江湖" in text_gb


def test_chapter_detection_and_offset_lookup() -> None:
    chapters = parse_chapters(SAMPLE_NOVEL)
    titles = [c.title for c in chapters]
    assert len(chapters) == 5
    assert titles[0].startswith("序章")
    assert titles[1] == "第一章 初入江湖"
    assert titles[2] == "第二章 夜雨孤舟"
    assert titles[3] == "第103章 剑指苍穹"
    assert titles[4] == "番外一 旧日时光"

    for i in range(len(chapters) - 1):
        assert chapters[i].start_offset < chapters[i + 1].start_offset
        assert chapters[i].end_offset == chapters[i + 1].start_offset
    assert chapters[-1].end_offset == len(SAMPLE_NOVEL)


def test_english_and_numeric_fallback_and_no_chapters(tmp_path: Path) -> None:
    eng = "Chapter 1 Dawn\nHello world.\n\nChapter 2 Dusk\nGoodbye world.\n"
    eng_chapters = parse_chapters(eng)
    assert len(eng_chapters) == 2
    assert eng_chapters[0].title == "Chapter 1 Dawn"

    numeric = "1、启程\n内容一\n\n2、遇险\n内容二\n\n3、脱困\n内容三\n"
    num_chapters = parse_chapters(numeric)
    assert len(num_chapters) == 3

    plain_file = tmp_path / "plain_essay.txt"
    plain_file.write_text("这是一篇没有任何章节标题的纯文本散文。\n第二段依然没有章节号。\n", encoding="utf-8")
    doc = load_book(plain_file)
    assert doc.has_chapters is False
    assert doc.chapters == []
    assert doc.chapter_index_for_offset(10) == -1
    assert "纯文本散文" in doc.text


def test_utf16_index_mapper_exact_bijection() -> None:
    # Fast path for BMP-only text
    bmp = Utf16IndexMapper("第一章 江湖夜雨十年灯")
    assert bmp.has_surrogates is False
    assert bmp.py_to_qt(5) == 5
    assert bmp.qt_to_py(5) == 5

    # Mixed emojis + CJK Ext B surrogate pairs
    mixed = "A😀😁中\U00020000文🚀结束"
    mapper = Utf16IndexMapper(mixed)
    assert mapper.has_surrogates is True

    # Verify every Python code-point index matches true UTF-16 code-unit length of prefix
    for py_idx in range(len(mixed) + 1):
        expected_qt = len(mixed[:py_idx].encode("utf-16-le")) // 2
        assert mapper.py_to_qt(py_idx) == expected_qt
        assert mapper.qt_to_py(expected_qt) == py_idx

    # Mid-surrogate Qt positions map safely back to the owning astral character's Python index
    assert mapper.qt_to_py(2) == 1  # low surrogate of 😀
    assert mapper.qt_to_py(4) == 2  # low surrogate of 😁


def test_large_novel_load_and_chapter_index_performance(tmp_path: Path) -> None:
    chunk = "少年行于苍茫山野之间，清风拂袖，星河低垂，心中自有万丈豪情。\n" * 60
    parts = [f"第{i}章 沧海浮沉之卷{i}\n{chunk}\n" for i in range(1, 801)]
    big_file = tmp_path / "large_novel.txt"
    big_file.write_text("".join(parts), encoding="utf-8")
    assert big_file.stat().st_size > 4_000_000

    t0 = time.perf_counter()
    doc = load_book(big_file)
    elapsed_ms = (time.perf_counter() - t0) * 1000.0

    assert len(doc.chapters) == 800
    assert doc.chapter_index_for_offset(doc.chapters[500].start_offset + 10) == 500
    assert elapsed_ms < 1500.0, f"Large novel load took too long: {elapsed_ms:.1f}ms"
