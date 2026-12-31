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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.kniv001.apkworkbench.R
import io.github.kniv001.apkworkbench.core.apk.ApkSource
import io.github.kniv001.apkworkbench.core.dex.*
import io.github.kniv001.apkworkbench.core.edit.*
import io.github.kniv001.apkworkbench.core.workspace.*
import kotlinx.coroutines.*

@Composable
private fun Note(value: String) {
    Text(value, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 3, overflow = TextOverflow.Ellipsis)
}

private class DexLoad<T>(val result: T? = null, val error: DexProblem? = null)

@Composable
private fun <T> loadDex(
    workspace: ReadWorkspace, entry: Entry, key: Any?, onFailure: (Problem) -> Unit, read: DexReader.(cancelled: () -> Boolean) -> T,
): DexLoad<T> {
    val handler by rememberUpdatedState(onFailure)
    var state by remember(workspace, entry, key) { mutableStateOf(DexLoad<T>()) }
    LaunchedEffect(workspace, entry, key) {
        try {
            val result = withContext(Dispatchers.IO) {
                val dex = DexReader(workspace, entry) { !isActive }
                val value = dex.read { !isActive }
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
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface, fontFamily = FontFamily.Monospace,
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
    var table by rememberSaveable { mutableStateOf(DexIndex.CLASS) }
    var query by rememberSaveable { mutableStateOf("") }
    val catalog = rememberDexCatalog(ws)
    var all by rememberSaveable(entry.ref.path) { mutableStateOf(false) }
    val multi = if (all && catalog.files.size > 1) catalog else null
    val cited = LocalDexLinks.current?.target?.takeIf { it.path == entry.ref.path }
    var target by remember(ws, entry, cited) { mutableStateOf(cited?.takeIf { it.dexSite == null }?.dexMember) }
    var position by remember(ws, entry, cited) { mutableStateOf(cited?.dexSite) }
    if (owner != null && cited?.dexClass == owner && position != null) {
        UsagePreview(ws, DexAddress(entry, owner, cited.dexMember, position), onFailure) { position = null }
    }
    val filter = query.trim()
    val results = remember(ws, entry, table, filter, multi) { DexResults() }
    val scroll = key(ws, entry, table, filter, multi) { rememberLazyListState() }
    Column(Modifier.fillMaxSize().testTag("dexBrowser")) {
        if (owner != null) {
            DexMembers(ws, entry, owner, target, { select(null) }, openWith, onFailure)
            return@Column
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.heightIn(min = 44.dp).testTag("dexMap").clickable { showMap = true },
                contentAlignment = Alignment.CenterStart) {
                Text("DEX " + header.version + " ›", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurface)
            }
            Spacer(Modifier.width(12.dp))
            Note(stringResource(R.string.dex_counts, header.types))
            Spacer(Modifier.weight(1f))
            if (catalog.files.size > 1) TextButton(onClick = { all = !all }, modifier = Modifier.testTag("dexScope")) {
                Text(if (multi == null) stringResource(R.string.dex_scope_current)
                    else stringResource(R.string.dex_scope_all, catalog.files.size))
            }
        }
        Row(Modifier.fillMaxWidth()) {
            for (tab in DexIndex.entries) {
                val (title, tag) = when (tab) {
                    DexIndex.CLASS -> R.string.dex_classes to "dexClasses"
                    DexIndex.STRING -> R.string.dex_strings to "dexStrings"
                    DexIndex.METHOD -> R.string.dex_method to "dexMethods"
                    DexIndex.FIELD -> R.string.dex_field to "dexFields"
                }
                Column(Modifier.weight(1f).heightIn(min = 48.dp).testTag(tag).clickable {
                    if (tab != table) { table = tab; query = "" }
                }, horizontalAlignment = Alignment.CenterHorizontally) {
                    val color = if (tab == table) selectionColor() else MaterialTheme.colorScheme.onSurfaceVariant
                    Text(stringResource(title), style = MaterialTheme.typography.labelLarge, color = color)
                    if (multi == null) Text(tab.size(header).toString(), style = MaterialTheme.typography.labelSmall, color = color)
                    Spacer(Modifier.height(5.dp))
                    if (tab == table) HorizontalDivider(thickness = 2.dp, color = color)
                    else Spacer(Modifier.height(2.dp))
                }
            }
        }
        Filter(query, when (table) {
            DexIndex.CLASS -> R.string.dex_find_class
            DexIndex.STRING -> R.string.dex_find_string
            else -> R.string.dex_find_symbol
        }) { query = it }
        if (multi != null && filter.isEmpty()) {
            Box(Modifier.padding(16.dp)) { Note(stringResource(R.string.dex_scope_hint)) }
            return@Column
        }
        key(results) {
            DexList(ws, entry, table, filter, results, scroll, table.size(header), multi, { cls, id ->
                target = id
                select(cls)
            }, openWith, onFailure)
        }
    }
}

private data class DexRowItem(val entry: Entry, val id: Int, val hit: DexHit?)
private data class DexPage(val start: Int, val rows: List<DexRowItem>)

@Composable
private fun DexList(
    ws: ReadWorkspace, entry: Entry, table: DexIndex, filter: String, results: DexResults, scroll: LazyListState, total: Int, multi: DexCatalog?,
    select: (Int, DexMemberId?) -> Unit, openWith: () -> Unit, onFailure: (Problem) -> Unit,
) {
    val page by remember(scroll) { derivedStateOf { scroll.firstVisibleItemIndex / 32 } }
    val searching = filter.isNotEmpty()
    val count = if (searching) results.count else total
    val cursor = results.cursor
    val pending = searching && if (multi == null) results.next < total else cursor != null
    if (pending && count < (page + 2) * 32) {
        var ready by remember { mutableStateOf(results.next > 0 || results.count > 0) }
        LaunchedEffect(Unit) { if (!ready) { delay(220); ready = true } }
        if (ready && multi != null && cursor != null) {
            val batch = loadDex(ws, entry, cursor, onFailure) { cancelled ->
                multi.page(table, filter, cursor, cancelled = cancelled)
            }
            if (batch.error != null) return DexStatus(batch.error, openWith)
            LaunchedEffect(batch) { batch.result?.let { results.append(cursor, it) } }
        } else if (ready) {
            val offset = results.next
            val batch = loadDex(ws, entry, offset, onFailure) { search(table, filter, offset) }
            if (batch.error != null) return DexStatus(batch.error, openWith)
            LaunchedEffect(batch) { batch.result?.let { results.append(offset, it) } }
        }
        LinearProgressIndicator(Modifier.fillMaxWidth())
    }
    if (searching && (pending || results.skipped > 0 || multi != null)) {
        Box(Modifier.padding(horizontal = 16.dp).testTag("dexProgress")) {
            if (multi == null) Note(stringResource(R.string.dex_scan, results.next, total, count, results.skipped))
            else Note(stringResource(R.string.dex_multi_progress, cursor?.file ?: multi.files.size,
                multi.files.size, count, results.unavailable, results.skipped))
        }
    }
    if (count == 0) {
        if (!pending) Box(Modifier.padding(16.dp)) { Note(stringResource(R.string.dex_empty)) }
        return
    }
    val start = maxOf(0, (page - 1) * 32)
    val end = minOf(count, start + 96)
    var previous by remember { mutableStateOf<DexPage?>(null) }
    // Copy only the visible range on the UI thread. Appending a batch cannot mutate an active request.
    val window = remember(start, end) {
        (start until end).map { pos ->
            val (id, hit) = if (searching) results.lookup(pos) else pos to null
            DexRowItem(multi?.files?.get(results.fileAt(pos)) ?: entry, id, hit)
        }
    }
    val result = loadDex(ws, entry, start to end, onFailure) { cancelled ->
        var reader = this
        var currentFile = entry
        val rows = window.map { (file, id, cached) ->
            if (currentFile != file && cached == null) {
                reader = DexReader(ws, file, cancelled)
                currentFile = file
            }
            val hit = cached ?: try {
                reader.indexHit(table, id, filter)
            } catch (e: DexFailure) {
                if (e.reason == DexProblem.LIMIT && !e.recordOnly) {
                    reader = DexReader(ws, file, cancelled)
                    try { reader.indexHit(table, id, filter) } catch (_: DexFailure) { null }
                } else null
            }
            DexRowItem(file, id, hit)
        }
        DexPage(start, rows)
    }
    if (result.error != null) return DexStatus(result.error, openWith)
    val data = result.result
    LaunchedEffect(data) { if (data != null) previous = data }
    var preview by remember { mutableStateOf<DexRowItem?>(null) }
    LazyColumn(Modifier.fillMaxSize().testTag(if (searching) "dexMatches" else "dexRows"), state = scroll) {
        items(count) { pos ->
            val active = data ?: previous
            val row = active?.rows?.getOrNull(pos - active.start)
            val hit = row?.hit
            if (row == null) Spacer(Modifier.height(54.dp))
            else if (hit == null) Box(Modifier.padding(16.dp)) { Note("#${row.id} · " + stringResource(R.string.dex_invalid)) }
            else {
                val value = hit.text
                val owner = value.substringBefore("->", "").removePrefix("L").removeSuffix(";").replace('/', '.')
                val title = when (table) {
                    DexIndex.CLASS -> value.substringAfterLast('.')
                    DexIndex.STRING -> value.replace("\n", "↵")
                    else -> if (owner.isEmpty()) value else owner.substringAfterLast('.') + " → " + value.substringAfter("->")
                }
                val sub = when (table) {
                    DexIndex.CLASS -> value.substringBeforeLast('.', "")
                    DexIndex.STRING -> ""
                    else -> owner.substringBeforeLast('.', "")
                }
                val path = if (multi == null) "" else "${row.entry.ref.path} · "
                val tag = if (multi == null) "dexRow:${hit.id}" else "dexRow:${row.entry.ref.path}:${hit.id}"
                DexRow(title, "$path#${hit.id}  $sub", tag) {
                    if (table == DexIndex.CLASS && entry == row.entry) select(hit.id, null) else preview = row
                }
            }
        }
    }
    preview?.let { row ->
        val file = row.entry
        val id = row.id
        val close = { preview = null }
        when (table) {
            DexIndex.CLASS -> DexJump(ws, file, onFailure, close, direct = DexAddress(file, id))
            DexIndex.STRING -> {
                val info = loadDex(ws, file, id, onFailure) { string(id) }
                DexPopup("${file.ref.path.substringAfterLast('/')} #$id", info.result, info.error, openWith, close = close)
            }
            else -> DexJump(ws, file, onFailure, close, id = DexMemberId(table == DexIndex.METHOD, id),
                current = entry, onLocal = {
                    preview = null
                    select(it.owner, it.member)
                })
        }
    }
}

@Composable
internal fun DexMembers(
    ws: ReadWorkspace, entry: Entry, index: Int, focus: DexMemberId?, back: () -> Unit, openWith: () -> Unit, onFailure: (Problem) -> Unit,
) {
    val host = LocalEditHost.current?.takeIf { ws.indexedSource is ApkSource && isMethodDex(entry.ref.path) }
    val inbox = LocalFileDraft.current
    var edit by remember(host, entry, index) { mutableStateOf<FieldInfo?>(null) }
    var opening by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var version by remember(host, entry, refresh) { mutableStateOf<EditBook?>(null) }
    LaunchedEffect(host, entry, refresh) {
        if (host != null) host.run({ host.editor.load() }) { version = it }
    }
    val book = version
    val savedMethods = remember(book, entry) {
        book?.compiled.orEmpty().filter { it.path == entry.ref.path }.associateBy { it.field }
    }
    if (host != null) edit?.let { info ->
        FieldEditor(host, info) { edit = null; refresh++ }
    }
    val result = loadDex(ws, entry, index, onFailure) { detail(index) }
    val item = result.result
    val tasks = LocalSmali.current?.takeIf { host == null || book != null }
    var preview by remember(entry, index, book) { mutableStateOf<DexMember?>(null) }
    val methods = remember(item) { item?.members.orEmpty().filter { it.codeOffset > 0 } }
    Row(Modifier.fillMaxWidth().testTag("dexOwner").clickable(onClick = back).padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.dex_up), color = selectionColor(), style = MaterialTheme.typography.labelLarge)
        Text(item?.owner?.name ?: "#$index", Modifier.weight(1f).padding(start = 12.dp),
            style = MaterialTheme.typography.titleSmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
        if (tasks != null && methods.isNotEmpty()) TextButton(onClick = {
            preview = methods.firstOrNull { !it.signature.startsWith("<") } ?: methods.first()
        }, modifier = Modifier.testTag("openSmali")) { Text(stringResource(R.string.smali)) }
        if (host != null && inbox != null) TextButton(onClick = inbox, modifier = Modifier.testTag("methodInbox")) {
            Text(stringResource(R.string.edit_open))
        }
    }
    if (opening) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (item == null) return DexStatus(result.error, openWith)
    var query by rememberSaveable(index) { mutableStateOf("") }
    preview?.let { member ->
        if (tasks != null) SmaliPane(tasks, ws, entry, book, item.owner, methods, member, onFailure) { preview = null }
    }
    val jni = LocalJni.current
    val target = jni?.target?.takeIf { it.path == entry.ref.path && it.dexClass == index }?.dexMethod
    val initial = remember(item, focus, target) {
        item.members.singleOrNull {
            if (focus != null) it.method == focus.method && it.index == focus.index
            else it.native && it.index == target
        }
    }
    var selected by remember(index, focus, target) { mutableStateOf(initial) }
    if (initial == null && focus != null) Note(stringResource(R.string.dex_reference_only))
    else if (initial == null && target != null) Note(stringResource(R.string.jni_missing))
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
            val kind = if (member.native) "native" else stringResource(if (member.method) R.string.dex_method else R.string.dex_field)
            val offset = if (member.codeOffset == 0) "" else "  ·  0x" + member.codeOffset.toString(16)
            val saved = savedMethods[methodKey(item.owner.descriptor, member.signature)]
            val state = if (saved == null) "" else " · " + stringResource(R.string.method_saved, book?.head?.version ?: 0)
            DexRow(member.signature, "$kind #${member.index}$offset$state",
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
        val key = methodKey(item.owner.descriptor, member.signature)
        val saved = savedMethods[key]
        val display = if (saved != null) stringResource(R.string.method_saved, book?.head?.version ?: 0) +
            "\n" + saved.text + "\n\n" + stringResource(R.string.method_original) + "\n" else ""
        val declaration = DexAddress(entry, index, DexMemberId(member.method, member.index))
        DexPopup("#" + member.index, body.result?.let {
            item.owner.descriptor + "->" + member.signature + "\n\n" + display + "access_flags 0x" + member.access.toString(16) + "\n" + it
        }, body.error, openWith, address = declaration,
            actions = { UsagesButton(ws, declaration, onFailure) }, onSmali = if (tasks != null && member.codeOffset != 0) ({
            selected = null
            preview = member
        }) else null, onEdit = if (host != null && body.result != null && member.codeOffset != 0 &&
            !member.signature.startsWith("<") && !opening) ({
            selected = null
            opening = true
            host.run({ host.editor.resources.inspect(host.editor.load(), entry.ref.path, key) }, {
                opening = false
                host.error = it
            }) { edit = it; opening = false }
        }) else null, onJni = if (member.native && jni != null) ({
            selected = null
            jni.declaration(entry, index, member.index)
        }) else null) { selected = null }
    }
}

/** A usage points into the imported code, including when a newer draft exists. */
@Composable
internal fun UsagePreview(ws: ReadWorkspace, address: DexAddress, onFailure: (Problem) -> Unit, close: () -> Unit) {
    val tasks = LocalSmali.current
    val state = loadDex(ws, address.entry, address.owner, onFailure) { detail(address.owner) }
    val cls = state.result
    val methods = remember(cls) { cls?.members.orEmpty().filter { it.codeOffset != 0 } }
    val selected = methods.singleOrNull { it.index == address.member?.index }
    if (cls != null && selected != null && tasks != null && address.site != null) {
        SmaliPane(tasks, ws, address.entry, null, cls.owner, methods, selected, onFailure, address.site, close)
    } else if (state.error != null || cls != null) {
        AlertDialog(onDismissRequest = close, text = { Text(stringResource(R.string.smali_unavailable)) },
            confirmButton = { TextButton(onClick = close) { Text(stringResource(R.string.close)) } })
    }
}

@Composable
private fun DexPopup(title: String, text: String?, error: DexProblem?, openWith: () -> Unit,
    actions: @Composable () -> Unit = {}, address: DexAddress? = null, onJni: (() -> Unit)? = null, onEdit: (() -> Unit)? = null, onSmali: (() -> Unit)? = null, close: () -> Unit,
) {
    AlertDialog(onDismissRequest = close, title = {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val name = address?.entry?.ref?.path?.substringAfterLast('/')
            Text(if (name == null) title else "$name · $title", Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (address != null) MemberCitation(address)
        }
    }, text = {
        Column {
            if (text != null || error != null) actions()
            if (text == null) DexStatus(error) { close(); openWith() }
            else SelectionContainer {
                Text(text, Modifier.verticalScroll(rememberScrollState()), fontFamily = FontFamily.Monospace)
            }
        }
    }, dismissButton = {
        // Loading the body resizes the dialog. Publish its actions together once the content is ready.
        if (text != null && onSmali != null) TextButton(onClick = onSmali, modifier = Modifier.testTag("methodSmali")) {
            Text(stringResource(R.string.smali))
        }
        if (onEdit != null) TextButton(onClick = onEdit, modifier = Modifier.testTag("editMethod")) {
            Text(stringResource(R.string.method_edit))
        }
        if (onJni != null) TextButton(onClick = onJni, modifier = Modifier.testTag("dexJni")) {
            Text(stringResource(R.string.jni_link))
        }
    }, confirmButton = { TextButton(onClick = close, modifier = Modifier.testTag("dexPopupClose")) { Text(stringResource(R.string.close)) } })
}
