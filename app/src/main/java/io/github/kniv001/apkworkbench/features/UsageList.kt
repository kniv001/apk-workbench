package io.github.kniv001.apkworkbench.features

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.kniv001.apkworkbench.R
import io.github.kniv001.apkworkbench.core.dex.*
import io.github.kniv001.apkworkbench.core.workspace.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

internal fun UsageKind.label() = when (this) {
    UsageKind.CALL -> R.string.dex_usage_call
    UsageKind.READ -> R.string.dex_usage_read
    UsageKind.WRITE -> R.string.dex_usage_write
}

@Composable
internal fun UsagesButton(ws: ReadWorkspace, declaration: DexAddress, onFailure: (Problem) -> Unit) {
    val depth = LocalLinkDepth.current
    if (depth >= 6 || LocalSmali.current == null) return
    var open by remember(ws, declaration) { mutableStateOf(false) }
    TextButton(onClick = { open = true }, modifier = Modifier.testTag("dexUsages")) {
        Text(stringResource(R.string.dex_usages))
    }
    if (open) CompositionLocalProvider(LocalLinkDepth provides depth + 1) {
        UsageList(ws, declaration, onFailure) { open = false }
    }
}

@Composable
private fun UsageList(ws: ReadWorkspace, declaration: DexAddress, onFailure: (Problem) -> Unit, close: () -> Unit) {
    val catalog = rememberDexCatalog(ws)
    val failure by rememberUpdatedState(onFailure)
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val scroll = rememberLazyListState()
        val hits = remember { mutableStateListOf<DexUsage>() }
        var cursor by remember { mutableStateOf<UsageCursor?>(UsageCursor()) }
        var finished by remember { mutableStateOf(false) }
        var error by remember { mutableIntStateOf(0) }
        var skipped by remember { mutableIntStateOf(0) }
        var title by remember { mutableStateOf("") }
        var preview by remember { mutableStateOf<DexAddress?>(null) }
        LaunchedEffect(catalog, declaration) {
            try {
                val scan = withContext(Dispatchers.IO) {
                    DexUsages(catalog, declaration.entry, checkNotNull(declaration.member)) { !isActive }
                }
                title = scan.resolution.symbol.signature
                if (scan.resolution.unique == null) {
                    error = R.string.dex_usage_uncertain
                    return@LaunchedEffect
                }
                while (isActive) {
                    val start = cursor ?: break
                    // Stop reading offscreen pages while the user is inspecting a caller.
                    snapshotFlow {
                        preview == null && (hits.size < 16 ||
                            (scroll.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1) >= hits.size - 8)
                    }.first { it }
                    val page = withContext(Dispatchers.IO) { scan.page(start) { !isActive } }
                    skipped += page.skipped
                    hits.addAll(page.hits)
                    cursor = page.next
                }
                finished = true
            } catch (_: DexFailure) {
                error = R.string.dex_invalid
            } catch (e: WorkspaceException) {
                if (catalog.unavailable(e)) error = R.string.dex_invalid
                else if (isActive) failure(e.problem)
            }
        }
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding()) {
                Row(Modifier.padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(title.ifEmpty { stringResource(R.string.dex_usages) }, Modifier.weight(1f),
                        style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    TextButton(onClick = close, modifier = Modifier.testTag("usagesClose")) {
                        Text(stringResource(R.string.close))
                    }
                }
                Text(stringResource(R.string.dex_usage_progress, cursor?.file ?: catalog.files.size, catalog.files.size, hits.size),
                    Modifier.padding(horizontal = 16.dp, vertical = 6.dp).testTag("usageProgress"),
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (skipped > 0) Text(stringResource(R.string.dex_usage_partial, skipped), Modifier.padding(horizontal = 16.dp))
                if (error != 0) Text(stringResource(error), Modifier.padding(16.dp).testTag("usageError"))
                else if (finished && hits.isEmpty() && skipped == 0)
                    Text(stringResource(R.string.dex_usage_empty), Modifier.padding(16.dp).testTag("usageEmpty"))
                if (!finished && error == 0 && hits.isEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth())
                else HorizontalDivider()
                LazyColumn(Modifier.fillMaxSize().testTag("usageList"), state = scroll) {
                    itemsIndexed(hits) { i, hit ->
                        val address = hit.address
                        val site = checkNotNull(address.site)
                        Column(Modifier.fillMaxWidth().testTag("usageRow:$i").clickable { preview = address }
                            .padding(horizontal = 16.dp, vertical = 12.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(stringResource(site.kind.label()), color = selectionColor(),
                                    style = MaterialTheme.typography.labelLarge)
                                Text("  " + hit.opcode + "  " + site.offset, fontFamily = FontFamily.Monospace,
                                    style = MaterialTheme.typography.bodyMedium)
                            }
                            Text(hit.caller, maxLines = 3, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                            Text("./" + address.entry.ref.path + "  ·  #" + address.member!!.index,
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        HorizontalDivider()
                    }
                    if (!finished && error == 0 && hits.isNotEmpty()) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                }
            }
        }
        preview?.let { address -> UsagePreview(ws, address, onFailure) { preview = null } }
    }
}
