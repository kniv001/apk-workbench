package io.github.kniv001.apkworkbench.features

import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import io.github.kniv001.apkworkbench.core.edit.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.text.selection.SelectionContainer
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
import io.github.kniv001.apkworkbench.core.resources.*
import io.github.kniv001.apkworkbench.core.workspace.*
import io.github.kniv001.apkworkbench.data.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

internal val LocalResourceAddress = staticCompositionLocalOf<String?> { null }

@Composable
internal fun ResourcePane(
    workspace: ReadWorkspace, entry: Entry, locate: (Entry) -> Unit, onFailure: (Problem) -> Unit,
) {
    key(entry.ref, LocalResourceAddress.current) { ResourceContent(workspace, entry, locate, onFailure) }
}

@Composable
private fun ResourceContent(
    workspace: ReadWorkspace, entry: Entry, locate: (Entry) -> Unit, onFailure: (Problem) -> Unit,
) {
    val host = LocalEditHost.current
    var selected by rememberSaveable { mutableIntStateOf(0) }
    val address = LocalResourceAddress.current.orEmpty()
    var query by rememberSaveable {
        mutableStateOf(if (address.startsWith("base:resource/")) address.substringAfter('/') else address)
    }
    val xmlScroll = rememberLazyListState()
    val tableScroll = key(query) { rememberLazyListState() }
    var refresh by remember { mutableIntStateOf(0) }
    var pending by remember { mutableStateOf(false) }
    var detail by remember { mutableStateOf<FieldInfo?>(null) }
    fun edit(path: String, field: String) {
        if (host == null || pending) return
        pending = true
        host.run({ host.editor.resources.inspect(host.editor.load(), path, field) }, {
            pending = false
            host.error = it
        }) { detail = it; pending = false }
    }
    val document by produceState<ResourceDocument?>(null, workspace, entry, refresh) {
        value = null
        try {
            value = withContext(Dispatchers.IO) {
                val approved = host?.editor?.load()?.compiled.orEmpty().filterNot { it.isMethod }
                if (approved.isNotEmpty()) host?.editor?.resources?.checkSource(approved.first().origin) { !isActive }
                ResourceReader(workspace) { !isActive }.open(entry, approved)
            }
        } catch (failure: EditFailure) {
            host?.error = failure.issue
            if (isActive) onFailure(Problem.CHANGED)
        } catch (failure: android.database.SQLException) {
            if (isActive) onFailure(Problem.STORAGE)
        } catch (failure: SecurityException) {
            if (isActive) onFailure(Problem.REVOKED)
        } catch (failure: java.io.IOException) {
            if (isActive) onFailure(Problem.UNAVAILABLE)
        } catch (failure: WorkspaceException) {
            if (isActive) onFailure(failure.problem)
        }
    }
    val doc = document
    if (doc == null) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        return
    }
    val tabs = listOfNotNull(if (doc.info != null) R.string.res_launch else null,
        if (doc.xml != null) R.string.res_xml else null, R.string.res_table)
    var initialDpi by rememberSaveable { mutableIntStateOf(0) }
    var id by rememberSaveable { mutableStateOf<Int?>(null) }
    fun trace(target: Int, density: Int = 0) {
        initialDpi = density.takeIf { it in 1..65533 } ?: 0
        id = target
    }
    val active = tabs.getOrElse(selected) { tabs.first() }
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxSize().testTag("resourcePane")) {
        val field = detail
        if (host != null && field != null) {
            FieldEditor(host, field) { detail = null; refresh++ }
        }
        if (pending) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (tabs.size > 1) Row(Modifier.fillMaxWidth()) {
            for ((i, title) in tabs.withIndex()) {
                val chosen = title == active
                Column(Modifier.weight(1f).clickable { selected = i }.testTag("resourceTab:$i"),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(stringResource(title), Modifier.padding(vertical = 13.dp),
                        color = if (chosen) selectionColor() else colors.onSurfaceVariant,
                        style = MaterialTheme.typography.labelLarge)
                    HorizontalDivider(thickness = if (chosen) 2.dp else 1.dp,
                        color = if (chosen) selectionColor() else colors.outlineVariant)
                }
            }
        }
        if (host != null && active != R.string.res_launch) ResourceActions()
        doc.gaps.forEach { GapNote(it) }
        when (active) {
            R.string.res_launch -> ManifestList(requireNotNull(doc.info), doc.table) { trace(it) }
            R.string.res_xml -> XmlList(requireNotNull(doc.xml), doc.table, xmlScroll,
                if (host != null && entry.ref.path.startsWith("apk/res/")) { field -> edit(entry.ref.path, field) } else null
            ) { trace(it) }
            else -> TableList(doc.table, ::trace, query, { query = it }, tableScroll,
                if (host != null) { field -> edit(TABLE_FILE, field) } else null)
        }
    }
    id?.let { target ->
        TraceDialog(workspace, doc, target, initialDpi, onDismiss = { id = null }, locate = {
            id = null
            locate(it)
        }, onFailure = onFailure)
    }
}

