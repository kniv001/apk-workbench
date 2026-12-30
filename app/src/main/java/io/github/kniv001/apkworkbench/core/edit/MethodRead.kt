package io.github.kniv001.apkworkbench.core.edit

import io.github.kniv001.apkworkbench.core.dex.*
import java.security.MessageDigest
import java.util.zip.Adler32

internal const val MAX_METHOD_DEX = 16 * 1024 * 1024
internal fun isMethodDex(path: String) = Regex("""apk/classes(?:[2-9]|[1-9]\d+)?\.dex""").matches(path)
internal fun methodKey(owner: String, signature: String) = "dex:$owner->$signature"
internal val Draft.isMethod get() = field.startsWith("dex:")

internal class EditableMethod(
    private val target: Declaration, private val declarations: Declarations, val text: String,
) {
    val flags get() = target.member.access
    fun assemble(body: String) = target.assemble(body, declarations)
}

/** Decode actual code units with the browser, independently of the assembler and dexlib2. */
private fun DexReader.disassemble(body: DexBody, handlers: List<DexCatch>): String {
    val locals = body.registers - body.inputs
    val words = body.words
    val lines = mutableListOf<String>()
    val starts = mutableMapOf<Int, Int>()
    val branches = mutableMapOf<Int, Int>()
    fun branch(start: Int, delta: Int): String {
        val address = start.toLong() + delta
        requireMethod(delta != 0 && address in 0L until body.units.toLong())
        branches[lines.size] = address.toInt()
        return ""
    }
    var pc = 0
    fun word(): Int = words.getOrNull(pc++) ?: throw EditFailure(EditIssue.METHOD)
    fun int32() = word() or (word() shl 16)
    val cases = mutableMapOf<Int, List<Pair<Int, Int>>>()
    val payloads = sortedMapOf<Int, Int>()
    var executable = body.units
    fun table(start: Int, packed: Boolean) {
        val pointer = start.toLong() + int32()
        requireMethod(pointer >= pc && pointer + 2 <= body.units && pointer % 2 == 0L)
        val base = pointer.toInt()
        requireMethod(words[base] == if (packed) 0x100 else 0x200)
        val count = words[base + 1]
        requireMethod(count in 1..32)
        val end = base + if (packed) 4 + count * 2 else 2 + count * 4
        requireMethod(end <= body.units && payloads.put(base, end) == null)
        executable = minOf(base, executable)
        fun pair(at: Int) = words[at] or (words[at + 1] shl 16)
        val first = pair(base + 2)
        if (packed) requireMethod(first.toLong() + count - 1 <= Int.MAX_VALUE)
        val arms = List(count) { n ->
            val key = if (packed) first + n else pair(base + 2 + n * 2)
            val address = start.toLong() + pair(end - 2 * (count - n))
            requireMethod(address != start.toLong() && address in 0L until executable.toLong())
            key to address.toInt()
        }
        requireMethod(arms.zipWithNext().all { (a, b) -> a.first < b.first })
        cases[lines.size] = arms
    }
    fun reg(n: Int): String {
        requireMethod(n in 0 until body.registers)
        return if (n < locals) "v$n" else "p${n - locals}"
    }
    fun operator(offset: Int) = when (offset) {
        0 -> "add-int"
        1 -> "sub-int"
        2 -> "mul-int"
        3 -> "div-int"
        4 -> "rem-int"
        in 11..15 -> listOf("add", "sub", "mul", "div", "rem")[offset - 11] + "-long"
        in 27..31 -> listOf("add", "sub", "mul", "div", "rem")[offset - 27] + "-double"
        else -> throw EditFailure(EditIssue.METHOD)
    }
    while (pc < executable) {
        if (pc % 2 == 1 && pc + 1 == executable && payloads.isNotEmpty() && words[pc] == 0) {
            executable = pc
            break
        }
        val start = pc
        starts[start] = lines.size
        val first = word()
        val op = first and 255
        val a = first ushr 8
        val low = a and 15
        val high = a ushr 4
        lines += when (op) {
            0x01, 0x07, 0x7b -> {
                val name = when (op) { 1 -> "move"; 7 -> "move-object"; else -> "neg-int" }
                "$name ${reg(low)}, ${reg(high)}"
            }
            0x04, 0x7d, 0x80, 0x81, 0x83, 0x84, 0x86, 0x8a, 0x8b -> {
                val name = when (op) {
                    0x04 -> "move-wide"
                    0x7d -> "neg-long"
                    0x80 -> "neg-double"
                    0x81 -> "int-to-long"
                    0x83 -> "int-to-double"
                    0x84 -> "long-to-int"
                    0x86 -> "long-to-double"
                    0x8a -> "double-to-int"
                    else -> "double-to-long"
                }
                "$name ${reg(low)}, ${reg(high)}"
            }
            0x0b -> "move-result-wide ${reg(a)}"
            0x0d -> "move-exception ${reg(a)}"
            0x10 -> "return-wide ${reg(a)}"
            0x0a -> "move-result ${reg(a)}"
            0x0c -> "move-result-object ${reg(a)}"
            0x0e -> { requireMethod(a == 0); "return-void" }
            0x0f -> "return ${reg(a)}"
            0x11 -> "return-object ${reg(a)}"
            0x12 -> "const/4 ${reg(low)}, ${if (high >= 8) high - 16 else high}"
            0x13 -> "const/16 ${reg(a)}, ${word().toShort()}"
            0x14 -> "const ${reg(a)}, ${word() or (word() shl 16)}"
            0x16 -> "const-wide/16 ${reg(a)}, ${word().toShort()}"
            0x17 -> "const-wide/32 ${reg(a)}, ${int32()}"
            0x18 -> {
                val literal = (int32().toLong() and 0xffffffffL) or (int32().toLong() shl 32)
                "const-wide ${reg(a)}, $literal"
            }
            0x19 -> "const-wide/high16 ${reg(a)}, ${word().toLong() shl 48}"
            0x1a -> {
                val raw = string(word(), 514)
                requireMethod(raw.none { it.isISOControl() || it == '"' || it == '\\' })
                "const-string ${reg(a)}, \"$raw\""
            }
            0x27 -> "throw ${reg(a)}"
            0x2b, 0x2c -> {
                table(start, op == 0x2b)
                (if (op == 0x2b) "packed-switch " else "sparse-switch ") + reg(a)
            }
            in 0x2f..0x31 -> {
                val name = listOf("cmpl-double", "cmpg-double", "cmp-long")[op - 0x2f]
                val pair = word()
                "$name ${reg(a)}, ${reg(pair and 255)}, ${reg(pair ushr 8)}"
            }
            0x28 -> "goto " + branch(start, a.toByte().toInt())
            0x29 -> {
                requireMethod(a == 0)
                "goto/16 " + branch(start, word().toShort().toInt())
            }
            0x2a -> {
                requireMethod(a == 0)
                "goto/32 " + branch(start, word() or (word() shl 16))
            }
            in 0x32..0x3d -> {
                val predicate = listOf("eq", "ne", "lt", "ge", "gt", "le")[(op - 0x32) % 6]
                val prefix = if (op < 0x38) "if-$predicate ${reg(low)}, ${reg(high)}, "
                    else "if-${predicate}z ${reg(a)}, "
                prefix + branch(start, word().toShort().toInt())
            }
            0x6e, 0x70, 0x71, 0x74, 0x76, 0x77 -> {
                val name = when (op) {
                    0x71, 0x77 -> "invoke-static"
                    0x70, 0x76 -> "invoke-direct"
                    else -> "invoke-virtual"
                }
                val symbol = methodSymbol(word())
                val packed = word()
                if (op < 0x74) {
                    requireMethod(high <= 5 && high <= body.outputs)
                    val ids = List(high) { i -> if (i == 4) low else (packed ushr (4 * i)) and 15 }
                    val args = ids.joinToString(", ") { reg(it) }
                    "$name {$args}, $symbol"
                } else {
                    requireMethod(a <= body.outputs && packed + a <= body.registers)
                    val args = if (a == 0) "" else "${reg(packed)} .. ${reg(packed + a - 1)}"
                    "$name/range {$args}, $symbol"
                }
            }
            in 0x90..0x94, in 0x9b..0x9f, in 0xab..0xaf -> {
                val pair = word()
                "${operator(op - 0x90)} ${reg(a)}, ${reg(pair and 255)}, ${reg(pair ushr 8)}"
            }
            in 0xb0..0xb4, in 0xbb..0xbf, in 0xcb..0xcf -> "${operator(op - 0xb0)}/2addr ${reg(low)}, ${reg(high)}"
            0xd0, 0xd2 -> "${operator(op - 0xd0)}/lit16 ${reg(low)}, ${reg(high)}, ${word().toShort()}"
            0xd8, 0xda -> {
                val pair = word()
                "${operator(op - 0xd8)}/lit8 ${reg(a)}, ${reg(pair and 255)}, ${(pair ushr 8).toByte()}"
            }
            else -> throw EditFailure(EditIssue.METHOD)
        }
    }
    requireMethod(pc == executable && executable <= 64)
    var cursor = executable
    if (payloads.isNotEmpty() && cursor % 2 != 0) {
        requireMethod(words[cursor] == 0)
        cursor++
    }
    for ((base, end) in payloads) {
        requireMethod(base == cursor)
        cursor = end
    }
    requireMethod(cursor == body.units)
    // Resolve absolute PCs against executable boundaries only. No operands, padding or payloads.
    fun index(pc: Int) = starts[pc] ?: throw EditFailure(EditIssue.METHOD)
    val targets = branches.mapValues { index(it.value) }
    val labels = targets.values.toMutableSet()
    for (arms in cases.values) for ((_, dest) in arms) labels.add(index(dest))
    val regions = handlers.map {
        Handler(index(it.start), if (it.end == executable) lines.size else index(it.end), it.type, index(it.handler))
    }
    for (h in regions) labels.addAll(listOf(h.start, h.end, h.target))
    return buildString {
        append(".locals $locals")
        for ((i, line) in lines.withIndex()) {
            if (i in labels) append("\n:L$i")
            append('\n').append(line)
            targets[i]?.let { append(":L$it") }
            cases[i]?.forEach { (key, dest) -> append(", $key=:L${index(dest)}") }
        }
        if (lines.size in labels) append("\n:L${lines.size}")
        for (h in regions) {
            append(if (h.type == null) "\n.catchall" else "\n.catch ${h.type}")
            append(" {:L${h.start} .. :L${h.end}} :L${h.target}")
        }
    }
}

