package io.github.kniv001.apkworkbench.features

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.kniv001.apkworkbench.R
import io.github.kniv001.apkworkbench.core.dex.*
import io.github.kniv001.apkworkbench.core.workspace.*
import kotlinx.coroutines.*

@Composable
internal fun DexOrigins(files: List<Entry>, open: (Entry) -> Unit) {
    var choose by remember { mutableStateOf(false) }
    val title = stringResource(R.string.dex_files, files.size)
    Row(Modifier.fillMaxWidth().testTag("dexOrigins").clickable {
        if (files.size == 1) open(files.single()) else choose = true
    }.padding(horizontal = 20.dp, vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(painterResource(R.drawable.ic_file), null, Modifier.size(20.dp), selectionColor())
        Text(title, Modifier.weight(1f).padding(start = 12.dp), style = MaterialTheme.typography.titleSmall)
        Icon(painterResource(R.drawable.ic_diagonal), null, Modifier.size(18.dp), MaterialTheme.colorScheme.onSurfaceVariant)
    }
    HorizontalDivider(Modifier.padding(horizontal = 20.dp))
    if (choose) AlertDialog(onDismissRequest = { choose = false }, title = { Text(title) }, text = {
        LazyColumn(Modifier.heightIn(max = 360.dp)) {
            items(files, key = { it.ref.path }) { entry ->
                Column(Modifier.fillMaxWidth().clickable { choose = false; open(entry) }.padding(vertical = 12.dp)) {
                    Text("./" + entry.ref.path, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Note("${entry.size} B")
                }
            }
        }
    }, confirmButton = { TextButton(onClick = { choose = false }) { Text(stringResource(R.string.cancel)) } })
}

@Composable
private fun Note(value: String) {
    Text(value, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 3, overflow = TextOverflow.Ellipsis)
}

private class DexLoad<T>(val result: T? = null, val error: DexProblem? = null)

@Composable
private fun <T> loadDex(
    workspace: ReadWorkspace, entry: Entry, key: Any?, onFailure: (Problem) -> Unit, read: DexReader.() -> T,
): DexLoad<T> {
    val handler by rememberUpdatedState(onFailure)
    var state by remember(workspace, entry, key) { mutableStateOf(DexLoad<T>()) }
    LaunchedEffect(workspace, entry, key) {
        try {
            val result = withContext(Dispatchers.IO) {
                val dex = DexReader(workspace, entry) { !isActive }
                val value = dex.read()
                dex.verify()
                value
            }
            state = DexLoad(result)
        } catch (failure: DexFailure) {
            state = DexLoad(error = failure.reason)
        } catch (failure: WorkspaceException) {
            if (failure.problem in setOf(Problem.LIMIT, Problem.APK_PREFIX, Problem.APK_ENTRY, Problem.RANGE))
                state = DexLoad(error = if (failure.problem == Problem.LIMIT || failure.problem == Problem.APK_PREFIX) DexProblem.LIMIT else DexProblem.INVALID)
            else if (isActive) handler(failure.problem)
        }
    }
    return state
}

@Composable
private fun DexStatus(error: DexProblem?, openWith: () -> Unit) {
    if (error == null) LinearProgressIndicator(Modifier.fillMaxWidth())
    else Column(Modifier.padding(16.dp).testTag("dexUnavailable")) {
        Text(stringResource(when (error) {
            DexProblem.VERSION -> R.string.dex_version
            DexProblem.INVALID -> R.string.dex_invalid
            DexProblem.LIMIT -> R.string.dex_limit
        }))
        TextButton(onClick = openWith) { Text(stringResource(R.string.open_with)) }
    }
}

@Composable
private fun Filter(text: String, hint: Int, edit: (String) -> Unit) {
    OutlinedTextField(text, { edit(it.take(128)) }, singleLine = true, placeholder = { Text(stringResource(hint)) },
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp).testTag("dexSearch"))
}

@Composable
private fun DexRow(label: String, sub: String, tag: String, click: () -> Unit) {
    Column(Modifier.fillMaxWidth().testTag(tag).clickable(onClick = click)
        .heightIn(min = 54.dp).padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(label, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        Note(sub)
    }
}

@Composable
internal fun DexPane(
    ws: ReadWorkspace, entry: Entry, owner: Int?, select: (Int?) -> Unit,
    openWith: () -> Unit, onFailure: (Problem) -> Unit,
) {
    val state = loadDex(ws, entry, Unit, onFailure) { header }
    val header = state.result ?: return DexStatus(state.error, openWith)
    var showMap by remember { mutableStateOf(false) }
    if (showMap) {
        val map = loadDex(ws, entry, "map", onFailure) { checkMap() }
        DexPopup("DEX " + header.version, map.result?.let {
            stringResource(R.string.dex_map, it, entry.size, header.classes, header.strings)
        }, map.error, openWith) { showMap = false }
    }
    var strings by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    val scroll = rememberLazyListState()
    var filter by remember { mutableStateOf(query) }
    Column(Modifier.fillMaxSize().testTag("dexBrowser")) {
        if (owner != null) {
            DexMembers(ws, entry, owner, { select(null) }, openWith, onFailure)
            return@Column
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f).heightIn(min = 44.dp).testTag("dexMap").clickable { showMap = true },
                contentAlignment = Alignment.CenterStart) {
                Text("DEX " + header.version + " ›", style = MaterialTheme.typography.labelMedium)
            }
            for (tab in listOf(false, true)) {
                TextButton(onClick = {
                    strings = tab
                    query = ""
                    filter = ""
                    scroll.requestScrollToItem(0)
                }, modifier = Modifier.testTag(if (tab) "dexStrings" else "dexClasses")) {
                    Text(stringResource(if (tab) R.string.dex_strings else R.string.dex_classes,
                        if (tab) header.strings else header.classes),
                        color = if (tab == strings) selectionColor() else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        Box(Modifier.padding(horizontal = 16.dp)) {
            Note(stringResource(R.string.dex_counts, header.types, header.fields, header.methods))
        }
        Filter(query, if (strings) R.string.dex_find_string else R.string.dex_find_class) {
            query = it
            scroll.requestScrollToItem(0)
        }
        LaunchedEffect(query) {
            if (query.isNotEmpty()) delay(220)
            filter = query
        }
        key(strings, filter) {
            DexList(ws, entry, strings, filter.trim(), scroll, if (strings) header.strings else header.classes,
                select, openWith, onFailure)
        }
    }
}

private data class DexLine(val index: Int, val value: String?, val partial: Boolean = false)
private data class DexPage(val start: Int, val rows: List<DexLine>, val more: Boolean)

@Composable
private fun DexList(
    ws: ReadWorkspace, entry: Entry, strings: Boolean, filter: String, scroll: LazyListState, total: Int,
    select: (Int?) -> Unit, openWith: () -> Unit, onFailure: (Problem) -> Unit,
) {
    val page by remember(scroll) { derivedStateOf { scroll.firstVisibleItemIndex / 32 } }
    val start = if (filter.isEmpty()) maxOf(0, (page - 1) * 32) else 0
    var previous by remember { mutableStateOf<DexPage?>(null) }
    val result = loadDex(ws, entry, start, onFailure) {
        val lines = mutableListOf<DexLine>()
        val end = minOf(total, if (filter.isEmpty()) start + 96 else if (strings) 32768 else 65536)
        var partial = false
        for (i in start until end) {
            val value = try {
                if (strings) string(i) else owner(i).name
            } catch (e: DexFailure) {
                if (e.reason == DexProblem.LIMIT && !e.recordOnly) throw e
                partial = true
                null
            }
            if (filter.isNotEmpty() && value?.contains(filter, true) != true) continue
            lines += DexLine(i, value?.take(384), (value?.length ?: 0) > 384)
            if (lines.size == 512) { partial = true; break }
        }
        DexPage(start, lines, partial || (filter.isNotEmpty() && end < total))
    }
    if (result.error != null) return DexStatus(result.error, openWith)
    val data = result.result
    LaunchedEffect(data) { if (data != null) previous = data }
    val count = if (filter.isEmpty()) total else data?.rows?.size ?: 0
    if (data == null && filter.isNotEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (data?.more == true) Box(Modifier.padding(horizontal = 16.dp)) { Note(stringResource(R.string.dex_partial)) }
    if (data != null && count == 0) Box(Modifier.padding(16.dp)) { Note(stringResource(R.string.dex_empty)) }
    var preview by remember { mutableStateOf<Int?>(null) }
    val tag = if (filter.isNotEmpty() && data != null) "dexMatches" else "dexRows"
    LazyColumn(Modifier.fillMaxSize().testTag(tag), state = scroll) {
        items(count) { pos ->
            // Keep overlapping rows visible when a scroll moves to the next read window.
            val active = data ?: previous
            val line = active?.rows?.getOrNull(pos - active.start)
            if (line == null) Spacer(Modifier.height(54.dp))
            else if (line.value == null) Box(Modifier.padding(16.dp)) { Note("#${line.index} · " + stringResource(R.string.dex_invalid)) }
            else {
                val value = line.value
                val name = if (strings) value.replace("\n", "↵") + (if (line.partial) "…" else "") else value.substringAfterLast('.')
                val extra = if (strings) "" else "  " + value.substringBeforeLast('.', "")
                DexRow(name, "#${line.index}$extra", "dexRow:" + line.index) {
                    if (strings) preview = line.index else select(line.index)
                }
            }
        }
    }
    preview?.let { id ->
        val info = loadDex(ws, entry, id, onFailure) { string(id) }
        DexPopup("#$id", info.result, info.error, openWith) { preview = null }
    }
}

@Composable
private fun DexMembers(
    ws: ReadWorkspace, entry: Entry, index: Int, back: () -> Unit, openWith: () -> Unit, onFailure: (Problem) -> Unit,
) {
    val result = loadDex(ws, entry, index, onFailure) { detail(index) }
    val item = result.result
    Row(Modifier.fillMaxWidth().clickable(onClick = back).padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.dex_up), color = selectionColor(), style = MaterialTheme.typography.labelLarge)
        Text(item?.owner?.name ?: "#$index", Modifier.weight(1f).padding(start = 12.dp).testTag("dexOwner"),
            style = MaterialTheme.typography.titleSmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
    }
    if (item == null) return DexStatus(result.error, openWith)
    var query by rememberSaveable(index) { mutableStateOf("") }
    var selected by remember(index) { mutableStateOf<DexMember?>(null) }
    val filtered = remember(item, query) { item.members.filter { it.signature.contains(query.trim(), true) } }
    Filter(query, R.string.dex_find_member) { query = it }
    LazyColumn(Modifier.fillMaxWidth().testTag("dexMembers")) {
        item {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                Note("#$index  ·  " + item.owner.descriptor + "  ·  0x" + item.access.toString(16))
                item.parent?.let { Note("extends $it") }
                item.interfaces.take(8).forEach { Note("implements $it") }
                if (item.interfaces.size > 8) Note(stringResource(R.string.dex_partial))
            }
        }
        if (filtered.isEmpty()) item { Box(Modifier.padding(16.dp)) { Note(stringResource(R.string.dex_empty)) } }
        items(filtered) { member ->
            val kind = stringResource(if (member.method) R.string.dex_method else R.string.dex_field)
            val offset = if (member.codeOffset == 0) "" else "  ·  0x" + member.codeOffset.toString(16)
            DexRow(member.signature, "$kind #${member.index}$offset",
                (if (member.method) "method:" else "field:") + member.index) { selected = member }
        }
    }
    selected?.let { member ->
        val body = loadDex(ws, entry, member, onFailure) {
            if (member.codeOffset == 0) "" else {
                val code = body(member)
                "code_item 0x${member.codeOffset.toString(16)}\nregisters ${code.registers}  in ${code.inputs}  out ${code.outputs}\n" +
                    "insns_size ${code.units}\n\n" + code.words.joinToString(" ") { it.toString(16).padStart(4, '0') } +
                    (if (code.units > code.words.size) " …" else "")
            }
        }
        DexPopup("#" + member.index, body.result?.let {
            item.owner.descriptor + "->" + member.signature + "\n\naccess_flags 0x" + member.access.toString(16) + "\n" + it
        }, body.error, openWith) { selected = null }
    }
}

@Composable
private fun DexPopup(title: String, text: String?, error: DexProblem?, openWith: () -> Unit, close: () -> Unit) {
    AlertDialog(onDismissRequest = close, title = { Text(title) }, text = {
        if (text == null) DexStatus(error) { close(); openWith() }
        else SelectionContainer {
            Text(text, Modifier.verticalScroll(rememberScrollState()), fontFamily = FontFamily.Monospace)
        }
    }, confirmButton = { TextButton(onClick = close) { Text(stringResource(R.string.close)) } })
}
