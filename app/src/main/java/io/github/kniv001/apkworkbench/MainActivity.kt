package io.github.kniv001.apkworkbench

import androidx.activity.result.contract.ActivityResultContract
import androidx.core.content.IntentCompat
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.storage.StorageManager
import android.provider.DocumentsContract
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
import io.github.kniv001.apkworkbench.features.LocalJni
import io.github.kniv001.apkworkbench.features.LocalSmali
import io.github.kniv001.apkworkbench.features.LocalDexLinks
import io.github.kniv001.apkworkbench.features.DexLinks
import io.github.kniv001.apkworkbench.features.jniNavigation
import io.github.kniv001.apkworkbench.features.EditsScreen
import io.github.kniv001.apkworkbench.features.LocalFileDraft
import io.github.kniv001.apkworkbench.features.LocalEditHost
import io.github.kniv001.apkworkbench.features.EditError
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
import io.github.kniv001.apkworkbench.data.APK_KEY
import io.github.kniv001.apkworkbench.features.OpenWithDialog
import io.github.kniv001.apkworkbench.features.ProjectHome
import io.github.kniv001.apkworkbench.features.ProjectsModel
import io.github.kniv001.apkworkbench.features.WorkspaceScreen

/** The system still grants just the document the user selects. Only the initial location changes. */
private class PickApk : ActivityResultContract<Boolean, Uri?>() {
    private val document = ActivityResultContracts.OpenDocument()
    override fun parseResult(resultCode: Int, intent: Intent?) = document.parseResult(resultCode, intent)

    override fun createIntent(context: Context, input: Boolean): Intent {
        val intent = document.createIntent(context, arrayOf("*/*"))
        if (input && Build.VERSION.SDK_INT >= 29) {
            val volume = context.getSystemService(StorageManager::class.java).primaryStorageVolume
            val root = IntentCompat.getParcelableExtra(volume.createOpenDocumentTreeIntent(),
                DocumentsContract.EXTRA_INITIAL_URI, Uri::class.java)
            if (root != null) intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, root)
        }
        return intent
    }
}

