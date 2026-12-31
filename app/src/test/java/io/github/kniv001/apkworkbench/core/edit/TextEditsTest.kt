package io.github.kniv001.apkworkbench.core.edit

import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.core.workspace.*
import org.junit.Assert.*
import org.junit.Test

class TextEditsTest {
    private class Memory : EditStore {
        val books = mutableMapOf<EditScope, EditBook>()
        @Synchronized override fun update(scope: EditScope, operation: (EditBook) -> EditBook): EditBook {
            val next = operation(books[scope] ?: EditBook(scope))
            next.verify()
            books[scope] = next
            return next
        }
    }

    private val storage = Memory()
    private val project = Project("demo", "source")
    private val original = "32dp".toByteArray()
    private val files = mapOf("a.txt" to original, "b.txt" to "other".toByteArray())
    private val ws = ReadWorkspace.open(project, MemorySource(project.sourceKey, files))
    private val edits = Editing(ws, storage)

    private fun make(value: String, path: String = "a.txt"): Draft {
        val d = edits.begin(path)
        return edits.checkpoint(d, value).drafts.last()
    }

    private fun rejected(issue: EditIssue = EditIssue.STALE, block: () -> Unit) {
        assertEquals(issue, assertThrows(EditFailure::class.java, block).issue)
    }

    @Test fun siblingsCompareWithoutMergingAndCanForkAfterCommit() {
        val a = make("28dp")
        val checkA = edits.preflight(a)
        val b = make("24dp")
        val checkB = edits.preflight(b)
        assertEquals(a.before, b.before)
        val result = edits.commit(checkB)
        assertEquals(result, edits.commit(checkB))
        rejected { edits.commit(checkB.copy(draft = a)) }
        rejected { edits.commit(checkA) }
        rejected { edits.preflight(a) }
        val next = edits.load()
        assertEquals(listOf(a), next.drafts)
        assertEquals(listOf(b), next.overlay)
        val fork = edits.fork(a, next.head).drafts.last()
        assertEquals("24dp", fork.before)
        assertEquals("28dp", fork.text)
        assertEquals(2, edits.commit(edits.preflight(fork)).number)
        assertEquals("32dp", ws.freshBytes(ws.snapshot.entries.first()).decodeToString())
    }

    @Test fun preflightBindsTheExactSavedRevisionAndPath() {
        val a = make("A")
        val ticket = edits.preflight(a)
        val b = edits.checkpoint(a, "B").drafts.single()
        rejected { edits.commit(ticket) }
        rejected { edits.discard(a) }
        rejected { edits.preflight(b.copy(path = "b.txt")) }
        rejected { edits.commit(ticket.copy(draft = b.copy(text = "C"))) }
        edits.discard(b)
        rejected { edits.preflight(b) }
        assertTrue(edits.load().drafts.isEmpty())
    }

    @Test fun undoPreventsAbaAndNewCommitBranchesWithoutLosingReceipt() {
        val old = edits.preflight(make("A"))
        val chosen = edits.preflight(make("B"))
        edits.commit(chosen)
        val one = edits.load().head
        val zero = edits.move(one, false)
        assertTrue(zero.overlay.isEmpty())
        assertNotEquals(Head(), zero.head)
        rejected { edits.commit(old) }
        rejected { edits.move(one, false) }
        val restored = edits.move(zero.head, true)
        assertEquals("B", restored.latest("a.txt")?.text)
        rejected { edits.move(one, false) }
        edits.move(restored.head, false)
        edits.commit(edits.preflight(make("C")))
        assertNull(edits.load().redo)
        assertEquals(1, edits.commit(chosen).number)
        assertEquals(2, edits.load().head.version)
        assertEquals("C", edits.load().latest("a.txt")?.text)
        assertEquals(0, edits.move(edits.load().head, false).head.version)
    }

    @Test fun readsWalkParentsForOtherFilesAndRedoInOrder() {
        for ((target, value) in listOf("a.txt" to "a", "b.txt" to "b", "a.txt" to "a2")) {
            edits.commit(edits.preflight(make(value, target)))
        }
        assertEquals(listOf("a2", "b"), edits.load().overlay.map { it.text })
        repeat(2) { edits.move(edits.load().head, false) }
        assertEquals("a", edits.load().overlay.single().text)
        assertEquals(2, edits.move(edits.load().head, true).head.version)
        assertEquals(3, edits.move(edits.load().head, true).head.version)
        rejected { edits.move(edits.load().head, true) }
    }

    @Test fun workspaceBindingAndSnapshotDoNotLeakAcrossProjects() {
        val a = make("A")
        for (source in listOf(
            ReadWorkspace.open(Project("two", "source"), MemorySource("source", files)),
            ReadWorkspace.open(project, MemorySource("source", files + ("a.txt" to "22dp".toByteArray()))),
            ReadWorkspace.open(project.copy(sourceKey = "other"), MemorySource("other", files)),
        )) {
            source.use {
                val separate = Editing(it, storage)
                assertTrue(separate.load().drafts.isEmpty())
                rejected { separate.commit(edits.preflight(a)) }
            }
        }
        assertEquals(a, edits.load().drafts.single())
    }

