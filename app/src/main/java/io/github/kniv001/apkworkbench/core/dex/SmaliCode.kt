package io.github.kniv001.apkworkbench.core.dex

import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Format.*
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.ReferenceType
import com.android.tools.smali.util.StringUtils

internal const val SMALI_UNITS = 16384
internal const val SMALI_BYTES = 256 * 1024

/** Read-only method view. Unsupported encodings fail this section, never the class or the editor. */
internal fun DexReader.smali(member: DexMember, saved: String? = null, marker: SmaliMarker? = null, check: () -> Unit = {}): String {
    dexCheck(member.method && member.codeOffset > 0)
    val flags = AccessFlags.formatAccessFlagsForMethod(member.access)
    val text = buildString {
        append(".method ")
        if (flags.isNotEmpty()) append(flags).append(' ')
        appendLine(member.signature)
        if (saved == null) {
            val body = smaliBody(member)
            appendLine("    .registers ${body.registers}")
            append(SmaliCode(this@smali, body, check).render(catches(member, body), marker))
        } else {
            for (line in saved.lineSequence()) append("    ").appendLine(line)
        }
        append(".end method")
    }
    dexCheck(text.toByteArray().size <= SMALI_BYTES, DexProblem.LIMIT)
    return text
}

private val opcodeTables = java.util.concurrent.ConcurrentHashMap<Int, Opcodes>()

internal fun payloadWidth(words: List<Int>, pc: Int): Int {
    fun word(offset: Int) = words.getOrNull(pc + offset) ?: throw DexFailure(DexProblem.INVALID)
    return when (words[pc]) {
        0x100 -> 4 + 2 * word(1)
        0x200 -> 2 + 4 * word(1)
        0x300 -> {
            val count = word(2) or (word(3) shl 16)
            dexCheck(word(1) in setOf(1, 2, 4, 8) && count in 0..4096, DexProblem.LIMIT)
            4 + (count * word(1) + 1) / 2
        }
        else -> throw DexFailure(DexProblem.INVALID)
    }
}

internal fun opcodeTable(dexVersion: String): Opcodes =
    opcodeTables.computeIfAbsent(dexVersion.toInt()) { Opcodes.forDexVersion(it) }

private class SmaliCode(val dex: DexReader, val body: DexBody, val check: () -> Unit) {
    private val words = body.words
    private val ops = opcodeTable(dex.header.version)
    private val labels = mutableSetOf<Int>()
    private val data = mutableMapOf<Int, Pair<Int, Int>>()
    private val lines = linkedMapOf<Int, String>()
    private var pc = 0
    private fun word(delta: Int) = words.getOrNull(pc + delta) ?: throw DexFailure(DexProblem.INVALID)
    private fun int(delta: Int) = word(delta) or (word(delta + 1) shl 16)
    private fun reg(id: Int): String {
        dexCheck(id in 0 until body.registers)
        return "v$id"
    }
    private fun label(at: Int) = ":L" + at.toString(16)
    private fun branch(delta: Int, base: Int = pc): String {
        val dst = base.toLong() + delta
        dexCheck(dst in 0L until body.units.toLong())
        labels.add(dst.toInt())
        return label(dst.toInt())
    }

    fun render(handlers: List<DexCatch>, marker: SmaliMarker?): String {
        var chars = 0
        val payloads = mutableListOf<Int>()
        while (pc < words.size) {
            if (lines.size % 64 == 0) check()
            val start = pc
            val raw = word(0)
            val id = raw and 255
            val line = if (id == 0 && raw != 0) {
                dexCheck(pc % 2 == 0)
                payloads += pc
                pc += payloadWidth(words, pc)
                ""
            } else {
                val op = ops.getOpcodeByValue(id) ?: throw DexFailure(DexProblem.INVALID)
                dexCheck(!op.odexOnly() && op.format.size > 0)
                val operands = operands(op, raw)
                pc += op.format.size / 2
                "    " + Mnemonics.of(op) + if (operands.isEmpty()) "" else " $operands"
            }
            dexCheck(pc in start + 1..body.units)
            chars += line.length + 1
            dexCheck(chars <= SMALI_BYTES, DexProblem.LIMIT)
            lines[start] = line
        }
        dexCheck(payloads.toSet() == data.keys)
        for (at in payloads) {
            check()
            pc = at
            val line = payload()
            chars += line.length
            dexCheck(chars <= SMALI_BYTES, DexProblem.LIMIT)
            lines[at] = line
        }
        for (h in handlers) {
            labels += h.start
            labels += h.end
            labels += h.handler
        }
        dexCheck(labels.all { it in lines || it == body.units })
        return buildString {
            var row = 2 // .method and .registers
            for ((at, line) in lines) {
                if (at in labels) {
                    appendLine(label(at))
                    row++
                }
                if (marker != null) {
                    if (at == marker.site.pc) {
                        dexCheck(usageKind(words[at] and 255) == marker.site.kind)
                        marker.line = row
                    }
                    row += 1 + line.count { it == '\n' }
                }
                appendLine(line)
            }
            dexCheck(marker == null || marker.line >= 0)
            if (body.units in labels) appendLine(label(body.units))
            for (h in handlers) {
                append(if (h.type == null) ".catchall" else ".catch ${h.type}")
                appendLine(" {${label(h.start)} .. ${label(h.end)}} ${label(h.handler)}")
            }
        }
    }

