package io.github.kniv001.apkworkbench.core.edit

internal data class TextDelta(val line: Int, val removed: String, val added: String)

/** One contiguous hunk with whole lines. Linear even for a long file of repeated lines. */
internal fun textDelta(before: String, after: String): TextDelta {
    val prefix = before.commonPrefixWith(after).length
    val start = before.lastIndexOf('\n', prefix - 1) + 1
    var a = before.length
    var b = after.length
    var matched = 0
    while (a > start && b > start && before[a - 1] == after[b - 1]) {
        a--
        b--
        if ((a == start || before[a - 1] == '\n') && (b == start || after[b - 1] == '\n')) {
            matched = before.length - a
        }
    }
    return TextDelta(1 + before.take(start).count { it == '\n' },
        before.substring(start, before.length - matched), after.substring(start, after.length - matched))
}
