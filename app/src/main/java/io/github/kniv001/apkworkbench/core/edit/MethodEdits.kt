package io.github.kniv001.apkworkbench.core.edit

import com.android.tools.smali.dexlib2.iface.*
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.rewriter.*
import com.android.tools.smali.dexlib2.writer.io.MemoryDataStore
import com.android.tools.smali.dexlib2.writer.pool.DexPool
import io.github.kniv001.apkworkbench.core.resources.*
import io.github.kniv001.apkworkbench.core.dex.DexDetail
import java.io.*
import java.util.zip.ZipFile

private inline fun <T> methodCheck(issue: EditIssue = EditIssue.METHOD, run: () -> T): T = try {
    run()
} catch (e: EditFailure) {
    if (issue == EditIssue.CANDIDATE) throw EditFailure(issue)
    throw e
} catch (_: Exception) {
    throw EditFailure(issue)
} catch (_: StackOverflowError) {
    // A malformed recursive encoded value must not bring down the editor.
    throw EditFailure(issue)
}

private fun <T> poolCheck(issue: EditIssue = EditIssue.METHOD, run: () -> T) =
    methodCheck(issue) { MethodBudget.exclusive(run) }

private fun Method.key() = methodKey(definingClass, name + parameterTypes.joinToString("", "(", ")") + returnType)

/** Only resolve owners that are actually called. A fresh resolver is used for each archive. */
internal class PeerMethods(private val zip: ZipFile, private val path: String) {
    private val others by lazy {
        val files = zip.entries().asSequence().map { "apk/" + it.name }.filter(::isMethodDex).toList()
        requireMethod(files.size in 1..8 && files.toSet() == (1..files.size).map {
            if (it == 1) "apk/classes.dex" else "apk/classes$it.dex"
        }.toSet())
        files.filter { it != path }
    }
    private val loaded = mutableMapOf<String, DexDetail?>()
    private var remaining = 48L * 1024 * 1024
    private var members = 0

    private fun lookup(owner: String): DexDetail? {
        requireMethod(loaded.size < 64)
        var match: DexDetail? = null
        for (file in others) {
            remaining -= zip.getEntry(file.drop(4)).size
            requireMethod(remaining >= 0)
            zip.inspectDex(file) { dex ->
                dex.classIndex(owner)?.let { index ->
                    requireMethod(match == null)
                    val detail = dex.detail(index)
                    MethodMeter.current.get()?.decoded += 1
                    members += detail.members.size
                    requireMethod(detail.owner.descriptor == owner && members <= 16384)
                    match = detail
                }
            }
        }
        return match
    }

    fun find(symbol: String, localOwner: Boolean): Declaration? {
        val owner = symbol.substringBefore("->")
        if (owner !in loaded) loaded[owner] = lookup(owner)
        val detail = loaded[owner] ?: return null
        syntax(!localOwner, CodeFault.CALL)
        val method = detail.members.singleOrNull { it.method && it.signature == symbol.substringAfter("->") }
            ?: invalid(CodeFault.CALL)
        return Declaration(owner, detail.access, method)
    }
}

internal fun ZipFile.methodField(book: EditBook, path: String, key: String, sha: String) = methodCheck {
    requireMethod(!binaryXml(part("AndroidManifest.xml")).manifest().split)
    val text = inspectDex(path) { dex ->
        val leaf = dex.readEditable(setOf(key), peers = PeerMethods(this, path)).getValue(key)
        book.latest(path, key)?.text ?: leaf.text
    }
    FieldInfo(Draft(book.scope, 0, 0, book.head, path, sha, text, text, key), emptyList())
}

/** Rebuild a single DEX. Preserve declarations, parameters and annotations, replace only code. */
private fun <T> serialize(
    dex: RewriteDex, folder: File?, replacements: Map<String, MethodImplementation> = emptyMap(),
    consume: (InputStream, Long) -> T,
): T {
    MethodBudget.reserve(dex.length)
    val found = mutableSetOf<String>()
    val targets = replacements.keys.map { it.removePrefix("dex:").substringBefore("->") }.toSet()
    val source = if (replacements.isEmpty()) dex else DexRewriter(object : RewriterModule() {
        override fun getClassDefRewriter(rewriters: Rewriters): Rewriter<ClassDef> {
            val rewrite = super.getClassDefRewriter(rewriters)
            return Rewriter { cls -> if (cls.type in targets) rewrite.rewrite(cls) else cls }
        }

        override fun getMethodRewriter(rewriters: Rewriters) = Rewriter<Method> { method ->
            val key = method.key()
            val body = replacements[key] ?: return@Rewriter method
            found.add(key)
            object : Method by method {
                override fun getImplementation() = body
            }
        }
    }).dexFileRewriter.rewrite(dex)
    if (folder != null) {
        val file = File.createTempFile("dex-write-", ".tmp", folder)
        try {
            val store = LimitedDexStore(file)
            try { writeSpooling(store, source, folder) } finally { store.close() }
            requireMethod(found == replacements.keys && file.length() in 112L..MAX_METHOD_DEX.toLong())
            MethodMeter.current.get()?.written += file.length()
            return file.inputStream().use { consume(it, file.length()) }
        } finally {
            file.delete()
        }
    }
    val store = object : MemoryDataStore() {
        override fun getNewBufferSize(current: Int, minSize: Int): Int {
            requireMethod(minSize <= MAX_METHOD_DEX)
            return super.getNewBufferSize(current, minSize).coerceAtMost(MAX_METHOD_DEX)
        }
    }
    DexPool.writeTo(store, source)
    requireMethod(found == replacements.keys && store.size <= MAX_METHOD_DEX)
    MethodMeter.current.get()?.written += store.size
    return store.data.inputStream().use { consume(it, store.size.toLong()) }
}

