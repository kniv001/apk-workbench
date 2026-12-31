package io.github.kniv001.apkworkbench.features

import io.github.kniv001.apkworkbench.ai.GoDenied
import io.github.kniv001.apkworkbench.ai.GoOutputLimit
import io.github.kniv001.apkworkbench.ai.GoResponseTooLarge
import io.github.kniv001.apkworkbench.ai.GoFiltered
import io.github.kniv001.apkworkbench.ai.GoIncomplete
import io.github.kniv001.apkworkbench.ai.GoServiceError
import io.github.kniv001.apkworkbench.ai.GoRateLimited
import io.github.kniv001.apkworkbench.ai.GoModel
import io.github.kniv001.apkworkbench.ai.GoProvider
import io.github.kniv001.apkworkbench.core.objects.*
import io.github.kniv001.apkworkbench.core.workspace.WorkspaceException
import io.github.kniv001.apkworkbench.ai.ReplyModel
import io.github.kniv001.apkworkbench.ai.WorkspaceContext
import io.github.kniv001.apkworkbench.ai.WorkspaceGrant
import io.github.kniv001.apkworkbench.data.APK_KEY
import io.github.kniv001.apkworkbench.data.SAMPLE
import io.github.kniv001.apkworkbench.core.session.*
import io.github.kniv001.apkworkbench.core.workspace.ReadWorkspace
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class ChatState(
    val conversation: Conversation? = null,
    val storageFailed: Boolean = false,
    val running: Set<Long> = emptySet(),
)

/**
 * All mutations, including database checkpoints, run in order on one IO lane.
 * Streams can run independently. A delivery must match both session and turn.
 */
