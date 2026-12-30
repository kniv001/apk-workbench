package io.github.kniv001.apkworkbench.ai

import io.github.kniv001.apkworkbench.core.jni.*
import io.github.kniv001.apkworkbench.core.objects.*
import io.github.kniv001.apkworkbench.core.workspace.*
import org.json.JSONArray
import org.json.JSONObject

private fun ProjectIndex.jniFocus(path: String): IndexRef? {
    if (path.isNotEmpty()) return scope.singleOrNull { it.path == path } ?: file(path)
    return scope.singleOrNull { it.dexMethod != null } ?: scope.singleOrNull { it.soSymbol != null }
}

internal fun inspectJni(
    ws: ReadWorkspace, index: ProjectIndex, path: String, query: String, offset: Int,
    cancelled: () -> Boolean, allowed: (String) -> Boolean, cite: (IndexRef) -> Unit,
): JSONObject {
    val report = JniReader(ws, index, cancelled, allowed).read(index.jniFocus(path))
    val items = JSONArray()
    val result = JSONObject().put("items", items).put("incomplete", report.incomplete)
        .put("evidence", "Static export names only. Runtime binding and dynamic registration are unknown.")
    if (offset !in 0..report.rows.size) return JSONObject().put("error", "Invalid offset")
    var pos = offset
    var budget = 4096
    while (pos < report.rows.size && pos - offset < 512 && items.length() < 8) {
        val row = report.rows[pos]
        if (row.matches(query)) {
            val item = JSONObject().put("match", row.evidence.name).put("abi", row.abi?.take(64))
            row.method?.let {
                item.put("dex", it.ref.path?.take(512)).put("class_index", it.ref.dexClass)
                    .put("method_id", it.ref.dexMethod).put("declaration", it.label.take(512)).put("static", it.static)
                if (it.label.length > 512) item.put("truncated", true)
            }
            row.library?.let { item.put("so", it.path?.take(512)).put("export", it.soSymbol) }
            budget -= item.toString().length
            if (budget < 0 && items.length() > 0) break
            items.put(item)
            row.refs.forEach(cite)
        }
        pos++
    }
    if (pos < report.rows.size) result.put("next_offset", pos)
    return result
}

internal fun jniAnswer(
    prompt: String, index: ProjectIndex, ws: ReadWorkspace, zh: Boolean, cancelled: () -> Boolean,
): String? {
    val q = prompt.lowercase()
    val explicit = "jni" in q || "native 方法" in q || "native method" in q
    if (!explicit && !(index.scope.any { it.dexMethod != null || it.soSymbol != null } &&
            listOf("关联", "对应", "声明", "匹配", "关联库", "match", "declaration").any { it in q })) return null
    if (!io.github.kniv001.apkworkbench.BuildConfig.JNI_BROWSER) return null
    fun say(a: String, b: String) = if (zh) a else b
    if (!index.jniAvailable) return say("当前范围需要同时包含 DEX 和 SO。请引用双方或选择包含二者的分组。",
        "Both a DEX and an SO are required within the current scope. Cite both files or their group.")
    val report = JniReader(ws, index, cancelled).read(index.jniFocus(""))
    fun shown(s: String?) = s.orEmpty().take(160).replace('`', 'ˋ').replace('\n', ' ').replace('\r', ' ')
    return buildString {
        append(say("JNI 静态关联，未验证实际加载和动态注册。", "Static JNI links. Loading and runtime registration are unverified."))
        if (report.incomplete) append(say(" 扫描结果不完整。", " Partial scan."))
        if (report.rows.isEmpty()) append(say(" 未找到匹配。", " No matches."))
        for (row in report.rows.take(8)) {
            val reason = when (row.evidence) {
                JniEvidence.NAME -> say("短名匹配", "Short name")
                JniEvidence.PARAMETERS -> say("长名与参数匹配", "Long name and parameters")
                JniEvidence.AMBIGUOUS -> say("名称有歧义", "Ambiguous")
                JniEvidence.UNCONFIRMED -> say("导出未确认", "Unconfirmed export")
                JniEvidence.UNPAIRED -> say("未找到声明", "No declaration found")
                JniEvidence.ABI_MISMATCH -> say("ABI 目录不符", "ABI mismatch")
            }
            append("\n\n**$reason**")
            row.abi?.let { append(" · `${shown(it)}`") }
            row.method?.let { append("\n`${shown(it.ref.path)}` · `${shown(it.label)}`") }
            row.library?.let { append("\n`${shown(it.path)}` · `${shown(it.soSymbol)}`") }
            row.refs.forEach(index::citeJni)
        }
        if (report.rows.size > 8) append(say("\n\n仅列前 8 项，可从关联页引用双方缩小范围。",
            "\n\nFirst eight results. Cite a pair to narrow the scope."))
    }
}
