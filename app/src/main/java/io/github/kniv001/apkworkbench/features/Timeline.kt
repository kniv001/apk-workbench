package io.github.kniv001.apkworkbench.features

import android.util.LruCache
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.kniv001.apkworkbench.R
import io.github.kniv001.apkworkbench.core.objects.*
import io.github.kniv001.apkworkbench.core.session.*

@Composable
internal fun Timeline(book: Conversation, revision: String, index: ProjectIndex, onLocate: (IndexRef) -> Unit, older: () -> Unit) {
    val scroll = rememberLazyListState()
    val latest = book.turns.last()
    // Reuse the most recent projections when lazy items are detached and scrolled back in.
    val streams = remember(book.project, book.selected) { LruCache<String, ReplyStream>(16) }
    // Only a newly accepted prompt moves the reader. Never wrestle with scrolling during a stream.
    LaunchedEffect(latest.id) {
        if (latest.status == ReplyState.STREAMING) scroll.scrollToItem(0)
    }
    LazyColumn(
        Modifier.widthIn(max = 760.dp).fillMaxSize().testTag("timeline"), state = scroll,
        reverseLayout = true, verticalArrangement = Arrangement.Top,
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 12.dp),
    ) {
        items(book.turns.asReversed(), key = { it.id }) { turn ->
            val stream = remember(streams, turn.id) {
                streams.get(turn.id) ?: ReplyStream().also { streams.put(turn.id, it) }
            }
            TurnView(turn, turn.revision != revision, index, onLocate, stream)
        }
        if (book.hasOlder) item(key = "older") {
            TextButton(onClick = older) { Text(stringResource(R.string.chat_earlier)) }
        }
    }
}

@Composable
private fun TurnView(turn: Turn, stale: Boolean, index: ProjectIndex, onLocate: (IndexRef) -> Unit, stream: ReplyStream) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(bottom = 26.dp).testTag("turn")) {
        Surface(
            Modifier.align(Alignment.End).padding(start = 30.dp),
            shape = RoundedCornerShape(20.dp, 20.dp, 5.dp, 20.dp), color = colors.surfaceContainerHigh,
        ) {
            SelectionContainer {
                Text(turn.prompt, Modifier.padding(horizontal = 16.dp, vertical = 10.dp).testTag("prompt"))
            }
        }
        Box(Modifier.align(Alignment.End)) { ReferenceStrip(turn.references, index, "sent", onLocate) }
        Spacer(Modifier.height(18.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(R.drawable.ic_terminal), null, Modifier.size(17.dp), colors.onSurfaceVariant)
            Spacer(Modifier.width(7.dp))
            Text(turn.goModel?.let { "OpenCode Go · $it" } ?: stringResource(R.string.chat_model), style = MaterialTheme.typography.labelMedium,
                color = colors.onSurfaceVariant)
            if (stale) {
                Spacer(Modifier.width(10.dp))
                Text(stringResource(R.string.chat_previous), style = MaterialTheme.typography.labelSmall, color = colors.error)
            }
        }
        if (turn.answer.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            val blocks = remember(stream, turn.answer, turn.status) {
                stream.update(turn.answer, turn.status == ReplyState.STREAMING)
            }
            ReplyBlocksView(blocks)
        }
        ReferenceStrip(turn.evidence, index, "source", onLocate)
        val label = when (turn.status) {
            ReplyState.STALE -> R.string.cite_unverified
            ReplyState.STREAMING -> R.string.chat_answering
            ReplyState.CANCELLED -> R.string.chat_cancelled
            ReplyState.FAILED -> R.string.chat_failed
            ReplyState.INTERRUPTED -> R.string.chat_interrupted
            ReplyState.RATE_LIMITED -> R.string.go_rate_limited
            ReplyState.BLOCKED -> R.string.go_blocked
            ReplyState.PROVIDER_FAILED -> R.string.go_failed
            ReplyState.COMPLETE -> null
        }
        if (label != null) Text(
            stringResource(label), Modifier.padding(top = 8.dp).testTag("state:${turn.status.name}"),
            color = if (turn.status == ReplyState.FAILED) colors.error else colors.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HistorySheet(
    book: Conversation, running: Set<Long>, onDismiss: () -> Unit, choose: (Long?) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = colors.surfaceContainer) {
        Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.chat_sessions), Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            TextButton(onClick = { choose(null) }, modifier = Modifier.testTag("newChat")) {
                Icon(painterResource(R.drawable.ic_plus), null, Modifier.size(18.dp))
                Spacer(Modifier.width(4.dp))
                Text(stringResource(R.string.chat_new))
            }
        }
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 460.dp).testTag("sessionList"),
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 12.dp)) {
            items(book.sessions, key = { it.id }) { info ->
                val active = info.id == book.selected
                Surface(
                    Modifier.fillMaxWidth().testTag("session:${info.id}").semantics { selected = active },
                    shape = RoundedCornerShape(14.dp),
                    color = if (active) colors.surfaceContainerHigh else colors.surfaceContainer,
                ) {
                    Row(
                        Modifier.clickable { choose(info.id) }.padding(horizontal = 14.dp).heightIn(min = 52.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            info.title.ifBlank { stringResource(R.string.chat_untitled) + " · " + info.id },
                            Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                        if (info.id in running) {
                            Text(stringResource(R.string.chat_live), style = MaterialTheme.typography.labelMedium,
                                color = selectionColor())
                        }
                    }
                }
            }
        }
    }
}
