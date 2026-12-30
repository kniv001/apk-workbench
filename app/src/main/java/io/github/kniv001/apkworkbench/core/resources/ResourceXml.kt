package io.github.kniv001.apkworkbench.core.resources

internal const val ANDROID_NS = "http://schemas.android.com/apk/res/android"

internal data class XmlAttribute(
    val namespace: String, val name: String, val value: ResourceValue, val nameId: Int = 0, val offset: Int = -1,
) {
    val displayName get() = when (namespace) {
        ANDROID_NS -> "android:$name"
        "" -> name
        else -> "{$namespace}$name"
    }
}

internal data class XmlNode(
    val name: String, val line: Int, val attributes: List<XmlAttribute>, val children: List<XmlNode>,
    val namespace: String = "", val text: String = "",
) {
    fun attr(key: String, uri: String = ANDROID_NS) =
        attributes.firstOrNull { it.name == key && it.namespace == uri }?.value
    fun tags(key: String) = children.filter { it.name == key && it.namespace.isEmpty() }
    fun walk(visit: (XmlNode) -> Unit) {
        visit(this)
        children.forEach { it.walk(visit) }
    }
}

/** Shared limits and matching rules for binary and source XML. */
internal class XmlTree {
    private class Frame(val node: XmlNode) {
        val children = mutableListOf<XmlNode>()
        val text = StringBuilder()
    }
    private val stack = ArrayDeque<Frame>()
    private var root: XmlNode? = null
    private var count = 0
    private var chars = 0L
    fun open(name: String, ns: String, line: Int, attrs: List<XmlAttribute>) {
        valid(name.isNotBlank() && attrs.distinctBy { it.namespace to it.name }.size == attrs.size)
        count += 1 + attrs.size
        chars += name.length + ns.length + attrs.sumOf { it.name.length + it.namespace.length + (it.value.text?.length ?: 0) }
        valid(stack.size < 96 && attrs.size <= 512 && count <= 50000 && chars <= 4_000_000, Gap.LIMIT)
        stack.addLast(Frame(XmlNode(name, line, attrs, emptyList(), ns)))
    }
    fun text(value: String) {
        valid(stack.isNotEmpty())
        chars += value.length
        valid(chars <= 4_000_000 && stack.last().text.length + value.length <= 65536, Gap.LIMIT)
        stack.last().text.append(value)
    }
    fun close(name: String, ns: String) {
        valid(stack.isNotEmpty())
        val frame = stack.removeLast()
        val node = frame.node.copy(children = frame.children, text = frame.text.toString())
        valid(node.name == name && node.namespace == ns)
        if (stack.isEmpty()) {
            valid(root == null)
            root = node
        } else {
            stack.last().children.add(node)
        }
    }
    fun finish(): XmlNode {
        valid(stack.isEmpty())
        return root ?: throw DecodeFailure(Gap.INVALID)
    }
}

internal fun binaryXml(bytes: ByteArray): XmlNode {
    val xml = Chunk(bytes)
    valid(xml.type == 3)
    var strings: StringPool? = null
    var map: Chunk? = null
    val namespaces = ArrayDeque<Pair<Int, Int>>()
    val tree = XmlTree()
    xml.children { node ->
        when (node.type) {
            1 -> {
                valid(strings == null)
                strings = StringPool(node)
            }
            0x180 -> {
                valid(map == null && (node.size - node.header) % 4 == 0)
                map = node
            }
            in 0x100..0x104 -> {
                val pool = strings ?: throw DecodeFailure(Gap.INVALID)
                val ext = node.header
                valid(ext >= 16)
                when (node.type) {
                    0x102 -> {
                        val first = node.short(ext + 8)
                        val width = node.short(ext + 10)
                        val count = node.short(ext + 12)
                        valid(width >= 20 && first >= 20 && count <= 512)
                        node.range(ext + first, width * count)
                        val attributes = List(count) { i ->
                            val attr = ext + first + i * width
                            val key = node.int(attr + 4)
                            val name = pool[key]
                            val ids = map
                            val id = if (ids != null && key < (ids.size - ids.header) / 4)
                                ids.int(ids.header + key * 4) else 0
                            val typed = node.value(attr + 12, pool)
                            val raw = node.int(attr + 8)
                            val value = if (typed.type == 0 && raw != -1) ResourceValue(3, 0, pool[raw]) else typed
                            XmlAttribute(pool.optional(node.int(attr)), name, value, id, node.base + attr)
                        }
                        tree.open(pool[node.int(ext + 4)], pool.optional(node.int(ext)), node.int(8), attributes)
                    }
                    0x103 -> tree.close(pool[node.int(ext + 4)], pool.optional(node.int(ext)))
                    0x104 -> tree.text(pool[node.int(ext)])
                    else -> {
                        val binding = node.int(ext) to node.int(ext + 4)
                        pool.optional(binding.first)
                        pool[binding.second]
                        if (node.type == 0x100) namespaces.addLast(binding)
                        else valid(namespaces.removeLastOrNull() == binding)
                    }
                }
            }
            else -> throw DecodeFailure(Gap.UNSUPPORTED)
        }
    }
    valid(namespaces.isEmpty())
    return tree.finish()
}

internal data class Launcher(val name: String, val target: String?, val icon: ResourceValue?, val disabled: Boolean)
internal data class ManifestInfo(
    val packageName: String, val version: String, val sdk: String, val application: XmlNode?,
    val launchers: List<Launcher>, val split: Boolean,
)

internal fun XmlNode.manifest(): ManifestInfo {
    valid(name == "manifest" && namespace.isEmpty())
    val pkg = attr("package", "")?.text ?: throw DecodeFailure(Gap.INVALID)
    fun qualify(raw: String) = when {
        raw.startsWith('.') -> pkg + raw
        '.' in raw -> raw
        else -> "$pkg.$raw"
    }
    val app = tags("application").singleOrNull()
    val sdk = tags("uses-sdk").firstOrNull()
    valid(pkg.length <= 1024, Gap.LIMIT)
    val launchers = app?.children.orEmpty().mapNotNull { component ->
        if (component.namespace.isNotEmpty() || component.name !in listOf("activity", "activity-alias")) return@mapNotNull null
        val entry = component.tags("intent-filter").any { filter ->
            filter.tags("action").any { it.attr("name")?.text == "android.intent.action.MAIN" } &&
                filter.tags("category").any { it.attr("name")?.text == "android.intent.category.LAUNCHER" }
        }
        if (!entry) return@mapNotNull null
        val name = component.attr("name")?.text ?: return@mapNotNull null
        val target = if (component.name == "activity-alias") component.attr("targetActivity")?.text?.let(::qualify) else null
        Launcher(qualify(name), target, component.attr("icon") ?: app?.attr("icon"),
            app?.attr("enabled")?.label == "false" || component.attr("enabled")?.label == "false")
    }
    return ManifestInfo(pkg, listOfNotNull(attr("versionName")?.label, attr("versionCode")?.label).joinToString(" · "),
        listOf(sdk?.attr("minSdkVersion")?.label ?: "–", sdk?.attr("targetSdkVersion")?.label ?: "–").joinToString(" → "),
        app, launchers, attr("split", "") != null || tags("uses-split").isNotEmpty() ||
            app?.attr("isSplitRequired")?.label == "true" || attr("requiredSplitTypes") != null)
}
