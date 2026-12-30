package io.github.kniv001.apkworkbench.features

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.kniv001.apkworkbench.R
import io.github.kniv001.apkworkbench.core.edit.*
import io.github.kniv001.apkworkbench.core.resources.TABLE_FILE

internal val Draft.caption get() = "./" + path + if (field.isEmpty()) "" else "\n" + field.removePrefix("dex:")

@Composable
internal fun ResourceActions() {
    val inbox = LocalFileDraft.current ?: return
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.patch_tip), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Box {
            IconButton(onClick = { menu = true }, modifier = Modifier.testTag("patchMenu")) {
                Icon(painterResource(R.drawable.ic_more), stringResource(R.string.patch_more))
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text(stringResource(R.string.edit_hub)) },
                    modifier = Modifier.testTag("resourceInbox"), onClick = { menu = false; inbox() })
            }
        }
    }
}

@Composable
internal fun FieldEditor(host: EditHost, info: FieldInfo, close: () -> Unit) {
    val buffer = remember(info) { TextBuffer(host, info.draft) }
    val back = { buffer.keep(close) }
    androidx.compose.ui.window.Dialog(
        onDismissRequest = back,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(modifier = Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().imePadding()) {
                val title = when {
                    info.draft.isMethod -> R.string.method_edit
                    info.draft.path == TABLE_FILE -> R.string.patch_shared
                    else -> R.string.patch_local
                }
                EditBar(stringResource(title), back)
                if (info.draft.isMethod) MethodDetails(info.draft) else FieldDetails(info, buffer)
                EditorBody(buffer, false, inbox = if (info.draft.isMethod) LocalFileDraft.current else null,
                    onSave = { close() })
            }
        }
    }
}

@Composable
internal fun FieldScope(host: EditHost, draft: Draft, buffer: TextBuffer) {
    if (draft.isMethod) return MethodDetails(draft)
    var info by remember(draft) { mutableStateOf<FieldInfo?>(null) }
    LaunchedEffect(draft) {
        host.run({ host.editor.resources.inspect(host.editor.load(), draft.path, draft.field) }) { info = it }
    }
    info?.let { FieldDetails(it, buffer) }
}

@Composable
private fun MethodDetails(draft: Draft) {
    var help by remember { mutableStateOf(false) }
    Column(Modifier.padding(horizontal = 16.dp)) {
        Text(draft.field.removePrefix("dex:"), color = selectionColor(), style = MaterialTheme.typography.labelLarge,
            maxLines = 3, overflow = TextOverflow.Ellipsis)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.method_help), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { help = true }) { Text(stringResource(R.string.method_operations)) }
        }
    }
    if (help) AlertDialog(onDismissRequest = { help = false }, title = { Text(stringResource(R.string.method_operations)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.method_hint))
                Text(stringResource(R.string.method_branch_hint))
                Text(".locals 0\nif-gez p0, :done\nneg-int p0, p0\n:done\nreturn p0\n\n" +
                    "if-eq · if-ne · if-lt · if-ge · if-gt · if-le (+z)\ngoto · goto/16 · goto/32\n\n" +
                    "const/4 · const/16 · const · const-string\nmove · move-object · neg-int\n" +
                    "add-int · sub-int · mul-int   (/2addr)\nadd-int · mul-int   (/lit8 · /lit16)\n" +
                    "return · return-object · return-void", fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
                Text(stringResource(R.string.method_dispatch_hint))
                Text("packed-switch p0, 1=:one, 2=:two\nsparse-switch p0, -1=:low, 50=:high\n\n" +
                    ".catch Ljava/lang/ArithmeticException; {:start .. :end} :fail\n" +
                    ".catchall {:start .. :end} :other\nmove-exception v0 · throw v0",
                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
                Text(stringResource(R.string.method_call_hint))
                Text("invoke-static {p0}, Ldemo/Calc;->twice(I)I\nmove-result p0\n\n" +
                    "invoke-static · invoke-virtual · invoke-direct (/range)\nmove-result · move-result-object\n" +
                    "const-wide · move-wide · move-result-wide · return-wide\n" +
                    "int-to-long · long-to-double · double-to-int\n" +
                    "cmp-long · cmpl-double · cmpg-double\nadd · sub · mul · div · rem (int, long, double)",
                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
            }
        }, confirmButton = {
            TextButton(onClick = { help = false }) { Text(stringResource(R.string.close)) }
        })
}

@Composable
private fun FieldDetails(info: FieldInfo, buffer: TextBuffer) {
    val d = info.draft
    var choices by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().heightIn(max = 234.dp).verticalScroll(rememberScrollState())
        .padding(horizontal = 16.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(d.field, color = selectionColor(), style = MaterialTheme.typography.labelLarge)
        Text(stringResource(R.string.patch_label, d.before + (info.resolved?.let { " → $it" } ?: "")),
            style = MaterialTheme.typography.bodyMedium)
        if (d.path != TABLE_FILE && d.before.startsWith("@")) {
            Text(stringResource(R.string.patch_break_ref), color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall)
        }
        if (info.choices.isNotEmpty()) {
            TextButton(onClick = { choices = true }) { Text(stringResource(R.string.patch_pick)) }
        } else Text(stringResource(R.string.patch_hint), style = MaterialTheme.typography.bodySmall)
        if (d.path == TABLE_FILE) {
            Text(stringResource(R.string.patch_uses, info.references.size), Modifier.testTag("directCount"),
                style = MaterialTheme.typography.labelLarge)
            if (info.partial) Text(stringResource(R.string.patch_partial), color = MaterialTheme.colorScheme.error)
            if (info.references.isNotEmpty()) Text(stringResource(R.string.patch_affected),
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        for (row in info.references) Text(row, style = MaterialTheme.typography.bodySmall)
    }
    if (choices) AlertDialog(onDismissRequest = { choices = false }, title = { Text(stringResource(R.string.patch_pick)) },
        text = {
            LazyColumn(Modifier.heightIn(max = 360.dp)) {
                items(info.choices) { path ->
                    TextButton(onClick = { buffer.type(path); choices = false }) {
                        Text(path, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }, confirmButton = { TextButton(onClick = { choices = false }) { Text(stringResource(R.string.close)) } })
}

@Composable
internal fun VerifyResources(book: EditBook, onDismiss: () -> Unit, accept: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text(stringResource(R.string.patch_verify)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(stringResource(R.string.patch_confirm, book.head.version))
                book.compiled.forEach { draft ->
                    Text(draft.caption + "\n" + draft.before + " → " + draft.text, style = MaterialTheme.typography.bodySmall)
                }
            }
        }, confirmButton = {
            TextButton(onClick = accept, modifier = Modifier.testTag("verifyNow")) { Text(stringResource(R.string.patch_verify)) }
        }, dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        })
}

@Composable
internal fun CandidateReport(head: Head, report: VerifiedApk, export: () -> Unit, close: () -> Unit) {
    AlertDialog(onDismissRequest = close, title = {
        Text(stringResource(R.string.patch_verified, head.version), Modifier.testTag("verified"))
    }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.patch_report, report.bytes, report.checked))
            Text(report.changed.joinToString("\n"), color = selectionColor())
            Text("SHA-256\n" + report.sha256, style = MaterialTheme.typography.bodySmall)
        }
    }, confirmButton = {
        TextButton(onClick = export, modifier = Modifier.testTag("signExport")) { Text(stringResource(R.string.sign_export)) }
    }, dismissButton = { TextButton(onClick = close) { Text(stringResource(R.string.close)) } })
}
