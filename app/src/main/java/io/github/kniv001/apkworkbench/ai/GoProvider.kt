package io.github.kniv001.apkworkbench.ai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/** Never make the credential part of Compose state, log output or the session database. */
internal class GoAccount(val token: String, val training: Boolean, val choices: Map<String, GoModel>) {
    init {
        require(validToken(token))
        require(training || choices.values.none { it.training })
    }

    companion object {
        fun validToken(value: String) = value.length in 8..512 && value.all { it.code in 33..126 }
    }
}

internal interface GoAccountStore {
    fun read(): GoAccount?
    fun write(account: GoAccount)
    fun clear()
}

internal data class GoOptions(
    val configured: Boolean = false,
    val training: Boolean = false,
    val choices: Map<String, GoModel> = emptyMap(),
    val unavailable: Boolean = false,
)

/** Shared key and model filters, explicit selection per project. All store access is serialized. */
internal class GoProvider(
    private val store: GoAccountStore,
    private val transport: GoTransport = GoHttps,
) {
    @Volatile private var credentialVersion = 0L
    private val current = MutableStateFlow(GoOptions())
    val options = current.asStateFlow()

    private fun publish(account: GoAccount?) {
        current.value = if (account == null) GoOptions() else GoOptions(true, account.training, account.choices)
    }

    @Synchronized
    fun restore() {
        try {
            publish(store.read())
        } catch (_: Exception) {
            current.value = GoOptions(unavailable = true)
        }
    }

    private fun persist(account: GoAccount) {
        store.write(account)
        publish(account)
    }

    suspend fun save(token: String, training: Boolean) = withContext(Dispatchers.IO) {
        synchronized(this@GoProvider) {
            // Replacing a credential must not carry project routing into a different account.
            val next = if (token.isNotEmpty()) GoAccount(token, training, emptyMap()) else {
                val old = requireNotNull(store.read())
                GoAccount(old.token, training, old.choices.filterValues { training || !it.training })
            }
            persist(next)
            credentialVersion++
        }
    }

    suspend fun clear() = withContext(Dispatchers.IO) {
        synchronized(this@GoProvider) {
            store.clear()
            credentialVersion++
            publish(null)
        }
    }

    suspend fun available(): List<GoModel> = withContext(Dispatchers.IO) {
        val account = synchronized(this@GoProvider) { store.read() } ?: return@withContext emptyList()
        GoCatalog.candidates(transport, account.token).filter { account.training || !it.training }
    }

    @Synchronized
    fun select(project: String, model: GoModel?) {
        if (model == null && project !in current.value.choices) return
        val old = requireNotNull(store.read())
        val next = if (model == null) old.choices - project else old.choices + (project to model)
        persist(GoAccount(old.token, old.training, next))
    }

    @Synchronized
    fun reply(project: String, selected: GoModel): GoReply {
        val account = store.read() ?: throw GoDenied()
        if (account.choices[project] != selected) throw GoDenied()
        val version = credentialVersion
        return GoReply(selected, account.token, transport, account.training) {
            version == credentialVersion && current.value.choices[project] == selected
        }
    }
}
