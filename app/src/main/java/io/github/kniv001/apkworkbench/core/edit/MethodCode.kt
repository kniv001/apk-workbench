package io.github.kniv001.apkworkbench.core.edit

import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.instruction.*
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableStringReference

internal fun requireMethod(ok: Boolean) = checkEdit(ok, EditIssue.METHOD)

internal const val STRING_TYPE = "Ljava/lang/String;"
internal data class MethodShape(val inputs: List<String>, val result: String) {
    companion object {
        fun of(signature: String, flags: Int): MethodShape {
            requireMethod(!signature.startsWith("<") && flags and 0x10500 == 0)
            val args = signature.substringAfter('(').substringBefore(')')
            val parameters = Regex("I|Ljava/lang/String;").findAll(args).map { it.value }.toList()
            val result = signature.substringAfter(')')
            requireMethod(args == parameters.joinToString("") && result in setOf("I", "V", STRING_TYPE))
            val receiver = if (flags and 8 == 0) listOf("this") else emptyList()
            return MethodShape(receiver + parameters, result)
        }
    }
}

internal data class MethodPlan(val text: String, val code: ImmutableMethodImplementation, val outs: Int)

private val operators = mapOf(
    "add-int" to listOf(Opcode.ADD_INT, Opcode.ADD_INT_2ADDR, Opcode.ADD_INT_LIT8, Opcode.ADD_INT_LIT16),
    "mul-int" to listOf(Opcode.MUL_INT, Opcode.MUL_INT_2ADDR, Opcode.MUL_INT_LIT8, Opcode.MUL_INT_LIT16),
    "sub-int" to listOf(Opcode.SUB_INT, Opcode.SUB_INT_2ADDR),
)

/** Instruction parsing records typed uses and writes. Only the flow pass decides whether a
 * read is valid on every incoming path. Offsets are then laid out in 16-bit code units. */
internal fun Declaration.assemble(text: String, declarations: Declarations): MethodPlan {
    val (inputs, result) = shape
    val source = MethodLines(text)
    val locals = source.locals
    val registers = locals + inputs.size
    syntax(registers <= 16)
    val resultCode = mutableListOf<Instruction>()
    var outs = 0

    fun address(name: String): Int {
        val n = name.drop(1).toIntOrNull() ?: invalid()
        return when (name) {
            "p$n" -> { syntax(n in inputs.indices); locals + n }
            "v$n" -> { syntax(n in 0 until locals); n }
            else -> invalid()
        }
    }

    for ((index, step) in source.steps.withIndex()) atLine(step.line) {
        val op = step.op
        val args = step.args
        fun count(n: Int) = syntax(args.size == n)
        fun reg(i: Int, expect: String): Int = address(args[i]).also { step.reads += it to expect }
        fun number(i: Int, min: Int, max: Int): Int {
            val value = args[i].toIntOrNull() ?: invalid()
            syntax(value in min..max && value.toString() == args[i])
            return value
        }
        fun dest(type: String = "I") = address(args[0]).also {
            syntax(inputs.getOrNull(it - locals) != "this", CodeFault.TYPE)
            step.write = it to type
        }
        resultCode += when {
            op.startsWith("if-") || op.startsWith("goto") -> step.jump(source.labels, ::reg)
            op.startsWith("invoke-") -> step.invoke(this, declarations, locals, ::address).also {
                outs = maxOf(outs, step.reads.size)
            }
            op == "move-result" || op == "move-result-object" -> {
                count(1)
                val type = if (op == "move-result") "I" else STRING_TYPE
                syntax(source.steps.getOrNull(index - 1)?.result == type, CodeFault.RESULT)
                ImmutableInstruction11x(if (type == "I") Opcode.MOVE_RESULT else Opcode.MOVE_RESULT_OBJECT, dest(type))
            }
            op == "const/4" || op == "const/16" || op == "const" -> {
                count(2)
                when (op) {
                    "const/4" -> ImmutableInstruction11n(Opcode.CONST_4, dest(), number(1, -8, 7))
                    "const/16" -> ImmutableInstruction21s(Opcode.CONST_16, dest(), number(1, -32768, 32767))
                    else -> ImmutableInstruction31i(Opcode.CONST, dest(), number(1, Int.MIN_VALUE, Int.MAX_VALUE))
                }
            }
            op == "const-string" -> {
                count(2)
                val raw = args[1]
                syntax(raw.length in 2..514 && raw.first() == '"' && raw.last() == '"')
                val value = raw.substring(1, raw.lastIndex)
                syntax(value.none { it.isISOControl() || it == '"' || it == '\\' })
                ImmutableInstruction21c(Opcode.CONST_STRING, dest(STRING_TYPE), ImmutableStringReference(value))
            }
            op == "move" || op == "move-object" || op == "neg-int" -> {
                count(2)
                val type = if (op == "move-object") STRING_TYPE else "I"
                val source = reg(1, type)
                val opcode = when (op) {
                    "move" -> Opcode.MOVE
                    "move-object" -> Opcode.MOVE_OBJECT
                    else -> Opcode.NEG_INT
                }
                ImmutableInstruction12x(opcode, dest(type), source)
            }
            op == "return-void" -> {
                count(0)
                syntax(result == "V")
                ImmutableInstruction10x(Opcode.RETURN_VOID)
            }
            op == "return" || op == "return-object" -> {
                count(1)
                syntax(result == if (op == "return") "I" else STRING_TYPE)
                ImmutableInstruction11x(if (op == "return") Opcode.RETURN else Opcode.RETURN_OBJECT, reg(0, result))
            }
            else -> {
                val base = op.substringBefore('/')
                val codes = operators[base] ?: invalid()
                when (op) {
                    base -> {
                        count(3)
                        val b = reg(1, "I")
                        val c = reg(2, "I")
                        ImmutableInstruction23x(codes[0], dest(), b, c)
                    }
                    "$base/2addr" -> {
                        count(2)
                        ImmutableInstruction12x(codes[1], reg(0, "I"), reg(1, "I"))
                    }
                    "$base/lit8", "$base/lit16" -> {
                        count(3)
                        syntax(codes.size == 4)
                        val source = reg(1, "I")
                        if (op.endsWith("8")) ImmutableInstruction22b(codes[2], dest(), source, number(2, -128, 127))
                        else ImmutableInstruction22s(codes[3], dest(), source, number(2, -32768, 32767))
                    }
                    else -> invalid()
                }
            }
        }
    }
    source.verifyFlow(inputs)
    val code = ImmutableMethodImplementation(registers, source.resolve(resultCode), emptyList(), emptyList())
    return MethodPlan(source.render(), code, outs)
}
