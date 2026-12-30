package io.github.kniv001.apkworkbench.core.jni

import io.github.kniv001.apkworkbench.BuildConfig
import io.github.kniv001.apkworkbench.core.objects.*
import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.core.workspace.*
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class JniReaderTest {
    private fun fixture(name: String) = File("src/androidTest/assets/$name").readBytes()
    private val dex = "apk/classes2.dex"
    private val arm = "apk/lib/armeabi-v7a/libbridge.so"
    private val big = "apk/lib/arm64-v8a/libbridge.so"
    private val data = linkedMapOf(
        dex to fixture("jni-probe.dex"), big to fixture("jni64.elf"), arm to fixture("jni32.elf"),
        "apk/classes.dex" to fixture("browse-probe.dex"),
    )
    private fun inspect(body: (ReadWorkspace, ProjectIndex) -> Unit) {
        if (!BuildConfig.JNI_BROWSER) return
        ReadWorkspace.open(Project("links", "demo"), MemorySource("demo", data)).use { body(it, ProjectIndex(it.snapshot)) }
    }

    @Test fun manglesUtf16AndOmitsReturnType() {
        assertEquals("foo_1bar__3Ljava_lang_String_2_00024_0d83c_0df0a", jniEscape("foo_bar/[Ljava/lang/String;$🌊"))
    }

    @Test fun overloadedLongNamesStayDistinctAndReverseLookupUsesTheExactSymbol() = inspect { ws, index ->
        val report = JniReader(ws, index).read()
        assertFalse(report.incomplete)
        val tones = report.rows.filter { it.method?.signature?.startsWith("tone(") == true }
        assertEquals(4, tones.size)
        assertTrue(tones.all { it.evidence == JniEvidence.PARAMETERS && it.method!!.ref.path == dex })
        val int = tones.first { it.method!!.static }
        assertEquals("tone(I)I", int.method!!.signature)
        assertEquals("Java_dev_probe_Bridge_tone__I", int.library!!.soSymbol)
        val forward = JniReader(ws, index).read(int.method.ref)
        assertEquals(setOf("arm64-v8a", "armeabi-v7a"), forward.rows.map { it.abi }.toSet())
        assertEquals(listOf(int), JniReader(ws, index).read(int.library).rows)
        assertEquals(2, report.rows.count { it.library?.soSymbol == "Java_dev_probe_Bridge_reset_1all___3B" })
        assertTrue(report.rows.none { it.method?.signature == "local()I" })
    }

    @Test fun ambiguousShortNamesDataAndMissingExportsAreNotConfirmed() = inspect { ws, index ->
        val rows = JniReader(ws, index).read().rows
        assertEquals(4, rows.count { it.evidence == JniEvidence.AMBIGUOUS })
        val ref = rows.first { it.evidence == JniEvidence.AMBIGUOUS }.method!!.ref
        assertTrue(JniReader(ws, index).read(ref).rows.all { it.evidence == JniEvidence.AMBIGUOUS })
        assertEquals(setOf("registered()Z", "dataOnly()I"),
            rows.filter { it.evidence == JniEvidence.UNCONFIRMED }.map { it.method!!.signature }.toSet())
        assertEquals(2, rows.count { it.evidence == JniEvidence.UNPAIRED })
        assertTrue(rows.none { it.library?.soSymbol?.endsWith("dataOnly") == true })
    }

    @Test fun scopeAndSnapshotAreNotWidenedOrReused() = inspect { ws, index ->
        val restricted = ProjectIndex(ws.snapshot, listOf(index.file(dex), index.file(big)))
        assertTrue(JniReader(ws, restricted).read().rows.none { it.library?.path == arm })
        assertThrows(IllegalArgumentException::class.java) { JniReader(ws, restricted).read(index.file(arm)) }
        assertFalse(index.accepts(index.file(dex).copy(dexMethod = 1)))
        assertFalse(index.accepts(index.file(big).copy(soSymbol = "bad")))
        assertEquals(Problem.CANCELLED, assertThrows(WorkspaceException::class.java) {
            JniReader(ws, restricted, cancelled = { true }).read()
        }.problem)
        data.remove(big)
        assertEquals(Problem.CHANGED, assertThrows(WorkspaceException::class.java) { JniReader(ws, restricted).read() }.problem)
    }

    @Test fun shortNameAndMissingAbiAreReportedSeparatelyWithoutLeakingAcrossRequests() {
        val original = "Java_dev_probe_Bridge_reset_1all___3B"
        val name = original.substringBefore("__")
        val bytes = data.getValue(arm)
        val start = bytes.toString(Charsets.ISO_8859_1).indexOf(original)
        assertTrue(start > 0)
        bytes[start + name.length] = 0
        data.remove(big)
        data[big] = fixture("palette64.elf")
        inspect { ws, index ->
            val reader = JniReader(ws, index)
            val short = reader.read().rows.single { it.evidence == JniEvidence.NAME }
            assertEquals(name, short.library!!.soSymbol)
            val forward = reader.read(short.method!!.ref)
            assertEquals(2, forward.rows.size)
            assertEquals("arm64-v8a", forward.rows.single { it.evidence == JniEvidence.UNCONFIRMED }.abi)
            assertEquals(listOf(short), reader.read(short.library).rows)
            assertEquals(2, forward.rows.size)
        }
    }

    @Test fun damagedSiblingAndMislabeledAbiKeepSeparateDiagnostics() {
        data["apk/lib/x86/libbridge.so"] = fixture("jni32.elf")
        data["apk/lib/arm64-v8a/broken.so"] = byteArrayOf(1, 2, 3)
        inspect { ws, index ->
            val result = JniReader(ws, index).read()
            assertTrue(result.incomplete)
            assertTrue(result.skipped.single().endsWith("broken.so"))
            assertTrue(result.rows.any { it.evidence == JniEvidence.ABI_MISMATCH })
            assertTrue(result.rows.any { it.evidence == JniEvidence.PARAMETERS && it.library?.path == big })
        }
    }
}
