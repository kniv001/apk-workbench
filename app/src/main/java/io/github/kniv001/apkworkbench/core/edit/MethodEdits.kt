package io.github.kniv001.apkworkbench.core.edit

import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile
import com.android.tools.smali.dexlib2.iface.*
import com.android.tools.smali.dexlib2.rewriter.*
import com.android.tools.smali.dexlib2.writer.io.MemoryDataStore
import com.android.tools.smali.dexlib2.writer.pool.DexPool
import io.github.kniv001.apkworkbench.core.resources.*
import io.github.kniv001.apkworkbench.core.dex.DexDetail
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

private fun Method.key() = methodKey(definingClass, name + parameterTypes.joinToString("", "(", ")") + returnType)

private fun ZipFile.methodBytes(path: String): ByteArray {
    requireMethod(isMethodDex(path) && (getEntry(path.drop(4))?.size ?: 0L) in 112L..MAX_METHOD_DEX.toLong())
    return part(path.drop(4), MAX_METHOD_DEX)
}

/** Bounded, archive-scoped index. Never reuse an original index for a candidate or resolve by DEX order. */
internal class PeerMethods(private val zip: ZipFile, private val path: String) {
    private val location by lazy {
        val files = zip.entries().asSequence().map { "apk/" + it.name }.filter(::isMethodDex).toList()
        requireMethod(files.size in 1..8 && files.toSet() == (1..files.size).map {
            if (it == 1) "apk/classes.dex" else "apk/classes$it.dex"
        }.toSet())
        val found = mutableMapOf<String, Pair<String, Int>>()
        for (other in files) if (other != path) {
            visit(other) { dex ->
                for (i in 0 until dex.header.classes) {
                    val owner = dex.owner(i).descriptor
                    requireMethod(found.size < 8192 && found.put(owner, other to i) == null)
                }
            }
        }
        found
    }
    private val loaded = mutableMapOf<String, DexDetail>()
    private var remaining = 24L * 1024 * 1024

    private fun <T> visit(file: String, read: (io.github.kniv001.apkworkbench.core.dex.DexReader) -> T): T {
        remaining -= zip.getEntry(file.drop(4)).size
        requireMethod(remaining >= 0)
        return withMethodDex(zip.methodBytes(file), read)
    }

    fun find(symbol: String, localOwner: Boolean): Declaration? {
        val owner = symbol.substringBefore("->")
        val (file, index) = location[owner] ?: return null
        syntax(!localOwner, CodeFault.CALL)
        val detail = loaded.getOrPut(owner) {
            requireMethod(loaded.size < 64)
            visit(file) { it.detail(index) }
        }
        requireMethod(detail.owner.descriptor == owner)
        val method = detail.members.singleOrNull { it.method && it.signature == symbol.substringAfter("->") }
            ?: invalid(CodeFault.CALL)
        return Declaration(owner, detail.access, method)
    }
}

internal fun ZipFile.methodField(book: EditBook, path: String, key: String, sha: String) = methodCheck {
    requireMethod(!binaryXml(part("AndroidManifest.xml")).manifest().split)
    val leaf = readMethods(methodBytes(path), setOf(key), peers = PeerMethods(this, path)).getValue(key)
    val text = book.latest(path, key)?.text ?: leaf.text
    FieldInfo(Draft(book.scope, 0, 0, book.head, path, sha, text, text, key), emptyList())
}

/** Rebuild a single DEX. Preserve declarations, parameters and annotations, replace only code. */
private fun serialize(dex: DexFile, replacements: Map<String, MethodImplementation> = emptyMap()): ByteArray {
    val found = mutableSetOf<String>()
    val source = if (replacements.isEmpty()) dex else DexRewriter(object : RewriterModule() {
        override fun getMethodRewriter(rewriters: Rewriters) = Rewriter<Method> { method ->
            val key = method.key()
            val body = replacements[key] ?: return@Rewriter method
            found.add(key)
            object : Method by method {
                override fun getImplementation() = body
            }
        }
    }).dexFileRewriter.rewrite(dex)
    val store = object : MemoryDataStore() {
        override fun getNewBufferSize(current: Int, minSize: Int): Int {
            requireMethod(maxOf(current, minSize) <= MAX_METHOD_DEX)
            return super.getNewBufferSize(current, minSize).coerceAtMost(MAX_METHOD_DEX)
        }
    }
    DexPool.writeTo(store, source)
    requireMethod(found == replacements.keys && store.size <= MAX_METHOD_DEX)
    return store.data
}

private fun plans(data: ByteArray, fields: List<Draft>, peers: PeerMethods): Map<String, MethodPlan> {
    val keys = fields.map { it.field }.toSet()
    requireMethod(fields.size == keys.size && fields.all { it.isMethod && it.path == fields.first().path })
    val baseline = readMethods(data, keys, peers = peers)
    return fields.associate { it.field to baseline.getValue(it.field).assemble(it.text) }
}

private fun rewrite(data: ByteArray, fields: List<Draft>, peers: PeerMethods): ByteArray {
    val plan = plans(data, fields, peers)
    return serialize(DexBackedDexFile(null, data), plan.mapValues { it.value.code })
}

internal fun ZipFile.writeMethods(path: String, fields: List<Draft>) = methodCheck {
    rewrite(methodBytes(path), fields, PeerMethods(this, path))
}

private fun compareMethods(
    old: ByteArray, actual: ByteArray, fields: List<Draft>, originalPeers: PeerMethods, actualPeers: PeerMethods,
) {
    val expected = plans(old, fields, originalPeers)
    val observed = readMethods(actual, expected.keys, rewritten = true, peers = actualPeers)
    requireMethod(observed.all { (key, leaf) -> leaf.text == expected.getValue(key).text })
    requireMethod(old.copyOfRange(0, 8).contentEquals(actual.copyOfRange(0, 8)))

    // Normalize both graphs with the original target bodies. Pool indices and code offsets can
    // move, but all other methods (including branches, handlers and debug items) must survive.
    val source = DexBackedDexFile(null, old)
    val result = DexBackedDexFile(null, actual)
    val restore = mutableMapOf<String, MethodImplementation>()
    for (owner in source.classes) for (method in owner.methods) {
        val key = method.key()
        if (key !in expected) continue
        requireMethod(restore.put(key, requireNotNull(method.implementation)) == null)
        requireMethod(method.accessFlags == observed.getValue(key).flags)
    }
    requireMethod(restore.keys == expected.keys)
    requireMethod(serialize(result, restore).contentEquals(serialize(source)))
    // Reject hidden or unreferenced additions, noncanonical encodings and trailing bytes.
    requireMethod(serialize(result).contentEquals(actual))
}

internal fun verifyMethods(source: ZipFile, output: ZipFile, path: String, fields: List<Draft>) =
    methodCheck(EditIssue.CANDIDATE) {
        val old = source.methodBytes(path)
        val actual = output.methodBytes(path)
        compareMethods(old, actual, fields, PeerMethods(source, path), PeerMethods(output, path))
        !actual.contentEquals(old)
    }

internal fun ZipFile.validateMethod(draft: Draft, next: List<Draft>) = methodCheck {
    val old = methodBytes(draft.path)
    val peers = PeerMethods(this, draft.path)
    val selected = readMethods(old, setOf(draft.field), peers = peers).getValue(draft.field)
    checkEdit(selected.assemble(draft.text).text != selected.assemble(draft.before).text, EditIssue.UNCHANGED)
    val fields = next.filter { it.path == draft.path }
    compareMethods(old, rewrite(old, fields, peers), fields, peers, PeerMethods(this, draft.path))
}
