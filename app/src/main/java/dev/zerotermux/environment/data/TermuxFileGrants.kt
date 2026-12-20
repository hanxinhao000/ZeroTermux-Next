package dev.zerotermux.environment.data

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.core.content.FileProvider
import dev.zerotermux.environment.TermuxFileAccess
import java.io.File

/**
 * The file provider's authority suffix; the full authority is the app id followed by it, as
 * declared in AndroidManifest.xml.
 */
private const val HOST_FILES_SUFFIX = ".hostfiles"

/**
 * Grants through the app's own [FileProvider]. A plugin is only a grantee when it is signed with
 * this app's key, so a look-alike package with the same name gets nothing.
 */
internal class AndroidPluginFileGrants(private val context: Context) : PluginFileGrants {

    override fun isOwnPackage(packageName: String): Boolean =
        context.packageManager.checkSignatures(context.packageName, packageName) ==
            PackageManager.SIGNATURE_MATCH

    override fun uriFor(file: File): String =
        FileProvider.getUriForFile(context, context.packageName + HOST_FILES_SUFFIX, file).toString()

    override fun grant(packageName: String, uri: String, access: TermuxFileAccess) {
        context.grantUriPermission(packageName, Uri.parse(uri), flags(access))
    }

    override fun revoke(packageName: String, uri: String, access: TermuxFileAccess) {
        context.revokeUriPermission(packageName, Uri.parse(uri), flags(access))
    }

    private fun flags(access: TermuxFileAccess): Int = when (access) {
        TermuxFileAccess.Read -> Intent.FLAG_GRANT_READ_URI_PERMISSION
        TermuxFileAccess.Write -> Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    }
}

/** Lease timeouts on the main thread, where the revocation runs. */
internal object HandlerLeaseTimer : LeaseTimer {
    private val handler = Handler(Looper.getMainLooper())

    override fun schedule(delayMillis: Long, action: () -> Unit): () -> Unit {
        val runnable = Runnable(action)
        handler.postDelayed(runnable, delayMillis)
        return { handler.removeCallbacks(runnable) }
    }
}

/** The one broker of the process: the am socket and the release receiver both reach it. */
internal object TermuxFileBrokers {
    @Volatile
    private var instance: TermuxFileBroker? = null

    fun get(context: Context): TermuxFileBroker = instance ?: synchronized(this) {
        instance ?: TermuxFileBroker(
            grants = AndroidPluginFileGrants(context.applicationContext),
            timer = HandlerLeaseTimer,
            nextToken = { java.util.UUID.randomUUID().toString() },
        ).also { instance = it }
    }
}
