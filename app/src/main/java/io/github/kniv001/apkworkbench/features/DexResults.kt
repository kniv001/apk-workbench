package io.github.kniv001.apkworkbench.features

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import io.github.kniv001.apkworkbench.core.dex.DexBatch
import io.github.kniv001.apkworkbench.core.dex.DexHit

/** Scoped to one snapshot, entry, table and query by the caller. Only accessed on the UI thread. */
internal class DexResults {
    var next by mutableIntStateOf(0)
        private set
    var skipped by mutableIntStateOf(0)
        private set
    var count by mutableIntStateOf(0)
        private set
    private val ids = mutableListOf<IntArray>()
    private val recent = linkedMapOf<Int, DexHit>()

    fun append(offset: Int, batch: DexBatch) {
        if (next != offset) return
        var pos = count
        for (hit in batch.hits) {
            if (pos % 1024 == 0) ids += IntArray(1024)
            ids[pos / 1024][pos % 1024] = hit.id
            recent[hit.id] = hit
            if (recent.size > 160) recent.remove(recent.keys.first())
            pos++
        }
        count = pos
        skipped += batch.skipped
        next = batch.next
    }

    fun lookup(pos: Int): Pair<Int, DexHit?> {
        val id = ids[pos / 1024][pos % 1024]
        return id to recent[id]
    }
}
