package io.github.kniv001.apkworkbench.data

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.core.net.toUri
import io.github.kniv001.apkworkbench.core.edit.*
import io.github.kniv001.apkworkbench.core.resources.binaryXml
import io.github.kniv001.apkworkbench.core.resources.manifest
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.zip.ZipFile

internal data class ExportReview(
    val scope: EditScope, val head: Head, val reviewed: VerifiedApk, val packageName: String, val certificate: String,
)
internal data class ExportReceipt(val name: String, val review: ExportReview, val signed: VerifiedApk)

/** The picker grants a directory. Only a new document created by this operation may be written or removed. */
internal interface ExportDocument {
    val name: String
    fun write(): OutputStream
    fun read(): InputStream
    fun discard()
}

internal fun createExport(resolver: ContentResolver, tree: Uri, source: String, name: String): ExportDocument {
    val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
    val file = requireNotNull(DocumentsContract.createDocument(resolver, parent, "application/vnd.android.package-archive", name))
    val original = source.removePrefix(APK_KEY).toUri()
    require(file != original && file != parent && file.authority == tree.authority)
    if (file.authority == original.authority) {
        require(DocumentsContract.getDocumentId(file) != DocumentsContract.getDocumentId(original))
    }
    val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
    val actual = requireNotNull(resolver.query(file, columns, null, null, null)).use {
        require(it.moveToFirst() && (it.isNull(1) || it.getLong(1) == 0L))
        it.getString(0) ?: name
    }
    return object : ExportDocument {
        override val name = actual
        override fun write() = requireNotNull(resolver.openOutputStream(file, "w"))
        override fun read() = requireNotNull(resolver.openInputStream(file))
        override fun discard() { DocumentsContract.deleteDocument(resolver, file) }
    }
}

internal class ApkExport(
    private val editor: Editing, private val directory: File, private val signer: ProjectSigner,
) {
    private fun current(scope: EditScope, head: Head, reviewed: VerifiedApk): File {
        val book = editor.load()
        checkEdit(book.scope == scope && book.head == head && book.compiled.isNotEmpty())
        val cached = directory.resolve(scope.binding + ".apk")
        checkEdit(cached.isFile && cached.length() == reviewed.bytes &&
            cached.inputStream().use { it.hashTo(expected = reviewed.bytes) } == reviewed.sha256, EditIssue.CANDIDATE)
        return cached
    }

    fun review(book: EditBook, reviewed: VerifiedApk): ExportReview {
        val input = current(book.scope, book.head, reviewed)
        val manifest = ZipFile(input).use { binaryXml(it.part("AndroidManifest.xml")).manifest() }
        checkEdit(!manifest.split && manifest.packageName.length in 1..255 &&
            manifest.packageName.matches(Regex("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+")), EditIssue.FORMAT)
        return ExportReview(book.scope, book.head, reviewed, manifest.packageName, signer.certificate())
    }

    fun export(review: ExportReview, create: (String) -> ExportDocument): ExportReceipt {
        val input = current(review.scope, review.head, review.reviewed)
        val book = editor.load()
        checkEdit(book.head == review.head && book.scope == review.scope)
        val signed = File.createTempFile("sign-", ".tmp", directory)
        try {
            val verified = editor.resources.verifySigned(book, input, signed, review.reviewed) {
                signer.sign(input, signed, review.certificate)
                verifySignature(signed, review.certificate)
            }
            checkEdit(editor.load().head == review.head)
            val name = review.packageName.take(100) + "-v" + review.head.version + "-" +
                UUID.randomUUID().toString().take(8) + ".apk"
            return publish(signed, review, verified, { create(name) }) {
                checkEdit(editor.load().head == review.head)
                editor.resources.checkSource(book.compiled.first().origin)
            }
        } finally {
            signed.delete()
        }
    }
}

/** Reopen the selected document itself. A successful stream close alone is insufficient. */
internal fun publish(
    file: File, review: ExportReview, verified: VerifiedApk, create: () -> ExportDocument, stillCurrent: () -> Unit,
): ExportReceipt {
    var pending: ExportDocument? = null
    try {
        val document = create()
        pending = document
        document.write().use { output ->
            file.inputStream().use { input -> require(input.hashTo(output, verified.bytes) == verified.sha256) }
        }
        document.read().use { require(it.hashTo(expected = verified.bytes) == verified.sha256) }
        stillCurrent()
        return ExportReceipt(document.name, review, verified)
    } catch (e: Exception) {
        runCatching { pending?.discard() }
        if (e is EditFailure && e.issue in setOf(EditIssue.STALE, EditIssue.SOURCE)) throw e
        throw EditFailure(EditIssue.EXPORT).apply { initCause(e) }
    }
}
