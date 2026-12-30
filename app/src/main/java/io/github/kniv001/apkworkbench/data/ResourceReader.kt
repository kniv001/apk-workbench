package io.github.kniv001.apkworkbench.data

import android.util.Xml
import io.github.kniv001.apkworkbench.core.edit.Draft
import io.github.kniv001.apkworkbench.core.resources.*
import io.github.kniv001.apkworkbench.core.workspace.*
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader

internal const val MANIFEST_PATH = "apk/AndroidManifest.xml"
internal const val TABLE_PATH = "apk/resources.arsc"
private const val MIB = 1024 * 1024

internal data class ResourceDocument(
    val snapshot: SnapshotId, val xml: XmlNode?, val info: ManifestInfo?, val table: ResourceTable,
    val manifest: XmlNode?, val gaps: Set<Gap>, val edits: List<Draft> = emptyList(),
)

private fun sourceValue(raw: String): ResourceValue {
    val id = if (raw.startsWith("@0x")) raw.drop(3).toUIntOrNull(16)?.toInt() else null
    return if (id != null) ResourceValue(1, id) else ResourceValue(3, 0, raw)
}

internal fun decodeXml(bytes: ByteArray): XmlNode {
    if (isBinaryXml(bytes)) return binaryXml(bytes)
    val source = bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF")
    valid(source.trimStart().startsWith('<') && '\u0000' !in source && '\uFFFD' !in source)
    valid("<!DOCTYPE" !in source && "<!ENTITY" !in source, Gap.UNSUPPORTED)
    val parser = Xml.newPullParser()
    val tree = XmlTree()
    try {
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        parser.setInput(StringReader(source))
        while (true) {
            when (parser.nextToken()) {
                XmlPullParser.END_DOCUMENT -> return tree.finish()
                XmlPullParser.START_TAG -> {
                    valid(parser.attributeCount <= 512, Gap.LIMIT)
                    tree.open(parser.name, parser.namespace.orEmpty(), parser.lineNumber,
                        List(parser.attributeCount) { i ->
                            XmlAttribute(parser.getAttributeNamespace(i).orEmpty(), parser.getAttributeName(i),
                                sourceValue(parser.getAttributeValue(i)))
                        })
                }
                XmlPullParser.END_TAG -> tree.close(parser.name, parser.namespace.orEmpty())
                XmlPullParser.DOCDECL -> throw DecodeFailure(Gap.UNSUPPORTED)
                XmlPullParser.TEXT, XmlPullParser.CDSECT, XmlPullParser.ENTITY_REF ->
                    if (!parser.text.isNullOrBlank()) tree.text(parser.text)
            }
        }
    } catch (e: DecodeFailure) {
        throw e
    } catch (_: Exception) {
        throw DecodeFailure(Gap.INVALID)
    }
}

/** Only the mounted workspace can supply bytes. Never turn a string from the APK into a host path. */
internal class ResourceReader(private val workspace: ReadWorkspace, private val cancelled: () -> Boolean) {
    private val files = workspace.snapshot.entries.associateBy { it.ref.path }
    private var remaining = 16 * MIB

    private fun check() {
        if (cancelled()) throw WorkspaceException(Problem.CANCELLED)
    }

    private fun bytes(path: String, limit: Int): ByteArray {
        check()
        val entry = files[path] ?: throw DecodeFailure(Gap.MISSING)
        valid(entry.size in 1..minOf(remaining, limit).toLong(), Gap.LIMIT)
        remaining -= entry.size.toInt()
        val buffer = ByteArray(entry.size.toInt())
        var pos = 0
        while (pos < buffer.size) {
            val count = minOf(BLOCK_BYTES, buffer.size - pos)
            val part = workspace.window(entry.ref, pos.toLong(), count, cancelled = cancelled)
            valid(part.bytes.size == count)
            part.bytes.copyInto(buffer, pos)
            pos += count
        }
        return buffer
    }

    fun open(entry: Entry, edits: List<Draft> = emptyList()): ResourceDocument {
        val path = entry.ref.path
        valid(files[path] == entry && path.startsWith("apk/"))
        val gaps = linkedSetOf<Gap>()
        fun <T> optional(block: () -> T): T? = try {
            block()
        } catch (failure: DecodeFailure) {
            gaps.add(failure.gap)
            null
        } catch (failure: WorkspaceException) {
            when (failure.problem) {
                Problem.APK_ENTRY, Problem.APK_METHOD, Problem.APK_PREFIX -> gaps.add(Gap.UNSUPPORTED)
                else -> throw failure
            }
            null
        }
        val table = optional {
            resourceTable(patchTable(bytes(TABLE_PATH, 12 * MIB), edits.filter { it.path == TABLE_PATH }), ::check)
        } ?: ResourceTable(emptyList())
        val xml = if (path == TABLE_PATH) null else optional {
            decodeXml(patchXml(bytes(path, 2 * MIB), edits.filter { it.path == path }, table))
        }
        val manifest = if (path == MANIFEST_PATH) xml else optional { decodeXml(bytes(MANIFEST_PATH, 2 * MIB)) }
        val info = manifest?.let { optional { it.manifest() } }
        if (info?.split == true) gaps.add(Gap.SPLIT)
        if (table.partial) gaps.add(Gap.UNSUPPORTED)
        workspace.verifySnapshot(cancelled)
        return ResourceDocument(workspace.snapshot.id, xml, info.takeIf { path == MANIFEST_PATH }, table, manifest, gaps, edits)
    }

    fun trace(doc: ResourceDocument, id: Int, dpi: Int, sdk: Int): ResourceTrace {
        workspace.verifySnapshot(cancelled)
        if (doc.snapshot != workspace.snapshot.id) throw WorkspaceException(Problem.CHANGED)
        val trace = doc.table.trace(id, dpi, sdk, doc.xml, { path ->
            try {
                patchXml(bytes("apk/$path", 4 * MIB), doc.edits.filter { it.path == "apk/$path" }, doc.table)
            } catch (error: WorkspaceException) {
                if (error.problem in setOf(Problem.APK_ENTRY, Problem.APK_METHOD, Problem.APK_PREFIX)) {
                    throw DecodeFailure(Gap.UNSUPPORTED)
                }
                throw error
            }
        }, ::decodeXml, doc.manifest)
        workspace.verifySnapshot(cancelled)
        return trace
    }
}
