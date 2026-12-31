package io.github.kniv001.apkworkbench.core.objects

import io.github.kniv001.apkworkbench.core.apk.ApkSource
import io.github.kniv001.apkworkbench.core.edit.*
import io.github.kniv001.apkworkbench.core.workspace.*

/** A read capability for one committed lineage. No draft shelf, editor, database or writer escapes. */
internal class ProjectOverlay private constructor(
    val scope: EditScope, val head: Head, private val changes: Map<String, List<Draft>>,
    private val current: () -> Boolean,
) {
    val paths get() = changes.keys
    fun at(path: String) = changes[path].orEmpty()
    fun verify() {
        if (!current()) throw WorkspaceException(Problem.CHANGED)
    }

    fun checkSource(ws: ReadWorkspace, paths: Set<String>, cancelled: () -> Boolean) {
        require(ws.snapshot.id.editScope() == scope)
        verify()
        val affected = changes.filterKeys { it in paths }
        val compiled = affected.values.flatten().filter { it.field.isNotEmpty() }
        if (compiled.isNotEmpty()) {
            val source = ws.indexedSource as? ApkSource ?: throw WorkspaceException(Problem.CHANGED)
            val sha = source.fingerprint(cancelled = cancelled)
            if (compiled.any { it.origin != sha }) throw WorkspaceException(Problem.CHANGED)
        }
        for ((path, edits) in affected) {
            val text = edits.singleOrNull { it.field.isEmpty() } ?: continue
            if (cancelled()) throw WorkspaceException(Problem.CANCELLED)
            val entry = ws.snapshot.entries.singleOrNull { it.ref.path == path && it.editable() }
            if (entry == null || digest(ws.freshBytes(entry)) != text.origin) throw WorkspaceException(Problem.CHANGED)
        }
    }

    companion object {
        fun original(snapshot: SnapshotId) = ProjectOverlay(snapshot.editScope(), Head(), emptyMap()) { true }
        fun committed(book: EditBook, current: () -> Boolean = { true }): ProjectOverlay {
            book.verify()
            return ProjectOverlay(book.scope, book.head, book.overlay.groupBy { it.path }, current)
        }
    }
}

/** The display namespace belongs to a module, never to a Java package or a filesystem root. */
internal data class ObjectName(val namespace: String, val local: String) {
    override fun toString() = "$namespace:$local"

    companion object {
        private val module = Regex("[a-z][a-z0-9_]{0,47}")
        fun parse(raw: String, caller: String = "base"): ObjectName? {
            if (raw.length !in 3..2112 || raw.any { it.isISOControl() }) return null
            // A DEX field descriptor may have its own colon after the object kind.
            val slash = raw.indexOf('/')
            val split = raw.indexOf(':').takeIf { it >= 0 && (slash < 0 || it < slash) }
            val ns = split?.let { raw.take(it) } ?: caller
            val value = split?.let { raw.substring(it + 1) } ?: raw
            val local = if (value.length == 10 && value.startsWith("0x") && value.drop(2).toUIntOrNull(16) != null)
                "resource/" + value.lowercase() else value
            if (!module.matches(ns) || local.indexOf('/') <= 0 || local.endsWith('/')) return null
            return ObjectName(ns, local)
        }
    }
}

internal data class ObjectKey(val scope: EditScope, val name: ObjectName, val path: String)
internal enum class Relation { CONTAINS, VARIANT, COMPONENT, ATTRIBUTE, ALIAS, FILE, CALL, READ, WRITE, JNI, NEEDED }
internal data class ProjectObject(
    val key: ObjectKey, val head: Head, val label: String, val detail: String, val changed: Boolean, val origin: IndexRef,
) {
    val address get() = key.name.toString()
}
internal data class Dependency(
    val from: ObjectKey, val relation: Relation, val target: ObjectName, val to: ObjectKey?,
    val evidence: String, val ambiguous: Boolean,
)

