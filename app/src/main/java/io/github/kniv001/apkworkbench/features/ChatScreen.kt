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
import io.github.kniv001.apkworkbench.ai.GoModel
import io.github.kniv001.apkworkbench.ai.WorkspaceGrant
import io.github.kniv001.apkworkbench.R
import io.github.kniv001.apkworkbench.core.objects.*
import io.github.kniv001.apkworkbench.core.session.*
import io.github.kniv001.apkworkbench.core.workspace.ReadWorkspace

@Composable
internal fun ChatScreen(
    workspace: ReadWorkspace, chat: ChatController, onClose: () -> Unit, onStructure: () -> Unit,
    index: ProjectIndex = remember(workspace) { ProjectIndex(workspace.snapshot) }, onLocate: (IndexRef) -> Unit = {},
) {
    val state by chat.state.collectAsState()
    val project = workspace.project
    val options = chat.provider?.options?.collectAsState()?.value
    val remote = options?.choices?.get(project.id)
    val grant = options?.grants?.get(project.id)
    val book = state.conversation?.takeIf { it.project == project.id }
    var history by rememberSaveable { mutableStateOf(false) }
    val positions = rememberSaveableStateHolder()
    var settings by rememberSaveable(project.id) { mutableStateOf(false) }
    var modelMenu by remember(book?.selected) { mutableStateOf(false) }
    if (settings && chat.provider != null && book != null) {
        ApiSettingsScreen(
            provider = chat.provider,
            onBack = { settings = false },
            onSaved = { settings = false; modelMenu = true },
        )
        return
    }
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
            IconButton(onClick = onStructure, modifier = Modifier.testTag("browseStructure")) {
                Icon(painterResource(R.drawable.ic_layers), stringResource(R.string.structure), Modifier.size(22.dp))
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
                            StartChat(book.enabled, book.draft.isBlank() && book.references.isEmpty(), remote, grant,
                                index.dexFiles.isNotEmpty(), index.soFiles.isNotEmpty()) {
                                chat.send(book.selected, it, remote, grant)
                            }
                        } else {
                            Timeline(book, workspace.snapshot.id.revision, index, onLocate) { chat.older(book.selected) }
                        }
                    }
                }
            }
            Composer(book, chat, remote, grant, index, onLocate) {
                ModelPicker(book, chat, remote, modelMenu, { modelMenu = it }, { settings = true })
            }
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
private fun StartChat(enabled: Boolean, suggest: Boolean, remote: GoModel?, grant: WorkspaceGrant?, hasDex: Boolean, hasSo: Boolean, send: (String) -> Unit) {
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
            when {
                !enabled -> stringResource(R.string.chat_disabled_note)
                grant != null -> stringResource(R.string.context_intro)
                remote != null -> stringResource(R.string.go_note)
                hasDex && hasSo && io.github.kniv001.apkworkbench.BuildConfig.JNI_BROWSER -> stringResource(R.string.jni_chat)
                hasDex && hasSo -> stringResource(R.string.so_both)
                hasSo -> stringResource(R.string.so_chat)
                hasDex -> stringResource(R.string.dex_chat)
                else -> stringResource(R.string.chat_note)
            },
            style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
        )
        if (enabled && suggest && (remote == null || grant != null)) {
            Spacer(Modifier.height(24.dp))
            for (id in listOf(R.string.structure_question, R.string.chat_list, R.string.chat_largest)) {
                val prompt = stringResource(id)
                Row(
                    Modifier.widthIn(max = 320.dp).fillMaxWidth().clickable { send(prompt) }
                        .heightIn(min = 52.dp).padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(prompt, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                    Icon(painterResource(R.drawable.ic_diagonal), null, Modifier.size(18.dp), colors.onSurfaceVariant)
                }
                if (id != R.string.chat_largest) HorizontalDivider(Modifier.widthIn(max = 320.dp))
            }
        }
    }
}

@Composable
private fun Composer(
    book: Conversation, chat: ChatController, remote: GoModel?, grant: WorkspaceGrant?,
    index: ProjectIndex, onLocate: (IndexRef) -> Unit, picker: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val session = book.selected
    val last = book.turns.lastOrNull()
    var input by remember(session, last?.id) { mutableStateOf(book.draft) }
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Surface(
            Modifier.widthIn(max = 760.dp).fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            shape = RoundedCornerShape(26.dp), color = colors.surfaceContainerHigh,
        ) {
            Column(Modifier.padding(start = 8.dp, top = 10.dp, end = 8.dp, bottom = 5.dp)) {
                ReferenceStrip(book.references, index, "draft", onLocate) { chat.reference(session, it, remove = true) }
                val warning = when {
                    !book.references.all(index::accepts) -> R.string.cite_outdated
                    book.references.isNotEmpty() && remote != null && grant == null -> R.string.cite_remote
                    else -> null
                }
                if (warning != null) Text(stringResource(warning), Modifier.padding(horizontal = 10.dp),
                    color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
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
                    Box(Modifier.weight(1f)) { picker() }
                    if (remote != null && chat.provider != null && book.enabled) {
                        AccessPicker(chat.provider, book.project, remote, grant?.access)
                    }
                    val running = last?.status == ReplyState.STREAMING
                    FilledIconButton(
                        onClick = {
                            if (running) chat.stop(session, last.id)
                            else chat.send(session, input, remote, grant)
                        },
                        enabled = running || (warning == null && input.isNotBlank() && book.enabled),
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
