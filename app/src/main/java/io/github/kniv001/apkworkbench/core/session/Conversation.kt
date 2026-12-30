package io.github.kniv001.apkworkbench.core.session

import io.github.kniv001.apkworkbench.core.objects.IndexRef
import java.util.UUID

internal const val MAX_INPUT = 4000
internal const val MAX_ANSWER = 16384
internal const val HISTORY_PAGE = 40

internal enum class ReplyState {
    STREAMING, COMPLETE, CANCELLED, INTERRUPTED, FAILED, BLOCKED, STALE, RATE_LIMITED, PROVIDER_FAILED,
    OUTPUT_LIMIT, LOCAL_LIMIT, FILTERED, INCOMPLETE, TIMED_OUT, CONNECTION_FAILED, SERVICE_ERROR,
}

internal data class Turn(
    val prompt: String,
    val revision: String,
    val id: String = UUID.randomUUID().toString(),
    val answer: String = "",
    val status: ReplyState = ReplyState.STREAMING,
    val goModel: String? = null,
    val references: List<IndexRef> = emptyList(),
    val evidence: List<IndexRef> = emptyList(),
    val contextId: String? = null,
)

internal data class SessionInfo(val id: Long, val title: String)

internal data class Conversation(
    val project: String,
    val sessions: List<SessionInfo>,
    val selected: Long,
    val enabled: Boolean,
    val draft: String,
    val turns: List<Turn>,
    val hasOlder: Boolean,
    val references: List<IndexRef> = emptyList(),
) {
    val running: Boolean get() = turns.lastOrNull()?.status == ReplyState.STREAMING
}

/** Only the local session controller gets this port. It is never a model tool. */
internal interface SessionStore : AutoCloseable {
    fun recover(project: String)
    fun load(project: String, limit: Int = HISTORY_PAGE): Conversation
    fun select(project: String, session: Long?)
    fun saveReferences(session: Long, references: List<IndexRef>)
    fun enable(project: String, enabled: Boolean)
    fun saveInput(session: Long, text: String)
    fun begin(session: Long, turn: Turn)
    fun checkpoint(session: Long, turn: Turn): Boolean
    fun forget(project: String)
}