class MainActivity : ComponentActivity() {
    private val projects by viewModels<ProjectsModel>()

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) projects.smali.pause()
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
    val apkContract = remember { PickApk() }
    val apkPicker = rememberLauncherForActivityResult(apkContract) { uri ->
        if (uri != null) model.open(APK_KEY + uri, grant = true)
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) model.open(uri.toString(), grant = true)
    }

    Box(Modifier.safeDrawingPadding().fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val workspace = state.workspace
        if (workspace == null) {
            ProjectHome(
                recent = state.recent,
                onPick = { picker.launch(null) },
                onApk = { apkPicker.launch(false) },
                onSample = { model.open(SAMPLE) },
                onDetails = { showDetails = true },
                onOpen = { model.open(it.sourceKey) },
                onForget = model::forget,
            )
        } else {
            key(workspace.snapshot.id) {
                val initial = requireNotNull(state.index)
                val overlay by model.overlays.collectAsState()
                val index = remember(initial, overlay) {
                    val latest = overlay
                    if (latest != null && latest.scope == initial.overlay.scope && latest.head.epoch > initial.overlay.head.epoch)
                        ProjectIndex(workspace.snapshot, overlay = latest)
                    else initial
                }
                val chat by model.chat.state.collectAsState()
                val book = chat.conversation?.takeIf { it.project == workspace.project.id }
                val pages = rememberSaveableStateHolder()
                var page by rememberSaveable { mutableStateOf("chat") }
                var graphPath by rememberSaveable { mutableStateOf<String?>(null) }
                var graphAddress by rememberSaveable { mutableStateOf<String?>(null) }
                var graphKey by rememberSaveable { mutableStateOf<String?>(null) }
                var reveal by rememberSaveable { mutableStateOf<String?>(null) }
                var scope by rememberSaveable { mutableStateOf<Area?>(null) }
                var showAll by rememberSaveable { mutableStateOf(false) }
                val area = if (showAll) null else scope
                fun locate(ref: IndexRef) {
                    if (index.accepts(ref)) {
                        if (ref.address != null) {
                            graphAddress = ref.address
                            graphPath = ref.path
                            graphKey = ref.key
                            page = "graph"
                            return
                        }
                        if (ref.path != null && io.github.kniv001.apkworkbench.core.elf.soPath(ref.path)) {
                            scope = null
                            showAll = true
                            page = "files"
                            model.select(index.related(ref).single(), null, target = ref.takeIf { it.soSymbol != null })
                            return
                        }
                        if (ref.dexClass != null) {
                            scope = null
                            showAll = true
                            page = "files"
                            model.select(index.related(ref).single(), io.github.kniv001.apkworkbench.features.Viewer.DEX, ref.dexClass,
                                ref.takeIf { it.dexMethod != null || it.dexMember != null })
                            return
                        }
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
                val jni = jniNavigation(workspace, index, state.view?.target?.takeIf { it.dexMember == null && it.address == null }, ::locate,
                    canCite = { refs -> book != null && (book.references + refs).distinct().size <= MAX_LINKS },
                    cite = { refs ->
                        if (book != null) {
                            model.chat.referenceJni(book.selected, refs)
                            page = "chat"
                        }
                    },
                    fail = { model.windowFailed(workspace, it) },
                )
                val editHost = remember(workspace) { model.editHost(workspace) }
                EditError(editHost)
                pages.SaveableStateProvider(page) {
                    when (page) {
                        "edits" -> EditsScreen(editHost) { page = "files" }
                        "graph" -> io.github.kniv001.apkworkbench.features.ObjectBrowser(
                            workspace, index, graphKey, initialPath = graphPath, initialAddress = graphAddress, onBack = { page = "tree" },
                            canCite = ::canCite, cite = ::cite,
                            open = { origin ->
                                scope = null
                                showAll = true
                                page = "files"
                                model.select(index.related(origin).single(), null, origin.dexClass,
                                    origin.takeIf { it.dexMember != null || it.soSymbol != null || it.address != null })
                            },
                        )
                        "tree" -> StructureScreen(
                            index, reveal, onRevealed = { reveal = null }, onBack = { page = "chat" },
                            onFiles = { group, entry ->
                                scope = group
                                showAll = false
                                model.showFiles()
                                page = "files"
                                if (entry != null) model.select(entry, null)
                            },
                            canCite = ::canCite, onReference = ::cite, jni = jni,
                            onGraph = { graphAddress = null; graphPath = null; graphKey = null; page = "graph" },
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
                                CompositionLocalProvider(
                                    io.github.kniv001.apkworkbench.features.LocalResourceAddress provides
                                        state.view?.target?.takeIf(index::accepts)?.address,
                                    LocalSmali provides model.smali,
                                    LocalDexLinks provides DexLinks(index, state.view?.target, ::canCite, ::cite),
                                    LocalFileDraft provides { page = "edits" }, LocalEditHost provides editHost, LocalJni provides jni,
                                ) {
                                    WorkspaceScreen(
                                        workspace, listing, state.view, area?.name,
                                        canCite = { entry, owner -> canCite(index.file(entry.ref.path).copy(dexClass = owner)) },
                                        onCite = { entry, owner -> cite(index.file(entry.ref.path).copy(dexClass = owner)) },
                                        onLocate = { locate(index.file(it.ref.path)) },
                                        onSelect = { entry, viewer -> model.select(entry, viewer) }, onClose = { page = "tree" },
                                        onFiles = model::showFiles, onChoose = model::choose,
                                        onFailure = { model.windowFailed(workspace, it) },
                                        onRefresh = { model.open(workspace.project.sourceKey) },
                                    )
                                }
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
            path = request.entry.ref.path, apk = request.entry.ref.snapshot.sourceKey.startsWith(APK_KEY),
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
            Problem.APK_DIRECTORY -> R.string.apk_directory
            Problem.NOT_APK -> R.string.not_apk
            Problem.APK_DUPLICATE -> R.string.apk_duplicate
            Problem.APK_ENTRY -> R.string.apk_entry
            Problem.APK_METHOD -> R.string.apk_method
            Problem.APK_PREFIX -> R.string.apk_prefix
        }
        AlertDialog(
            onDismissRequest = model::dismissProblem,
            title = { Text(state.problemSource ?: stringResource(R.string.problem_title), maxLines = 2) },
            text = { Text(stringResource(message)) },
            confirmButton = {
                if (state.retryApk) {
                    TextButton(onClick = {
                        model.dismissProblem()
                        apkPicker.launch(true)
                    }) { Text(stringResource(R.string.choose_apk)) }
                } else {
                    TextButton(onClick = model::dismissProblem) { Text(stringResource(R.string.close)) }
                }
            },
            dismissButton = {
                if (state.retryApk) TextButton(onClick = model::dismissProblem) { Text(stringResource(R.string.close)) }
            },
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
