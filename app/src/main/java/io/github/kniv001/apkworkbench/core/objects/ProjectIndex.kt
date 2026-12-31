package io.github.kniv001.apkworkbench.core.objects

import io.github.kniv001.apkworkbench.core.workspace.*
import java.security.MessageDigest
import io.github.kniv001.apkworkbench.core.edit.editScope
import io.github.kniv001.apkworkbench.core.dex.dexPath
import io.github.kniv001.apkworkbench.core.dex.DexAddress
import io.github.kniv001.apkworkbench.core.dex.DexMemberId
import io.github.kniv001.apkworkbench.core.dex.DexSite
import io.github.kniv001.apkworkbench.core.dex.SMALI_UNITS
import io.github.kniv001.apkworkbench.core.elf.soPath

/** The project tree classifies paths independently of optional resource decoding. */
internal enum class Area {
    UI, ASSETS, CONFIG, CODE, DATA, DOCS, OTHER;

    companion object {
        fun of(path: String): Area {
            val name = path.substringAfterLast('/').lowercase()
            val extension = name.substringAfterLast('.', "")
            val parent = path.substringBeforeLast('/', "").substringAfterLast('/').substringBefore('-').lowercase()
            if (name == "androidmanifest.xml") return CONFIG
            when (parent) {
                "layout", "menu", "navigation" -> if (extension == "xml") return UI
                "drawable", "mipmap", "values", "anim", "font", "color" -> return ASSETS
            }
            return when (extension) {
                "png", "jpg", "jpeg", "webp", "gif", "svg", "wav", "mp3", "ttf", "otf", "arsc" -> ASSETS
                "html", "css", "htm" -> UI
                "properties", "ini", "toml", "yaml", "yml", "json", "xml", "gradle" -> CONFIG
                "dex", "so", "kt", "java", "kts", "smali", "js", "ts", "py", "cpp", "c", "h" -> CODE
                "csv", "tsv", "sqlite", "sqlite3", "db", "jsonl" -> DATA
                "md", "txt", "pdf", "log", "rst" -> DOCS
                else -> if (path.startsWith("apk/res/")) ASSETS else OTHER
            }
        }
    }
}

/** A null path addresses an entire area. The source fingerprint never grants file access. */
internal data class IndexRef(
    val project: String, val source: String, val revision: String, val area: Area, val path: String? = null,
    val dexClass: Int? = null, // Positions within the cited file, never a new grant.
    val dexMethod: Int? = null, val soSymbol: String? = null,
    val dexMember: DexMemberId? = null, val dexSite: DexSite? = null,
    val address: String? = null,
) {
    val key get() = when {
        address != null -> "object:${address.length}:$address:$path"
        dexSite != null -> "site:$dexClass:${dexMember?.index}:${dexSite.pc}:${dexSite.kind}:$path"
        dexMember != null -> "${dexMember.table}:$dexClass:${dexMember.index}:$path"
        dexMethod != null -> "jni:$dexClass:$dexMethod:$path"
        soSymbol != null -> "export:$soSymbol:$path"
        dexClass != null -> "dex:$dexClass:$path"
        path != null -> "file:$path"
        else -> "area:" + area.name
    }
}

internal const val MAX_LINKS = 8

