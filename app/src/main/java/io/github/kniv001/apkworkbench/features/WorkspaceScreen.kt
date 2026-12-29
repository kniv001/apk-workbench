package io.github.kniv001.apkworkbench.features

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.kniv001.apkworkbench.R
import io.github.kniv001.apkworkbench.core.workspace.Entry
import io.github.kniv001.apkworkbench.core.workspace.ReadWorkspace
import io.github.kniv001.apkworkbench.core.workspace.Problem
import io.github.kniv001.apkworkbench.core.workspace.Snapshot

@Composable
internal fun WorkspaceScreen(
    workspace: ReadWorkspace,
    snapshot: Snapshot,
    view: FileView?,
    filterKey: String?,
    canCite: (Entry) -> Boolean,
    onCite: (Entry) -> Unit,
    onLocate: (Entry) -> Unit,
    onSelect: (Entry, Viewer?) -> Unit,
    onFailure: (Problem) -> Unit,
    onClose: () -> Unit,
    onRefresh: () -> Unit,
    onFiles: () -> Unit,
    onChoose: (OpenRequest) -> Unit,
) {
    val selected = view?.entry?.takeIf { it in snapshot.entries }
    val project = workspace.project
    val colors = MaterialTheme.colorScheme
    val revision = snapshot.id.revision
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
        val wide = maxWidth / scale >= 720.dp
        val stride = when {
            maxWidth / scale >= 1000.dp -> 16
            maxWidth / scale >= 300.dp -> 8
            else -> 4
        }
        val sidebarWidth = (maxWidth * 0.31f).coerceIn(256.dp, 348.dp)
        // A scroll must not reset the file-specific comparison.
        var comparing by rememberSaveable(selected?.ref, view?.viewer) { mutableStateOf(false) }
        var showFiles by rememberSaveable(selected?.ref, view?.viewer) { mutableStateOf(false) }
        // The phone file list belongs to the workspace, not the selected file.
        var quickOpen by rememberSaveable(snapshot.id, filterKey) { mutableStateOf(false) }
        val quickScroll = rememberLazyListState()
        val fileScroll = rememberLazyListState()
        val views = key(snapshot.id) { rememberSaveableStateHolder() }
        val openFile: (Entry) -> Unit = { onSelect(it, null) }
        val showOpenWith: (Entry) -> Unit = { onChoose(OpenRequest(it)) }
        val showingFile = !wide && selected != null && view.inDetail
        val collapsed = wide && comparing && !showFiles
        val panelWidth by animateDpAsState(if (collapsed) 56.dp else sidebarWidth, label = "Files")
        val setComparison: (Boolean) -> Unit = {
            comparing = it
            showFiles = false
        }
        val back: () -> Unit = {
            when {
                showingFile && quickOpen -> quickOpen = false
                comparing -> setComparison(false)
                showingFile -> onFiles()
                else -> onClose()
            }
        }
        BackHandler(onBack = back)
        Row(Modifier.fillMaxSize()) {
            if (!wide && !showingFile) {
                // Filters have independent directory histories. A file keeps its position across them.
                views.SaveableStateProvider("/browser:$filterKey") {
                    ProjectFiles(workspace, snapshot, selected?.ref?.path, onClose, onRefresh, openFile, showOpenWith)
                }
            } else if (wide) {
                val split = selected != null
                val width = if (split) Modifier.width(panelWidth) else Modifier.fillMaxWidth()
                if (collapsed) {
                    FileRail(width, onExpand = { showFiles = true }, onRefresh = onRefresh)
                } else {
                    Column(width.fillMaxHeight().padding(horizontal = 10.dp)) {
                        Row(Modifier.heightIn(min = 60.dp), verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = back) {
                                val label = if (comparing) R.string.close_compare else R.string.structure_back
                                Icon(painterResource(R.drawable.ic_back), stringResource(label))
                            }
                            Text(
                                project.name, Modifier.testTag("projectName").weight(1f),
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                            )
                            IconButton(onClick = onRefresh) {
                                Icon(painterResource(R.drawable.ic_refresh), stringResource(R.string.refresh), Modifier.size(21.dp))
                            }
                        }
                        if (project.lastRevision != null && project.lastRevision != revision) {
                            Text(
                                stringResource(R.string.change_note), Modifier.padding(10.dp),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        Box(Modifier.weight(1f)) {
                            Files(
                                snapshot, selected?.ref?.path, fileScroll,
                                onCollapse = if (comparing) ({ showFiles = false }) else null,
                                onSelect = openFile, onOpenWith = showOpenWith,
                            )
                        }
                        Row(
                            Modifier.padding(horizontal = 10.dp).heightIn(min = 52.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(painterResource(R.drawable.ic_lock), null, Modifier.size(15.dp), colors.onSurfaceVariant)
                            Text(
                                stringResource(R.string.read_only), color = colors.onSurfaceVariant,
                                style = MaterialTheme.typography.labelMedium,
                            )
                            Spacer(Modifier.weight(1f))
                            Text(
                                if (snapshot.indexed) stringResource(R.string.indexed) else stringResource(R.string.snapshot, revision.take(12)),
                                Modifier.testTag("snapshot"),
                                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                    }
                }
                if (split) VerticalDivider()
            }
            if (selected != null && (wide || showingFile)) {
                views.SaveableStateProvider(selected.ref.path) {
                    FilePreview(
                        workspace, selected, view.viewer, stride, comparing, setComparison,
                        canCite = canCite(selected), onCite = { onCite(selected) }, onLocate = { onLocate(selected) },
                        onBack = if (wide) null else back,
                        onFailure = onFailure,
                        onOpenWith = { showOpenWith(selected) },
                        quickFilesOpen = !wide && quickOpen,
                        onToggleFiles = {
                            if (!quickOpen) {
                                val index = snapshot.entries.indexOf(selected)
                                if (quickScroll.layoutInfo.visibleItemsInfo.none { it.index == index }) {
                                    quickScroll.requestScrollToItem((index - 2).coerceAtLeast(0))
                                }
                            }
                            quickOpen = !quickOpen
                        },
                        quickFiles = {
                            QuickFiles(snapshot.entries, selected, quickScroll, openFile, showOpenWith)
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun FileRail(modifier: Modifier, onExpand: () -> Unit, onRefresh: () -> Unit) {
    Column(
        modifier.fillMaxHeight().padding(vertical = 6.dp).testTag("fileRail"),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        IconButton(onClick = onExpand) {
            Icon(painterResource(R.drawable.ic_panel), stringResource(R.string.show_files))
        }
        IconButton(onClick = onRefresh) {
            Icon(painterResource(R.drawable.ic_refresh), stringResource(R.string.refresh), Modifier.size(21.dp))
        }
        Spacer(Modifier.weight(1f))
        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
            Icon(
                painterResource(R.drawable.ic_lock), stringResource(R.string.read_only),
                Modifier.size(18.dp), MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun Files(
    snapshot: Snapshot,
    selected: String?,
    scroll: LazyListState,
    onCollapse: (() -> Unit)?,
    onSelect: (Entry) -> Unit,
    onOpenWith: (Entry) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.files, snapshot.entries.size), Modifier.weight(1f).padding(10.dp),
                style = MaterialTheme.typography.titleSmall, color = colors.onSurfaceVariant,
            )
            if (onCollapse != null) {
                IconButton(onClick = onCollapse) {
                    Icon(painterResource(R.drawable.ic_panel), stringResource(R.string.hide_files))
                }
            }
        }
        if (snapshot.entries.isEmpty()) {
            Text(stringResource(R.string.empty_folder), Modifier.padding(10.dp))
        }
        LazyColumn(state = scroll, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            items(snapshot.entries, key = { it.ref.path }) { entry ->
                val path = entry.ref.path
                val active = path == selected
                FileMenuAnchor(
                    path = path, onClick = { onSelect(entry) }, onOpenWith = { onOpenWith(entry) },
                    modifier = Modifier.testTag("entry:$path").clip(RoundedCornerShape(12.dp))
                        .background(if (active) colors.surfaceContainerHigh else colors.surface),
                ) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(painterResource(R.drawable.ic_file), null, Modifier.size(20.dp), if (active) colors.primary else colors.onSurfaceVariant)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                path.substringAfterLast('/'), maxLines = 1, overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium,
                            )
                            Text(
                                path.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it  ·  " } + "${entry.size} B",
                                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}
