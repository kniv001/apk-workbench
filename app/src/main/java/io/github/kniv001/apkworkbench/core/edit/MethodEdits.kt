package io.github.kniv001.apkworkbench.core.edit

import com.android.tools.smali.dexlib2.iface.*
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
            try { DexPool.writeTo(store, source) } finally { store.close() }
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

private fun plans(
    data: ByteArray, fields: List<Draft>, peers: PeerMethods, selected: Draft? = null, prior: String? = null,
): Map<String, MethodPlan> {
    val keys = fields.map { it.field }.toSet()
    requireMethod(fields.size == keys.size && fields.all { it.isMethod && it.path == fields.first().path })
    val baseline = readMethods(data, keys, peers = peers)
    return fields.associate { draft ->
        val leaf = baseline.getValue(draft.field)
        val plan = leaf.assemble(draft.text)
        if (draft == selected) {
            checkEdit(draft.before == (prior ?: leaf.text))
            checkEdit(plan.text != leaf.assemble(draft.before).text, EditIssue.UNCHANGED)
        }
        draft.field to plan
    }
}

private fun rewrite(data: ByteArray, plan: Map<String, MethodPlan>, folder: File?): ByteArray =
    serialize(RewriteDex(data), folder, plan.mapValues { it.value.code }) { stream, length ->
        ByteArray(length.toInt()).also { DataInputStream(stream).readFully(it) }
    }

internal fun ZipFile.writeMethods(path: String, fields: List<Draft>) = poolCheck {
    val old = methodBytes(path)
    rewrite(old, plans(old, fields, PeerMethods(this, path)), scratch(old.size))
}

private fun compareMethods(
    old: ByteArray, actual: ByteArray, expected: Map<String, MethodPlan>, actualPeers: PeerMethods, folder: File?,
) {
    val observed = readMethods(actual, expected.keys, rewritten = true, peers = actualPeers)
    requireMethod(observed.all { (key, leaf) -> leaf.text == expected.getValue(key).text })
    requireMethod(old.copyOfRange(0, 8).contentEquals(actual.copyOfRange(0, 8)))

    // Normalize both graphs with the original target bodies. Pool indices and code offsets can
    // move, but all other methods (including branches, handlers and debug items) must survive.
    val source = RewriteDex(old)
    val result = RewriteDex(actual)
    val restore = mutableMapOf<String, MethodImplementation>()
    val targets = expected.keys.map { it.removePrefix("dex:").substringBefore("->") }.toSet()
    for (owner in source.classes) if (owner.type in targets) for (method in owner.methods) {
        val key = method.key()
        if (key !in expected) continue
        requireMethod(restore.put(key, requireNotNull(method.implementation)) == null)
        requireMethod(method.accessFlags == observed.getValue(key).flags)
    }
    requireMethod(restore.keys == expected.keys)
    // Digest each canonical stream separately. No second pair of normalized DEX arrays is retained.
    fun normalized(dex: RewriteDex, replacements: Map<String, MethodImplementation> = emptyMap()) =
        serialize(dex, folder, replacements) { input, length -> input.hashTo(expected = length) }
    requireMethod(normalized(result, restore) == normalized(source))
    // Reject hidden or unreferenced additions, noncanonical encodings and trailing bytes.
    requireMethod(normalized(result) == digest(actual))
}

internal fun verifyMethods(source: ZipFile, output: ZipFile, path: String, fields: List<Draft>) =
    poolCheck(EditIssue.CANDIDATE) {
        val old = source.methodBytes(path)
        val actual = output.methodBytes(path)
        val expected = plans(old, fields, PeerMethods(source, path))
        compareMethods(old, actual, expected, PeerMethods(output, path), source.scratch(maxOf(old.size, actual.size)))
        !actual.contentEquals(old)
    }

internal fun ZipFile.validateMethod(draft: Draft, next: List<Draft>, prior: String?) = poolCheck {
    requireMethod(!binaryXml(part("AndroidManifest.xml")).manifest().split)
    val old = methodBytes(draft.path)
    val fields = next.filter { it.path == draft.path }
    requireMethod(draft in fields)
    val plan = plans(old, fields, PeerMethods(this, draft.path), draft, prior)
    val folder = scratch(old.size)
    compareMethods(old, rewrite(old, plan, folder), plan, PeerMethods(this, draft.path), folder)
}
