package io.github.kniv001.apkworkbench.data

import io.github.kniv001.apkworkbench.core.apk.ApkSource
import io.github.kniv001.apkworkbench.core.dex.*
import io.github.kniv001.apkworkbench.core.edit.*
import io.github.kniv001.apkworkbench.core.elf.*
import io.github.kniv001.apkworkbench.core.objects.*
import io.github.kniv001.apkworkbench.core.resources.*
import io.github.kniv001.apkworkbench.core.workspace.*
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/** One bounded projection per user request. Never open a neighbour outside the caller's grant. */
internal class ProjectGraphReader(
    val ws: ReadWorkspace, val index: ProjectIndex, val cancelled: () -> Boolean = { false },
    private val allowed: ((String) -> Boolean)? = null,
    private val expanded: Set<String> = emptySet(),
    private val focus: String? = null,
    private val priority: Set<String> = expanded,
    cacheFile: File? = (ws.indexedSource as? ApkSource)?.dependencyCache,
    reuse: Boolean = true,
) {
    var graph = GraphBuilder(index)
        private set
    private var segments = 0
    val layer = index.overlay
    val parts = DependencyIndex(cacheFile, layer, ::check)
    private val fullScope = index.scope.isEmpty() && allowed == null
    val files by lazy {
        if (fullScope) index.byPath else index.visible.filter { allowed?.invoke(it.ref.path) != false }.associateBy { it.ref.path }
    }
    private val enableLive = reuse && cacheFile != null && cacheFile == (ws.indexedSource as? ApkSource)?.dependencyCache
    private var readFailure = false

    private data class Selection(
        val scope: EditScope, val generation: Long, val visible: Set<String>?, val jni: Boolean,
        val expanded: Set<String>, val priority: Set<String>, val focus: String?,
    )
    private data class Materialized(
        val selection: Selection, val contents: Map<String, String>, val graph: ProjectGraph,
        val xml: Map<String, ObjectKey>,
    )
    private class JoinedSlot {
        val latest = AtomicReference<Materialized?>()
    }
    val roots = mutableMapOf<String, ObjectKey>()

    fun check() {
        if (cancelled()) throw WorkspaceException(Problem.CANCELLED)
    }

    fun attempt(block: () -> Unit) {
        check()
        try {
            block()
            return
        } catch (_: DexFailure) {
        } catch (_: ElfFailure) {
        } catch (_: DecodeFailure) {
        } catch (_: EditFailure) {
        } catch (e: WorkspaceException) {
            if (e.problem !in setOf(Problem.APK_ENTRY, Problem.APK_METHOD, Problem.APK_PREFIX,
                    Problem.LIMIT, Problem.RANGE, Problem.NOT_SEEKABLE)) throw e
        }
        readFailure = true
        graph.incomplete = true
    }

    private val replayable = mutableMapOf<String, ObjectKey>()
    private val deferred = linkedSetOf<String>()
    private var remainingCode = 12L * 1024 * 1024

    private fun loadCode(entry: Entry): Boolean {
        val path = entry.ref.path
        val explicit = path in expanded || path in layer.paths
        if (explicit && !graph.across) return true
        if (graph.across && graph.full) {
            graph.truncated = true
            deferred += path
            return false
        }
        // A seek into a deflated DEX can inflate its entire prefix. Bound the automatic
        // pass by uncompressed entry sizes, not by the tiny windows the decoder requests.
        if (entry.size > minOf(remainingCode, (if (explicit) 64L else 6L) * 1024 * 1024)) {
            deferred += path
            return false
        }
        remainingCode -= entry.size
        return true
    }

    private var window = 0
    private var more = false
    private val primary = mutableSetOf<String>()
    private val support = mutableSetOf<ObjectKey>()
    private val groups = mutableMapOf<Int, ObjectKey>()
    private val selectedGroups = mutableSetOf<Int>()

    private fun <T> slice(list: List<T>, size: Int): List<T> {
        if (graph.across) {
            // A single ordered scan per input stream. Index names first and resolve edges only
            // after every admitted segment, including code loaded after the referring XML.
            val end = minOf(size * 16, list.size)
            segments = maxOf(segments, (end + size - 1) / size)
            if (end < list.size) graph.truncated = true
            return list.subList(0, end)
        }
        val start = minOf(window * size, list.size)
        val end = minOf(start + size, list.size)
        if (end < list.size) more = true
        return list.subList(start, end)
    }

    private val focusedPath by lazy {
        val name = focus?.let { ObjectName.parse(it) }?.takeIf { it.namespace == "base" }?.local
        val path = name?.substringAfter('/')
        when {
            name == null || name.substringBefore('/') !in setOf("xml", "dex", "native", "file", "arsc") -> null
            "apk/$path" in files -> "apk/$path"
            else -> path
        }
    }

    private fun select(limit: Int, matches: (String) -> Boolean): List<Entry> {
        val focused = if (graph.across) focusedPath else null
        val list = files.values.filter { matches(it.ref.path) }.sortedWith(
            compareBy({ it.ref.path !in priority && it.ref.path != focused }, { it.ref.path !in layer.paths },
                { it.ref.path != MANIFEST_PATH }, { it.size }, { it.ref.path }))
        val page = slice(list, limit)
        primary.addAll(page.map { it.ref.path })
        return page
    }

    private fun bytes(entry: Entry, max: Int): ByteArray {
        valid(entry.size in 1..max.toLong(), Gap.LIMIT)
        val result = ByteArray(entry.size.toInt())
        var pos = 0
        while (pos < result.size) {
            check()
            val n = minOf(BLOCK_BYTES, result.size - pos)
            val read = ws.window(entry.ref, pos.toLong(), n, cancelled = cancelled).bytes
            valid(read.size == n)
            read.copyInto(result, pos)
            pos += n
        }
        return result
    }

    fun file(path: String): ObjectKey? {
        roots[path]?.let { return it }
        val entry = files[path] ?: return null
        val edits = layer.at(path).filterNot { it.isMethod && !dexPath(path) }
        val local = when {
            path == TABLE_PATH -> "arsc"
            path.endsWith(".xml", true) -> "xml"
            dexPath(path) -> "dex"
            soPath(path) -> "native"
            else -> "file"
        }
        val detail = edits.singleOrNull { it.field.isEmpty() }?.let { "${it.text.toByteArray().size} B" }
            ?: if (edits.isEmpty()) "${entry.size} B" else edits.joinToString(" · ", limit = 4) {
                it.field.take(64) + if (it.isMethod) "" else " → " + it.text.take(80)
            }
        val key = graph.add(index.file(path), "$local/${path.removePrefix("apk/")}", path.substringAfterLast('/'),
            detail, edits.isNotEmpty(), alias = if (local == "native") "native/${path.substringAfterLast('/')}" else null)
        if (key != null) {
            roots[path] = key
            if (path !in primary) support.add(key)
        }
        return key
    }

    /** Explicit analysis reads the table and verifies the archive once for all input segments. */
    fun readAcross(): ProjectGraph {
        graph = GraphBuilder(index, across = true)
        segments = 1
        remainingCode = 64L * 1024 * 1024
        return read()
    }

    fun read(number: Int = 0, resourceAnchor: String = ""): ProjectGraph =
        parts.use { project(number, resourceAnchor) }

    private fun project(number: Int, resourceAnchor: String): ProjectGraph {
        require(number in 0..MAX_GRAPH_WINDOW && roots.isEmpty())
        window = number
        ws.verifySnapshot(cancelled)
        layer.checkSource(ws, if (layer.paths.isEmpty()) emptySet() else files.keys, cancelled, enableLive)
        // Only keep the most recent joined projection. Never retain a database, reader,
        // draft, authorization callback or the previous graph in this workspace slot.
        val slot = if (enableLive && graph.across) ws.memo(JoinedSlot::class.java, ::JoinedSlot).latest else null
        val prior = slot?.get()
        val selection = if (slot == null) null else Selection(
            layer.scope, parts.generation, if (fullScope) null else files.keys.toSet(),
            index.jniAvailable, expanded.toSet(), priority.toSet(), focus,
        )
        val old = prior?.takeIf { it.selection == selection }
        val revisions = if (selection == null) emptyMap() else layer.paths.filter { it in files }.associateWith(parts::revision)
        if (old != null && old.graph.head == layer.head && old.contents == revisions) {
            ws.verifySnapshot(cancelled)
            layer.verify()
            parts.metrics.liveHit = true
            return old.graph
        }
        fun xmlPath(path: String) = path.startsWith("apk/") && path.endsWith(".xml", true)
        val dex = select(4, ::dexPath)
        val libs = select(8, ::soPath)
        val xml = select(48, ::xmlPath)
        val other = select(128) { it != TABLE_PATH && !xmlPath(it) && !soPath(it) && !dexPath(it) }
        if (window == 0) primary.add(TABLE_PATH)
        for (entry in xml + dex + libs + other) {
            check()
            val path = entry.ref.path
            val key = old?.xml?.get(path)
            if (old != null && key != null && path !in old.contents && path !in revisions) {
                graph.restoreXml(old.graph.nodes.getValue(key))?.let { roots[path] = it }
            } else file(path)
        }
        resources(xml, resourceAnchor, old, revisions)
        codeDependencies(dex.filter(::loadCode), libs.filter(::loadCode))
        check()
        val result = graph.build(deferred, window, more, support, segments, old?.graph)
        ws.verifySnapshot(cancelled)
        layer.verify()
        parts.publish()
        check()
        layer.verify()
        if (slot != null && selection != null && !readFailure) {
            slot.compareAndSet(prior, Materialized(selection, revisions, result, replayable))
        }
        return result
    }

    private fun resources(
        xml: List<Entry>, resourceAnchor: String, old: Materialized?, revisions: Map<String, String>,
    ) {
        var table = ResourceTable(emptyList())
        files[TABLE_PATH]?.let { entry ->
            file(TABLE_PATH) ?: return@let
            attempt {
                table = parts.part(TABLE_PATH, resourceCodec) {
                    val raw = bytes(entry, 12 * 1024 * 1024)
                    resourceTable(patchTable(raw, layer.at(TABLE_PATH)), ::check)
                }
                if (table.partial) graph.incomplete = true
                resourceNodes(table, resourceAnchor)
            }
        }
        // If some IDs were admitted only on demand, replay could miss creation of
        // a support node. Use the normal symbolic path in that case.
        val covered = graph.across && !table.partial && !graph.truncated && groups.size == table.byId.size
        fun unchanged(path: String) = covered && old != null && path in old.xml &&
            old.contents[TABLE_PATH] == revisions[TABLE_PATH] && old.contents[path] == revisions[path]
        var total = if (graph.across) 32 * 1024 * 1024 else 4 * 1024 * 1024
        var remaining = 0
        for ((i, entry) in xml.withIndex()) attempt {
            if (i % 48 == 0) {
                remaining = minOf(total, 4 * 1024 * 1024)
                if (!graph.full && remaining > 0) {
                    val paths = xml.subList(i, minOf(i + 48, xml.size)).mapNotNull {
                        val path = it.ref.path
                        path.takeIf { path in roots && path !in layer.paths && !unchanged(path) }
                    }
                    parts.prefetchXml(paths)
                }
            }
            if (graph.full || entry.size > remaining) {
                graph.truncated = true
                return@attempt
            }
            val path = entry.ref.path
            val root = roots[path] ?: return@attempt
            valid(entry.size in 1..(2L * 1024 * 1024), Gap.LIMIT)
            remaining -= entry.size.toInt()
            total -= entry.size.toInt()
            if (old != null && unchanged(path)) {
                graph.replayXml(root, old.graph.outgoing[root].orEmpty())
                if (!graph.truncated) replayable[path] = root
                parts.metrics.replayed++
                return@attempt
            }
            // Only compiled edits need the table for patch validation. All other XML
            // contains symbolic names or IDs which we bind against today's table below.
            val option = when {
                layer.at(path).isEmpty() -> ""
                table.entries.isEmpty() -> "unbound"
                else -> parts.revision(TABLE_PATH)
            }
            val part = parts.part(path, markupCodec, option) {
                markup(path, bytes(entry, 2 * 1024 * 1024), table)
            }
            if (part.partial) graph.incomplete = true
            if (part.truncated) graph.truncated = true
            val before = graph.linkCount
            for (use in part.uses) {
                if (use.relation == Relation.COMPONENT) {
                    graph.link(root, use.relation, use.target, use.evidence)
                    continue
                }
                val id = table.reference(ResourceValue(3, 0, use.target))
                if (id != null && id !in groups) resourceGroup(table, id)
                val target = when {
                    id != null -> resourceName(id)
                    '/' in use.target -> "res/" + use.target.drop(1)
                    else -> continue
                }
                graph.link(root, use.relation, target, use.evidence)
            }
            if (covered && !part.partial && !graph.truncated && graph.linkCount - before == part.uses.size) {
                replayable[path] = root
            }
        }
    }

    private fun markup(path: String, raw: ByteArray, table: ResourceTable): MarkupPart {
        val doc = decodeXml(patchXml(raw, layer.at(path), table))
        val uses = mutableListOf<Use>()
        var partial = false
        val limit = UseBudget()
        if (path == MANIFEST_PATH) try {
            val info = doc.manifest()
            partial = info.split || info.launchers.size > 64
            for (launch in info.launchers.take(64)) {
                val cls = (launch.target ?: launch.name).replace('.', '/')
                limit.add(uses, Relation.COMPONENT, "class/L$cls;", "MAIN")
            }
        } catch (_: DecodeFailure) {
            partial = true
        }
        doc.walk { node ->
            check()
            for (attr in node.attributes) {
                val target = attr.value.reference?.let { "@" + it.hexId() }
                    ?: attr.value.text?.takeIf { it.startsWith('@') } ?: continue
                limit.add(uses, Relation.ATTRIBUTE, target, "${attr.displayName.take(100)} · L${node.line}")
            }
        }
        return MarkupPart(uses, partial, limit.truncated)
    }

    private fun resourceName(id: Int) = (if (id ushr 24 == 1) "android:" else "") + "resource/" + id.hexId()

    private val edits by lazy { layer.at(TABLE_PATH).map { it.field }.toSet() }
    private val changedIds by lazy { edits.map { it.substringBefore(' ') }.toSet() }

    private fun resourceGroup(table: ResourceTable, id: Int): ObjectKey? {
        groups[id]?.let { return it }
        val rows = table.byId[id] ?: return null
        val first = rows.first()
        if (rows.any { it.key != first.key || it.owner != first.owner } || id ushr 24 == 1) {
            graph.incomplete = true
            return null
        }
        val changed = id.hexId() in changedIds
        val summary = if (rows.size == 1) first.config.label + " · " + first.value.editText().take(100)
            else "× ${rows.size}"
        val group = graph.add(index.file(TABLE_PATH), resourceName(id), first.key,
            first.owner.take(100) + "\n" + summary, changed, "res/${first.key}") ?: return null
        groups[id] = group
        if (id !in selectedGroups) support += group
        if (id in selectedGroups) graph.contains(roots.getValue(TABLE_PATH), group)
        return group
    }

    private fun resourceNodes(table: ResourceTable, resourceAnchor: String) {
        // Move focused rows to the front *before* slicing. A pinned row must not reappear in a later page.
        val local = focus?.let { ObjectName.parse(it)?.takeIf { n -> n.namespace == "base" }?.local }
        val variantFocus = local?.startsWith("variant/") == true
        val groupFocus = local?.takeUnless { variantFocus }?.let {
            table.reference(ResourceValue(3, 0, "@" + it.removePrefix("resource/").removePrefix("res/")))
        }
        var ordered = table.entries
        if (edits.isNotEmpty()) {
            val (changed, rest) = ordered.partition { it.editKey() in edits }
            ordered = changed + rest
        }
        if (variantFocus || groupFocus != null) {
            val (pinned, rest) = ordered.partition {
                if (variantFocus) it.variant == local || it.variantFamily == local else it.id == groupFocus
            }
            ordered = pinned + rest
        }
        val page = slice(ordered, 256)
        selectedGroups.addAll(page.map { it.id })
        if (window > 0) for (i in 0 until minOf(ordered.size, window * 256)) {
            selectedGroups.remove(ordered[i].id)
        }
        // Keep the target of a reverse query resolvable even across an empty XML window.
        groupFocus?.let { resourceGroup(table, it) }
        if (resourceAnchor.isNotEmpty()) table.reference(ResourceValue(3, 0, "@$resourceAnchor"))?.let {
            resourceGroup(table, it)
        }
        for (row in page) {
            check()
            if (graph.full) { graph.truncated = true; break }
            val obj = resourceGroup(table, row.id) ?: continue
            val config = row.config.label + " #${row.offset}"
            val value = row.value
            val variant = graph.add(index.file(TABLE_PATH), row.variant, row.key + " · " + row.config.label,
                "$config\n" + value.editText().take(240), row.editKey() in edits, row.variantFamily) ?: continue
            graph.link(obj, Relation.VARIANT, variant.name.toString(), config, variant)
            value.reference?.let {
                resourceGroup(table, it)
                graph.link(variant, Relation.ALIAS, resourceName(it), config)
            }
            if (value.type == -1) graph.incomplete = true
            val path = value.text?.takeIf { it.startsWith("res/") && it.length <= 2048 } ?: continue
            if (row.type == "string") continue
            val target = file("apk/$path")
            graph.link(variant, Relation.FILE, target?.name?.local ?: "file/$path", config, target)
        }
    }
}
