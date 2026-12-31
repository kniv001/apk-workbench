package io.github.kniv001.apkworkbench.ai

import io.github.kniv001.apkworkbench.core.dex.*
import io.github.kniv001.apkworkbench.core.objects.ProjectIndex
import io.github.kniv001.apkworkbench.core.workspace.*
import org.json.JSONArray
import org.json.JSONObject

/** Read class and member metadata. Never relay the string pool, code or whole files. */
internal fun inspectDex(
    source: ReadWorkspace, file: Entry, owner: Int?, query: String, offset: Int, cancelled: () -> Boolean,
    section: String? = null,
): JSONObject {
    val dex = DexReader(source, file, cancelled)
    val rows = JSONArray()
    val h = dex.header
    val value = JSONObject().put("path", file.ref.path).put("version", h.version)
        .put("defined_classes", h.classes).put("method_ids", h.methods).put("field_ids", h.fields)
        .put("string_ids", h.strings).put("offset", offset).put("items", rows)
    if (section != null) {
        dexCheck(owner == null)
        val table = when (section) {
            "methods" -> DexIndex.METHOD
            "fields" -> DexIndex.FIELD
            else -> throw DexFailure(DexProblem.INVALID)
        }
        val page = dex.search(table, query, offset, limit = 16)
        value.put("section", section).put("skipped", page.skipped)
        var budget = 3072
        var next = page.next
        for (hit in page.hits) {
            val row = JSONObject().put("id", hit.id).put("symbol", hit.text)
            if (hit.truncated) row.put("truncated", true)
            budget -= row.toString().length
            if (budget < 0 && rows.length() > 0) {
                next = hit.id
                break
            }
            rows.put(row)
        }
        if (next < table.size(h)) value.put("next_offset", next)
        return value
    }
    val detail = owner?.let(dex::detail)
    if (detail != null) {
        value.put("class_index", detail.owner.index).put("class", detail.owner.name.take(512))
            .put("superclass", detail.parent?.take(256)).put("declared_members", detail.members.size)
    }
    val total = detail?.members?.size ?: h.classes
    dexCheck(offset in 0..total)
    var cursor = offset
    var budget = 3072
    while (cursor < total && cursor - offset < 512 && rows.length() < 16) {
        val member = detail?.members?.get(cursor)
        val text = member?.signature ?: dex.owner(cursor).name
        if (text.contains(query, ignoreCase = true)) {
            val row = JSONObject()
            if (member == null) row.put("class_index", cursor).put("class", text.take(512))
            else row.put("kind", if (member.method) "method" else "field")
                .put("id", member.index).put("signature", text.take(512))
            if (text.length > 512) row.put("truncated", true)
            budget -= row.toString().length
            if (budget < 0 && rows.length() > 0) break
            rows.put(row)
        }
        cursor++
    }
    if (cursor < total) value.put("next_offset", cursor)
    dex.verify()
    return value
}

/** Multi-file operations receive only the caller's authorized DEX list. */
internal fun searchDexFiles(
    catalog: DexCatalog, table: DexIndex, query: String, cursor: DexCursor,
    cancelled: () -> Boolean, cite: (Entry) -> Unit,
): JSONObject {
    val page = catalog.page(table, query, cursor, 16, cancelled)
    val items = JSONArray()
    val value = JSONObject().put("path", page.entry.ref.path).put("file_index", cursor.file)
        .put("offset", cursor.offset).put("items", items).put("skipped", page.batch.skipped)
        .put("unavailable", page.unavailable)
    var remaining = 3072
    var next = page.next
    for (hit in page.batch.hits) {
        val obj = if (table == DexIndex.CLASS) JSONObject().put("class_index", hit.id).put("class", hit.text)
            else JSONObject().put("id", hit.id).put("symbol", hit.text)
        if (hit.truncated) obj.put("truncated", true)
        remaining -= obj.toString().length
        if (remaining < 0 && items.length() > 0) {
            next = cursor.copy(offset = hit.id)
            break
        }
        items.put(obj)
    }
    if (items.length() > 0) cite(page.entry)
    next?.let { value.put("next_file_index", it.file).put("next_offset", it.offset) }
    return value
}

internal fun resolveDexMember(
    catalog: DexCatalog, file: Entry, id: DexMemberId, cancelled: () -> Boolean, cite: (DexAddress) -> Unit,
): JSONObject {
    val result = catalog.resolve(file, id, cancelled)
    val items = JSONArray()
    for (target in result.matches.take(4)) {
        items.put(JSONObject().put("path", target.entry.ref.path).put("class_index", target.owner)
            .put("id", target.member!!.index))
        cite(target)
    }
    return JSONObject().put("path", file.ref.path).put("id", id.index)
        .put("symbol", result.symbol.text.take(512)).put("status", result.status.name)
        .put("declarations", items).put("truncated", result.matches.size > 4 || result.symbol.text.length > 512)
}

