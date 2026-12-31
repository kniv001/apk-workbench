package io.github.kniv001.apkworkbench.ai

import io.github.kniv001.apkworkbench.core.objects.*
import io.github.kniv001.apkworkbench.core.workspace.ReadWorkspace
import io.github.kniv001.apkworkbench.data.ProjectGraphReader
import org.json.JSONArray
import org.json.JSONObject

/** Only graph metadata and typed resource evidence. No edit bodies, draft history or source handles. */
internal fun ProjectGraph.describe(
    index: ProjectIndex, query: String, mode: String, path: String, offset: Int, cite: (IndexRef) -> Unit,
): JSONObject {
    val found = search(query, mode == "changes").filter { path.isEmpty() || it.key.path == path }
    val target = found.singleOrNull()
    val data = JSONObject().put("version", head.version).put("epoch", head.epoch)
        .put("partial", incomplete).put("matches", found.size)
    val items = JSONArray()
    var budget = 3500
    fun ProjectObject.row() = JSONObject().put("address", address).put("path", key.path)
        .put("deferred", key.path in deferred).put("label", label.take(150)).put("overlay", changed)
        .put("outgoing", outgoing[key].orEmpty().size).put("incoming", incoming[key].orEmpty().size)
    val seen = linkedSetOf<IndexRef>()
    if (target != null) {
        data.put("object", target.row().put("detail", target.detail.take(400)))
        seen.add(index.objectRef(target))
    }
    val rows = sequence<Pair<ProjectObject?, Dependency?>> {
        when {
            target == null || mode == "search" || mode == "changes" -> for (obj in found) yield(obj to null)
            mode == "impact" -> for (key in impact(target.key)) yield(nodes[key] to null)
            mode == "incoming" -> for (edge in incoming[target.key].orEmpty()) yield(nodes[edge.from] to edge)
            else -> for (edge in outgoing[target.key].orEmpty()) yield(edge.to?.let(nodes::getValue) to edge)
        }
    }
    if (mode !in setOf("search", "changes") && target == null) data.put("requires_unique_target", true)
    for ((obj, edge) in rows.drop(offset)) {
        val row = obj?.row() ?: JSONObject()
        if (edge != null) {
            row.put("relation", edge.relation.name).put("evidence", edge.evidence.take(160))
            if (obj == null) row.put("unresolved", edge.target.toString()).put("ambiguous", edge.ambiguous)
        }
        budget -= row.toString().length
        if (items.length() >= 12 || budget < 0 && items.length() > 0) {
            data.put("next_offset", offset + items.length())
            break
        }
        items.put(row)
        if (obj != null) seen.add(index.objectRef(obj))
    }
    seen.take(MAX_LINKS).forEach(cite)
    return data.put("items", items)
}

internal fun graphAnswer(
    prompt: String, index: ProjectIndex, source: ReadWorkspace, chinese: Boolean, cancelled: () -> Boolean,
): String? {
    val input = prompt.trim()
    val commands = listOf("谁引用", "依赖图", "工程对象", "对象依赖", "变更层", "影响范围",
        "dependencies", "objects", "impact", "overlay", "incoming")
    val command = commands.firstOrNull { input.startsWith(it, true) } ?: return null
    val ref = index.scope.singleOrNull()?.address
    val changes = command == "变更层" || command == "overlay"
    val query = input.drop(command.length).trimStart(' ', ':', '：').ifEmpty { if (changes) "" else ref.orEmpty() }
    val focus = index.scope.singleOrNull()?.path ?: query.removePrefix("base:").removePrefix("./")
    val expand = index.visible.filter { it.ref.path == focus || it.ref.path.removePrefix("apk/") == focus.substringAfter('/') }
    val graph = ProjectGraphReader(source, index, cancelled, expanded = expand.map { it.ref.path }.toSet()).read()
    val found = graph.search(query, changes)
    fun say(zh: String, en: String) = if (chinese) zh else en
    return buildString {
        append(say("静态依赖图", "Static graph"))
        append(" · v${graph.head.version} · ${found.size} " + say("个对象", "objects"))
        if (index.scope.isNotEmpty()) append(say(" · 仅引用范围", " · selection only"))
        if (graph.incomplete) append(say(" · 部分解析", " · partial"))
        fun show(obj: ProjectObject) {
            index.citeObject(obj)
            append("\n\n" + obj.address.take(260) + " · " + obj.key.path.take(160))
            if (obj.changed) append(" · Overlay")
            if (obj.key.path in graph.deferred) append(say(" · 待展开", " · deferred"))
        }
        val target = found.singleOrNull()
        if (target == null || changes) {
            found.take(8).forEach(::show)
            if (found.size > 8) append(say("\n\n仅列前 8 项，请按地址筛选。", "\n\nFirst 8 shown. Filter by address."))
        } else {
            show(target)
            if (target.detail.isNotBlank()) append("\n" + target.detail.take(400))
            val reverse = command in setOf("谁引用", "incoming")
            val impact = command in setOf("影响范围", "impact")
            val rows = if (reverse) graph.incoming[target.key] else graph.outgoing[target.key]
            if (impact) {
                val keys = graph.impact(target.key)
                append("\n\n" + say("间接受影响对象（含直接引用和所属文件）", "Reverse closure including owners") + " · ${keys.size}")
                keys.take(7).forEach { show(graph.nodes.getValue(it)) }
            } else {
                append("\n\n" + (if (reverse) say("被引用", "Incoming") else say("依赖", "Outgoing")) + " · ${rows.orEmpty().size}")
                for (edge in rows.orEmpty().take(7)) {
                    val key = if (reverse) edge.from else edge.to
                    if (key != null) show(graph.nodes.getValue(key))
                    else append("\n\n" + edge.target.toString().take(260) + if (edge.ambiguous) say("（歧义）", " (ambiguous)") else say("（未解析）", " (unresolved)"))
                    append(" · ${edge.relation} ${edge.evidence.take(120)}")
                }
            }
        }
    }
}
