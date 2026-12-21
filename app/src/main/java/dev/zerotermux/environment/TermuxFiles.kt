package dev.zerotermux.environment

/**
 * Whether a plugin reads the file an environment named, or writes into it. Read grants are
 * for files the plugin only opens; write grants are for files it creates or truncates.
 */
internal enum class TermuxFileAccess { Read, Write }

/** One extra of one termux-api method that carries a file path. */
internal data class TermuxFileExtra(val key: String, val access: TermuxFileAccess)

/**
 * The termux-api methods that name files, as the official client and its API sources send
 * them. The main app rewrites these extras into content URIs before the plugin sees them, so
 * a plugin never opens a path of an environment itself.
 *
 * `MediaScanner` is not listed: the scanner works on paths, and a content URI cannot be
 * handed to it. `Download` is listed, but the plugin must copy through a temporary file,
 * because the system download manager only writes to file URIs it can reach.
 */
internal object TermuxFileTable {
    /** The extra that names the method, as `--es api_method <name>`. */
    const val METHOD_EXTRA = "api_method"

    val BY_METHOD: Map<String, List<TermuxFileExtra>> = mapOf(
        "CameraPhoto" to listOf(TermuxFileExtra("file", TermuxFileAccess.Write)),
        "StorageGet" to listOf(TermuxFileExtra("file", TermuxFileAccess.Write)),
        "MicRecorder" to listOf(TermuxFileExtra("file", TermuxFileAccess.Write)),
        "Download" to listOf(TermuxFileExtra("path", TermuxFileAccess.Write)),
        "Share" to listOf(TermuxFileExtra("file", TermuxFileAccess.Read)),
        "Wallpaper" to listOf(TermuxFileExtra("file", TermuxFileAccess.Read)),
        "MediaPlayer" to listOf(TermuxFileExtra("file", TermuxFileAccess.Read)),
    )
}

/**
 * The paths an environment uses for itself: `/data/data/com.termux/files` is the environment's
 * directory (usr, home), and `/data/data/com.termux/cache` is its package cache. Everything
 * else an environment can see is outside what the main app hands to plugins.
 */
internal object TermuxGuestPaths {
    const val FILES = "/data/data/com.termux/files"
    const val CACHE = "/data/data/com.termux/cache"

    /** The home directory every shell starts in and that relative paths resolve against. */
    const val HOME = "$FILES/home"

    /** The name the official Termux package uses for itself, which the plugins replace. */
    const val OFFICIAL_PACKAGE = "com.termux"
}

/**
 * The absolute guest path a command's path names, as the official client prints it: a relative
 * path joins [workingDirectory], then `.` and `..` components are folded lexically. Symbolic
 * links are not followed, so the path reads as the user wrote it.
 */
internal fun absoluteGuestPath(path: String, workingDirectory: String): String {
    val joined = if (path.startsWith("/")) path else "${workingDirectory.trimEnd('/')}/$path"
    val parts = ArrayList<String>()
    for (part in joined.split('/')) {
        when (part) {
            "", "." -> Unit
            ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1)
            else -> parts += part
        }
    }
    return "/" + parts.joinToString("/")
}

/** Intent names of the file hand-over between the main app and its plugins. */
internal object TermuxFileIntents {
    /** Sent by a plugin, explicitly to the main app, once it has opened the granted file. */
    const val RELEASE_ACTION = "dev.zerotermux.action.FILE_RELEASE"

    /** The lease token: one per forwarded call, carried by every brokered command. */
    const val LEASE_EXTRA = "dev.zerotermux.FILE_LEASE"

    /**
     * The prefix of the extra that carries the path the command named for a file extra, as the
     * user wrote it (the file extra's key follows). The plugin prints this path, never the
     * content URI, as the official client prints the path it was given.
     */
    const val PATH_EXTRA_PREFIX = "dev.zerotermux.FILE_PATH."

    /** The signature permission guarding the release receiver, and the file provider. */
    const val PLUGIN_FILES_PERMISSION = "dev.zerotermux.permission.PLUGIN_FILES"
}

/**
 * The `am` arguments the environment sends, read as the pairs they are: `--es key value`
 * and `-e key value` carry a string extra; `-n pkg/cls` and `-p pkg` name the target.
 */
internal object AmArguments {
    private val STRING_EXTRA_OPTIONS = setOf("--es", "-e")

    /** The index of the value of the string extra [key], or null when it is not there. */
    fun stringExtraValueIndex(args: List<String>, key: String): Int? {
        for (i in 0 until args.size - 2) {
            if (args[i] in STRING_EXTRA_OPTIONS && args[i + 1] == key) return i + 2
        }
        return null
    }

    /** The package the command is addressed to: the package of `-n`, or the value of `-p`. */
    fun targetPackage(args: List<String>): String? {
        for (i in args.indices) {
            if (i + 1 >= args.size) break
            when (args[i]) {
                "-n", "--component" -> return args[i + 1].substringBefore('/')
                "-p", "--package" -> return args[i + 1]
            }
        }
        return null
    }
}
