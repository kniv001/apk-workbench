package io.github.kniv001.apkworkbench.features

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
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
import io.github.kniv001.apkworkbench.core.edit.EditBook
import io.github.kniv001.apkworkbench.core.workspace.*
import io.github.kniv001.apkworkbench.data.*
import kotlinx.coroutines.*

internal val LocalSmali = staticCompositionLocalOf<SmaliTasks?> { null }

private data class CodeBlock(val text: String, val reference: DexSymbol? = null, val marked: Boolean = false)

private fun codeBlocks(text: String, focusLine: Int = -1): List<CodeBlock> = buildList {
    val lines = mutableListOf<String>()
    fun flush() {
        if (lines.isNotEmpty()) add(CodeBlock(lines.joinToString("\n")))
        lines.clear()
    }
    for ((number, line) in text.lineSequence().withIndex()) {
        val ref = DexSymbol.instruction(line)
        val marked = number == focusLine
        if (ref != null || marked) flush()
        for (chunk in line.chunked(512).ifEmpty { listOf("") }) {
            if (ref != null || marked) add(CodeBlock(chunk, ref, marked))
            else {
                lines += chunk
                if (lines.size == 12) flush()
            }
        }
    }
    flush()
}

@Composable
internal fun SmaliPane(
    tasks: SmaliTasks, ws: ReadWorkspace, entry: Entry, book: EditBook?, owner: DexClass,
    methods: List<DexMember>, initial: DexMember, onFailure: (Problem) -> Unit, site: DexSite? = null, close: () -> Unit,
) {
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val failure by rememberUpdatedState(onFailure)
        var index by rememberSaveable(owner.index, initial.index) { mutableIntStateOf(methods.indexOf(initial)) }
        val member = methods[index]
        val focus = site?.takeIf { member == initial }
        val address = DexAddress(entry, owner.index, DexMemberId(true, member.index), focus)
        var input by remember(ws, entry, book) { mutableStateOf<SmaliInput?>(null) }
        var section by remember(ws, entry, book, member) { mutableStateOf<Section?>(null) }
        var unavailable by remember(ws, entry, book, member) { mutableStateOf(false) }
        var blocks by remember(ws, entry, book, member) { mutableStateOf(emptyList<CodeBlock>()) }
        var jump by remember(ws, entry, book, member) { mutableStateOf<DexSymbol?>(null) }
        val canFollow = LocalLinkDepth.current < 6
        // Keep the read in the visible dialog and cancel it with the selected method.
        LaunchedEffect(ws, entry, book, member, focus) {
            try {
                if (focus != null) {
                    // Cached and edited text have no verified PC mapping. Re-read just the selected original body.
                    val marker = SmaliMarker(focus)
                    val content = withContext(Dispatchers.IO) {
                        ws.verifySnapshot { !isActive }
                        val dex = DexReader(ws, entry) { !isActive }
                        val text = dex.smali(member, marker = marker) { ensureActive() }
                        dex.verify()
                        Section(text, hit = false, stored = false)
                    }
                    blocks = withContext(Dispatchers.Default) { codeBlocks(content.text, marker.line) }
                    section = content
                    return@LaunchedEffect
                }
                val source = input ?: withContext(Dispatchers.IO) { SmaliInput(ws, entry, book) }.also {
                    val work = tasks.state.value
                    if (work.path == entry.ref.path && work.key != it.key) tasks.pause()
                    input = it
                }
                val content = tasks.open(source, owner.index, member.index)
                blocks = withContext(Dispatchers.Default) { codeBlocks(content.text) }
                section = content
            } catch (_: DexFailure) {
                unavailable = true
            } catch (error: WorkspaceException) {
                if (error.problem in setOf(Problem.LIMIT, Problem.APK_PREFIX, Problem.APK_ENTRY, Problem.RANGE))
                    unavailable = true
                else if (isActive) failure(error.problem)
            }
        }
        val source = input
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding()) {
                Row(Modifier.padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(owner.name, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(member.signature, maxLines = 2, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.titleSmall)
                    }
                    MemberCitation(address)
                    TextButton(onClick = close, modifier = Modifier.testTag("smaliClose")) { Text(stringResource(R.string.close)) }
                }
                if (focus != null) {
                    Text(stringResource(R.string.dex_usage_original, stringResource(focus.kind.label()), focus.offset) +
                        " · " + entry.ref.path, Modifier.padding(horizontal = 16.dp, vertical = 8.dp).testTag("usageLocation"),
                        style = MaterialTheme.typography.labelMedium, color = selectionColor())
                } else if (source != null) SmaliControl(tasks, source, section, source.savedText(owner, member) != null,
                    book?.head?.version ?: 0, failure)
                HorizontalDivider()
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    when {
                        unavailable -> Text(stringResource(R.string.smali_unavailable), Modifier.padding(16.dp))
                        section == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                        else -> key(member.index) {
                            val first = remember(blocks) { blocks.indexOfFirst { it.marked }.coerceAtLeast(0) }
                            val scroll = rememberLazyListState(first)
                            SelectionContainer {
                                LazyColumn(Modifier.fillMaxSize().testTag("smaliText"), state = scroll,
                                    contentPadding = PaddingValues(12.dp)) {
                                    items(blocks) { block ->
                                        val ref = block.reference?.takeIf { canFollow }
                                        val mark = if (block.marked) Modifier.fillMaxWidth().testTag("usageHighlight")
                                            .background(selectionColor().copy(alpha = 0.19f)) else Modifier
                                        val action = if (ref == null) mark else mark.fillMaxWidth()
                                            .testTag("smaliLink:" + ref.text).clickable { jump = ref }
                                        Text(block.text, action, fontFamily = FontFamily.Monospace,
                                            color = if (ref == null) MaterialTheme.colorScheme.onSurface else selectionColor(),
                                            style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                            }
                        }
                    }
                }
                HorizontalDivider()
                Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                    TextButton({ index-- }, enabled = index > 0, modifier = Modifier.testTag("smaliPrev")) {
                        Text(stringResource(R.string.smali_prev))
                    }
                    Text("${index + 1} / ${methods.size}", style = MaterialTheme.typography.labelMedium)
                    UsagesButton(ws, address.copy(site = null), onFailure)
                    TextButton({ index++ }, enabled = index < methods.lastIndex, modifier = Modifier.testTag("smaliNext")) {
                        Text(stringResource(R.string.smali_next))
                    }
                }
            }
        }
        jump?.let { DexJump(ws, entry, onFailure, { jump = null }, symbol = it) }
    }
}

