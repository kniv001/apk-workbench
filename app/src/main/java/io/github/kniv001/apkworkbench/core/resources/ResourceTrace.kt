package io.github.kniv001.apkworkbench.core.resources

internal data class TraceStep(
    val via: String, val entry: ResourceEntry, val file: String?, val alternatives: List<Config>,
)
internal data class TraceImage(val via: String, val bytes: ByteArray? = null, val vector: XmlNode? = null, val color: Int? = null)
internal data class ResourceTrace(
    val steps: List<TraceStep>, val users: Set<String>, val gaps: Set<Gap>, val images: List<TraceImage>,
)

/** Follow one configuration at each hop. Only traverse drawable edges, never arbitrary file strings. */
internal fun ResourceTable.trace(
    id: Int, dpi: Int, sdk: Int, document: XmlNode?, read: (String) -> ByteArray,
    parse: (ByteArray) -> XmlNode = ::binaryXml, manifest: XmlNode? = null,
): ResourceTrace {
    val steps = mutableListOf<TraceStep>()
    val images = mutableListOf<TraceImage>()
    val gaps = linkedSetOf<Gap>()
    val users = linkedSetOf<String>()
    val active = mutableSetOf<Int>()
    val visited = mutableSetOf<Int>()
    val documents = mutableListOf<XmlNode>()
    if (document != null) documents.add(document)
    if (manifest != null && manifest !== document) documents.add(manifest)
    if (partial) gaps.add(Gap.UNSUPPORTED)
    var attempts = 0
    fun follow(next: Int, via: String) {
        if (++attempts > 32 || active.size >= 12) { gaps.add(Gap.LIMIT); return }
        if (!active.add(next)) { gaps.add(Gap.CYCLE); return }
        try {
            val entry = select(next, dpi, sdk)
            visited.add(next)
            val candidates = byId.getValue(next).map { it.config }.distinct()
            if (candidates.any { it.other }) gaps.add(Gap.CONFIG)
            val value = entry.value
            val path = value.text?.takeIf {
                entry.type !in setOf("string", "plurals") && it.startsWith("res/")
            }
            steps.add(TraceStep(via, entry, path, candidates))
            val ref = value.reference
            when {
                ref != null -> follow(ref, "@")
                path != null -> {
                    valid(path.length <= 1024 && path.split('/').none { it.isEmpty() || it == "." || it == ".." }, Gap.INVALID)
                    val bytes = read(path)
                    if (isBinaryXml(bytes) || path.endsWith(".xml") || bytes.firstOrNull() == 60.toByte()) {
                        valid(bytes.size <= 2 * 1024 * 1024, Gap.LIMIT)
                        val xml = parse(bytes)
                        documents.add(xml)
                        if (xml.name == "vector") {
                            images.add(TraceImage(via, vector = xml))
                        } else {
                            val before = attempts
                            xml.walk { node ->
                                if (attempts >= 32) { gaps.add(Gap.LIMIT); return@walk }
                                for (attr in node.attributes) {
                                    if (attr.namespace != ANDROID_NS || attr.name !in listOf("drawable", "src", "icon")) continue
                                    val linked = reference(attr.value)
                                    if (linked != null) follow(linked, node.name + " · " + attr.name)
                                    else gaps.add(Gap.UNSUPPORTED)
                                }
                            }
                            if (before == attempts) gaps.add(Gap.UNSUPPORTED)
                        }
                    } else images.add(TraceImage(via, bytes = bytes))
                }
                value.type in 28..31 -> images.add(TraceImage(via, color = value.data))
                value.type in listOf(-1, 2, 7, 8) -> gaps.add(Gap.UNSUPPORTED)
            }
        } catch (failure: DecodeFailure) {
            gaps.add(failure.gap)
        } finally {
            active.remove(next)
        }
    }
    follow(id, "")
    // Direct reverse edges only, scoped to the table and XML actually opened by this query.
    val paths = steps.mapNotNullTo(mutableSetOf()) { it.file }
    val sources = visited.toMutableSet()
    fun addUser(user: String) {
        if (users.size < 128) users.add(user.take(320)) else gaps.add(Gap.LIMIT)
    }
    for (entry in entries) {
        if (entry.value.text in paths && entry.type != "string") {
            sources.add(entry.id)
            addUser(entry.id.hexId() + "  " + entry.key + " · " + entry.config.label)
        }
    }
    for (entry in entries) {
        if (entry.value.reference in sources) addUser(entry.id.hexId() + "  " + entry.key + " → " + entry.value.label)
    }
    for (xml in documents) xml.walk { node ->
        for (attr in node.attributes) {
            if (reference(attr.value) in sources) {
                val name = node.attr("name")?.text ?: node.name
                val line = if (node.line > 0) " · L" + node.line else ""
                addUser(name.take(120) + " · " + attr.displayName.take(100) + " → " + attr.value.label.take(64) + line)
            }
        }
    }
    if (images.size > 8) gaps.add(Gap.LIMIT)
    return ResourceTrace(steps, users, gaps, images.take(8))
}

internal fun isBinaryXml(bytes: ByteArray) = bytes.size >= 8 && bytes[0].toInt() == 3 &&
    bytes[1].toInt() == 0 && bytes[2].toInt() == 8 && bytes[3].toInt() == 0
