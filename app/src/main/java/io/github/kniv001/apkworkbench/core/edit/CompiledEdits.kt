package io.github.kniv001.apkworkbench.core.edit

import io.github.kniv001.apkworkbench.core.apk.ApkSource
import io.github.kniv001.apkworkbench.core.resources.*
import io.github.kniv001.apkworkbench.core.workspace.ReadWorkspace
import java.io.DataInputStream
import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipFile

internal data class FieldInfo(
    val draft: Draft, val references: List<String>, val choices: List<String> = emptyList(),
    val resolved: String? = null, val partial: Boolean = false,
)

internal val EditBook.compiled get() = overlay.filter { it.field.isNotEmpty() }

internal fun ZipFile.part(name: String, limit: Int = 2 * 1024 * 1024): ByteArray {
    val row = getEntry(name) ?: throw EditFailure(EditIssue.RESOURCE)
    requireResource(row.size in 1..limit.toLong())
    val bytes = ByteArray(row.size.toInt())
    DataInputStream(getInputStream(row)).use {
        it.readFully(bytes)
        requireResource(it.read() == -1 && CRC32().apply { update(bytes) }.value == row.crc)
    }
    return bytes
}

/** Rebuild only the selected words from the immutable source, never from another draft. */
internal class ResourceSet(private val archive: ZipFile, private val changes: List<Draft>) {
    val tableBytes by lazy { patchTable(archive.part("resources.arsc", 12 * 1024 * 1024), changes.filter { it.path == TABLE_FILE }) }
    val table by lazy { resourceTable(tableBytes) }

    init {
        requireResource(!binaryXml(archive.part("AndroidManifest.xml")).manifest().split)
    }

    fun bytes(path: String): ByteArray {
        if (path == TABLE_FILE) return tableBytes
        requireResource(path.startsWith("apk/res/") && path.endsWith(".xml"))
        return patchXml(archive.part(path.drop(4)), changes.filter { it.path == path }, table)
    }

    fun field(book: EditBook, path: String, key: String, origin: String): FieldInfo {
        val hits = mutableListOf<String>()
        var incomplete = false
        var choices = emptyList<String>()
        var resolved: String? = null
        val raw = if (path == TABLE_FILE) {
            val row = table.entries.singleOrNull { it.editKey() == key } ?: throw EditFailure(EditIssue.RESOURCE)
            if (row.isImage()) choices = table.imageChoices()
            var left = 16L * 1024 * 1024
            var count = 0
            for (file in archive.entries().asSequence()) {
                val name = file.name
                if (name != "AndroidManifest.xml" && !(name.startsWith("res/") && name.endsWith(".xml"))) continue
                left -= file.size
                if (++count > 1024 || left < 0 || hits.size >= 256) { incomplete = true; break }
                if (file.size !in 8..2097152L) { incomplete = true; continue }
                val data = if (name == "AndroidManifest.xml") archive.part(name) else bytes("apk/$name")
                if (!isBinaryXml(data)) { incomplete = true; continue }
                try {
                    binaryXml(data).walk { node ->
                        for (attr in node.attributes) if (attr.value.reference == row.id) {
                            if (hits.size < 256) hits.add("$name · ${attr.displayName} · L${node.line}")
                            else incomplete = true
                        }
                    }
                } catch (_: DecodeFailure) { incomplete = true }
            }
            row.value.editText()
        } else {
            val attr = binaryXml(bytes(path)).attributesByKey()[key] ?: throw EditFailure(EditIssue.RESOURCE)
            requireResource(attr.editKey(table) == key)
            attr.value.reference?.let { id ->
                resolved = table.byId[id]?.singleOrNull { it.config == Config(0, 0) }?.value?.editText()
            }
            hits.add(path.drop(4) + " · " + attr.displayName)
            attr.value.editText()
        }
        return FieldInfo(Draft(book.scope, 0, 0, book.head, path, origin, raw, raw, key),
            hits, choices, resolved, incomplete)
    }

    /** Compare selected fields independently, even if another change touches the same entry. */
    fun values(path: String, keys: Set<String>): Map<String, ResourceValue> {
        val result = mutableMapOf<String, ResourceValue>()
        fun accept(key: String?, value: ResourceValue) {
            if (key != null && key in keys) requireResource(result.put(key, value) == null)
        }
        if (path == TABLE_FILE) table.entries.forEach { accept(it.editKey(), it.value) }
        else binaryXml(bytes(path)).walk { node ->
            for (attr in node.attributes) accept(attr.editKey(table), attr.value)
        }
        requireResource(result.keys == keys)
        return result
    }

    fun checkImage(edit: Draft) {
        if (edit.path != TABLE_FILE) return
        val row = table.entries.singleOrNull { it.editKey() == edit.field } ?: throw EditFailure(EditIssue.RESOURCE)
        if (!row.isImage()) return
        val image = archive.part(edit.text, 4 * 1024 * 1024)
        requireResource(image.size >= 12 && (image.take(8) == listOf<Byte>(-119,80,78,71,13,10,26,10) ||
            image[0] == (-1).toByte() && image[1] == (-40).toByte() && image[2] == (-1).toByte() ||
            image.decodeToString(0,4) == "RIFF" && image.decodeToString(8,12) == "WEBP"))
    }
}