/** No first-match fallback for duplicate declarations. A null endpoint is not a navigable edge. */
internal class ProjectGraph(
    val head: Head, val nodes: Map<ObjectKey, ProjectObject>, val edges: List<Dependency>,
    val incomplete: Boolean, val deferred: Set<String>, private val names: Map<ObjectName, Set<ObjectKey>>,
    val window: Int, val more: Boolean, private val support: Set<ObjectKey>,
) {
    val outgoing = edges.groupBy { it.from }
    // Ownership belongs in the impact closure, but is not an extra use of a symbol.
    private val reverse = edges.filter { it.to != null }.groupBy { checkNotNull(it.to) }
    val incoming = reverse.mapValues { (_, edges) -> edges.filter { it.relation != Relation.CONTAINS } }
    fun resolve(address: String, caller: String = "base"): List<ProjectObject> {
        val name = ObjectName.parse(address, caller) ?: return emptyList()
        val matches = names[name] ?: names[name.copy(local = "res/" + name.local)]
        return matches.orEmpty().map(nodes::getValue)
    }

    fun search(query: String, changes: Boolean = false, includeAnchor: Boolean = false): List<ProjectObject> {
        val text = query.trim()
        val exact = if (text.isBlank()) emptyList() else resolve(text)
        return (exact.ifEmpty { nodes.values }).filter { obj ->
            if (obj.key in support && (!includeAnchor || exact.isEmpty())) return@filter false
            (!changes || obj.changed) && (exact.isNotEmpty() || text.isEmpty() ||
                obj.address.contains(text, true) || obj.label.contains(text, true) || obj.key.path.contains(text, true))
        }
    }

    /** Iterative, cycle safe. Reverse closure includes owners through containment. */
    fun impact(start: ObjectKey): Set<ObjectKey> {
        require(start in nodes)
        val seen = linkedSetOf(start)
        val queue = ArrayDeque<ObjectKey>()
        queue.add(start)
        while (queue.isNotEmpty()) {
            for (edge in reverse[queue.removeFirst()].orEmpty()) if (seen.add(edge.from)) queue.add(edge.from)
        }
        seen.remove(start)
        return seen
    }
}

internal class GraphBuilder(private val index: ProjectIndex) {
    private val objects = linkedMapOf<ObjectKey, ProjectObject>()
    private val names = mutableMapOf<ObjectName, MutableSet<ObjectKey>>()
    private val pending = mutableListOf<Dependency>()
    private var characters = 0
    var incomplete = false

    private fun admit(count: Int): Boolean {
        if (count > 6144 || characters + count > 768 * 1024) {
            incomplete = true
            return false
        }
        characters += count
        return true
    }

    fun add(
        origin: IndexRef, local: String, label: String, detail: String = "", changed: Boolean = false,
        alias: String? = null, namespace: String = "base",
    ): ObjectKey? {
        val path = requireNotNull(origin.path)
        require(index.accepts(origin) && path in index.visiblePaths)
        val name = ObjectName.parse(local, namespace)
        if (name == null || name.namespace != namespace || namespace in setOf("host", "android") ||
            objects.size >= 4096 || !admit(local.length + label.length + detail.length + (alias?.length ?: 0))) {
            incomplete = true
            return null
        }
        val key = ObjectKey(index.overlay.scope, name, path)
        if (key in objects) { incomplete = true; return null }
        objects[key] = ProjectObject(key, index.overlay.head, label, detail, changed, origin)
        names.getOrPut(name) { linkedSetOf() }.add(key)
        alias?.let { ObjectName.parse(it, namespace) }?.takeIf { it.namespace == namespace }?.let {
            names.getOrPut(it) { linkedSetOf() }.add(key)
        }
        return key
    }

    fun link(from: ObjectKey, relation: Relation, target: String, evidence: String = "", exact: ObjectKey? = null) {
        val name = ObjectName.parse(target, from.name.namespace)
        if (name == null || pending.size >= 8192 || !admit(target.length + evidence.length)) {
            incomplete = true
            return
        }
        require(from in objects && (exact == null || exact in objects && exact.name == name))
        pending += Dependency(from, relation, name, exact, evidence, false)
    }

    fun contains(file: ObjectKey, child: ObjectKey) = link(file, Relation.CONTAINS, child.name.toString(), exact = child)

    fun build(
        deferred: Set<String> = emptySet(), window: Int = 0, more: Boolean = false,
        support: Set<ObjectKey> = emptySet(),
    ): ProjectGraph {
        val edges = pending.map { edge ->
            val candidates = names[edge.target].orEmpty()
            if (edge.to != null) edge else edge.copy(to = candidates.singleOrNull(), ambiguous = candidates.size > 1)
        }
        return ProjectGraph(index.overlay.head, objects.toMap(), edges, incomplete || more || window > 0 || deferred.isNotEmpty(),
            deferred.toSet(), names.mapValues { it.value.toSet() }, window, more, support.toSet())
    }
}
