package io.github.kniv001.apkworkbench.data

import android.database.sqlite.SQLiteException
import io.github.kniv001.apkworkbench.core.dex.*
import io.github.kniv001.apkworkbench.core.edit.*
import io.github.kniv001.apkworkbench.core.workspace.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** A generation names the exact source snapshot, DEX, renderer and committed overlay. */
internal class SmaliInput(val ws: ReadWorkspace, val entry: Entry, book: EditBook? = null) {
    private val saved = book?.compiled.orEmpty().filter { it.path == entry.ref.path }.associateBy { it.field }
    val key: SmaliKey
    init {
        require(entry.ref.snapshot == ws.snapshot.id && entry in ws.snapshot.entries)
        val id = ws.snapshot.id
        val scope = id.editScope()
        val binding = scope.binding
        require(book == null || book.scope == scope)
        val head = book?.head ?: Head()
        val source = buildString {
            append("smali-1/$binding/${head.epoch}/${head.version}/${entry.size}/${entry.ref.path}")
            for ((symbol, change) in saved.toSortedMap()) {
                append('\u0000').append(symbol).append('/').append(digest(change.text.toByteArray()))
            }
        }
        key = SmaliKey(id.projectId, digest(source.toByteArray()))
    }

    fun savedText(owner: DexClass, member: DexMember) = saved[methodKey(owner.descriptor, member.signature)]?.text
}

internal data class Section(val text: String, val hit: Boolean, val stored: Boolean)
internal enum class WorkPhase { IDLE, RUNNING, PAUSING, PAUSED, DONE, FAILED }
internal data class SmaliWork(
    val key: SmaliKey? = null, val path: String = "", val phase: WorkPhase = WorkPhase.IDLE,
    val total: Int = 0, val progress: SmaliProgress = SmaliProgress(),
) {
    val busy get() = phase == WorkPhase.RUNNING || phase == WorkPhase.PAUSING
}

/** UI requests and the optional worker share a section writer, not a DEX-sized job lock. */
internal class SmaliTasks(private val store: SmaliStore, private val scope: CoroutineScope) {
    private val current = MutableStateFlow(SmaliWork())
    val state = current.asStateFlow()
    private var job: Job? = null
    private val section = Mutex()

    suspend fun open(input: SmaliInput, owner: Int, method: Int, cache: Boolean = true): Section =
        withContext(Dispatchers.IO) {
            val stopped = { !isActive }
            input.ws.verifySnapshot(stopped)
            val result = section.withLock {
                if (cache) try {
                    store.read(input.key, owner, method)?.let { return@withLock Section(it, true, true) }
                } catch (_: SQLiteException) { /* Rendering still works without the cache. */ }
                val cls = DexReader(input.ws, input.entry, stopped).detail(owner)
                val member = cls.members.singleOrNull { it.method && it.index == method }
                    ?: throw DexFailure(DexProblem.INVALID)
                val dex = DexReader(input.ws, input.entry, stopped)
                val text = dex.smali(member, input.savedText(cls.owner, member)) { ensureActive() }
                dex.verify()
                val stored = cache && try {
                    store.write(input.key, owner, method, text)
                    true
                } catch (_: SQLiteException) { false }
                Section(text, false, stored)
            }
            input.ws.verifySnapshot(stopped)
            result
        }

    suspend fun previous(input: SmaliInput): SmaliProgress? = withContext(Dispatchers.IO) {
        input.ws.verifySnapshot { !isActive }
        try { store.checkpoint(input.key) } catch (_: SQLiteException) { null }
    }

    @Synchronized
    fun start(input: SmaliInput) {
        if (current.value.busy) return
        current.value = SmaliWork(input.key, input.entry.ref.path, WorkPhase.RUNNING)
        val worker = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                val stopped = { !isActive }
                input.ws.verifySnapshot(stopped)
                val total = DexReader(input.ws, input.entry, stopped).header.classes
                var done = store.checkpoint(input.key)?.takeIf { it.next in 0..total && it.skipped >= 0 }
                    ?: SmaliProgress()
                store.checkpoint(input.key, done)
                current.update { it.copy(total = total, progress = done) }
                for (owner in done.next until total) {
                    ensureActive()
                    var skipped = done.skipped
                    try {
                        val dex = DexReader(input.ws, input.entry, stopped)
                        val cls = dex.detail(owner)
                        for (member in cls.members) {
                            if (member.codeOffset == 0) continue
                            yield()
                            try {
                                section.withLock {
                                    if (store.read(input.key, owner, member.index, foreground = false) != null) return@withLock
                                    // Per-reader work and reference limits must belong to one section.
                                    val reader = DexReader(input.ws, input.entry, stopped)
                                    val text = reader.smali(member, input.savedText(cls.owner, member)) { ensureActive() }
                                    reader.verify()
                                    ensureActive()
                                    store.write(input.key, owner, member.index, text, foreground = false)
                                }
                            } catch (_: DexFailure) { skipped++ }
                        }
                        dex.verify()
                    } catch (_: DexFailure) { skipped++ }
                    ensureActive()
                    done = SmaliProgress(owner + 1, skipped)
                    store.checkpoint(input.key, done)
                    current.update { it.copy(progress = done) }
                }
                input.ws.verifySnapshot(stopped)
                store.checkpoint(input.key, null)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                ensureActive()
                current.update { it.copy(phase = WorkPhase.FAILED) }
            }
        }
        job = worker
        worker.invokeOnCompletion { error ->
            synchronized(this) {
                if (job === worker) {
                    val phase = when {
                        error is CancellationException -> WorkPhase.PAUSED
                        error != null || current.value.phase == WorkPhase.FAILED -> WorkPhase.FAILED
                        else -> WorkPhase.DONE
                    }
                    current.update { it.copy(phase = phase) }
                    job = null
                }
            }
        }
        worker.start()
    }

    @Synchronized
    fun pause() {
        if (current.value.phase == WorkPhase.RUNNING) {
            current.update { it.copy(phase = WorkPhase.PAUSING) }
            job?.cancel()
        }
    }

    suspend fun forget(project: String) = withContext(Dispatchers.IO) {
        val active = synchronized(this@SmaliTasks) {
            if (current.value.key?.project == project) {
                pause()
                job
            } else null
        }
        active?.join()
        section.withLock {
            try { store.forget(project) } catch (_: SQLiteException) { /* Disposable cache. */ }
        }
        current.update { if (it.key?.project == project && !it.busy) SmaliWork() else it }
    }

    suspend fun clearProgress(input: SmaliInput) = withContext(Dispatchers.IO) {
        synchronized(this@SmaliTasks) {
            if (!current.value.busy) {
                store.checkpoint(input.key, null)
                if (current.value.key == input.key) current.value = SmaliWork()
            }
        }
    }
}
