package io.github.kniv001.apkworkbench.features

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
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
import io.github.kniv001.apkworkbench.ai.GoReply
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Opt-in one-shot test, never an automatic replacement for the local model. */
@Composable
internal fun GoDialog(question: String, dismiss: () -> Unit, send: (GoReply) -> Unit) {
    var checking by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf(false) }
    var candidate by remember { mutableStateOf<String?>(null) }
    // Never save a key in a Bundle, history, configuration or logs.
    var token by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        try {
            candidate = withContext(Dispatchers.IO) { GoCatalog.candidates(GoHttps).firstOrNull() }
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
                candidate?.let { name ->
                    Text(name, style = MaterialTheme.typography.labelLarge)
                    if (question.isNotBlank()) {
                        Text(question, style = MaterialTheme.typography.bodyMedium)
                        OutlinedTextField(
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
            candidate?.let { name ->
                if (question.isNotBlank()) TextButton(
                    enabled = token.length >= 8 && token.all { it.code in 33..126 },
                    onClick = {
                        send(GoReply(name, token))
                        token = ""
                    },
                ) { Text(stringResource(R.string.go_once)) }
            }
        },
    )
}
