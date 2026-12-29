package io.github.kniv001.apkworkbench.features

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.kniv001.apkworkbench.R
import io.github.kniv001.apkworkbench.core.workspace.*

/** A virtual directory. Source paths are always relative and never start with '/'. */
private const val ALL = "/"

private class Listing(snapshot: Snapshot, path: String) {
    val folders = if (path == ALL) emptyList() else snapshot.directories.filter { it.parent() == path }
    val files = if (path == ALL) snapshot.entries else snapshot.entries.filter { it.ref.path.parent() == path }
}

private fun String.parent() = substringBeforeLast('/', "")
private fun String.leaf() = substringAfterLast('/')

@Composable
internal fun ProjectFiles(
    workspace: ReadWorkspace,
    snapshot: Snapshot,
    selectedFile: String?,
    onClose: () -> Unit,
    onRefresh: () -> Unit,
    onSelect: (Entry) -> Unit,
    onOpenWith: (Entry) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val project = workspace.project
    val revision = snapshot.id.revision
    val paths = listOf(rememberSaveable { mutableStateOf("") }, rememberSaveable { mutableStateOf(ALL) })
    var active by rememberSaveable { mutableIntStateOf(0) }
    var swapped by rememberSaveable { mutableStateOf(false) }
    val current = paths[active].value
    val listing = remember(snapshot, current) { Listing(snapshot, current) }
    val all = stringResource(if (snapshot === workspace.snapshot) R.string.all_files else R.string.group_files)
    fun up() { paths[active].value = current.parent() }
    BackHandler(enabled = current.isNotEmpty()) { up() }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.heightIn(min = 60.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) {
                Icon(painterResource(R.drawable.ic_back), stringResource(R.string.structure_back))
            }
            Column(Modifier.weight(1f)) {
                val title = when (current) {
                    ALL -> all
                    "" -> project.name + "/"
                    else -> project.name + "/" + current + "/"
                }
                Text(title, Modifier.testTag("projectName"), maxLines = 1, overflow = TextOverflow.StartEllipsis,
                    style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    if (current == ALL) stringResource(R.string.files, listing.files.size)
                    else stringResource(R.string.folder_count, listing.folders.size, listing.files.size),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                )
            }
            IconButton(onClick = onRefresh) {
                Icon(painterResource(R.drawable.ic_refresh), stringResource(R.string.refresh), Modifier.size(21.dp))
            }
        }
        if (project.lastRevision != null && project.lastRevision != revision) {
            Text(stringResource(R.string.change_note), Modifier.padding(10.dp), style = MaterialTheme.typography.bodySmall)
        }
        HorizontalDivider()
        Row(Modifier.weight(1f)) {
            for (slot in 0..1) {
                if (slot == 1) VerticalDivider()
                val id = if (swapped) 1 - slot else slot
                key(id) {
                    val path = paths[id].value
                    BrowserPane(
                        modifier = Modifier.weight(1f), id = id, active = active == id,
                        path = path, listing = remember(snapshot, path) { Listing(snapshot, path) },
                        allLabel = all, selectedFile = selectedFile, activate = { active = id },
                        navigate = { active = id; paths[id].value = it },
                        onSelect = { active = id; onSelect(it) }, onOpenWith = { active = id; onOpenWith(it) },
                    )
                }
            }
        }
        HorizontalDivider()
        Row(Modifier.fillMaxWidth().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(R.drawable.ic_lock), stringResource(R.string.read_only), Modifier.size(14.dp), colors.onSurfaceVariant)
            Spacer(Modifier.width(6.dp))
            Text(
                if (snapshot.indexed) stringResource(R.string.indexed) else stringResource(R.string.snapshot, revision.take(8)),
                Modifier.testTag("snapshot").weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
            )
            IconButton(onClick = { paths[active].value = if (current == ALL) "" else ALL }) {
                val flat = current == ALL
                Icon(painterResource(if (flat) R.drawable.ic_folder else R.drawable.ic_list),
                    if (flat) stringResource(R.string.project_root) else all, Modifier.size(21.dp))
            }
            IconButton(onClick = { swapped = !swapped }, modifier = Modifier.testTag("swapPanes")) {
                Icon(painterResource(R.drawable.ic_swap), stringResource(R.string.swap_panes), Modifier.size(21.dp))
            }
            IconButton(onClick = ::up, enabled = current.isNotEmpty(), modifier = Modifier.testTag("goUp")) {
                Icon(painterResource(R.drawable.ic_up), stringResource(R.string.go_up), Modifier.size(21.dp))
            }
        }
    }
}

