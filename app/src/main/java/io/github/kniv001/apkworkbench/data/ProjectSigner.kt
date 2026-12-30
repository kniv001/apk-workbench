package io.github.kniv001.apkworkbench.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.core.content.edit
import com.android.apksig.ApkSigner
import com.android.apksig.KeyConfig
import com.android.apksig.ApkVerifier
import io.github.kniv001.apkworkbench.core.edit.*
import java.io.File
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Date
import javax.security.auth.x500.X500Principal

/** A separate, non-exportable identity for each project. Retain the public pin across source revisions. */
internal class ProjectSigner(context: Context, project: String) {
    private val alias = "workbench.export." + digest(project.toByteArray())
    private val pins = context.getSharedPreferences("export-certificates", Context.MODE_PRIVATE)

    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    val hasKey get() = pins.contains(alias)

    fun certificate(): String = synchronized(ProjectSigner::class.java) { signing { loadCertificate() } }

    // KTX edit(commit = true) discards the Boolean needed to fail closed on a storage error.
    @android.annotation.SuppressLint("UseKtx")
    private fun loadCertificate(): String {
        val keys = store()
        val pinned = pins.getString(alias, null)
        if (!keys.containsAlias(alias)) {
            checkEdit(pinned == null, EditIssue.CERTIFICATE)
            val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                .setKeySize(2048)
                .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA512)
                .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
                .setCertificateSubject(X500Principal("CN=APK Workbench Project"))
                .setCertificateSerialNumber(BigInteger(128, SecureRandom()).add(BigInteger.ONE))
                .setCertificateNotBefore(Date(0))
                .setCertificateNotAfter(Date(4102444800000L))
                .build()
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore").apply {
                initialize(spec)
                generateKeyPair()
            }
        }
        val cert = keys.getCertificate(alias) as X509Certificate
        val fingerprint = digest(cert.encoded)
        if (pinned == null) checkEdit(pins.edit().putString(alias, fingerprint).commit(), EditIssue.STORAGE)
        else checkEdit(pinned == fingerprint, EditIssue.CERTIFICATE)
        return fingerprint
    }

    fun sign(input: File, output: File, expected: String) = signing {
        checkEdit(pins.getString(alias, null) == expected, EditIssue.CERTIFICATE)
        val keys = store()
        val cert = keys.getCertificate(alias) as? X509Certificate ?: throw EditFailure(EditIssue.CERTIFICATE)
        checkEdit(digest(cert.encoded) == expected, EditIssue.CERTIFICATE)
        val key = keys.getKey(alias, null) as PrivateKey
        val identity = ApkSigner.SignerConfig.Builder("project", KeyConfig.Jca(key), listOf(cert)).build()
        ApkSigner.Builder(listOf(identity)).setInputApk(input).setOutputApk(output)
            .setMinSdkVersion(24).setV1SigningEnabled(false).setV2SigningEnabled(true)
            .setV3SigningEnabled(true).setV4SigningEnabled(false).setOtherSignersSignaturesPreserved(false)
            .setAlignmentPreserved(true).setLibraryPageAlignmentBytes(16384)
            .build().sign()
    }

    fun forget() {
        if (hasKey) {
            store().deleteEntry(alias)
            pins.edit { remove(alias) }
        }
    }

    private inline fun <T> signing(block: () -> T): T = try {
        block()
    } catch (e: EditFailure) {
        throw e
    } catch (e: Exception) {
        throw EditFailure(EditIssue.SIGNING).apply { initCause(e) }
    }
}

internal fun verifySignature(file: File, expected: String) {
    try {
        val result = ApkVerifier.Builder(file).setMinCheckedPlatformVersion(24).build().verify()
        checkEdit(result.isVerified && result.isVerifiedUsingV2Scheme && result.isVerifiedUsingV3Scheme &&
            result.signerCertificates.singleOrNull()?.let { digest(it.encoded) } == expected &&
            result.v2SchemeSigners.singleOrNull()?.certificate?.let { digest(it.encoded) } == expected &&
            result.v3SchemeSigners.singleOrNull()?.certificate?.let { digest(it.encoded) } == expected,
            EditIssue.CERTIFICATE)
    } catch (e: Exception) {
        throw EditFailure(EditIssue.CERTIFICATE).apply { initCause(e) }
    }
}
