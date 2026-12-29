package io.github.kniv001.apkworkbench.data

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.IOException
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import io.github.kniv001.apkworkbench.core.workspace.Child
import io.github.kniv001.apkworkbench.core.workspace.Problem
import io.github.kniv001.apkworkbench.core.workspace.ReadSource
import io.github.kniv001.apkworkbench.core.workspace.WorkspaceException
import java.io.InputStream

/** Never turn a DocumentsProvider ID into a filesystem path. */
internal class TreeSource(
    private val resolver: ContentResolver,
    private val tree: Uri,
) : ReadSource {
    override val key = tree.toString()
    private val rootId = DocumentsContract.getTreeDocumentId(tree)

    override fun checkAccess() {
        if (resolver.persistedUriPermissions.none { it.uri == tree && it.isReadPermission }) {
            throw WorkspaceException(Problem.REVOKED)
        }
    }

    fun title(): String {
        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, rootId)
        resolver.query(uri, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) return cursor.getString(0) ?: rootId
        }
        throw WorkspaceException(Problem.UNAVAILABLE)
    }

    override fun children(parent: String?, visit: (Child) -> Unit) {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent ?: rootId)
        val columns = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED,
        )
        val cursor = resolver.query(uri, columns, null, null, null)
            ?: throw WorkspaceException(Problem.UNAVAILABLE)
        cursor.use {
            if (it.extras.getBoolean(DocumentsContract.EXTRA_LOADING) ||
                it.extras.containsKey(DocumentsContract.EXTRA_ERROR)
            ) throw WorkspaceException(Problem.UNAVAILABLE)
            while (it.moveToNext()) {
                val id = it.getString(0) ?: throw WorkspaceException(Problem.UNSAFE)
                val name = it.getString(1) ?: throw WorkspaceException(Problem.UNSAFE)
                val directory = it.getString(2) == Document.MIME_TYPE_DIR
                val size = if (it.isNull(3)) null else it.getLong(3)
                val version = if (it.isNull(4)) null else it.getLong(4).toString()
                visit(Child(name, id, directory, size?.takeIf { n -> n >= 0 }, version))
            }
        }
    }

    override fun openAt(child: Child, offset: Long): InputStream {
        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, child.key)
        val fd = resolver.openFileDescriptor(uri, "r") ?: throw WorkspaceException(Problem.UNAVAILABLE)
        val input = ParcelFileDescriptor.AutoCloseInputStream(fd)
        try {
            val length = fd.statSize
            if (length >= 0 && length != child.size) throw WorkspaceException(Problem.CHANGED)
            // Do not skip through a provider pipe or copy an entire cloud file.
            input.channel.position(offset)
            return input
        } catch (e: Exception) {
            input.close()
            if (e is IOException) throw WorkspaceException(Problem.NOT_SEEKABLE, e)
            throw e
        }
    }

    override fun stream(child: Child): InputStream {
        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, child.key)
        return resolver.openInputStream(uri) ?: throw WorkspaceException(Problem.UNAVAILABLE)
    }
}