    private fun reference(kind: Int, index: Int): String = when (kind) {
        ReferenceType.STRING -> "\"" + StringUtils.escapeString(dex.string(index)) + "\""
        ReferenceType.TYPE -> dex.type(index)
        ReferenceType.FIELD -> dex.fieldSymbol(index)
        ReferenceType.METHOD -> dex.methodSymbol(index)
        ReferenceType.METHOD_PROTO -> dex.prototype(index)
        else -> throw DexFailure(DexProblem.INVALID)
    }

    private fun operands(op: com.android.tools.smali.dexlib2.Opcode, raw: Int): String {
        val aa = raw ushr 8
        val a = aa and 15
        val b = aa ushr 4
        fun ref() = reference(op.referenceType, word(1))
        fun signed() = word(1).toShort().toInt()
        fun args(): String {
            dexCheck(b <= 5)
            val packed = word(2)
            return (0 until b).joinToString(", ", "{", "}") { i ->
                reg(if (i == 4) a else packed ushr (4 * i) and 15)
            }
        }
        fun range(): String {
            if (aa == 0) return "{}"
            return "{${reg(word(2))} .. ${reg(word(2) + aa - 1)}}"
        }
        return when (op.format) {
            Format10x -> ""
            Format10t -> branch(aa.toByte().toInt())
            Format11n -> "${reg(a)}, ${if (b >= 8) b - 16 else b}"
            Format11x -> reg(aa)
            Format12x -> "${reg(a)}, ${reg(b)}"
            Format20t -> branch(signed())
            Format21c -> "${reg(aa)}, ${ref()}"
            Format21ih -> "${reg(aa)}, ${signed() shl 16}"
            Format21lh -> "${reg(aa)}, ${signed().toLong() shl 48}L"
            Format21s -> "${reg(aa)}, ${signed()}"
            Format21t -> "${reg(aa)}, ${branch(signed())}"
            Format22b -> "${reg(aa)}, ${reg(word(1) and 255)}, ${signed() shr 8}"
            Format22c -> "${reg(a)}, ${reg(b)}, ${ref()}"
            Format22s -> "${reg(a)}, ${reg(b)}, ${signed()}"
            Format22t -> "${reg(a)}, ${reg(b)}, ${branch(signed())}"
            Format22x -> "${reg(aa)}, ${reg(word(1))}"
            Format23x -> "${reg(aa)}, ${reg(word(1) and 255)}, ${reg(word(1) ushr 8)}"
            Format30t -> branch(int(1))
            Format31c -> "${reg(aa)}, ${reference(op.referenceType, int(1))}"
            Format31i -> "${reg(aa)}, ${int(1)}"
            Format31t -> {
                val dst = branch(int(1))
                val kind = when (raw and 255) { 0x2b -> 0x100; 0x2c -> 0x200; else -> 0x300 }
                dexCheck(data.put(pc + int(1), pc to kind) == null)
                "${reg(aa)}, $dst"
            }
            Format32x -> "${reg(word(1))}, ${reg(word(2))}"
            Format35c -> "${args()}, ${ref()}"
            Format3rc -> "${range()}, ${ref()}"
            Format45cc -> "${args()}, ${ref()}, ${dex.prototype(word(3))}"
            Format4rcc -> "${range()}, ${ref()}, ${dex.prototype(word(3))}"
            Format51l -> "${reg(aa)}, ${(int(1).toLong() and 0xffffffffL) or (int(3).toLong() shl 32)}L"
            else -> throw DexFailure(DexProblem.INVALID)
        }
    }

    private fun payload(): String = buildString {
        val (base, tag) = data.getValue(pc)
        dexCheck(tag == word(0))
        val n = word(1)
        when (tag) {
            0x100 -> {
                appendLine(".packed-switch ${int(2)}")
                repeat(n) { appendLine("    " + branch(int(4 + it * 2), base)) }
                append(".end packed-switch")
            }
            0x200 -> {
                appendLine(".sparse-switch")
                repeat(n) { appendLine("    ${int(2 + it * 2)} -> ${branch(int(2 + (n + it) * 2), base)}") }
                append(".end sparse-switch")
            }
            0x300 -> {
                appendLine(".array-data $n")
                repeat(int(2)) { i ->
                    var value = 0L
                    for (j in 0 until n) {
                        val pos = i * n + j
                        val byte = word(4 + pos / 2) ushr (8 * (pos % 2)) and 255
                        value = value or (byte.toLong() shl (8 * j))
                    }
                    appendLine("    0x" + value.toULong().toString(16) + if (n == 8) "L" else "")
                }
                append(".end array-data")
            }
        }
    }
}
