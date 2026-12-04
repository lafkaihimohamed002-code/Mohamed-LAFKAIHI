package com.example.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ui.theme.JetBrainsMonoFamily
import com.example.ui.theme.LumenCodeBg
import com.example.ui.theme.LumenCodeText

private sealed interface MarkdownBlock {
    data class Paragraph(val text: String) : MarkdownBlock
    data class CodeBlock(val language: String, val code: String) : MarkdownBlock
}

@Composable
fun LumenMarkdownText(
    markdown: String,
    textColor: Color,
    inlineCodeBg: Color,
    modifier: Modifier = Modifier,
) {
    val blocks = remember(markdown) { parseMarkdownBlocks(markdown) }
    val baseStyle = MaterialTheme.typography.bodyLarge.copy(
        color = textColor,
        textDirection = TextDirection.Content,
    )

    SelectionContainer {
        Column(
            modifier = modifier,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            blocks.forEach { block ->
                when (block) {
                    is MarkdownBlock.CodeBlock -> {
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(LumenCodeBg)
                                    .horizontalScroll(rememberScrollState())
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                            ) {
                                Text(
                                    text = block.code,
                                    color = LumenCodeText,
                                    fontFamily = JetBrainsMonoFamily,
                                    fontSize = 13.sp,
                                    lineHeight = 19.sp,
                                )
                            }
                        }
                    }

                    is MarkdownBlock.Paragraph -> {
                        val styled = remember(block.text, inlineCodeBg, textColor) {
                            buildInlineAnnotatedString(block.text, inlineCodeBg, textColor)
                        }
                        Text(
                            text = styled,
                            style = baseStyle,
                        )
                    }
                }
            }
        }
    }
}

private fun parseMarkdownBlocks(raw: String): List<MarkdownBlock> {
    if (raw.isEmpty()) return emptyList()
    val chunks = raw.split("```")
    val out = mutableListOf<MarkdownBlock>()
    chunks.forEachIndexed { index, chunk ->
        if (index % 2 == 1) {
            val firstNewLine = chunk.indexOf('\n')
            val lang = if (firstNewLine in 0..16) chunk.substring(0, firstNewLine).trim() else ""
            val code = if (firstNewLine >= 0) chunk.substring(firstNewLine + 1) else chunk
            if (code.isNotBlank()) {
                out.add(MarkdownBlock.CodeBlock(lang, code.trimEnd()))
            }
        } else {
            chunk.split(Regex("\\n{2,}")).forEach { para ->
                val trimmed = para.trim()
                if (trimmed.isNotEmpty()) {
                    out.add(MarkdownBlock.Paragraph(trimmed))
                }
            }
        }
    }
    return out
}

private fun buildInlineAnnotatedString(
    text: String,
    inlineCodeBg: Color,
    textColor: Color,
): AnnotatedString = buildAnnotatedString {
    val tokenRegex = Regex("`([^`\\n]+)`|\\*\\*([^*\\n]+)\\*\\*")
    var cursor = 0
    tokenRegex.findAll(text).forEach { match ->
        if (match.range.first > cursor) {
            append(text.substring(cursor, match.range.first))
        }
        val codeGroup = match.groups[1]?.value
        val boldGroup = match.groups[2]?.value
        if (codeGroup != null) {
            pushStyle(
                SpanStyle(
                    fontFamily = JetBrainsMonoFamily,
                    background = inlineCodeBg,
                    color = textColor,
                    fontSize = 13.5.sp,
                )
            )
            append(" $codeGroup ")
            pop()
        } else if (boldGroup != null) {
            pushStyle(SpanStyle(fontWeight = FontWeight.Bold))
            append(boldGroup)
            pop()
        }
        cursor = match.range.last + 1
    }
    if (cursor < text.length) {
        append(text.substring(cursor))
    }
}
