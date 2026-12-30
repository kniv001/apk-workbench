package io.github.kniv001.apkworkbench.features

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.kniv001.apkworkbench.R
import io.github.kniv001.apkworkbench.core.edit.*
import kotlinx.coroutines.delay

@Composable
internal fun WorkingText(
    host: EditHost, path: String, sidebar: Boolean, collapse: () -> Unit, fallback: @Composable () -> Unit,
) {
    var buffer by remember(host, path) { mutableStateOf<TextBuffer?>(null) }
    var failed by remember(host, path) { mutableStateOf(false) }
    val inbox = LocalFileDraft.current
    LaunchedEffect(host, path) {
        host.run({ host.editor.begin(path) }, {
            failed = true
            if (it != EditIssue.FORMAT) host.error = it
        }) { buffer = TextBuffer(host, it) }
    }
    val active = buffer
    when {
        failed -> fallback()
        active == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
        else -> Column(Modifier.fillMaxSize().imePadding()) {
            EditorBody(active, false, inbox = inbox, dismissSidebar = if (sidebar) collapse else null)
        }
    }
}

@Composable
internal fun DraftEditor(
    host: EditHost, draft: Draft, book: EditBook, enabled: Boolean, back: () -> Unit,
    onCompare: (Draft) -> Unit, onFork: () -> Unit, onSave: (Version) -> Unit,
) {
    val buffer = remember(draft) { TextBuffer(host, draft) }
    val stale = draft.base != book.head
    var menu by remember { mutableStateOf(false) }
    var confirm by remember { mutableIntStateOf(0) }
    val leave = { if (!buffer.busy && enabled) buffer.keep(back) }
    BackHandler(onBack = leave)
    EditBar(stringResource(R.string.edit_draft, draft.number), leave) {
        Box {
            IconButton(onClick = { menu = true }, enabled = enabled && !buffer.busy,
                modifier = Modifier.testTag("draftOptions")) {
                Icon(painterResource(R.drawable.ic_more), stringResource(R.string.edit_more))
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                book.drafts.filter { it.path == draft.path && it.field == draft.field && it.number != draft.number }.forEach { other ->
                    DropdownMenuItem(enabled = buffer.text == draft.text, text = {
                        Text(stringResource(R.string.edit_compare) + " · " + stringResource(R.string.edit_draft, other.number))
                    }, onClick = { menu = false; onCompare(other) }, modifier = Modifier.testTag("compare:" + other.number))
                }
                DropdownMenuItem(text = { Text(stringResource(R.string.edit_discard), color = MaterialTheme.colorScheme.error) },
                    onClick = { menu = false; confirm = R.string.edit_discard_note }, modifier = Modifier.testTag("deleteDraft"))
            }
        }
    }
    Text(draft.caption, Modifier.padding(horizontal = 16.dp), maxLines = 2, overflow = TextOverflow.Ellipsis,
        color = selectionColor())
    if (stale) Text(stringResource(R.string.edit_theirs), Modifier.padding(horizontal = 16.dp),
        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    Column(Modifier.fillMaxSize()) {
        if (!stale && draft.field.isNotEmpty()) FieldScope(host, draft, buffer)
        EditorBody(buffer, stale, onFork = { confirm = R.string.edit_fork_note }, onSave = onSave)
    }
    if (confirm != 0) {
        val fork = confirm == R.string.edit_fork_note
        AlertDialog(onDismissRequest = { confirm = 0 }, text = { Text(stringResource(confirm)) },
            confirmButton = {
                TextButton(onClick = {
                    confirm = 0
                    if (fork) onFork() else buffer.discard(back)
                }, modifier = Modifier.testTag("confirmDraftAction")) {
                    Text(stringResource(if (fork) R.string.edit_fork else R.string.edit_discard))
                }
            }, dismissButton = {
                TextButton(onClick = { confirm = 0 }) { Text(stringResource(R.string.cancel)) }
            })
    }
}

@Composable
internal fun ColumnScope.EditorBody(
    buffer: TextBuffer, stale: Boolean, dismissSidebar: (() -> Unit)? = null, inbox: (() -> Unit)? = null, onFork: () -> Unit = {},
    onSave: (Version) -> Unit = {},
) {
    var menu by remember { mutableStateOf(false) }
    var showDiff by remember { mutableStateOf(false) }
    val draft = buffer.draft
    val colors = MaterialTheme.colorScheme
    LaunchedEffect(buffer, buffer.text) {
        if (buffer.text != buffer.draft.text) {
            delay(350)
            buffer.keep()
        }
    }
    DisposableEffect(buffer) { onDispose { buffer.keep() } }
    Box(Modifier.weight(1f).fillMaxWidth()) {
        BasicTextField(
            value = buffer.text, onValueChange = buffer::type,
            modifier = Modifier.fillMaxSize().padding(16.dp).testTag("fileContent"),
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace, color = colors.onSurface),
            cursorBrush = SolidColor(selectionColor()), readOnly = stale || buffer.busy,
        )
        if (dismissSidebar != null) Box(Modifier.matchParentSize().clickable(onClick = dismissSidebar))
    }
    buffer.diagnostic?.let { detail ->
        val reason = when (detail.fault) {
            CodeFault.TARGET -> R.string.method_target
            CodeFault.FLOW -> R.string.method_flow
            CodeFault.TYPE -> R.string.method_type
            CodeFault.CALL -> R.string.method_call
            CodeFault.HANDLER -> R.string.method_handler
            CodeFault.SWITCH -> R.string.method_switch
            CodeFault.WIDE -> R.string.method_wide
            CodeFault.RESULT -> R.string.method_result
            CodeFault.FORMAT -> R.string.method_syntax
        }
        val message = stringResource(reason)
        Text(if (detail.line > 0) stringResource(R.string.method_line, detail.line, message) else message,
            Modifier.padding(horizontal = 16.dp, vertical = 6.dp).testTag("methodDiagnostic"),
            color = colors.error, style = MaterialTheme.typography.bodySmall)
    }
    HorizontalDivider()
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(start = 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        val status = when {
            buffer.oversize -> stringResource(R.string.edit_issue_size)
            buffer.text != draft.text -> stringResource(R.string.edit_dirty)
            draft.number > 0 -> stringResource(R.string.edit_draft, draft.number)
            else -> "V" + draft.base.version
        }
        Text(if (buffer.oversize) status else stringResource(R.string.edit_summary, status, buffer.text.toByteArray().size),
            Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis,
            color = if (buffer.oversize) colors.error else colors.onSurfaceVariant)
        if (stale) {
            TextButton(onClick = onFork, modifier = Modifier.testTag("copyToCurrent")) {
                Text(stringResource(R.string.edit_fork))
            }
        } else {
            TextButton(onClick = { buffer.save(onSave) }, enabled = buffer.changed && !buffer.busy && !buffer.oversize,
                modifier = Modifier.testTag("saveEdit")) { Text(stringResource(R.string.edit_save)) }
        }
        if (inbox != null) Box {
            IconButton(onClick = { menu = true }, enabled = !buffer.busy, modifier = Modifier.testTag("editOptions")) {
                Icon(painterResource(R.drawable.ic_more), stringResource(R.string.edit_more))
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                if (buffer.changed) DropdownMenuItem(text = { Text(stringResource(R.string.edit_diff)) },
                    onClick = { menu = false; showDiff = true }, modifier = Modifier.testTag("viewDiff"))
                DropdownMenuItem(text = { Text(stringResource(R.string.edit_hub)) },
                    onClick = { menu = false; buffer.keep(inbox) }, modifier = Modifier.testTag("openInbox"))
            }
        }
    }
    if (showDiff) androidx.compose.ui.window.Dialog(onDismissRequest = { showDiff = false }) {
        Surface(shape = MaterialTheme.shapes.large) {
            Column(Modifier.fillMaxWidth().fillMaxHeight(0.8f)) {
                EditBar(stringResource(R.string.edit_diff), { showDiff = false })
                ChangeView(draft.copy(text = buffer.text), stringResource(R.string.edit_baseline, draft.base.version),
                    stringResource(R.string.edit_dirty))
            }
        }
    }
}

