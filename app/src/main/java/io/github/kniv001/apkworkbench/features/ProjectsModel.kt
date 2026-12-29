package io.github.kniv001.apkworkbench.features

import android.app.Application
import android.util.Log
import io.github.kniv001.apkworkbench.ai.DemoModel
import io.github.kniv001.apkworkbench.ai.GoProvider
import io.github.kniv001.apkworkbench.data.GoKeyStore
import io.github.kniv001.apkworkbench.data.SessionDatabase
import io.github.kniv001.apkworkbench.BuildConfig
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.core.workspace.Entry
import io.github.kniv001.apkworkbench.core.workspace.Problem
import io.github.kniv001.apkworkbench.core.workspace.ReadWorkspace
import io.github.kniv001.apkworkbench.core.workspace.WorkspaceException
import io.github.kniv001.apkworkbench.data.ProjectStore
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
)

internal class ProjectsModel(application: Application) : AndroidViewModel(application) {
    private val store = ProjectStore(application)
    val chat = ChatController(
        SessionDatabase(application),
        DemoModel(application.resources.configuration.locales[0].language == "zh"),
        if (BuildConfig.BUILD_TYPE == "plan") GoProvider(GoKeyStore(application)) else null,
    )
    private val current = MutableStateFlow(WorkbenchState())
    val state = current.asStateFlow()
    private val serial = Mutex()
    private var task: Job? = null

    init {
        execute { it.copy(recent = store.recent()) }
    }

    fun open(key: String, grant: Boolean = false) {
        execute { old ->
            val (workspace, first) = store.open(key, grant) { !isActive }
            if (BuildConfig.DEBUG && workspace.snapshot.indexed) {
                Log.i("AW.Window", "indexed entries=${workspace.snapshot.entries.size} source=${workspace.stats().bytesRead}")
            }
            val initial = first?.let { page ->
                FileOpening.defaultViewer(page)?.let { FileView(workspace.snapshot.entries.first(), it, inDetail = false) }
            }
            old.copy(recent = store.recent(), workspace = workspace, view = initial, request = null)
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

    fun select(entry: Entry, explicit: Viewer?) {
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
            else old.copy(view = FileView(entry, viewer))
        }
    }

    fun windowFailed(workspace: ReadWorkspace, failure: Problem) {
        if (workspace !== current.value.workspace || failure == Problem.CANCELLED) return
        if (failure == Problem.NOT_SEEKABLE) {
            current.value = current.value.copy(view = null, problem = failure)
        } else {
            close()
            current.value = current.value.copy(problem = failure)
        }
    }

    fun forget(project: Project) = execute {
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
        chat.attach(null)
        current.value.workspace?.close()
        current.value = WorkbenchState(recent = current.value.recent)
    }

    fun dismissProblem() {
        current.value = current.value.copy(problem = null)
    }

    private fun execute(operation: suspend kotlinx.coroutines.CoroutineScope.(WorkbenchState) -> WorkbenchState) {
        task?.cancel()
        val previous = current.value.copy(problem = null, busy = false)
        current.value = previous.copy(busy = true)
        task = viewModelScope.launch {
            try {
                val next = withContext(Dispatchers.IO) { serial.withLock { operation(previous) } }
                if (previous.workspace !== next.workspace) {
                    chat.attach(next.workspace)
                    previous.workspace?.close()
                }
                current.value = next
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (!isActive) return@launch
                val problem = when (error) {
                    is WorkspaceException -> error.problem
                    is SecurityException -> Problem.REVOKED
                    else -> Problem.UNAVAILABLE
                }
                chat.attach(null)
                previous.workspace?.close()
                current.value = WorkbenchState(recent = previous.recent, problem = problem)
            }
        }
    }

    override fun onCleared() {
        chat.close()
        current.value.workspace?.close()
    }
}
