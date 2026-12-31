package io.github.kniv001.apkworkbench.features

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.kniv001.apkworkbench.R
import io.github.kniv001.apkworkbench.core.objects.*
import io.github.kniv001.apkworkbench.core.workspace.Entry
import io.github.kniv001.apkworkbench.data.APK_KEY
import io.github.kniv001.apkworkbench.data.MANIFEST_PATH

@Composable
internal fun Area.label() = stringResource(when (this) {
    Area.UI -> R.string.area_ui
    Area.ASSETS -> R.string.area_assets
    Area.CONFIG -> R.string.area_config
    Area.DATA -> R.string.area_data
    Area.CODE -> R.string.area_code
    Area.DOCS -> R.string.area_docs
    Area.OTHER -> R.string.area_other
})

@Composable
private fun FileOrigins(files: List<Entry>, titleId: Int, tag: String, open: (Entry) -> Unit) {
    var choose by remember(files) { mutableStateOf(false) }
    val title = stringResource(titleId, files.size)
    Row(Modifier.fillMaxWidth().testTag(tag).clickable {
        if (files.size == 1) open(files.single()) else choose = true
    }.padding(horizontal = 20.dp, vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(painterResource(R.drawable.ic_file), null, Modifier.size(20.dp), selectionColor())
        Text(title, Modifier.weight(1f).padding(start = 12.dp), style = MaterialTheme.typography.titleSmall)
        Icon(painterResource(R.drawable.ic_diagonal), null, Modifier.size(18.dp), MaterialTheme.colorScheme.onSurfaceVariant)
    }
    HorizontalDivider(Modifier.padding(horizontal = 20.dp))
    if (choose) AlertDialog(onDismissRequest = { choose = false }, title = { Text(title) }, text = {
        LazyColumn(Modifier.heightIn(max = 360.dp)) {
            items(files, key = { it.ref.path }) { entry ->
                Column(Modifier.fillMaxWidth().clickable { choose = false; open(entry) }.padding(vertical = 12.dp)) {
                    Text("./" + entry.ref.path, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text("${entry.size} B", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }, confirmButton = { TextButton(onClick = { choose = false }) { Text(stringResource(R.string.cancel)) } })
}

@Composable
internal fun StructureScreen(
    index: ProjectIndex, reveal: String?, onRevealed: () -> Unit, onBack: () -> Unit,
    onFiles: (Area?, Entry?) -> Unit, canCite: (IndexRef) -> Boolean, onReference: (IndexRef) -> Unit,
    jni: JniNavigation? = null, onGraph: (() -> Unit)? = null,
) {
    BackHandler(onBack = onBack)
    val colors = MaterialTheme.colorScheme
    val scroll = rememberLazyListState()
    var expanded by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var focus by rememberSaveable { mutableStateOf<String?>(null) }
    val nodes = remember(index, expanded) {
        buildList {
            for (area in index.areas) {
                add(index.group(area))
                if (area.name in expanded) index.members(area).forEach { add(index.file(it.ref.path)) }
            }
        }
    }
    // Only a direct link changes focus on entry. Back keeps the existing selection and scroll.
    LaunchedEffect(reveal, nodes) {
        if (reveal == null) return@LaunchedEffect
        val pos = nodes.indexOfFirst { it.key == reveal }
        if (pos < 0 && reveal.startsWith("file:")) {
            val target = index.file(reveal.removePrefix("file:"))
            if (index.accepts(target) && target.area.name !in expanded) {
                expanded += target.area.name
                return@LaunchedEffect
            }
        }
        if (pos >= 0) {
            focus = reveal
            scroll.scrollToItem((pos - 1).coerceAtLeast(0))
        }
        onRevealed()
    }
    Column(Modifier.fillMaxSize().testTag("structure")) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp).heightIn(min = 60.dp),
            verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) {
                Icon(painterResource(R.drawable.ic_back), stringResource(R.string.chat_back))
            }
            Text(stringResource(R.string.structure), Modifier.weight(1f).padding(start = 6.dp),
                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            if (onGraph != null) TextButton(onClick = onGraph, modifier = Modifier.testTag("graphOpen")) {
                Text(stringResource(R.string.graph_title))
            }
            TextButton(onClick = { onFiles(null, null) }, modifier = Modifier.testTag("browseFiles")) {
                Icon(painterResource(R.drawable.ic_folder), null, Modifier.size(19.dp))
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.all_files))
            }
        }
        val manifest = remember(index) {
            index.members(Area.CONFIG).firstOrNull {
                it.ref.path == MANIFEST_PATH && it.ref.snapshot.sourceKey.startsWith(APK_KEY)
            }
        }
        if (manifest != null) {
            Row(Modifier.fillMaxWidth().testTag("resourceOrigin").clickable { onFiles(null, manifest) }
                .padding(horizontal = 20.dp, vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(painterResource(R.drawable.ic_layers), null, Modifier.size(20.dp), selectionColor())
                Text(stringResource(R.string.res_origin), Modifier.weight(1f).padding(start = 12.dp),
                    style = MaterialTheme.typography.titleSmall)
                Icon(painterResource(R.drawable.ic_diagonal), null, Modifier.size(18.dp), colors.onSurfaceVariant)
            }
            HorizontalDivider(Modifier.padding(horizontal = 20.dp))
        }
        if (index.dexFiles.isNotEmpty()) FileOrigins(index.dexFiles, R.string.dex_files, "dexOrigins") { onFiles(null, it) }
        if (index.soFiles.isNotEmpty()) FileOrigins(index.soFiles, R.string.so_files, "soOrigins") { onFiles(null, it) }
        if (jni != null) {
            Row(Modifier.fillMaxWidth().testTag("jniOrigins").clickable { jni.all() }
                .padding(horizontal = 20.dp, vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(painterResource(R.drawable.ic_layers), null, Modifier.size(20.dp), selectionColor())
                Text(stringResource(R.string.jni_title), Modifier.weight(1f).padding(start = 12.dp),
                    style = MaterialTheme.typography.titleSmall)
                Icon(painterResource(R.drawable.ic_diagonal), null, Modifier.size(18.dp), colors.onSurfaceVariant)
            }
            HorizontalDivider(Modifier.padding(horizontal = 20.dp))
        }
        Text(stringResource(if (index.indexed) R.string.index_metadata else R.string.tree_hint),
            Modifier.padding(horizontal = 20.dp, vertical = 8.dp), color = colors.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall)
        LazyColumn(Modifier.fillMaxWidth().weight(1f).testTag("tree"), state = scroll,
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)) {
            if (nodes.isEmpty()) item { Text(stringResource(R.string.empty_folder), Modifier.padding(12.dp)) }
            items(nodes, key = { it.key }) { ref ->
                val active = focus == ref.key
                val open = ref.area.name in expanded
                Row(
                    Modifier.fillMaxWidth().testTag("node:" + ref.key).semantics { selected = active }
                        .then(if (active) Modifier.background(colors.surfaceContainerHigh, RoundedCornerShape(14.dp)) else Modifier)
                        .clickable {
                            focus = ref.key
                            if (ref.path == null) {
                                expanded = if (open) expanded - ref.area.name else expanded + ref.area.name
                            }
                        }.heightIn(min = 54.dp).padding(horizontal = 12.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (ref.path == null) {
                        Icon(painterResource(R.drawable.ic_chevron), null,
                            Modifier.size(16.dp).rotate(if (open) 0f else -90f), colors.onSurfaceVariant)
                        Text(ref.area.label(), Modifier.weight(1f).padding(start = 12.dp),
                            style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                        Text(index.members(ref.area).size.toString(), style = MaterialTheme.typography.labelLarge,
                            color = colors.onSurfaceVariant)
                    } else {
                        Spacer(Modifier.width(26.dp))
                        Icon(painterResource(R.drawable.ic_file), null, Modifier.size(19.dp), colors.onSurfaceVariant)
                        Column(Modifier.weight(1f).padding(start = 10.dp)) {
                            Text(ref.path.substringAfterLast('/'), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("./" + ref.path.removeSuffix(ref.path.substringAfterLast('/')), maxLines = 1,
                                overflow = TextOverflow.Ellipsis, color = colors.onSurfaceVariant,
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
        nodes.find { it.key == focus }?.let { ref ->
            val entries = remember(index, ref) { index.related(ref) }
            HorizontalDivider()
            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp).testTag("objectInfo")) {
                Text(ref.path?.let { "./$it" } ?: ref.area.label(), fontWeight = FontWeight.SemiBold,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(pluralStringResource(R.plurals.object_summary, entries.size, entries.size, entries.sumOf { it.size }),
                    style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                Text(stringResource(R.string.source_version, ref.source.take(8), ref.revision.take(8)),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { onFiles(ref.area, if (ref.path == null) null else entries.single()) },
                        modifier = Modifier.testTag("relatedFiles")) {
                        Text(stringResource(if (ref.path == null) R.string.related_files else R.string.view_entry))
                    }
                    Spacer(Modifier.weight(1f))
                    Button(onClick = { onReference(ref) }, enabled = canCite(ref), modifier = Modifier.testTag("citeObject")) {
                        Text(stringResource(if (canCite(ref)) R.string.cite_chat else R.string.cite_limit))
                    }
                }
            }
        }
    }
}

@Composable
internal fun ReferenceStrip(
    refs: List<IndexRef>, index: ProjectIndex, tag: String,
    onLocate: (IndexRef) -> Unit, onRemove: ((IndexRef) -> Unit)? = null,
) {
    if (refs.isEmpty()) return
    val colors = MaterialTheme.colorScheme
    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        if (tag == "source") item {
            Text(stringResource(R.string.cite_sources), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
        }
        items(refs) { ref ->
            val valid = index.accepts(ref)
            Surface(shape = RoundedCornerShape(14.dp), color = colors.surfaceContainerLow) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Row(Modifier.testTag("$tag:" + ref.key).clickable(enabled = valid) { onLocate(ref) }
                        .heightIn(min = 44.dp).padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Icon(painterResource(if (ref.path == null) R.drawable.ic_layers else R.drawable.ic_file),
                            null, Modifier.size(15.dp), colors.onSurfaceVariant)
                        Spacer(Modifier.width(6.dp))
                        Text(ref.address?.substringAfterLast('/') ?: ref.soSymbol?.let { "SO · " + it.removePrefix("Java_") }
                            ?: ref.dexSite?.let {
                                stringResource(it.kind.label()) + " " + it.offset + " · #" + ref.dexMember?.index +
                                    " · " + ref.path?.substringAfterLast('/')
                            }
                            ?: ref.dexMember?.let {
                                stringResource(if (it.method) R.string.dex_method else R.string.dex_field) +
                                    " #" + it.index + " · " + ref.path?.substringAfterLast('/')
                            }
                            ?: ref.dexMethod?.let { "JNI #$it · " + ref.path?.substringAfterLast('/') }
                            ?: ref.dexClass?.let { "#" + it + " · " + ref.path?.substringAfterLast('/') }
                            ?: ref.path?.let { "./$it" } ?: ref.area.label(), Modifier.widthIn(max = 170.dp),
                            style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (!valid) Text(" · " + stringResource(R.string.cite_stale) + " " + ref.revision.take(6),
                            color = colors.error, style = MaterialTheme.typography.labelSmall)
                    }
                    if (onRemove != null) IconButton(onClick = { onRemove(ref) }, modifier = Modifier.testTag("remove:" + ref.key)) {
                        Icon(painterResource(R.drawable.ic_remove), stringResource(R.string.cite_remove),
                            Modifier.size(16.dp), colors.onSurfaceVariant)
                    }
                }
            }
        }
    }
}
