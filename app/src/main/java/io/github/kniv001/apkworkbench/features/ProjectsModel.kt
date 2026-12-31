package io.github.kniv001.apkworkbench.features

import android.app.Application
import android.util.Log
import io.github.kniv001.apkworkbench.ai.DemoModel
import io.github.kniv001.apkworkbench.ai.GoProvider
import io.github.kniv001.apkworkbench.data.GoKeyStore
import io.github.kniv001.apkworkbench.data.EditDatabase
import io.github.kniv001.apkworkbench.data.SessionDatabase
import io.github.kniv001.apkworkbench.data.SmaliStore
import io.github.kniv001.apkworkbench.data.SmaliTasks
import io.github.kniv001.apkworkbench.BuildConfig
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.core.workspace.Entry
import io.github.kniv001.apkworkbench.core.workspace.Problem
import io.github.kniv001.apkworkbench.core.workspace.ReadWorkspace
import io.github.kniv001.apkworkbench.core.workspace.WorkspaceException
import io.github.kniv001.apkworkbench.data.ProjectStore
import io.github.kniv001.apkworkbench.data.ApkOpenFailure
import io.github.kniv001.apkworkbench.data.APK_KEY
import io.github.kniv001.apkworkbench.core.objects.ProjectIndex
import io.github.kniv001.apkworkbench.core.apk.ApkSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class WorkbenchState(
    val recent: List<Project> = emptyList(),
    val workspace: ReadWorkspace? = null,
    val view: FileView? = null,
    val request: OpenRequest? = null,
    val busy: Boolean = false,
    val problem: Problem? = null,
    val problemSource: String? = null,
    val retryApk: Boolean = false,
    val index: ProjectIndex? = null,
)

private fun Problem.entryOnly() = this in setOf(
    Problem.APK_ENTRY, Problem.APK_METHOD, Problem.APK_PREFIX, Problem.NOT_SEEKABLE,
)

internal class ProjectsModel(application: Application) : AndroidViewModel(application) {
    private val store = ProjectStore(application)
    private val edits = EditDatabase(application)
    val overlays = edits.changes
    private val sections = SmaliStore(application)
    val smali = SmaliTasks(sections, viewModelScope)
    private val writes = Mutex()
    fun editHost(workspace: ReadWorkspace) = EditHost(workspace, edits, viewModelScope, writes)
    val chat = ChatController(
        SessionDatabase(application),
        DemoModel(application.resources.configuration.locales[0].language == "zh"),
        if (BuildConfig.BUILD_TYPE == "plan") GoProvider(GoKeyStore(application)) else null,
        edits::overlay,
    )
    private val current = MutableStateFlow(WorkbenchState())
    val state = current.asStateFlow()
    private val serial = Mutex()
    private var task: Job? = null

    init {
        execute { it.copy(recent = store.recent()) }
    }

    fun open(key: String, grant: Boolean = false) {
        execute(openingApk = key.startsWith(APK_KEY)) { old ->
            val (workspace, first) = store.open(key, grant) { !isActive }
            if (BuildConfig.DEBUG && workspace.snapshot.indexed) {
                (workspace.indexedSource as? ApkSource)?.let {
                    Log.i("AW.Apk", "mounted entries=${workspace.snapshot.entries.size} ${it.stats()}")
                }
                Log.i("AW.Window", "indexed entries=${workspace.snapshot.entries.size} source=${workspace.stats().bytesRead}")
            }
            val initial = first?.let { page ->
                FileOpening.defaultViewer(page)?.let { FileView(workspace.snapshot.entries.first(), it, inDetail = false) }
            }
            old.copy(recent = store.recent(), workspace = workspace, index = ProjectIndex(workspace.snapshot, overlay = edits.overlay(workspace.snapshot.id)),
                view = initial, request = null)
        }
    }

    fun showFiles() {
        val state = current.value
        current.value = state.copy(view = state.view?.copy(inDetail = false))
    }

    fun choose(request: OpenRequest?) {
        task?.cancel()
        current.value = current.value.copy(request = request, busy = false)
    }

    fun select(entry: Entry, explicit: Viewer?, dexClass: Int? = null, target: io.github.kniv001.apkworkbench.core.objects.IndexRef? = null) {
        if (explicit == null && !FileOpening.hasDefault(entry.ref.path)) {
            choose(OpenRequest(entry))
            return
        }
        current.value = current.value.copy(request = null)
        execute { old ->
            val workspace = old.workspace ?: return@execute old
            val viewer = explicit ?: FileOpening.defaultViewer(
                workspace.read(entry.ref, cancelled = { !isActive }),
            )
            if (viewer == null) old.copy(request = OpenRequest(entry))
            else old.copy(view = FileView(entry, viewer, dexClass = dexClass, target = target))
        }
    }

    fun windowFailed(workspace: ReadWorkspace, failure: Problem) {
        if (workspace !== current.value.workspace || failure == Problem.CANCELLED) return
        if (failure.entryOnly()) {
            current.value = current.value.copy(view = null, problem = failure)
        } else {
            close()
            current.value = current.value.copy(problem = failure)
        }
    }

    fun forget(project: Project) = execute {
        writes.withLock {
            edits.forget(project.id)
            io.github.kniv001.apkworkbench.data.ProjectSigner(getApplication(), project.id).forget()
        }
        smali.forget(project.id)
        chat.forget(project.id)
        store.forget(project)
        it.copy(recent = store.recent())
    }

    fun cancel() {
        task?.cancel()
        current.value = current.value.copy(busy = false, problem = Problem.CANCELLED)
    }

    fun close() {
        task?.cancel()
        smali.pause()
        chat.attach(null)
        current.value.workspace?.close()
        current.value = WorkbenchState(recent = current.value.recent)
    }

    fun dismissProblem() {
        current.value = current.value.copy(problem = null)
    }

    private fun execute(openingApk: Boolean = false, operation: suspend kotlinx.coroutines.CoroutineScope.(WorkbenchState) -> WorkbenchState) {
        task?.cancel()
        val previous = current.value.copy(problem = null, problemSource = null, retryApk = false, busy = false)
        current.value = previous.copy(busy = true)
        task = viewModelScope.launch {
            try {
                val next = withContext(Dispatchers.IO) { serial.withLock { operation(previous) } }
                if (previous.workspace !== next.workspace) {
                    chat.attach(next.workspace)
                    smali.pause()
                    previous.workspace?.close()
                }
                current.value = next
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (!isActive) return@launch
                val problem = when (error) {
                    is ApkOpenFailure -> error.failure.problem
                    is WorkspaceException -> error.problem
                    is SecurityException -> Problem.REVOKED
                    else -> Problem.UNAVAILABLE
                }
                if (problem.entryOnly() && previous.workspace != null && error !is ApkOpenFailure) {
                    current.value = previous.copy(problem = problem, request = null)
                } else {
                    chat.attach(null)
                    smali.pause()
                    previous.workspace?.close()
                    current.value = WorkbenchState(recent = previous.recent, problem = problem,
                        problemSource = (error as? ApkOpenFailure)?.title,
                        retryApk = openingApk && (problem == Problem.REVOKED || problem == Problem.NOT_SEEKABLE))
                }
            }
        }
    }

    override fun onCleared() {
        smali.pause()
        viewModelScope.coroutineContext[Job]?.invokeOnCompletion { sections.close() }
        chat.close()
        edits.close()
        current.value.workspace?.close()
    }
}
