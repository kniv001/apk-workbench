package io.github.kniv001.apkworkbench.core.dex

import java.io.File
import java.util.zip.ZipFile
import org.junit.Assert.*
import org.junit.Test

class SmaliCodeTest {
    private fun dex(sample: String) = ZipFile(File("src/androidTest/assets/$sample-probe.apk")).use { file ->
        val bytes = file.getInputStream(file.getEntry("classes2.dex")).use { it.readBytes() }
        DexReader(bytes.size) { at, count -> bytes.copyOfRange(at, at + count) }
    }

    @Test fun methodNamesLiteralsOverloadsAndSavedBodies() {
        val dex = dex("method")
        val members = dex.detail(0).members.filter { it.method && it.codeOffset != 0 }
        val method = members.single { it.signature == "score(I)I" }
        val score = dex.smali(method)
        assertTrue(score, score.contains(".method public static score(I)I"))
        assertTrue(score, score.contains("add-int/lit8") && score.contains(", 2") && score.endsWith(".end method"))
        assertTrue(dex.smali(members.single { it.signature == "score()I" }).contains("42"))
        assertTrue(dex.smali(members.single { it.signature == "title()Ljava/lang/String;" }).contains("\"Method Probe\""))
        assertTrue(dex.smali(method, ".locals 1\nreturn p0").contains(".locals 1"))
        assertEquals(score, dex.smali(method))
    }

    @Test fun canReadRealCallsAndBranches() {
        for (file in listOf("method", "flow", "dispatch")) {
            val dex = dex(file)
            val output = (0 until dex.header.classes).flatMap { dex.detail(it).members }
                .filter { it.codeOffset != 0 }.map { dex.smali(it) }
            assertTrue(output.any { it.contains("invoke-direct") })
            assertTrue(output.all { it.startsWith(".method ") && it.endsWith(".end method") })
        }
    }

    @Test fun invalidOffsetsAndUnknownOpcodesAreNotCachedAsCode() {
        val dex = dex("method")
        val member = dex.detail(0).members.single { it.signature == "score(I)I" }
        assertThrows(DexFailure::class.java) { dex.smali(member.copy(codeOffset = 0)) }
        val bytes = ZipFile(File("src/androidTest/assets/method-probe.apk")).use { file ->
            file.getInputStream(file.getEntry("classes2.dex")).readBytes()
        }
        bytes[member.codeOffset + 16] = 0x3e
        assertThrows(DexFailure::class.java) {
            DexReader(bytes.size) { at, count -> bytes.copyOfRange(at, at + count) }.smali(member)
        }
    }
}
