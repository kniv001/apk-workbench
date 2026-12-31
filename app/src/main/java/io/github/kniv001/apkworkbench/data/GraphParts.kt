package io.github.kniv001.apkworkbench.data

import io.github.kniv001.apkworkbench.core.objects.Relation
import io.github.kniv001.apkworkbench.core.resources.*
import java.io.*
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream

/** Store local declarations and unresolved uses only. No object handles, paths to other
 * entries, graph versions or permission-dependent resolution results are serialized. */
internal data class Use(val relation: Relation, val target: String, val evidence: String)
internal data class MarkupPart(val uses: List<Use>, val partial: Boolean, val truncated: Boolean)
internal data class ClassPart(
    val index: Int, val type: String, val label: String, val changed: Boolean,
    val members: List<MemberPart>,
)
internal data class MemberPart(
    val method: Boolean, val index: Int, val signature: String, val changed: Boolean,
    val native: Boolean, val static: Boolean, val uses: List<Use>,
)
internal data class BytecodePart(val classes: List<ClassPart>, val partial: Boolean, val truncated: Boolean)
internal data class LibraryPart(
    val abi: String, val group: String, val names: List<String>, val needed: List<String>,
    val exports: List<String>, val partial: Boolean,
)

private const val MAX_RAW = 4 * 1024 * 1024

private class BoundedBuffer : ByteArrayOutputStream() {
    override fun write(b: Int) {
        if (size() >= MAX_RAW) throw IOException()
        super.write(b)
    }
    override fun write(b: ByteArray, off: Int, len: Int) {
        if (len > MAX_RAW - size()) throw IOException()
        super.write(b, off, len)
    }
}

/** A size-limited binary format. Large sections are compressed before SQLite insertion. */
internal class PartCodec<T>(
    val name: String, val write: DataOutputStream.(T) -> Unit, val read: DataInputStream.() -> T,
) {
    fun encode(value: T): ByteArray? = try {
        val raw = BoundedBuffer()
        write(DataOutputStream(raw), value)
        val output = ByteArrayOutputStream()
        val data = DataOutputStream(output)
        if (raw.size() <= 4096) {
            data.writeInt(0)
            raw.writeTo(data)
        } else {
            data.writeInt(raw.size())
            DeflaterOutputStream(data).use { raw.writeTo(it) }
        }
        output.toByteArray()
    } catch (_: IOException) { null }

    fun decode(bytes: ByteArray): T? = try {
        val input = DataInputStream(ByteArrayInputStream(bytes))
        val size = input.readInt()
        require(size in 0..MAX_RAW)
        val body = if (size == 0) input else {
            val raw = ByteArray(size)
            DataInputStream(InflaterInputStream(input)).use {
                it.readFully(raw)
                require(it.read() == -1)
            }
            DataInputStream(ByteArrayInputStream(raw))
        }
        read(body).also { require(body.available() == 0) }
    } catch (_: IOException) { null } catch (_: IllegalArgumentException) { null }
}

private fun DataInputStream.count(limit: Int) = readInt().also { require(it in 0..limit) }

private fun DataOutputStream.uses(values: List<Use>) {
    writeInt(values.size)
    for (item in values) {
        writeUTF(item.relation.name)
        writeUTF(item.target)
        writeUTF(item.evidence)
    }
}
private fun DataInputStream.uses() =
    List(count(24576)) { Use(Relation.valueOf(readUTF()), readUTF(), readUTF()) }

internal val markupCodec = PartCodec<MarkupPart>("xml", {
    uses(it.uses)
    writeBoolean(it.partial)
    writeBoolean(it.truncated)
}, { MarkupPart(uses(), readBoolean(), readBoolean()) })

internal val resourceCodec = PartCodec<ResourceTable>("arsc", { table ->
    writeBoolean(table.partial)
    writeInt(table.entries.size)
    for (row in table.entries) {
        writeInt(row.id)
        writeUTF(row.owner)
        writeUTF(row.type)
        writeUTF(row.name)
        writeInt(row.config.dpi)
        writeInt(row.config.sdk)
        writeBoolean(row.config.other)
        writeInt(row.offset)
        writeInt(row.value.type)
        writeInt(row.value.data)
        writeBoolean(row.value.text != null)
        row.value.text?.let { writeUTF(it) }
    }
}, {
    val partial = readBoolean()
    val entries = List(count(100000)) {
        val id = readInt()
        val owner = readUTF()
        val type = readUTF()
        val name = readUTF()
        val config = Config(readInt(), readInt(), readBoolean())
        val offset = readInt()
        val value = ResourceValue(readInt(), readInt(), if (readBoolean()) readUTF() else null)
        ResourceEntry(id, owner, type, name, config, value, offset)
    }
    ResourceTable(entries, partial)
})

internal val bytecodeCodec = PartCodec<BytecodePart>("dex", { code ->
    writeInt(code.classes.size)
    for (owner in code.classes) {
        writeInt(owner.index)
        writeUTF(owner.type)
        writeUTF(owner.label)
        writeBoolean(owner.changed)
        writeInt(owner.members.size)
        for (member in owner.members) {
            writeBoolean(member.method)
            writeInt(member.index)
            writeUTF(member.signature)
            writeBoolean(member.changed)
            writeBoolean(member.native)
            writeBoolean(member.static)
            uses(member.uses)
        }
    }
    writeBoolean(code.partial)
    writeBoolean(code.truncated)
}, {
    val classes = List(count(384)) {
        ClassPart(readInt(), readUTF(), readUTF(), readBoolean(), List(count(384)) {
            MemberPart(readBoolean(), readInt(), readUTF(), readBoolean(), readBoolean(), readBoolean(), uses())
        })
    }
    BytecodePart(classes, readBoolean(), readBoolean())
})

internal val libraryCodec = PartCodec<LibraryPart>("elf", { lib ->
    writeUTF(lib.abi)
    writeUTF(lib.group)
    for (list in listOf(lib.names, lib.needed, lib.exports)) {
        writeInt(list.size)
        list.forEach(::writeUTF)
    }
    writeBoolean(lib.partial)
}, {
    val abi = readUTF()
    val group = readUTF()
    fun items() = List(count(128)) { readUTF() }
    LibraryPart(abi, group, items(), items(), items(), readBoolean())
})
