package io.github.kniv001.apkworkbench.core.edit

import com.android.tools.smali.dexlib2.iface.DexFile
import com.android.tools.smali.dexlib2.writer.io.DeferredOutputStream
import com.android.tools.smali.dexlib2.writer.io.FileDataStore
import com.android.tools.smali.dexlib2.writer.pool.DexPool
import io.github.kniv001.apkworkbench.core.apk.ApkDirectory
import io.github.kniv001.apkworkbench.core.apk.ApkHandle
import io.github.kniv001.apkworkbench.core.apk.ArchiveReader
import io.github.kniv001.apkworkbench.core.apk.MappedPages
import io.github.kniv001.apkworkbench.core.apk.PageMeter
import io.github.kniv001.apkworkbench.core.dex.DexReader
import java.io.*
import java.security.MessageDigest
import java.util.zip.Adler32
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

internal const val MEMORY_DEX = 512 * 1024

internal fun ZipFile.methodBytes(path: String): ByteArray {
    requireMethod(isMethodDex(path))
    MethodBudget.admit(getEntry(path.drop(4))?.size ?: 0L)
    return part(path.drop(4), MAX_METHOD_DEX).also { MethodMeter.current.get()?.input += it.size }
}

/** Verify the uncompressed DEX in one forward pass. Only DEFLATE needs a seekable copy. */
private fun ZipFile.checkDex(row: ZipEntry, copy: OutputStream?) {
    val crc = CRC32()
    val adler = Adler32()
    val sha = MessageDigest.getInstance("SHA-1")
    val header = ByteArray(32)
    val buffer = ByteArray(65536)
    DataInputStream(getInputStream(row)).use { input ->
        input.readFully(header)
        copy?.write(header)
        crc.update(header)
        adler.update(header, 12, 20)
        var remaining = row.size - header.size
        while (remaining > 0) {
            val n = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            requireMethod(n > 0)
            copy?.write(buffer, 0, n)
            sha.update(buffer, 0, n)
            adler.update(buffer, 0, n)
            crc.update(buffer, 0, n)
            remaining -= n
        }
        requireMethod(input.read() == -1 && row.crc == crc.value)
    }
    MethodMeter.current.get()?.input += row.size
    requireMethod((0..3).all { header[8 + it] == (adler.value ushr (8 * it)).toByte() })
    requireMethod(sha.digest().contentEquals(header.copyOfRange(12, 32)))
}

/** The reader and its eight 16 KiB pages never escape the owning transaction. */
internal fun <T> ZipFile.inspectDex(path: String, read: (DexReader) -> T): T {
    requireMethod(isMethodDex(path))
    val row = getEntry(path.drop(4)) ?: throw EditFailure(EditIssue.METHOD)
    requireMethod(row.size in 112L..MethodBudget.maxBytes())
    if (row.size <= MEMORY_DEX) return withMethodDex(methodBytes(path), read)
    fun inspect(file: File, offset: Long): T = RandomAccessFile(file, "r").use { input ->
        // The archive and the expanded file are private and stable for the entire transaction.
        val pages = MappedPages(input.channel, offset, PageMeter())
        val dex = DexReader(row.size.toInt()) { at, count ->
            MethodMeter.current.get()?.pages += count
            pages.read(at.toLong(), count, row.size)
        }
        dex.checkEditingBudget(row.size.toInt())
        read(dex)
    }
    val archive = File(name)
    if (row.method == ZipEntry.STORED) {
        val offset = ApkHandle(archive.inputStream(), "").use { handle ->
            val input = ArchiveReader(handle) {}
            val directory = ApkDirectory.parse(input) { false }
            val entry = directory.entries.single { it.path == row.name }
            requireMethod(entry.method == row.method && entry.size == row.size && entry.crc == row.crc)
            directory.payload(entry, input) { false }
        }
        checkDex(row, null)
        return inspect(archive, offset)
    }
    requireMethod(row.method == ZipEntry.DEFLATED)
    val scratch = File.createTempFile("dex-read-", ".tmp", archive.parentFile)
    try {
        scratch.outputStream().use { checkDex(row, it) }
        return inspect(scratch, 0)
    } finally {
        scratch.delete()
    }
}

/** dexlib2 seeks back to fill in headers. Bound every write, including writes at nonzero offsets. */
internal class LimitedDexStore(file: File) : FileDataStore(file) {
    override fun outputAt(offset: Int): OutputStream {
        requireMethod(offset in 0..MAX_METHOD_DEX)
        return BoundedOutput(super.outputAt(offset), MAX_METHOD_DEX - offset)
    }
}

private class BoundedOutput(out: OutputStream, private var left: Int) : FilterOutputStream(out) {
    override fun write(b: Int) {
        requireMethod(left > 0)
        out.write(b)
        left--
    }
    override fun write(bytes: ByteArray, off: Int, len: Int) {
        requireMethod(len in 0..left)
        out.write(bytes, off, len)
        left -= len
    }
}

// dexlib2 stages code until the debug section has been emitted, even with a file-backed store.
internal class CodeSpool(private val file: File) : DeferredOutputStream() {
    private val output = BoundedOutput(file.outputStream().buffered(65536), MAX_METHOD_DEX)
    override fun write(b: Int) = output.write(b)
    override fun write(bytes: ByteArray, off: Int, len: Int) = output.write(bytes, off, len)
    override fun flush() = output.flush()
    override fun close() = output.close()
    override fun writeTo(out: OutputStream) {
        close()
        file.inputStream().use { it.copyTo(out, 65536) }
    }
}

internal fun writeSpooling(store: LimitedDexStore, source: DexFile, folder: File) {
    val pool = DexPool(source.opcodes)
    for (cls in source.classes) pool.internClass(cls)
    val file = File.createTempFile("dex-code-", ".tmp", folder)
    try {
        CodeSpool(file).use { stream -> pool.writeTo(store) { stream } }
    } finally {
        file.delete()
    }
}
