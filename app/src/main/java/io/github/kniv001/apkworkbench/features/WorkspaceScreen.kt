package io.github.kniv001.apkworkbench.features

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.kniv001.apkworkbench.R
import io.github.kniv001.apkworkbench.core.workspace.Entry
import io.github.kniv001.apkworkbench.core.workspace.ReadSlice
import io.github.kniv001.apkworkbench.core.workspace.ReadWorkspace
import io.github.kniv001.apkworkbench.core.workspace.Snapshot

@Composable
internal fun WorkspaceScreen(
    workspace: ReadWorkspace,
    page: ReadSlice?,
    onSelect: (Entry, Long) -> Unit,
    onClose: () -> Unit,
    onRefresh: () -> Unit,
) {
    val snapshot = workspace.snapshot
    val project = workspace.project
    val colors = MaterialTheme.colorScheme
    val revision = snapshot.id.revision
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 720.dp
        val sidebarWidth = (maxWidth * 0.31f).coerceIn(256.dp, 348.dp)
        var detail by rememberSaveable(project.id) { mutableStateOf(false) }
        val showingFile = !wide && page != null && detail
        val back = { if (showingFile) detail = false else onClose() }
        BackHandler(onBack = back)
        Row(Modifier.fillMaxSize()) {
            if (!showingFile) {
                val split = wide && page != null
                val width = if (split) Modifier.width(sidebarWidth)
                    else Modifier.fillMaxWidth()
                Column(width.fillMaxHeight().padding(horizontal = 10.dp)) {
                    Row(Modifier.heightIn(min = 60.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = onClose) {
                            Icon(painterResource(R.drawable.ic_back), stringResource(R.string.close_project))
                        }
                        Text(
                            project.name, Modifier.testTag("projectName").weight(1f),
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                        )
                        IconButton(onClick = onRefresh) {
                            Icon(painterResource(R.drawable.ic_refresh), stringResource(R.string.refresh), Modifier.size(21.dp))
                        }
                    }
                    if (project.lastRevision != null && project.lastRevision != revision) {
                        Text(
                            stringResource(R.string.change_note), Modifier.padding(10.dp),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    Box(Modifier.weight(1f)) {
                        Files(snapshot, if (wide) page?.ref?.path else null) { entry ->
                            detail = true
                            onSelect(entry, 0L)
                        }
                    }
                    Row(
                        Modifier.padding(horizontal = 10.dp).heightIn(min = 52.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(painterResource(R.drawable.ic_lock), null, Modifier.size(15.dp), colors.onSurfaceVariant)
                        Text(
                            stringResource(R.string.read_only), color = colors.onSurfaceVariant,
                            style = MaterialTheme.typography.labelMedium,
                        )
                        Spacer(Modifier.weight(1f))
                        Text(
                            stringResource(R.string.snapshot, revision.take(12)), Modifier.testTag("snapshot"),
                            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
                if (split) VerticalDivider()
            }
            if (page != null && (wide || showingFile)) {
                val selected = snapshot.entries.first { it.ref == page.ref }
                Preview(page, snapshot.limits.maxReadBytes, if (wide) null else back) { offset ->
                    onSelect(selected, offset)
                }
            }
        }
    }
}

@Composable
private fun Files(snapshot: Snapshot, selected: String?, onSelect: (Entry) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column {
        Text(
            stringResource(R.string.files, snapshot.entries.size), Modifier.padding(10.dp),
            style = MaterialTheme.typography.titleSmall, color = colors.onSurfaceVariant,
        )
        if (snapshot.entries.isEmpty()) {
            Text(stringResource(R.string.empty_folder), Modifier.padding(10.dp))
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            items(snapshot.entries, key = { it.ref.path }) { entry ->
                val path = entry.ref.path
                val active = path == selected
                Surface(
                    onClick = { onSelect(entry) }, shape = RoundedCornerShape(12.dp),
                    color = if (active) colors.surfaceContainerHigh else colors.surface,
                    modifier = Modifier.testTag("entry:$path"),
                ) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(painterResource(R.drawable.ic_file), null, Modifier.size(20.dp), if (active) colors.primary else colors.onSurfaceVariant)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                path.substringAfterLast('/'), maxLines = 1, overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium,
                            )
                            Text(
                                path.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it  ·  " } + "${entry.size} B",
                                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Preview(page: ReadSlice, limit: Int, onBack: (() -> Unit)?, onPage: (Long) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val end = page.offset + page.bytes.size
    val decoded = remember(page) { page.bytes.toString(Charsets.UTF_8) }
    val isBinary = decoded.any { it == '\uFFFD' || (it.isISOControl() && it !in "\n\r\t") }
    var asHex by rememberSaveable(page.ref.path, page.ref.snapshot.revision) { mutableStateOf(isBinary) }
    val content = remember(page, asHex) { if (asHex) hex(page) else decoded }
    val inset = if (onBack == null) 22.dp else 14.dp
    Column(Modifier.fillMaxSize().background(colors.surfaceContainerLow)) {
        Row(
            Modifier.heightIn(min = 60.dp).padding(start = if (onBack == null) inset else 0.dp, end = inset),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (onBack != null) {
                IconButton(onClick = onBack) {
                    Icon(painterResource(R.drawable.ic_back), stringResource(R.string.back_files))
                }
            }
            Text(
                page.ref.path, Modifier.weight(1f).padding(end = 8.dp),
                style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            if (page.total > 0L) {
                Row(
                    Modifier.selectableGroup().background(colors.surface, RoundedCornerShape(24.dp)).padding(3.dp),
                ) {
                    listOf(false, true).forEach { mode ->
                        val selected = mode == asHex
                        Box(
                            Modifier.clip(RoundedCornerShape(24.dp))
                                .background(if (selected) colors.surfaceContainerHigh else colors.surface)
                                .selectable(selected, role = Role.Tab) { asHex = mode }
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                        ) {
                            Text(
                                stringResource(if (mode) R.string.preview_hex else R.string.preview_text),
                                color = if (selected) colors.onSurface else colors.onSurfaceVariant,
                                style = MaterialTheme.typography.labelLarge,
                            )
                        }
                    }
                }
            }
        }
        HorizontalDivider()
        key(page, asHex) {
            Row(
                Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(horizontal = inset, vertical = 18.dp),
            ) {
                val style = MaterialTheme.typography.bodyMedium.copy(
                    fontFamily = FontFamily.Monospace, fontSize = if (asHex) 13.sp else 14.sp,
                    lineHeight = 23.sp, letterSpacing = 0.sp,
                )
                SelectionContainer {
                    Text(
                        if (content.isEmpty()) stringResource(R.string.preview_empty) else content,
                        Modifier.testTag("fileContent"), style = style,
                    )
                }
            }
        }
        HorizontalDivider(color = colors.outlineVariant)
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.heightIn(min = 52.dp).padding(horizontal = inset)) {
            val start = if (page.total == 0L) 0 else page.offset + 1
            Text(
                stringResource(R.string.read_range, start, end, page.total), Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
            )
            if (page.total > limit) {
                TextButton(onClick = { onPage(maxOf(0, page.offset - limit)) }, enabled = page.offset > 0) {
                    Text(stringResource(R.string.previous))
                }
                TextButton(onClick = { onPage(end) }, enabled = end < page.total) {
                    Text(stringResource(R.string.next))
                }
            }
        }
    }
}

private fun hex(page: ReadSlice) = buildString {
    val digits = "0123456789ABCDEF"
    page.bytes.forEachIndexed { index, byte ->
        if (index % 8 == 0) {
            if (index > 0) append('\n')
            append((page.offset + index).toString(16).padStart(6, '0'))
            append("   ")
        }
        append(digits[(byte.toInt() and 255) shr 4])
        append(digits[byte.toInt() and 15])
        append(' ')
    }
}
