package io.github.kniv001.apkworkbench.core.resources

import io.github.kniv001.apkworkbench.core.edit.*
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal const val TABLE_FILE = "apk/resources.arsc"
internal fun requireResource(ok: Boolean) = checkEdit(ok, EditIssue.RESOURCE)

internal fun ResourceEntry.isImage() = type in setOf("mipmap", "drawable") && value.type == 3 &&
    value.text?.startsWith("res/") == true && !value.text.endsWith(".xml")

internal fun ResourceEntry.dataOffset(original: ByteArray): Int {
    val chunk = Chunk(original)
    val compact = chunk.short(offset + 2) and 8 != 0
    return offset + 4 + if (compact) 0 else chunk.short(offset)
}

internal fun ResourceEntry.editKey(): String? {
    if (config.other || offset <= 0) return null
    if (!(type == "dimen" && value.type == 5 || type == "color" && value.type in 28..31 || isImage())) return null
    return "${id.hexId()} · $key · ${config.label} #$offset"
}

internal fun XmlAttribute.editKey(table: ResourceTable): String? {
    if (offset < 0 || namespace != ANDROID_NS) return null
    val literal = value.type == 5 || value.type in 28..31
    val supportedRef = value.reference?.let { id ->
        table.byId[id]?.any { it.type == "dimen" && it.value.type == 5 || it.type == "color" && it.value.type in 28..31 }
    } == true
    return if (literal || supportedRef) "$displayName #$offset" else null
}

internal fun ResourceValue.editText() = when (type) {
    5 -> label.replace(Regex("\\.0(?=[a-z])"), "")
    3 -> text.orEmpty()
    else -> label
}

/** Only change a fixed-size typed value. Never insert a pool string or shift a chunk. */
private fun scalar(text: String, original: ResourceValue): ResourceValue {
    if (original.type in 28..31) {
        requireResource(text.matches(Regex("#[0-9a-fA-F]{8}")))
        return ResourceValue(28, text.drop(1).toUInt(16).toInt())
    }
    val units = listOf("px", "dp", "sp", "pt", "in", "mm")
    val unit = units.indexOf(text.takeLast(2))
    requireResource(original.type == 5 && unit >= 0 && text.matches(Regex("-?[0-9]{1,7}(\\.[0-9]{1,6})?[a-z]{2}")))
    val number = text.dropLast(2).toDouble()
    for (radix in intArrayOf(0, 3, 2, 1)) {
        val scaled = number * (1 shl intArrayOf(0, 7, 15, 23)[radix])
        if (scaled in -8388608.0..8388607.0 && scaled.toInt().toDouble() == scaled) {
            return ResourceValue(5, (scaled.toInt() shl 8) or (radix shl 4) or unit)
        }
    }
    throw EditFailure(EditIssue.RESOURCE)
}

internal fun XmlNode.attributesByKey(): Map<String, XmlAttribute> = buildMap {
    walk { node -> node.attributes.forEach { put("${it.displayName} #${it.offset}", it) } }
}

private fun ResourceTable.typed(attr: XmlAttribute, text: String): ResourceValue {
    val old = attr.value.reference?.let { id ->
        val matches = byId[id].orEmpty()
        requireResource(matches.isNotEmpty() && (matches.all { it.value.type == 5 } ||
            matches.all { it.value.type in 28..31 }))
        matches.first().value
    } ?: attr.value
    return scalar(text, old)
}

internal fun ResourceTable.imageChoices() = entries.asSequence().filter { it.isImage() }
    .mapNotNull { it.value.text }.distinct().toList()

private fun ResourceTable.typed(row: ResourceEntry, text: String): ResourceValue {
    if (!row.isImage()) return scalar(text, row.value)
    return entries.firstOrNull { it.isImage() && it.value.text == text }?.value ?: throw EditFailure(EditIssue.RESOURCE)
}

/** Verify identities from the parsed original, not an offset or a value type supplied by a caller. */
internal fun patchTable(bytes: ByteArray, changes: List<Draft>): ByteArray {
    if (changes.isEmpty()) return bytes
    val table = resourceTable(bytes)
    val result = bytes.copyOf()
    val output = ByteBuffer.wrap(result).order(ByteOrder.LITTLE_ENDIAN)
    val expected = table.entries.toMutableList()
    val slots = hashSetOf<Int>()
    for (edit in changes) {
        val i = table.entries.indexOfFirst { it.editKey() == edit.field }
        requireResource(i >= 0 && slots.add(i) && edit.path == TABLE_FILE)
        val row = table.entries[i]
        requireResource(table.byId.getValue(row.id).count { it.config == row.config } == 1)
        val value = table.typed(row, edit.text)
        val address = row.dataOffset(bytes)
        requireResource(address >= 4 && address <= bytes.size - 4 && output.getInt(address) == row.value.data)
        // In a compact entry the type occupies the high byte of flags, just before the data.
        requireResource(output.get(address - 1).toInt() and 255 == row.value.type)
        output.put(address - 1, value.type.toByte())
        output.putInt(address, value.data)
        expected[i] = row.copy(value = value)
    }
    // A deduplicated storage word must not modify a second ID.
    requireResource(resourceTable(result).entries == expected)
    return result
}

internal fun patchXml(bytes: ByteArray, changes: List<Draft>, table: ResourceTable): ByteArray {
    if (changes.isEmpty()) return bytes
    val original = binaryXml(bytes).attributesByKey()
    val expected = original.toMutableMap()
    val result = bytes.copyOf()
    val output = ByteBuffer.wrap(result).order(ByteOrder.LITTLE_ENDIAN)
    for (edit in changes) {
        val attr = original[edit.field] ?: throw EditFailure(EditIssue.RESOURCE)
        requireResource(attr.editKey(table) == edit.field && edit.path.startsWith("apk/res/") && edit.path.endsWith(".xml"))
        val value = table.typed(attr, edit.text)
        output.putInt(attr.offset + 8, -1)
        output.put(attr.offset + 15, value.type.toByte())
        output.putInt(attr.offset + 16, value.data)
        expected[edit.field] = attr.copy(value = value)
    }
    requireResource(binaryXml(result).attributesByKey() == expected)
    return result
}
