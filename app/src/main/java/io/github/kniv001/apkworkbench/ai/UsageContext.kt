package io.github.kniv001.apkworkbench.ai

import io.github.kniv001.apkworkbench.core.dex.*
import io.github.kniv001.apkworkbench.core.objects.MAX_LINKS
import io.github.kniv001.apkworkbench.core.objects.ProjectIndex
import io.github.kniv001.apkworkbench.core.workspace.*
import org.json.JSONArray
import org.json.JSONObject

/** Only original instruction metadata from declared members in the conversation's file grant. */
internal fun inspectUsages(
    catalog: DexCatalog, entry: Entry, id: DexMemberId, cursor: UsageCursor,
    cancelled: () -> Boolean, cite: (DexAddress) -> Unit,
): JSONObject {
    val search = DexUsages(catalog, entry, id, cancelled)
    val items = JSONArray()
    val value = JSONObject().put("path", entry.ref.path).put("declaration_id", id.index)
        .put("declaration_status", search.resolution.status.name).put("items", items)
        .put("offset_unit", "16-bit code units from original method start")
    if (search.resolution.unique == null) return value.put("incomplete", true)
    val page = search.page(cursor, limit = 4, cancelled = cancelled)
    for (hit in page.hits) {
        val address = hit.address
        val site = checkNotNull(address.site)
        items.put(JSONObject().put("path", address.entry.ref.path).put("class_index", address.owner)
            .put("method_id", address.member!!.index).put("caller", hit.caller.take(192))
            .put("kind", site.kind.name).put("opcode", hit.opcode).put("pc", site.pc))
        cite(address)
    }
    page.next?.let { value.put("next_usage_cursor", it.token) }
    return value.put("inspected_methods", page.scanned).put("skipped", page.skipped)
        .put("incomplete", page.skipped > 0 || page.next != null)
}

internal fun usageAnswer(
    prompt: String, index: ProjectIndex, ws: ReadWorkspace, zh: Boolean, cancelled: () -> Boolean,
): String? {
    val request = Regex("""^(查找引用|反向引用|谁调用了?|谁读写了?|谁读取了?|谁写入了?|find usages|who calls)\s*(.*)$""",
        RegexOption.IGNORE_CASE).matchEntire(prompt.trim()) ?: return null
    fun say(a: String, b: String) = if (zh) a else b
    val command = request.groupValues[1].lowercase().removeSuffix("了")
    val query = request.groupValues[2].trim().trimEnd('?', '？')
    val scoped = index.scope.filter { it.dexMember != null }
    val help = say("请引用一个已声明的方法或字段，或提供完整签名。", "Cite one declaration or supply its full signature.")
    val unclear = say("无法确认唯一声明，请从成员详情中选择。", "Cannot identify a unique declaration. Select a member.")
    val catalog = DexCatalog(ws, index.dexFiles)
    val filter = when (command) {
        "谁读取" -> UsageKind.READ
        "谁写入" -> UsageKind.WRITE
        "谁调用", "who calls" -> UsageKind.CALL
        else -> null
    }
    try {
        val target = if (query.isEmpty() || query in listOf("它", "这个方法", "这个字段")) {
            val ref = scoped.singleOrNull() ?: return help
            DexAddress(index.related(ref).single(), ref.dexClass!!, ref.dexMember)
        } else {
            if (query.length > 128) return help
            val method = '(' in query || filter == UsageKind.CALL
            val table = if (method) DexIndex.METHOD else DexIndex.FIELD
            var cursor: DexCursor? = DexCursor()
            val symbols = mutableSetOf<DexSymbol>()
            var pages = 0
            while (cursor != null && pages++ < 12) {
                val page = catalog.page(table, query, cursor, 8, cancelled)
                if (page.unavailable || page.batch.skipped != 0) return unclear
                for (hit in page.batch.hits) {
                    if (hit.truncated) return help
                    symbols += DexSymbol.parse(method, hit.text) ?: return unclear
                    if (symbols.size > 1) return unclear
                }
                cursor = page.next
            }
            if (cursor != null) return help
            catalog.resolve(symbols.singleOrNull() ?: return help, cancelled = cancelled).unique ?: return unclear
        }
        val id = checkNotNull(target.member)
        if ((filter != null && (filter == UsageKind.CALL) != id.method) || (command == "谁读写" && id.method)) return help
        val scan = DexUsages(catalog, target.entry, id, cancelled)
        if (scan.resolution.unique != target) return unclear
        val lines = mutableListOf<String>()
        var cursor: UsageCursor? = UsageCursor()
        var pages = 0
        var skipped = 0
        while (cursor != null && pages++ < 32 && lines.size < MAX_LINKS) {
            val page = scan.page(cursor, MAX_LINKS - lines.size, cancelled)
            skipped += page.skipped
            for (hit in page.hits) {
                val address = hit.address
                val site = address.site!!
                if (filter != null && filter != site.kind) continue
                val kind = when (site.kind) {
                    UsageKind.CALL -> say("调用", "Call")
                    UsageKind.READ -> say("读取", "Read")
                    UsageKind.WRITE -> say("写入", "Write")
                }
                index.citeDex(address)
                val label = hit.caller.take(180).replace('`', 'ˋ')
                val path = address.entry.ref.path.take(180)
                lines += "- $kind · $label · ./$path #${address.member!!.index} ${site.offset} (${hit.opcode})"
            }
            cursor = page.next
        }
        if (lines.isEmpty() && cursor == null && skipped == 0)
            lines += say("当前范围内未找到直接引用。", "No direct uses in scope.")
        if (skipped > 0 || cursor != null) lines += say("扫描不完整，仅列出已确认的位置。", "Partial scan. Only confirmed sites shown.")
        if (index.scope.isNotEmpty()) lines += say("仅查已引用的文件。跨文件查找可同时引用「代码」分组。", "Only cited files were checked. Include the code group to search across files.")
        return lines.joinToString("\n")
    } catch (_: DexFailure) {
        return unclear
    } catch (e: WorkspaceException) {
        if (!e.entryUnavailable()) throw e
        return unclear
    }
}
