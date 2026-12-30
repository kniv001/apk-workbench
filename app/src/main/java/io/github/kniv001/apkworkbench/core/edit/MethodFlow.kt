package io.github.kniv001.apkworkbench.core.edit

import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.immutable.instruction.*

internal enum class CodeFault { FORMAT, TARGET, FLOW, TYPE, CALL, RESULT, HANDLER, SWITCH, WIDE }
internal data class Diagnostic(val line: Int, val fault: CodeFault)
internal fun invalid(fault: CodeFault = CodeFault.FORMAT, line: Int = 0): Nothing =
    throw EditFailure(EditIssue.INSTRUCTIONS, Diagnostic(line, fault))

internal fun syntax(ok: Boolean, fault: CodeFault = CodeFault.FORMAT) {
    if (!ok) invalid(fault)
}

internal inline fun <T> atLine(line: Int, block: () -> T): T = try {
    block()
} catch (error: EditFailure) {
    val detail = error.diagnostic ?: throw error
    if (detail.line != 0) throw error
    invalid(detail.fault, line)
}

private val predicates = mapOf(
    "if-eq" to Opcode.IF_EQ, "if-ne" to Opcode.IF_NE, "if-lt" to Opcode.IF_LT,
    "if-ge" to Opcode.IF_GE, "if-gt" to Opcode.IF_GT, "if-le" to Opcode.IF_LE,
    "if-eqz" to Opcode.IF_EQZ, "if-nez" to Opcode.IF_NEZ, "if-ltz" to Opcode.IF_LTZ,
    "if-gez" to Opcode.IF_GEZ, "if-gtz" to Opcode.IF_GTZ, "if-lez" to Opcode.IF_LEZ,
)

internal class CodeStep(val line: Int, val op: String, var args: List<String>) {
    val reads = mutableListOf<Pair<Int, String>>()
    var write: Pair<Int, String>? = null
    var result: String? = null
    var argumentWords = 0
    val cases = mutableListOf<Pair<Int, Int>>()
    val canThrow get() = op.startsWith("invoke-") || op == "throw" || op == "const-string" ||
        op.substringBefore('/') in setOf("div-int", "rem-int", "div-long", "rem-long")
    var target: Int? = null
    var branch: ((Int) -> Instruction)? = null
    val returns get() = op.startsWith("return") || op == "throw"

    fun jump(labels: Map<String, Int>, read: (Int, String) -> Int): Instruction {
        target = labels[args.lastOrNull() ?: invalid(CodeFault.TARGET)] ?: invalid(CodeFault.TARGET)
        val encode: (Int) -> Instruction = if (op.startsWith("goto")) {
            syntax(args.size == 1)
            when (op) {
                "goto" -> { delta -> ImmutableInstruction10t(Opcode.GOTO, delta) }
                "goto/16" -> { delta -> ImmutableInstruction20t(Opcode.GOTO_16, delta) }
                "goto/32" -> { delta -> ImmutableInstruction30t(Opcode.GOTO_32, delta) }
                else -> invalid()
            }
        } else {
            val code = predicates[op] ?: invalid()
            val kind = if (op.startsWith("if-eq") || op.startsWith("if-ne")) "comparable" else "I"
            val zero = op.endsWith("z")
            syntax(args.size == if (zero) 2 else 3)
            val a = read(0, kind)
            if (zero) { delta -> ImmutableInstruction21t(code, a, delta) }
            else {
                val b = read(1, kind)
                fun make(delta: Int) = ImmutableInstruction22t(code, a, b, delta)
                ::make
            }
        }
        branch = encode
        return encode(1) // Only the format width is needed until all instructions have an address.
    }
}

internal class MethodLines(text: String) {
    val labels = mutableMapOf<String, Int>()
    val steps = mutableListOf<CodeStep>()
    val locals: Int
    val catches: List<Handler>

    init {
        syntax(text.length <= 8192)
        val lines = text.lineSequence().map { it.trim() }.withIndex().filter { it.value.isNotEmpty() }.toList()
        syntax(lines.size in 2..98)
        locals = Regex("""\.locals\s+(\d{1,2})""").matchEntire(lines.first().value)?.groupValues?.get(1)?.toInt()
            ?: invalid(line = lines.first().index + 1)
        val directives = mutableListOf<IndexedValue<String>>()
        for ((index, line) in lines.drop(1)) atLine(index + 1) {
            if (line.startsWith(".catch")) directives += IndexedValue(index, line)
            else if (line.startsWith(':')) {
                syntax(line.matches(Regex(":[A-Za-z_][A-Za-z0-9_]{0,63}")) &&
                    steps.size !in labels.values && labels.put(line, steps.size) == null, CodeFault.TARGET)
            } else {
                syntax(steps.size < 32)
                val parts = line.split(Regex("""\s+"""), limit = 2)
                val op = parts.first()
                val rest = parts.getOrNull(1)
                val args = if (op.startsWith("invoke-")) listOf(rest.orEmpty()) else
                    rest?.split(',', limit = when {
                        op == "const-string" -> 2
                        op.endsWith("-switch") -> 34
                        else -> 4
                    })?.map { it.trim() }.orEmpty()
                steps += CodeStep(index + 1, op, args)
            }
        }
        catches = handlers(directives)
        if (steps.isEmpty() || (steps.size in labels.values && catches.none { it.end == steps.size })) invalid(CodeFault.TARGET, lines.last().index + 1)
    }

