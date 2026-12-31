package io.github.kniv001.apkworkbench.data

import io.github.kniv001.apkworkbench.core.dex.*
import io.github.kniv001.apkworkbench.core.edit.MethodLines
import io.github.kniv001.apkworkbench.core.edit.methodKey
import io.github.kniv001.apkworkbench.core.elf.ElfReader
import io.github.kniv001.apkworkbench.core.objects.*
import io.github.kniv001.apkworkbench.core.workspace.Entry

/** Bound temporary references before projection into any of the graph windows. */
internal class UseBudget {
    var truncated = false
        private set
    private var remaining = 2 * 1024 * 1024
    private var count = 0

    fun add(uses: MutableList<Use>, kind: Relation, target: String, evidence: String) {
        if (count >= 2 * MAX_GRAPH_OBJECTS || target.length + evidence.length > remaining) {
            truncated = true
            return
        }
        remaining -= target.length + evidence.length
        count++
        uses.add(Use(kind, target, evidence))
    }
}

internal fun ProjectGraphReader.bytecode(entry: Entry): BytecodePart {
    val classes = mutableListOf<ClassPart>()
    val path = entry.ref.path
    val limit = UseBudget()
    var partial = false
    val edits = layer.at(path).associateBy { it.field }
    val reader = DexReader(ws, entry, cancelled)
    val priority = edits.keys.mapNotNull { reader.classIndex(it.removePrefix("dex:").substringBefore("->")) }
    val header = reader.header
    if (header.classes > 96) partial = true
    var members = 384
    var units = 32768
    for (owner in (priority + (0 until minOf(96, header.classes))).distinct()) {
        check()
        if (members <= 0) { partial = true; break }
        val cls = reader.detail(owner)
        val type = cls.owner.descriptor
        val declarations = mutableListOf<MemberPart>()
        classes.add(ClassPart(owner, type, cls.owner.name, owner in priority, declarations))
        val ordered = if (owner !in priority) cls.members else cls.members.sortedBy { methodKey(type, it.signature) !in edits }
        for (member in ordered) {
            if (--members < 0) { partial = true; break }
            val draft = if (member.method) edits[methodKey(type, member.signature)] else null
            val uses = mutableListOf<Use>()
            declarations.add(MemberPart(member.method, member.index, member.signature, draft != null,
                member.native, member.access and 8 != 0, uses))
            if (draft != null) {
                // Committed code replaces every original edge, including when all calls were removed.
                for (step in MethodLines(draft.text).steps) if (step.op.startsWith("invoke-")) {
                    val target = step.args.single().substringAfterLast(',').trim()
                    limit.add(uses, Relation.CALL, "method/$target", "Overlay · L${step.line}")
                }
            } else if (member.codeOffset != 0) {
                if (units <= 0) { partial = true; continue }
                try {
                    val body = reader.smaliBody(member)
                    units -= body.units
                    if (units < 0) { partial = true; continue }
                    // Validate the entire instruction stream before publishing any links.
                    val sites = mutableListOf<Pair<DexSite, DexMemberId>>()
                    body.walkUses(header.version, cancelled) { site, target, _ ->
                        if (sites.size < 128) sites += site to target else partial = true
                    }
                    for ((site, target) in sites) {
                        val address = if (target.method) "method/" + reader.methodSymbol(target.index)
                            else "field/" + reader.fieldSymbol(target.index)
                        val relation = when (site.kind) {
                            UsageKind.CALL -> Relation.CALL
                            UsageKind.READ -> Relation.READ
                            UsageKind.WRITE -> Relation.WRITE
                        }
                        limit.add(uses, relation, address, site.offset)
                    }
                } catch (_: DexFailure) {
                    partial = true
                }
            }
        }
    }
    reader.verify()
    return BytecodePart(classes, partial, limit.truncated)
}

internal fun ProjectGraphReader.library(entry: Entry): LibraryPart {
    val path = entry.ref.path
    val reader = ElfReader(ws, entry, cancelled)
    val elf = reader.summary()
    val dir = path.removePrefix("apk/").split('/')
    var partial = elf.issue != null
    if (elf.mismatchedAbi(path) != null) return LibraryPart(abi = "", group = "",
        emptyList(), emptyList(), emptyList(), true)
    val abi = if (dir.size == 3 && dir[0] == "lib") dir[1] else elf.arch
    val group = "$abi/${elf.machine}/${elf.bits}"
    val deps = elf.names?.needed.orEmpty()
    if (deps.size > 128) partial = true
    val functions = mutableListOf<String>()
    if (index.jniAvailable) {
        val exports = reader.exports(jniOnly = true)
        if (exports.issue != null || exports.names.size > 128) partial = true
        for (name in exports.names.distinct().take(128)) {
            if (name.length > 512 || name in exports.nonFunctions) partial = true else functions += name
        }
    }
    return LibraryPart(abi, group, listOfNotNull(dir.last(), elf.names?.soname), deps.take(128), functions, partial)
}
