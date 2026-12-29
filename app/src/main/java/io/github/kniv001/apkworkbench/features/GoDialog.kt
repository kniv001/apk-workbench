package io.github.kniv001.apkworkbench.features

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import io.github.kniv001.apkworkbench.R
import io.github.kniv001.apkworkbench.ai.GoCatalog
import io.github.kniv001.apkworkbench.ai.GoHttps
import io.github.kniv001.apkworkbench.ai.GoModel
import io.github.kniv001.apkworkbench.ai.GoReply
import io.github.kniv001.apkworkbench.ai.GoTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Opt-in one-shot test, never an automatic replacement for the local model. */
@Composable
internal fun GoDialog(
    question: String,
    dismiss: () -> Unit,
    transport: GoTransport = GoHttps,
    send: (GoReply) -> Unit,
) {
    var checking by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf(false) }
    var candidate by remember { mutableStateOf<GoModel?>(null) }
    var consent by remember(question, candidate) { mutableStateOf(false) }
    // Never save a key in a Bundle, history, configuration or logs.
    var token by remember(question, candidate) { mutableStateOf("") }
    LaunchedEffect(Unit) {
        try {
            candidate = withContext(Dispatchers.IO) { GoCatalog.candidates(transport).firstOrNull() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            error = true
        } finally {
            checking = false
        }
    }
    AlertDialog(
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.go_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                val status = when {
                    checking -> R.string.go_check
                    error -> R.string.go_catalog_error
                    candidate == null -> R.string.go_none
                    question.isBlank() -> R.string.go_empty
                    else -> R.string.go_details
                }
                Text(stringResource(status), Modifier.testTag("goStatus"))
                candidate?.let { model ->
                    Text(model.name, style = MaterialTheme.typography.labelLarge)
                    if (model.training) {
                        Text(stringResource(R.string.go_training), color = MaterialTheme.colorScheme.primary)
                    }
                    if (question.isNotBlank()) {
                        Text(question, style = MaterialTheme.typography.bodyMedium)
                        if (model.training) {
                            Row(
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                    .testTag("goConsent")
                                    .toggleable(consent, role = Role.Checkbox) { consent = it },
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Checkbox(checked = consent, onCheckedChange = null)
                                Spacer(Modifier.width(10.dp))
                                Text(stringResource(R.string.go_consent))
                            }
                        }
                        OutlinedTextField(
                            modifier = Modifier.testTag("goKey"),
                            value = token, onValueChange = { if (it.length <= 512) token = it },
                            label = { Text(stringResource(R.string.go_key)) }, singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        )
                    }
                }
            }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.close)) } },
        confirmButton = {
            candidate?.let { model ->
                if (question.isNotBlank()) TextButton(
                    modifier = Modifier.testTag("goSend"),
                    enabled = (!model.training || consent) && token.length >= 8 && token.all { it.code in 33..126 },
                    onClick = {
                        send(GoReply(model, token, transport, allowTraining = model.training && consent))
                        token = ""
                        consent = false
                    },
                ) { Text(stringResource(R.string.go_once)) }
            }
        },
    )
}
