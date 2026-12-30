package io.github.kniv001.apkworkbench.core.edit

import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.immutable.ImmutableExceptionHandler
import com.android.tools.smali.dexlib2.immutable.ImmutableTryBlock
import com.android.tools.smali.dexlib2.immutable.instruction.*

internal const val METHOD_WORD_LIMIT = 192
internal data class Handler(val start: Int, val end: Int, val type: String?, val target: Int)
internal data class Layout(val code: List<Instruction>, val tries: List<ImmutableTryBlock>)

private val allowedExceptions = setOf(
    "Throwable", "Exception", "RuntimeException", "ArithmeticException", "NullPointerException",
    "IllegalArgumentException", "IllegalStateException", "IndexOutOfBoundsException",
    "ArrayIndexOutOfBoundsException", "ClassCastException", "NumberFormatException", "Error",
).map { "Ljava/lang/$it;" }.toSet() + "Ljava/io/IOException;"

internal fun MethodLines.handlers(rows: List<IndexedValue<String>>): List<Handler> {
    val pattern = Regex("""\.catch(?:all|\s+(L[^;\s]+;))\s+\{\s*(:\w+)\s*\.\.\s*(:\w+)\s*\}\s+(:\w+)""")
    val result = mutableListOf<Handler>()
    for ((number, line) in rows) atLine(number + 1) {
        val fields = pattern.matchEntire(line)?.groupValues ?: invalid(CodeFault.HANDLER)
        val type = fields[1].ifEmpty { null }
        fun position(i: Int) = labels[fields[i]] ?: invalid(CodeFault.HANDLER)
        val from = position(2)
        val end = position(3)
        val target = position(4)
        syntax(from < end && end <= steps.size && target in 1 until steps.size &&
            target !in from until end && (type == null || type in allowedExceptions), CodeFault.HANDLER)
        val group = result.filter { it.start == from && it.end == end }
        syntax(group.none { it.type == null || it.type == type || it.type == "Ljava/lang/Throwable;" } &&
            (type == null || group.size < 8) && result.size < 32, CodeFault.HANDLER)
        syntax(result.none { (it.start != from || it.end != end) && it.start < end && from < it.end },
            CodeFault.HANDLER)
        result += Handler(from, end, type, target)
    }
    syntax(result.distinctBy { it.start }.size <= 16, CodeFault.HANDLER)
    return result.sortedBy { it.start }
}

internal fun CodeStep.switch(labels: Map<String, Int>, selector: Int): Instruction {
    syntax(args.size in 2..33, CodeFault.SWITCH)
    val packed = op == "packed-switch"
    for (case in args.drop(1)) {
        val pair = case.split('=').map(String::trim)
        syntax(pair.size == 2, CodeFault.SWITCH)
        val key = pair.first().toIntOrNull() ?: invalid(CodeFault.SWITCH)
        val index = labels[pair.last()] ?: invalid(CodeFault.TARGET)
        cases.lastOrNull()?.let {
            syntax(key > it.first && (!packed || key.toLong() == it.first + 1L), CodeFault.SWITCH)
        }
        cases += key to index
    }
    val opcode = if (packed) Opcode.PACKED_SWITCH else Opcode.SPARSE_SWITCH
    branch = { ImmutableInstruction31t(opcode, selector, it) }
    return ImmutableInstruction31t(opcode, selector, 0)
}

/** Place payloads after executable code. Both the table and each arm use the switch PC as origin. */
internal fun MethodLines.layout(code: List<Instruction>): Layout {
    val starts = code.runningFold(0) { pc, inst -> pc + inst.codeUnits }
    syntax(starts.last() <= 64)
    val result = code.toMutableList()
    var pc = starts.last()
    for ((i, step) in steps.withIndex()) atLine(step.line) {
        step.target?.let { result[i] = requireNotNull(step.branch)(starts[it] - starts[i]) }
        if (step.cases.isNotEmpty()) {
            if (pc % 2 != 0) {
                result.add(ImmutableInstruction10x(Opcode.NOP))
                pc++
            }
            result[i] = requireNotNull(step.branch)(pc - starts[i])
            val arms = step.cases.map { (key, dest) -> ImmutableSwitchElement(key, starts[dest] - starts[i]) }
            val data: Instruction = if (step.op == "packed-switch") ImmutablePackedSwitchPayload(arms)
                else ImmutableSparseSwitchPayload(arms)
            pc += data.codeUnits
            syntax(pc <= METHOD_WORD_LIMIT, CodeFault.SWITCH)
            result += data
        }
    }
    val tries = catches.groupBy { it.start to it.end }.map { (range, group) ->
        val start = starts[range.first]
        ImmutableTryBlock(start, starts[range.second] - start, group.map {
            ImmutableExceptionHandler(it.type, starts[it.target])
        })
    }
    return Layout(result, tries)
}
