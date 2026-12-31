package io.github.kniv001.apkworkbench.core.objects

import io.github.kniv001.apkworkbench.core.edit.*
import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.core.workspace.*
import io.github.kniv001.apkworkbench.data.ProjectGraphReader
import org.junit.Assert.*
import org.junit.Test

class ProjectGraphTest {
    private val files = mapOf("a.txt" to "original".toByteArray(), "b.txt" to "second".toByteArray())
    private fun workspace() = ReadWorkspace.open(Project("own", "test"), MemorySource("test", files))

    @Test fun callerNamespaceAndExplicitNamesDoNotCrossBind(): Unit = workspace().use { ws ->
        val index = ProjectIndex(ws.snapshot)
        val builder = GraphBuilder(index)
        val a = builder.add(index.file("a.txt"), "field/Lthing;->v:I", "a")!!
        val b = builder.add(index.file("b.txt"), "field/Lthing;->v:I", "b", namespace = "shared")!!
        builder.link(a, Relation.READ, "shared:field/Lthing;->v:I")
        builder.link(b, Relation.READ, "field/Lthing;->v:I")
        builder.link(a, Relation.ALIAS, "android:resource/0x01010101")
        val g = builder.build()
        assertEquals(a, g.resolve("field/Lthing;->v:I").single().key)
        assertEquals(b, g.resolve("field/Lthing;->v:I", "shared").single().key)
        assertEquals(listOf(b,b,null), g.edges.map { it.to })
        assertTrue(g.resolve("other:field/Lthing;->v:I").isEmpty())
        assertEquals(setOf(a), g.impact(b))
    }

    @Test fun duplicateDeclarationsStayAmbiguousAndCyclesAreFinite(): Unit = workspace().use { ws ->
        val index = ProjectIndex(ws.snapshot)
        val builder = GraphBuilder(index)
        val a = builder.add(index.file("a.txt"), "method/Lx;->a()V", "one")!!
        val b = builder.add(index.file("b.txt"), "method/Lx;->a()V", "two")!!
        val root = builder.add(index.file("a.txt"), "dex/root", "root")!!
        builder.link(root, Relation.CALL, "method/Lx;->a()V")
        builder.contains(root, a)
        builder.link(a, Relation.CALL, "dex/root")
        val g = builder.build()
        assertEquals(2, g.resolve("method/Lx;->a()V").size)
        assertNull(g.edges.first().to)
        assertTrue(g.edges.first().ambiguous)
        assertEquals(setOf(root), g.impact(a))
        assertEquals(setOf(a), g.impact(root))
        assertTrue(g.impact(b).isEmpty())
        assertThrows(IllegalArgumentException::class.java) {
            ProjectIndex(ws.snapshot, listOf(index.file("a.txt"))).objectRef(g.nodes.getValue(b))
        }
    }

    @Test fun textOverlayRetainsOnlyCommittedLineage(): Unit = workspace().use { ws ->
        val store = object : EditStore {
            var book = EditBook(ws.snapshot.id.editScope())
            override fun update(scope: EditScope, operation: (EditBook) -> EditBook) = operation(book).also { book = it }
        }
        val editor = Editing(ws, store)
        fun save(text: String) {
            val draft = editor.checkpoint(editor.begin("a.txt"), text).drafts.last()
            editor.commit(editor.preflight(draft))
        }
        save("v1")
        save("orphan")
        editor.move(store.book.head, false)
        save("new branch")
        editor.checkpoint(editor.begin("b.txt"), "private")
        val layer = ProjectOverlay.committed(store.book)
        assertEquals(setOf("a.txt"), layer.paths)
        assertEquals("new branch", layer.at("a.txt").single().text)
        val view = ProjectIndex(ws.snapshot, overlay = layer)
        val g = ProjectGraphReader(ws, view).read()
        assertEquals("10 B", g.search("", changes = true).single().detail)
        assertEquals("original", ws.read(ws.snapshot.entries.first().ref).bytes.decodeToString())
        val other = ws.snapshot.copy(id = ws.snapshot.id.copy(revision = "new"))
        assertThrows(IllegalArgumentException::class.java) { ProjectIndex(other, overlay = layer) }
    }

    @Test fun invalidAddressAndOutOfScopePathsNeverResolve(): Unit = workspace().use { ws ->
        val base = ProjectIndex(ws.snapshot)
        val index = ProjectIndex(ws.snapshot, listOf(base.file("a.txt")))
        val builder = GraphBuilder(index)
        assertThrows(IllegalArgumentException::class.java) { builder.add(base.file("b.txt"), "file/b.txt", "b") }
        assertNull(builder.add(base.file("a.txt"), "file/a.txt", "x", namespace = "host"))
        assertNull(ObjectName.parse("wrong namespace:file/a"))
        assertNull(ObjectName.parse("file/\u0000"))
        assertNull(ObjectName.parse("file/" + "x".repeat(2200)))
        assertTrue(builder.build().incomplete)
    }

    @Test fun pagesKeepOrderAcrossRelationsAndRejectOtherScopes(): Unit = workspace().use { ws ->
        val index = ProjectIndex(ws.snapshot)
        val builder = GraphBuilder(index)
        val a = builder.add(index.file("a.txt"), "file/a", "a")!!
        val b = builder.add(index.file("b.txt"), "file/b", "b")!!
        repeat(57) { builder.link(a, Relation.FILE, "file/b", it.toString(), b) }
        val graph = builder.build()
        for ((mode, address) in listOf(GraphMode.INCOMING to "file/b", GraphMode.OUTGOING to "file/a")) {
            val request = GraphQuery(address, mode)
            val seen = mutableListOf<Int>()
            var start = 0
            while (true) {
                val page = graph.page(request, start, 12)
                seen += page.rows.map { it.edge!!.evidence.toInt() }
                start = page.next ?: break
            }
            assertEquals((0 until 57).toList(), seen)
            val cursor = GraphCursor(index, request)
            val token = cursor.token(1, 12)
            assertEquals(1 to 12, cursor.position(token))
            assertNull(cursor.position(token + "x"))
            assertNull(GraphCursor(index, request.copy(text = "file/c")).position(token))
            val narrow = ProjectIndex(ws.snapshot, listOf(index.file("a.txt")))
            assertNull(GraphCursor(narrow, request).position(token))
            assertThrows(IllegalArgumentException::class.java) { graph.page(request, -1, 10) }
        }
        assertEquals(1, graph.page(GraphQuery("file/b", GraphMode.IMPACT), 0, 20).total)
    }
}
