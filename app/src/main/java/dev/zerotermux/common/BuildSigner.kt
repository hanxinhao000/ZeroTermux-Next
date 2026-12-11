package dev.zerotermux.common

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import dev.zerotermux.BuildConfig
import java.security.MessageDigest

internal object BuildSigner {
    @Volatile
    private var result: Boolean? = null

    fun verified(context: Context): Boolean = result ?: check(context).also { result = it }

    private fun check(context: Context): Boolean {
        val expected = BuildConfig.SIGNING_DIGESTS.split(',')
        if (expected.none { it.isNotBlank() }) return false
        return matches(signers(context), expected)
    }

    private fun signers(context: Context): List<ByteArray> {
        val manager = context.packageManager
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val info = manager.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
                .signingInfo ?: return emptyList()
            if (info.hasMultipleSigners()) info.apkContentsSigners else info.signingCertificateHistory
        } else {
            @Suppress("DEPRECATION")
            manager.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES).signatures
        } ?: return emptyList()
        return signatures.map { it.toByteArray() }
    }

    internal fun matches(certificates: List<ByteArray>, expected: List<String>): Boolean {
        val wanted = expected.map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()
        if (wanted.isEmpty()) return false
        return certificates.any { certificate ->
            MessageDigest.getInstance("SHA-256").digest(certificate)
                .joinToString("") { "%02x".format(it) } in wanted
        }
    }
}