    @Test fun cachedPreviewCannotConcealSameSizeReplacement() {
        val map = files + ("big.bin" to ByteArray(300000))
        ReadWorkspace.browse(project, MemorySource("source", map)).workspace.use { indexed ->
            assertTrue(indexed.snapshot.indexed)
            val ref = indexed.snapshot.entries.first().ref
            assertEquals("32dp", indexed.read(ref).bytes.decodeToString())
            val editor = Editing(indexed, storage)
            val a = editor.begin("a.txt")
            val ticket = editor.preflight(editor.checkpoint(a, "28dp").drafts.single())
            original[0] = 49
            rejected(EditIssue.SOURCE) { editor.commit(ticket) }
            assertTrue(editor.load().versions.isEmpty())
        }
    }

    @Test fun revokedAccessStopsCommit() {
        var permission = true
        ReadWorkspace.open(project, MemorySource("source", files) { permission }).use {
            val editor = Editing(it, storage)
            val draft = editor.begin("a.txt")
            val check = editor.preflight(editor.checkpoint(draft, "ok").drafts.single())
            permission = false
            assertEquals(Problem.REVOKED, assertThrows(WorkspaceException::class.java) { editor.commit(check) }.problem)
        }
        assertTrue(edits.load().versions.isEmpty())
    }

    @Test fun refusesUnchangedUnsafeBinaryMalformedAndOversizeInputs() {
        val input = files + mapOf("bad.txt" to byteArrayOf(-1), "large.txt" to ByteArray(TEXT_LIMIT + 1),
            "apk/res/x.txt" to original, "apk/META-INF/x.txt" to original, "AndroidManifest.xml" to original,
            "classes.dex" to original, "x.so" to original, "resources.arsc" to original)
        ReadWorkspace.open(project, MemorySource("source", input)).use {
            val editor = Editing(it, storage)
            assertEquals(setOf("a.txt", "b.txt", "bad.txt"), editor.paths)
            for (path in input.keys - files.keys + "../a.txt") rejected(EditIssue.FORMAT) { editor.begin(path) }
        }
        val a = make("32dp")
        rejected(EditIssue.UNCHANGED) { edits.preflight(a) }
        rejected(EditIssue.SIZE) { edits.checkpoint(a, "山".repeat(TEXT_LIMIT / 2)) }
        rejected(EditIssue.FORMAT) { edits.checkpoint(a, "bad\u0000") }
        rejected(EditIssue.FORMAT) { edits.checkpoint(a, "\uD800") }
        assertEquals("", edits.checkpoint(a, "").drafts.single().text)
    }

    @Test fun boundedDraftCountAndDamagedPointersFailClosed() {
        repeat(MAX_DRAFTS) { edits.checkpoint(edits.begin("a.txt"), "different") }
        rejected(EditIssue.FULL) { edits.checkpoint(edits.begin("a.txt"), "different") }
        val book = edits.load()
        rejected(EditIssue.DAMAGED) { book.copy(head = Head(1, 0)).verify() }
        rejected(EditIssue.DAMAGED) { book.copy(issued = 0).verify() }
        edits.discard(book.drafts.last())
        assertEquals(MAX_DRAFTS + 1, edits.checkpoint(edits.begin("a.txt"), "different").issued)
    }

    @Test fun diffPreservesLineEndingsAndSeparatesInsertionFromDeletion() {
        assertEquals(TextDelta(2, "b\n", "c\n"), textDelta("a\nb\nd", "a\nc\nd"))
        assertEquals(TextDelta(2, "", "b\n"), textDelta("a\nd", "a\nb\nd"))
        assertEquals(TextDelta(1, "a\r\n", "a\n"), textDelta("a\r\nb", "a\nb"))
        assertEquals(TextDelta(1, "b", ""), textDelta("b", ""))
    }

    @Test fun batchBindsEveryRevisionAndRejectsDuplicateTargets() {
        val a = make("A")
        val b = make("B", "b.txt")
        val same = make("other A")
        rejected { edits.preflight(emptyList()) }
        rejected(EditIssue.CONFLICT) { edits.preflight(listOf(a, same)) }
        val old = edits.preflight(listOf(a, b))
        val newer = edits.checkpoint(b, "B2").drafts.single { it.number == b.number }
        rejected { edits.commit(old) }
        assertEquals(Head(), edits.load().head)
        assertEquals(3, edits.load().drafts.size)
        val ticket = edits.preflight(listOf(a, newer))
        val v = edits.commit(ticket)
        assertEquals(listOf(a, newer), v.changes)
        assertEquals(v, edits.commit(ticket))
        rejected { edits.commit(ticket.copy(additional = emptyList())) }
        assertEquals(listOf(same), edits.load().drafts)
        assertEquals(Head(1, 1), edits.load().head)
        assertEquals("B2", edits.begin("b.txt").before)
        edits.move(Head(1, 1), false)
        assertEquals("32dp", edits.begin("a.txt").before)
        assertEquals("other", edits.begin("b.txt").before)
        edits.move(Head(0, 2), true)
        assertEquals("A", edits.begin("a.txt").before)
        assertEquals("B2", edits.begin("b.txt").before)
        edits.commit(edits.preflight(make("A3")))
        assertEquals(listOf("A3", "B2"), edits.load().overlay.map { it.text })
        edits.move(edits.load().head, false)
        edits.move(edits.load().head, false)
        edits.commit(edits.preflight(make("fork")))
        assertEquals("other", edits.begin("b.txt").before)
        assertNull(edits.load().redo)
        assertEquals(v, edits.commit(ticket))
        assertEquals("fork", edits.begin("a.txt").before)
    }
}
