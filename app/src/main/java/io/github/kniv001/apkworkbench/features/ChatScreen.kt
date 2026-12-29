package io.github.kniv001.apkworkbench.features

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.kniv001.apkworkbench.BuildConfig
import io.github.kniv001.apkworkbench.R
import io.github.kniv001.apkworkbench.core.session.*
import io.github.kniv001.apkworkbench.core.workspace.ReadWorkspace

@Composable
internal fun ChatScreen(
    workspace: ReadWorkspace, chat: ChatController, onClose: () -> Unit, onFiles: () -> Unit,
) {
    val state by chat.state.collectAsState()
    val project = workspace.project
    val book = state.conversation?.takeIf { it.project == project.id }
    var history by rememberSaveable { mutableStateOf(false) }
    val positions = rememberSaveableStateHolder()
    BackHandler(onBack = onClose)
    Column(Modifier.fillMaxSize().testTag("chat")) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onClose) {
                Icon(painterResource(R.drawable.ic_back), stringResource(R.string.close_project))
            }
            Text(
                project.name, Modifier.weight(1f).padding(start = 6.dp),
                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            IconButton(onClick = { history = true }, enabled = book != null, modifier = Modifier.testTag("sessions")) {
                Icon(painterResource(R.drawable.ic_history), stringResource(R.string.chat_sessions), Modifier.size(22.dp))
            }
            IconButton(onClick = onFiles, modifier = Modifier.testTag("browseFiles")) {
                Icon(painterResource(R.drawable.ic_folder), stringResource(R.string.chat_files), Modifier.size(22.dp))
            }
        }
        if (state.storageFailed) {
            Column(Modifier.padding(20.dp)) {
                Text(stringResource(R.string.chat_db_error))
                TextButton(onClick = { chat.attach(workspace) }) { Text(stringResource(R.string.chat_retry)) }
            }
        } else if (book == null) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        } else {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                positions.SaveableStateProvider(book.selected) {
                    key(book.selected) {
                        if (book.turns.isEmpty()) {
                            StartChat(book.enabled, book.draft.isBlank()) { chat.send(book.selected, it) }
                        } else {
                            Timeline(book, workspace.snapshot.id.revision) { chat.older(book.selected) }
                        }
                    }
                }
            }
            Composer(book, chat)
        }
    }
    if (history && book != null) {
        HistorySheet(book, state.running, onDismiss = { history = false }) {
            history = false
            chat.select(project.id, it)
        }
    }
}

@Composable
private fun StartChat(enabled: Boolean, suggest: Boolean, send: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.widthIn(max = 560.dp).fillMaxWidth().padding(horizontal = 26.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(painterResource(R.drawable.ic_terminal), null, Modifier.size(32.dp), colors.onSurfaceVariant)
        Spacer(Modifier.height(18.dp))
        Text(
            stringResource(if (enabled) R.string.chat_intro else R.string.chat_off),
            style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            stringResource(if (enabled) R.string.chat_note else R.string.chat_disabled_note),
            style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
        )
        if (enabled && suggest) {
            Spacer(Modifier.height(24.dp))
            for (id in listOf(R.string.chat_list, R.string.chat_largest)) {
                val prompt = stringResource(id)
                Row(
                    Modifier.widthIn(max = 320.dp).fillMaxWidth().clickable { send(prompt) }
                        .heightIn(min = 52.dp).padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(prompt, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                    Icon(painterResource(R.drawable.ic_diagonal), null, Modifier.size(18.dp), colors.onSurfaceVariant)
                }
                if (id == R.string.chat_list) HorizontalDivider(Modifier.widthIn(max = 320.dp))
            }
        }
    }
}

@Composable
private fun Composer(book: Conversation, chat: ChatController) {
    val colors = MaterialTheme.colorScheme
    val session = book.selected
    val last = book.turns.lastOrNull()
    var input by remember(session, last?.id) { mutableStateOf(book.draft) }
    var menu by remember { mutableStateOf(false) }
    var go by remember(session) { mutableStateOf(false) }
    if (go && BuildConfig.BUILD_TYPE == "plan" && book.enabled && !book.running) {
        GoDialog(input, dismiss = { go = false }) { request ->
            go = false
            chat.send(session, input, request)
        }
    }
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Surface(
            Modifier.widthIn(max = 760.dp).fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            shape = RoundedCornerShape(26.dp), color = colors.surfaceContainerHigh,
        ) {
            Column(Modifier.padding(start = 8.dp, top = 10.dp, end = 8.dp, bottom = 5.dp)) {
                BasicTextField(
                    value = input, onValueChange = {
                        if (it.length <= MAX_INPUT) {
                            input = it
                            chat.draft(session, it)
                        }
                    },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp).heightIn(min = 40.dp)
                        .testTag("message").padding(vertical = 6.dp),
                    maxLines = 5, textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                    cursorBrush = SolidColor(colors.primary),
                ) { field ->
                    Box {
                        if (input.isEmpty()) Text(
                            stringResource(if (book.enabled) R.string.chat_prompt else R.string.chat_placeholder),
                            style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant,
                        )
                        field()
                    }
                }
                if (input.length >= MAX_INPUT) Text(
                    stringResource(R.string.chat_limit), Modifier.padding(start = 10.dp),
                    color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall,
                )
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Box {
                        TextButton(onClick = { menu = true }, modifier = Modifier.testTag("model")) {
                            Text(stringResource(if (book.enabled) R.string.chat_model else R.string.chat_off),
                                color = colors.onSurfaceVariant)
                            Icon(painterResource(R.drawable.ic_chevron), null, Modifier.size(16.dp), colors.onSurfaceVariant)
                        }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.chat_model)) },
                                modifier = Modifier.testTag("enableModel"),
                                onClick = { menu = false; chat.enable(book.project, true) },
                            )
                            if (BuildConfig.BUILD_TYPE == "plan" && book.enabled && !book.running) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.go_test)) },
                                    modifier = Modifier.testTag("testGo"),
                                    onClick = { menu = false; go = true },
                                )
                            }
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.chat_turn_off)) },
                                modifier = Modifier.testTag("disableModel"),
                                onClick = { menu = false; chat.enable(book.project, false) },
                            )
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    val running = last?.status == ReplyState.STREAMING
                    FilledIconButton(
                        onClick = {
                            if (running) chat.stop(session, last.id)
                            else chat.send(session, input)
                        },
                        enabled = running || (input.isNotBlank() && book.enabled),
                        modifier = Modifier.testTag(if (running) "stop" else "send"),
                    ) {
                        if (running) {
                            Icon(painterResource(R.drawable.ic_stop), stringResource(R.string.chat_stop), Modifier.size(19.dp))
                        } else {
                            Icon(painterResource(R.drawable.ic_up), stringResource(R.string.chat_send), Modifier.size(22.dp))
                        }
                    }
                }
            }
        }
    }
}
