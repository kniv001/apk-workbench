package io.github.kniv001.apkworkbench.ai

import io.github.kniv001.apkworkbench.core.elf.*
import io.github.kniv001.apkworkbench.core.objects.ProjectIndex
import io.github.kniv001.apkworkbench.core.workspace.*
import org.json.JSONArray
import org.json.JSONObject

internal fun inspectSo(
    source: ReadWorkspace, file: Entry, exports: Boolean, query: String, offset: Int, cancelled: () -> Boolean,
): JSONObject {
    val reader = ElfReader(source, file, cancelled)
    val info = reader.summary()
    val symbols = if (exports) reader.exports() else null
    val names = symbols?.names ?: info.names?.needed.orEmpty()
    val issue = if (symbols == null) info.issue else symbols.issue
    if (offset !in 0..names.size) return JSONObject().put("error", "Invalid offset")
    val rows = JSONArray()
    val data = JSONObject().put("path", file.ref.path).put("arch", info.arch).put("bits", info.bits)
        .put("load_segments", info.loads.size).put("soname", info.names?.soname)
        .put("directory_abi_mismatch", info.mismatchedAbi(file.ref.path))
        .put("section", if (exports) "exports" else "needed").put("issue", issue?.name)
        .put("items", rows).put("offset", offset)
    var cursor = offset
    var remaining = 2048
    while (cursor < names.size && rows.length() < 16 && cursor - offset < 512) {
        val name = names[cursor]
        if (name.contains(query, ignoreCase = true)) {
            if (name.length > remaining) break
            rows.put(name)
            remaining -= name.length
        }
        cursor++
    }
    if (cursor < names.size) data.put("next_offset", cursor)
    return data
}

internal fun soAnswer(
    prompt: String, index: ProjectIndex, source: ReadWorkspace, zh: Boolean, cancelled: () -> Boolean,
): String? {
    val files = index.soFiles
    if (files.isEmpty()) return null
    val q = prompt.lowercase()
    if (listOf("修改", "删除", "执行", "运行", "写入", "覆盖", "delete", "write", "execute").any { it in q }) return null
    val exports = listOf("符号", "导出", "export", "symbol").any { it in q }
    val library = Regex("(^|[^a-z0-9])(so|elf|abi)([^a-z0-9]|$)").containsMatchIn(q) ||
        listOf("原生库", "动态库", "共享库", "native librar").any { it in q }
    if (!library && (index.scope.isEmpty() || (!exports && listOf("架构", "依赖", "arch", "depend").none { it in q }))) return null
    fun say(a: String, b: String) = if (zh) a else b
    fun label(text: String) = text.take(128).replace('`', 'ˋ').replace('\n', ' ').replace('\r', ' ') +
        if (text.length > 128) "…" else ""
    return buildString {
        append(say("原生库静态信息", "Native library metadata"))
        for (file in files.take(4)) {
            val path = file.ref.path
            append("\n\n`./${label(path)}`\n")
            try {
                val reader = ElfReader(source, file, cancelled)
                val info = reader.summary()
                append("${info.arch} · ELF${info.bits}")
                info.names?.soname?.let { append(" · `${label(it)}`") }
                info.mismatchedAbi(path)?.let { append(say(" · 目录架构不符", " · ABI path mismatch")) }
                val symbols = if (exports) reader.exports() else null
                val issue = if (symbols == null) info.issue else symbols.issue
                val rows = symbols?.names ?: info.names?.needed.orEmpty()
                append(if (exports) say("\n导出符号", "\nExports") else say("\n依赖", "\nDependencies"))
                if (issue != null) append(say(" · 信息不完整", " · incomplete"))
                else append(" · ${rows.size}")
                rows.take(12).forEach { append("\n- `${label(it)}`") }
                if (rows.size > 12) append("\n…")
                index.citeSo(file)
            } catch (_: ElfFailure) {
                append(say("无法解析此共享对象。", "Cannot inspect this shared object."))
            } catch (e: WorkspaceException) {
                if (!e.entryUnavailable()) throw e
                append(say("当前文件不可读。", "Entry unavailable."))
            }
        }
        if (files.size > 4) append(say("\n\n仅列出前 4 项，可引用单个库。", "\n\nFirst four entries. Cite a library for details."))
    }
}
