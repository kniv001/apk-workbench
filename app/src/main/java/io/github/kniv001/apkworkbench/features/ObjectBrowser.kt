package io.github.kniv001.apkworkbench.features

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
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
import io.github.kniv001.apkworkbench.core.objects.*
import io.github.kniv001.apkworkbench.core.workspace.ReadWorkspace
import io.github.kniv001.apkworkbench.data.ProjectGraphReader
import kotlinx.coroutines.*

@Composable
internal fun ObjectBrowser(
    ws: ReadWorkspace, index: ProjectIndex, initial: String?, onBack: () -> Unit,
    canCite: (IndexRef) -> Boolean, cite: (IndexRef) -> Unit, open: (IndexRef) -> Unit, initialPath: String? = null,
) = key(index, initial) {
    var graph by remember { mutableStateOf<ProjectGraph?>(null) }
    var failed by remember { mutableStateOf(false) }
    var expanded by rememberSaveable { mutableStateOf(listOfNotNull(initialPath)) }
    LaunchedEffect(index, ws, expanded) {
        graph = null
        try {
            graph = withContext(Dispatchers.IO) {
                ProjectGraphReader(ws, index, { !isActive }, expanded = expanded.toSet()).read()
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            failed = true
        }
    }
    val snapshot = graph
    var history by rememberSaveable { mutableStateOf(listOfNotNull(initial)) }
    val back: () -> Unit = { if (history.isEmpty()) onBack() else history = history.dropLast(1) }
    BackHandler(onBack = back)
    val target = history.lastOrNull()
    val objects = remember(snapshot) { snapshot?.nodes?.values?.associateBy { index.objectRef(it).key }.orEmpty() }
    val selected = objects[target]
    val ref = selected?.let { index.objectRef(it) }
    Column(Modifier.fillMaxSize().testTag("graph")) {
        Row(Modifier.heightIn(min = 56.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = back, modifier = Modifier.testTag("graphBack")) {
                Icon(painterResource(R.drawable.ic_back), stringResource(R.string.graph_parent))
            }
            Column(Modifier.weight(1f).padding(start = 6.dp)) {
                Text(stringResource(R.string.graph_title) + " · v" + index.overlay.head.version,
                    style = MaterialTheme.typography.titleMedium)
                Text(stringResource(if (snapshot?.incomplete == true) R.string.graph_partial else R.string.graph_note),
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (ref != null) {
                TextButton(onClick = { open(selected.origin) }, modifier = Modifier.testTag("graphOrigin")) {
                    Text(stringResource(R.string.graph_origin))
                }
                TextButton(onClick = { cite(ref) }, enabled = canCite(ref), modifier = Modifier.testTag("graphCite")) {
                    Text(stringResource(R.string.cite_chat))
                }
            }
        }
        var query by rememberSaveable { mutableStateOf("") }
        var changes by rememberSaveable { mutableStateOf(false) }
        val list = rememberLazyListState()
        fun visit(obj: ProjectObject) {
            val key = index.objectRef(obj).key
            val seen = history.indexOf(key)
            history = if (seen >= 0) history.take(seen + 1) else history.takeLast(15) + key
        }
        when {
            failed -> Text(stringResource(R.string.graph_error), Modifier.padding(18.dp))
            snapshot == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
            selected != null -> key(target) { ObjectDetail(snapshot, selected, ::visit) { expanded = (expanded + selected.key.path).distinct() } }
            target != null -> Text(stringResource(R.string.graph_missing), Modifier.padding(18.dp))
            else -> {
                Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(query, { query = it.take(2112) },
                        Modifier.weight(1f).testTag("graphQuery"), singleLine = true,
                        placeholder = { Text(stringResource(R.string.graph_search), maxLines = 1,
                            overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall) })
                    Spacer(Modifier.width(8.dp))
                    FilterChip(changes, { changes = !changes },
                        label = { Text(stringResource(R.string.graph_changes)) }, modifier = Modifier.testTag("graphChanges"))
                }
                val results = remember(snapshot, query, changes) { snapshot.search(query, changes) }
                LaunchedEffect(query, changes) { if (list.firstVisibleItemIndex >= results.size) list.scrollToItem(0) }
                LazyColumn(Modifier.fillMaxSize().testTag("graphRows"), state = list, contentPadding = PaddingValues(vertical = 8.dp)) {
                    if (results.isEmpty()) item { Text(stringResource(R.string.graph_empty), Modifier.padding(18.dp)) }
                    items(results) { obj -> ObjectRow(obj, visit = ::visit) }
                    item { Text(stringResource(R.string.graph_more), Modifier.padding(18.dp),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
            }
        }
    }
}

@Composable
private fun ObjectRow(obj: ProjectObject, clue: String = "", visit: (ProjectObject) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().testTag("graphNode:" + obj.address).clickable { visit(obj) }
        .padding(horizontal = 18.dp, vertical = 10.dp)) {
        if (clue.isNotEmpty()) Text(clue, color = selectionColor(), style = MaterialTheme.typography.labelMedium,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(obj.label + if (obj.changed) " · Overlay" else "", maxLines = 2, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.titleSmall)
        Text(obj.address, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (obj.origin.dexClass != null || obj.key.name.local.startsWith("resource/"))
            Text(obj.key.path, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
    }
    HorizontalDivider(Modifier.padding(horizontal = 18.dp), thickness = 0.5.dp)
}

@Composable
private fun ObjectDetail(graph: ProjectGraph, obj: ProjectObject, visit: (ProjectObject) -> Unit, load: () -> Unit) {
    val key = obj.key
    val out = graph.outgoing[key].orEmpty()
    val incoming = graph.incoming[key].orEmpty()
    val impacted = remember(graph, obj) { graph.impact(key).toList() }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val rows = if (tab == 0) out else incoming
    val colors = MaterialTheme.colorScheme
    val state = key(tab) { rememberLazyListState() }
    LazyColumn(Modifier.fillMaxSize().testTag("graphDetail"), state = state) {
        item {
            Column(Modifier.padding(horizontal = 18.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(obj.label, style = MaterialTheme.typography.titleMedium, modifier = Modifier.testTag("graphLabel"))
                Text(obj.address, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace,
                    color = selectionColor(), modifier = Modifier.testTag("graphAddress"))
                Text(stringResource(R.string.graph_from, key.path) + " · " +
                    if (obj.changed) "Overlay" else stringResource(R.string.graph_original),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                if (obj.detail.isNotBlank()) Text(obj.detail, style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.testTag("graphValue"))
                if (key.path in graph.deferred) OutlinedButton(onClick = load, modifier = Modifier.testTag("graphLoad")) {
                    Text(stringResource(R.string.graph_load))
                }
            }
            Row(Modifier.fillMaxWidth()) {
                listOf(R.string.graph_out to out.size, R.string.graph_in to incoming.size,
                    R.string.graph_impact to impacted.size).forEachIndexed { i, (title, count) ->
                    TextButton(onClick = { tab = i }, modifier = Modifier.weight(1f).testTag("graphTab:$i")) {
                        Text(stringResource(title) + " $count", color = if (i == tab) selectionColor() else colors.onSurfaceVariant)
                    }
                }
            }
            HorizontalDivider()
        }
        if (tab == 2) {
            item { Text(stringResource(R.string.graph_help), Modifier.padding(horizontal = 18.dp, vertical = 8.dp),
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant) }
            items(impacted) { ObjectRow(graph.nodes.getValue(it), visit = visit) }
        } else {
            items(rows) { edge ->
                val clue = edge.relation.label() + if (edge.evidence.isBlank()) "" else " · " + edge.evidence
                val dest = if (tab == 0) edge.to else edge.from
                if (dest != null) ObjectRow(graph.nodes.getValue(dest), clue, visit)
                else Column(Modifier.padding(horizontal = 18.dp, vertical = 10.dp)) {
                    Text(clue + " · " + stringResource(if (edge.ambiguous) R.string.graph_multiple else R.string.graph_unknown),
                        style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                    Text(edge.target.toString(), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

@Composable
private fun Relation.label() = when (this) {
    Relation.CONTAINS -> stringResource(R.string.graph_contains)
    Relation.COMPONENT -> stringResource(R.string.graph_component)
    Relation.ATTRIBUTE -> stringResource(R.string.graph_attribute)
    Relation.ALIAS -> stringResource(R.string.graph_alias)
    Relation.FILE -> stringResource(R.string.graph_file)
    Relation.CALL -> stringResource(R.string.graph_call)
    Relation.READ -> stringResource(R.string.graph_read)
    Relation.WRITE -> stringResource(R.string.graph_write)
    Relation.JNI -> "JNI"
    Relation.NEEDED -> stringResource(R.string.graph_needed)
}
