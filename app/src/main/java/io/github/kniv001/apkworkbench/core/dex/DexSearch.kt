package io.github.kniv001.apkworkbench.core.dex

import io.github.kniv001.apkworkbench.core.workspace.WindowBytes

internal enum class DexIndex {
    CLASS, STRING, METHOD, FIELD;

    fun size(h: DexHeader) = when (this) {
        CLASS -> h.classes
        STRING -> h.strings
        METHOD -> h.methods
        FIELD -> h.fields
    }
}

internal data class DexHit(val id: Int, val text: String, val truncated: Boolean)
internal data class DexBatch(val hits: List<DexHit>, val next: Int, val skipped: Int)

internal fun DexReader.indexText(table: DexIndex, id: Int): String = when (table) {
    DexIndex.CLASS -> owner(id).name
    DexIndex.STRING -> string(id)
    DexIndex.METHOD -> methodSymbol(id)
    DexIndex.FIELD -> fieldSymbol(id)
}

private fun snippet(id: Int, text: String, at: Int): DexHit {
    if (text.length <= 384) return DexHit(id, text, false)
    // A long literal may only match close to the end. Keep the match in view.
    var start = (at - 32).coerceIn(0, text.length - 382)
    var end = start + 382
    if (text[start].isLowSurrogate()) start++
    if (text[end - 1].isHighSurrogate()) end--
    val excerpt = (if (start == 0) "" else "…") + text.substring(start, end) + (if (end == text.length) "" else "…")
    return DexHit(id, excerpt, true)
}

/** One query and reusable scratch buffer per batch. Fall back to the MUTF-8 decoder
 * on any non-ASCII byte, including encoded NUL and malformed data. */
internal class AsciiNeedle(query: String) {
    private val needle = query.lowercase()
    private val prefix = IntArray(needle.length)
    private val buffer by lazy(LazyThreadSafetyMode.NONE) { ByteArray(65536) }

    init {
        require(query.isNotEmpty() && query.length <= 128 && query.all { it.code in 1..127 })
        for (i in 1 until needle.length) prefix[i] = advance(prefix[i - 1], needle[i])
    }

    private fun advance(start: Int, ch: Char): Int {
        var pos = start
        while (pos > 0 && needle[pos] != ch) pos = prefix[pos - 1]
        return if (needle[pos] == ch) pos + 1 else 0
    }

    fun match(bytes: WindowBytes, start: Int, size: Int, check: () -> Unit): Boolean? {
        val raw = buffer
        bytes.copyTo(start, raw, size)
        var matched = 0
        for (i in 0 until size) {
            if (i % 4096 == 0) check()
            val value = raw[i].toInt()
            if (value <= 0) return null
            if (matched < needle.length) {
                val c = if (value in 65..90) value + 32 else value
                matched = advance(matched, c.toChar())
            }
        }
        return matched == needle.length
    }

    fun text(size: Int) = String(buffer, 0, size, Charsets.US_ASCII)
}

internal fun DexReader.indexHit(table: DexIndex, id: Int, query: String, filter: AsciiNeedle? = null): DexHit? {
    val text = if (table == DexIndex.STRING && filter != null) readString(id, 65536, filter) ?: return null
        else indexText(table, id)
    val at = if (query.isEmpty()) 0 else text.indexOf(query, ignoreCase = true)
    return if (at < 0) null else snippet(id, text, at)
}

/** Cursor addresses the next physical ID in this table, never an ordinal in filtered results.
 * Call with a fresh, bounded reader for each batch. No class_data or code_item traversal.
 */
internal fun DexReader.search(
    table: DexIndex, query: String, offset: Int, limit: Int = 48,
): DexBatch {
    val total = table.size(header)
    dexCheck(offset in 0..total && limit in 1..48 && query.length <= 128)
    val filter = if (table == DexIndex.STRING && query.isNotEmpty() && query.all { it.code in 1..127 })
        AsciiNeedle(query) else null
    var next = offset
    var skipped = 0
    val hits = mutableListOf<DexHit>()
    while (next < total && next - offset < 512 && hits.size < limit) {
        try {
            indexHit(table, next, query, filter)?.let(hits::add)
        } catch (failure: DexFailure) {
            // Retry this ID with a new reader if the previous records spent its budget.
            // A bad ID on a fresh reader must still advance the cursor.
            if (failure.reason == DexProblem.LIMIT && !failure.recordOnly && next > offset) break
            skipped++
        }
        next++
    }
    verify()
    return DexBatch(hits, next, skipped)
}
