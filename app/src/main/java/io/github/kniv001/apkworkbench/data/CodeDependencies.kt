package io.github.kniv001.apkworkbench.data

import io.github.kniv001.apkworkbench.core.dex.*
import io.github.kniv001.apkworkbench.core.edit.MethodLines
import io.github.kniv001.apkworkbench.core.edit.methodKey
import io.github.kniv001.apkworkbench.core.elf.ElfReader
import io.github.kniv001.apkworkbench.core.jni.JniDeclaration
import io.github.kniv001.apkworkbench.core.objects.*
import io.github.kniv001.apkworkbench.core.workspace.Entry

/** Index declarations and actual instruction operands, never the whole string pool. */
internal fun ProjectGraphReader.codeDependencies(dex: List<Entry>, libs: List<Entry>) {
    val natives = mutableMapOf<String, MutableList<ObjectKey>>()
    for (entry in dex) attempt {
        if (graph.full) { graph.truncated = true; return@attempt }
        val path = entry.ref.path
        val root = roots[path] ?: return@attempt
        val edits = layer.at(path).associateBy { it.field }
        val reader = DexReader(ws, entry, cancelled)
        val priority = edits.keys.mapNotNull { reader.classIndex(it.removePrefix("dex:").substringBefore("->")) }
        val header = reader.header
        if (header.classes > 96) graph.incomplete = true
        var members = 384
        var units = 32768
        for (owner in (priority + (0 until minOf(96, header.classes))).distinct()) {
            check()
            if (members <= 0) { graph.incomplete = true; break }
            val cls = reader.detail(owner)
            val type = cls.owner.descriptor
            val base = index.file(path).copy(dexClass = owner)
            val node = graph.add(base, "class/$type", cls.owner.name, changed = owner in priority) ?: break
            graph.contains(root, node)
            val ordered = if (owner !in priority) cls.members else cls.members.sortedBy { methodKey(type, it.signature) !in edits }
            for (member in ordered) {
                if (--members < 0) { graph.incomplete = true; break }
                val draft = if (member.method) edits[methodKey(type, member.signature)] else null
                val id = DexMemberId(member.method, member.index)
                val name = if (member.method) "method" else "field"
                val symbol = "$type->${member.signature}"
                val ref = base.copy(dexMember = id)
                val obj = graph.add(ref, "$name/$symbol", member.signature, cls.owner.name, draft != null) ?: break
                graph.contains(node, obj)
                if (member.native && index.jniAvailable) {
                    val decl = JniDeclaration(base.copy(dexMethod = member.index), type, member.signature, member.access and 8 != 0)
                    for (key in listOf(decl.shortName, decl.longName)) natives.getOrPut(key) { mutableListOf() }.add(obj)
                }
                if (draft != null) {
                    // Committed code replaces every original edge, including when all calls were removed.
                    for (step in MethodLines(draft.text).steps) if (step.op.startsWith("invoke-")) {
                        val target = step.args.single().substringAfterLast(',').trim()
                        graph.link(obj, Relation.CALL, "method/$target", "Overlay · L${step.line}")
                    }
                } else if (member.codeOffset != 0) {
                    if (units <= 0) { graph.incomplete = true; continue }
                    attempt code@{
                        val body = reader.smaliBody(member)
                        units -= body.units
                        if (units < 0) { graph.incomplete = true; return@code }
                        // Validate the entire instruction stream before publishing any links.
                        val sites = mutableListOf<Pair<DexSite, DexMemberId>>()
                        body.walkUses(header.version, cancelled) { site, target, _ ->
                            if (sites.size < 128) sites += site to target else graph.incomplete = true
                        }
                        for ((site, target) in sites) {
                            val address = if (target.method) "method/" + reader.methodSymbol(target.index)
                                else "field/" + reader.fieldSymbol(target.index)
                            val relation = when (site.kind) {
                                UsageKind.CALL -> Relation.CALL
                                UsageKind.READ -> Relation.READ
                                UsageKind.WRITE -> Relation.WRITE
                            }
                            graph.link(obj, relation, address, site.offset)
                        }
                    }
                }
            }
        }
        reader.verify()
    }
    val providers = mutableMapOf<String, MutableSet<ObjectKey>>()
    val needed = mutableListOf<Pair<ObjectKey, String>>()
    for (entry in libs) attempt {
        if (graph.full) { graph.truncated = true; return@attempt }
        val path = entry.ref.path
        val root = roots[path] ?: return@attempt
        val reader = ElfReader(ws, entry, cancelled)
        val elf = reader.summary()
        val dir = path.removePrefix("apk/").split('/')
        if (elf.issue != null) graph.incomplete = true
        if (elf.mismatchedAbi(path) != null) { graph.incomplete = true; return@attempt }
        val abi = if (dir.size == 3 && dir[0] == "lib") dir[1] else elf.arch
        val group = "$abi/${elf.machine}/${elf.bits}"
        for (item in listOfNotNull(dir.last(), elf.names?.soname)) {
            providers.getOrPut("$group/$item") { linkedSetOf() }.add(root)
        }
        val deps = elf.names?.needed.orEmpty()
        if (deps.size > 128) graph.incomplete = true
        deps.take(128).forEach { needed += root to "$group/$it" }
        if (!index.jniAvailable) return@attempt
        val exports = reader.exports(jniOnly = true)
        if (exports.issue != null || exports.names.size > 128) graph.incomplete = true
        for (name in exports.names.distinct().take(128)) {
            if (name.length > 512 || name in exports.nonFunctions) { graph.incomplete = true; continue }
            val symbol = graph.add(index.file(path).copy(soSymbol = name),
                "export/${path.removePrefix("apk/")}!$name", name, abi) ?: continue
            graph.contains(root, symbol)
            val declarations = natives[name].orEmpty()
            if (declarations.size > 1) { graph.incomplete = true; continue }
            declarations.singleOrNull()?.let {
                graph.link(it, Relation.JNI, symbol.name.toString(), "$abi · $name", symbol)
            }
        }
    }
    for ((from, dep) in needed) {
        val candidates = providers[dep].orEmpty()
        val target = candidates.singleOrNull()
        if (candidates.size > 1) graph.incomplete = true
        graph.link(from, Relation.NEEDED, target?.name?.local ?: "needed/$dep", dep.substringAfterLast('/'), target)
    }
}
