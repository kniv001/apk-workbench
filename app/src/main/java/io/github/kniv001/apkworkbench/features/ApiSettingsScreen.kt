package io.github.kniv001.apkworkbench.features

import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.github.kniv001.apkworkbench.R
import io.github.kniv001.apkworkbench.ai.GoAccount
import io.github.kniv001.apkworkbench.ai.GoProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Independent destination. Callers decide where to return after saving or leaving. */
@Composable
internal fun ApiSettingsScreen(
    provider: GoProvider,
    onBack: () -> Unit,
    onSaved: () -> Unit,
) {
    val options by provider.options.collectAsState()
    val colors = MaterialTheme.colorScheme
    var token by remember { mutableStateOf("") }
    var training by remember { mutableStateOf(options.training) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val window = LocalActivity.current?.window
    val editingSecret = token.isNotEmpty()
    DisposableEffect(window, editingSecret) {
        val secure = WindowManager.LayoutParams.FLAG_SECURE
        val added = window != null && editingSecret && (window.attributes.flags and secure) == 0
        if (added) window?.addFlags(secure)
        onDispose { if (added) window?.clearFlags(secure) }
    }
    BackHandler { if (!busy) onBack() }
    fun commit(remove: Boolean) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                if (remove) provider.clear() else provider.save(token, training)
                token = ""
                if (remove) onBack() else onSaved()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failed = true
            } finally {
                busy = false
            }
        }
    }
    Column(
        Modifier.fillMaxSize().imePadding().testTag("apiSettings"),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 4.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack, enabled = !busy, modifier = Modifier.testTag("settingsBack")) {
                Icon(painterResource(R.drawable.ic_back), stringResource(R.string.go_back))
            }
            Text(stringResource(R.string.go_page_title), Modifier.weight(1f).padding(start = 6.dp),
                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            TextButton(
                onClick = { commit(false) },
                enabled = !busy && (GoAccount.validToken(token) || (token.isEmpty() && options.configured)),
                modifier = Modifier.testTag("goSave"),
            ) { Text(stringResource(R.string.go_save), fontWeight = FontWeight.SemiBold) }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        Column(
            Modifier.widthIn(max = 600.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 22.dp),
        ) {
            Text("OpenCode Go", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(24.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.go_key), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                if (options.configured) {
                    Icon(painterResource(R.drawable.ic_check), null, Modifier.size(15.dp), colors.onSurfaceVariant)
                    Spacer(Modifier.width(5.dp))
                    Text(stringResource(R.string.go_saved_status), Modifier.testTag("keySaved"),
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
            }
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                modifier = Modifier.fillMaxWidth().testTag("goKey"),
                value = token, onValueChange = { if (it.length <= 514) token = it.trim() },
                enabled = !busy, singleLine = true,
                leadingIcon = { Icon(painterResource(R.drawable.ic_lock), null, Modifier.size(19.dp)) },
                placeholder = { Text(stringResource(if (options.configured) R.string.go_replace else R.string.go_empty_key)) },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                shape = RoundedCornerShape(14.dp),
                colors = OutlinedTextFieldDefaults.colors(unfocusedBorderColor = colors.outlineVariant),
            )
            Spacer(Modifier.height(14.dp))
            Row(Modifier.fillMaxWidth().heightIn(min = 64.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.go_training), Modifier.weight(1f))
                Switch(training, { training = it }, enabled = !busy, modifier = Modifier.testTag("goTraining"))
            }
            if (failed || options.unavailable) {
                Text(stringResource(R.string.go_save_error), color = colors.error)
            }
            if (options.configured || options.unavailable) {
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                TextButton(onClick = { commit(true) }, enabled = !busy, modifier = Modifier.testTag("goClear"),
                    contentPadding = PaddingValues(horizontal = 0.dp)) {
                    Text(stringResource(R.string.go_clear), color = colors.error)
                }
            }
        }
    }
}
