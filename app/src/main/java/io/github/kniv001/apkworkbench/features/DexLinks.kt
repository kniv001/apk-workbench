package io.github.kniv001.apkworkbench.features

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.kniv001.apkworkbench.R
import io.github.kniv001.apkworkbench.core.dex.*
import io.github.kniv001.apkworkbench.core.objects.*
import io.github.kniv001.apkworkbench.core.workspace.*
import kotlinx.coroutines.*

internal class DexLinks(
    val index: ProjectIndex, val target: IndexRef?,
    val canCite: (IndexRef) -> Boolean, val cite: (IndexRef) -> Unit,
)

internal val LocalDexLinks = staticCompositionLocalOf<DexLinks?> { null }
internal val LocalLinkDepth = staticCompositionLocalOf { 0 }

@Composable
internal fun rememberDexCatalog(ws: ReadWorkspace): DexCatalog {
    val index = LocalDexLinks.current?.index
    return remember(ws, index) { DexCatalog(ws, (index ?: ProjectIndex(ws.snapshot)).dexFiles) }
}

@Composable
internal fun MemberCitation(address: DexAddress) {
    val links = LocalDexLinks.current ?: return
    if (address.entry !in links.index.dexFiles) return
    val ref = links.index.member(address)
    TextButton(onClick = { links.cite(ref) }, enabled = links.canCite(ref), modifier = Modifier.testTag("citeMember")) {
        Text(stringResource(R.string.cite))
    }
}

/** Keep the originating list or Smali viewport underneath the selected definition. */
@Composable
internal fun DexJump(
    ws: ReadWorkspace, origin: Entry, onFailure: (Problem) -> Unit, close: () -> Unit,
    id: DexMemberId? = null, symbol: DexSymbol? = null, direct: DexAddress? = null,
    current: Entry = origin, onLocal: ((DexAddress) -> Unit)? = null,
) {
    val catalog = rememberDexCatalog(ws)
    var result by remember(origin, id, symbol) { mutableStateOf<DexResolution?>(null) }
    var failed by remember { mutableStateOf(false) }
    var chosen by remember(direct) { mutableStateOf(direct) }
    val failure by rememberUpdatedState(onFailure)
    val local by rememberUpdatedState(onLocal)
    LaunchedEffect(catalog, origin, id, symbol, direct) {
        if (direct != null) return@LaunchedEffect
        try {
            val report = withContext(Dispatchers.IO) {
                if (symbol != null) catalog.resolve(symbol, origin) { !isActive }
                else catalog.resolve(origin, checkNotNull(id)) { !isActive }
            }
            val match = report.unique
            val open = local
            if (match != null && open != null && match.entry == current) open(match)
            else {
                result = report
                chosen = match
            }
        } catch (_: DexFailure) {
            failed = true
        } catch (e: WorkspaceException) {
            if (e.problem in setOf(Problem.APK_ENTRY, Problem.APK_PREFIX, Problem.LIMIT, Problem.RANGE, Problem.APK_METHOD))
                failed = true
            else if (isActive) failure(e.problem)
        }
    }
    val address = chosen
    val report = result
    if (address == null) {
        // Avoid creating a second window for a lookup that completes within a few frames.
        if (report == null && !failed) {
            var waiting by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) { delay(180); waiting = true }
            if (!waiting) return
        }
        val title = when {
            failed -> R.string.dex_invalid
            report == null -> R.string.dex_resolving
            report.status == Resolution.PARTIAL -> R.string.dex_incomplete
            report.status == Resolution.AMBIGUOUS -> R.string.dex_ambiguous
            else -> R.string.dex_reference_only
        }
        AlertDialog(onDismissRequest = close, title = {
            Text(stringResource(title), style = MaterialTheme.typography.titleMedium, modifier = Modifier.testTag("dexResolution"))
        }, text = {
            if (report == null && !failed) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (report != null) LazyColumn {
                item { Text(report.symbol.text, style = MaterialTheme.typography.bodySmall) }
                itemsIndexed(report.matches) { i, candidate ->
                    TextButton({ chosen = candidate }, Modifier.fillMaxWidth().testTag("dexCandidate:$i")) {
                        Text("./${candidate.entry.ref.path}  ·  #${candidate.member?.index}")
                    }
                }
            }
        }, confirmButton = { TextButton(onClick = close) { Text(stringResource(R.string.close)) } })
    } else {
        val depth = LocalLinkDepth.current
        val back = { if (report != null && report.unique == null) chosen = null else close() }
        Dialog(onDismissRequest = back, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Surface(Modifier.fillMaxSize()) {
                Column(Modifier.safeDrawingPadding()) {
                    Row(Modifier.padding(start = 14.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("./${address.entry.ref.path}", Modifier.weight(1f).testTag("dexDestination"),
                            style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (address.member == null) MemberCitation(address)
                        TextButton(onClick = back, modifier = Modifier.testTag("dexJumpBack")) {
                            Text(stringResource(R.string.close))
                        }
                    }
                    HorizontalDivider()
                    CompositionLocalProvider(LocalLinkDepth provides depth + 1) {
                        DexMembers(ws, address.entry, address.owner, address.member, back, back, onFailure)
                    }
                }
            }
        }
    }
}
