package io.github.kniv001.apkworkbench.ai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

internal enum class WorkspaceAccess { INDEX, FILES }

// Rotate the grant whenever the user changes scope, model, or account.
internal data class WorkspaceGrant(val access: WorkspaceAccess, val id: String = java.util.UUID.randomUUID().toString())

/** Display cache only. Sending still calls GoCatalog.check with a live catalog and usage. */
internal data class ModelCatalog(val models: List<GoModel>, val fetchedAt: Long) {
    fun fresh(now: Long) = now - fetchedAt in 0 until 5 * 60_000L
}

/** Never make the credential part of Compose state, log output or the session database. */
internal class GoAccount(
    val token: String,
    val training: Boolean,
    val choices: Map<String, GoModel>,
    val grants: Map<String, WorkspaceGrant> = emptyMap(),
    val catalog: ModelCatalog? = null,
) {
    init {
        require(validToken(token))
        require(choices.keys.containsAll(grants.keys))
        require(training || choices.values.none { it.training })
    }

    fun updated(
        training: Boolean = this.training,
        choices: Map<String, GoModel> = this.choices,
        grants: Map<String, WorkspaceGrant> = this.grants,
        catalog: ModelCatalog? = this.catalog,
    ) = GoAccount(token, training, choices, grants, catalog)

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
    val grants: Map<String, WorkspaceGrant> = emptyMap(),
    val catalog: ModelCatalog? = null,
    val refreshFailed: Boolean = false,
)

/** Shared key and model filters, explicit selection per project. All store access is serialized. */
internal class GoProvider(
    private val store: GoAccountStore,
    private val transport: GoTransport = GoHttps,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    @Volatile private var credentialVersion = 0L
    private var refreshingVersion: Long? = null
    private val current = MutableStateFlow(GoOptions())
    val options = current.asStateFlow()

    private fun publish(account: GoAccount?) {
        current.value = if (account == null) GoOptions() else GoOptions(
            configured = true, training = account.training, choices = account.choices, grants = account.grants,
            catalog = account.catalog?.let {
                if (account.training) it else it.copy(models = it.models.filterNot(GoModel::training))
            },
        )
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
                val choices = old.choices.filterValues { training || !it.training }
                old.updated(training, choices, old.grants.filterKeys { it in choices })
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

    /** One request per credential version, independent of the lifetime of a picker popup. */
    suspend fun refreshCatalog() = withContext(Dispatchers.IO) {
        val version = synchronized(this@GoProvider) {
            val state = current.value
            if (!state.configured || state.catalog?.fresh(clock()) == true ||
                refreshingVersion == credentialVersion
            ) return@withContext
            refreshingVersion = credentialVersion
            if (state.refreshFailed) current.value = state.copy(refreshFailed = false)
            credentialVersion
        }
        try {
            val token = synchronized(this@GoProvider) {
                if (version != credentialVersion) return@withContext
                requireNotNull(store.read()).token
            }
            val models = GoCatalog.candidates(transport, token)
            currentCoroutineContext().ensureActive()
            synchronized(this@GoProvider) {
                if (version != credentialVersion) return@withContext
                // Never write back a choice or project grant captured before the network call.
                val latest = store.read() ?: return@withContext
                if (latest.token == token) persist(latest.updated(catalog = ModelCatalog(models, clock())))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            synchronized(this@GoProvider) {
                if (version == credentialVersion) current.value = current.value.copy(refreshFailed = true)
            }
        } finally {
            synchronized(this@GoProvider) {
                if (refreshingVersion == version) refreshingVersion = null
            }
        }
    }

    @Synchronized
    fun select(project: String, model: GoModel?) {
        if (model == null && project !in current.value.choices) return
        val old = requireNotNull(store.read())
        val next = if (model == null) old.choices - project else old.choices + (project to model)
        if (next != old.choices) persist(old.updated(choices = next, grants = old.grants - project))
    }

    @Synchronized
    fun setAccess(project: String, selected: GoModel, access: WorkspaceAccess?) {
        val old = store.read() ?: throw GoDenied()
        if (old.choices[project] != selected) throw GoDenied()
        if (access == old.grants[project]?.access) return
        val grants = if (access == null) old.grants - project else old.grants + (project to WorkspaceGrant(access))
        persist(old.updated(grants = grants))
    }

    @Synchronized
    fun reply(project: String, selected: GoModel, grant: WorkspaceGrant? = null): GoReply {
        val account = store.read() ?: throw GoDenied()
        if (account.choices[project] != selected || account.grants[project] != grant) throw GoDenied()
        val version = credentialVersion
        return GoReply(selected, account.token, transport, account.training) {
            val live = current.value
            version == credentialVersion && live.choices[project] == selected && live.grants[project] == grant
        }
    }
}
