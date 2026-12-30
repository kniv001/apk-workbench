package io.github.kniv001.apkworkbench.features

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Dp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.kniv001.apkworkbench.R
import io.github.kniv001.apkworkbench.core.workspace.*
import io.github.kniv001.apkworkbench.core.edit.editable

@Composable
internal fun FilePreview(
    workspace: ReadWorkspace,
    entry: Entry,
    viewer: Viewer,
    stride: Int,
    comparing: Boolean,
    setComparison: (Boolean) -> Unit,
    canCite: (Int?) -> Boolean,
    onCite: (Int?) -> Unit,
    initialClass: Int?,
    onLocate: (Entry) -> Unit,
    onBack: (() -> Unit)?,
    onFailure: (Problem) -> Unit,
    onOpenWith: () -> Unit,
    quickFilesOpen: Boolean,
    onToggleFiles: () -> Unit,
    quickFiles: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val phone = onBack != null
    val resources = viewer == Viewer.RESOURCES
    val asHex = viewer == Viewer.HEX
    val dex = viewer == Viewer.DEX
    var owner by remember(entry, viewer, initialClass) { mutableStateOf(initialClass) }
    val allowed = canCite(owner)
    androidx.activity.compose.BackHandler(dex && owner != null && !quickFilesOpen) { owner = null }
    val editHost = LocalEditHost.current?.takeIf { viewer == Viewer.TEXT && entry.editable() }
    val hexScroll = rememberLazyListState()
    val textScroll = rememberLazyListState()
    var anchor by rememberSaveable { mutableLongStateOf(-1L) }
    val compare = comparing && asHex && !phone
    val focus = if (anchor >= 0 && asHex) {
        val row = anchor / stride * stride
        row until minOf(entry.size, row + stride)
    } else null
    val hex = if (asHex) rememberWindow(workspace, entry, hexScroll, stride, onFailure) else null
    val text = if ((viewer == Viewer.TEXT && editHost == null) || compare) rememberWindow(workspace, entry, textScroll, TEXT_UNIT, onFailure) else null
    var alignTextEnd by remember(entry, viewer) { mutableStateOf(false) }
    LaunchedEffect(alignTextEnd, text) {
        val slice = text?.slice ?: return@LaunchedEffect
        if (alignTextEnd && slice.offset + slice.bytes.size == entry.size && entry.size > 0L) {
            // Last segment can grow past one screen after the placeholder is replaced.
            textScroll.scrollToItem(((entry.size - 1) / TEXT_UNIT).toInt())
            val last = textScroll.layoutInfo.visibleItemsInfo.lastOrNull()
            if (last != null) textScroll.scrollBy((last.offset + last.size).toFloat())
            alignTextEnd = false
        }
    }
    val chosenByte = hex?.slice?.let {
        val index = anchor - it.offset
        if (index >= 0 && index < it.bytes.size) "  ·  " + hexByte(it.bytes[index.toInt()]) else ""
    }.orEmpty()

    Column(Modifier.fillMaxSize().background(colors.surfaceContainerLow)) {
        Row(
            Modifier.heightIn(min = 56.dp).padding(start = if (phone) 0.dp else 20.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (onBack != null) {
                IconButton(onClick = { if (dex && owner != null && !quickFilesOpen) owner = null else onBack() }) {
                    val label = when {
                        quickFilesOpen -> R.string.return_preview
                        comparing -> R.string.close_compare
                        else -> R.string.back_files
                    }
                    Icon(painterResource(R.drawable.ic_back), stringResource(label))
                }
                IconButton(
                    onClick = onToggleFiles, modifier = Modifier.testTag("toggleFiles"),
                    colors = IconButtonDefaults.iconButtonColors(
                        containerColor = if (quickFilesOpen) colors.surfaceContainerHigh
                            else androidx.compose.ui.graphics.Color.Transparent,
                    ),
                ) {
                    val label = if (quickFilesOpen) R.string.hide_files else R.string.show_files
                    Icon(painterResource(R.drawable.ic_list), stringResource(label), Modifier.size(21.dp))
                }
            }
            FileMenuAnchor(
                path = entry.ref.path, entry = entry, onOpenWith = onOpenWith, onLocate = { onLocate(entry) },
                modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("fileTitle"),
            ) {
                Column(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 6.dp),
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(
                        if (phone) entry.ref.path.substringAfterLast('/') else entry.ref.path,
                        style = MaterialTheme.typography.titleMedium, overflow = TextOverflow.Ellipsis, maxLines = 1,
                    )
                    if (phone && asHex && anchor >= 0) {
                        Text(
                            "0x" + hexAddress(anchor) + chosenByte,
                            Modifier.testTag("bytePosition"), style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace, color = selectionColor(),
                        )
                    }
                }
            }
            TextButton(onClick = { onCite(owner) }, enabled = allowed, modifier = Modifier.testTag("citeFile")) {
                Text(stringResource(when {
                    !allowed -> R.string.cite_limit
                    owner != null -> R.string.dex_cite
                    editHost != null -> R.string.edit_cite
                    else -> R.string.cite
                }))
            }
            if (!phone && asHex && entry.size > 0L) {
                TextButton(onClick = {
                    if (!comparing && hexScroll.layoutInfo.visibleItemsInfo.none { it.index.toLong() * stride == focus?.first }) {
                        anchor = hexScroll.firstVisibleItemIndex.toLong() * stride
                    }
                    if (anchor < 0) anchor = 0
                    setComparison(!comparing)
                }) {
                    Text(stringResource(if (comparing) R.string.close_compare else R.string.compare))
                }
            }
        }
        HorizontalDivider()
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val slide by animateFloatAsState(if (quickFilesOpen) 1f else 0f, label = "Files")
            val menuWidth = (maxWidth * 0.32f).coerceIn(100.dp, 182.dp)
            val chars = minOf(maxWidth * 0.25f, (stride * 12).dp) * (1f - slide)
            val grid: @Composable (Dp) -> Unit = { width ->
                PhoneHex(hex, entry.size, stride, hexScroll, anchor, width) { offset ->
anchor = offset
                    if (quickFilesOpen) onToggleFiles()
                    if (compare) textScroll.requestScrollToItem((offset / TEXT_UNIT).toInt())
                }
            }
            val decoded: @Composable () -> Unit = {
                DecodedText(text, entry.size, textScroll, if (compare) focus else null) { offset ->
                    anchor = offset
                    hexScroll.requestScrollToItem((offset / stride).toInt())
                }
            }
            val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
            val stacked = maxWidth / scale < 610.dp
            val gridWidth = maxOf((if (stride == 16) 476.dp else 290.dp) * scale, maxWidth * 0.51f)
            Row(Modifier.fillMaxSize()) {
                if (slide > 0f) {
                    Box(Modifier.width(menuWidth * slide).clipToBounds()) {
                        Box(Modifier.requiredWidth(menuWidth)) { quickFiles() }
                    }
                    VerticalDivider()
                }
                Box(
                    Modifier.weight(1f).fillMaxHeight().testTag("previewBody")
                        .pointerInput(quickFilesOpen) {
                            if (quickFilesOpen) detectTapGestures { onToggleFiles() }
                        },
                ) {
                    when {
                        editHost != null -> WorkingText(editHost, entry.ref.path, quickFilesOpen, onToggleFiles) {
                            val slice = rememberWindow(workspace, entry, textScroll, TEXT_UNIT, onFailure)
                            DecodedText(slice, entry.size, textScroll, null) {}
                        }
                        dex -> DexPane(workspace, entry, owner, {
                            owner = it
                            if (quickFilesOpen) onToggleFiles()
                        }, onOpenWith, onFailure)
                        viewer == Viewer.SO -> SoPane(workspace, entry, onOpenWith, onFailure)
                        resources -> ResourcePane(workspace, entry, onLocate, onFailure)
                        !asHex || entry.size == 0L -> decoded()
                        !compare -> grid(chars)
                        stacked -> Column {
                            Box(Modifier.weight(1f)) { grid(0.dp) }
                            HorizontalDivider()
                            Box(Modifier.weight(0.85f)) { decoded() }
                        }
                        else -> Row {
                            Box(Modifier.width(gridWidth)) { grid(0.dp) }
                            VerticalDivider()
                            Box(Modifier.weight(1f)) { decoded() }
                        }
                    }
                }
            }
        }
        HorizontalDivider()
        if ((asHex || viewer == Viewer.TEXT) && editHost == null) PositionBar(
            if (asHex) hexScroll else textScroll, if (asHex) stride else TEXT_UNIT,
            entry.size, workspace.snapshot.indexed,
        ) { at ->
            if (quickFilesOpen) onToggleFiles()
            if (asHex) hexScroll.requestScrollToItem((at / stride).toInt())
            if (!asHex || compare) {
                alignTextEnd = at == entry.size - 1L
                textScroll.requestScrollToItem((at / TEXT_UNIT).toInt())
            }
        }
    }
}

