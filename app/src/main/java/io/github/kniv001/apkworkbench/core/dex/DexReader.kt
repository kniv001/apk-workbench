package io.github.kniv001.apkworkbench.core.dex

import io.github.kniv001.apkworkbench.core.workspace.*

/** Physical path and snapshot are carried by Entry. An index is only meaningful inside that entry. */
internal enum class DexProblem { VERSION, INVALID, LIMIT }
internal class DexFailure(val reason: DexProblem, val recordOnly: Boolean = false) : Exception(reason.name)
internal fun dexCheck(ok: Boolean, reason: DexProblem = DexProblem.INVALID) {
    if (!ok) throw DexFailure(reason)
}

internal fun dexMagic(bytes: ByteArray) = bytes.size >= 8 && bytes[0] == 100.toByte() &&
    bytes[1] == 101.toByte() && bytes[2] == 120.toByte() && bytes[3] == 10.toByte() &&
    (4..6).all { bytes[it].toInt() in 48..57 } && bytes[7].toInt() == 0

internal data class DexHeader(val version: String, val strings: Int, val types: Int, val fields: Int,
    val methods: Int, val classes: Int)
internal data class DexSection(val start: Int, val end: Int, val items: Int)
internal data class DexClass(val index: Int, val descriptor: String) {
    val name get() = descriptor.substring(1, descriptor.length - 1).replace('/', '.')
}
internal data class DexMember(val method: Boolean, val index: Int, val signature: String, val access: Int,
    val codeOffset: Int = 0, val direct: Boolean = false) {
    val native get() = method && access and 0x100 != 0 && codeOffset == 0
}
internal data class DexDetail(val owner: DexClass, val parent: String?, val interfaces: List<String>,
    val access: Int, val members: List<DexMember>)
internal data class DexCatch(val start: Int, val end: Int, val type: String?, val handler: Int)
internal data class DexBody(val registers: Int, val inputs: Int, val outputs: Int, val units: Int, val words: List<Int>, val tries: Int, val debugOffset: Int)

