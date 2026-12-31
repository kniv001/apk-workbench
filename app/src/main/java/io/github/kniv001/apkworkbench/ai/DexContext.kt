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

internal fun DexFailure.safeMessage() = when (reason) {
    DexProblem.VERSION -> "Unsupported DEX version"
    DexProblem.INVALID -> "Invalid DEX or index"
    DexProblem.LIMIT -> "DEX read limit"
}

internal fun dexAnswer(
    prompt: String, index: ProjectIndex, ws: ReadWorkspace, zh: Boolean, cancelled: () -> Boolean,
): String? {
    val q = prompt.lowercase()
    if (listOf("修改", "删除", "清空", "执行", "运行", "写入", "覆盖", "delete", "write", "execute").any { it in q }) return null
    val focus = index.scope.filter { it.dexClass != null }
    if (focus.isEmpty() && listOf("dex", "类名", "哪些类", "方法", "字段", "class", "methods", "fields")
            .none { it in q }) return null
    val files = index.dexFiles
    if (files.isEmpty()) return null
    val targets = if (focus.isEmpty()) files.map { it to null } else focus.map { index.related(it).single() to it.dexClass }
    fun say(a: String, b: String) = if (zh) a else b
    fun shown(s: String) = s.take(150).replace('`', 'ˋ').replace('\n', ' ').replace('\r', ' ') +
        if (s.length > 150) "…" else ""
    return buildString {
        append(say("DEX 静态索引", "Static DEX index"))
        for ((file, id) in targets.take(4)) {
            val path = file.ref.path
            append("\n\n`./${shown(path)}`\n")
            try {
                val dex = DexReader(ws, file, cancelled)
                val h = dex.header
                val selected = id ?: 0.takeIf { h.classes == 1 }
                val text = buildString {
                    append(say("${h.classes} 个类，方法 ID ${h.methods} 个", "${h.classes} classes, ${h.methods} method IDs"))
                    if (selected == null) {
                        repeat(minOf(8, h.classes)) { i -> append("\n- #$i `${shown(dex.owner(i).name)}`") }
                        if (h.classes > 8) append(say("\n仅列前 8 个类。打开类后可引用其成员。", "\nFirst 8 shown. Cite a class to see members."))
                    } else {
                        val item = dex.detail(selected)
                        val count = item.members.count { it.method }
                        append("\n\n#$selected `${shown(item.owner.name)}`\n")
                        append(say("声明 $count 个方法、${item.members.size - count} 个字段",
                            "$count declared methods, ${item.members.size - count} fields"))
                        item.members.take(14).forEach { append("\n- `${shown(it.signature)}`") }
                        if (item.members.size > 14) append(say("\n仅列前 14 项。", "\nFirst 14 shown."))
                    }
                }
                dex.verify()
                index.citeDex(file, selected)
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
