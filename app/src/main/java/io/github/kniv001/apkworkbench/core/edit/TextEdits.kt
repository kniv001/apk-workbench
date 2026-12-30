package io.github.kniv001.apkworkbench.core.edit

import io.github.kniv001.apkworkbench.core.workspace.Entry
import io.github.kniv001.apkworkbench.core.workspace.ReadWorkspace
import io.github.kniv001.apkworkbench.core.workspace.SnapshotId
import java.security.MessageDigest
import java.util.UUID

internal const val TEXT_LIMIT = 16 * 1024
internal const val MAX_DRAFTS = 32
internal const val MAX_VERSIONS = 128

private val formats = setOf("txt", "md", "json", "jsonl", "csv", "tsv", "ini", "properties", "toml", "yaml", "yml", "html", "css")
internal fun Entry.editable() = size in 0..TEXT_LIMIT.toLong() &&
    ref.path.substringAfterLast('.', "").lowercase() in formats &&
    !ref.path.startsWith("apk/META-INF/", ignoreCase = true) && !ref.path.startsWith("apk/res/")

internal enum class EditIssue { FORMAT, SIZE, UNCHANGED, STALE, SOURCE, FULL, STORAGE, DAMAGED, RESOURCE, METHOD, INSTRUCTIONS, CANDIDATE, SIGNING, CERTIFICATE, EXPORT }
internal class EditFailure(val issue: EditIssue, val diagnostic: Diagnostic? = null) : Exception(issue.name)

internal fun checkEdit(condition: Boolean, issue: EditIssue = EditIssue.STALE) {
    if (!condition) throw EditFailure(issue)
}

internal fun digest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
    .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

internal fun validateText(text: String) {
    checkEdit(text.length <= TEXT_LIMIT && text.toByteArray().size <= TEXT_LIMIT, EditIssue.SIZE)
    checkEdit(text.none { it.isISOControl() && it !in "\r\n\t" } &&
        text.toByteArray().decodeToString() == text, EditIssue.FORMAT)
}

internal data class EditScope(val project: String, val binding: String)
internal fun SnapshotId.editScope() =
    EditScope(projectId, digest((projectId + "\u0000" + sourceKey + "\u0000" + revision).toByteArray()))

internal data class Head(val version: Int = 0, val epoch: Long = 0)
internal data class Draft(
    val scope: EditScope, val number: Int, val revision: Int, val base: Head,
    val path: String, val origin: String, val before: String, val text: String, val field: String = "",
)
internal data class Review(val draft: Draft, val request: String = UUID.randomUUID().toString())
internal data class Version(val number: Int, val review: Review) {
    val draft get() = review.draft
}

/** Version zero is the read-only import. New branches keep the abandoned versions as receipts. */
internal data class EditBook(
    val scope: EditScope, val head: Head = Head(), val issued: Int = 0,
    val drafts: List<Draft> = emptyList(), val versions: List<Version> = emptyList(),
) {
    private fun lineage(start: Int) = sequence {
        var n = start
        while (n > 0) {
            val version = versions[n - 1]
            yield(version)
            n = version.draft.base.version
        }
    }

    val current get() = versions.getOrNull(head.version - 1)
    val redo get() = lineage(versions.size).firstOrNull { it.draft.base.version == head.version }
    val overlay get() = lineage(head.version).map { it.draft }.distinctBy { it.path to it.field }.toList()
    fun latest(path: String, field: String = "") =
        lineage(head.version).firstOrNull { it.draft.path == path && it.draft.field == field }?.draft

    fun verify() {
        fun valid(ok: Boolean) = checkEdit(ok, EditIssue.DAMAGED)
        valid(versions.size <= MAX_VERSIONS && drafts.size <= MAX_DRAFTS && head.epoch >= versions.size)
        valid(head.version in 0..versions.size)
        val all = drafts + versions.map { it.draft }
        valid(all.all { it.scope == scope && it.number in 1..issued && it.revision >= 1 &&
            it.base.epoch in 0..head.epoch && it.base.version in 0..versions.size })
        valid(all.distinctBy { it.number }.size == all.size)
        valid(versions.distinctBy { it.review.request }.size == versions.size)
        versions.forEachIndexed { i, v ->
            valid(v.number == i + 1 && v.draft.base.version in 0..i && v.draft.base.epoch < head.epoch)
            valid(v.draft.before != v.draft.text)
        }
        valid(head.version == 0 || lineage(versions.size).any { it.number == head.version })
    }
}

/** Store operations serialize the read, checks and all writes as one durable transaction. */
internal interface EditStore {
    fun update(scope: EditScope, operation: (EditBook) -> EditBook): EditBook
}

internal class Editing(private val ws: ReadWorkspace, private val store: EditStore) {
    private val snapshot = ws.snapshot
    private val scope = snapshot.id.editScope()
    private val targets = snapshot.entries.filter { it.editable() }.associateBy { it.ref.path }
    val resources = CompiledEdits(ws)
    val paths get() = targets.keys

    fun load(): EditBook {
        ws.verifySnapshot()
        return store.update(scope) { it }
    }

