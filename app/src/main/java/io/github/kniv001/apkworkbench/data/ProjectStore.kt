package io.github.kniv001.apkworkbench.data

import android.content.Context
import android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
import android.net.Uri
import androidx.core.net.toUri
import io.github.kniv001.apkworkbench.R
import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.core.workspace.MemorySource
import io.github.kniv001.apkworkbench.core.workspace.Problem
import io.github.kniv001.apkworkbench.core.workspace.ReadWorkspace
import io.github.kniv001.apkworkbench.core.workspace.WorkspaceException
import org.json.JSONObject

internal const val SAMPLE = "memory:atlas"

/** Persist only the source binding and the last successful revision, never file bytes. */
internal class ProjectStore(private val context: Context) {
    private val catalog = context.getSharedPreferences("projects-v1", Context.MODE_PRIVATE)
    private val resolver = context.contentResolver

    fun recent(): List<Project> = catalog.all.map { (id, encoded) ->
        val record = JSONObject(encoded as String)
        val key = record.getString("source")
        val name = if (key == SAMPLE) context.getString(R.string.sample_name) else record.getString("name")
        record.optLong("opened") to Project(name, key, id, record.getString("revision"))
    }.sortedByDescending { it.first }.map { it.second }

    fun open(key: String, grant: Boolean, cancelled: () -> Boolean): ReadWorkspace.Opened {
        val prior = recent().find { it.sourceKey == key }
        val tree = if (key == SAMPLE) null else key.toUri()
        val alreadyHeld = tree != null && resolver.persistedUriPermissions.any { it.uri == tree && it.isReadPermission }
        var acquired = false
        try {
            val source = if (tree == null) {
                sampleSource()
            } else {
                if (grant && !alreadyHeld) {
                    resolver.takePersistableUriPermission(tree, FLAG_GRANT_READ_URI_PERMISSION)
                    acquired = true
                }
                TreeSource(resolver, tree)
            }
            source.checkAccess()
            val name = if (source is TreeSource) source.title() else context.getString(R.string.sample_name)
            val project = prior?.copy(name = name) ?: Project(name, key)
            val opened = ReadWorkspace.openWithPreview(project, source, cancelled = cancelled)
            if (cancelled()) throw WorkspaceException(Problem.CANCELLED)
            val record = JSONObject().put("source", key).put("name", name)
                .put("revision", opened.workspace.snapshot.id.revision).put("opened", System.currentTimeMillis())
            save(project.id, record.toString())
            acquired = false
            return opened
        } finally {
            if (acquired && tree != null) release(tree)
        }
    }

    fun forget(project: Project) {
        save(project.id, null)
        if (project.sourceKey != SAMPLE) release(project.sourceKey.toUri())
    }

    // SharedPreferences treats a null string as removal. The KTX edit block discards
    // the commit result, which we need before keeping or releasing a durable grant.
    private fun save(id: String, encoded: String?) {
        if (!catalog.edit().putString(id, encoded).commit()) throw WorkspaceException(Problem.STORAGE)
    }

    private fun release(uri: Uri) {
        try {
            resolver.releasePersistableUriPermission(uri, FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
            // The provider may already have revoked this grant.
        }
    }

    private fun sampleSource() = MemorySource(
        SAMPLE,
        mapOf(
            "README.md" to context.getString(R.string.sample_readme).toByteArray(),
            "config/palette.json" to """{"ocean": "#075A60", "mint": "#72E3C4"}""".toByteArray(),
            "notes/locations.csv" to "name,latitude,longitude\nFuzhou,26.08,119.30\nXiamen,24.48,118.09".toByteArray(),
            "tiles/preview.bin" to ByteArray(8200) { (it % 251).toByte() },
        ),
    )
}
