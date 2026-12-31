package io.github.kniv001.apkworkbench.data

import android.content.Context
import android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Process
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.system.Os
import android.system.OsConstants
import java.io.FileInputStream
import io.github.kniv001.apkworkbench.core.apk.ApkHandle
import io.github.kniv001.apkworkbench.core.workspace.Problem
import io.github.kniv001.apkworkbench.core.workspace.WorkspaceException
import java.io.IOException

internal const val APK_KEY = "apk:"

internal class ApkOpenFailure(val title: String, val failure: WorkspaceException) : Exception(failure)

internal class ApkDocument(private val context: Context, private val uri: Uri) {
    private val resolver = context.contentResolver

    fun readable() = context.checkUriPermission(
        uri, Process.myPid(), Process.myUid(), FLAG_GRANT_READ_URI_PERMISSION,
    ) == PackageManager.PERMISSION_GRANTED

    fun name(): String = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    }?.filterNot { it.isISOControl() }?.take(180)?.takeIf { it.isNotBlank() } ?: "APK"

    fun open(): ApkHandle {
        if (!readable()) {
            throw WorkspaceException(Problem.REVOKED)
        }
        val fd = resolver.openFileDescriptor(uri, "r") ?: throw WorkspaceException(Problem.UNAVAILABLE)
        val input = ParcelFileDescriptor.AutoCloseInputStream(fd)
        try {
            val stat = Os.fstat(fd.fileDescriptor)
            if (fd.statSize < 0L) throw WorkspaceException(Problem.NOT_SEEKABLE)
            try {
                input.channel.position(0)
            } catch (error: IOException) {
                throw WorkspaceException(Problem.NOT_SEEKABLE, error)
            }
            return stampedHandle(input, stat)
        } catch (error: Exception) {
            input.close()
            throw error
        }
    }
}

/** A descriptor without sub-second change times cannot attest a prior read. */
internal fun stampedHandle(input: FileInputStream, stat: android.system.StructStat = Os.fstat(input.fd)): ApkHandle {
    val stamp = "${stat.st_dev}:${stat.st_ino}:${stat.st_mtime}:${stat.st_ctime}"
    val precision = if (Build.VERSION.SDK_INT >= 27) {
        ":${stat.st_mtim.tv_nsec}:${stat.st_ctim.tv_nsec}"
    } else ""
    val precise = Build.VERSION.SDK_INT >= 27 && OsConstants.S_ISREG(stat.st_mode) &&
        stat.st_ino != 0L && stat.st_ctim.tv_nsec != 0L && stat.st_mtim.tv_nsec != 0L
    return ApkHandle(input, stamp + precision, precise)
}
