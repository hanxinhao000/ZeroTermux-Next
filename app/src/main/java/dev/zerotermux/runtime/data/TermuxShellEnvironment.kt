package dev.zerotermux.runtime.data

import dev.zerotermux.runtime.TERMUX_FILES
import dev.zerotermux.runtime.TERMUX_PREFIX

/**
 * The version of the official Termux app this build matches: the versionName of termux-app
 * at the commit upstream/termux-app pins (e61a5be). termux-tools reads TERMUX_VERSION to tell
 * that it runs inside Termux and which package format to use, so it is the upstream number,
 * not this app's own version.
 */
internal const val TERMUX_OFFICIAL_VERSION = "0.118.0"

/** The package manager and variant of the bootstrap this app installs (termux-bootstrap.json). */
internal const val TERMUX_PACKAGE_MANAGER = "apt"
internal const val TERMUX_PACKAGE_VARIANT = "apt-android-7"

/** Temporary files of a Termux shell live inside the prefix, as the official TMPDIR does. */
private const val TERMUX_TMP_DIR = "$TERMUX_PREFIX/tmp"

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

/**
 * The environment variables a Termux shell gets, as termux-app master builds them at
 * e61a5be: the Android base (AndroidShellEnvironment), the app (TermuxAppShellEnvironment),
 * the API plugin (TermuxAPIShellEnvironment), then the Termux layer (TermuxShellEnvironment),
 * which overrides HOME, PREFIX, TMPDIR and PATH and drops LD_LIBRARY_PATH.
 *
 * [environmentId] does not change any value: every variable names a path or fact the
 * environment shares, and each environment's view of those paths comes from its bindings.
 * It stays in the signature because the backend calls this per environment.
 *
 * [systemEnvironment] is the app process's own environment; the Android variables are
 * copied from it only when present, as the official code does.
 */
@Suppress("UNUSED_PARAMETER")
internal fun termuxShellEnvironment(
    environmentId: Long,
    app: TermuxAppInfo,
    systemEnvironment: Map<String, String>,
): Map<String, String> {
    val env = LinkedHashMap<String, String>()

    // AndroidShellEnvironment: the Android variables the system sets for its own processes.
    for (name in ANDROID_VARIABLES) systemEnvironment[name]?.let { env[name] = it }
    env["COLORTERM"] = "truecolor"
    env["LANG"] = "en_US.UTF-8"
    env["TERM"] = "xterm-256color"

    // TermuxAppShellEnvironment: what the app is and where its process runs.
    env["TERMUX_VERSION"] = TERMUX_OFFICIAL_VERSION
    env["TERMUX_APP__VERSION_NAME"] = app.versionName
    env["TERMUX_APP__VERSION_CODE"] = app.versionCode.toString()
    env["TERMUX_APP__PACKAGE_NAME"] = app.packageName
    env["TERMUX_APP__PID"] = app.pid.toString()
    env["TERMUX_APP__UID"] = app.uid.toString()
    env["TERMUX_APP__TARGET_SDK"] = app.targetSdk.toString()
    env["TERMUX_APP__IS_DEBUGGABLE_BUILD"] = app.isDebuggable.toString()
    env["TERMUX_APP__APK_PATH"] = app.apkPath
    env["TERMUX_APP__IS_INSTALLED_ON_EXTERNAL_STORAGE"] = app.installedOnExternalStorage.toString()
    app.apkRelease?.let { env["TERMUX_APP__APK_RELEASE"] = it }
    env["TERMUX_APP__PACKAGE_MANAGER"] = TERMUX_PACKAGE_MANAGER
    env["TERMUX_APP__PACKAGE_VARIANT"] = TERMUX_PACKAGE_VARIANT
    env["TERMUX_APP__AM_SOCKET_SERVER_ENABLED"] = app.amSocketServerEnabled.toString()
    // Named by the guest path the environment sees (decision D2), not the host directory,
    // so a script that reads this variable finds the same files a Termux shell does.
    env["TERMUX_APP__FILES_DIR"] = TERMUX_FILES
    app.seProcessContext?.let { env["TERMUX_APP__SE_PROCESS_CONTEXT"] = it }
    app.seFileContext?.let { env["TERMUX_APP__SE_FILE_CONTEXT"] = it }
    app.seInfo?.let { env["TERMUX_APP__SE_INFO"] = it }
    env["TERMUX_APP__USER_ID"] = app.userId.toString()
    app.profileOwner?.let { env["TERMUX_APP__PROFILE_OWNER"] = it }

    // TermuxAPIShellEnvironment: the API plugin's version, only when that plugin is installed.
    app.apiVersionName?.let { env["TERMUX_API_APP__VERSION_NAME"] = it }

    // TermuxShellEnvironment: the Termux layer overrides the Android defaults.
    env["HOME"] = TERMUX_HOME
    env["PREFIX"] = TERMUX_PREFIX
    env["TMPDIR"] = TERMUX_TMP_DIR
    env["PATH"] = "$TERMUX_PREFIX/bin"
    env["PWD"] = TERMUX_HOME
    return env
}

/**
 * The content of `$PREFIX/etc/termux/termux.env`: one `export NAME="value"` line per variable,
 * sorted by name, with `"`, backtick, backslash and `$` escaped so that sourcing the file gives
 * back each value verbatim. termux-app writes the same format and tools source it.
 */
internal fun termuxEnvironmentFile(environment: Map<String, String>): String =
    environment.toSortedMap().entries.joinToString(separator = "") { (name, value) ->
        "export $name=\"${value.replace(DOTENV_SPECIAL) { "\\" + it.value }}\"\n"
    }

private val DOTENV_SPECIAL = Regex("[\"`\\\\$]")

/** The Android variables termux-app copies from the system environment, when the system sets them. */
private val ANDROID_VARIABLES = listOf(
    "ANDROID_ASSETS",
    "ANDROID_DATA",
    "ANDROID_ROOT",
    "ANDROID_STORAGE",
    // Needed by /system/bin/am on some devices, see the upstream comment in AndroidShellEnvironment.
    "EXTERNAL_STORAGE",
    "ASEC_MOUNTPOINT",
    "LOOP_MOUNTPOINT",
    "ANDROID_RUNTIME_ROOT",
    "ANDROID_ART_ROOT",
    "ANDROID_I18N_ROOT",
    "ANDROID_TZDATA_ROOT",
    "BOOTCLASSPATH",
    "DEX2OATBOOTCLASSPATH",
    "SYSTEMSERVERCLASSPATH",
)