@Composable
internal fun ColumnScope.ChangeView(
    draft: Draft, left: String, right: String, reverse: Boolean = false, before: String = draft.before,
) {
    val from = if (reverse) draft.text else before
    val to = if (reverse) before else draft.text
    val diff = remember(from, to) { textDelta(from, to) }
    var full by remember { mutableStateOf(false) }
    Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(draft.caption, color = selectionColor())
        if (from == to) Text(stringResource(R.string.edit_same))
        else Text(stringResource(R.string.edit_changes, diff.line, from.toByteArray().size, to.toByteArray().size),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Side("−  $left", if (full) from else diff.removed, "before")
        Side("+  $right", if (full) to else diff.added, "after")
        if (diff.removed != from || diff.added != to) {
            TextButton(onClick = { full = !full }, modifier = Modifier.testTag("toggleDiff")) {
                Text(stringResource(if (full) R.string.edit_diff else R.string.edit_full))
            }
        }
    }
}

@Composable
private fun Side(label: String, value: String, tag: String) {
    Text(label, style = MaterialTheme.typography.labelLarge)
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = MaterialTheme.shapes.medium) {
        SelectionContainer {
            Text(if (value.isEmpty()) stringResource(R.string.edit_empty_line) else
                value.replace("\r", "␍").replace("\n", "↵\n"), Modifier.fillMaxWidth().padding(12.dp).testTag(tag),
                style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
        }
    }
}