internal class CompiledEdits(private val ws: ReadWorkspace) {
    // Cache a single successful dry run, never a DEX. Source SHA, parent, draft and overlay
    // must all match after reopening the source. Candidate verification never consumes this cache.
    private data class DryRun(val drafts: List<Draft>, val overlay: List<Draft>)
    @Volatile private var lastCheck: DryRun? = null

    private fun <T> source(block: (File, String) -> T): T {
        ws.verifySnapshot()
        val mounted = ws.indexedSource as? ApkSource ?: throw EditFailure(EditIssue.RESOURCE)
        return try {
            mounted.withArchive(block).also { ws.verifySnapshot() }
        } catch (_: DecodeFailure) {
            throw EditFailure(EditIssue.RESOURCE)
        }
    }

    fun checkSource(expected: String, cancelled: () -> Boolean = { false }) {
        val apk = ws.indexedSource as? ApkSource ?: throw EditFailure(EditIssue.RESOURCE)
        ws.verifySnapshot(cancelled)
        checkEdit(apk.fingerprint(cancelled = cancelled) == expected, EditIssue.SOURCE)
    }

    fun inspect(book: EditBook, path: String, key: String): FieldInfo {
        val method = key.startsWith("dex:")
        if (method) {
            val entry = ws.snapshot.entries.singleOrNull { it.ref.path == path }
            requireMethod(isMethodDex(path))
            MethodBudget.admit(entry?.size ?: 0L)
        }
        return source { original, sha ->
            checkEdit(book.compiled.all { it.origin == sha }, EditIssue.SOURCE)
            ZipFile(original).use {
                if (method) it.methodField(book, path, key, sha)
                else ResourceSet(it, book.compiled).field(book, path, key, sha)
            }
        }
    }

    fun validate(book: EditBook, drafts: List<Draft>) {
        val request = if (drafts.any { it.isMethod }) DryRun(drafts, book.compiled) else null
        val cached = lastCheck
        lastCheck = null
        if (request != null && cached == request) {
            checkSource(drafts.first().origin)
            return
        }
        validateFresh(book, drafts)
        lastCheck = request
    }

    /** One immutable archive and one combined overlay, irrespective of selection order. */
    private fun validateFresh(book: EditBook, drafts: List<Draft>) = source { original, sha ->
        val previous = book.compiled
        checkEdit(drafts.all { it.origin == sha } && previous.all { it.origin == sha }, EditIssue.SOURCE)
        val selected = drafts.map { it.path to it.field }.toSet()
        val pending = previous.filterNot { (it.path to it.field) in selected } + drafts
        ZipFile(original).use { archive ->
            val before by lazy { ResourceSet(archive, previous) }
            val after by lazy { ResourceSet(archive, pending) }
            for ((path, group) in drafts.groupBy { it.path }) {
                if (group.first().isMethod) {
                    checkEdit(group.all { it.isMethod }, EditIssue.CONFLICT)
                    val priors = group.associate { it.field to book.latest(path, it.field)?.text }
                    archive.validateMethods(path, pending, priors)
                } else {
                    val keys = group.map { it.field }.toSet()
                    val old = before.values(path, keys)
                    val changed = after.values(path, keys)
                    for (draft in group) {
                        checkEdit(old.getValue(draft.field).editText() == draft.before)
                        checkEdit(changed[draft.field] != old[draft.field], EditIssue.UNCHANGED)
                        after.checkImage(draft)
                    }
                }
            }
        }
    }

    /** Revalidate the exact reviewed file before signing, then check the resulting archive against the same source. */
    fun verifySigned(
        book: EditBook, input: File, output: File, reviewed: VerifiedApk, signAndVerify: () -> Unit,
    ): VerifiedApk = source { original, sha ->
        checkEdit(book.compiled.isNotEmpty() && book.compiled.all { it.origin == sha }, EditIssue.SOURCE)
        checkEdit(verifyCandidate(original, input, book.compiled) == reviewed, EditIssue.CANDIDATE)
        signAndVerify()
        val result = verifyCandidate(original, output, book.compiled, signed = true)
        checkEdit(result.changed == reviewed.changed && result.checked == reviewed.checked, EditIssue.CANDIDATE)
        checkSource(sha)
        result
    }

    fun prepare(book: EditBook, temp: File): VerifiedApk = source { original, sha ->
        checkEdit(book.compiled.isNotEmpty() && book.compiled.all { it.origin == sha }, EditIssue.SOURCE)
        buildCandidate(original, temp, book.compiled)
        verifyCandidate(original, temp, book.compiled).also { checkSource(sha) }
    }
}