@Composable
internal fun GapNote(gap: Gap) {
    val label = when (gap) {
        Gap.INVALID -> R.string.res_invalid
        Gap.LIMIT -> R.string.res_limit
        Gap.MISSING -> R.string.res_missing
        Gap.CONFIG -> R.string.res_config
        Gap.CYCLE -> R.string.res_cycle
        Gap.UNSUPPORTED -> R.string.res_unsupported
        Gap.SPLIT -> R.string.res_split
        Gap.AMBIGUOUS -> R.string.res_ambiguous
    }
    Text(stringResource(label), Modifier.padding(horizontal = 16.dp, vertical = 6.dp).testTag("gap:$gap"),
        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
}

@Composable
internal fun DetailLine(title: String, body: String, action: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().then(if (action == null) Modifier else Modifier.clickable(onClick = action))
        .padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 3, overflow = TextOverflow.Ellipsis)
            Text(body, Modifier.padding(top = 3.dp), style = MaterialTheme.typography.bodyMedium,
                color = if (action != null) selectionColor() else MaterialTheme.colorScheme.onSurface,
                maxLines = 6, overflow = TextOverflow.Ellipsis)
        }
        if (action != null) Text("›", Modifier.padding(start = 8.dp), color = selectionColor())
    }
}

private fun ResourceTable.describe(value: ResourceValue): String {
    val entry = reference(value)?.let { byId[it]?.firstOrNull() } ?: return value.label
    return "@" + entry.key + "  ·  " + entry.id.hexId()
}

@Composable
private fun ManifestList(info: ManifestInfo, table: ResourceTable, trace: (Int) -> Unit) {
    LazyColumn(Modifier.fillMaxSize().testTag("manifestInfo"), contentPadding = PaddingValues(vertical = 6.dp)) {
        item { DetailLine(stringResource(R.string.res_package), info.packageName) }
        if (info.version.isNotEmpty()) item { DetailLine(stringResource(R.string.res_version), info.version) }
        item { DetailLine(stringResource(R.string.res_sdk), info.sdk) }
        for ((key, title) in listOf("label" to R.string.res_label, "icon" to R.string.res_icon, "roundIcon" to R.string.res_round)) {
            val value = info.application?.attr(key) ?: continue
            item {
                val target = table.reference(value)
                DetailLine(stringResource(title), table.describe(value), target?.let { { trace(it) } })
            }
        }
        item {
            HorizontalDivider()
            Text(stringResource(R.string.res_launch) + "  ·  " + info.launchers.size,
                Modifier.padding(horizontal = 16.dp, vertical = 12.dp), style = MaterialTheme.typography.titleSmall)
        }
        if (info.launchers.isEmpty()) item { Text(stringResource(R.string.res_no_launch), Modifier.padding(16.dp)) }
        itemsIndexed(info.launchers) { i, launch ->
            val id = launch.icon?.let { table.reference(it) }
            val title = launch.name + (launch.target?.let { " → $it" } ?: "") +
                if (launch.disabled) " · " + stringResource(R.string.res_disabled) else ""
            Box(Modifier.testTag("launcher:$i")) {
                DetailLine(title, launch.icon?.let { table.describe(it) } ?: "—", id?.let { { trace(it) } })
            }
        }
    }
}

private data class XmlLine(val depth: Int, val text: String, val ref: Int? = null, val field: String? = null)

