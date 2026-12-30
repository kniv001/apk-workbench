package io.github.kniv001.apkworkbench.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import io.github.kniv001.apkworkbench.ai.GoAccount
import io.github.kniv001.apkworkbench.ai.GoAccountStore
import io.github.kniv001.apkworkbench.ai.GoModel
import io.github.kniv001.apkworkbench.ai.ModelCatalog
import io.github.kniv001.apkworkbench.ai.WorkspaceGrant
import io.github.kniv001.apkworkbench.ai.WorkspaceAccess
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** One encrypted provider account, excluded from backup and separate from conversation storage. */
internal class GoKeyStore(context: Context, private val alias: String = "workbench.go.v1") : GoAccountStore {
    private val file = AtomicFile(File(context.noBackupFilesDir, alias))
    private val store get() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private fun key(create: Boolean): SecretKey {
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        check(create)
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(spec)
            generateKey()
        }
    }

    private fun JSONObject.model() = GoModel(getString("id"), getBoolean("training"), getBoolean("regions"))

    private fun GoModel.json() = JSONObject().put("id", name).put("training", training)
        .put("regions", limitedRegions)

    // Older accounts have no catalog. A malformed optional cache must not discard the account.
    private fun JSONObject.catalog(): ModelCatalog? {
        val saved = optJSONObject("catalog") ?: return null
        return try {
            val models = saved.getJSONArray("models")
            ModelCatalog(List(models.length()) { models.getJSONObject(it).model() }, saved.getLong("at"))
        } catch (_: JSONException) {
            null
        }
    }

    override fun read(): GoAccount? {
        val bytes = try {
            file.openRead().use { it.readBytes() }
        } catch (e: java.io.FileNotFoundException) {
            if (file.baseFile.exists()) throw e
            return null
        }
        require(bytes.size > 28)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(alias.toByteArray())
        val plain = cipher.doFinal(bytes, 12, bytes.size - 12)
        try {
            val json = JSONObject(plain.toString(Charsets.UTF_8))
            val models = json.getJSONObject("models")
            val choices = models.keys().asSequence().associateWith { project ->
                models.getJSONObject(project).model()
            }
            val grants = buildMap {
                for (project in choices.keys) {
                    val row = models.getJSONObject(project)
                    if (!row.has("grant")) continue
                    val access = WorkspaceAccess.valueOf(row.getString("access"))
                    put(project, WorkspaceGrant(access, row.getString("grant")))
                }
            }
            return GoAccount(json.getString("token"), json.getBoolean("training"), choices, grants, json.catalog())
        } finally {
            plain.fill(0)
        }
    }

    override fun write(account: GoAccount) {
        val rows = JSONObject()
        for ((project, model) in account.choices) {
            rows.put(project, model.json().apply {
                account.grants[project]?.let { put("access", it.access.name).put("grant", it.id) }
            })
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(true))
        check(cipher.iv.size == 12)
        cipher.updateAAD(alias.toByteArray())
        val json = JSONObject().put("token", account.token).put("training", account.training).put("models", rows)
        account.catalog?.let { catalog ->
            val models = JSONArray()
            catalog.models.forEach { models.put(it.json()) }
            json.put("catalog", JSONObject().put("at", catalog.fetchedAt).put("models", models))
        }
        val plain = json.toString().toByteArray()
        val sealed = try { cipher.doFinal(plain) } finally { plain.fill(0) }
        val output = file.startWrite()
        try {
            output.write(cipher.iv)
            output.write(sealed)
            file.finishWrite(output)
        } catch (error: Throwable) {
            file.failWrite(output)
            throw error
        }
    }

    override fun clear() {
        store.deleteEntry(alias)
        file.delete()
        check(!file.baseFile.exists())
    }
}
