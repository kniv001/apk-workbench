package io.github.kniv001.apkworkbench.ai

import io.github.kniv001.apkworkbench.core.workspace.Snapshot
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/** A deliberately small capability. No source handles, mutation commands, history or network. */
internal class ProjectIndex(private val snapshot: Snapshot) {
    data class Item(val path: String, val bytes: Long)
    val count get() = snapshot.entries.size
    val indexed get() = snapshot.indexed
    fun list() = snapshot.entries.take(8).map { Item(it.ref.path, it.size) }
    fun largest() = snapshot.entries.maxByOrNull { it.size }?.let { Item(it.ref.path, it.size) }
}

internal fun interface ReplyModel {
    fun stream(prompt: String, index: ProjectIndex): Flow<String>
}

/** Deterministic offline adapter. Only answers about the project file index. */
internal class DemoModel(private val chinese: Boolean) : ReplyModel {
    private fun say(zh: String, en: String) = if (chinese) zh else en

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
        if (!largest && !list) return say(
            "这是离线模拟模型。可以问我“有哪些文件”或“哪个文件最大”。我只能查看文件名和大小。",
            "This offline demo can list files or find the largest file. I only see names and sizes.",
        )
        if (index.count == 0) return say("这个工程还没有文件。", "This project has no files.")
        fun row(item: ProjectIndex.Item): String {
            val path = item.path.let { if (it.length <= 120) it else "…" + it.takeLast(119) }
            return "./$path   ·   ${item.bytes} B"
        }
        val count = index.count
        val note = if (index.indexed) say("\n\n仅依据目录索引，未完整校验文件。", "\n\nMetadata only. File contents have not been verified.") else ""
        if (largest) {
            val top = requireNotNull(index.largest())
            return say("按文件大小比较，$count 个文件中最大的是", "Largest of $count files") + "\n\n" + row(top) + note
        }
        val files = index.list()
        val more = if (count > files.size) say("，以下是前 8 个", " · first 8 shown") else ""
        return say("这个工程共有 $count 个文件", "Files in this project · $count") +
            more + "\n\n" + files.joinToString("\n\n", transform = ::row) + note
    }
}
