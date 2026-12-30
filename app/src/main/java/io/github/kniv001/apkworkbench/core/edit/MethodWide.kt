package io.github.kniv001.apkworkbench.core.edit

import com.android.tools.smali.dexlib2.Opcode

// W is a raw 64-bit literal, usable as either a long or the bit pattern of a double.
internal const val HIGH = "<high>"
internal fun String.wide() = this == "J" || this == "D" || this == "W"

internal fun mergeType(a: String, b: String) = when {
    a == b -> a
    a == "W" && b.wide() -> b
    b == "W" && a.wide() -> a
    else -> ""
}

internal fun MutableList<String>.assign(id: Int, type: String) {
    val last = if (type.wide()) id + 1 else id
    syntax(last < size, CodeFault.WIDE)
    for (i in id..last) {
        syntax(this[i] != "this", CodeFault.TYPE)
        if (this[i] == HIGH) this[i - 1] = ""
        if (this[i].wide()) this[i + 1] = ""
    }
    this[id] = type
    if (type.wide()) this[last] = HIGH
}

internal val conversions = mapOf(
    "move-wide" to Triple(Opcode.MOVE_WIDE, "W", "W"),
    "neg-long" to Triple(Opcode.NEG_LONG, "J", "J"),
    "neg-double" to Triple(Opcode.NEG_DOUBLE, "D", "D"),
    "int-to-long" to Triple(Opcode.INT_TO_LONG, "I", "J"),
    "int-to-double" to Triple(Opcode.INT_TO_DOUBLE, "I", "D"),
    "long-to-int" to Triple(Opcode.LONG_TO_INT, "J", "I"),
    "long-to-double" to Triple(Opcode.LONG_TO_DOUBLE, "J", "D"),
    "double-to-int" to Triple(Opcode.DOUBLE_TO_INT, "D", "I"),
    "double-to-long" to Triple(Opcode.DOUBLE_TO_LONG, "D", "J"),
)

internal val comparisons = mapOf(
    "cmp-long" to (Opcode.CMP_LONG to "J"),
    "cmpl-double" to (Opcode.CMPL_DOUBLE to "D"),
    "cmpg-double" to (Opcode.CMPG_DOUBLE to "D"),
)
