package io.github.kniv001.apkworkbench.core.dex

import io.github.kniv001.apkworkbench.core.workspace.*

internal enum class UsageKind { CALL, READ, WRITE }

/** The program counter is in 16-bit code units from the first instruction in the original method. */
internal data class DexSite(val pc: Int, val kind: UsageKind) {
    val offset get() = "+0x" + pc.toString(16)
}

internal class SmaliMarker(val site: DexSite) {
    var line = -1
}

internal data class DexUsage(val address: DexAddress, val caller: String, val opcode: String)
internal data class UsageCursor(val file: Int = 0, val owner: Int = 0, val method: Int = 0, val pc: Int = 0) {
    val token get() = "$file:$owner:$method:$pc"

    companion object {
        fun parse(value: String): UsageCursor? {
            if (value.length !in 7..32) return null
            val parts = value.split(':').map { it.toIntOrNull() ?: return null }
            if (parts.size != 4 || parts.any { it !in 0..65535 }) return null
            return UsageCursor(parts[0], parts[1], parts[2], parts[3]).takeIf { it.token == value && it.pc < SMALI_UNITS }
        }
    }
}

internal data class UsagePage(val hits: List<DexUsage>, val next: UsageCursor?, val skipped: Int, val scanned: Int)

internal fun usageKind(opcode: Int) = when (opcode) {
    in 0x6e..0x72, in 0x74..0x78, 0xfa, 0xfb -> UsageKind.CALL
    in 0x52..0x58, in 0x60..0x66 -> UsageKind.READ
    in 0x59..0x5f, in 0x67..0x6d -> UsageKind.WRITE
    else -> null
}

/** Walk real instruction boundaries without rendering names, strings or the whole method.
 * Replay from zero on resume so an arbitrary cursor cannot turn data or operands into opcodes.
 */
internal fun DexBody.uses(
    version: String, target: DexMemberId, from: Int, limit: Int, cancelled: () -> Boolean,
): List<Pair<DexSite, String>> {
    val result = mutableListOf<Pair<DexSite, String>>()
    walkUses(version, cancelled, target) { site, _, opcode ->
        if (site.pc >= from && result.size < limit) result += site to opcode
    }
    return result
}

internal fun DexBody.walkUses(
    version: String, cancelled: () -> Boolean, target: DexMemberId? = null,
    use: (DexSite, DexMemberId, String) -> Unit,
) {
    val ops = opcodeTable(version)
    val payloads = mutableMapOf<Int, Int>()
    val expected = mutableMapOf<Int, Int>()
    var pc = 0
    var instructions = 0
    while (pc < words.size) {
        if (instructions++ % 64 == 0 && cancelled()) throw WorkspaceException(Problem.CANCELLED)
        val raw = words[pc]
        val id = raw and 255
        if (id == 0 && raw != 0) {
            dexCheck(pc % 2 == 0)
            payloads[pc] = raw
            pc += payloadWidth(words, pc)
            continue
        }
        val op = ops.getOpcodeByValue(id) ?: throw DexFailure(DexProblem.INVALID)
        val width = op.format.size / 2
        dexCheck(!op.odexOnly() && width > 0 && width <= words.size - pc)
        if (id == 0x26 || id == 0x2b || id == 0x2c) {
            val offset = words[pc + 1] or (words[pc + 2] shl 16)
            val dest = pc.toLong() + offset
            dexCheck(dest in 0L until units.toLong())
            val tag = when (id) { 0x2b -> 0x100; 0x2c -> 0x200; else -> 0x300 }
            dexCheck(expected.put(dest.toInt(), tag) == null)
        }
        val kind = usageKind(id)
        if (kind != null && (target == null ||
                (kind == UsageKind.CALL) == target.method && words[pc + 1] == target.index)) {
            use(DexSite(pc, kind), DexMemberId(kind == UsageKind.CALL, words[pc + 1]), Mnemonics.of(op))
        }
        pc += width
    }
    dexCheck(pc == units && payloads == expected)
}

