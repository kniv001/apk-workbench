package io.github.kniv001.apkworkbench.data

import io.github.kniv001.apkworkbench.core.dex.*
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
        val part = parts.part(path, bytecodeCodec) { bytecode(entry) }
        if (part.partial) graph.incomplete = true
        if (part.truncated) graph.truncated = true
        for (cls in part.classes) {
            check()
            val base = index.file(path).copy(dexClass = cls.index)
            val node = graph.add(base, "class/${cls.type}", cls.label, changed = cls.changed) ?: break
            graph.contains(root, node)
            for (member in cls.members) {
                val ref = base.copy(dexMember = DexMemberId(member.method, member.index))
                val name = if (member.method) "method" else "field"
                val symbol = "$name/${cls.type}->${member.signature}"
                val obj = graph.add(ref, symbol, member.signature, cls.label, member.changed) ?: break
                graph.contains(node, obj)
                if (member.native && index.jniAvailable) {
                    val decl = JniDeclaration(base.copy(dexMethod = member.index), cls.type, member.signature, member.static)
                    for (key in listOf(decl.shortName, decl.longName)) natives.getOrPut(key) { mutableListOf() }.add(obj)
                }
                for (use in member.uses) graph.link(obj, use.relation, use.target, use.evidence)
            }
        }
    }
    val providers = mutableMapOf<String, MutableSet<ObjectKey>>()
    val needed = mutableListOf<Pair<ObjectKey, String>>()
    for (entry in libs) attempt {
        if (graph.full) { graph.truncated = true; return@attempt }
        val path = entry.ref.path
        val root = roots[path] ?: return@attempt
        val option = if (index.jniAvailable) "jni" else "needed"
        val part = parts.part(path, libraryCodec, option) { library(entry) }
        if (part.partial) graph.incomplete = true
        val abi = part.abi
        for (item in part.names) {
            providers.getOrPut("${part.group}/$item") { linkedSetOf() }.add(root)
        }
        part.needed.forEach { needed += root to "${part.group}/$it" }
        for (name in part.exports) {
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
