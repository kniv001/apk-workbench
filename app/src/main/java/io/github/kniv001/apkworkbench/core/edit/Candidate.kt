package io.github.kniv001.apkworkbench.core.edit

import io.github.kniv001.apkworkbench.core.apk.*
import io.github.kniv001.apkworkbench.core.resources.*
import java.io.*
import java.security.MessageDigest
import java.util.zip.*

internal data class VerifiedApk(val bytes: Long, val sha256: String, val checked: Int, val changed: List<String>)

private fun verify(ok: Boolean) = checkEdit(ok, EditIssue.CANDIDATE)
private val signature = Regex("META-INF/(MANIFEST\\.MF|[^/]+\\.(SF|RSA|DSA|EC)|SIG-[^/]+)", RegexOption.IGNORE_CASE)

private class Counter(private val out: OutputStream) : OutputStream() {
    var length = 0L
    override fun write(b: Int) { out.write(b); length++ }
    override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len); length += len }
    override fun close() = out.close()
}

internal fun InputStream.hashTo(output: OutputStream? = null, expected: Long): String {
    val hash = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(65536)
    var total = 0L
    while (true) {
        val n = read(buffer)
        if (n < 0) break
        total += n
        verify(n > 0 && total <= expected)
        output?.write(buffer, 0, n)
        hash.update(buffer, 0, n)
    }
    verify(total == expected)
    return hash.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
}

/** Private unsigned intermediate. Never carry over the original APK's signing records. */
internal fun buildCandidate(source: File, temp: File, changes: List<Draft>) {
    verify(source.canonicalFile != temp.canonicalFile && changes.isNotEmpty())
    ZipFile(source).use { archive ->
        val patches = ResourceSet(archive, changes)
        val paths = changes.groupBy { it.path }
        changes.forEach { patches.checkImage(it) }
        val counter = Counter(temp.outputStream().buffered())
        ZipOutputStream(counter).use { out ->
            for (item in archive.entries().asSequence()) {
                val name = item.name
                if (signature.matches(name)) continue
                val path = "apk/$name"
                val bytes = paths[path]?.let { fields ->
                    if (isMethodDex(path)) archive.writeMethods(path, fields) else patches.bytes(path)
                }
                val row = ZipEntry(name)
                row.time = 946684800000L
                val table = path == TABLE_FILE
                if (table || item.method == ZipEntry.STORED) {
                    row.method = ZipEntry.STORED
                    row.size = bytes?.size?.toLong() ?: item.size
                    row.compressedSize = row.size
                    row.crc = if (bytes == null) item.crc else CRC32().apply { update(bytes) }.value
                    val alignment = if (name.startsWith("lib/") && name.endsWith(".so")) 16384 else 4
                    val gap = ((-counter.length - 30 - name.toByteArray().size - 4) and (alignment - 1L)).toInt()
                    row.extra = byteArrayOf(0x35, 0xd9.toByte(), gap.toByte(), (gap ushr 8).toByte()) + ByteArray(gap)
                }
                out.putNextEntry(row)
                if (bytes != null) out.write(bytes)
                else archive.getInputStream(item).use { it.hashTo(out, item.size) }
                out.closeEntry()
            }
        }
    }
}

private fun checkContainer(file: File, signed: Boolean) {
    ApkHandle(file.inputStream(), "").use { handle ->
        val input = ArchiveReader(handle) {}
        val directory = ApkDirectory.parse(input) { false }
        verify(directory.entries.sumOf { it.size } <= 256L * 1024 * 1024)
        for (row in directory.entries) {
            val start = directory.payload(row, input) { false }
            if (row.path == "resources.arsc") verify(row.method == 0 && start % 4 == 0L)
            if (row.path.startsWith("lib/") && row.path.endsWith(".so") && row.method == 0) {
                verify(start % 16384 == 0L)
            }
        }
        val footer = input.read(input.length - 22, 22) { false }
        verify(footer.u32(0) == 0x06054b50L && footer.u16(20) == 0)
        val central = footer.u32(16)
        verify((input.read(central - 16, 16) { false }.decodeToString() == "APK Sig Block 42") == signed)
    }
}

