package io.github.kniv001.apkworkbench.features

import androidx.compose.runtime.*
import io.github.kniv001.apkworkbench.core.edit.*
import io.github.kniv001.apkworkbench.core.workspace.*
import io.github.kniv001.apkworkbench.data.EditDatabase
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal val LocalEditHost = staticCompositionLocalOf<EditHost?> { null }

/** Queue writes in the project model, so changing files cannot cancel an outgoing checkpoint. */
internal class EditHost(
    ws: ReadWorkspace, private val db: EditDatabase, private val scope: CoroutineScope, private val writes: Mutex,
) {
    val editor = Editing(ws, db)
    val sourceKey = ws.snapshot.id.sourceKey
    fun exporter(context: android.content.Context) = io.github.kniv001.apkworkbench.data.ApkExport(
        editor, db.candidates, io.github.kniv001.apkworkbench.data.ProjectSigner(context, editor.load().scope.project),
    )
    var error by mutableStateOf<EditIssue?>(null)
    fun candidate(head: Head) = editor.candidate(head, db.candidates)
    fun load() = editor.load().let { it to db.otherSnapshots(it.scope) }

    fun <T> run(
        action: () -> T, failed: (EditIssue) -> Unit = { error = it }, done: (T) -> Unit,
    ) {
        scope.launch {
            writes.withLock {
                val result = try {
                    withContext(Dispatchers.IO) { action() }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failed(when (e) {
                        is EditFailure -> e.issue
                        is SecurityException, is WorkspaceException, is java.io.IOException -> EditIssue.SOURCE
                        else -> EditIssue.STORAGE
                    })
                    return@withLock
                }
                done(result)
            }
        }
    }
}

internal class TextBuffer(private val host: EditHost, initial: Draft) {
    var draft by mutableStateOf(initial)
        private set
    var text by mutableStateOf(initial.text)
        private set
    var busy by mutableStateOf(false)
        private set
    var diagnostic by mutableStateOf<Diagnostic?>(null)
        private set
    var oversize by mutableStateOf(false)
        private set
    val changed get() = text != draft.before
    private val temporary = initial.number == 0
    private var finished = false

    fun type(value: String) {
        if (busy) return
        oversize = value.length > TEXT_LIMIT || value.toByteArray().size > TEXT_LIMIT
        if (!oversize) {
            text = value
            diagnostic = null
        }
    }

    // Always use the most recently persisted revision, including earlier queued keystrokes.
    private fun persist(value: String): Draft {
        val d = draft
        if (d.text == value) return d
        if (temporary && d.number != 0 && value == d.before) {
            host.editor.discard(d)
            return d.copy(number = 0, revision = 0, text = d.before)
        }
        val saved = host.editor.checkpoint(d, value)
        return if (d.number == 0) saved.drafts.last() else saved.drafts.single { it.number == d.number }
    }

    fun keep(done: (() -> Unit)? = null) {
        if (busy || finished) return
        val value = text
        host.run({ persist(value) }) {
            draft = it
            done?.invoke()
        }
    }

    fun discard(done: () -> Unit) {
        if (busy) return
        busy = true
        host.run({ host.editor.discard(draft) }, { busy = false; host.error = it }) {
            finished = true
            done()
        }
    }

    fun save(done: (Version) -> Unit) {
        if (busy || !changed || oversize) return
        val value = text
        busy = true
        // Keep the checkpoint and commit in a single queue slot. A file opened immediately
        // after tapping Save must see the committed value, not the in-between draft.
        var saved: Draft? = null
        var fault: Diagnostic? = null
        host.run({
            val staged = persist(value)
            saved = staged
            try {
                host.editor.commit(host.editor.preflight(staged))
            } catch (error: EditFailure) {
                fault = error.diagnostic
                throw error
            }
        }, {
            saved?.let { checkpoint -> draft = checkpoint }
            busy = false
            diagnostic = fault
            if (fault == null) host.error = it
        }) { version ->
            val staged = version.draft
            val base = Head(version.number, staged.base.epoch + 1)
            draft = staged.copy(number = 0, revision = 0, base = base, before = value)
            busy = false
            done(version)
        }
    }
}