internal class ChatController(
    private val store: SessionStore,
    private val model: ReplyModel,
    val provider: GoProvider? = null,
    private val overlay: (io.github.kniv001.apkworkbench.core.workspace.SnapshotId) -> ProjectOverlay = { ProjectOverlay.original(it) },
) : AutoCloseable {
    private val lane = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + lane)
    private val current = MutableStateFlow(ChatState())
    val state = current.asStateFlow()
    private var workspace: ReadWorkspace? = null
    private var limit = HISTORY_PAGE
    private class AnswerLimit : Exception()
    private class Running(var turn: Turn, val job: Job, var parts: Int = 0)
    private val streams = mutableMapOf<Long, Running>()
    private val book get() = current.value.conversation

    private fun post(change: () -> Unit) {
        scope.launch {
            try {
                change()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                storageFailure()
            }
        }
    }

    private fun storageFailure() {
        streams.values.forEach { it.job.cancel() }
        streams.clear()
        current.value = ChatState(storageFailed = true)
    }

    private fun reload() {
        val project = workspace?.project?.id ?: return
        val loaded = store.load(project, limit)
        val live = streams[loaded.selected]?.turn
        val display = if (live == null) loaded else loaded.copy(turns = loaded.turns.map { if (it.id == live.id) live else it })
        current.value = ChatState(display, running = streams.keys.toSet())
    }

    fun attach(next: ReadWorkspace?) = post {
        stopAll()
        current.value = ChatState()
        workspace = next
        limit = HISTORY_PAGE
        if (next != null) {
            provider?.restore()
            store.recover(next.project.id)
            reload()
        }
    }

    suspend fun forget(project: String) = withContext(lane) {
        check(project != workspace?.project?.id)
        provider?.select(project, null)
        store.forget(project)
    }

    fun refreshModels() {
        scope.launch { provider?.refreshCatalog() }
    }

    fun select(project: String, session: Long?) = post {
        if (book?.project != project) return@post
        store.select(project, session)
        limit = HISTORY_PAGE
        reload()
    }

    fun older(session: Long) = post {
        if (book?.selected == session && book?.hasOlder == true) {
            limit += HISTORY_PAGE
            reload()
        }
    }

    fun enable(project: String, enabled: Boolean) = post {
        if (book?.project != project) return@post
        if (!enabled) stopAll()
        store.enable(project, enabled)
        reload()
    }

    fun draft(session: Long, text: String) = post {
        val view = book ?: return@post
        if (view.selected != session || text.length > MAX_INPUT) return@post
        store.saveInput(session, text)
        current.value = current.value.copy(conversation = view.copy(draft = text))
    }

    fun reference(session: Long, ref: IndexRef, remove: Boolean = false) = post {
        val view = book ?: return@post
        val snapshot = workspace?.snapshot ?: return@post
        if (session != view.selected) return@post
        val refs = if (remove) view.references - ref else {
            if (view.references.size >= MAX_LINKS || !ProjectIndex(snapshot, overlay = overlay(snapshot.id)).accepts(ref)) return@post
            (view.references + ref).distinct()
        }
        store.saveReferences(session, refs)
        current.value = current.value.copy(conversation = view.copy(references = refs))
    }

    /** One write for a JNI pair. A full reference strip must never silently drop one side. */
    fun referenceJni(session: Long, refs: List<IndexRef>) = post {
        val view = book ?: return@post
        val snapshot = workspace?.snapshot ?: return@post
        if (session != view.selected || refs.size !in 1..2 || !refs.all(ProjectIndex(snapshot)::accepts)) return@post
        val combined = (view.references + refs).distinct()
        if (combined.size > MAX_LINKS) return@post
        store.saveReferences(session, combined)
        current.value = current.value.copy(conversation = view.copy(references = combined))
    }

    fun send(session: Long, prompt: String, go: GoModel? = null, grant: WorkspaceGrant? = null) = post {
        val source = workspace ?: return@post
        val view = book ?: return@post
        if (view.selected != session || !view.enabled || session in streams ||
            prompt.isBlank() || prompt.length > MAX_INPUT
        ) return@post
        val options = provider?.options?.value
        if (go != options?.choices?.get(view.project) || grant != options?.grants?.get(view.project)) return@post
        val layer = overlay(source.snapshot.id)
        if (view.references.isNotEmpty() && go != null && grant == null) return@post
        val index = try {
            ProjectIndex(source.snapshot, view.references, layer)
        } catch (_: IllegalArgumentException) {
            return@post // The selected object belongs to an older head. Keep the draft.
        }
        val turn = Turn(prompt, index.turnRevision, goModel = go?.name, references = view.references,
            contextId = grant?.id)
        store.begin(session, turn)
        // Read and collect on one IO coroutine. A truncated stream must not drop
        // already parsed text from an asynchronous producer buffer.
        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                val context = grant?.let {
                    val key = source.project.sourceKey
                    val kind = when {
                        key.startsWith(APK_KEY) -> "apk"
                        key == SAMPLE -> "sample"
                        else -> "directory"
                    }
                    WorkspaceContext(source, index, kind, it, view.turns)
                }
                val response = if (go != null) {
                    val reply = provider?.reply(view.project, go, grant) ?: throw GoDenied()
                    reply.stream(prompt, view.project, session, context)
                } else {
                    source.verifySnapshot { !isActive }
                    model.inWorkspace(prompt, index, source) { !isActive }
                }
                ensureActive()
                response.collect { delta ->
                    ensureActive()
                    withContext(lane) {
                        if (streams[session]?.turn?.id == turn.id) receive(session, delta)
                    }
                }
                if (go == null || context != null) source.verifySnapshot { !isActive }
                if (go == null || context != null) layer.verify()
                ensureActive()
                post {
                    val live = streams[session]
                    if (live?.turn?.id == turn.id) {
                        val evidence = context?.evidence ?: index.evidence.filterNot { it in turn.references }
                        live.turn = live.turn.copy(evidence = evidence)
                    }
                    finish(session, turn.id, ReplyState.COMPLETE)
                }
            } catch (e: CancellationException) {
                post { finish(session, turn.id, ReplyState.CANCELLED) }
                throw e
            } catch (_: WorkspaceException) {
                post { finish(session, turn.id, ReplyState.STALE) }
            } catch (_: GoRateLimited) {
                post { finish(session, turn.id, ReplyState.RATE_LIMITED) }
            } catch (_: GoDenied) {
                post { finish(session, turn.id, ReplyState.BLOCKED) }
            } catch (e: Exception) {
                if (go != null && io.github.kniv001.apkworkbench.BuildConfig.DEBUG) {
                    val line = e.stackTrace.firstOrNull { it.className.startsWith("io.github.kniv001.apkworkbench") }?.lineNumber
                    android.util.Log.i("AW.Go", "failure=${e.javaClass.simpleName} line=$line")
                }
                val status = when (e) {
                    is GoOutputLimit -> ReplyState.OUTPUT_LIMIT
                    is AnswerLimit, is GoResponseTooLarge -> ReplyState.LOCAL_LIMIT
                    is GoFiltered -> ReplyState.FILTERED
                    is GoIncomplete -> ReplyState.INCOMPLETE
                    is GoServiceError -> ReplyState.SERVICE_ERROR
                    is java.net.SocketTimeoutException -> ReplyState.TIMED_OUT
                    is java.net.SocketException, is java.net.UnknownHostException -> ReplyState.CONNECTION_FAILED
                    else -> if (go == null) ReplyState.FAILED else ReplyState.PROVIDER_FAILED
                }
                post { finish(session, turn.id, status) }
            }
        }
        streams[session] = Running(turn, job)
        reload()
        job.start()
    }

    private fun receive(session: Long, delta: String) {
        val live = streams[session] ?: return
        val remaining = MAX_ANSWER - live.turn.answer.length
        if (delta.length > remaining) {
            // Checkpoint the fitting prefix without leaving half of a UTF-16 pair.
            val prefix = live.turn.answer + delta.take(remaining)
            live.turn = live.turn.copy(answer = if (prefix.last().isHighSurrogate()) prefix.dropLast(1) else prefix)
            throw AnswerLimit()
        }
        live.turn = live.turn.copy(answer = live.turn.answer + delta)
        // Keep the first fragment and periodic checkpoints. Never replay a partial answer.
        if (live.parts++ % 4 == 0) check(store.checkpoint(session, live.turn))
        val view = book ?: return
        if (view.selected == session) {
            current.value = current.value.copy(conversation = view.copy(
                turns = view.turns.map { if (it.id == live.turn.id) live.turn else it },
            ))
        }
    }

    fun stop(session: Long, turn: String) = post { finish(session, turn, ReplyState.CANCELLED) }

    private fun finish(session: Long, id: String, status: ReplyState) {
        val live = streams[session] ?: return
        if (live.turn.id != id) return
        streams.remove(session)
        live.job.cancel()
        check(store.checkpoint(session, live.turn.copy(status = status)))
        reload()
    }

    private fun stopAll() {
        streams.toMap().forEach { (session, live) -> finish(session, live.turn.id, ReplyState.CANCELLED) }
    }

    override fun close() {
        scope.launch {
            try {
                stopAll()
            } finally {
                store.close()
                scope.cancel()
            }
        }
    }
}
