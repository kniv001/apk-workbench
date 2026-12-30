package io.github.kniv001.apkworkbench.features

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.ui.Alignment
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.github.kniv001.apkworkbench.R
import io.github.kniv001.apkworkbench.core.elf.*
import io.github.kniv001.apkworkbench.core.workspace.*
import kotlinx.coroutines.*

@Composable
private fun ElfProblem.description() = stringResource(when (this) {
    ElfProblem.INVALID -> R.string.so_invalid
    ElfProblem.MISSING -> R.string.so_missing
    ElfProblem.UNSUPPORTED -> R.string.so_unsupported
    ElfProblem.LIMIT -> R.string.so_limit
})

@Composable
internal fun SoPane(workspace: ReadWorkspace, entry: Entry, openWith: () -> Unit, onFailure: (Problem) -> Unit) {
    val handler by rememberUpdatedState(onFailure)
    val jni = LocalJni.current
    val target = jni?.target?.takeIf { it.path == entry.ref.path }?.soSymbol
    var showExports by rememberSaveable(entry.ref.path) { mutableStateOf(false) }
    LaunchedEffect(target) { if (target != null) showExports = true }
    var summary by remember(workspace, entry) { mutableStateOf<ElfSummary?>(null) }
    var symbols by remember(workspace, entry) { mutableStateOf<ElfExports?>(null) }
    var failure by remember(workspace, entry) { mutableStateOf<ElfProblem?>(null) }
    LaunchedEffect(workspace, entry, showExports) {
        try {
            if (summary == null) summary = withContext(Dispatchers.IO) {
                ElfReader(workspace, entry) { !isActive }.summary()
            }
            if (showExports && symbols == null) symbols = withContext(Dispatchers.IO) {
                ElfReader(workspace, entry) { !isActive }.exports()
            }
        } catch (e: ElfFailure) {
            failure = e.reason
        } catch (e: WorkspaceException) {
            when (e.problem) {
                Problem.LIMIT, Problem.APK_PREFIX -> failure = ElfProblem.LIMIT
                Problem.APK_ENTRY, Problem.APK_METHOD, Problem.RANGE -> failure = ElfProblem.INVALID
                else -> if (isActive) handler(e.problem)
            }
        }
    }
    val info = summary
    val error = failure
    val colors = MaterialTheme.colorScheme
    if (error != null) {
        Column(Modifier.padding(16.dp).testTag("soUnavailable")) {
            Text(error.description())
            TextButton(onClick = openWith) { Text(stringResource(R.string.open_with)) }
        }
    } else if (info == null) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
    } else {
        val overviewScroll = rememberLazyListState()
        Column(Modifier.fillMaxSize().testTag("soPane")) {
            Column(Modifier.padding(horizontal = 18.dp, vertical = 12.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("${info.arch}  ·  ELF${info.bits}", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    if (jni != null) TextButton(onClick = { jni.exports(entry) }, modifier = Modifier.testTag("soJni")) {
                        Text(stringResource(R.string.jni_reverse))
                    }
                }
                info.names?.soname?.let {
                    Text("SONAME  ·  $it", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                        maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                }
                info.mismatchedAbi(entry.ref.path)?.let {
                    Text(stringResource(R.string.so_abi, it), color = colors.error, style = MaterialTheme.typography.bodySmall)
                }
            }
            PrimaryTabRow(selectedTabIndex = if (showExports) 1 else 0) {
                Tab(selected = !showExports, onClick = { showExports = false }, modifier = Modifier.testTag("soSummary"),
                    text = { Text(stringResource(R.string.so_summary)) })
                Tab(selected = showExports, onClick = { showExports = true }, modifier = Modifier.testTag("soExports"),
                    text = { Text(stringResource(R.string.so_exports)) })
            }
            if (!showExports) SoOverview(info, overviewScroll) else SymbolList(symbols, entry, target, jni)
        }
    }
}

@Composable
private fun SoOverview(info: ElfSummary, scroll: LazyListState) {
    val colors = MaterialTheme.colorScheme
    LazyColumn(Modifier.fillMaxSize().testTag("soOverview"), state = scroll,
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 14.dp)) {
        val dependencies = info.names?.needed
        if (dependencies != null) {
            item { SectionTitle(stringResource(R.string.so_need, dependencies.size)) }
            items(dependencies) { NameRow(it) }
        } else if (info.issue != null) {
            item {
                SectionTitle("PT_DYNAMIC")
                Text(info.issue.description(), color = colors.onSurfaceVariant)
            }
        }
        item {
            Spacer(Modifier.height(12.dp))
            SectionTitle(stringResource(R.string.so_loads, info.loads.size))
        }
        items(info.loads) { load ->
            Column(Modifier.fillMaxWidth().padding(vertical = 9.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text("${load.access}   0x${load.offset.toString(16)}", fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodyMedium)
                Text(stringResource(R.string.so_size, load.fileBytes, load.memoryBytes),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                Text(stringResource(R.string.so_align, load.align), style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant)
            }
            HorizontalDivider(color = colors.outlineVariant)
        }
    }
}

@Composable
private fun SectionTitle(title: String) {
    Text(title, Modifier.padding(vertical = 6.dp), style = MaterialTheme.typography.labelLarge, color = selectionColor())
}

@Composable
private fun NameRow(value: String) {
    SelectionContainer {
        Text(value, Modifier.fillMaxWidth().padding(vertical = 7.dp), fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun SymbolList(symbols: ElfExports?, entry: Entry, target: String?, jni: JniNavigation?) {
    if (symbols == null) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        return
    }
    var query by rememberSaveable(target) { mutableStateOf(target.orEmpty()) }
    LaunchedEffect(target) { if (target != null) query = target }
    val visible = remember(symbols, query) {
        when {
            target != null && query == target -> symbols.names.filter { it == target }
            query.isBlank() -> symbols.names
            else -> symbols.names.filter { it.contains(query, ignoreCase = true) }
        }
    }
    OutlinedTextField(query, { query = it.take(128) }, singleLine = true,
        placeholder = { Text(stringResource(R.string.so_filter)) },
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).testTag("soSearch"))
    key(query) {
        LazyColumn(Modifier.fillMaxSize().testTag("soNames"), contentPadding = PaddingValues(horizontal = 18.dp)) {
            if (symbols.issue != null) item { Text(symbols.issue.description(), style = MaterialTheme.typography.bodySmall) }
            if (symbols.issue == null || symbols.names.isNotEmpty()) item {
                SectionTitle(stringResource(R.string.so_count, visible.size))
            }
            items(visible) { symbol ->
                if (jni != null && symbol.startsWith("Java_") && symbol !in symbols.nonFunctions) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("jniExport:$symbol")
                        .clickable { jni.exports(entry, symbol) }, verticalAlignment = Alignment.CenterVertically) {
                        Text(symbol, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
                            fontFamily = FontFamily.Monospace)
                        Text("JNI ›", Modifier.padding(start = 8.dp), color = selectionColor(), style = MaterialTheme.typography.labelMedium)
                    }
                } else NameRow(symbol)
            }
        }
    }
}
