package io.github.kniv001.apkworkbench.features

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import io.github.kniv001.apkworkbench.core.dex.DexBatch
import io.github.kniv001.apkworkbench.core.dex.DexHit
import io.github.kniv001.apkworkbench.core.dex.DexCursor
import io.github.kniv001.apkworkbench.core.dex.DexFilePage
import androidx.compose.runtime.mutableStateOf

/** Scoped to one snapshot, entry, table and query by the caller. Only accessed on the UI thread. */
internal class DexResults {
    var next by mutableIntStateOf(0)
        private set
    var skipped by mutableIntStateOf(0)
        private set
    var count by mutableIntStateOf(0)
        private set
    var cursor by mutableStateOf<DexCursor?>(DexCursor())
        private set
    var unavailable by mutableIntStateOf(0)
        private set
    private val fileNumbers = mutableListOf<IntArray>()
    private val ids = mutableListOf<IntArray>()
    private val recent = linkedMapOf<Int, DexHit>()

    fun append(offset: Int, batch: DexBatch) {
        if (next != offset) return
        add(batch)
        next = batch.next
    }

    fun append(start: DexCursor, page: DexFilePage) {
        if (cursor != start) return
        add(page.batch, start.file)
        if (page.unavailable) unavailable++
        cursor = page.next
    }

    fun fileAt(pos: Int) = fileNumbers[pos / 1024][pos % 1024]

    private fun add(batch: DexBatch, file: Int? = null) {
        var pos = count
        for (hit in batch.hits) {
            if (pos % 1024 == 0) ids += IntArray(1024)
            ids[pos / 1024][pos % 1024] = hit.id
            if (file != null) {
                if (pos % 1024 == 0) fileNumbers += IntArray(1024)
                fileNumbers[pos / 1024][pos % 1024] = file
            }
            recent[pos] = hit
            if (recent.size > 160) recent.remove(recent.keys.first())
            pos++
        }
        count = pos
        skipped += batch.skipped
    }

    fun lookup(pos: Int): Pair<Int, DexHit?> {
        val id = ids[pos / 1024][pos % 1024]
        return id to recent[pos]
    }
}
