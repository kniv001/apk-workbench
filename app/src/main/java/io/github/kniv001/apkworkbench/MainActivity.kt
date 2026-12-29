package io.github.kniv001.apkworkbench

import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.platform.testTag
import io.github.kniv001.apkworkbench.core.objects.*
import io.github.kniv001.apkworkbench.features.ChatScreen
import io.github.kniv001.apkworkbench.features.StructureScreen
import io.github.kniv001.apkworkbench.features.label
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.kniv001.apkworkbench.core.workspace.Limits
import io.github.kniv001.apkworkbench.core.workspace.Problem
import kotlinx.coroutines.delay
import io.github.kniv001.apkworkbench.data.SAMPLE
import io.github.kniv001.apkworkbench.features.OpenWithDialog
import io.github.kniv001.apkworkbench.features.ProjectHome
import io.github.kniv001.apkworkbench.features.ProjectsModel
import io.github.kniv001.apkworkbench.features.WorkspaceScreen

class MainActivity : ComponentActivity() {
    private val projects by viewModels<ProjectsModel>()

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        projects.state.value.workspace?.trim()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val colors = if (isSystemInDarkTheme()) {
                darkColorScheme(
                    primary = Color(0xFFF4F4F4), onPrimary = Color(0xFF151515),
                    surface = Color(0xFF181818), onSurface = Color(0xFFF1F1F1),
                    onSurfaceVariant = Color(0xFFADADAD), surfaceContainer = Color(0xFF242424),
                    surfaceContainerHigh = Color(0xFF303030), outlineVariant = Color(0xFF363636),
                    surfaceContainerLow = Color(0xFF202020),
                )
            } else {
                lightColorScheme(
                    primary = Color(0xFF171717), onPrimary = Color.White,
                    surface = Color.White, onSurface = Color(0xFF171717),
                    onSurfaceVariant = Color(0xFF686868), surfaceContainer = Color(0xFFF2F2F2),
                    surfaceContainerHigh = Color(0xFFE9E9E9), outlineVariant = Color(0xFFE4E4E4),
                    surfaceContainerLow = Color(0xFFFAFAFA),
                )
            }
            MaterialTheme(colorScheme = colors) {
                Surface(Modifier.fillMaxSize()) { Workbench(projects) }
            }
        }
    }
}