    fun render(): String = buildString {
        append(".locals $locals")
        val targets = steps.flatMap { step -> listOfNotNull(step.target) + step.cases.map { it.second } }.toMutableSet()
        for (h in catches) targets.addAll(listOf(h.start, h.end, h.target))
        for ((i, step) in steps.withIndex()) {
            if (i in targets) append("\n:L$i")
            append('\n').append(step.op)
            val args = if (step.cases.isNotEmpty()) step.args.take(1) + step.cases.map { "${it.first}=:L${it.second}" }
                else step.target?.let { step.args.dropLast(1) + ":L$it" } ?: step.args
            if (args.isNotEmpty()) append(' ').append(args.joinToString(", "))
        }
        if (steps.size in targets) append("\n:L${steps.size}")
        for (h in catches) {
            append(if (h.type == null) "\n.catchall" else "\n.catch ${h.type}")
            append(" {:L${h.start} .. :L${h.end}} :L${h.target}")
        }
    }
}

/** Worklist over instruction indices. A register is usable only if every incoming edge agrees.
 * The unknown value can be overwritten, never consumed. Back edges may invalidate an earlier use. */
internal fun MethodLines.verifyFlow(inputs: List<String>) {
    val handlers = catches.map { it.target }.toSet()
    val exceptional = steps.mapIndexed { i, step ->
        if (!step.canThrow) emptyList() else catches.filter { i in it.start until it.end }.map { it.target }.distinct()
    }
    val edges = steps.mapIndexed { i, step ->
        atLine(step.line) {
            if (step.op == "move-exception") syntax(i in handlers, CodeFault.HANDLER)
            val branches = listOfNotNull(step.target) + step.cases.map { it.second }
            for (target in branches) syntax(target in steps.indices && target != i &&
                !steps[target].op.startsWith("move-result"), CodeFault.TARGET)
            val next = if (step.returns || step.op.startsWith("goto")) null else i + 1
            syntax(next == null || next in steps.indices, CodeFault.FLOW)
            val normal = (branches + listOfNotNull(next)).distinct()
            syntax(normal.none { it in handlers }, CodeFault.HANDLER)
            normal
        }
    }
    for (h in catches) if ((h.start until h.end).none { steps[it].canThrow })
        invalid(CodeFault.HANDLER, steps[h.start].line)

    val state = arrayOfNulls<List<String>>(steps.size)
    state[0] = List(locals) { "" } + inputs
    val queue = ArrayDeque<Int>()
    queue.add(0)
    fun propagate(next: Int, types: List<String>) {
        val old = state[next]
        val merged = old?.mapIndexed { n, t -> mergeType(t, types[n]) } ?: types
        if (old != merged) {
            state[next] = merged
            queue.add(next)
        }
    }
    while (queue.isNotEmpty()) {
        val i = queue.removeFirst()
        val step = steps[i]
        val incoming = requireNotNull(state[i])
        val types = incoming.toMutableList()
        atLine(step.line) {
            for ((id, expected) in step.reads) {
                val actual = types[id]
                when {
                    expected.wide() -> syntax(actual.wide() && (expected == actual || expected == "W" || actual == "W") &&
                        types.getOrNull(id + 1) == HIGH, CodeFault.WIDE)
                    expected == "comparable" -> syntax((actual == "I" || actual == STRING_TYPE) &&
                        actual == types[step.reads.first().first], CodeFault.TYPE)
                    else -> syntax(actual == expected, CodeFault.TYPE)
                }
            }
            step.write?.let { (id, type) ->
                val value = if (step.op == "move-wide") incoming[step.reads.single().first] else type
                types.assign(id, value)
            }
        }
        for (next in edges[i]) propagate(next, types)
        // A throwing instruction has not written its destination on the exceptional path.
        for (next in exceptional[i]) propagate(next, incoming)
    }
    val exits = BooleanArray(steps.size) { steps[it].returns }
    repeat(steps.size) {
        for (i in steps.indices.reversed()) if (edges[i].any { exits[it] }) exits[i] = true
    }
    for (i in steps.indices) if (state[i] == null || !exits[i]) invalid(CodeFault.FLOW, steps[i].line)
}
