package io.github.kniv001.apkworkbench.core.edit

import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction35c
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction3rc
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference
import io.github.kniv001.apkworkbench.core.dex.DexReader
import io.github.kniv001.apkworkbench.core.dex.DexMember

internal class Declaration(val owner: String, val classFlags: Int, val member: DexMember) {
    val symbol = "$owner->${member.signature}"
    val shape get() = MethodShape.of(member.signature, member.access)
}

/** Local and imported declarations are distinct. Only the caller's DEX defines editable targets. */
internal class Declarations(private val dex: DexReader, private val peers: PeerMethods?) {
    private val owners = mutableMapOf<String, Boolean>()
    private val byName = mutableMapOf<String, Declaration>()

    private fun local(symbol: String): Declaration? {
        val owner = symbol.substringBefore("->")
        owners.getOrPut(owner) {
            requireMethod(owners.size < 64)
            val index = dex.classIndex(owner) ?: return@getOrPut false
            val detail = dex.detail(index)
            MethodMeter.current.get()?.decoded += 1
            requireMethod(detail.owner.descriptor == owner)
            for (member in detail.members) {
                if (!member.method) continue
                val entry = Declaration(owner, detail.access, member)
                requireMethod(byName.size < 16384 && byName.put(entry.symbol, entry) == null)
            }
            true
        }
        return byName[symbol]
    }

    fun declaration(key: String) = local(key.removePrefix("dex:")) ?: throw EditFailure(EditIssue.METHOD)

    fun call(caller: Declaration, symbol: String, kind: String): MethodShape {
        val owner = symbol.substringBefore("->")
        val here = local(symbol)
        val foreign = if (owner == caller.owner) null else peers?.find(symbol, owners[owner] == true)
        val dest = here ?: foreign ?: invalid(CodeFault.CALL)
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
    syntax(regs.size == shape.words.size && (range || regs.size <= 5), CodeFault.CALL)
    argumentWords = regs.size
    var slot = 0
    for (type in shape.inputs) {
        val low = regs[slot++]
        if (type.wide()) syntax(regs[slot++] == low + 1, CodeFault.WIDE)
        reads += low to type
    }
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
