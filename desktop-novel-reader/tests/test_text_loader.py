"""Unit tests for TXT encoding detection, chapter recognition, and large-file performance."""

from __future__ import annotations

import time
from pathlib import Path

from novel_reader.text_loader import detect_and_decode, load_book, parse_chapters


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


def test_detect_gbk_and_gb18030_and_utf16() -> None:
    gbk_bytes = SAMPLE_NOVEL.encode("gbk")
    text_gbk, enc_gbk = detect_and_decode(gbk_bytes)
    assert enc_gbk in ("gbk", "gb18030")
    assert "剑指苍穹" in text_gbk

    # Character outside GBK but valid in GB18030 (e.g., U+20000 CJK Ext B)
    gb18030_sample = "第一章 测试生僻字\n正文包含扩展汉字：\U00020000 结束。\n"
    gb18030_bytes = gb18030_sample.encode("gb18030")
    text_18030, enc_18030 = detect_and_decode(gb18030_bytes)
    assert enc_18030 == "gb18030"
    assert "\U00020000" in text_18030

    utf16_bytes = SAMPLE_NOVEL.encode("utf-16")
    text_16, enc_16 = detect_and_decode(utf16_bytes)
    assert enc_16 == "utf-16"
    assert "初入江湖" in text_16


def test_chapter_detection_and_offset_lookup() -> None:
    chapters = parse_chapters(SAMPLE_NOVEL)
    titles = [c.title for c in chapters]
    assert len(chapters) == 5
    assert titles[0].startswith("序章")
    assert titles[1] == "第一章 初入江湖"
    assert titles[2] == "第二章 夜雨孤舟"
    assert titles[3] == "第103章 剑指苍穹"
    assert titles[4] == "番外一 旧日时光"

    # Offsets must be strictly increasing and cover to end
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


def test_large_novel_load_and_chapter_index_performance(tmp_path: Path) -> None:
    """Verify a ~5MB Chinese TXT novel loads and parses quickly without freezing."""
    chunk = "少年行于苍茫山野之间，清风拂袖，星河低垂，心中自有万丈豪情。\n" * 60
    parts = [f"第{i}章 沧海浮沉之卷{i}\n{chunk}\n" for i in range(1, 801)]
    big_text = "".join(parts)
    big_file = tmp_path / "large_novel.txt"
    big_file.write_text(big_text, encoding="utf-8")
    assert big_file.stat().st_size > 4_000_000

    t0 = time.perf_counter()
    doc = load_book(big_file)
    elapsed_ms = (time.perf_counter() - t0) * 1000.0

    assert len(doc.chapters) == 800
    assert doc.chapter_index_for_offset(doc.chapters[500].start_offset + 10) == 500
    assert elapsed_ms < 1500.0, f"Large novel load took too long: {elapsed_ms:.1f}ms"
