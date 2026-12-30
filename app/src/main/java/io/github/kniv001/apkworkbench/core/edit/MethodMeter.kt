package io.github.kniv001.apkworkbench.core.edit

/** Optional instrumentation for one synchronous operation. No file names, code or process-wide totals. */
internal class MethodMeter {
    var input = 0L
    var pages = 0L
    var decoded = 0
    var written = 0L

    companion object {
        val current = ThreadLocal<MethodMeter>()
    }
}