private fun XmlNode.lines(table: ResourceTable) = buildList {
    fun visit(node: XmlNode, depth: Int) {
        val close = node.children.isEmpty() && node.text.isEmpty()
        fun tail() = if (close) " />" else ">"
        add(XmlLine(depth, "<" + node.name + if (node.attributes.isEmpty()) tail() else ""))
        node.attributes.forEachIndexed { i, attr ->
            val id = table.reference(attr.value)
            val value = table.describe(attr.value).take(4096)
            val suffix = if (i == node.attributes.lastIndex) tail() else ""
            add(XmlLine(depth + 1, attr.displayName + "=\"$value\"" + suffix, id, attr.editKey(table)))
        }
        if (node.text.isNotEmpty()) add(XmlLine(depth + 1, node.text))
        node.children.forEach { visit(it, depth + 1) }
        if (!close) add(XmlLine(depth, "</" + node.name + ">"))
    }
    visit(this@lines, 0)
}

@Composable
private fun XmlList(root: XmlNode, table: ResourceTable, scroll: LazyListState, edit: ((String) -> Unit)?, trace: (Int) -> Unit) {
    val rows by produceState<List<XmlLine>>(emptyList(), root, table) {
        value = withContext(Dispatchers.Default) { root.lines(table) }
    }
    SelectionContainer {
        LazyColumn(Modifier.fillMaxSize().testTag("xmlTree"), state = scroll, contentPadding = PaddingValues(12.dp)) {
            items(rows.size) { i ->
                val row = rows[i]
                val link = when {
                    edit != null && row.field != null -> Modifier.combinedClickable(
                        onClick = { if (row.ref != null) trace(row.ref) else edit(row.field) },
                        onLongClick = { edit(row.field) },
                    ).testTag("xml:" + row.field)
                    row.ref != null -> Modifier.clickable { trace(row.ref) }
                    else -> Modifier
                }
                Text(row.text, Modifier.fillMaxWidth().then(link)
                    .padding(start = (row.depth.coerceAtMost(7) * 10).dp, top = 4.dp, bottom = 4.dp),
                    style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace,
                    color = if (row.ref == null) MaterialTheme.colorScheme.onSurface else selectionColor())
            }
        }
    }
}

@Composable
private fun TableList(
    table: ResourceTable, trace: (Int, Int) -> Unit, query: String, setQuery: (String) -> Unit,
    scroll: LazyListState, edit: ((String) -> Unit)?,
) {
    val rows by produceState(initialValue = if (query.isBlank()) table.entries else emptyList(), table, query) {
        val needle = query.trim()
        value = if (needle.isEmpty()) table.entries else withContext(Dispatchers.Default) {
            table.entries.filter { e ->
                if (needle.startsWith("base:variant/")) isActive && "base:" + e.variant == needle
                else isActive && (e.key.contains(needle, true) || e.id.hexId().contains(needle, true) ||
                    e.value.text?.contains(needle, true) == true)
            }
        }
    }
    Column(Modifier.fillMaxSize()) {
        OutlinedTextField(query, { setQuery(it.take(120)) }, Modifier.fillMaxWidth().padding(12.dp).testTag("resourceSearch"),
            placeholder = { Text(stringResource(R.string.res_query), style = MaterialTheme.typography.bodySmall) },
            singleLine = true)
        Text(stringResource(R.string.res_size, table.byId.size, table.entries.size),
            Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        key(query) {
            LazyColumn(Modifier.fillMaxSize().testTag("resourceRows"), state = scroll) {
                if (rows.isEmpty()) item { Text(stringResource(R.string.res_empty), Modifier.padding(16.dp)) }
                items(rows) { row ->
                    val field = row.editKey()
                    val action = if (edit != null && field != null) Modifier.combinedClickable(
                        onClick = { if (row.isImage()) trace(row.id, row.config.dpi) else edit(field) },
                        onLongClick = { edit(field) },
                    ) else Modifier.clickable { trace(row.id, row.config.dpi) }
                    Column(Modifier.fillMaxWidth().testTag("res:" + row.id.hexId()).then(action)
                        .padding(horizontal = 16.dp, vertical = 10.dp)) {
                        Text(row.key, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(row.id.hexId() + " · " + row.config.label, color = selectionColor(),
                            style = MaterialTheme.typography.labelMedium)
                        Text(table.describe(row.value), maxLines = 2, overflow = TextOverflow.Ellipsis,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}