private fun dexSearchAnswer(
    prompt: String, index: ProjectIndex, ws: ReadWorkspace, zh: Boolean, cancelled: () -> Boolean,
): String? {
    val match = Regex("""^(?:查找|搜索|定位|find\s+|search\s+)(方法|字段|method|field)\s*(.+)$""",
        RegexOption.IGNORE_CASE).matchEntire(prompt.trim()) ?: return null
    val table = if (match.groupValues[1].lowercase() in setOf("方法", "method")) DexIndex.METHOD else DexIndex.FIELD
    val query = match.groupValues[2].trim().takeIf { it.length in 1..128 } ?: return null
    val catalog = DexCatalog(ws, index.dexFiles)
    val answers = linkedSetOf<String>()
    var cursor: DexCursor? = DexCursor()
    var partial = false
    var pages = 0
    var checked = 0
    while (cursor != null && pages++ < 8 && checked < 4) {
        val page = catalog.page(table, query, cursor, 4 - checked, cancelled)
        partial = partial || page.unavailable || page.batch.skipped > 0
        for (hit in page.batch.hits) {
            checked++
            val link = catalog.resolve(page.entry, DexMemberId(table == DexIndex.METHOD, hit.id), cancelled)
            val target = link.unique
            val label = hit.text.take(180).replace('`', 'ˋ')
            if (target == null) {
                val reason = when (link.status) {
                    Resolution.AMBIGUOUS -> if (zh) "归属不唯一" else "ambiguous"
                    Resolution.PARTIAL -> if (zh) "扫描不完整" else "incomplete"
                    else -> if (zh) "可见范围内未找到声明" else "no declaration in scope"
                }
                answers += "- $label · $reason"
            } else {
                index.citeDex(target)
                answers += "- $label → ./${target.entry.ref.path} #${target.member!!.index}"
            }
        }
        cursor = page.next
    }
    if (answers.isEmpty()) answers += if (zh) "未发现匹配项。" else "No matches."
    if (partial || cursor != null) answers += if (zh) "仅列部分结果。" else "Partial results."
    return answers.joinToString("\n")
}

internal fun DexFailure.safeMessage() = when (reason) {
    DexProblem.VERSION -> "Unsupported DEX version"
    DexProblem.INVALID -> "Invalid DEX or index"
    DexProblem.LIMIT -> "DEX read limit"
}

internal fun dexAnswer(
    prompt: String, index: ProjectIndex, ws: ReadWorkspace, zh: Boolean, cancelled: () -> Boolean,
): String? {
    if (index.dexFiles.isNotEmpty()) usageAnswer(prompt, index, ws, zh, cancelled)?.let { return it }
    val q = prompt.lowercase()
    if (listOf("修改", "删除", "清空", "执行", "运行", "写入", "覆盖", "delete", "write", "execute").any { it in q }) return null
    val focus = index.scope.filter { it.dexClass != null }
    if (focus.isEmpty() && listOf("dex", "类名", "哪些类", "方法", "字段", "class", "method", "field")
            .none { it in q }) return null
    val files = index.dexFiles
    if (files.isEmpty()) return null
    dexSearchAnswer(prompt, index, ws, zh, cancelled)?.let { return it }
    val targets = if (focus.isEmpty()) files.map { it to null } else focus.map { index.related(it).single() to it.dexClass }
    fun say(a: String, b: String) = if (zh) a else b
    fun shown(s: String) = s.take(150).replace('`', 'ˋ').replace('\n', ' ').replace('\r', ' ') +
        if (s.length > 150) "…" else ""
    return buildString {
        append(say("DEX 静态索引", "Static DEX index"))
        for ((pos, target) in targets.take(4).withIndex()) {
            val (file, id) = target
            val member = focus.getOrNull(pos)?.dexMember
            val path = file.ref.path
            append("\n\n`./${shown(path)}`\n")
            try {
                val dex = DexReader(ws, file, cancelled)
                val h = dex.header
                val selected = id ?: 0.takeIf { h.classes == 1 }
                val text = buildString detail@{
                    append(say("${h.classes} 个类，方法 ID ${h.methods} 个", "${h.classes} classes, ${h.methods} method IDs"))
                    if (selected == null) {
                        repeat(minOf(8, h.classes)) { i -> append("\n- #$i `${shown(dex.owner(i).name)}`") }
                        if (h.classes > 8) append(say("\n仅列前 8 个类。打开类后可引用其成员。", "\nFirst 8 shown. Cite a class to see members."))
                    } else {
                        val item = dex.detail(selected)
                        if (member != null) {
                            val actual = item.members.singleOrNull { it.method == member.method && it.index == member.index }
                                ?: throw DexFailure(DexProblem.INVALID)
                            append("\n\n`" + shown(item.owner.descriptor + "->" + actual.signature) + "` #" + actual.index)
                            focus[pos].dexSite?.let { site ->
                                val marker = SmaliMarker(site)
                                val original = dex.smali(actual, marker = marker)
                                val linked = DexSymbol.instruction(original.lines()[marker.line]) ?: throw DexFailure(DexProblem.INVALID)
                                append("\n" + site.kind.name + " " + site.offset + " → " + shown(linked.text))
                            }
                            return@detail
                        }
                        val count = item.members.count { it.method }
                        append("\n\n#$selected `${shown(item.owner.name)}`\n")
                        append(say("声明 $count 个方法、${item.members.size - count} 个字段",
                            "$count declared methods, ${item.members.size - count} fields"))
                        item.members.take(14).forEach { append("\n- `${shown(it.signature)}`") }
                        if (item.members.size > 14) append(say("\n仅列前 14 项。", "\nFirst 14 shown."))
                    }
                }
                dex.verify()
                if (selected != null && member != null) index.citeDex(DexAddress(file, selected, member, focus[pos].dexSite))
                else index.citeDex(file, selected)
                append(text)
            } catch (failure: DexFailure) {
                append(if (zh) "未能解析此 DEX 或所选类。" else failure.safeMessage())
            } catch (failure: WorkspaceException) {
                if (!failure.entryUnavailable()) throw failure
                append(say("无法在读取限额内访问。", "Entry unavailable within limits."))
            }
        }
        if (targets.size > 4) append(say("\n\n仅列前 4 项。", "\n\nFirst 4 shown."))
    }
}
