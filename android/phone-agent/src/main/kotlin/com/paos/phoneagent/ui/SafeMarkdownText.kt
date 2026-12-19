package com.paos.phoneagent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp

/**
 * Pure static, zero-WebView, zero-execution Markdown renderer for assistant replies (Phase 3.4 Section 5.2).
 *
 * Security guarantees:
 * - Strictly renders plain Compose Text/Column/Row elements.
 * - Never executes HTML, scripts, code blocks, remote image/network requests, or tool calls.
 * - Supports headings (# / ## / ###), bullet & numbered lists, fenced code blocks (```),
 *   basic pipe tables (| a | b |), and inline **bold** / `code`.
 */
sealed interface MarkdownBlock {
    data class Heading(val level: Int, val text: String) : MarkdownBlock
    data class BulletItem(val bullet: String, val text: String) : MarkdownBlock
    data class CodeBlock(val language: String, val code: String) : MarkdownBlock
    data class TableBlock(val headers: List<String>, val rows: List<List<String>>) : MarkdownBlock
    data class Paragraph(val text: String) : MarkdownBlock
}

object SafeMarkdownParser {
    private val HEADING_REGEX = Regex("^(#{1,3})\\s+(.+)$")
    private val BULLET_REGEX = Regex("^[-*]\\s+(.+)$")
    private val NUMBERED_REGEX = Regex("^(\\d+\\.)\\s+(.+)$")
    private val TABLE_SEP_REGEX = Regex("^\\|?(\\s*:?-+:?\\s*\\|)+(\\s*:?-+:?\\s*)?\\|?$")

    fun parse(markdown: String): List<MarkdownBlock> {
        if (markdown.isBlank()) return emptyList()
        val lines = markdown.replace("\r\n", "\n").split('\n')
        val blocks = mutableListOf<MarkdownBlock>()
        var i = 0
        val paragraphBuf = mutableListOf<String>()

        fun flushParagraph() {
            if (paragraphBuf.isNotEmpty()) {
                blocks += MarkdownBlock.Paragraph(paragraphBuf.joinToString("\n"))
                paragraphBuf.clear()
            }
        }

        while (i < lines.size) {
            val raw = lines[i]
            val trimmed = raw.trim()

            if (trimmed.startsWith("```")) {
                flushParagraph()
                val lang = trimmed.removePrefix("```").trim()
                val codeLines = mutableListOf<String>()
                i += 1
                while (i < lines.size && !lines[i].trim().startsWith("```")) {
                    codeLines += lines[i]
                    i += 1
                }
                if (i < lines.size) i += 1 // consume closing fence
                blocks += MarkdownBlock.CodeBlock(lang, codeLines.joinToString("\n"))
                continue
            }

            if (trimmed.isEmpty()) {
                flushParagraph()
                i += 1
                continue
            }

            // Basic Markdown table: header row + separator row + 0+ body rows
            if (trimmed.contains('|') && i + 1 < lines.size && TABLE_SEP_REGEX.matches(lines[i + 1].trim())) {
                flushParagraph()
                val headers = splitTableRow(trimmed)
                i += 2
                val rows = mutableListOf<List<String>>()
                while (i < lines.size && lines[i].trim().contains('|') && lines[i].trim().isNotEmpty()) {
                    rows += splitTableRow(lines[i].trim())
                    i += 1
                }
                blocks += MarkdownBlock.TableBlock(headers, rows)
                continue
            }

            val headingMatch = HEADING_REGEX.matchEntire(trimmed)
            if (headingMatch != null) {
                flushParagraph()
                blocks += MarkdownBlock.Heading(
                    level = headingMatch.groupValues[1].length,
                    text = headingMatch.groupValues[2].trim()
                )
                i += 1
                continue
            }

            val bulletMatch = BULLET_REGEX.matchEntire(trimmed)
            if (bulletMatch != null) {
                flushParagraph()
                blocks += MarkdownBlock.BulletItem("•", bulletMatch.groupValues[1].trim())
                i += 1
                continue
            }

            val numberedMatch = NUMBERED_REGEX.matchEntire(trimmed)
            if (numberedMatch != null) {
                flushParagraph()
                blocks += MarkdownBlock.BulletItem(
                    numberedMatch.groupValues[1],
                    numberedMatch.groupValues[2].trim()
                )
                i += 1
                continue
            }

            paragraphBuf += raw
            i += 1
        }
        flushParagraph()
        return blocks
    }

