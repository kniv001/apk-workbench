package io.github.kniv001.apkworkbench.features

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.kniv001.apkworkbench.R

@Composable
internal fun OpenWithDialog(path: String, apk: Boolean, onDismiss: () -> Unit, onSelect: (Viewer) -> Unit) {
    val colors = MaterialTheme.colorScheme
    AlertDialog(
        modifier = Modifier.testTag("openWithDialog"),
        onDismissRequest = onDismiss,
        containerColor = colors.surfaceContainer,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.open_with), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                Icon(painterResource(R.drawable.ic_lock), null, Modifier.size(15.dp), tint = colors.onSurfaceVariant)
                Spacer(Modifier.width(4.dp))
                Text(stringResource(R.string.read_only), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
            }
        },
        text = {
            Column {
                Text(path, maxLines = 2, overflow = TextOverflow.Ellipsis, color = colors.onSurfaceVariant)
                Spacer(Modifier.height(22.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    for (viewer in Viewer.entries) {
                        val native = viewer == Viewer.SO
                        if (native && !io.github.kniv001.apkworkbench.core.elf.soPath(path)) continue
                        val dex = viewer == Viewer.DEX
                        if (dex && !io.github.kniv001.apkworkbench.core.dex.dexPath(path)) continue
                        val resources = viewer == Viewer.RESOURCES
                        if (resources && (!apk || !FileOpening.resourcePath(path))) continue
                        val hex = viewer == Viewer.HEX
                        val dark = colors.surface.luminance() < 0.5f
                        val tint = when {
                            hex && dark -> Color(0xFF85DBBF)
                            hex -> Color(0xFF0A7159)
                            dark -> Color(0xFF99C4FF)
                            else -> Color(0xFF175DAD)
                        }
                        Surface(
                            onClick = { onSelect(viewer) },
                            modifier = Modifier.weight(1f).testTag("viewer:" + viewer.name),
                            shape = RoundedCornerShape(16.dp), color = colors.surfaceContainerHigh,
                        ) {
                            Column(
                                Modifier.padding(vertical = 16.dp, horizontal = 4.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Box(
                                    Modifier.size(44.dp).background(tint.copy(alpha = 0.13f), RoundedCornerShape(12.dp)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        if (native) "SO" else if (dex) "D" else if (resources) "ID" else if (hex) "01" else "Aa", fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.SemiBold, color = tint,
                                        style = MaterialTheme.typography.titleLarge,
                                    )
                                }
                                Text(
                                    if (native) "ELF" else if (dex) "DEX" else stringResource(if (resources) R.string.res_viewer else if (hex) R.string.viewer_hex else R.string.viewer_text),
                                    style = MaterialTheme.typography.titleSmall,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}
