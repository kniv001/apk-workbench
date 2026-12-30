package io.github.kniv001.apkworkbench.data

import io.github.kniv001.apkworkbench.core.edit.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.IOException

class ExportTest {
    @get:Rule val dir = TemporaryFolder()
    private val bytes = "signed bytes".toByteArray()
    private val expected = VerifiedApk(bytes.size.toLong(), digest(bytes), 3, listOf("resources.arsc"))
    private val ticket = ExportReview(EditScope("example", "snapshot"), Head(1, 1), expected, "dev.probe", "pin")
    private val file get() = dir.newFile().also { it.writeBytes(bytes) }

    private class Document(val transform: (ByteArray) -> ByteArray = { it }) : ExportDocument {
        override val name = "new.apk"
        val content = ByteArrayOutputStream()
        var discarded = false
        override fun write() = content
        override fun read() = transform(content.toByteArray()).inputStream()
        override fun discard() { discarded = true }
    }

    @Test fun reopensTheActualDocumentAndLeavesOlderExportsAlone() {
        val first = Document()
        val actual = publish(file, ticket, expected, { first }) {}
        assertEquals(expected, actual.signed)
        assertEquals(first.name, actual.name)
        for (next in listOf(Document { it.apply { this[0] = 0 } }, Document { it + 0.toByte() },
            Document { it.copyOf(2) }, Document { throw IOException() })) {
            val failure = assertThrows(EditFailure::class.java) { publish(file, ticket, expected, { next }) {} }
            assertEquals(EditIssue.EXPORT, failure.issue)
            assertTrue(next.discarded)
        }
        assertFalse(first.discarded)
        assertArrayEquals(bytes, first.content.toByteArray())
    }

    @Test fun interruptedWriteOrVersionChangeDiscardsOnlyTheNewDocument() {
        val failed = Document()
        val denied = assertThrows(EditFailure::class.java) {
            publish(file, ticket, expected, { throw SecurityException() }) {}
        }
        assertEquals(EditIssue.EXPORT, denied.issue)
        val stale = assertThrows(EditFailure::class.java) {
            publish(file, ticket, expected, { failed }) { throw EditFailure(EditIssue.STALE) }
        }
        assertEquals(EditIssue.STALE, stale.issue)
        assertTrue(failed.discarded)
    }
}