/** The thumb estimates the top visible byte. Seeking addresses the full file, not the cache. */
@Composable
private fun PositionBar(scroll: LazyListState, unit: Int, size: Long, indexed: Boolean, seek: (Long) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val label = stringResource(R.string.seek)
    val percent by remember(scroll, unit, size) {
        derivedStateOf {
            val first = scroll.layoutInfo.visibleItemsInfo.firstOrNull()
            val part = scroll.firstVisibleItemScrollOffset.toFloat() / (first?.size ?: 1).coerceAtLeast(1)
            when {
                size == 0L -> 0
                !scroll.canScrollForward && scroll.canScrollBackward -> 100
                else -> (((scroll.firstVisibleItemIndex + part) * unit / size) * 100).toInt().coerceIn(0, 99)
            }
        }
    }
    val onSeek by rememberUpdatedState(seek)
    Row(
        Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            if (indexed) stringResource(R.string.unverified) else stringResource(R.string.read_only),
            style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant,
        )
        if (size > 0) {
            Box(
                Modifier.weight(1f).height(44.dp).testTag("seek")
                    .semantics {
                        contentDescription = label
                        progressBarRangeInfo = ProgressBarRangeInfo(percent / 100f, 0f..1f)
                        setProgress { onSeek(((size - 1) * it.coerceIn(0f, 1f).toDouble()).toLong()); true }
                    }
                    .pointerInput(size) {
                        awaitEachGesture {
                            val down = awaitFirstDown()
                            val width = this.size.width.coerceAtLeast(1)
                            var last = down.position.x
                            down.consume()
                            do {
                                val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                                last = change.position.x
                                change.consume()
                            } while (change.pressed)
                            val fraction = (last / width).coerceIn(0f, 1f)
                            onSeek(when {
                                fraction <= 0.02f -> 0L
                                fraction >= 0.98f -> size - 1
                                else -> (size * fraction.toDouble()).toLong()
                            })
                        }
                    },
                contentAlignment = Alignment.CenterStart,
            ) {
                LinearProgressIndicator(
                    progress = { percent / 100f }, modifier = Modifier.fillMaxWidth().height(3.dp),
                    color = selectionColor(), trackColor = colors.outlineVariant, drawStopIndicator = {},
                )
            }
        } else Spacer(Modifier.weight(1f))
        val length = remember(size) { humanSize(size) }
        val style = MaterialTheme.typography.bodySmall
        Box(contentAlignment = Alignment.CenterEnd) {
            // Reserve the full label width so a fixed touch position always seeks to the same byte.
            if (size > 0) Text(
                "100%  ·  $length", Modifier.clearAndSetSemantics {}, style = style,
                color = androidx.compose.ui.graphics.Color.Transparent,
            )
            Text(
                if (size == 0L) length else "$percent%  ·  $length", Modifier.testTag("position"),
                style = style, color = colors.onSurfaceVariant,
            )
        }
    }
}

internal fun humanSize(size: Long): String = when {
    size >= 1024 * 1024 * 1024 -> "%.1f GiB".format(size / 1073741824.0)
    size >= 1024 * 1024 -> "%.1f MiB".format(size / 1048576.0)
    size >= 1024 -> "%.1f KiB".format(size / 1024.0)
    else -> "$size B"
}
