package io.github.kniv001.apkworkbench.features

import androidx.compose.foundation.background
import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.kniv001.apkworkbench.R
import io.github.kniv001.apkworkbench.core.workspace.Entry


@Composable
internal fun QuickFiles(
    entries: List<Entry>,
    current: Entry,
    scroll: LazyListState,
    onSelect: (Entry) -> Unit,
    onOpenWith: (Entry) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxSize().background(colors.surface).testTag("quickFiles")) {
        Text(
            stringResource(R.string.files, entries.size), Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant,
        )
        LazyColumn(state = scroll) {
            items(entries, key = { it.ref.path }) { entry ->
                val path = entry.ref.path
                val active = current == entry
                FileMenuAnchor(
                    path = path, onClick = { onSelect(entry) }, onOpenWith = { onOpenWith(entry) },
                    modifier = Modifier.fillMaxWidth().testTag("quick:$path").semantics { this.selected = active }
                        .background(if (active) colors.surfaceContainerHigh else Color.Transparent),
                ) {
                    Column(Modifier.padding(horizontal = 10.dp, vertical = 9.dp)) {
                        Text(
                            path.substringAfterLast('/'), style = MaterialTheme.typography.bodySmall,
                            maxLines = 2, overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            path.substringBeforeLast('/', "/"), style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

/** One scrollable table. The character column gives up its space when the file list slides in. */
@Composable
internal fun PhoneHex(
    window: DisplayWindow?,
    total: Long,
    stride: Int,
    scroll: LazyListState,
    anchor: Long,
    characters: Dp,
    onSelect: (Long) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val accent = selectionColor()
    val digits = maxOf(3, (total - 1).toString(16).length)
    val scale = LocalDensity.current.fontScale
    BoxWithConstraints(Modifier.fillMaxSize().testTag("hexGrid")) {
        val tableWidth = maxWidth
        val bytesWidth = tableWidth - characters
        val font = minOf(14.5f * scale, (bytesWidth.value - 10f) / (digits * 0.64f + stride * 1.76f))
        val gutter = (digits * font * 0.64f + 10f).dp
        // Keep the same visible bytes and exact vertical positions as the menu opens.
        val height = 23.dp
        val style = TextStyle(
            fontFamily = FontFamily.Monospace, fontSize = (font / scale).sp,
            textAlign = TextAlign.Center, letterSpacing = 0.sp,
        )
        val showChars = characters > 0.5.dp
        val receive by rememberUpdatedState(onSelect)
        val column = if (anchor < 0) -1 else (anchor % stride).toInt()
        Column {
            Row(
                Modifier.fillMaxWidth().height(28.dp).background(colors.surfaceContainerHigh),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(R.string.offset), Modifier.width(gutter), textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant,
                    maxLines = 1,
                )
                for (part in 0..(if (showChars) 1 else 0)) {
                    val region = if (part == 0) Modifier.weight(1f) else Modifier.width(characters).testTag("charHeading").padding(horizontal = 3.dp)
                    Row(region.clipToBounds(), verticalAlignment = Alignment.CenterVertically) {
                        repeat(stride) { i ->
                            Text(
                                i.toString(16).uppercase(), Modifier.weight(1f), style = style,
                                color = if (i == column) accent else colors.onSurfaceVariant, softWrap = false,
                            )
                        }
                    }
                }
            }
            HorizontalDivider()
            val density = LocalDensity.current
            val paint = remember(font, density) {
                Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    textSize = font * density.density
                    textAlign = Paint.Align.CENTER
                    typeface = Typeface.MONOSPACE
                }
            }
            val charsPx = with(density) { if (showChars) characters.toPx() else 0f }
            val addressPx = with(density) { gutter.toPx() }
            val inset = with(density) { 3.dp.toPx() }
            val hexPx = (with(density) { tableWidth.toPx() } - addressPx - charsPx) / stride
            val cellPx = (charsPx - 2 * inset) / stride
            LazyColumn(Modifier.testTag("hexRows"), state = scroll) {
                items(((total + stride - 1) / stride).toInt()) { index ->
                    val absolute = index.toLong() * stride
                    val count = minOf(stride.toLong(), total - absolute).toInt()
                    val address = remember(absolute) { hexAddress(absolute).takeLast(digits) }
                    val local = absolute - (window?.slice?.offset ?: 0L)
                    if (window == null || local < 0 || local + count > window.slice.bytes.size) {
                        Text(
                            "$address   …", Modifier.fillMaxWidth().height(height).padding(start = 6.dp),
                            color = colors.onSurfaceVariant, style = style.copy(textAlign = TextAlign.Start),
                        )
                        return@items
                    }
                    val start = local.toInt()
                    val active = anchor in absolute until absolute + count
                    val bytes = window.slice.bytes
                    val row = remember(window, absolute) {
                        hexRow(start, start + count) { bytes[it].toInt() }
                    }
                    Box(
                        Modifier.fillMaxWidth().height(height).testTag("hexRow:$absolute")
                            .semantics {
                                selected = active
                                contentDescription = "$address  $row"
                                onClick { receive(absolute); true }
                            }
                            .pointerInput(absolute, hexPx, cellPx, addressPx, charsPx) {
                                detectTapGestures { point ->
                                    val col = when {
                                        point.x < addressPx -> 0
                                        point.x < size.width - charsPx -> ((point.x - addressPx) / hexPx).toInt()
                                        cellPx > 0 -> ((point.x - size.width + charsPx - inset) / cellPx).toInt()
                                        else -> -1
                                    }
                                    if (col in 0 until count) receive(absolute + col)
                                }
                            },
                    ) {
                        // Draw one row in a single pass rather than laying out 16+ Text nodes per row.
                        Canvas(Modifier.matchParentSize()) {
                            val canvas = drawContext.canvas.nativeCanvas
                            val y = (size.height - paint.ascent() - paint.descent()) * 0.5f
                            if (active) drawRect(accent.copy(alpha = 0.13f))
                            paint.color = (if (active) accent else colors.onSurfaceVariant).toArgb()
                            canvas.drawText(address, addressPx / 2, y, paint)
                            if (active) {
                                paint.color = accent.toArgb()
                                val x = addressPx + column * hexPx
                                canvas.drawRect(x, 0f, x + hexPx, size.height, paint)
                            }
                            for (i in 0 until count) {
                                paint.color = (if (active && i == column) colors.surface else colors.onSurface).toArgb()
                                val value = bytes[start + i].toInt() and 255
                                canvas.drawText(BYTE_LABELS[value], addressPx + (i + 0.5f) * hexPx, y, paint)
                            }
                            if (showChars && cellPx > 0) {
                                val left = size.width - charsPx
                                paint.color = colors.onSurface.copy(alpha = 0.035f).toArgb()
                                canvas.drawRect(left, 0f, size.width, size.height, paint)
                                var i = 0
                                while (i < count) {
                                    val symbol = window.text.symbol(start + i, start + count)
                                    val marked = active && column in i until i + symbol.width
                                    val x = left + inset + i * cellPx
                                    val right = x + symbol.width * cellPx
                                    if (marked) {
                                        paint.color = accent.toArgb()
                                        canvas.drawRect(x, 0f, right, size.height, paint)
                                    }
                                    paint.color = (if (marked) colors.surface else colors.onSurfaceVariant).toArgb()
                                    canvas.drawText(symbol.value, (x + right) / 2, y, paint)
                                    i += symbol.width
                                }
                            }
                        }
                        if (showChars) {
                            Spacer(Modifier.align(Alignment.CenterEnd).width(characters).fillMaxHeight().testTag("chars:$absolute"))
                        }
                    }
                }
            }
        }
    }
}

private val BYTE_LABELS = Array(256) { hexByte(it.toByte()) }
