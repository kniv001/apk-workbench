package io.github.kniv001.apkworkbench.features

import io.github.kniv001.apkworkbench.core.workspace.Entry
import io.github.kniv001.apkworkbench.core.workspace.ReadSlice
import io.github.kniv001.apkworkbench.data.APK_KEY
import io.github.kniv001.apkworkbench.data.MANIFEST_PATH
import io.github.kniv001.apkworkbench.data.TABLE_PATH
import io.github.kniv001.apkworkbench.core.resources.isBinaryXml
import java.nio.ByteBuffer
import java.nio.CharBuffer

internal enum class Viewer { TEXT, HEX, RESOURCES }

internal data class FileView(val entry: Entry, val viewer: Viewer, val inDetail: Boolean = true)
internal data class OpenRequest(val entry: Entry)

/** Only registered formats can open automatically. Hex is always a manual choice. */
internal object FileOpening {
    private val textExtensions = setOf(
        "txt", "md", "json", "jsonl", "csv", "tsv", "log", "xml", "yaml", "yml", "toml",
        "ini", "properties", "html", "css", "js", "kt", "kts", "java", "gradle", "smali",
    )

    fun resourcePath(path: String) = path == TABLE_PATH || path == MANIFEST_PATH ||
        (path.startsWith("apk/") && path.endsWith(".xml", ignoreCase = true))

    fun hasDefault(path: String) = path == TABLE_PATH || path.substringAfterLast('.', "").lowercase() in textExtensions

    fun defaultViewer(first: ReadSlice): Viewer? {
        if (first.offset != 0L || !hasDefault(first.ref.path)) return null
        val path = first.ref.path
        if (first.ref.snapshot.sourceKey.startsWith(APK_KEY) && resourcePath(path) &&
            (path == MANIFEST_PATH || path == TABLE_PATH || isBinaryXml(first.bytes) || path.startsWith("apk/res/"))
        ) return Viewer.RESOURCES
        if (path == TABLE_PATH) return null
        // ByteText accounts for malformed bytes even on Android decoders that
        // silently consume an incomplete final character.
        if (first.total == first.bytes.size.toLong()) {
            return if (ByteText(first.bytes).binary) null else Viewer.TEXT
        }
        // A multi-byte character may span the edge of the first page.
        val input = ByteBuffer.wrap(first.bytes)
        val output = CharBuffer.allocate(first.bytes.size)
        val result = Charsets.UTF_8.newDecoder().decode(input, output, false)
        if (result.isError) return null
        output.flip()
        if (output.any { it.isISOControl() && it !in "\r\n\t" }) return null
        return Viewer.TEXT
    }
}
