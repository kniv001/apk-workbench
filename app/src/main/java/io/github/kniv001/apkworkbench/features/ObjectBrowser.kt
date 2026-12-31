package io.github.kniv001.apkworkbench.features

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.listSaver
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

private const val JOINED_SEGMENTS = -1
private data class GraphVisit(val key: String, val window: Int, val tab: Int = 0, val resource: String = "")

private val visitsSaver = listSaver<List<GraphVisit>, Any>(
    save = { trail -> trail.flatMap { listOf(it.key, it.window, it.tab, it.resource) } },
    restore = { items -> items.chunked(4).map { GraphVisit(it[0] as String, it[1] as Int, it[2] as Int, it[3] as String) } },
)

@Composable
internal fun ObjectBrowser(
    ws: ReadWorkspace, index: ProjectIndex, initial: String?, onBack: () -> Unit,
    canCite: (IndexRef) -> Boolean, cite: (IndexRef) -> Unit, open: (IndexRef) -> Unit, initialPath: String? = null, initialAddress: String? = null,
) = key(index, initial) {
    var graph by remember { mutableStateOf<ProjectGraph?>(null) }
    var failed by remember { mutableStateOf(false) }
    var expanded by rememberSaveable { mutableStateOf(listOfNotNull(initialPath)) }
    var window by rememberSaveable { mutableIntStateOf(0) }
    var history by rememberSaveable(stateSaver = visitsSaver) {
        mutableStateOf(listOfNotNull(initial?.let { GraphVisit(it, 0) }))
    }
    val visit = history.lastOrNull()
    val across = visit != null && (visit.tab >= 2 || visit.window == JOINED_SEGMENTS)
    val segment = if (across) JOINED_SEGMENTS else visit?.window ?: window
    val anchor = if (across) "" else visit?.resource.orEmpty()
    // Keep the requested root in budget even when the user came from a very late segment.
    val seed = if (across) history.firstOrNull { it.tab >= 2 }?.let { index.objectKey(it.key) } else null
    LaunchedEffect(index, ws, expanded, segment, anchor, seed) {
        failed = false
        graph = null
        try {
            graph = withContext(Dispatchers.IO) {
                val reader = ProjectGraphReader(ws, index, { !isActive }, expanded = expanded.toSet(),
                    focus = seed?.name?.toString() ?: initialAddress, priority = setOfNotNull(seed?.path, initialPath))
                if (across) reader.readAcross() else reader.read(segment, anchor)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            failed = true
        }
    }
    val snapshot = graph?.takeIf { (it.segments > 0) == across && (across || segment == it.window) }
    val back: () -> Unit = { if (history.isEmpty()) onBack() else history = history.dropLast(1) }
    BackHandler(onBack = back)
    val target = visit?.key
    val selected = remember(snapshot, target) {
        if (snapshot == null || target == null) null else snapshot.byReference(index, target)
    }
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
                TextButton(onClick = { open(if (selected.key.name.local.substringBefore('/') in setOf("resource", "variant")) ref else selected.origin) }, modifier = Modifier.testTag("graphOrigin")) {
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
        fun follow(obj: ProjectObject) {
            val key = index.objectRef(obj).key
            val seen = history.indexOfFirst { it.key == key }
            history = if (seen >= 0) history.take(seen + 1) else history.takeLast(15) + GraphVisit(key, segment)
        }
        var visible by rememberSaveable(window, query, changes) { mutableIntStateOf(32) }
        LaunchedEffect(query, changes, window) { list.scrollToItem(0) }
        when {
            failed -> Text(stringResource(R.string.graph_error), Modifier.padding(18.dp))
            snapshot == null -> {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                if (across) Text(stringResource(R.string.walk_busy), Modifier.padding(18.dp))
            }
            selected != null && visit != null -> key(target, segment) {
                ObjectDetail(snapshot, selected, ::follow, visit.tab,
                    switchTab = { history = history.dropLast(1) + visit.copy(tab = it) },
                    scan = {
                        val id = selected.key.name.local.removePrefix("resource/").takeIf { it.startsWith("0x") }
                        history = history.dropLast(1) + visit.copy(window = it, resource = id.orEmpty())
                    },
                    load = { expanded = (expanded + selected.key.path).distinct() })
            }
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
                GraphWindows(snapshot) { window = it }
                val results = remember(snapshot, query, changes) { snapshot.search(query, changes) }
                LazyColumn(Modifier.fillMaxSize().testTag("graphRows"), state = list, contentPadding = PaddingValues(vertical = 8.dp)) {
                    if (results.isEmpty()) item { Text(stringResource(R.string.graph_empty), Modifier.padding(18.dp)) }
                    items(minOf(visible, results.size)) { i -> ObjectRow(results[i], visit = ::follow) }
                    if (visible < results.size) item {
                        TextButton(onClick = { visible += 32 }, modifier = Modifier.fillMaxWidth().testTag("graphMore")) {
                            Text(stringResource(R.string.graph_next) + " · $visible / ${results.size}")
                        }
                    }
                    item { Text(stringResource(R.string.graph_more), Modifier.padding(18.dp),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
            }
        }
    }
}

@Composable
private fun GraphWindows(snapshot: ProjectGraph, scan: (Int) -> Unit) {
    val window = snapshot.window
    if (snapshot.more || window > 0) Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton(onClick = { scan(window - 1) }, enabled = window > 0, modifier = Modifier.testTag("graphPrevWindow")) {
            Text(stringResource(R.string.graph_previous))
        }
        Text(stringResource(R.string.graph_range, window + 1), style = MaterialTheme.typography.labelMedium)
        TextButton(onClick = { scan(window + 1) }, enabled = snapshot.more, modifier = Modifier.testTag("graphNextWindow")) {
            Text(stringResource(R.string.graph_window))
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
private fun ObjectDetail(
    graph: ProjectGraph, obj: ProjectObject, visit: (ProjectObject) -> Unit, tab: Int,
    switchTab: (Int) -> Unit, scan: (Int) -> Unit, load: () -> Unit,
) {
    val key = obj.key
    val out = graph.outgoing[key].orEmpty()
    val incoming = graph.incoming[key].orEmpty()
    val walk by key(graph, key, tab) {
        produceState<Traversal?>(null) {
            if (tab >= 2) value = withContext(Dispatchers.Default) {
                graph.traverse(key, tab == 3) { !isActive }
            }
        }
    }
    val steps = walk?.steps.orEmpty()
    var visible by rememberSaveable(tab, key) { mutableIntStateOf(24) }
    val total = when (tab) { 0 -> out.size; 1 -> incoming.size; else -> steps.size }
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
                    R.string.graph_impact to -1).forEachIndexed { i, (title, count) ->
                    TextButton(onClick = { switchTab(i) }, modifier = Modifier.weight(1f).testTag("graphTab:$i")) {
                        Text(stringResource(title) + if (count < 0) "" else " $count",
                            color = if (i == minOf(tab, 2)) selectionColor() else colors.onSurfaceVariant)
                    }
                }
            }
            if (graph.segments == 0 && key.name.local.substringBefore('/') in setOf("resource", "arsc")) GraphWindows(graph, scan)
            HorizontalDivider()
        }
        if (tab >= 2) item { WalkHeader(graph, walk, tab, switchTab) }
        items(minOf(visible, total)) { i ->
            val hop = if (tab >= 2) steps[i] else null
            val edge = when (tab) { 0 -> out[i]; 1 -> incoming[i]; else -> requireNotNull(hop).edge }
            val other = when {
                hop != null -> hop.key
                tab == 0 -> edge.to
                else -> edge.from
            }?.let(graph.nodes::getValue)
            val clue = if (hop == null) edge.relation.label() +
                if (edge.evidence.isBlank()) "" else " · " + edge.evidence
            else stringResource(R.string.walk_step, hop.depth, edge.relation.label()) +
                if (hop.depth > 1) " · " + stringResource(R.string.walk_via, graph.nodes.getValue(hop.via).label)
                else if (edge.evidence.isBlank()) "" else " · " + edge.evidence
            if (other != null) ObjectRow(other, clue, visit)
            else Column(Modifier.padding(horizontal = 18.dp, vertical = 10.dp)) {
                Text(clue + " · " + stringResource(if (edge.ambiguous) R.string.graph_multiple else R.string.graph_unknown),
                    style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                Text(edge.target.toString(), style = MaterialTheme.typography.bodyMedium)
            }
        }
        if (visible < total) item {
            TextButton(onClick = { visible += 24 }, modifier = Modifier.fillMaxWidth().testTag("graphMore")) {
                Text(stringResource(R.string.graph_next) + " · $visible / $total")
            }
        }
    }
}

@Composable
private fun WalkHeader(graph: ProjectGraph, walk: Traversal?, tab: Int, switchTab: (Int) -> Unit) {
    Column(Modifier.padding(horizontal = 18.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            FilterChip(tab == 2, { switchTab(2) }, { Text(stringResource(R.string.walk_reverse)) },
                Modifier.testTag("walkReverse"))
            FilterChip(tab == 3, { switchTab(3) }, { Text(stringResource(R.string.walk_forward)) },
                Modifier.testTag("walkForward"))
        }
        if (walk == null) LinearProgressIndicator(Modifier.fillMaxWidth()) else {
            Text(stringResource(R.string.walk_stats, walk.direct, walk.indirect, walk.depth),
                Modifier.testTag("walkStats"), style = MaterialTheme.typography.titleSmall, color = selectionColor())
            Text(stringResource(R.string.walk_scope, graph.segments, graph.deferred.size, graph.unresolved, graph.ambiguous),
                style = MaterialTheme.typography.bodySmall)
            if (graph.truncated) Text(stringResource(R.string.walk_limit), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error)
            Text(stringResource(R.string.walk_hint), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun Relation.label() = when (this) {
    Relation.VARIANT -> stringResource(R.string.graph_variant)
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
