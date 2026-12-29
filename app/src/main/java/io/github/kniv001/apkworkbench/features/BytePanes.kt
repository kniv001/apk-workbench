package io.github.kniv001.apkworkbench.features

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.kniv001.apkworkbench.R

@Composable
internal fun selectionColor() = if (MaterialTheme.colorScheme.surface.luminance() < 0.5f) {
    Color(0xFF8EC2FF)
} else {
    Color(0xFF145FAD)
}

@Composable
internal fun DecodedText(
    window: DisplayWindow?,
    size: Long,
    scroll: LazyListState,
    focus: LongRange?,
    onInspect: (Long) -> Unit,
) {
    val accent = selectionColor()
    val inspect by rememberUpdatedState(onInspect)
    Column(Modifier.fillMaxSize()) {
        if (focus != null) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 40.dp).padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("UTF-8", style = MaterialTheme.typography.labelLarge)
                Spacer(Modifier.weight(1f))
                Text(
                    "0x" + hexAddress(focus.first) + " – 0x" + hexAddress(focus.last),
                    Modifier.testTag("byteRange"), style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace, color = accent,
                )
            }
            HorizontalDivider()
        }
        if (size == 0L) {
            Text(stringResource(R.string.preview_empty), Modifier.padding(16.dp).testTag("fileContent"))
            return
        }
        if (window == null) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            return
        }
        LazyColumn(
            Modifier.fillMaxSize().testTag("textRows"), state = scroll,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        ) {
            items(((size + TEXT_UNIT - 1) / TEXT_UNIT).toInt()) { index ->
                val base = index.toLong() * TEXT_UNIT
                val part = remember(window, base) { window.part(base, TEXT_UNIT) }
                if (part == null) {
                    Box(Modifier.fillMaxWidth().height(300.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    }
                    return@items
                }
                if (part.start == part.end) return@items
                val offset = window.slice.offset
                val content = remember(part, focus, accent) {
                    buildAnnotatedString {
                        append(part.value)
                        if (focus != null) {
                            val lo = maxOf(focus.first - offset, part.start.toLong())
                            val hi = minOf(focus.last - offset, part.end.toLong() - 1)
                            if (hi >= lo) {
                                val span = window.text.characters(lo.toInt()..hi.toInt())
                                val from = span.first - part.characters.first
                                val to = minOf(length, span.last + 1 - part.characters.first)
                                if (from < to) addStyle(SpanStyle(accent, background = accent.copy(alpha = 0.2f)), from, to)
                            }
                        }
                    }
                }
                var layout by remember(part) { mutableStateOf<TextLayoutResult?>(null) }
                val tag = if (index == 0) "fileContent" else "text:$base"
                SelectionContainer {
                    Text(
                        content,
                        Modifier.fillMaxWidth().testTag(tag).pointerInput(window, part, focus != null) {
                            if (focus != null) detectTapGestures { point ->
                                val result = layout ?: return@detectTapGestures
                                val pos = result.getOffsetForPosition(point).coerceAtMost(part.value.lastIndex)
                                if (pos >= 0) inspect(offset + window.text.byteAt(part.characters.first + pos))
                            }
                        },
                        onTextLayout = { if (focus != null) layout = it },
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontFamily = FontFamily.Monospace, fontSize = 14.sp,
                            lineHeight = 23.sp, letterSpacing = 0.sp,
                        ),
                    )
                }
            }
        }
    }
}
