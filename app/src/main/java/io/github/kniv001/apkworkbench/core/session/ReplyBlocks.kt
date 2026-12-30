package io.github.kniv001.apkworkbench.core.session

/** Display projection only. The conversation and model always retain the original answer. */
internal sealed interface ReplyBlock {
    data class Text(val source: String, val literal: Boolean = false) : ReplyBlock
    sealed interface Panel : ReplyBlock { val source: String }
    data class Code(val language: String, override val source: String) : Panel
    data class Table(
        val header: List<String>,
        val rows: List<List<String>>,
        override val source: String,
    ) : Panel
}

private const val MAX_BLOCKS = 48
private const val MAX_COLUMNS = 12
private val separator = Regex(":?-+:?")

/** Split only real separators. Pipes in inline code and escaped pipes stay inside the cell. */
internal fun tableCells(line: String): List<String> {
    val row = line.trim()
    if ('|' !in row) return emptyList()
    val cells = ArrayList<String>()
    var start = if (row.startsWith('|')) 1 else 0
    var i = start
    var code = 0
    while (i < row.length) {
        when (row[i]) {
            '\\' -> if (code == 0) i++
            '`' -> {
                val first = i
                while (i + 1 < row.length && row[i + 1] == '`') i++
                val count = i - first + 1
                if (code == 0) code = count else if (code == count) code = 0
            }
            '|' -> if (code == 0) {
                cells.add(row.substring(start, i).trim())
                if (cells.size > MAX_COLUMNS) return emptyList()
                start = i + 1
            }
        }
        i++
    }
    if (start < row.length) cells.add(row.substring(start).trim())
    return cells.takeIf { it.size in 1..MAX_COLUMNS } ?: emptyList()
}

private data class Fence(val marker: String, val language: String) {
    fun closes(line: String): Boolean {
        val trimmed = line.trim()
        return trimmed.length >= marker.length && trimmed.all { it == marker[0] }
    }
}

private fun opening(line: String): Fence? {
    val trimmed = line.trimStart()
    val first = trimmed.firstOrNull() ?: return null
    if (first != '`' && first != '~') return null
    val marker = trimmed.takeWhile { it == first }
    if (marker.length < 3) return null
    val info = trimmed.substring(marker.length).trim()
    if (first == '`' && '`' in info) return null
    return Fence(marker, info.takeWhile { !it.isWhitespace() }.take(40))
}

/**
 * Consume cumulative snapshots, never a last-delta event. A skipped frame, two identical
 * tokens or a reattached item therefore produce the same blocks as replaying the stored turn.
 * Commit only newline-terminated lines while live. The unfinished line is a disposable preview.
 */
internal class ReplyStream {
    private var previous = ""
    private var done = false
    private var cursor = 0
    private var start = 0
    private var header = -1
    private var fence: Fence? = null
    private var tableHeader = emptyList<String>()
    private val rows = mutableListOf<List<String>>()
    private val ready = mutableListOf<ReplyBlock>()
    private var result = emptyList<ReplyBlock>()

    fun update(source: String, streaming: Boolean): List<ReplyBlock> {
        if (previous == source && done == !streaming) return result
        if (done || !source.startsWith(previous)) {
            ready.clear()
            cursor = 0
            reset(0)
        }
        previous = source
        done = !streaming
        while (cursor < source.length && ready.size < MAX_BLOCKS - 1) {
            val newline = source.indexOf('\n', cursor)
            if (newline < 0 && streaming) break
            val end = if (newline < 0) source.length else newline
            val next = if (newline < 0) end else end + 1
            consume(source.substring(cursor, end).removeSuffix("\r"), next)
            cursor = next
        }
        result = buildList {
            addAll(ready)
            val open = fence
            when {
                open != null -> {
                    val tail = source.substring(cursor)
                    val end = if (open.closes(tail)) cursor else source.length
                    add(ReplyBlock.Code(open.language, source.substring(start, end)))
                }
                tableHeader.isNotEmpty() -> {
                    val tail = source.substring(cursor).removeSuffix("\r")
                    val cells = tableCells(tail)
                    val snapshot = when {
                        tail.isBlank() -> rows.toList()
                        cells.size in 1..tableHeader.size -> rows + listOf(cells)
                        else -> rows + listOf(listOf(tail))
                    }
                    add(ReplyBlock.Table(tableHeader, snapshot, source.substring(start)))
                }
                else -> prose(source.length, literal = ready.size >= MAX_BLOCKS - 1)?.let { add(it) }
            }
        }
        return result
    }

    private fun reset(offset: Int) {
        start = offset
        header = -1
        fence = null
        tableHeader = emptyList()
        rows.clear()
    }

    private fun prose(end: Int, literal: Boolean = false): ReplyBlock.Text? {
        val body = previous.substring(start, end).trim('\r', '\n')
        return if (body.isBlank()) null else ReplyBlock.Text(body, literal)
    }

    private fun consume(line: String, next: Int) {
        fence?.let {
            if (it.closes(line)) {
                ready.add(ReplyBlock.Code(it.language, previous.substring(start, cursor)))
                reset(next)
            }
            return
        }
        val opening = opening(line)
        if (tableHeader.isNotEmpty()) {
            val cells = tableCells(line)
            if (opening == null && cells.size == tableHeader.size) {
                rows.add(cells)
                return
            }
            ready.add(ReplyBlock.Table(tableHeader, rows.toList(), previous.substring(start, cursor)))
            reset(cursor)
            if (ready.size >= MAX_BLOCKS - 1) return
        }
        if (opening != null || line.isBlank()) {
            prose(cursor)?.let(ready::add)
            if (ready.size >= MAX_BLOCKS - 1) {
                reset(cursor)
                return
            }
            reset(next)
            fence = opening
            return
        }
        if (header >= 0 && '-' in line) {
            val rule = tableCells(line)
            if (rule.isNotEmpty() && rule.all(separator::matches)) {
                val cells = tableCells(previous.substring(header, cursor))
                if (cells.size == rule.size) {
                    prose(header)?.let(ready::add)
                    start = header
                    if (ready.size < MAX_BLOCKS - 1) tableHeader = cells
                    return
                }
            }
        }
        header = if ('|' in line) cursor else -1
    }
}