@Composable
private fun BrowserPane(
    modifier: Modifier, id: Int, active: Boolean, path: String, listing: Listing, allLabel: String, selectedFile: String?,
    activate: () -> Unit, navigate: (String) -> Unit, onSelect: (Entry) -> Unit, onOpenWith: (Entry) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val focus by rememberUpdatedState(activate)
    val positions = rememberSaveableStateHolder()
    val all = path == ALL
    Column(
        modifier.fillMaxHeight().background(if (active) colors.surfaceContainerLow else colors.surface)
            .pointerInput(id) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    focus()
                }
            },
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 40.dp).testTag("pane:$id").semantics { selected = active }
                .clickable(onClick = activate).padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            val tone = if (active) selectionColor() else colors.onSurfaceVariant
            Icon(painterResource(if (all) R.drawable.ic_list else R.drawable.ic_folder), null, Modifier.size(16.dp), tone)
            Text(
                if (all) allLabel else "./$path",
                color = tone, style = MaterialTheme.typography.labelLarge,
                maxLines = 1, overflow = TextOverflow.StartEllipsis,
            )
        }
        HorizontalDivider(thickness = 1.dp, color = if (active) selectionColor() else colors.outlineVariant)
        positions.SaveableStateProvider(path) {
            key(path) {
                LazyColumn(Modifier.fillMaxSize().testTag("listing:$id"), state = rememberLazyListState()) {
                    if (path.isNotEmpty() && !all) {
                        item(key = "/up") {
                            FolderLine("..", Modifier.testTag("up:$id")) { navigate(path.parent()) }
                        }
                    }
                    items(listing.folders, key = { it }) { folder ->
                        FolderLine(folder.leaf(), Modifier.testTag("folder:$id:$folder")) { navigate(folder) }
                    }
                    items(listing.files, key = { it.ref.path }) { entry ->
                        val name = entry.ref.path
                        val tag = if (id == 1) "entry:$name" else "tree:$name"
                        val selected = selectedFile == name
                        FileMenuAnchor(
                            path = name, onClick = { onSelect(entry) }, onOpenWith = { onOpenWith(entry) },
                            modifier = Modifier.fillMaxWidth().testTag(tag)
                                .background(if (selected && active) selectionColor().copy(alpha = 0.12f) else Color.Transparent),
                        ) {
                            val info = if (all && name.parent().isNotEmpty()) " · " + name.parent() else ""
                            FileLine(name.leaf(), humanSize(entry.size) + info)
                        }
                    }
                    if (listing.folders.isEmpty() && listing.files.isEmpty()) {
                        item { Text(stringResource(R.string.empty_folder), Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall) }
                    }
                }
            }
        }
    }
}

@Composable
private fun FolderLine(title: String, modifier: Modifier, open: () -> Unit) {
    Box(modifier.fillMaxWidth().clickable(onClick = open)) { FileLine(title, null) }
}

@Composable
private fun FileLine(name: String, detail: String?) {
    val colors = MaterialTheme.colorScheme
    val folder = detail == null
    val tone = when {
        folder -> colors.onSurfaceVariant
        FileOpening.hasDefault(name) -> selectionColor()
        else -> colors.tertiary
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 50.dp).padding(horizontal = 7.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Surface(shape = RoundedCornerShape(6.dp), color = tone.copy(alpha = 0.12f)) {
            Icon(
                painterResource(if (folder) R.drawable.ic_folder else R.drawable.ic_file), null,
                Modifier.size(30.dp).padding(6.dp), tint = tone,
            )
        }
        Column(Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (detail != null) Text(detail, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
