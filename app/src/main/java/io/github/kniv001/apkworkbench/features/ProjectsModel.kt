package io.github.kniv001.apkworkbench.features

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.core.workspace.Entry
import io.github.kniv001.apkworkbench.core.workspace.Problem
import io.github.kniv001.apkworkbench.core.workspace.ReadSlice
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
    val page: ReadSlice? = null,
    val busy: Boolean = false,
    val problem: Problem? = null,
)

internal class ProjectsModel(application: Application) : AndroidViewModel(application) {
    private val store = ProjectStore(application)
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
            old.copy(recent = store.recent(), workspace = workspace, page = first)
        }
    }

    fun select(entry: Entry, offset: Long = 0) {
        execute { old ->
            val workspace = old.workspace ?: return@execute old
            val page = workspace.read(entry.ref, offset, cancelled = { !isActive })
            old.copy(page = page)
        }
    }

    fun forget(project: Project) = execute {
        store.forget(project)
        it.copy(recent = store.recent())
    }

    fun cancel() {
        task?.cancel()
        current.value = current.value.copy(busy = false, problem = Problem.CANCELLED)
    }

    fun close() {
        task?.cancel()
        current.value.workspace?.close()
        current.value = WorkbenchState(recent = current.value.recent)
    }

    fun dismissProblem() {
        current.value = current.value.copy(problem = null)
    }

    private fun execute(operation: kotlinx.coroutines.CoroutineScope.(WorkbenchState) -> WorkbenchState) {
        task?.cancel()
        val previous = current.value.copy(problem = null, busy = false)
        current.value = previous.copy(busy = true)
        task = viewModelScope.launch {
            try {
                val next = withContext(Dispatchers.IO) { serial.withLock { operation(previous) } }
                if (previous.workspace !== next.workspace) previous.workspace?.close()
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
                previous.workspace?.close()
                current.value = WorkbenchState(recent = previous.recent, problem = problem)
            }
        }
    }

    override fun onCleared() {
        current.value.workspace?.close()
    }
}
