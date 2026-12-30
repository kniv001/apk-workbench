package io.github.kniv001.apkworkbench.core.edit

import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile

/** DexPool reads the same literals repeatedly while interning and sorting references.
 * Keep at most one copy per string ID in this operation. Never share across input files. */
internal class RewriteDex(bytes: ByteArray) : DexBackedDexFile(null, bytes) {
    val length = bytes.size
    private val strings by lazy(LazyThreadSafetyMode.NONE) {
        val source = super.getStringSection()
        requireMethod(source.size <= 65535)
        val values = arrayOfNulls<String>(source.size)
        var remaining = MAX_METHOD_DEX
        object : OptionalIndexedSection<String>() {
            override val size get() = values.size
            override fun getOffset(index: Int) = source.getOffset(index)
            override fun getOptional(index: Int): String? = if (index == -1) null else get(index)
            override fun get(index: Int): String {
                return values[index] ?: source[index].also {
                    remaining -= it.length
                    requireMethod(remaining >= 0)
                    values[index] = it
                }
            }
        }
    }

    override fun getStringSection(): OptionalIndexedSection<String> = strings
}
