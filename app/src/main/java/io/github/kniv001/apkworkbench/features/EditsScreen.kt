package io.github.kniv001.apkworkbench.features

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.kniv001.apkworkbench.R
import io.github.kniv001.apkworkbench.core.edit.*

private class EditPanel(val host: EditHost) {
    var book by mutableStateOf<EditBook?>(null)
    var busy by mutableStateOf(false)
    var other by mutableStateOf(false)
    var selection by mutableStateOf<Draft?>(null)
    var version by mutableStateOf<Version?>(null)
    var comparing by mutableStateOf<Draft?>(null)
    var moving by mutableStateOf<Boolean?>(null)
    var committed by mutableStateOf<Int?>(null)

    fun <T> run(action: () -> T, done: (T) -> Unit) {
        if (busy) return
        busy = true
        host.run(action, { busy = false; host.error = it }) {
            busy = false
            done(it)
        }
    }

    fun reload() {
        run(host::load) {
            book = it.first
            other = it.second
            selection = null
        }
    }

    fun back(exit: () -> Unit) {
        when {
            busy -> return
            comparing != null -> comparing = null
            version != null -> { version = null; moving = null }
            selection != null -> reload()
            else -> exit()
        }
    }
}

@Composable
internal fun EditsScreen(host: EditHost, onClose: () -> Unit) {
    val panel = remember(host) { EditPanel(host) }
    LaunchedEffect(panel) { panel.reload() }
    val back = { panel.back(onClose) }
    BackHandler(onBack = back)
    val book = panel.book
    val selection = panel.selection
    val version = panel.version
    val compare = panel.comparing
    Column(Modifier.fillMaxSize().imePadding().testTag("edits")) {
        if (panel.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        when {
            book == null -> EditBar(stringResource(R.string.edit_hub), back)
            version != null -> {
                val redo = panel.moving
                val action = if (redo == true) R.string.edit_redo else R.string.edit_undo
                val parent = version.draft.base.version
                val reverse = redo == false
                val from = if (reverse) version.number else parent
                val to = if (reverse) parent else version.number
                EditBar(stringResource(R.string.edit_version, from, to), back)
                ChangeView(version.draft, "V$from", "V$to", reverse = reverse)
                if (redo != null) EditAction(action, !panel.busy, "confirmMove") {
                    panel.run({ host.editor.move(book.head, redo) }) {
                        panel.committed = null
                        panel.book = it
                        panel.version = null
                        panel.moving = null
                    }
                }
            }
            selection != null && compare != null -> {
                EditBar(stringResource(R.string.edit_compare), back)
                ChangeView(selection, stringResource(R.string.edit_draft, compare.number),
                    stringResource(R.string.edit_draft, selection.number), before = compare.text)
            }
            selection != null -> key(selection.number) {
                DraftEditor(host, selection, book, !panel.busy, back,
                    onCompare = { panel.comparing = it },
                    onFork = {
                        panel.run({ host.editor.fork(selection, book.head) }) {
                            panel.book = it
                            panel.selection = it.drafts.last()
                        }
                    },
                    onSave = { panel.committed = it.number; panel.reload() },
                )
            }
            else -> {
                EditBar(stringResource(R.string.edit_hub), back)
                EditList(panel, book)
            }
        }
    }
}

@Composable
internal fun EditError(host: EditHost) {
    host.error?.let { issue ->
        val message = when (issue) {
            EditIssue.RESOURCE -> R.string.patch_invalid
            EditIssue.CANDIDATE -> R.string.patch_failed
            EditIssue.FORMAT -> R.string.edit_issue_format
            EditIssue.SIZE -> R.string.edit_issue_size
            EditIssue.UNCHANGED -> R.string.edit_issue_unchanged
            EditIssue.STALE -> R.string.edit_issue_stale
            EditIssue.SOURCE -> R.string.edit_issue_source
            EditIssue.FULL -> R.string.edit_issue_full
            EditIssue.DAMAGED -> R.string.edit_issue_damaged
            EditIssue.STORAGE -> R.string.edit_issue_storage
        }
        val dismiss = { host.error = null }
        AlertDialog(onDismissRequest = dismiss, text = { Text(stringResource(message)) }, confirmButton = {
            TextButton(onClick = dismiss) { Text(stringResource(R.string.close)) }
        })
    }
}

@Composable
private fun EditList(panel: EditPanel, book: EditBook) {
    val drafts = book.drafts.asReversed()
    var report by remember(book.head) { mutableStateOf<VerifiedApk?>(null) }
    var confirm by remember { mutableStateOf(false) }
    if (confirm) VerifyResources(book, onDismiss = { confirm = false }) {
        confirm = false
        panel.run({ panel.host.candidate(book.head) }) { report = it }
    }
    report?.let { CandidateReport(book.head, it) { report = null } }
    val current = book.current
    val redo = book.redo
    val colors = MaterialTheme.colorScheme
    LazyColumn(Modifier.testTag("draftList"), contentPadding = PaddingValues(bottom = 20.dp)) {
        item {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.edit_head, book.head.version), Modifier.weight(1f),
                    fontWeight = FontWeight.SemiBold, color = selectionColor())
                TextButton(onClick = { panel.moving = false; panel.version = current },
                    enabled = current != null && !panel.busy, modifier = Modifier.testTag("undo")) {
                    Text(stringResource(R.string.edit_undo))
                }
                TextButton(onClick = { panel.moving = true; panel.version = redo },
                    enabled = redo != null && !panel.busy, modifier = Modifier.testTag("redo")) {
                    Text(stringResource(R.string.edit_redo))
                }
            }
            Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                panel.committed?.let { Text(stringResource(R.string.edit_confirmed, it), color = selectionColor()) }
                if (panel.other) Text(stringResource(R.string.edit_old), color = colors.error)
                Text(stringResource(R.string.edit_only), color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall)
                if (book.compiled.isNotEmpty()) OutlinedButton(
                    onClick = { confirm = true }, enabled = !panel.busy,
                    modifier = Modifier.fillMaxWidth().testTag("candidate"),
                ) { Text(stringResource(R.string.patch_verify)) }
                if (drafts.isEmpty()) Text(stringResource(R.string.edit_empty), Modifier.padding(vertical = 12.dp))
                Spacer(Modifier.height(4.dp))
            }
        }
        items(drafts, key = { "d" + it.number }) { draft ->
            val state = if (draft.base != book.head) stringResource(R.string.edit_stale)
                else stringResource(R.string.edit_base, draft.base.version, draft.revision)
            EditRow(stringResource(R.string.edit_draft, draft.number) + "  ·  " + state,
                draft.caption, "draft:" + draft.number) {
                if (!panel.busy) { panel.committed = null; panel.selection = draft }
            }
        }
        if (book.versions.isNotEmpty()) {
            item {
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                Text(stringResource(R.string.edit_history), Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
            }
            val active = book.overlay.map { it.number }.toSet()
            items(book.versions.asReversed(), key = { "v" + it.number }) { version ->
                val draft = version.draft
                val status = if (draft.number in active) "  ·  " + stringResource(R.string.edit_current_copy) else ""
                EditRow(stringResource(R.string.edit_version, draft.base.version, version.number) + status,
                    draft.caption, "version:" + version.number) {
                    if (!panel.busy) panel.version = version
                }
            }
        }
    }
}

@Composable
internal fun EditBar(title: String, back: () -> Unit, actions: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = back, modifier = Modifier.testTag("editBack")) {
            Icon(painterResource(R.drawable.ic_back), stringResource(R.string.close))
        }
        Text(title, Modifier.weight(1f).padding(start = 6.dp), maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        actions()
    }
}

@Composable
private fun EditRow(title: String, subtitle: String? = null, tag: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().testTag(tag).clickable(onClick = onClick).heightIn(min = 52.dp)
        .padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (subtitle != null) Text(subtitle, color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Icon(painterResource(R.drawable.ic_diagonal), null, Modifier.size(17.dp), MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun EditAction(label: Int, enabled: Boolean, tag: String, onClick: () -> Unit) {
    Button(onClick = onClick, enabled = enabled,
        modifier = Modifier.fillMaxWidth().padding(16.dp).testTag(tag)) {
        Text(stringResource(label))
    }
}
