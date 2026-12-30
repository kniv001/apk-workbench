package io.github.kniv001.apkworkbench.core.edit

import io.github.kniv001.apkworkbench.core.dex.*
import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.core.workspace.*
import java.security.MessageDigest
import java.util.zip.Adler32

internal const val MAX_METHOD_DEX = 2 * 1024 * 1024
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
private fun DexReader.disassemble(body: DexBody, declarations: Declarations): String {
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
    fun reg(n: Int): String {
        requireMethod(n in 0 until body.registers)
        return if (n < locals) "v$n" else "p${n - locals}"
    }
    fun operator(offset: Int) = when (offset) {
        0 -> "add-int"
        1 -> "sub-int"
        2 -> "mul-int"
        else -> throw EditFailure(EditIssue.METHOD)
    }
    while (pc < words.size) {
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
            0x0a -> "move-result ${reg(a)}"
            0x0c -> "move-result-object ${reg(a)}"
            0x0e -> { requireMethod(a == 0); "return-void" }
            0x0f -> "return ${reg(a)}"
            0x11 -> "return-object ${reg(a)}"
            0x12 -> "const/4 ${reg(low)}, ${if (high >= 8) high - 16 else high}"
            0x13 -> "const/16 ${reg(a)}, ${word().toShort()}"
            0x14 -> "const ${reg(a)}, ${word() or (word() shl 16)}"
            0x1a -> {
                val raw = string(word(), 514)
                requireMethod(raw.none { it.isISOControl() || it == '"' || it == '\\' })
                "const-string ${reg(a)}, \"$raw\""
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
                val symbol = declarations.symbol(word())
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
            in 0x90..0x92 -> {
                val pair = word()
                "${operator(op - 0x90)} ${reg(a)}, ${reg(pair and 255)}, ${reg(pair ushr 8)}"
            }
            in 0xb0..0xb2 -> "${operator(op - 0xb0)}/2addr ${reg(low)}, ${reg(high)}"
            0xd0, 0xd2 -> "${operator(op - 0xd0)}/lit16 ${reg(low)}, ${reg(high)}, ${word().toShort()}"
            0xd8, 0xda -> {
                val pair = word()
                "${operator(op - 0xd8)}/lit8 ${reg(a)}, ${reg(pair and 255)}, ${(pair ushr 8).toByte()}"
            }
            else -> throw EditFailure(EditIssue.METHOD)
        }
    }
    // Resolve only real instruction starts. An operand word or an invoke result is not a landing pad.
    val targets = branches.mapValues { (_, absolute) ->
        val index = starts[absolute] ?: throw EditFailure(EditIssue.METHOD)
        requireMethod(!lines[index].startsWith("move-result"))
        index
    }
    val labels = targets.values.toSet()
    return buildString {
        append(".locals $locals")
        for ((i, line) in lines.withIndex()) {
            if (i in labels) append("\n:L$i")
            append('\n').append(line)
            targets[i]?.let { append(":L$it") }
        }
    }
}

internal fun readMethods(data: ByteArray, keys: Set<String>, rewritten: Boolean = false): Map<String, EditableMethod> {
    requireMethod(keys.isNotEmpty() && keys.all { it.startsWith("dex:") && it.length <= 2048 })
    requireMethod(data.size in 112..MAX_METHOD_DEX)
    val adler = Adler32().apply { update(data, 12, data.size - 12) }.value
    requireMethod((0..3).all { data[8 + it] == (adler ushr (8 * it)).toByte() })
    val signature = MessageDigest.getInstance("SHA-1").apply { update(data, 32, data.size - 32) }.digest()
    requireMethod(signature.contentEquals(data.copyOfRange(12, 32)))
    val project = Project("review", "dex:review")
    val src = MemorySource(project.sourceKey, mapOf("classes.dex" to data))
    val result = mutableMapOf<String, EditableMethod>()
    ReadWorkspace.open(project, src, Limits(maxReadBytes = 65536)).use { ws ->
        val dex = DexReader(ws, ws.snapshot.entries.single())
        val header = dex.header
        dex.checkMap()
        requireMethod(header.methods <= 16384 && header.classes <= 2048 && header.strings <= 32768)
        val owners = mutableSetOf<String>()
        val declarations = Declarations()
        for (i in 0 until header.classes) {
            val detail = dex.detail(i)
            requireMethod(owners.add(detail.owner.descriptor))
            declarations.add(detail)
        }
        for (key in keys) {
            val target = declarations.declaration(key)
            val member = target.member
            requireMethod(member.codeOffset > 0)
            val shape = target.shape
            val body = dex.body(member)
            requireMethod(body.inputs == shape.inputs.size && body.registers <= 16 &&
                body.units in 1..64 && body.tries == 0 && body.outputs <= 16)
            val text = dex.disassemble(body, declarations)
            val parsed = try { target.assemble(text, declarations) } catch (_: EditFailure) {
                throw EditFailure(EditIssue.METHOD)
            }
            requireMethod(parsed.text == text && body.outputs >= parsed.outs)
            if (rewritten) requireMethod(body.debugOffset == 0 && body.outputs == parsed.outs)
            result[key] = EditableMethod(target, declarations, text)
        }
    }
    return result
}