/** Search is scoped to a verified declaration and one immutable workspace. No app-wide index. */
internal class DexUsages(
    private val catalog: DexCatalog, entry: Entry, id: DexMemberId, cancelled: () -> Boolean = { false },
) {
    val resolution = catalog.resolve(entry, id, cancelled)
    private val symbol = resolution.symbol
    private val files = catalog.files
    private val ws = catalog.ws

    init {
        // A local table entry alone does not prove a declaration in this file.
        dexCheck(resolution.matches.any { it.entry == entry && it.member == id })
    }

    fun page(
        start: UsageCursor, limit: Int = 24, cancelled: () -> Boolean = { false },
    ): UsagePage {
        dexCheck(resolution.unique != null && start.file in files.indices && limit in 1..48)
        dexCheck(start.owner >= 0 && start.method in 0..8191 && start.pc in 0 until SMALI_UNITS)
        ws.verifySnapshot(cancelled)
        val entry = files[start.file]
        val nextFile = if (start.file < files.lastIndex) UsageCursor(start.file + 1) else null
        val hits = mutableListOf<DexUsage>()
        var skipped = 0
        var scanned = 0
        var units = 0
        fun finish(next: UsageCursor?): UsagePage {
            ws.verifySnapshot(cancelled)
            return UsagePage(hits, next, skipped, scanned)
        }
        fun reader() = DexReader(ws, entry, cancelled)
        try {
            val dex = try { reader() } catch (_: DexFailure) {
                skipped++
                return finish(nextFile)
            }
            val count = dex.header.classes
            dexCheck(start.owner < count || (count == 0 && start.owner == 0))
            val local = try { dex.localId(symbol) } catch (_: DexFailure) {
                skipped++
                return finish(nextFile)
            }
            if (local == null || count == 0) return finish(nextFile)
            val needle = DexMemberId(symbol.method, local)
            var classes = dex
            var code = dex
            for (owner in start.owner until count) {
                if (cancelled()) throw WorkspaceException(Problem.CANCELLED)
                if (owner - start.owner >= 32 || scanned >= 128 || units >= 65536)
                    return finish(UsageCursor(start.file, owner))
                val members = try {
                    try { classes.codeRefs(owner) } catch (e: DexFailure) {
                        if (e.reason != DexProblem.LIMIT) throw e
                        classes = reader()
                        classes.codeRefs(owner)
                    }
                } catch (_: DexFailure) {
                    skipped++
                    continue
                }
                val first = if (owner == start.owner) start.method else 0
                dexCheck(first == 0 || first < members.size)
                for (ordinal in first until members.size) {
                    if (scanned >= 128 || units >= 65536)
                        return finish(UsageCursor(start.file, owner, ordinal))
                    val member = members[ordinal]
                    val from = if (owner == start.owner && ordinal == first) start.pc else 0
                    scanned++
                    try {
                        val body = try { code.usageBody(member) } catch (e: DexFailure) {
                            if (e.reason != DexProblem.LIMIT) throw e
                            code = reader()
                            code.usageBody(member)
                        }
                        units += body.units
                        val sites = body.uses(dex.header.version, needle, from, limit - hits.size + 1, cancelled)
                        if (sites.isEmpty()) continue
                        val caller = reader().methodSymbol(member.index)
                        for ((site, opcode) in sites) {
                            if (hits.size >= limit) return finish(UsageCursor(start.file, owner, ordinal, site.pc))
                            val address = DexAddress(entry, owner, DexMemberId(true, member.index), site)
                            hits += DexUsage(address, caller, opcode)
                        }
                    } catch (_: DexFailure) {
                        skipped++
                    }
                }
            }
        } catch (e: WorkspaceException) {
            if (!catalog.unavailable(e)) throw e
            skipped++
        }
        return finish(nextFile)
    }
}
