package io.github.kniv001.apkworkbench.features

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import io.github.kniv001.apkworkbench.R
import io.github.kniv001.apkworkbench.ai.*
import io.github.kniv001.apkworkbench.core.session.Conversation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun ModelPicker(book: Conversation, chat: ChatController, remote: GoModel?) {
    val provider = chat.provider
    val options = provider?.options?.collectAsState()?.value ?: GoOptions()
    var menu by remember { mutableStateOf(false) }
    var settings by remember { mutableStateOf(false) }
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
                menu = false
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
    TextButton(onClick = { error = false; menu = true }, modifier = Modifier.testTag("model")) {
        Text(label, modifier = Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Icon(painterResource(R.drawable.ic_chevron), null, Modifier.size(16.dp), MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (menu) {
        var models by remember { mutableStateOf<List<GoModel>?>(null) }
        var failed by remember { mutableStateOf(false) }
        LaunchedEffect(provider, options.configured, options.training) {
            if (provider != null && options.configured) {
                try {
                    models = provider.available()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    failed = true
                }
            }
        }
        DropdownMenu(expanded = true, onDismissRequest = { menu = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.chat_model)) },
                modifier = Modifier.testTag("enableModel"), enabled = !busy,
                onClick = { select(null) },
            )
            if (provider != null) {
                if (options.configured) {
                    val available = models
                    if (available.isNullOrEmpty()) {
                        val message = when {
                            failed -> R.string.go_catalog_error
                            available == null -> R.string.go_check
                            else -> R.string.go_none
                        }
                        Text(stringResource(message), Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else for (model in available) {
                        DropdownMenuItem(
                            text = { Text(model.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            modifier = Modifier.testTag("goModel:" + model.name), enabled = !busy,
                            onClick = { select(model) },
                        )
                    }
                }
                HorizontalDivider()
                if (error || options.unavailable) {
                    Text(stringResource(R.string.go_save_error), Modifier.padding(12.dp),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.go_settings)) },
                    modifier = Modifier.testTag("goSettings"), enabled = !busy,
                    onClick = { menu = false; settings = true },
                )
            }
            DropdownMenuItem(
                text = { Text(stringResource(R.string.chat_turn_off)) },
                modifier = Modifier.testTag("disableModel"), enabled = !busy,
                onClick = { menu = false; chat.enable(book.project, false) },
            )
        }
    }
    if (settings && provider != null) {
        GoSettings(provider, options) { saved ->
            settings = false
            error = false
            menu = saved
        }
    }
}

@Composable
private fun GoSettings(provider: GoProvider, options: GoOptions, close: (Boolean) -> Unit) {
    var token by remember { mutableStateOf("") }
    var training by remember { mutableStateOf(options.training) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun commit(remove: Boolean) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                if (remove) provider.clear() else provider.save(token, training)
                token = ""
                close(!remove)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failed = true
            } finally {
                busy = false
            }
        }
    }
    AlertDialog(
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        onDismissRequest = { if (!busy) close(false) },
        title = { Text("OpenCode Go") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    modifier = Modifier.fillMaxWidth().testTag("goKey"),
                    value = token, onValueChange = { if (it.length <= 514) token = it.trim() },
                    enabled = !busy, singleLine = true,
                    label = { Text(stringResource(if (options.configured) R.string.go_saved else R.string.go_key)) },
                    placeholder = { if (options.configured) Text(stringResource(R.string.go_replace)) },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                )
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.go_training), Modifier.weight(1f))
                    Switch(training, { training = it }, enabled = !busy, modifier = Modifier.testTag("goTraining"))
                }
                if (options.configured || options.unavailable) {
                    TextButton(onClick = { commit(true) }, enabled = !busy, modifier = Modifier.testTag("goClear")) {
                        Text(stringResource(R.string.go_clear), color = MaterialTheme.colorScheme.error)
                    }
                }
                if (failed) Text(stringResource(R.string.go_save_error), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(onClick = { close(false) }, enabled = !busy) { Text(stringResource(R.string.cancel)) }
        },
        confirmButton = {
            TextButton(
                modifier = Modifier.testTag("goSave"),
                enabled = !busy && (GoAccount.validToken(token) || (token.isEmpty() && options.configured)),
                onClick = { commit(false) },
            ) { Text(stringResource(R.string.go_save)) }
        },
    )
}
