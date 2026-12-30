package io.github.kniv001.apkworkbench.features

import androidx.compose.foundation.clickable
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.kniv001.apkworkbench.R
import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.data.ProjectSigner
import io.github.kniv001.apkworkbench.data.SAMPLE
import io.github.kniv001.apkworkbench.data.APK_KEY

@Composable
internal fun ProjectHome(
    recent: List<Project>,
    onPick: () -> Unit,
    onApk: () -> Unit,
    onSample: () -> Unit,
    onDetails: () -> Unit,
    onOpen: (Project) -> Unit,
    onForget: (Project) -> Unit,
) {
    var removing by remember { mutableStateOf<Project?>(null) }
    val colors = MaterialTheme.colorScheme
    var query by rememberSaveable { mutableStateOf("") }
    val results = recent.filter { it.name.contains(query.trim(), ignoreCase = true) }
    Column(Modifier.widthIn(max = 680.dp).fillMaxSize().padding(horizontal = 20.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 64.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(R.drawable.ic_terminal), null, Modifier.size(26.dp))
            Spacer(Modifier.width(10.dp))
            Text(
                stringResource(R.string.app_name), Modifier.weight(1f),
                style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold,
            )
            IconButton(onClick = onDetails) {
                Icon(painterResource(R.drawable.ic_info), stringResource(R.string.build_details), Modifier.size(22.dp))
            }
        }
        if (recent.isNotEmpty()) {
            BasicTextField(
                value = query, onValueChange = { query = it }, singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("search"),
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                cursorBrush = SolidColor(colors.primary),
                decorationBox = { inner ->
                    Surface(shape = CircleShape, color = colors.surfaceContainer) {
                        Row(
                            Modifier.heightIn(min = 46.dp).padding(horizontal = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(painterResource(R.drawable.ic_search), null, Modifier.size(20.dp), colors.onSurfaceVariant)
                            Spacer(Modifier.width(10.dp))
                            Box(Modifier.weight(1f)) {
                                if (query.isEmpty()) Text(stringResource(R.string.search), color = colors.onSurfaceVariant)
                                inner()
                            }
                        }
                    }
                },
            )
        }
        LazyColumn(
            Modifier.fillMaxWidth().weight(1f), contentPadding = PaddingValues(vertical = 12.dp),
        ) {
            item {
                Text(
                    stringResource(R.string.recent), Modifier.padding(vertical = 10.dp),
                    style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant,
                )
            }
            if (results.isEmpty()) {
                item {
                    Text(
                        stringResource(if (recent.isEmpty()) R.string.empty_recent else R.string.no_match),
                        Modifier.padding(vertical = 12.dp), color = colors.onSurfaceVariant,
                    )
                }
            }
            items(results, key = { it.id }) { project ->
                var expanded by remember { mutableStateOf(false) }
                val sample = project.sourceKey == SAMPLE
                val apk = project.sourceKey.startsWith(APK_KEY)
                Row(
                    Modifier.fillMaxWidth().clickable { onOpen(project) }.heightIn(min = 68.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        painterResource(when {
                            sample -> R.drawable.ic_terminal
                            apk -> R.drawable.ic_layers
                            else -> R.drawable.ic_folder
                        }),
                        null, Modifier.size(22.dp),
                    )
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            project.name, style = MaterialTheme.typography.titleMedium,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            stringResource(when {
                                sample -> R.string.memory
                                apk -> R.string.apk_source
                                else -> R.string.directory
                            }),
                            style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                        )
                    }
                    Box {
                        IconButton(onClick = { expanded = true }) {
                            Icon(
                                painterResource(R.drawable.ic_more), stringResource(R.string.options, project.name),
                                Modifier.size(21.dp), tint = colors.onSurfaceVariant,
                            )
                        }
                        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.remove), color = colors.error) },
                                leadingIcon = { Icon(painterResource(R.drawable.ic_remove), null, tint = colors.error) },
                                onClick = { expanded = false; removing = project },
                            )
                        }
                    }
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            TextButton(onClick = onSample, contentPadding = PaddingValues(horizontal = 6.dp)) {
                Text(stringResource(R.string.try_sample))
            }
            Spacer(Modifier.weight(1f))
            FilledTonalButton(
                onClick = onPick, modifier = Modifier.heightIn(min = 48.dp),
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = colors.surfaceContainer, contentColor = colors.onSurface,
                ),
                contentPadding = PaddingValues(horizontal = 12.dp),
            ) {
                Text(stringResource(R.string.choose_folder))
            }
            Button(
                onClick = onApk, modifier = Modifier.heightIn(min = 48.dp).testTag("importApk"),
                contentPadding = PaddingValues(horizontal = 14.dp),
            ) {
                Text(stringResource(R.string.choose_apk))
            }
        }
    }
    removing?.let { project ->
        val context = LocalContext.current.applicationContext
        val signed = remember(project.id) { ProjectSigner(context, project.id).hasKey }
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text(stringResource(R.string.forget_title)) },
            text = { Text(stringResource(if (signed) R.string.forget_signed else R.string.forget_body, project.name)) },
            confirmButton = {
                TextButton(onClick = { removing = null; onForget(project) }) {
                    Text(stringResource(R.string.remove), color = colors.error)
                }
            },
            dismissButton = { TextButton(onClick = { removing = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}
