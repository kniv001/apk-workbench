package io.github.kniv001.apkworkbench.ai

import io.github.kniv001.apkworkbench.core.objects.Area
import io.github.kniv001.apkworkbench.core.objects.ProjectIndex
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

internal fun interface ReplyModel {
    fun stream(prompt: String, index: ProjectIndex): Flow<String>
    fun inWorkspace(prompt: String, index: ProjectIndex, source: io.github.kniv001.apkworkbench.core.workspace.ReadWorkspace,
        cancelled: () -> Boolean): Flow<String> = stream(prompt, index)
}

/** Deterministic offline queries over the scoped index and on-demand DEX and ELF metadata. */
internal class DemoModel(private val chinese: Boolean) : ReplyModel {
    private fun say(zh: String, en: String) = if (chinese) zh else en

    override fun inWorkspace(prompt: String, index: ProjectIndex,
        source: io.github.kniv001.apkworkbench.core.workspace.ReadWorkspace, cancelled: () -> Boolean): Flow<String> {
        val result = graphAnswer(prompt, index, source, chinese, cancelled)
            ?: jniAnswer(prompt, index, source, chinese, cancelled)
            ?: dexAnswer(prompt, index, source, chinese, cancelled)
            ?: soAnswer(prompt, index, source, chinese, cancelled)
        return if (result == null) stream(prompt, index) else kotlinx.coroutines.flow.flowOf(result)
    }

    override fun stream(prompt: String, index: ProjectIndex): Flow<String> = flow {
        val output = answer(prompt, index)
        // Split at code point boundaries, even when a file name includes emoji.
        var start = 0
        val step = (output.length / 28).coerceIn(1, 80)
        while (start < output.length) {
            delay(85)
            var end = minOf(start + step, output.length)
            if (end < output.length && output[end - 1].isHighSurrogate()) end++
            emit(output.substring(start, end))
            start = end
        }
    }

    private fun answer(prompt: String, index: ProjectIndex): String {
        val query = prompt.trim().lowercase()
        val largest = listOf("最大", "largest", "biggest").any { it in query }
        val list = listOf("列出", "哪些", "文件", "目录", "list", "files", "summary").any { it in query }
        if (listOf("清空", "删除", "修改", "写入", "覆盖", "delete", "clear", "remove", "write").any { it in query }) {
            return say("当前只能查询文件索引，无法写入、删除或清空数据。", "I can only query the file index. I cannot write, delete or clear data.")
        }
        val structure = listOf("结构", "structure", "overview").any { it in query }
        if (!largest && !list && !structure && index.scope.isEmpty()) return say(
            "这是离线模拟模型。可以问我“有哪些文件”或“哪个文件最大”。可以在项目结构中引用相关文件。",
            "This offline demo can list files or find the largest file. Cite files from project structure to narrow the results.",
        )
        if (index.count == 0) return say("这个工程还没有文件。", "This project has no files.")
        fun row(item: ProjectIndex.Item): String {
            val path = item.path.let { if (it.length <= 120) it else "…" + it.takeLast(119) }
            return "./$path   ·   ${item.bytes} B"
        }
        val count = index.count
        val note = if (index.indexed) say("\n\n仅依据目录索引，未完整校验文件。", "\n\nMetadata only. File contents have not been verified.") else ""
        val prefix = if (index.scope.isEmpty()) "" else say("在引用范围内，", "Within the selection · ")
        if (structure) {
            val summary = index.outline().joinToString("\n") { (area, n) ->
                val name = when (area) {
                    Area.UI -> say("界面", "Interface")
                    Area.ASSETS -> say("资源", "Assets")
                    Area.CODE -> say("代码与组件", "Code and components")
                    Area.CONFIG -> say("配置", "Configuration")
                    Area.DATA -> say("数据", "Data")
                    Area.DOCS -> say("文档", "Documents")
                    Area.OTHER -> say("未分类", "Unclassified")
                }
                "$name · $n"
            }
            return prefix + say("按用途归类，共 $count 个文件", "Files grouped by role · $count") + "\n\n" + summary + note
        }
        if (largest) {
            val top = requireNotNull(index.largest())
            return prefix + say("按文件大小比较，$count 个文件中最大的是", "Largest of $count files") + "\n\n" + row(top) + note
        }
        val files = index.list()
        val more = if (count > files.size) say("，以下是前 8 个", " · first 8 shown") else ""
        return prefix + say(if (prefix.isEmpty()) "这个工程共有 $count 个文件" else "共 $count 个文件", "Files in this project · $count") +
            more + "\n\n" + files.joinToString("\n\n", transform = ::row) + note
    }
}