/** Independently mask only the selected typed fields and compare everything else, including pools and padding. */
private fun verifyRange(path: String, fields: List<Draft>, baseline: ResourceSet, actual: ResourceSet) {
    val old = baseline.bytes(path)
    val bytes = actual.bytes(path)
    verify(old.size == bytes.size)
    val restored = bytes.copyOf()
    if (path == TABLE_FILE) {
        val targets = fields.map { it.field }.toSet()
        val entries = baseline.table.entries
        val parsed = actual.table.entries
        verify(parsed.size == entries.size)
        entries.forEachIndexed { index, row ->
            val after = parsed[index]
            if (row.editKey() !in targets) verify(after == row)
            else {
                verify(after.copy(value = row.value) == row)
                val at = row.dataOffset(old)
                old.copyInto(restored, at - 1, at - 1, at + 4)
            }
        }
    } else {
        val xml = binaryXml(old).attributesByKey()
        for (draft in fields) {
            val attr = xml[draft.field] ?: throw EditFailure(EditIssue.CANDIDATE)
            verify(attr.editKey(baseline.table) == draft.field)
            val at = attr.offset
            verify(bytes.u32(at + 8) == 0xffffffffL)
            old.copyInto(restored, at + 8, at + 8, at + 12)
            old.copyInto(restored, at + 15, at + 15, at + 20)
        }
    }
    verify(restored.contentEquals(old))
}

/** Reopen both files. The verifier never trusts the writer's offsets, output buffer or list of entries. */
internal fun verifyCandidate(source: File, file: File, changes: List<Draft>, signed: Boolean = false): VerifiedApk {
    checkContainer(file, signed)
    val changed = mutableListOf<String>()
    var count = 0
    ZipFile(source).use { original ->
        ZipFile(file).use { apk ->
            val names = original.entries().asSequence().map { it.name }.filterNot(signature::matches).toSet()
            verify(names == apk.entries().asSequence().map { it.name }.toSet() && names.size == apk.size())
            val selected = changes.groupBy { it.path.removePrefix("apk/") }
            verify(names.containsAll(selected.keys))
            val originalSet = ResourceSet(original, emptyList())
            val actualSet = ResourceSet(apk, emptyList())
            for (name in names) {
                val old = original.getEntry(name)
                val new = apk.getEntry(name)
                val fields = selected[name]
                if (fields != null && isMethodDex("apk/$name")) {
                    if (verifyMethods(original, apk, "apk/$name", fields)) changed += name
                    continue
                }
                verify(old.size == new.size)
                if (fields == null) {
                    val before = original.getInputStream(old).use { it.hashTo(expected = old.size) }
                    val after = apk.getInputStream(new).use { it.hashTo(expected = new.size) }
                    verify(before == after && old.crc == new.crc)
                    count++
                    continue
                }
                val path = "apk/$name"
                val data = actualSet.bytes(path)
                verifyRange(path, fields, originalSet, actualSet)
                if (!data.contentEquals(originalSet.bytes(path))) changed += name
                val xml = if (path == TABLE_FILE) null else binaryXml(data).attributesByKey()
                for (field in fields) {
                    val observed = if (xml != null) xml[field.field]?.value else
                        actualSet.table.entries.singleOrNull { it.editKey() == field.field }?.value
                    verify(observed != null)
                    val value = requireNotNull(observed)
                    val expected = field.text
                    when (value.type) {
                        5 -> verify(value.label.takeLast(2) == expected.takeLast(2) &&
                            value.label.dropLast(2).toDouble() == expected.dropLast(2).toDouble())
                        3 -> { verify(value.text == expected); actualSet.checkImage(field) }
                        in 28..31 -> verify(value.label.equals(expected, ignoreCase = true))
                        else -> throw EditFailure(EditIssue.CANDIDATE)
                    }
                }
            }
        }
    }
    return VerifiedApk(file.length(), file.inputStream().use { it.hashTo(expected = file.length()) }, count, changed)
}