@Composable
private fun SmaliControl(
    tasks: SmaliTasks, input: SmaliInput, section: Section?, saved: Boolean, version: Int, failure: (Problem) -> Unit,
) {
    val work by tasks.state.collectAsState()
    val here = work.key == input.key
    val scope = rememberCoroutineScope()
    var checkpoint by remember(input) { mutableStateOf<SmaliProgress?>(null) }
    LaunchedEffect(input, work.key, work.phase) {
        if (!here && !work.busy) {
            try { checkpoint = tasks.previous(input) }
            catch (error: WorkspaceException) { if (isActive) failure(error.problem) }
        }
    }
    val phase = when {
        here || work.busy -> work.phase
        checkpoint != null -> WorkPhase.PAUSED
        else -> WorkPhase.IDLE
    }
    val progress = if (here) work.progress else checkpoint ?: SmaliProgress()
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            val label = when {
                section == null -> ""
                section.hit -> stringResource(R.string.smali_hit)
                section.stored -> stringResource(R.string.smali_rendered)
                else -> stringResource(R.string.smali_preview)
            }
            Text(listOfNotNull("Smali", if (saved) stringResource(R.string.method_saved, version) else null,
                label.takeIf { it.isNotEmpty() }).joinToString(" · "),
                Modifier.testTag(if (section?.hit == true) "smaliHit" else "smaliLabel"),
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            if (phase != WorkPhase.IDLE) {
                val status = when {
                    !here && work.busy -> stringResource(R.string.smali_other, work.path.substringAfterLast('/'))
                    phase == WorkPhase.PAUSED -> stringResource(R.string.smali_paused, progress.next, progress.skipped)
                    else -> stringResource(R.string.smali_progress, progress.next, work.total, progress.skipped)
                }
                Text(status, Modifier.testTag("smaliStatus"), style = MaterialTheme.typography.labelSmall)
            }
        }
        if (phase == WorkPhase.PAUSED || phase == WorkPhase.FAILED) {
            TextButton({ scope.launch {
                try {
                    tasks.clearProgress(input)
                    checkpoint = null
                } catch (_: android.database.sqlite.SQLiteException) { failure(Problem.UNAVAILABLE) }
            } }, modifier = Modifier.testTag("smaliClear")) { Text(stringResource(R.string.smali_cancel)) }
        }
        TextButton(onClick = { if (work.busy) tasks.pause() else tasks.start(input) },
            enabled = phase != WorkPhase.PAUSING && phase != WorkPhase.DONE,
            modifier = Modifier.testTag(if (phase == WorkPhase.DONE) "smaliDone" else "smaliTask")) {
            Text(stringResource(when (phase) {
                WorkPhase.IDLE -> R.string.smali_start
                WorkPhase.RUNNING -> R.string.smali_pause
                WorkPhase.PAUSING -> R.string.smali_pausing
                WorkPhase.PAUSED -> R.string.smali_resume
                WorkPhase.DONE -> R.string.smali_done
                WorkPhase.FAILED -> R.string.smali_failed
            }))
        }
    }
}