/** One short-lived decoder per request. No class loading, materialized bytecode graph or unbounded seeks. */
internal class DexReader private constructor(
    size: Long, private val cancelled: () -> Boolean, private val verifySource: () -> Unit,
    window: (() -> Unit) -> WindowBytes,
) {
    constructor(source: ReadWorkspace, entry: Entry, cancelled: () -> Boolean = { false }) :
        this(entry.size, cancelled, { source.verifySnapshot(cancelled) },
            { before -> source.decoderBytes(entry, cancelled, before) })

    /** Immutable transaction input. The caller owns the random-access handle. */
    constructor(size: Int, read: (Int, Int) -> ByteArray) :
        this(size.toLong(), { false }, {}, { before -> WindowBytes(size.toLong(), 16384, read, before) })

    private val bytes = window {
        tick()
        dexCheck(++reads <= 256, DexProblem.LIMIT)
    }
    private var reads = 0
    private var chars = 0
    private var work = 0
    private val length: Int
    private val data: Int
    private val strings: Table
    private val types: Table
    private val prototypes: Table
    private val fields: Table
    private val methods: Table
    private val classes: Table
    val header: DexHeader

    private fun tick() {
        if (cancelled()) throw WorkspaceException(Problem.CANCELLED)
        dexCheck(++work <= 2_000_000, DexProblem.LIMIT)
    }

    private fun range(at: Int, size: Int) {
        dexCheck(at >= 0 && size >= 0 && at <= length - size)
    }

    private fun byte(at: Int): Int {
        range(at, 1)
        return bytes[at]
    }
    private fun short(at: Int) = byte(at) or (byte(at + 1) shl 8)
    private fun word(at: Int) = short(at) or (short(at + 2) shl 16)
    private fun uint(at: Int) = word(at).also { dexCheck(it >= 0) }

    private inner class Table(at: Int, val width: Int, max: Int = 65536) {
        val count = uint(at)
        val start = uint(at + 4)
        init {
            dexCheck(count <= max, DexProblem.LIMIT)
            dexCheck((count == 0 && start == 0) || (count > 0 && start >= 112 && start % 4 == 0))
            range(start, count * width)
        }
        fun row(i: Int): Int {
            tick()
            dexCheck(i in 0 until count)
            return start + i * width
        }
    }

    init {
        dexCheck(size <= 128L * 1024 * 1024, DexProblem.LIMIT)
        length = size.toInt()
        dexCheck(length >= 112 && dexMagic(ByteArray(8) { byte(it).toByte() }))
        val version = (4..6).map { byte(it).toChar() }.joinToString("")
        dexCheck(version in setOf("035", "037", "038", "039", "040"), DexProblem.VERSION)
        dexCheck(uint(32) == length && uint(36) == 112 && word(40) == 0x12345678)
        data = uint(108)
        dexCheck(data in 112 until length && data % 4 == 0 && uint(104) == length - data)
        strings = Table(56, 4, 1_000_000)
        types = Table(64, 4)
        prototypes = Table(72, 12)
        fields = Table(80, 8)
        methods = Table(88, 8)
        classes = Table(96, 32)
        var end = 112
        for (t in listOf(strings, types, prototypes, fields, methods, classes)) {
            if (t.count == 0) continue
            dexCheck(t.start >= end)
            end = t.start + t.count * t.width
        }
        dexCheck(end <= data && classes.count <= types.count)
        val map = pointer(uint(52), 4)
        range(map, 28)
        header = DexHeader(version, strings.count, types.count, fields.count, methods.count, classes.count)
        // The map is normally at the very end. Seeking there eagerly expands an entire DEFLATE entry.
        if (length <= BLOCK_BYTES) checkMap()
    }

    var annotations: DexSection? = null
        private set
    var encodedArrays: DexSection? = null
        private set

    fun checkMap(): Int {
        val map = pointer(uint(52), 4)
        val count = uint(map)
        dexCheck(count in 2..256)
        range(map + 4, count * 12)
        val listed = mutableMapOf<Int, Pair<Int, Int>>()
        var last = -1
        repeat(count) { i ->
            val at = map + 4 + i * 12
            val offset = uint(at + 8)
            val n = uint(at + 4)
            dexCheck(offset > last && offset < length && n > 0 && listed.put(short(at), n to offset) == null)
            last = offset
        }
        dexCheck(listed[0] == (1 to 0) && listed[0x1000] == (1 to map))
        listOf(strings, types, prototypes, fields, methods, classes).forEachIndexed { i, table ->
            val pair = if (table.count == 0) null else table.count to table.start
            dexCheck(listed[i + 1] == pair)
        }
        fun section(type: Int): DexSection? {
            val (items, start) = listed[type] ?: return null
            val end = listed.values.filter { it.second > start }.minOfOrNull { it.second } ?: length
            dexCheck(start >= data && items <= end - start)
            return DexSection(start, end, items)
        }
        annotations = section(0x2004)
        encodedArrays = section(0x2005)
        return count
    }

    private fun pointer(at: Int, alignment: Int = 1): Int {
        dexCheck(at in data until length && at % alignment == 0)
        return at
    }

    private inner class Cursor(var at: Int) {
        fun next() = byte(at++)
        fun uleb(): Int {
            var value = 0
            for (i in 0..4) {
                val part = next()
                if (i == 4) dexCheck(part <= 7)
                value = value or ((part and 127) shl (7 * i))
                if (part < 128) return value
            }
            throw DexFailure(DexProblem.INVALID)
        }
        fun continuation(): Int {
            val b = next()
            dexCheck(b in 128..191)
            return b and 63
        }
    }

    // Modified UTF-8 counts UTF-16 code units, including separately encoded surrogate pairs.
    fun string(index: Int, max: Int = 65536): String = checkNotNull(readString(index, max, null))

    internal fun readString(index: Int, max: Int, filter: AsciiNeedle?): String? {
        val c = Cursor(pointer(uint(strings.row(index))))
        val size = c.uleb()
        if (size > max) throw DexFailure(DexProblem.LIMIT, recordOnly = true)
        dexCheck(size <= 4_194_304 - chars, DexProblem.LIMIT)
        chars += size
        range(c.at, size + 1)
        if (filter != null && size >= 1024) {
            val ascii = filter.match(bytes, c.at, size) { tick() }
            if (ascii != null) {
                dexCheck(byte(c.at + size) == 0)
                return if (ascii) filter.text(size) else null
            }
        }
        val result = CharArray(size)
        for (i in result.indices) {
            if (i % 1024 == 0) tick()
            val a = c.next()
            result[i] = when (a) {
                in 1..127 -> a
                in 192..223 -> (((a and 31) shl 6) or c.continuation()).also { dexCheck(it == 0 || it >= 128) }
                in 224..239 -> (((a and 15) shl 12) or (c.continuation() shl 6) or c.continuation())
                    .also { dexCheck(it >= 2048) }
                else -> throw DexFailure(DexProblem.INVALID)
            }.toChar()
        }
        dexCheck(c.next() == 0)
        return result.concatToString()
    }

    private fun name(index: Int): String = string(index, 2048).also { s ->
        dexCheck(s.isNotEmpty() && s.none { it.isISOControl() })
    }

    internal fun type(index: Int, objectOnly: Boolean = false, allowVoid: Boolean = false): String {
        val raw = name(uint(types.row(index)))
        val base = raw.dropWhile { it == '[' }
        dexCheck(raw.length - base.length <= 255 && (!objectOnly || raw == base))
        when {
            base.startsWith('L') -> dexCheck(base.length >= 3 && base.last() == ';' &&
                base.substring(1, base.lastIndex).none { it == ';' || it == '[' || it == '.' })
            objectOnly -> throw DexFailure(DexProblem.INVALID)
            else -> dexCheck(base.length == 1 && (base[0] in "ZBSCIJFD" || (allowVoid && raw == "V")))
        }
        return raw
    }

    private fun typeList(at: Int, objects: Boolean): List<String> {
        if (at == 0) return emptyList()
        val n = uint(pointer(at, 4))
        dexCheck(n <= 1024, DexProblem.LIMIT)
        range(at + 4, n * 2)
        return List(n) { type(short(at + 4 + it * 2), objectOnly = objects) }
    }

    fun owner(index: Int) = DexClass(index, type(uint(classes.row(index)), objectOnly = true))

    // class_defs follow dependency order. Only type_ids can be searched by descriptor.
    // Allocate numeric offsets only when an exact lookup needs the class definitions.
    private fun indexClasses(): IntArray {
        val slots = IntArray(types.count) { -1 }
        for (i in 0 until classes.count) {
            val id = uint(classes.row(i))
            dexCheck(id in slots.indices && slots[id] == -1)
            slots[id] = i
        }
        return slots
    }
    private val definitions by lazy(LazyThreadSafetyMode.NONE) { indexClasses() }

    private fun typeIndex(descriptor: String): Int? {
        fun at(i: Int) = name(uint(types.row(i)))
        var lo = 0
        var hi = types.count
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (at(mid) < descriptor) lo = mid + 1 else hi = mid
        }
        if (lo == types.count || at(lo) != descriptor) return null
        dexCheck(lo + 1 == types.count || at(lo + 1) != descriptor)
        return lo
    }

    fun classIndex(descriptor: String): Int? = typeIndex(descriptor)?.let { definitions[it].takeIf { id -> id >= 0 } }

    /** Use sorted class and name columns to narrow the local ID range before decoding prototypes. */
    internal fun localId(symbol: DexSymbol): Int? {
        val owner = typeIndex(symbol.owner) ?: return null
        val table = if (symbol.method) methods else fields
        val targetName = symbol.signature.substringBefore(if (symbol.method) '(' else ':')
        fun compare(id: Int): Int {
            val at = table.row(id)
            val byOwner = short(at).compareTo(owner)
            return if (byOwner != 0) byOwner else name(uint(at + 4)).compareTo(targetName)
        }
        var low = 0
        var high = table.count
        while (low < high) {
            val mid = (low + high) ushr 1
            if (compare(mid) < 0) low = mid + 1 else high = mid
        }
        var found: Int? = null
        while (low < table.count && compare(low) == 0) {
            val text = if (symbol.method) methodSymbol(low) else fieldSymbol(low)
            if (text == symbol.text) {
                dexCheck(found == null)
                found = low
            }
            low++
        }
        return found
    }

    internal fun prototype(index: Int): String {
        val at = prototypes.row(index)
        val result = type(uint(at + 4), allowVoid = true)
        val args = typeList(uint(at + 8), false)
        dexCheck(args.sumOf { it.length } <= 8192, DexProblem.LIMIT)
        return args.joinToString("", "(", ")") + result
    }

    fun detail(index: Int): DexDetail {
        val at = classes.row(index)
        val owner = owner(index)
        val typeId = uint(at)
        val parent = word(at + 8).takeUnless { it == -1 }?.let { type(it, objectOnly = true) }
        val interfaces = typeList(uint(at + 12), true)
        return DexDetail(owner, parent, interfaces, uint(at + 4), members(at, typeId, false))
    }

    // Read the encoded flags first. A project JNI query should not resolve all non-native prototypes.
    fun nativeMembers(index: Int): List<DexMember> {
        val at = classes.row(index)
        return members(at, uint(at), true)
    }

    private fun members(at: Int, typeId: Int, nativeOnly: Boolean): List<DexMember> = buildList {
        var total = 0
        visitMembers(at, typeId, nativeOnly) { method, id, row, flags, code, direct ->
            val key = name(uint(row + 4))
            val other = short(row + 2)
            val signature = if (method) key + prototype(other) else key + ":" + type(other)
            total += signature.length
            dexCheck(total <= 524288, DexProblem.LIMIT)
            add(DexMember(method, id, signature, flags, code, direct))
        }
    }

    /** The reverse scan only needs numeric locations until a method actually matches. */
    internal data class CodeRef(val index: Int, val offset: Int)

    internal fun codeRefs(owner: Int): List<CodeRef> = buildList {
        val at = classes.row(owner)
        val typeId = uint(at)
        dexCheck(typeId < types.count)
        visitMembers(at, typeId, false) { _, id, _, _, offset, _ ->
            if (offset != 0) add(CodeRef(id, offset))
        }
    }

    private inline fun visitMembers(
        at: Int, typeId: Int, nativeOnly: Boolean,
        accept: (method: Boolean, id: Int, row: Int, flags: Int, code: Int, direct: Boolean) -> Unit,
    ) {
        val start = uint(at + 24)
        if (start != 0) {
            val cursor = Cursor(pointer(start))
            val sizes = List(4) { cursor.uleb() }
            dexCheck(sizes.sumOf { it.toLong() } <= 8192, DexProblem.LIMIT)
            val seen = hashSetOf<Pair<Boolean, Int>>()
            for ((group, count) in sizes.withIndex()) {
                val method = group >= 2
                var id = 0
                repeat(count) { pos ->
                    val diff = cursor.uleb()
                    dexCheck((pos == 0 || diff != 0) && diff <= 65535 - id)
                    id += diff
                    val flags = cursor.uleb()
                    val code = if (method) cursor.uleb() else 0
                    if (nativeOnly && (!method || flags and 0x100 == 0)) {
                        tick()
                        return@repeat
                    }
                    val row = (if (method) methods else fields).row(id)
                    dexCheck(short(row) == typeId && seen.add(method to id))
                    if (nativeOnly) dexCheck(code == 0 && flags and 0x400 == 0)
                    if (code != 0) range(pointer(code, 4), 16)
                    accept(method, id, row, flags, code, group == 2)
                }
            }
        }
    }

    /** Resolve an ID only on selection. A referenced type need not be defined in this DEX. */
    internal fun declaringClass(table: DexIndex, index: Int): Int? {
        val row = when (table) {
            DexIndex.FIELD -> fields.row(index)
            DexIndex.METHOD -> methods.row(index)
            else -> throw DexFailure(DexProblem.INVALID)
        }
        val type = short(row)
        dexCheck(type < types.count)
        return definitions[type].takeIf { it >= 0 }
    }

    internal fun fieldSymbol(index: Int): String {
        val row = fields.row(index)
        return type(short(row), objectOnly = true) + "->" + name(uint(row + 4)) + ":" + type(short(row + 2))
    }

    /** method_ids include external references. The index must be resolved in the caller's DEX. */
    fun methodSymbol(index: Int): String {
        val row = methods.row(index)
        val owner = type(short(row), objectOnly = true)
        return owner + "->" + name(uint(row + 4)) + prototype(short(row + 2))
    }

    /** Re-read try_items and the referenced encoded_catch_handler_list without dexlib2. */
    fun catches(member: DexMember, body: DexBody): List<DexCatch> {
        if (body.tries == 0) return emptyList()
        dexCheck(body.tries in 1..16 && body.units in 1..SMALI_UNITS)
        var at = member.codeOffset + 16 + body.units * 2
        if (body.units % 2 != 0) {
            dexCheck(short(at) == 0)
            at += 2
        }
        range(at, 8 * body.tries)
        val base = at + 8 * body.tries
        val cursor = Cursor(base)
        val lists = mutableMapOf<Int, List<Pair<String?, Int>>>()
        val size = cursor.uleb()
        dexCheck(size in 1..body.tries)
        repeat(size) {
            val offset = cursor.at - base
            // Bounded to eight typed handlers. Their signed LEB128 count fits one byte.
            val first = cursor.next()
            dexCheck(first < 128)
            val count = if (first and 64 == 0) first else first - 128
            dexCheck(count in -8..8)
            val handlers = mutableListOf<Pair<String?, Int>>()
            repeat(kotlin.math.abs(count)) {
                handlers += type(cursor.uleb(), objectOnly = true) to cursor.uleb()
            }
            if (count <= 0) handlers += null to cursor.uleb()
            lists[offset] = handlers
        }
        val seen = mutableSetOf<Int>()
        val result = mutableListOf<DexCatch>()
        var end = 0
        repeat(body.tries) {
            val start = uint(at)
            val length = short(at + 4)
            val offset = short(at + 6)
            dexCheck(start >= end && length > 0 && start <= body.units - length)
            end = start + length
            val group = lists[offset] ?: throw DexFailure(DexProblem.INVALID)
            seen.add(offset)
            for ((type, handler) in group) {
                dexCheck(handler < body.units && result.size < 32)
                result += DexCatch(start, end, type, handler)
            }
            at += 8
        }
        dexCheck(seen == lists.keys)
        return result
    }

    fun body(member: DexMember, maxWords: Int = 64): DexBody {
        dexCheck(maxWords in 1..192)
        return readBody(member, maxWords)
    }

    internal fun smaliBody(member: DexMember) = readBody(member, SMALI_UNITS).also {
        dexCheck(it.units in 1..SMALI_UNITS, DexProblem.LIMIT)
    }

    private fun readBody(member: DexMember, maxWords: Int): DexBody {
        dexCheck(member.method && member.codeOffset != 0)
        return readCode(member.codeOffset, maxWords)
    }

    internal fun usageBody(ref: CodeRef) = readCode(ref.offset, SMALI_UNITS, complete = true)

    private fun readCode(offset: Int, maxWords: Int, complete: Boolean = false): DexBody {
        val at = pointer(offset, 4)
        val units = uint(at + 12)
        if (complete) dexCheck(units in 1..maxWords, DexProblem.LIMIT)
        dexCheck(units <= (length - at - 16) / 2 && short(at) >= short(at + 2))
        return DexBody(short(at), short(at + 2), short(at + 4), units,
            IntArray(minOf(units, maxWords)) { if (it % 256 == 0) tick(); short(at + 16 + it * 2) }.asList(),
            short(at + 6), uint(at + 8))
    }

    fun verify() = verifySource()
}