/** One immutable snapshot, shared by structure, file navigation and scoped model queries. */
internal class ProjectIndex(
    private val snapshot: Snapshot, val scope: List<IndexRef> = emptyList(),
    val overlay: ProjectOverlay = ProjectOverlay.original(snapshot.id),
) {
    val turnRevision = snapshot.id.revision + with(overlay.head) { if (epoch == 0L) "" else "@$version.$epoch" }
    private val id = snapshot.id
    private val binding = MessageDigest.getInstance("SHA-256").digest(id.sourceKey.toByteArray())
        .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    internal val byPath by lazy { snapshot.entries.associateBy { it.ref.path } }
    private val grouped by lazy { snapshot.entries.groupBy { Area.of(it.ref.path) } }
    val areas by lazy { Area.entries.filter { it in grouped } }

    fun group(area: Area) = IndexRef(id.projectId, binding, id.revision, area)
    fun file(path: String) = group(Area.of(path)).copy(path = path)
    fun members(area: Area) = grouped[area].orEmpty()
    val jniAvailable get() = io.github.kniv001.apkworkbench.BuildConfig.JNI_BROWSER &&
        dexFiles.isNotEmpty() && soFiles.isNotEmpty()
    fun citeJni(ref: IndexRef) {
        require(accepts(ref) && visible.any { it.ref.path == ref.path })
        cited += ref
    }
    val soFiles by lazy { visible.filter { soPath(it.ref.path) } }
    fun citeSo(entry: Entry) {
        require(entry in soFiles)
        cited += file(entry.ref.path)
    }
    val dexFiles by lazy { visible.filter { dexPath(it.ref.path) } }
    fun member(address: DexAddress): IndexRef {
        require(address.entry in dexFiles)
        return file(address.entry.ref.path).copy(dexClass = address.owner, dexMember = address.member, dexSite = address.site)
    }

    fun citeDex(address: DexAddress) { cited += member(address) }

    fun citeDex(entry: Entry, owner: Int?) {
        require(entry in dexFiles)
        cited += file(entry.ref.path).copy(dexClass = owner)
    }
    fun accepts(ref: IndexRef): Boolean = ref.project == id.projectId && ref.source == binding &&
        ref.revision == (if (ref.address == null) id.revision else turnRevision) && ref.area in grouped &&
        (ref.address == null || ref.path != null && ref.dexClass == null && ref.soSymbol == null &&
            ObjectName.parse(ref.address)?.toString() == ref.address) &&
        (ref.path == null || (ref.path in byPath && Area.of(ref.path) == ref.area)) &&
        (ref.dexClass == null || (ref.dexClass in 0..65535 && ref.path != null && dexPath(ref.path))) &&
        (ref.dexMethod == null || (ref.dexClass != null && ref.dexMethod in 0..65535)) &&
        (ref.dexMember == null || (ref.dexClass != null && ref.dexMethod == null && ref.dexMember.index in 0..65535)) &&
        (ref.dexSite == null || (ref.dexMember?.method == true && ref.dexSite.pc in 0 until SMALI_UNITS)) &&
        (ref.soSymbol == null || (ref.path != null && soPath(ref.path) && ref.soSymbol.length <= 512 &&
            ref.soSymbol.startsWith("Java_") && ref.soSymbol.none { it.isISOControl() }))

    fun related(ref: IndexRef): List<Entry> {
        require(accepts(ref))
        return ref.path?.let { listOf(byPath.getValue(it)) } ?: members(ref.area)
    }

    /** Keep only ancestors of matching files. File handles still belong to the original workspace. */
    fun listing(area: Area?): Snapshot {
        if (area == null) return snapshot
        val entries = members(area)
        val ancestors = HashSet<String>()
        for (entry in entries) {
            var parent = entry.ref.path.substringBeforeLast('/', "")
            while (parent.isNotEmpty() && ancestors.add(parent)) {
                parent = parent.substringBeforeLast('/', "")
            }
        }
        val dirs = snapshot.directories.filter { it in ancestors }
        return snapshot.copy(entries = entries, directories = dirs)
    }

    init {
        require(overlay.scope == id.editScope())
        require(scope.size <= MAX_LINKS && scope.all(::accepts))
    }

    internal val visible = if (scope.isEmpty()) snapshot.entries else {
        val wanted = scope.flatMap(::related).toSet()
        snapshot.entries.filter { it in wanted }
    }
    val visiblePaths by lazy { visible.mapTo(hashSetOf()) { it.ref.path } }
    fun objectRef(obj: ProjectObject): IndexRef {
        require(obj.key.scope == overlay.scope && obj.head == overlay.head && obj.key.path in visiblePaths)
        return file(obj.key.path).copy(revision = turnRevision, address = obj.address)
    }
    fun citeObject(obj: ProjectObject) { cited += objectRef(obj) }

    internal val directories: List<String> by lazy {
        if (scope.isEmpty()) snapshot.directories else {
            val parents = mutableSetOf<String>()
            for (entry in visible) {
                var path = entry.ref.path.substringBeforeLast('/', "")
                while (path.isNotEmpty() && parents.add(path)) path = path.substringBeforeLast('/', "")
            }
            snapshot.directories.filter { it in parents }
        }
    }
    private val cited = linkedSetOf<IndexRef>()
    val evidence get() = cited.take(MAX_LINKS)
    val count get() = visible.size
    val indexed get() = snapshot.indexed
    data class Item(val path: String, val bytes: Long)
    private fun item(entry: Entry): Item {
        cited += file(entry.ref.path)
        return Item(entry.ref.path, entry.size)
    }
    fun list() = visible.take(MAX_LINKS).map(::item)
    fun largest() = visible.maxByOrNull { it.size }?.let(::item)
    fun outline(): List<Pair<Area, Int>> {
        val counts = visible.groupingBy { Area.of(it.ref.path) }.eachCount()
        return areas.mapNotNull { area ->
            counts[area]?.let { count ->
                if (scope.isEmpty()) cited += group(area)
                area to count
            }
        }
    }
}
