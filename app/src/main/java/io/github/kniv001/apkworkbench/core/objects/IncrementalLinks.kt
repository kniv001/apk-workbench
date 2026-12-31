package io.github.kniv001.apkworkbench.core.objects

/** Resolve pending references in projection order. Reuse a prior binding only if
 * the operand, evidence, and *all* candidates (including aliases) still agree. */
internal class IncrementalLinks(
    private val prior: ProjectGraph?,
    private val names: Map<ObjectName, Set<ObjectKey>>,
) {
    private val positions = if (prior == null) null else HashMap<ObjectKey, Int>()
    var reused = 0
        private set

    fun bind(edge: Dependency): Dependency {
        if (prior != null) {
            val n = positions!![edge.from] ?: 0
            positions[edge.from] = n + 1
            val old = prior.outgoing[edge.from]?.getOrNull(n)
            if (old != null && old.relation == edge.relation && old.target == edge.target &&
                old.evidence == edge.evidence && old.explicit == edge.explicit &&
                (if (edge.explicit) old.to == edge.to else prior.names[edge.target] == names[edge.target])) {
                reused++
                return old
            }
        }
        if (edge.explicit) return edge
        val candidates = names[edge.target].orEmpty()
        return edge.copy(to = candidates.singleOrNull(), ambiguous = candidates.size > 1)
    }
}

internal typealias Adjacency = Map<ObjectKey, List<Dependency>>

/** Preserve the original order of witnesses, even when an edited file moved to
 * the front of a segment. Allocate edge lists only for changed buckets. */
internal fun adjacency(edges: List<Dependency>, prior: Adjacency?, forward: Boolean): Adjacency {
    if (prior == null) return if (forward) edges.groupBy { it.from }
        else edges.filter { it.to != null }.groupBy { checkNotNull(it.to) }
    val buckets = linkedMapOf<ObjectKey, List<Dependency>>()
    val counts = HashMap<ObjectKey, Int>()
    val changed = HashMap<ObjectKey, MutableList<Dependency>>()
    for (edge in edges) {
        val key = if (forward) edge.from else edge.to ?: continue
        val current = changed[key]
        if (current != null) {
            current.add(edge)
            continue
        }
        val old = prior[key]
        val pos = counts[key] ?: 0
        // Moving a declaration within its source can leave the opposite bucket identical.
        if (old != null && old.getOrNull(pos) == edge) {
            counts[key] = pos + 1
            if (pos == 0) buckets[key] = old
        } else {
            val list = ArrayList<Dependency>(pos + 1)
            if (pos > 0) list.addAll(old!!.subList(0, pos))
            list.add(edge)
            buckets[key] = list
            changed[key] = list
        }
    }
    // A removed tail has no new edge to trigger the divergence above.
    for ((key, n) in counts) {
        if (key !in changed && n < buckets.getValue(key).size) {
            buckets[key] = buckets.getValue(key).take(n)
        }
    }
    return buckets
}
