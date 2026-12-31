package io.github.kniv001.apkworkbench.data

import io.github.kniv001.apkworkbench.core.objects.Relation
import io.github.kniv001.apkworkbench.core.resources.*
import org.junit.Assert.*
import org.junit.Test

class GraphPartsTest {
    private val use = Use(Relation.ATTRIBUTE, "@pkg:dimen/gap", "layout_height · L15")

    @Test fun compactAndCompressedSectionsPreserveEvidenceAndCoverage() {
        for (size in listOf(1, 600)) {
            val xml = MarkupPart(List(size) { use }, partial = true, truncated = false)
            val data = markupCodec.encode(xml)!!
            assertEquals(xml, markupCodec.decode(data))
            assertNull(markupCodec.decode(data.copyOf(data.size / 2)))
        }
        val dex = BytecodePart(listOf(ClassPart(42, "La;", "a", true, listOf(
            MemberPart(true, 8, "f(I)I", true, false, true, listOf(
                Use(Relation.CALL, "method/Lb;->g(I)I", "Overlay · L3"))),
            MemberPart(false, 4, "flag:Z", false, false, false, emptyList())
        ))), partial = false, truncated = true)
        assertEquals(dex, bytecodeCodec.decode(bytecodeCodec.encode(dex)!!))
        val so = LibraryPart("arm64-v8a", "arm64-v8a/183/64", listOf("libx.so"), listOf("libm.so"),
            listOf("Java_a_f"), true)
        assertEquals(so, libraryCodec.decode(libraryCodec.encode(so)!!))
    }

    @Test fun resourceAliasesVariantsAndTextSurviveReopening() {
        val rows = listOf(
            ResourceEntry(13, "pkg", "string", "title", Config(0, 0), ResourceValue(3, 0, "示例"), 77),
            ResourceEntry(13, "pkg", "string", "title", Config(480, 26, true), ResourceValue(1, 14, null), 83)
        )
        val data = resourceCodec.encode(ResourceTable(rows, partial = true))!!
        val table = resourceCodec.decode(data)!!
        assertTrue(table.partial)
        assertEquals(rows, table.entries)
        assertEquals(13, table.reference(ResourceValue(3, 0, "@pkg:string/title")))
        assertEquals(14, table.entries.last().value.reference)
        assertEquals(rows.last().variant, table.entries.last().variant)
    }

    @Test fun corruptCountsLengthsTrailingDataAndOversizedStringsAreMisses() {
        val data = markupCodec.encode(MarkupPart(listOf(use), false, false))!!
        assertNull(markupCodec.decode(data + 0.toByte()))
        assertNull(markupCodec.decode(data.clone().apply { this[0] = 1 }))
        assertNull(markupCodec.decode(data.clone().apply { this[4] = -1 }))
        assertNull(markupCodec.decode(data.clone().apply { this[10] = 0 }))
        assertNull(markupCodec.encode(MarkupPart(listOf(use.copy(target = "x".repeat(65536))), false, false)))
        val budget = UseBudget()
        val uses = mutableListOf<Use>()
        repeat(24577) { budget.add(uses, use.relation, use.target, use.evidence) }
        assertEquals(24576, uses.size)
        assertTrue(budget.truncated)
    }
}
