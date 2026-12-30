package io.github.kniv001.apkworkbench.core.jni

import io.github.kniv001.apkworkbench.core.dex.*
import io.github.kniv001.apkworkbench.core.elf.*
import io.github.kniv001.apkworkbench.core.objects.IndexRef
import io.github.kniv001.apkworkbench.core.objects.ProjectIndex
import io.github.kniv001.apkworkbench.core.workspace.*

/** A JNI long name encodes parameters, never the return type. Escape each UTF-16 code unit. */
internal fun jniEscape(value: String) = buildString {
    for (c in value) when (c) {
        in 'a'..'z', in 'A'..'Z', in '0'..'9' -> append(c)
        '/' -> append('_')
        '_' -> append("_1")
        ';' -> append("_2")
        '[' -> append("_3")
        else -> append("_0").append(c.code.toString(16).padStart(4, '0'))
    }
}

internal data class JniDeclaration(val ref: IndexRef, val owner: String, val signature: String, val static: Boolean) {
    val shortName = "Java_" + jniEscape(owner.substring(1, owner.lastIndex)) + "_" + jniEscape(signature.substringBefore('('))
    val longName = shortName + "__" + jniEscape(signature.substringAfter('(').substringBefore(')'))
    val label get() = owner.substring(1, owner.lastIndex).replace('/', '.') + "." + signature
}

internal enum class JniEvidence { NAME, PARAMETERS, AMBIGUOUS, UNCONFIRMED, UNPAIRED, ABI_MISMATCH }

internal data class JniRow(
    val method: JniDeclaration?, val library: IndexRef?, val abi: String?, val evidence: JniEvidence,
) {
    val refs get() = listOfNotNull(method?.ref, library)
    fun matches(query: String) = query.isBlank() || listOfNotNull(
        method?.label, method?.ref?.path, library?.path, library?.soSymbol, abi,
    ).any { it.contains(query, true) }
}

internal data class JniReport(val rows: List<JniRow>, val incomplete: Boolean, val skipped: List<String>)

/** One request, bounded to the caller's visible files. No runtime registration or loading is inferred. */
internal class JniReader(
    private val ws: ReadWorkspace, private val index: ProjectIndex, private val cancelled: () -> Boolean = { false },
    private val allowed: (String) -> Boolean = { true },
) {
    private var partial = false
    private val skipped = linkedSetOf<String>()
    private var classes = 0
    private var characters = 0
    private val declarations = mutableListOf<JniDeclaration>()
    private val results = mutableListOf<JniRow>()

    private fun active() {
        if (cancelled()) throw WorkspaceException(Problem.CANCELLED)
    }

    private fun attempt(file: Entry, block: () -> Unit) {
        active()
        try {
            block()
            return
        } catch (_: DexFailure) {
        } catch (_: ElfFailure) {
        } catch (e: WorkspaceException) {
            if (e.problem !in setOf(Problem.APK_ENTRY, Problem.APK_METHOD, Problem.APK_PREFIX, Problem.LIMIT, Problem.RANGE)) throw e
        }
        skipped += file.ref.path
        partial = true
    }

    private fun scanDex(file: Entry, focus: IndexRef?) {
        val reader = DexReader(ws, file, cancelled)
        val single = focus?.dexClass
        val range = if (single == null) 0 until reader.header.classes else single..single
        for (id in range) {
            active()
            if (++classes > 65536) { partial = true; break }
            val natives = try {
                reader.nativeMembers(id)
            } catch (e: DexFailure) {
                if (e.reason == DexProblem.LIMIT && !e.recordOnly) throw e
                partial = true
                skipped += file.ref.path
                continue
            }
            if (natives.isEmpty()) continue
            val owner = reader.owner(id).descriptor
            for (method in natives) {
                characters += owner.length + method.signature.length
                if (declarations.size >= 2048 || characters > 262144) { partial = true; return }
                val ref = index.file(file.ref.path).copy(dexClass = id, dexMethod = method.index)
                declarations += JniDeclaration(ref, owner, method.signature, method.access and 8 != 0)
            }
        }
    }

    private fun add(row: JniRow): Boolean {
        if (results.size >= 4096) {
            partial = true
            return false
        }
        results += row
        return true
    }

    fun read(focus: IndexRef? = null): JniReport {
        active()
        declarations.clear()
        skipped.clear()
        results.clear()
        classes = 0
        characters = 0
        require(index.jniAvailable && (focus == null || index.accepts(focus) && focus.path != null &&
            index.visible.any { it.ref.path == focus.path }))
        val dex = index.dexFiles.filter { allowed(it.ref.path) }.filter { focus?.path == null || !dexPath(focus.path) || it.ref.path == focus.path }
        val libs = index.soFiles.filter { allowed(it.ref.path) }.filter { focus?.path == null || !soPath(focus.path) || it.ref.path == focus.path }
        partial = dex.size > 8 || libs.size > 32
        for (file in dex.take(8)) {
            if (characters > 262144 || classes > 65536 || declarations.size >= 2048) { partial = true; break }
            attempt(file) { scanDex(file, focus) }
        }
        // Retain all overloads when a single method is selected so short names remain ambiguous.
        val byName = declarations.groupBy { it.shortName }
        val byParams = declarations.groupBy { it.longName }
        val found = hashSetOf<IndexRef>()
        val reverse = focus?.path?.let(::soPath) == true
        val selected = declarations.filter { focus?.dexMethod == null || it.ref == focus }
        val abis = linkedSetOf<String>()
        val matches = hashSetOf<String>()
        for (file in libs.take(32)) {
            if (results.size >= 4096) { partial = true; break }
            attempt(file) {
                val reader = ElfReader(ws, file, cancelled)
                val info = reader.summary()
                val symbols = reader.exports(jniOnly = true)
                val path = file.ref.path
                if (symbols.issue != null) { partial = true; skipped += path }
                val directory = path.removePrefix("apk/").split('/')
                val abi = if (directory.size == 3 && directory[0] == "lib") directory[1] else "${info.arch} ELF${info.bits}"
                val mismatch = info.mismatchedAbi(path) != null
                if (!mismatch) abis += abi
                for (name in symbols.names.distinct()) {
                    active()
                    if (focus?.soSymbol != null && focus.soSymbol != name) continue
                    val ref = index.file(path).copy(soSymbol = name)
                    val short = byName[name].orEmpty()
                    val long = byParams[name].orEmpty()
                    if (short.isEmpty() && long.isEmpty()) {
                        if ((reverse || focus == null) && !add(JniRow(null, ref, abi, JniEvidence.UNPAIRED))) return@attempt
                        continue
                    }
                    for (decl in short + long) {
                        if (focus?.dexMethod != null && decl.ref != focus) continue
                        val evidence = when {
                            mismatch -> JniEvidence.ABI_MISMATCH
                            short.size + long.size > 1 -> JniEvidence.AMBIGUOUS
                            short.isNotEmpty() -> JniEvidence.NAME
                            else -> JniEvidence.PARAMETERS
                        }
                        if (!add(JniRow(decl, ref, abi, evidence))) return@attempt
                        if (!mismatch) {
                            found += decl.ref
                            matches += abi
                        }
                    }
                }
            }
        }
        if (!reverse) for (decl in selected) {
            if (focus?.dexMethod != null && abis.isNotEmpty()) {
                for (abi in abis - matches) add(JniRow(decl, null, abi, JniEvidence.UNCONFIRMED))
            } else if (decl.ref !in found) add(JniRow(decl, null, null, JniEvidence.UNCONFIRMED))
        }
        ws.verifySnapshot(cancelled)
        return JniReport(results.toList(), partial, skipped.toList())
    }
}
