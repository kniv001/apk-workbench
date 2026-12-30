package io.github.kniv001.apkworkbench.features

import android.graphics.Bitmap
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.kniv001.apkworkbench.R
import io.github.kniv001.apkworkbench.core.resources.*
import io.github.kniv001.apkworkbench.core.workspace.*
import io.github.kniv001.apkworkbench.data.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

private data class Preview(val trace: ResourceTrace, val images: List<Pair<String, Bitmap?>>)

@Composable
internal fun TraceDialog(
    workspace: ReadWorkspace, doc: ResourceDocument, id: Int, initialDpi: Int, onDismiss: () -> Unit,
    locate: (Entry) -> Unit, onFailure: (Problem) -> Unit,
) {
    val device = (LocalDensity.current.density * 160).roundToInt()
    var dpi by rememberSaveable(id) { mutableIntStateOf(if (initialDpi == 0) device else initialDpi) }
    val options = remember(id, device) {
        (listOf(device, initialDpi, 160, 320, 240, 480, 640, 120).filter { it > 0 } +
            doc.table.byId[id].orEmpty().map { it.config.dpi }.filter { it in 1..65533 }).distinct().take(24)
    }
    Dialog(onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize().testTag("traceDetail")) {
            Column(Modifier.safeDrawingPadding()) {
                Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onDismiss, modifier = Modifier.testTag("closeTrace")) {
                        Icon(painterResource(R.drawable.ic_back), stringResource(R.string.back_files))
                    }
                    Text(stringResource(R.string.res_trace), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    Text(id.hexId(), Modifier.padding(end = 16.dp), style = MaterialTheme.typography.labelLarge,
                        color = selectionColor())
                }
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    options.forEach { n ->
                        FilterChip(dpi == n, { dpi = n }, modifier = Modifier.testTag("density:$n"),
                            label = { Text(if (n == device) stringResource(R.string.res_device) + " · " + densityName(n) else densityName(n)) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = selectionColor().copy(alpha = 0.16f),
                                selectedLabelColor = selectionColor(),
                            ))
                    }
                }
                HorizontalDivider()
                // Dispose old results immediately so an earlier image never carries a new density label.
                key(id, dpi) {
                    val preview by produceState<Preview?>(null) {
                        try {
                            value = withContext(Dispatchers.IO) {
                                val trace = ResourceReader(workspace) { !isActive }.trace(doc, id, dpi, Build.VERSION.SDK_INT)
                                val images = trace.images.map { it.via to it.bitmap() }
                                Preview(trace.copy(images = emptyList()), images)
                            }
                        } catch (failure: WorkspaceException) {
                            if (isActive) onFailure(failure.problem)
                        }
                    }
                    val result = preview
                    if (result == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                    else TraceDetails(workspace, result, doc.gaps, dpi, locate)
                }
            }
        }
    }
}

@Composable
private fun TraceDetails(
    workspace: ReadWorkspace, preview: Preview, issues: Set<Gap>, dpi: Int, locate: (Entry) -> Unit,
) {
    val trace = preview.trace
    val colors = MaterialTheme.colorScheme
    val gaps = issues + trace.gaps + if (preview.images.any { it.second == null }) setOf(Gap.UNSUPPORTED) else emptySet()
    val files = remember(workspace) { workspace.snapshot.entries.associateBy { it.ref.path } }
    LazyColumn(Modifier.fillMaxSize().testTag("traceList"), contentPadding = PaddingValues(vertical = 10.dp)) {
        if (preview.images.any { it.second != null }) item {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                for ((name, image) in preview.images) if (image != null) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Image(image.asImageBitmap(), stringResource(R.string.res_preview),
                            Modifier.size(92.dp).background(colors.surfaceContainer, RoundedCornerShape(14.dp))
                                .padding(8.dp).testTag("staticImage"))
                        if (name.isNotBlank() && name != "@") {
                            Text(name.take(32), Modifier.padding(top = 4.dp), style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
            Text(stringResource(R.string.res_static), Modifier.padding(horizontal = 16.dp),
                color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        items(gaps.toList()) { GapNote(it) }
        item { Section(stringResource(R.string.res_steps) + "  ·  $dpi dpi  ·  API " + Build.VERSION.SDK_INT) }
        items(trace.steps) { step ->
            val entry = step.entry
            val file = step.file?.let { files["apk/$it"] }
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                if (step.via.isNotEmpty()) Text(
                    "↓  " + if (step.via == "@") stringResource(R.string.res_alias) else step.via,
                    color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.labelMedium)
                Text(entry.id.hexId() + "  ·  " + entry.key, style = MaterialTheme.typography.titleSmall)
                Text(entry.owner + "  ·  " + entry.config.label + "  ·  ARSC " + entry.offset.hexId(),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                if (step.alternatives.size > 1) {
                    Text(stringResource(R.string.res_others) + "  " +
                        step.alternatives.joinToString(" / ", limit = 10) { it.label },
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
                val bucket = entry.config.dpi
                if (bucket in 1..65533) Text(stringResource(when {
                    bucket == dpi -> R.string.res_exact
                    bucket > dpi -> R.string.res_down
                    else -> R.string.res_up
                }, "$bucket dpi"), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                if (file != null) {
                    TextButton(onClick = { locate(file) }, modifier = Modifier.testTag("traceFile:" + file.ref.path),
                        contentPadding = PaddingValues(0.dp)) {
                        Text("./" + file.ref.path, color = selectionColor())
                        Icon(painterResource(R.drawable.ic_diagonal), stringResource(R.string.res_raw), Modifier.size(16.dp))
                    }
                } else Text(entry.value.label.take(4096), color = selectionColor(), style = MaterialTheme.typography.bodyMedium)
            }
        }
        if (trace.users.isNotEmpty()) item {
            Section(stringResource(R.string.res_users))
            Text(stringResource(R.string.res_scope), Modifier.padding(horizontal = 16.dp, vertical = 5.dp),
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        items(trace.users.toList()) { user ->
            Text(user, Modifier.padding(horizontal = 16.dp, vertical = 7.dp), style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun Section(title: String) {
    Text(title, Modifier.padding(start = 16.dp, top = 18.dp, bottom = 6.dp),
        color = selectionColor(), style = MaterialTheme.typography.labelLarge)
}
