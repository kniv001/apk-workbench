package io.github.kniv001.apkworkbench.core.edit

import com.android.tools.smali.dexlib2.ValueType
import io.github.kniv001.apkworkbench.core.dex.DexSection

/**
 * Bound containers before dexlib2 can expand annotations and static values. Only walk the
 * declared sections of a checked rewrite input. Browsing and index lookup never scan values.
 */
internal class EncodedValueBudget(private val bytes: ByteArray) {
    private var at = 0
    private var end = 0
    private var left = 4 * 1024 * 1024

    fun check(section: DexSection?, annotation: Boolean) {
        if (section == null) return
        at = section.start
        end = section.end
        requireMethod(at >= 0 && end <= bytes.size && section.items in 1..(end - at))
        repeat(section.items) {
            if (annotation) requireMethod(byte() <= 2) // visibility
            container(annotation, 0)
        }
    }

    private fun byte(): Int {
        requireMethod(at < end)
        return bytes[at++].toInt() and 255
    }

    private fun uleb(): Int {
        var n = 0
        for (shift in 0..28 step 7) {
            val b = byte()
            requireMethod(shift < 28 || b <= 7)
            n = n or ((b and 127) shl shift)
            if (b < 128) return n
        }
        throw EditFailure(EditIssue.METHOD)
    }

    private fun container(annotation: Boolean, depth: Int) {
        requireMethod(depth <= 16)
        if (annotation) uleb() // type index
        val size = uleb()
        requireMethod(size <= 16384 && size <= left && size <= end - at)
        left -= size
        repeat(size) {
            if (annotation) uleb() // element name
            val tag = byte()
            val arg = tag ushr 5
            when (val kind = tag and 31) {
                ValueType.ARRAY, ValueType.ANNOTATION -> {
                    requireMethod(arg == 0)
                    container(kind == ValueType.ANNOTATION, depth + 1)
                }
                ValueType.NULL -> requireMethod(arg == 0)
                ValueType.BOOLEAN -> requireMethod(arg <= 1)
                else -> {
                    val max = when (kind) {
                        ValueType.BYTE -> 0
                        ValueType.SHORT, ValueType.CHAR -> 1
                        ValueType.INT, ValueType.FLOAT, in ValueType.METHOD_TYPE..ValueType.ENUM -> 3
                        ValueType.LONG, ValueType.DOUBLE -> 7
                        else -> throw EditFailure(EditIssue.METHOD)
                    }
                    requireMethod(arg <= max && arg < end - at)
                    at += arg + 1
                }
            }
        }
    }
}
