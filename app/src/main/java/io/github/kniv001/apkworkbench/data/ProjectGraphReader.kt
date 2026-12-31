package io.github.kniv001.apkworkbench.data

import io.github.kniv001.apkworkbench.core.dex.*
import io.github.kniv001.apkworkbench.core.edit.*
import io.github.kniv001.apkworkbench.core.elf.*
import io.github.kniv001.apkworkbench.core.objects.*
import io.github.kniv001.apkworkbench.core.resources.*
import io.github.kniv001.apkworkbench.core.workspace.*

/** One bounded projection per user request. Never open a neighbour outside the caller's grant. */
internal class ProjectGraphReader(
    val ws: ReadWorkspace, val index: ProjectIndex, val cancelled: () -> Boolean = { false },
    allowed: (String) -> Boolean = { true },
    private val expanded: Set<String> = emptySet(),
    private val focus: String? = null,
    private val priority: Set<String> = expanded,
) {
    val graph = GraphBuilder(index)
    val layer = index.overlay
    val files = index.visible.filter { allowed(it.ref.path) }.associateBy { it.ref.path }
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
        graph.incomplete = true
    }

    private val deferred = linkedSetOf<String>()
    private var remainingCode = 12L * 1024 * 1024

    private fun loadCode(entry: Entry): Boolean {
        val path = entry.ref.path
        if (path in expanded || path in layer.paths) return true
        // A seek into a deflated DEX can inflate its entire prefix. Bound the automatic
        // pass by uncompressed entry sizes, not by the tiny windows the decoder requests.
        if (entry.size > minOf(remainingCode, 6L * 1024 * 1024)) {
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
        val start = minOf(window * size, list.size)
        val end = minOf(start + size, list.size)
        if (end < list.size) more = true
        return list.subList(start, end)
    }

    private fun select(limit: Int, matches: (String) -> Boolean): List<Entry> {
        val list = files.values.filter { matches(it.ref.path) }.sortedWith(
            compareBy({ it.ref.path !in priority }, { it.ref.path !in layer.paths }, { it.ref.path != MANIFEST_PATH }, { it.size }, { it.ref.path }))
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

    fun read(number: Int = 0, resourceAnchor: String = ""): ProjectGraph {
        require(number in 0..MAX_GRAPH_WINDOW && roots.isEmpty())
        window = number
        ws.verifySnapshot(cancelled)
        layer.checkSource(ws, files.keys, cancelled)
        fun xmlPath(path: String) = path.startsWith("apk/") && path.endsWith(".xml", true)
        val dex = select(4, ::dexPath)
        val libs = select(8, ::soPath)
        val xml = select(48, ::xmlPath)
        val other = select(128) { it != TABLE_PATH && !xmlPath(it) && !soPath(it) && !dexPath(it) }
        if (window == 0) primary.add(TABLE_PATH)
        (xml + dex + libs + other).forEach { file(it.ref.path) }
        resources(xml, resourceAnchor)
        codeDependencies(dex.filter(::loadCode), libs.filter(::loadCode))
        check()
        val result = graph.build(deferred, window, more, support)
        ws.verifySnapshot(cancelled)
        layer.verify()
        return result
    }

    private fun resources(xml: List<Entry>, resourceAnchor: String) {
        var table = ResourceTable(emptyList())
        files[TABLE_PATH]?.let { entry ->
            file(TABLE_PATH) ?: return@let
            attempt {
                val raw = bytes(entry, 12 * 1024 * 1024)
                table = resourceTable(patchTable(raw, layer.at(TABLE_PATH)), ::check)
                if (table.partial) graph.incomplete = true
                resourceNodes(table, resourceAnchor)
            }
        }
        var remaining = 4 * 1024 * 1024
        for (entry in xml) attempt {
            val path = entry.ref.path
            val root = roots[path] ?: return@attempt
            val raw = bytes(entry, minOf(remaining, 2 * 1024 * 1024))
            remaining -= raw.size
            val doc = decodeXml(patchXml(raw, layer.at(path), table))
            if (path == MANIFEST_PATH) attempt {
                val info = doc.manifest()
                if (info.split) graph.incomplete = true
                for (launch in info.launchers.take(64)) {
                    val cls = (launch.target ?: launch.name).replace('.', '/')
                    graph.link(root, Relation.COMPONENT, "class/L$cls;", "MAIN")
                }
                if (info.launchers.size > 64) graph.incomplete = true
            }
            doc.walk { node ->
                check()
                for (attr in node.attributes) {
                    val id = table.reference(attr.value)
                    if (id != null && id !in groups) resourceGroup(table, id)
                    val target = if (id != null) resourceName(id) else {
                        val rawName = attr.value.text ?: continue
                        if (!rawName.startsWith('@') || '/' !in rawName) continue
                        "res/" + rawName.drop(1)
                    }
                    graph.link(root, Relation.ATTRIBUTE, target, "${attr.displayName.take(100)} · L${node.line}")
                }
            }
        }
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
