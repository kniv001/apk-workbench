package io.github.kniv001.apkworkbench.features

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.kniv001.apkworkbench.R
import io.github.kniv001.apkworkbench.core.session.ReplyBlock
import kotlinx.coroutines.delay

@Composable
internal fun ReplyBlocksView(blocks: List<ReplyBlock>) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // A single timeline item may contain many small tables. Cap simultaneous cell layouts.
        var cellsLeft = MAX_PREVIEW_CELLS
        var index = 0
        while (index < blocks.size) {
            val start = index
            when (val block = blocks[index]) {
                is ReplyBlock.Text -> {
                    // Select and read adjacent paragraphs together; each retains its own layout.
                    while (index < blocks.size && blocks[index] is ReplyBlock.Text) index++
                    val end = index
                    key(start) {
                        SelectionContainer(Modifier.testTag("answer").semantics(mergeDescendants = true) {}) {
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                for (i in start until end) Paragraph(blocks[i] as ReplyBlock.Text)
                            }
                        }
                    }
                }
                is ReplyBlock.Panel -> {
                    val cells = if (block is ReplyBlock.Table) block.header.size * (TABLE_ROWS + 1) else 0
                    val compact = cellsLeft < cells
                    if (!compact) cellsLeft -= cells
                    key(start, block.javaClass) { ReplyPanel(block, compact) }
                    index++
                }
            }
        }
    }
}

@Composable
private fun Paragraph(block: ReplyBlock.Text) {
    val background = MaterialTheme.colorScheme.surfaceContainerHigh
    val text = remember(block, background) {
        if (block.literal) AnnotatedString(block.source) else replyText(block.source, background)
    }
    Text(text, style = MaterialTheme.typography.bodyLarge)
}

@Composable
private fun ReplyPanel(block: ReplyBlock.Panel, compact: Boolean) {
    var expanded by remember { mutableStateOf(false) }
    val title = when (block) {
        is ReplyBlock.Code -> block.language.ifBlank { stringResource(R.string.reply_code) }
        is ReplyBlock.Table -> stringResource(R.string.reply_table)
    }
    Surface(
        modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column {
            PanelBar(title, block.source, false) { expanded = true }
            if (compact && block is ReplyBlock.Table) {
                Text(block.header.joinToString("  ·  "), Modifier.padding(12.dp), maxLines = 1,
                    overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            } else PanelContent(block, false)
        }
    }
    if (expanded) {
        Dialog(
            onDismissRequest = { expanded = false },
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        ) {
            Surface(Modifier.fillMaxSize().testTag("panelDetail")) {
                Column(Modifier.safeDrawingPadding()) {
                    PanelBar(title, block.source, true) { expanded = false }
                    PanelContent(block, true)
                }
            }
        }
    }
}

@Composable
private fun PanelBar(title: String, source: String, detail: Boolean, toggle: () -> Unit) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    var copied by remember { mutableStateOf(false) }
    if (copied) LaunchedEffect(Unit) { delay(1400); copied = false }
    Surface(color = colors.surfaceContainer) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (detail) IconButton(onClick = toggle, modifier = Modifier.testTag("closePanel")) {
                Icon(painterResource(R.drawable.ic_back), stringResource(R.string.chat_back))
            } else Spacer(Modifier.width(14.dp))
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            IconButton(
                modifier = Modifier.testTag("copyPanel"), enabled = source.isNotEmpty(),
                onClick = {
                    context.getSystemService(ClipboardManager::class.java)?.let {
                        it.setPrimaryClip(ClipData.newPlainText(title, source))
                        copied = true
                    }
                },
            ) {
                Icon(painterResource(if (copied) R.drawable.ic_check else R.drawable.ic_copy),
                    stringResource(if (copied) R.string.reply_copied else R.string.reply_copy),
                    Modifier.size(18.dp), tint = colors.onSurfaceVariant)
            }
            if (!detail) IconButton(onClick = toggle, modifier = Modifier.testTag("expandPanel")) {
                Icon(painterResource(R.drawable.ic_diagonal), stringResource(R.string.reply_expand),
                    Modifier.size(20.dp), tint = colors.onSurfaceVariant)
            }
        }
    }
}

// Common panel controls stay independent of the renderer (e.g. a future formula block).
@Composable
private fun PanelContent(block: ReplyBlock.Panel, detail: Boolean) {
    when (block) {
        is ReplyBlock.Code -> CodeContent(block, detail)
        is ReplyBlock.Table -> TableContent(block, detail)
    }
}

private const val CODE_LINES = 6
private const val TABLE_ROWS = 3
private const val MAX_PREVIEW_CELLS = 96

@Composable
private fun CodeContent(block: ReplyBlock.Code, detail: Boolean) {
    val style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace)
    if (detail) {
        val lines = remember(block) { block.source.removeSuffix("\n").removeSuffix("\r").lines() }
        SelectionContainer {
            LazyColumn(Modifier.fillMaxSize().testTag("codeDetail"), contentPadding = PaddingValues(16.dp)) {
                items(lines.size) { Text(lines[it], style = style) }
            }
        }
    } else {
        val preview = remember(block) {
            val lines = block.source.lineSequence().take(CODE_LINES + 2).toList()
            val clipped = lines.size > CODE_LINES + 1 || lines.getOrNull(CODE_LINES)?.isNotEmpty() == true
            lines.take(CODE_LINES).joinToString("\n") { if (it.length > 256) it.take(256) + "…" else it }
                .removeSuffix("\n") + if (clipped) "\n…" else ""
        }
        SelectionContainer {
            Text(preview, Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(14.dp)
                .testTag("codePreview"), softWrap = false, style = style)
        }
    }
}

@Composable
private fun TableContent(block: ReplyBlock.Table, detail: Boolean) {
    val columns = block.header.size
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val width = maxOf(maxWidth / columns, if (detail) 148.dp else 106.dp)
        // Very tall headers must scroll too, or they can push all body rows off a small screen.
        val pin = !detail || (maxHeight >= 240.dp && block.header.all { it.length <= 24 && '\t' !in it })
        Column(Modifier.fillMaxWidth().testTag("tableScroll").horizontalScroll(rememberScrollState())
            .width(width * columns)) {
            if (pin) TableRow(block.header, width, header = true, detail = detail)
            if (detail) {
                LazyColumn(Modifier.fillMaxWidth().testTag("tableDetail")) {
                    if (!pin) item { TableRow(block.header, width, header = true, detail = true) }
                    items(block.rows.size) { TableRow(block.rows[it], width, header = false, detail = true) }
                }
            } else {
                block.rows.take(TABLE_ROWS).forEach { TableRow(it, width, header = false, detail = false) }
                if (block.rows.size > TABLE_ROWS) Text("…", Modifier.padding(start = 12.dp, bottom = 6.dp))
            }
        }
    }
}

@Composable
private fun TableRow(cells: List<String>, width: Dp, header: Boolean, detail: Boolean) {
    val colors = MaterialTheme.colorScheme
    HorizontalDivider(color = colors.outlineVariant)
    Row {
        cells.forEach { cell ->
            val background = colors.surfaceContainerHigh
            val value = remember(cell, background, detail) {
                replyText(if (detail || cell.length <= 128) cell else cell.take(128) + "…", background, cell = true)
            }
            Text(value, Modifier.width(width).padding(horizontal = 12.dp, vertical = 8.dp),
                style = MaterialTheme.typography.bodyMedium, fontWeight = if (header) FontWeight.Bold else null,
                maxLines = if (detail) Int.MAX_VALUE else 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
