package io.github.kniv001.apkworkbench.features

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import io.github.kniv001.apkworkbench.R
import io.github.kniv001.apkworkbench.core.edit.editable
import io.github.kniv001.apkworkbench.core.workspace.Entry

internal val LocalFileDraft = staticCompositionLocalOf<(() -> Unit)?> { null }

/** One menu for file rows and the current title. A long press never selects the file. */
@Composable
internal fun FileMenuAnchor(
    path: String,
    onOpenWith: () -> Unit,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    onLocate: (() -> Unit)? = null,
    entry: Entry? = null,
    content: @Composable () -> Unit,
) {
    var expanded by remember(path) { mutableStateOf(false) }
    val label = stringResource(R.string.open_with)
    val haptic = LocalHapticFeedback.current
    val gesture = if (onClick != null) {
        Modifier.combinedClickable(
            onClick = onClick, onLongClickLabel = label, onLongClick = { expanded = true },
        )
    } else {
        // A title has no single-tap action. Expose the same long press to accessibility.
        Modifier.semantics {
            onLongClick(label) { expanded = true; true }
        }.pointerInput(path) {
            detectTapGestures(onLongPress = {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                expanded = true
            })
        }
    }
    Box(modifier.then(gesture)) {
        content()
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            offset = DpOffset(8.dp, 0.dp),
            shape = RoundedCornerShape(16.dp),
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.widthIn(min = 176.dp, max = 260.dp).testTag("fileMenu"),
        ) {
            Text(
                path, Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                maxLines = 2, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            DropdownMenuItem(
                text = { Text(label) },
                leadingIcon = { Icon(painterResource(R.drawable.ic_file), null, Modifier.size(20.dp)) },
                onClick = {
                    expanded = false
                    onOpenWith()
                },
                modifier = Modifier.testTag("menuOpenWith"),
            )
            val edit = LocalFileDraft.current
            if (edit != null && entry != null && entry.editable()) DropdownMenuItem(
                text = { Text(stringResource(R.string.edit_open)) },
                leadingIcon = { Icon(painterResource(R.drawable.ic_copy), null, Modifier.size(20.dp)) },
                onClick = { expanded = false; edit() },
                modifier = Modifier.testTag("menuDraft"),
            )
            if (onLocate != null) DropdownMenuItem(
                text = { Text(stringResource(R.string.cite_view)) },
                leadingIcon = { Icon(painterResource(R.drawable.ic_layers), null, Modifier.size(20.dp)) },
                onClick = { expanded = false; onLocate() },
                modifier = Modifier.testTag("locateFile"),
            )
        }
    }
}
