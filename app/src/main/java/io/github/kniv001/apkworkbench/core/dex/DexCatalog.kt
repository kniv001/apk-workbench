package io.github.kniv001.apkworkbench.core.dex

import io.github.kniv001.apkworkbench.core.workspace.*

/** A member number is local to one DEX and one ID table. */
internal data class DexMemberId(val method: Boolean, val index: Int) {
    val table get() = if (method) DexIndex.METHOD else DexIndex.FIELD
}

internal data class DexSymbol(val method: Boolean, val owner: String, val signature: String) {
    val text get() = "$owner->$signature"

    companion object {
        fun parse(method: Boolean, value: String): DexSymbol? {
            val split = value.indexOf(";->")
            if (!value.startsWith('L') || split !in 2..2047 || value.any { it.isISOControl() }) return null
            val signature = value.substring(split + 3)
            if (signature.length > 12288) return null
            if (method) {
                val left = signature.indexOf('(')
                if (left <= 0 || signature.indexOf(')') !in left + 1 until signature.lastIndex) return null
            } else if (signature.indexOf(':') !in 1 until signature.lastIndex) return null
            return DexSymbol(method, value.substring(0, split + 1), signature)
        }

        // Only operands of instructions can become links. String literals and comments stay plain text.
        fun instruction(line: String): DexSymbol? {
            val s = line.trim()
            val op = s.substringBefore(' ').substringBefore('/')
            val method = when (op.substringBefore('-')) {
                "invoke" -> true
                "iget", "iput", "sget", "sput" -> false
                else -> return null
            }
            val operand = s.substringAfter(if (method) "}," else ",", "").trimStart()
            val target = if (method) operand.substringBefore(',') else operand.substringAfterLast(',').trimStart()
            return parse(method, target)
        }
    }
}

internal data class DexAddress(val entry: Entry, val owner: Int, val member: DexMemberId? = null, val site: DexSite? = null)
internal enum class Resolution { FOUND, MISSING, AMBIGUOUS, PARTIAL }
internal data class DexResolution(val symbol: DexSymbol, val matches: List<DexAddress>, val status: Resolution) {
    val unique get() = matches.singleOrNull()?.takeIf { status == Resolution.FOUND }
}

internal data class DexCursor(val file: Int = 0, val offset: Int = 0)
internal data class DexFilePage(val entry: Entry, val batch: DexBatch, val next: DexCursor?, val unavailable: Boolean)

/** Explicit file set from the viewer or the current conversation. Never widens a scoped query. */
internal class DexCatalog(internal val ws: ReadWorkspace, val files: List<Entry>) {
    init {
        val entries = ws.snapshot.entries.toHashSet()
        require(files.distinct().size == files.size && files.all { it in entries && dexPath(it.ref.path) })
    }

    internal fun unavailable(error: WorkspaceException) = error.problem in setOf(
        Problem.APK_ENTRY, Problem.APK_METHOD, Problem.APK_PREFIX, Problem.LIMIT, Problem.RANGE, Problem.NOT_SEEKABLE,
    )

    fun page(table: DexIndex, query: String, cursor: DexCursor, limit: Int = 48,
        cancelled: () -> Boolean = { false }): DexFilePage {
        dexCheck(cursor.file in files.indices && cursor.offset >= 0 && limit in 1..48 && query.length <= 128)
        ws.verifySnapshot(cancelled)
        val entry = files[cursor.file]
        val following = if (cursor.file < files.lastIndex) DexCursor(cursor.file + 1) else null
        val reader = try {
            DexReader(ws, entry, cancelled)
        } catch (_: DexFailure) {
            null
        } catch (e: WorkspaceException) {
            if (!unavailable(e)) throw e
            null
        }
        if (reader != null) {
            val size = table.size(reader.header)
            dexCheck(cursor.offset <= size)
            try {
                val batch = reader.search(table, query, cursor.offset, limit)
                val next = if (batch.next == size) following else cursor.copy(offset = batch.next)
                return DexFilePage(entry, batch, next, false)
            } catch (e: WorkspaceException) {
                if (!unavailable(e)) throw e
            }
        }
        ws.verifySnapshot(cancelled)
        return DexFilePage(entry, DexBatch(emptyList(), 0, 0), following, true)
    }

    fun resolve(entry: Entry, id: DexMemberId, cancelled: () -> Boolean = { false }): DexResolution {
        dexCheck(entry in files)
        val dex = DexReader(ws, entry, cancelled)
        val symbol = DexSymbol.parse(id.method, dex.indexText(id.table, id.index)) ?: throw DexFailure(DexProblem.INVALID)
        dex.verify()
        return resolve(symbol, entry, cancelled)
    }

    /** Match declared members only. Duplicate owners and unreadable peers prevent auto-selection.
     * Follow a single unambiguous superclass chain, never guess virtual dispatch or interface order.
     */
    fun resolve(symbol: DexSymbol, origin: Entry? = null, cancelled: () -> Boolean = { false }): DexResolution {
        dexCheck(origin == null || origin in files)
        ws.verifySnapshot(cancelled)
        // Keep an explicitly selected file in the budget even if it lies beyond the first 32.
        val candidates = if (origin != null && files.size > 32) {
            listOf(origin) + files.asSequence().filterNot { it == origin }.take(31).toList()
        } else files.take(32)
        var descriptor = symbol.owner
        var partial = files.size > 32
        var ambiguous = false
        var probes = 0
        val seen = mutableSetOf<String>()
        val found = mutableListOf<DexAddress>()
        while (true) {
            if (!seen.add(descriptor) || seen.size > 16) { partial = true; break }
            var definitions = 0
            var parent: String? = null
            var interfaces = false
            for (entry in candidates) {
                if (++probes > 64) { partial = true; break }
                try {
                    val dex = DexReader(ws, entry, cancelled)
                    val owner = dex.classIndex(descriptor) ?: continue
                    val def = dex.detail(owner)
                    dexCheck(def.owner.descriptor == descriptor)
                    definitions++
                    parent = def.parent
                    interfaces = def.interfaces.isNotEmpty()
                    for (member in def.members) {
                        if (member.method != symbol.method || member.signature != symbol.signature) continue
                        if (found.size == 32) { partial = true; break }
                        found += DexAddress(entry, owner, DexMemberId(member.method, member.index))
                    }
                } catch (_: DexFailure) {
                    partial = true
                } catch (e: WorkspaceException) {
                    if (!unavailable(e)) throw e
                    partial = true
                }
            }
            if (definitions > 1 || found.size > 1) ambiguous = true
            if (found.isNotEmpty() || partial || ambiguous || definitions == 0 || symbol.signature.startsWith('<')) break
            if (interfaces) { partial = true; break }
            descriptor = parent ?: break
        }
        ws.verifySnapshot(cancelled)
        return DexResolution(symbol, found.take(32), when {
            ambiguous -> Resolution.AMBIGUOUS
            partial -> Resolution.PARTIAL
            found.isEmpty() -> Resolution.MISSING
            else -> Resolution.FOUND
        })
    }
}
