package io.github.kniv001.apkworkbench.features

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.em

/** One text layout for a run of prose, including lists. No HTML, URL handlers or image loads. */
internal fun replyText(source: String, codeBackground: Color, cell: Boolean = false): AnnotatedString =
    buildAnnotatedString {
        val inline = InlineStyles(this, codeBackground)
        if (cell) {
            inline.append(source)
            return@buildAnnotatedString
        }
        source.lineSequence().forEachIndexed { index, line ->
            if (index > 0) append('\n')
            val body = line.trimStart()
            val level = body.takeWhile { it == '#' }.length
            when {
                level in 1..6 && body.getOrNull(level) == ' ' ->
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold, fontSize = when (level) {
                        1 -> 1.26.em
                        2 -> 1.16.em
                        else -> 1.07.em
                    })) { inline.append(body.substring(level + 1)) }
                body.length > 2 && body[0] in "-*+" && body[1] == ' ' -> {
                    append(line.take(line.length - body.length))
                    append("•  ")
                    inline.append(body.substring(2))
                }
                else -> inline.append(line)
            }
        }
    }

private class InlineStyles(private val out: AnnotatedString.Builder, background: Color) {
    private val code = SpanStyle(fontFamily = FontFamily.Monospace, background = background, fontSize = 0.92.em)
    private var remaining = 256

    fun append(text: String, depth: Int = 0) {
        var plain = 0
        var i = 0
        while (i < text.length && depth < 5 && remaining > 0) {
            val ch = text[i]
            if (ch == '\\' && i + 1 < text.length && text[i + 1] in "\\*`_~|<>") {
                out.append(text, plain, i)
                out.append(text[i + 1])
                i += 2
                plain = i
                continue
            }
            val mark = when (ch) {
                '`' -> if (text.startsWith("``", i)) "``" else "`"
                '*' -> when {
                    text.startsWith("***", i) -> "***"
                    text.startsWith("**", i) -> "**"
                    else -> "*"
                }
                '_' -> when {
                    i > 0 && text[i - 1].isLetterOrDigit() -> null
                    text.startsWith("__", i) -> "__"
                    else -> "_"
                }
                '~' -> if (text.startsWith("~~", i)) "~~" else null
                '<' -> if (text.startsWith("<u>", i)) "<u>" else null
                else -> null
            }
            if (mark == null) { i++; continue }
            val begin = i + mark.length
            val close = if (mark == "<u>") "</u>" else mark
            val end = text.indexOf(close, begin)
            if (end <= begin || (ch != '`' && (text[begin].isWhitespace() || text[end - 1].isWhitespace()))) {
                i = begin
                continue
            }
            out.append(text, plain, i)
            val style = when (mark) {
                "***" -> SpanStyle(fontWeight = FontWeight.Bold, fontStyle = FontStyle.Italic)
                "**", "__" -> SpanStyle(fontWeight = FontWeight.Bold)
                "*", "_" -> SpanStyle(fontStyle = FontStyle.Italic)
                "~~" -> SpanStyle(textDecoration = TextDecoration.LineThrough)
                "<u>" -> SpanStyle(textDecoration = TextDecoration.Underline)
                else -> code
            }
            remaining--
            out.withStyle(style) {
                if (ch == '`') append(text, begin, end)
                else this@InlineStyles.append(text.substring(begin, end), depth + 1)
            }
            i = end + close.length
            plain = i
        }
        out.append(text, plain, text.length)
    }
}
