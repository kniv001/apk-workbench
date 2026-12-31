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

    private fun select(limit: Int, matches: (String) -> Boolean): List<Entry> {
        val list = files.values.filter { matches(it.ref.path) }
        if (list.size > limit) graph.incomplete = true
        return list.sortedWith(compareBy({ it.ref.path !in expanded }, { it.ref.path !in layer.paths }, { it.ref.path != MANIFEST_PATH }, { it.size }))
            .take(limit)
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
        if (key != null) roots[path] = key
        return key
    }

    fun read(): ProjectGraph {
        ws.verifySnapshot(cancelled)
        layer.checkSource(ws, files.keys, cancelled)
        for (path in layer.paths) file(path)
        val dex = select(8, ::dexPath)
        val libs = select(16, ::soPath)
        val xml = select(64) { it.startsWith("apk/") && it.endsWith(".xml", true) }
        (xml + dex + libs).forEach { file(it.ref.path) }
        resources(xml)
        codeDependencies(dex.filter(::loadCode), libs.filter(::loadCode))
        // Ordinary files remain addressable even if no optional factory is enabled.
        if (files.size > 256) graph.incomplete = true
        for (path in files.keys.take(256)) file(path)
        check()
        val result = graph.build(deferred)
        ws.verifySnapshot(cancelled)
        layer.verify()
        return result
    }

    private fun resources(xml: List<Entry>) {
        var table = ResourceTable(emptyList())
        files[TABLE_PATH]?.let { entry ->
            val root = file(TABLE_PATH) ?: return@let
            attempt {
                val raw = bytes(entry, 12 * 1024 * 1024)
                table = resourceTable(patchTable(raw, layer.at(TABLE_PATH)), ::check)
                if (table.partial) graph.incomplete = true
                resourceNodes(root, table)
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

    private fun resourceNodes(root: ObjectKey, table: ResourceTable) {
        val edits = layer.at(TABLE_PATH).map { it.field }.toHashSet()
        val changedIds = edits.map { it.substringBefore(' ') }.toSet()
        val ids = table.byId.keys
        if (ids.size > 1024) graph.incomplete = true
        val selected = changedIds.mapNotNull { it.removePrefix("0x").toUIntOrNull(16)?.toInt() } + ids.take(1024)
        var budget = 2048
        for (id in selected.distinct()) {
            check()
            val rows = table.byId[id] ?: continue
            val first = rows.first()
            if (rows.any { it.key != first.key || it.owner != first.owner } || id ushr 24 == 1) {
                graph.incomplete = true
                continue
            }
            val changed = id.hexId() in changedIds
            val variants = if (changed) rows.sortedBy { it.editKey() !in edits } else rows
            val detail = variants.take(4).joinToString("\n") { it.config.label + " · " + it.value.editText().take(100) }
            val obj = graph.add(index.file(TABLE_PATH), resourceName(id), first.key,
                first.owner.take(100) + "\n" + detail, changed, "res/${first.key}") ?: continue
            graph.contains(root, obj)
            if (rows.size > 4) graph.incomplete = true
            for (row in rows) {
                if (--budget < 0) { graph.incomplete = true; return }
                val config = row.config.label + " #${row.offset}"
                val value = row.value
                value.reference?.let { graph.link(obj, Relation.ALIAS, resourceName(it), config) }
                if (value.type == -1) graph.incomplete = true
                val path = value.text?.takeIf { it.startsWith("res/") && it.length <= 2048 } ?: continue
                if (row.type == "string") continue
                val target = file("apk/$path")
                graph.link(obj, Relation.FILE, target?.name?.local ?: "file/$path", config, target)
            }
        }
    }
}
