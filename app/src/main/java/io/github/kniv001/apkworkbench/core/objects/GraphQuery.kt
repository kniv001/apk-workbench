package io.github.kniv001.apkworkbench.core.objects

import io.github.kniv001.apkworkbench.core.edit.digest

internal enum class GraphMode { SEARCH, CHANGES, OUTGOING, INCOMING, IMPACT, CLOSURE;
    val across get() = this == IMPACT || this == CLOSURE
}
internal data class GraphQuery(val text: String, val mode: GraphMode, val path: String = "")
internal data class GraphRow(val obj: ProjectObject?, val edge: Dependency? = null, val hop: GraphHop? = null)
internal data class GraphPage(
    val matches: Int, val target: ProjectObject?, val total: Int, val rows: List<GraphRow>, val next: Int?, val traversal: Traversal? = null,
)

/** A result page and an input window have different limits. A window can have zero matching rows. */
internal fun ProjectGraph.page(query: GraphQuery, offset: Int, limit: Int, cancelled: () -> Boolean = { false }): GraphPage {
    require(offset >= 0 && limit in 1..128)
    val links = query.mode != GraphMode.SEARCH && query.mode != GraphMode.CHANGES
    // A missing canonical address must never bind to a longer address by substring.
    val exact = query.mode.across && query.text.trim().startsWith("base:")
    val matches = if (exact) resolve(query.text.trim())
        else search(query.text, query.mode == GraphMode.CHANGES, includeAnchor = links)
    val found = matches.filter {
        query.path.isEmpty() || query.path == it.key.path
    }
    val target = found.singleOrNull()
    val key = target?.key
    fun <T> portion(list: List<T>, convert: (T) -> GraphRow): GraphPage {
        val start = offset.coerceAtMost(list.size)
        val end = minOf(start + limit, list.size)
        return GraphPage(found.size, target, list.size, list.subList(start, end).map(convert), end.takeIf { it < list.size })
    }
    if (key == null) return portion(found) { GraphRow(it) }
    return when (query.mode) {
        GraphMode.SEARCH, GraphMode.CHANGES -> portion(found) { GraphRow(it) }
        GraphMode.OUTGOING -> portion(outgoing[key].orEmpty()) { GraphRow(it.to?.let(nodes::getValue), it) }
        GraphMode.INCOMING -> portion(incoming[key].orEmpty()) { GraphRow(nodes.getValue(it.from), it) }
        GraphMode.IMPACT, GraphMode.CLOSURE -> {
            val walk = traverse(key, query.mode == GraphMode.CLOSURE, cancelled)
            portion(walk.steps) { GraphRow(nodes.getValue(it.key), it.edge, it) }.copy(traversal = walk)
        }
    }
}

internal const val MAX_GRAPH_WINDOW = 100_000

/** A cursor is a position, never a capability. Every resume still rebuilds from the authorized index. */
internal class GraphCursor(index: ProjectIndex, query: GraphQuery) {
    private val binding = digest(buildString {
        fun part(s: String) { append(s.length).append(':').append(s) }
        part(index.overlay.scope.binding)
        part(index.turnRevision)
        part(query.mode.name)
        if (query.mode.across) part("across-v1")
        part(query.text)
        part(query.path)
        index.scope.map { it.key }.sorted().forEach(::part)
    }.toByteArray())

    fun token(window: Int, offset: Int): String {
        val pos = "$window.$offset"
        return pos + "." + digest("$binding/$pos".toByteArray()).take(24)
    }

    fun position(value: String): Pair<Int, Int>? {
        val parts = value.takeIf { it.length <= 48 }?.split('.') ?: return null
        if (parts.size != 3) return null
        val w = parts[0].toIntOrNull()?.takeIf { it in 0..MAX_GRAPH_WINDOW } ?: return null
        val n = parts[1].toIntOrNull()?.takeIf { it in 0..MAX_GRAPH_OBJECTS } ?: return null
        return if (token(w, n) == value) w to n else null
    }
}