internal fun <T> withMethodDex(data: ByteArray, read: (DexReader) -> T): T {
    requireMethod(data.size in 112..MAX_METHOD_DEX)
    val adler = Adler32().apply { update(data, 12, data.size - 12) }.value
    requireMethod((0..3).all { data[8 + it] == (adler ushr (8 * it)).toByte() })
    val signature = MessageDigest.getInstance("SHA-1").apply { update(data, 32, data.size - 32) }.digest()
    requireMethod(signature.contentEquals(data.copyOfRange(12, 32)))
    val dex = DexReader(data.size) { start, count ->
        MethodMeter.current.get()?.pages += count
        data.copyOfRange(start, start + count)
    }
    dex.checkEditingBudget(data.size)
    val values = EncodedValueBudget(data)
    values.check(dex.annotations, annotation = true)
    values.check(dex.encodedArrays, annotation = false)
    return read(dex)
}

internal fun DexReader.checkEditingBudget(size: Int) {
    checkMap()
    MethodBudget.check(header, size, annotations = annotations?.items ?: 0)
    requireMethod(header.methods <= 32768 && header.classes <= 8192 && header.strings <= 65535)
}

internal fun readMethods(
    data: ByteArray, keys: Set<String>, rewritten: Boolean = false, peers: PeerMethods? = null,
): Map<String, EditableMethod> = try {
    withMethodDex(data) { it.readEditable(keys, rewritten, peers) }
} catch (_: DexFailure) {
    throw EditFailure(EditIssue.METHOD)
}

internal fun DexReader.readEditable(
    keys: Set<String>, rewritten: Boolean = false, peers: PeerMethods? = null,
): Map<String, EditableMethod> {
    requireMethod(keys.isNotEmpty() && keys.all { it.startsWith("dex:") && it.length <= 2048 })
    val declarations = Declarations(this, peers)
    return keys.associateWith { key ->
        val target = declarations.declaration(key)
        val member = target.member
        requireMethod(member.codeOffset > 0)
        val shape = target.shape
        val body = body(member, METHOD_WORD_LIMIT)
        requireMethod(body.inputs == shape.words.size && body.registers <= 16 &&
            body.units in 1..METHOD_WORD_LIMIT && body.outputs <= 16)
        val text = disassemble(body, catches(member, body))
        val parsed = try { target.assemble(text, declarations) } catch (_: EditFailure) {
            throw EditFailure(EditIssue.METHOD)
        }
        requireMethod(parsed.text == text && body.outputs >= parsed.outs)
        if (rewritten) requireMethod(body.debugOffset == 0 && body.outputs == parsed.outs)
        EditableMethod(target, declarations, text)
    }
}
