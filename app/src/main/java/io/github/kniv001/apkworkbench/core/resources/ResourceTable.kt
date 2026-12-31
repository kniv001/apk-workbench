package io.github.kniv001.apkworkbench.core.resources

internal fun densityName(dpi: Int) = when (dpi) {
    0 -> "default"
    120 -> "ldpi"
    160 -> "mdpi"
    213 -> "tvdpi"
    240 -> "hdpi"
    320 -> "xhdpi"
    480 -> "xxhdpi"
    640 -> "xxxhdpi"
    65534 -> "anydpi"
    65535 -> "nodpi"
    else -> "${dpi}dpi"
}

internal data class Config(val dpi: Int, val sdk: Int, val other: Boolean = false) {
    val label get() = densityName(dpi) + (if (sdk > 0) " · v$sdk" else "") + if (other) " + ?" else ""
}
internal data class ResourceEntry(
    val id: Int, val owner: String, val type: String, val name: String,
    val config: Config, val value: ResourceValue, val offset: Int = 0,
) {
    val key get() = "$type/$name"
    // Unknown qualifiers may share a display label. Only the snapshot-local offset disambiguates them.
    val variantFamily get() = "variant/${id.hexId()}/d${config.dpi}-v${config.sdk}" + if (config.other) "-other" else ""
    val variant get() = "$variantFamily#$offset"
}

internal class ResourceTable(val entries: List<ResourceEntry>, val partial: Boolean = false) {
    val byId = entries.groupBy { it.id }

    private val byName by lazy { entries.distinctBy { it.id }.groupBy { it.key } }

    /** Names are a lookup aid only. Never pick the first colliding ID. */
    fun reference(value: ResourceValue): Int? {
        value.reference?.let { return it }
        val raw = value.text ?: return null
        if (!raw.startsWith('@')) return null
        val target = raw.drop(1)
        if (target.startsWith("0x")) return target.drop(2).toUIntOrNull(16)?.toInt()
        val owner = target.substringBefore(':', "")
        val key = target.substringAfter(':')
        return byName[key].orEmpty().asSequence().filter { owner.isEmpty() || it.owner == owner }
            .map { it.id }.distinct().take(2).singleOrNull()
    }

    fun select(id: Int, dpi: Int, sdk: Int): ResourceEntry {
        val all = byId[id] ?: throw DecodeFailure(Gap.MISSING)
        val candidates = all.filter { !it.config.other && it.config.sdk <= sdk }
        valid(candidates.isNotEmpty(), Gap.CONFIG)
        // Android prefers anydpi, then the closest density at or above the request,
        // otherwise the highest lower bucket. Only compare SDK within the winning density.
        fun rank(item: ResourceEntry): Int {
            val density = item.config.dpi.takeIf { it != 0 } ?: 160
            return when {
                density == 65534 -> -1
                density >= dpi -> density - dpi
                else -> 131072 - density
            }
        }
        val best = candidates.minOf(::rank)
        val bucket = candidates.filter { rank(it) == best }
        val version = bucket.maxOf { it.config.sdk }
        val options = bucket.filter { it.config.sdk == version }
        val exact = options.filter { it.config.dpi == dpi }
        return exact.ifEmpty { options }.singleOrNull() ?: throw DecodeFailure(Gap.AMBIGUOUS)
    }
}

/** Read the ARSC package/type/key pools, without loading any target code or Android resources. */
internal fun resourceTable(bytes: ByteArray, check: () -> Unit = {}): ResourceTable {
    val table = Chunk(bytes)
    valid(table.type == 2 && table.header >= 12)
    val entries = ArrayList<ResourceEntry>()
    var pool: StringPool? = null
    var packages = 0
    var slots = 0
    var nameBudget = 4 * 1024 * 1024
    var partial = false
    table.children { pkg ->
        check()
        when (pkg.type) {
            1 -> {
                valid(pool == null)
                pool = StringPool(pkg)
            }
            0x200 -> {
                val strings = pool ?: throw DecodeFailure(Gap.INVALID)
                valid(++packages <= 64 && pkg.header >= 284)
                val packageId = pkg.int(8)
                valid(packageId in 0..255)
                val owner = pkg.string(12, 256, false).substringBefore('\u0000')
                val types = StringPool(pkg.child(pkg.int(268)))
                val keys = StringPool(pkg.child(pkg.int(276)))
                val bias = if (pkg.header >= 288) pkg.int(284) else 0
                valid(bias in 0..255)
                pkg.children typeChunk@{ chunk ->
                    if (chunk.type != 0x201) {
                        if (chunk.type !in listOf(1, 0x202, 0x204, 0x205)) partial = true
                        return@typeChunk
                    }
                    check()
                    valid(chunk.header >= 48)
                    val type = chunk.byte(8)
                    val flags = chunk.byte(9)
                    val count = chunk.int(12)
                    val data = chunk.int(16)
                    valid(type in 1..(255 - bias) && flags in 0..2 && count in 0..65536)
                    slots += count
                    valid(slots <= 4_000_000, Gap.LIMIT)
                    val width = if (flags == 2) 2 else 4
                    valid(data in (chunk.header + width * count)..chunk.size)
                    val configSize = chunk.int(20)
                    valid(configSize in 28..(chunk.header - 20))
                    val other = (4 until configSize).any {
                        it != 14 && it != 15 && it != 24 && it != 25 && chunk.byte(20 + it) != 0
                    }
                    val config = Config(chunk.short(34), chunk.short(44), other)
                    val typeName = types[type - 1]
                    val prefix = (packageId shl 24) or ((type + bias) shl 16)
                    for (i in 0 until count) {
                        if (i % 512 == 0) check()
                        val slot = chunk.header + i * width
                        val index = if (flags == 1) chunk.short(slot) else i
                        val offset = when (flags) {
                            1 -> chunk.short(slot + 2) * 4
                            2 -> chunk.short(slot).let { if (it == 65535) -1 else it * 4 }
                            else -> chunk.int(slot)
                        }
                        if (offset == -1) continue
                        valid(offset in 0..(chunk.size - data - 8))
                        val at = data + offset
                        val size = chunk.short(at)
                        val entryFlags = chunk.short(at + 2)
                        val compact = entryFlags and 8 != 0
                        val key = keys[if (compact) size else chunk.int(at + 4)]
                        nameBudget -= typeName.length + key.length
                        valid(entries.size < 100000 && nameBudget >= 0 && typeName.length + key.length <= 1024, Gap.LIMIT)
                        val value = when {
                            entryFlags and 1 != 0 -> {
                                valid(!compact && size >= 16)
                                chunk.range(at, size)
                                val n = chunk.int(at + 12)
                                valid(n in 0..((chunk.size - at - size) / 12))
                                ResourceValue(-1, n)
                            }
                            compact -> {
                                val kind = entryFlags ushr 8
                                val raw = chunk.int(at + 4)
                                ResourceValue(kind, raw, if (kind == 3) strings[raw] else null)
                            }
                            else -> {
                                valid(size >= 8)
                                chunk.value(at + size, strings)
                            }
                        }
                        entries.add(ResourceEntry(prefix or index, owner, typeName, key, config, value, chunk.base + at))
                    }
                }
            }
            else -> partial = true
        }
    }
    valid(packages == table.int(8) && pool != null)
    return ResourceTable(entries, partial)
}
