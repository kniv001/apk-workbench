package io.github.kniv001.apkworkbench.features

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.kniv001.apkworkbench.R
import io.github.kniv001.apkworkbench.core.jni.*
import io.github.kniv001.apkworkbench.core.objects.*
import io.github.kniv001.apkworkbench.core.workspace.*
import kotlinx.coroutines.*

internal class JniNavigation(
    private val index: ProjectIndex, val target: IndexRef?, private val browse: (IndexRef?) -> Unit,
) {
    fun all() = browse(null)
    fun declaration(file: Entry, owner: Int, method: Int) =
        browse(index.file(file.ref.path).copy(dexClass = owner, dexMethod = method))
    fun exports(file: Entry, symbol: String? = null) = browse(index.file(file.ref.path).copy(soSymbol = symbol))
}

internal val LocalJni = staticCompositionLocalOf<JniNavigation?> { null }

@Composable
internal fun jniNavigation(
    workspace: ReadWorkspace, index: ProjectIndex, target: IndexRef?,
    jump: (IndexRef) -> Unit, canCite: (List<IndexRef>) -> Boolean, cite: (List<IndexRef>) -> Unit,
    fail: (Problem) -> Unit,
): JniNavigation? {
    if (!index.jniAvailable) return null
    var open by remember(workspace) { mutableStateOf(false) }
    var focus by remember(workspace) { mutableStateOf<IndexRef?>(null) }
    if (open) {
        val origin = focus
        Dialog(onDismissRequest = { open = false },
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
            var report by remember(workspace, origin) { mutableStateOf<JniReport?>(null) }
            val onFailure by rememberUpdatedState(fail)
            LaunchedEffect(workspace, origin) {
                try {
                    report = withContext(Dispatchers.IO) { JniReader(workspace, index, cancelled = { !isActive }).read(origin) }
                } catch (e: WorkspaceException) {
                    if (isActive) {
                        open = false
                        onFailure(e.problem)
                    }
                }
            }
            Surface(Modifier.fillMaxSize().testTag("jniBrowser")) {
                Column(Modifier.safeDrawingPadding()) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 54.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { open = false }, modifier = Modifier.testTag("jniBack")) {
                            Icon(painterResource(R.drawable.ic_back), stringResource(R.string.close))
                        }
                        Text(stringResource(R.string.jni_title), style = MaterialTheme.typography.titleMedium)
                    }
                    val data = report
                    if (data == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                    else JniRows(data, { open = false; jump(it) }, canCite, { open = false; cite(it) })
                }
            }
        }
    }
    return remember(index, target) { JniNavigation(index, target) { focus = it; open = true } }
}

@Composable
private fun JniRows(
    report: JniReport, jump: (IndexRef) -> Unit, canCite: (List<IndexRef>) -> Boolean, cite: (List<IndexRef>) -> Unit,
) {
    var query by remember(report) { mutableStateOf("") }
    var abi by remember(report) { mutableStateOf<String?>(null) }
    val abis = remember(report) { report.rows.mapNotNull { it.abi }.distinct() }
    val rows = remember(report, query, abi) {
        report.rows.filter { (abi == null || it.abi == abi) && it.matches(query.trim()) }
    }
    val colors = MaterialTheme.colorScheme
    OutlinedTextField(query, { query = it.take(128) }, singleLine = true,
        placeholder = { Text(stringResource(R.string.jni_find)) },
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).testTag("jniSearch"))
    if (abis.size > 1) LazyRow(contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(listOf(null) + abis) { value ->
            FilterChip(selected = abi == value, onClick = { abi = value },
                label = { Text(value ?: stringResource(R.string.jni_all)) }, modifier = Modifier.testTag("abi:$value"))
        }
    }
    Text(stringResource(R.string.jni_notice), Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
        color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    if (report.incomplete) Text(stringResource(R.string.jni_partial) +
        report.skipped.take(2).joinToString("") { " · " + it.substringAfterLast('/').take(42) },
        Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall, color = colors.error)
    key(query, abi) {
        LazyColumn(Modifier.fillMaxSize().testTag("jniRows"), contentPadding = PaddingValues(horizontal = 16.dp)) {
            if (rows.isEmpty()) item {
                Text(stringResource(if (report.rows.isEmpty()) R.string.jni_none else R.string.jni_empty),
                    Modifier.padding(vertical = 18.dp))
            }
            items(rows) { row ->
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                val reason = when (row.evidence) {
                    JniEvidence.NAME -> R.string.jni_short
                    JniEvidence.PARAMETERS -> R.string.jni_params
                    JniEvidence.AMBIGUOUS -> R.string.jni_ambiguous
                    JniEvidence.UNCONFIRMED -> R.string.jni_unconfirmed
                    JniEvidence.UNPAIRED -> R.string.jni_unpaired
                    JniEvidence.ABI_MISMATCH -> R.string.jni_mismatch
                }
                Text(listOfNotNull(row.abi, stringResource(reason)).joinToString("  ·  "),
                    style = MaterialTheme.typography.labelLarge, color = selectionColor())
                row.method?.let {
                    Text((if (it.static) "static " else "") + it.label, Modifier.padding(top = 7.dp),
                        fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
                    Text("./${it.ref.path}  ·  #${it.ref.dexMethod}", color = colors.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall)
                }
                row.library?.let {
                    Text(it.soSymbol.orEmpty(), Modifier.padding(top = 7.dp),
                        fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
                    Text("./${it.path}", color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    row.method?.let { TextButton(onClick = { jump(it.ref) }, modifier = Modifier.testTag("toDex")) { Text("DEX ›") } }
                    row.library?.let { TextButton(onClick = { jump(it) }, modifier = Modifier.testTag("toSo")) { Text("SO ›") } }
                    Spacer(Modifier.weight(1f))
                    val refs = row.refs
                    TextButton(onClick = { cite(refs) }, enabled = canCite(refs), modifier = Modifier.testTag("citeJni")) {
                        Text(stringResource(if (refs.size == 2) R.string.jni_pair else R.string.cite))
                    }
                }
            }
        }
    }
}
