package io.github.kniv001.apkworkbench.core.edit

import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction35c
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction3rc
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference
import io.github.kniv001.apkworkbench.core.dex.DexDetail
import io.github.kniv001.apkworkbench.core.dex.DexMember

internal class Declaration(val owner: String, val classFlags: Int, val member: DexMember) {
    val symbol = "$owner->${member.signature}"
    val shape get() = MethodShape.of(member.signature, member.access)
}

/** A method ID is local to this one DEX. Unresolved imports, interface dispatch, constructors,
 * abstract and native targets are deliberately outside the callable set. */
internal class Declarations {
    private val byId = mutableMapOf<Int, Declaration>()
    private val byName = mutableMapOf<String, Declaration>()

    fun add(detail: DexDetail) {
        for (member in detail.members) {
            if (!member.method) continue
            val entry = Declaration(detail.owner.descriptor, detail.access, member)
            requireMethod(byId.put(member.index, entry) == null && byName.put(entry.symbol, entry) == null)
        }
    }

    fun symbol(id: Int): String = byId[id]?.symbol ?: throw EditFailure(EditIssue.METHOD)
    fun declaration(key: String) = byName[key.removePrefix("dex:")] ?: throw EditFailure(EditIssue.METHOD)

    fun call(caller: Declaration, symbol: String, kind: String): MethodShape {
        val dest = byName[symbol] ?: invalid(CodeFault.CALL)
        val flags = dest.member.access
        val sameClass = dest.owner == caller.owner
        val static = flags and 8 != 0
        val private = flags and 2 != 0
        syntax(dest.member.codeOffset > 0 && dest.classFlags and 0x200 == 0 &&
            dest.member.direct == (static || private), CodeFault.CALL)
        if (!sameClass) syntax(static && flags and 1 != 0 && dest.classFlags and 1 != 0, CodeFault.CALL)
        val expected = when {
            static -> "invoke-static"
            private -> "invoke-direct"
            else -> "invoke-virtual"
        }
        syntax(kind == expected, CodeFault.CALL)
        return try { dest.shape } catch (_: EditFailure) { invalid(CodeFault.CALL) }
    }
}

internal fun registerName(number: Int, locals: Int) = if (number < locals) "v$number" else "p${number - locals}"

internal fun CodeStep.invoke(
    caller: Declaration, declarations: Declarations, locals: Int, address: (String) -> Int,
): Instruction {
    val parsed = Regex("""\{([^{}]*)\}\s*,\s*(L\S+)""").matchEntire(args.single()) ?: invalid(CodeFault.CALL)
    val raw = parsed.groupValues[1].trim()
    val symbol = parsed.groupValues[2]
    val kind = op.removeSuffix("/range")
    val shape = declarations.call(caller, symbol, kind)
    val range = op.endsWith("/range")
    val regs = when {
        raw.isEmpty() -> emptyList()
        range -> {
            val ends = raw.split("..").map { address(it.trim()) }
            syntax(ends.size == 2 && ends[1] >= ends[0], CodeFault.CALL)
            (ends[0]..ends[1]).toList()
        }
        else -> raw.split(',').map { address(it.trim()) }
    }
    syntax(regs.size == shape.inputs.size && (range || regs.size <= 5), CodeFault.CALL)
    for ((i, id) in regs.withIndex()) reads += id to shape.inputs[i]
    result = shape.result
    val target = ImmutableMethodReference(symbol.substringBefore("->"),
        symbol.substringAfter("->").substringBefore('('), shape.inputs.filterNot { it == "this" }, shape.result)
    val names = regs.map { registerName(it, locals) }
    val spec = if (range && names.isNotEmpty()) names.first() + " .. " + names.last() else names.joinToString(", ")
    args = listOf("{$spec}", symbol)
    if (range) {
        val opcode = when (kind) {
            "invoke-static" -> Opcode.INVOKE_STATIC_RANGE
            "invoke-direct" -> Opcode.INVOKE_DIRECT_RANGE
            else -> Opcode.INVOKE_VIRTUAL_RANGE
        }
        return ImmutableInstruction3rc(opcode, regs.firstOrNull() ?: 0, regs.size, target)
    }
    val opcode = when (kind) {
        "invoke-static" -> Opcode.INVOKE_STATIC
        "invoke-direct" -> Opcode.INVOKE_DIRECT
        else -> Opcode.INVOKE_VIRTUAL
    }
    val packed = regs.toIntArray().copyOf(5)
    return ImmutableInstruction35c(opcode, regs.size, packed[0], packed[1], packed[2], packed[3], packed[4], target)
}