private fun ZipFile.scratch(size: Int) = if (size > MEMORY_DEX) File(name).absoluteFile.parentFile else null

private data class Planned(val body: MethodPlan, val flags: Int)

private fun plans(
    data: ByteArray, fields: List<Draft>, peers: PeerMethods, priors: Map<String, String?> = emptyMap(),
): Map<String, Planned> {
    val keys = fields.map { it.field }.toSet()
    requireMethod(fields.size == keys.size && fields.all { it.isMethod && it.path == fields.first().path })
    val baseline = readMethods(data, keys, peers = peers)
    return fields.associate { draft ->
        val leaf = baseline.getValue(draft.field)
        val plan = leaf.assemble(draft.text)
        if (draft.field in priors) {
            checkEdit(draft.before == (priors[draft.field] ?: leaf.text))
            checkEdit(plan.text != leaf.assemble(draft.before).text, EditIssue.UNCHANGED)
        }
        draft.field to Planned(plan, leaf.flags)
    }
}

private fun rewrite(data: ByteArray, plan: Map<String, Planned>, folder: File?): ByteArray =
    serialize(RewriteDex(data), folder, plan.mapValues { it.value.body.code }) { stream, length ->
        ByteArray(length.toInt()).also { DataInputStream(stream).readFully(it) }
    }

internal fun ZipFile.writeMethods(path: String, fields: List<Draft>) = poolCheck {
    val old = methodBytes(path)
    rewrite(old, plans(old, fields, PeerMethods(this, path)), scratch(old.size))
}

private data class Baseline(
    val normalized: String, val original: String, val restore: Map<String, MethodImplementation>,
)

private fun normalized(dex: RewriteDex, folder: File?, replacements: Map<String, MethodImplementation> = emptyMap()) =
    serialize(dex, folder, replacements) { input, length -> input.hashTo(expected = length) }

// Retain only detached, selected implementations. A dex-backed method would pin the entire input.
private fun baseline(old: ByteArray, expected: Map<String, Planned>, folder: File?): Baseline {
    val source = RewriteDex(old)
    val restore = mutableMapOf<String, MethodImplementation>()
    val targets = expected.keys.map { it.removePrefix("dex:").substringBefore("->") }.toSet()
    for (owner in source.classes) if (owner.type in targets) for (method in owner.methods) {
        val key = method.key()
        if (key !in expected) continue
        val body = requireNotNull(method.implementation)
        requireMethod(body.debugItems.asSequence().take(4097).count() <= 4096)
        requireMethod(restore.put(key, requireNotNull(ImmutableMethodImplementation.of(body))) == null)
    }
    requireMethod(restore.keys == expected.keys)
    return Baseline(normalized(source, folder), digest(old), restore)
}

private data class Expected(
    val magic: ByteArray, val plans: Map<String, Planned>, val baseline: Baseline?,
) {
    fun checkTargets(actual: ByteArray, peers: PeerMethods) {
        requireMethod(magic.contentEquals(actual.copyOfRange(0, 8)))
        val observed = readMethods(actual, plans.keys, rewritten = true, peers = peers)
        for ((key, plan) in plans) {
            val leaf = observed.getValue(key)
            requireMethod(leaf.text == plan.body.text && leaf.flags == plan.flags)
        }
    }
}

private fun Baseline.checkGraph(actual: ByteArray, folder: File?): Boolean {
    val result = RewriteDex(actual)
    // Restoring original bodies must recover the entire graph, including unselected code and annotations.
    requireMethod(normalized(result, folder, restore) == normalized)
    val hash = digest(actual)
    requireMethod(normalized(result, folder) == hash)
    return hash != original
}

private fun ZipFile.expected(path: String, fields: List<Draft>, folder: File?): Expected {
    val old = methodBytes(path)
    val plan = plans(old, fields, PeerMethods(this, path))
    return Expected(old.copyOf(8), plan, baseline(old, plan, folder))
}

internal fun verifyMethods(source: ZipFile, output: ZipFile, path: String, fields: List<Draft>) =
    poolCheck(EditIssue.CANDIDATE) {
        val folder = source.scratch(maxOf(source.getEntry(path.drop(4)).size, output.getEntry(path.drop(4)).size).toInt())
        val expected = source.expected(path, fields, folder)
        val actual = output.methodBytes(path)
        expected.checkTargets(actual, PeerMethods(output, path))
        requireNotNull(expected.baseline).checkGraph(actual, folder)
    }

private fun ZipFile.dryRun(path: String, fields: List<Draft>, priors: Map<String, String?>): Pair<Expected, ByteArray> {
    val old = methodBytes(path)
    val plan = plans(old, fields, PeerMethods(this, path), priors)
    val folder = scratch(old.size)
    // For large files preflight reopens the rewritten targets. Full graph checks run on every
    // independent candidate read, including before and after signing.
    val before = if (folder == null) baseline(old, plan, null) else null
    return Expected(old.copyOf(8), plan, before) to rewrite(old, plan, folder)
}

internal fun ZipFile.validateMethods(path: String, next: List<Draft>, priors: Map<String, String?>) = poolCheck {
    requireMethod(!binaryXml(part("AndroidManifest.xml")).manifest().split)
    val fields = next.filter { it.path == path }
    requireMethod(fields.map { it.field }.containsAll(priors.keys))
    val (expected, actual) = dryRun(path, fields, priors)
    expected.checkTargets(actual, PeerMethods(this, path))
    expected.baseline?.checkGraph(actual, scratch(actual.size))
    Unit
}
