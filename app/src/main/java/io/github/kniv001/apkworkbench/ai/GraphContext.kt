package io.github.kniv001.apkworkbench.ai

import io.github.kniv001.apkworkbench.core.objects.*
import io.github.kniv001.apkworkbench.core.workspace.ReadWorkspace
import io.github.kniv001.apkworkbench.data.ProjectGraphReader
import org.json.JSONArray
import org.json.JSONObject

/** Only graph metadata and typed resource evidence. No edit bodies, draft history or source handles. */
internal fun ProjectGraph.describe(
    index: ProjectIndex, query: GraphQuery, cursor: GraphCursor, offset: Int, cite: (IndexRef) -> Unit,
): JSONObject {
    val page = page(query, offset, 12)
    val target = page.target
    val data = JSONObject().put("version", head.version).put("epoch", head.epoch)
        .put("partial", incomplete).put("matches", page.matches).put("window", window)
        .put("window_total", page.total)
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
    if (query.mode !in setOf(GraphMode.SEARCH, GraphMode.CHANGES) && target == null)
        data.put("requires_unique_target", true)
    for ((obj, edge) in page.rows) {
        val row = obj?.row() ?: JSONObject()
        if (edge != null) {
            row.put("relation", edge.relation.name).put("evidence", edge.evidence.take(160))
            if (obj == null) row.put("unresolved", edge.target.toString()).put("ambiguous", edge.ambiguous)
        }
        budget -= row.toString().length
        if (budget < 0 && items.length() > 0) break
        items.put(row)
        if (obj != null) seen.add(index.objectRef(obj))
    }
    val next = offset + items.length()
    if (next < page.total) {
        if (window == 0) data.put("next_offset", next)
        data.put("next_cursor", cursor.token(window, next))
    } else if (more) data.put("next_cursor", cursor.token(window + 1, 0))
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
    val request = input.drop(command.length).trimStart(' ', ':', '：')
    val suffix = Regex("""(?:^|\s+)@(\d{1,6})\.(\d{1,4})$""").find(request)
    val window = suffix?.groupValues?.get(1)?.toInt()?.coerceAtMost(MAX_GRAPH_WINDOW) ?: 0
    val offset = suffix?.groupValues?.get(2)?.toInt() ?: 0
    val text = request.removeSuffix(suffix?.value.orEmpty()).trimEnd().ifEmpty { if (changes) "" else ref.orEmpty() }
    val focus = index.scope.singleOrNull()?.path ?: text.removePrefix("base:").removePrefix("./")
    val expand = index.visible.filter { it.ref.path == focus || it.ref.path.removePrefix("apk/") == focus.substringAfter('/') }
    val graph = ProjectGraphReader(source, index, cancelled, expanded = expand.map { it.ref.path }.toSet(), focus = text).read(window)
    val mode = when {
        changes -> GraphMode.CHANGES
        command in setOf("谁引用", "incoming") -> GraphMode.INCOMING
        command in setOf("影响范围", "impact") -> GraphMode.IMPACT
        command in setOf("工程对象", "objects") -> GraphMode.SEARCH
        else -> GraphMode.OUTGOING
    }
    val page = graph.page(GraphQuery(text, mode), offset, 7)
    fun say(zh: String, en: String) = if (chinese) zh else en
    return buildString {
        append(say("静态依赖图", "Static graph"))
        append(" · v${graph.head.version} · ${page.matches} " + say("个对象", "objects"))
        if (index.scope.isNotEmpty()) append(say(" · 仅引用范围", " · selection only"))
        if (graph.incomplete) append(say(" · 部分解析", " · partial"))
        fun show(obj: ProjectObject) {
            index.citeObject(obj)
            append("\n\n" + obj.address.take(260) + " · " + obj.key.path.take(160))
            if (obj.changed) append(" · Overlay")
            if (obj.key.path in graph.deferred) append(say(" · 待展开", " · deferred"))
        }
        val target = page.target
        if (target != null && mode != GraphMode.SEARCH && mode != GraphMode.CHANGES) {
            show(target)
            if (target.detail.isNotBlank()) append("\n" + target.detail.take(400))
            val label = when (mode) {
                GraphMode.IMPACT -> say("影响范围", "Impact")
                GraphMode.INCOMING -> say("被引用", "Incoming")
                else -> say("依赖", "Outgoing")
            }
            append("\n\n$label · ${page.total}")
        }
        for ((obj, edge) in page.rows) {
            if (obj != null) show(obj)
            if (edge == null) continue
            if (obj == null) append("\n\n" + edge.target.toString().take(260) +
                if (edge.ambiguous) say("（歧义）", " (ambiguous)") else say("（未解析）", " (unresolved)"))
            append(" · ${edge.relation} ${edge.evidence.take(120)}")
        }
        val more = page.next?.let { "@$window.$it" } ?: if (graph.more) "@${window + 1}.0" else null
        if (more != null) append(say("\n\n继续查询", "\n\nContinue") + " · $command $text $more")
    }
}
