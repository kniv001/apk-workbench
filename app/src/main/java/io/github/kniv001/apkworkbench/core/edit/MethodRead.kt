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

internal data class Leaf(val shape: MethodShape, val flags: Int, val text: String)

/** Decode actual code units with the browser, independently of the assembler and dexlib2. */
private fun DexReader.disassemble(body: DexBody): String {
    val locals = body.registers - body.inputs
    val words = body.words
    val lines = mutableListOf(".locals $locals")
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
    return lines.joinToString("\n")
}

internal fun readMethods(data: ByteArray, keys: Set<String>, rewritten: Boolean = false): Map<String, Leaf> {
    requireMethod(keys.isNotEmpty() && keys.all { it.startsWith("dex:") && it.length <= 2048 })
    requireMethod(data.size in 112..MAX_METHOD_DEX)
    val adler = Adler32().apply { update(data, 12, data.size - 12) }.value
    requireMethod((0..3).all { data[8 + it] == (adler ushr (8 * it)).toByte() })
    val signature = MessageDigest.getInstance("SHA-1").apply { update(data, 32, data.size - 32) }.digest()
    requireMethod(signature.contentEquals(data.copyOfRange(12, 32)))
    val project = Project("review", "dex:review")
    val src = MemorySource(project.sourceKey, mapOf("classes.dex" to data))
    val result = mutableMapOf<String, Leaf>()
    ReadWorkspace.open(project, src, Limits(maxReadBytes = 65536)).use { ws ->
        val dex = DexReader(ws, ws.snapshot.entries.single())
        val header = dex.header
        dex.checkMap()
        requireMethod(header.methods <= 16384 && header.classes <= 2048 && header.strings <= 32768)
        val owners = mutableSetOf<String>()
        val needed = keys.map { it.removePrefix("dex:").substringBefore("->") }.toSet()
        for (i in 0 until header.classes) {
            val owner = dex.owner(i).descriptor
            requireMethod(owners.add(owner))
            val detail = dex.detail(i)
            if (owner !in needed) continue
            for (member in detail.members) {
                val key = methodKey(owner, member.signature)
                if (key !in keys) continue
                requireMethod(member.method && key !in result && member.codeOffset > 0)
                val shape = MethodShape.of(member.signature, member.access)
                val body = dex.body(member)
                requireMethod(body.inputs == shape.inputs.size && body.registers <= 16 &&
                    body.units in 1..64 && body.tries == 0 && body.outputs == 0)
                if (rewritten) requireMethod(body.debugOffset == 0)
                val text = dex.disassemble(body)
                val valid = try { shape.assemble(text).text == text } catch (_: EditFailure) { false }
                requireMethod(valid)
                result[key] = Leaf(shape, member.access, text)
            }
        }
    }
    requireMethod(result.keys == keys)
    return result
}