    private fun original(path: String, expected: String? = null): String {
        val entry = targets[path] ?: throw EditFailure(EditIssue.FORMAT)
        val bytes = ws.freshBytes(entry)
        checkEdit(expected == null || digest(bytes) == expected, EditIssue.SOURCE)
        val text = bytes.decodeToString()
        checkEdit(bytes.contentEquals(text.toByteArray()), EditIssue.FORMAT)
        validateText(text)
        return text
    }

    /** Opening a file is virtual. A read without changes creates no draft in storage. */
    fun begin(path: String): Draft {
        val book = load()
        val current = book.latest(path)
        val source = original(path, current?.origin)
        val before = current?.text ?: source
        return Draft(scope, 0, 0, book.head, path, digest(source.toByteArray()), before, before)
    }

    private fun append(book: EditBook, draft: Draft): EditBook {
        checkEdit(book.drafts.size < MAX_DRAFTS, EditIssue.FULL)
        val next = draft.copy(number = book.issued + 1, revision = 1)
        return book.copy(issued = next.number, drafts = book.drafts + next)
    }

    /** A fork copies the proposed value. The old draft stays on its original base. */
    fun fork(from: Draft, expected: Head): EditBook {
        val fresh = if (from.field.isEmpty()) begin(from.path)
            else resources.inspect(load(), from.path, from.field).draft
        return store.update(scope) { book ->
            checkEdit(from in book.drafts && expected == book.head && fresh.base == expected)
            checkEdit(fresh.origin == from.origin, EditIssue.SOURCE)
            append(book, fresh.copy(text = from.text))
        }
    }

    /** An interrupted or stale editor may preserve its own proposal, never advance the current version. */
    fun checkpoint(draft: Draft, text: String) = store.update(scope) { book ->
        checkEdit(draft.scope == scope && (if (draft.field.isEmpty()) draft.path in targets
            else draft.field.length <= 2048 && snapshot.entries.any { it.ref.path == draft.path }))
        validateText(text)
        if (draft.number == 0) {
            checkEdit(draft.revision == 0 && draft.before == draft.text)
            append(book, draft.copy(text = text))
        } else {
            checkEdit(draft in book.drafts)
            val next = draft.copy(revision = draft.revision + 1, text = text)
            book.copy(drafts = book.drafts.map { if (it == draft) next else it })
        }
    }

    fun discard(draft: Draft) = store.update(scope) { book ->
        checkEdit(draft in book.drafts)
        book.copy(drafts = book.drafts - draft)
    }

    private fun validate(book: EditBook, draft: Draft) {
        checkEdit(draft in book.drafts && draft.base == book.head)
        checkEdit(book.versions.size < MAX_VERSIONS, EditIssue.FULL)
        if (draft.field.isNotEmpty()) {
            resources.validate(book, draft)
            return
        }
        val source = original(draft.path, draft.origin)
        val parent = book.latest(draft.path)
        checkEdit(parent == null || parent.origin == draft.origin, EditIssue.SOURCE)
        checkEdit(draft.before == (parent?.text ?: source))
        validateText(draft.text)
        checkEdit(draft.text != draft.before, EditIssue.UNCHANGED)
    }

    fun preflight(draft: Draft): Review {
        store.update(scope) { validate(it, draft); it }
        return Review(draft)
    }

    fun commit(review: Review): Version {
        val updated = store.update(scope) { book ->
            val prior = book.versions.find { it.review.request == review.request }
            if (prior != null) {
                checkEdit(prior.review == review)
                return@update book
            }
            validate(book, review.draft)
            val version = Version(book.versions.size + 1, review)
            book.copy(head = Head(version.number, book.head.epoch + 1),
                versions = book.versions + version, drafts = book.drafts - review.draft)
        }
        return updated.versions.single { it.review == review }
    }

    /** Install only a verified private intermediate, and only while the selected head is current. */
    fun candidate(expected: Head, folder: java.io.File): VerifiedApk {
        val book = load()
        checkEdit(book.head == expected)
        checkEdit(folder.isDirectory || folder.mkdirs(), EditIssue.STORAGE)
        val temp = java.io.File.createTempFile("pending-", ".tmp", folder)
        try {
            val result = resources.prepare(book, temp)
            store.update(scope) {
                checkEdit(it.head == expected && it.compiled == book.compiled)
                ws.verifySnapshot()
                java.nio.file.Files.move(temp.toPath(), folder.resolve(scope.binding + ".apk").toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                it
            }
            return result
        } finally {
            temp.delete()
        }
    }

    /** Undo/redo also advance the epoch, so returning to the same content cannot revive an old check. */
    fun move(expected: Head, redo: Boolean) = store.update(scope) { book ->
        checkEdit(book.head == expected)
        val change = (if (redo) book.redo else book.current) ?: throw EditFailure(EditIssue.STALE)
        if (change.draft.field.isEmpty()) original(change.draft.path, change.draft.origin)
        else resources.checkSource(change.draft.origin)
        val target = if (redo) change.number else change.draft.base.version
        book.copy(head = Head(target, expected.epoch + 1))
    }
}