@Composable
private fun Workbench(model: ProjectsModel) {
    val state by model.state.collectAsState()
    var showDetails by rememberSaveable { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) model.open(uri.toString(), grant = true)
    }

    Box(Modifier.safeDrawingPadding().fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val workspace = state.workspace
        if (workspace == null) {
            ProjectHome(
                recent = state.recent,
                onPick = { picker.launch(null) },
                onSample = { model.open(SAMPLE) },
                onDetails = { showDetails = true },
                onOpen = { model.open(it.sourceKey) },
                onForget = model::forget,
            )
        } else {
            key(workspace.snapshot.id) {
                val index = remember { ProjectIndex(workspace.snapshot) }
                val chat by model.chat.state.collectAsState()
                val book = chat.conversation?.takeIf { it.project == workspace.project.id }
                val pages = rememberSaveableStateHolder()
                var page by rememberSaveable { mutableStateOf("chat") }
                var reveal by rememberSaveable { mutableStateOf<String?>(null) }
                var scope by rememberSaveable { mutableStateOf<Area?>(null) }
                var showAll by rememberSaveable { mutableStateOf(false) }
                val area = if (showAll) null else scope
                fun locate(ref: IndexRef) {
                    if (index.accepts(ref)) {
                        reveal = ref.key
                        page = "tree"
                    }
                }
                fun canCite(ref: IndexRef) = book != null && index.accepts(ref) &&
                    (ref in book.references || book.references.size < MAX_LINKS)
                fun cite(ref: IndexRef) {
                    if (book != null && canCite(ref)) {
                        model.chat.reference(book.selected, ref)
                        page = "chat"
                    }
                }
                pages.SaveableStateProvider(page) {
                    when (page) {
                        "tree" -> StructureScreen(
                            index, reveal, onRevealed = { reveal = null }, onBack = { page = "chat" },
                            onFiles = { group, entry ->
                                scope = group
                                showAll = false
                                model.showFiles()
                                page = "files"
                                if (entry != null) model.select(entry, null)
                            },
                            canCite = ::canCite, onReference = ::cite,
                        )
                        "files" -> Column(Modifier.fillMaxSize()) {
                            val listing = remember(area) { index.listing(area) }
                            val group = scope
                            if (group != null && state.view?.inDetail != true) {
                                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    Text(area?.label() ?: stringResource(R.string.all_files),
                                        Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                                    TextButton(onClick = { showAll = !showAll },
                                        modifier = Modifier.testTag("switchScope")) {
                                        Text(stringResource(if (showAll) R.string.back_scope else R.string.full_project))
                                    }
                                }
                            }
                            Box(Modifier.weight(1f)) {
                                WorkspaceScreen(
                                    workspace, listing, state.view, area?.name,
                                    canCite = { canCite(index.file(it.ref.path)) },
                                    onCite = { cite(index.file(it.ref.path)) },
                                    onLocate = { locate(index.file(it.ref.path)) },
                                    onSelect = model::select, onClose = { page = "tree" },
                                    onFiles = model::showFiles, onChoose = model::choose,
                                    onFailure = { model.windowFailed(workspace, it) },
                                    onRefresh = { model.open(workspace.project.sourceKey) },
                                )
                            }
                        }
                        else -> ChatScreen(workspace, model.chat, onClose = model::close,
                            onStructure = { page = "tree" }, index = index, onLocate = ::locate)
                    }
                }
            }
        }
    }

    state.request?.let { request ->
        OpenWithDialog(
            path = request.entry.ref.path,
            onDismiss = { model.choose(null) },
            onSelect = { viewer -> model.select(request.entry, viewer) },
        )
    }

    // Avoid flashing a modal for a quick file switch.
    var showLoading by remember { mutableStateOf(false) }
    LaunchedEffect(state.busy) {
        if (state.busy) delay(300)
        showLoading = state.busy
    }
    if (state.busy) BackHandler(onBack = model::cancel)
    if (state.busy && showLoading) {
        AlertDialog(
            onDismissRequest = model::cancel,
            text = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(16.dp))
                    Text(stringResource(R.string.loading))
                }
            },
            confirmButton = { TextButton(onClick = model::cancel) { Text(stringResource(R.string.cancel)) } },
        )
    }
    state.problem?.let { problem ->
        val message = when (problem) {
            Problem.CLOSED -> R.string.closed
            Problem.REVOKED -> R.string.revoked
            Problem.CHANGED -> R.string.changed
            Problem.LIMIT -> R.string.limit
            Problem.RANGE -> R.string.bad_range
            Problem.CANCELLED -> R.string.cancelled
            Problem.UNSAFE -> R.string.unsafe
            Problem.UNAVAILABLE -> R.string.unavailable
            Problem.NOT_SEEKABLE -> R.string.not_seekable
            Problem.STORAGE -> R.string.storage
        }
        AlertDialog(
            onDismissRequest = model::dismissProblem,
            title = { Text(stringResource(R.string.problem_title)) },
            text = { Text(stringResource(message)) },
            confirmButton = { TextButton(onClick = model::dismissProblem) { Text(stringResource(R.string.close)) } },
        )
    }

    if (showDetails) {
        AlertDialog(
            onDismissRequest = { showDetails = false },
            title = { Text(stringResource(R.string.build_details)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        stringResource(
                            R.string.build_summary, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE,
                            BuildConfig.APPLICATION_ID, Build.VERSION.SDK_INT,
                        ),
                    )
                    HorizontalDivider()
                    Text(stringResource(R.string.intro))
                    val limits = Limits()
                    Text(
                        stringResource(
                            R.string.bounds, limits.maxEntries,
                            limits.maxDepth,
                        ) + "\n" + stringResource(R.string.window_note),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showDetails = false }) {
                    Text(stringResource(R.string.close))
                }
            },
        )
    }
}
