package dev.zerotermux.runtime

/**
 * Facts about this app process that the TERMUX_APP__* variables describe. The caller reads
 * them from the package manager and the process; a null field is one the platform does not
 * give this app, and its variable is left out, as the official environment does.
 */
internal data class TermuxAppInfo(
    val packageName: String,
    val versionName: String,
    val versionCode: Long,
    val pid: Int,
    val uid: Int,
    val userId: Int,
    val targetSdk: Int,
    val isDebuggable: Boolean,
    val apkPath: String,
    val installedOnExternalStorage: Boolean,
    /** The release channel of the signing key; null when this app's key is not one the upstream knows. */
    val apkRelease: String?,
    val seProcessContext: String?,
    val seFileContext: String?,
    val seInfo: String?,
    val profileOwner: String?,
    /** Whether the am socket server runs (run-termux-am-socket-server, default true). */
    val amSocketServerEnabled: Boolean,
    /** The version of the Termux:API plugin when it is installed, or null. */
    val apiVersionName: String?,
)
