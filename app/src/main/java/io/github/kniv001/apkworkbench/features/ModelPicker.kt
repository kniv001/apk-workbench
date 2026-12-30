package io.github.kniv001.apkworkbench.features

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.kniv001.apkworkbench.R
import io.github.kniv001.apkworkbench.ai.*
import io.github.kniv001.apkworkbench.core.session.Conversation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun ModelPicker(
    book: Conversation,
    chat: ChatController,
    remote: GoModel?,
    menu: Boolean,
    showMenu: (Boolean) -> Unit,
    openSettings: () -> Unit,
) {
    val provider = chat.provider
    val options = provider?.options?.collectAsState()?.value ?: GoOptions()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun select(model: GoModel?) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { provider?.select(book.project, model) }
                if (!book.enabled) chat.enable(book.project, true)
                showMenu(false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = true
            } finally {
                busy = false
            }
        }
    }
    val label = when {
        !book.enabled -> stringResource(R.string.chat_off)
        remote != null -> remote.name
        else -> stringResource(R.string.chat_model)
    }
    TextButton(onClick = { error = false; showMenu(true) }, modifier = Modifier.testTag("model")) {
        Text(label, modifier = Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Icon(painterResource(R.drawable.ic_chevron), null, Modifier.size(16.dp), MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (menu) {
        val models = options.catalog?.models
        LaunchedEffect(chat, options.configured, options.training) {
            if (options.configured) chat.refreshModels()
        }
        var query by remember { mutableStateOf("") }
        val colors = MaterialTheme.colorScheme
        val filter = query.trim()
        val localName = stringResource(R.string.chat_model)
        val matchesLocal = localName.contains(filter, ignoreCase = true)
        val matches = models.orEmpty().filter { it.name.contains(filter, ignoreCase = true) }
        DropdownMenu(
            expanded = true, onDismissRequest = { showMenu(false) },
            modifier = Modifier.width(286.dp).testTag("modelMenu"),
            shape = RoundedCornerShape(14.dp), containerColor = colors.surfaceContainer,
        ) {
            if (provider != null) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 40.dp).padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(painterResource(R.drawable.ic_search), null, Modifier.size(17.dp), colors.onSurfaceVariant)
                    Spacer(Modifier.width(10.dp))
                    BasicTextField(
                        value = query, onValueChange = { query = it.take(100) }, singleLine = true,
                        modifier = Modifier.weight(1f).testTag("modelSearch").padding(vertical = 10.dp),
                        textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface),
                        cursorBrush = SolidColor(colors.primary),
                    ) { field ->
                        Box {
                            if (query.isEmpty()) Text(stringResource(R.string.go_search),
                                style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                            field()
                        }
                    }
                }
                HorizontalDivider()
            }
            key(filter) {
                Column(Modifier.heightIn(max = 224.dp).verticalScroll(rememberScrollState())) {
                    if (matchesLocal) {
                        Choice(localName, "enableModel", book.enabled && remote == null, !busy) { select(null) }
                    }
                    for (model in matches) key(model.name) {
                        Choice(model.name, "goModel:" + model.name, book.enabled && remote == model, !busy) {
                            select(model)
                        }
                    }
                    val message = when {
                        error || options.unavailable -> R.string.go_save_error
                        options.refreshFailed && models == null -> R.string.go_catalog_error
                        options.refreshFailed -> R.string.go_cached
                        options.configured && models == null -> R.string.go_check
                        !matchesLocal && matches.isEmpty() -> R.string.go_no_match
                        options.configured && models.isNullOrEmpty() -> R.string.go_none
                        else -> null
                    }
                    if (message != null) Text(
                        stringResource(message), Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                    )
                    if (filter.isEmpty()) {
                        Choice(stringResource(R.string.chat_turn_off), "disableModel", !book.enabled, !busy) {
                            showMenu(false)
                            chat.enable(book.project, false)
                        }
                    }
                }
            }
            if (provider != null) {
                HorizontalDivider()
                Row(
                    Modifier.fillMaxWidth().testTag("goSettings").clickable(enabled = !busy) {
                        showMenu(false)
                        openSettings()
                    }.heightIn(min = 44.dp).padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(painterResource(R.drawable.ic_settings), null, Modifier.size(18.dp))
                    Spacer(Modifier.width(10.dp))
                    Text(stringResource(R.string.go_settings), style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

@Composable
private fun Choice(label: String, tag: String, checked: Boolean, enabled: Boolean, choose: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().testTag(tag).semantics { selected = checked }
            .clickable(enabled = enabled, onClick = choose)
            .heightIn(min = 44.dp).padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.labelLarge)
        if (checked) {
            Icon(painterResource(R.drawable.ic_check), null, Modifier.size(18.dp))
        }
    }
}

@Composable
internal fun AccessPicker(provider: GoProvider, project: String, remote: GoModel, access: WorkspaceAccess?) {
    val scope = rememberCoroutineScope()
    var expanded by remember(project, remote) { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val choices = listOf(
        Triple(null, R.string.access_message, R.string.go_note),
        Triple(WorkspaceAccess.INDEX, R.string.access_index, R.string.access_index_hint),
        Triple(WorkspaceAccess.FILES, R.string.access_files, R.string.access_files_hint),
    )
    Box {
        TextButton(onClick = { expanded = true }, modifier = Modifier.testTag("accessMenu")) {
            Text(stringResource(choices.first { it.first == access }.second),
                color = if (access == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary)
            Icon(painterResource(R.drawable.ic_chevron), null, Modifier.size(16.dp))
        }
        DropdownMenu(
            expanded, onDismissRequest = { expanded = false }, modifier = Modifier.width(268.dp),
            shape = RoundedCornerShape(14.dp), containerColor = MaterialTheme.colorScheme.surfaceContainer,
        ) {
            for ((mode, title, hint) in choices) {
                DropdownMenuItem(
                    text = {
                        Column(Modifier.padding(vertical = 6.dp)) {
                            Text(stringResource(title), style = MaterialTheme.typography.labelLarge)
                            Text(stringResource(hint), style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    },
                    trailingIcon = {
                        if (mode == access) Icon(painterResource(R.drawable.ic_check), null, Modifier.size(18.dp))
                    },
                    enabled = !busy,
                    modifier = Modifier.testTag("access:" + (mode?.name ?: "NONE")).semantics { selected = mode == access },
                    onClick = {
                        busy = true
                        failed = false
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) { provider.setAccess(project, remote, mode) }
                                expanded = false
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                failed = true
                            } finally {
                                busy = false
                            }
                        }
                    },
                )
            }
            if (failed) Text(stringResource(R.string.go_save_error), Modifier.padding(12.dp))
        }
    }
}