    private fun splitTableRow(line: String): List<String> =
        line.trim().trim('|').split('|').map { it.trim() }

    fun parseInline(text: String, codeBg: Color): AnnotatedString {
        if ('`' !in text && "**" !in text) return AnnotatedString(text)
        return buildAnnotatedString { appendInline(text, codeBg) }
    }

    private fun AnnotatedString.Builder.appendInline(text: String, codeBg: Color) {
        var idx = 0
        while (idx < text.length) {
            if (text.startsWith("**", idx)) {
                val end = text.indexOf("**", idx + 2)
                if (end > idx + 2) {
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                        append(text.substring(idx + 2, end))
                    }
                    idx = end + 2
                    continue
                }
            }
            if (text[idx] == '`') {
                val end = text.indexOf('`', idx + 1)
                if (end > idx + 1) {
                    withStyle(
                        SpanStyle(
                            fontFamily = FontFamily.Monospace,
                            background = codeBg
                        )
                    ) {
                        append(text.substring(idx + 1, end))
                    }
                    idx = end + 1
                    continue
                }
            }
            append(text[idx])
            idx += 1
        }
    }
}

@Composable
fun SafeMarkdownText(
    markdown: String,
    textColor: Color,
    modifier: Modifier = Modifier
) {
    val blocks = remember(markdown) { SafeMarkdownParser.parse(markdown) }
    val inlineCodeBg = MaterialTheme.colorScheme.surfaceContainerHigh

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        blocks.forEach { block ->
            when (block) {
                is MarkdownBlock.Heading -> {
                    val style = when (block.level) {
                        1 -> MaterialTheme.typography.titleMedium
                        2 -> MaterialTheme.typography.titleSmall
                        else -> MaterialTheme.typography.bodyMedium
                    }
                    Text(
                        text = remember(block.text, inlineCodeBg) { SafeMarkdownParser.parseInline(block.text, inlineCodeBg) },
                        style = style,
                        fontWeight = FontWeight.Bold,
                        color = textColor
                    )
                }
                is MarkdownBlock.BulletItem -> {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(start = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = block.bullet,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = textColor
                        )
                        Text(
                            text = remember(block.text, inlineCodeBg) { SafeMarkdownParser.parseInline(block.text, inlineCodeBg) },
                            style = MaterialTheme.typography.bodyMedium,
                            color = textColor,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                is MarkdownBlock.CodeBlock -> {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color(0xFF0F172A), RoundedCornerShape(8.dp))
                            .padding(10.dp)
                    ) {
                        if (block.language.isNotBlank()) {
                            Text(
                                text = block.language,
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFF94A3B8),
                                modifier = Modifier.padding(bottom = 4.dp)
                            )
                        }
                        Text(
                            text = block.code,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = Color(0xFFF8FAFC),
                            modifier = Modifier.horizontalScroll(rememberScrollState())
                        )
                    }
                }
                is MarkdownBlock.TableBlock -> {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(6.dp))
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(MaterialTheme.colorScheme.surfaceContainer)
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            block.headers.forEach { cell ->
                                Text(
                                    text = cell,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = textColor,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                        block.rows.forEach { row ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 8.dp, vertical = 5.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                val cols = maxOf(block.headers.size, row.size)
                                for (c in 0 until cols) {
                                    Text(
                                        text = row.getOrElse(c) { "" },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = textColor,
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                            }
                        }
                    }
                }
                is MarkdownBlock.Paragraph -> {
                    Text(
                        text = remember(block.text, inlineCodeBg) { SafeMarkdownParser.parseInline(block.text, inlineCodeBg) },
                        style = MaterialTheme.typography.bodyMedium,
                        color = textColor
                    )
                }
            }
        }
    }
}
