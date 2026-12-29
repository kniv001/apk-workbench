package io.github.kniv001.apkworkbench.features

import android.util.Log
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import io.github.kniv001.apkworkbench.BuildConfig
import io.github.kniv001.apkworkbench.core.workspace.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

private const val STEP = 4096L
internal const val TEXT_UNIT = 1024

/**
 * The list addresses the whole file. Only one small region around its anchor
 * is decoded. Guard bytes cover UTF-8 and the line boundary search in either
 * direction. The raw block cache is independent of this display window.
 */
@Composable
internal fun rememberWindow(
    workspace: ReadWorkspace,
    entry: Entry,
    scroll: LazyListState,
    bytesPerItem: Int,
    onFailure: (Problem) -> Unit,
): DisplayWindow? {
    val fail by rememberUpdatedState(onFailure)
    var window by remember(workspace, entry) { mutableStateOf<DisplayWindow?>(null) }
    LaunchedEffect(workspace, entry, scroll, bytesPerItem) {
        var last = -1L
        snapshotFlow { scroll.firstVisibleItemIndex.toLong() * bytesPerItem / STEP }.collectLatest { position ->
            val start = maxOf(0, (position - 1) * STEP - 16)
            val end = minOf(entry.size, (position + 3) * STEP + 512)
            val direction = if (position < last) -1 else 1
            try {
                val next = withContext(Dispatchers.IO) {
                    val data = workspace.window(entry.ref, start, (end - start).toInt(), direction) { !isActive }
                    ensureActive()
                    DisplayWindow(data)
                }
                ensureActive()
                window = next
                last = position
                if (BuildConfig.DEBUG && workspace.snapshot.indexed) {
                    val stats = workspace.stats()
                    Log.i("AW.Window", "offset=$start span=${next.slice.bytes.size} total=${entry.size} " +
                        "source=${stats.bytesRead} prefetch=${stats.prefetched} hits=${stats.hits} " +
                        "loads=${stats.loads} cache=${stats.resident}")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ensureActive()
                fail((error as? WorkspaceException)?.problem ?: Problem.UNAVAILABLE)
            }
        }
    }
    return window
}
