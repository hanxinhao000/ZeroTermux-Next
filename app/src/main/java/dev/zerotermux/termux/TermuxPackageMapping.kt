package dev.zerotermux.termux

/**
 * The names the official Termux packages use for the apps they talk to, and for the files
 * they hand over, mapped to what this app installs (doc/runtime.md, "Runtime engine").
 *
 * The official packages write `com.termux` and `com.termux.*` into their scripts and binaries:
 * package, component, action, extra key and permission names all derive from it. The apps
 * installed here derive the same names from `dev.zerotermux`, so the rule is one prefix
 * swap ([name]). Files are the other half: an environment sees its files as
 * `/data/data/com.termux/files/...`, which no process outside the environment can open, so
 * a path handed to an app is rewritten to the environment's real directory ([path]).
 *
 * [amArguments] applies both to the arguments of an `am` command. The app_process wrapper
 * (`assets/termux-am/app_process`) is a shell script that does the same inside a session,
 * where no Kotlin runs; the two are tested against each other, so a change here needs the
 * same change there.
 */
internal object TermuxPackageMapping {

    const val OFFICIAL_PACKAGE = "com.termux"
    const val PACKAGE = "dev.zerotermux"

    private const val OFFICIAL_FILES = "/data/data/com.termux/files"
    private const val OFFICIAL_CACHE = "/data/data/com.termux/cache"

    /** `am` commands that name an app by an intent or a package; the others are not mapped. */
    private val INTENT_COMMANDS = setOf(
        "start", "start-activity", "startservice", "start-service",
        "start-foreground-service", "stopservice", "stop-service", "broadcast",
    )

    /** Options of those commands taking one value that is not a name of ours. */
    private val ONE_VALUE_OPTIONS = setOf(
        "-t", "-i", "-c", "-f", "--user", "-P", "--start-profiler", "--sampling", "-R",
        "--display", "--windowingMode", "--activityType", "--task", "--splashscreen-theme",
        "--attach-agent", "--attach-agent-bind",
    )

    /** Extras with a key and a value; only a string's value, or a string array's, can be a file. */
    private val EXTRA_OPTIONS = setOf(
        "-e", "--es", "--ei", "--ez", "--el", "--ef", "--ed", "--eu", "--ecn", "--eia",
        "--eial", "--ela", "--elal", "--efa", "--efal", "--eda", "--edal", "--esa", "--esal",
    )

    private val FLAG_OPTIONS = setOf(
        "--exclude-stopped-packages", "--include-stopped-packages", "--debug-log-resolution",
        "--selector", "-D", "-N", "-W", "-S", "--streaming", "--track-allocation",
        "--task-overlay", "--lock-task", "--allow-background-activity-starts",
        "--splashscreen-icon", "--async",
    )

    /**
     * A package, action, extra key or permission name: `com.termux` and `com.termux.*`
     * become `dev.zerotermux` and `dev.zerotermux.*`. A name that merely starts with the
     * same letters, such as `com.termuxfoo`, is another name and stays.
     */
    fun name(value: String): String = when {
        value == OFFICIAL_PACKAGE -> PACKAGE
        value.startsWith("$OFFICIAL_PACKAGE.") -> PACKAGE + value.substring(OFFICIAL_PACKAGE.length)
        else -> value
    }

    /**
     * A component, `PACKAGE/CLASS`. A class written out in full follows its package when the
     * package was renamed; `.Class` is relative to the package and follows it by itself. A
     * value without the package/class form is not a component and stays.
     */
    fun component(value: String): String {
        val slash = value.indexOf('/')
        if (slash < 0) return value
        val pkg = value.substring(0, slash)
        val mapped = name(pkg)
        if (mapped == pkg) return value
        val cls = value.substring(slash + 1)
        val mappedClass = if (cls.startsWith("$OFFICIAL_PACKAGE.")) name(cls) else cls
        return "$mapped/$mappedClass"
    }

    /**
     * A path as the environment sees it, as the real directory of [environmentDir] (the
     * host directory holding the environment's usr, home and tcache). `files` is the
     * environment directory itself and `cache` is its tcache; any other path stays, and
     * so does every path when [environmentDir] is null, because no environment is known.
     */
    fun path(value: String, environmentDir: String?): String {
        if (environmentDir == null) return value
        val dir = environmentDir.trimEnd('/')
        return when {
            value == OFFICIAL_FILES -> dir
            value.startsWith("$OFFICIAL_FILES/") -> dir + value.substring(OFFICIAL_FILES.length)
            value == OFFICIAL_CACHE -> "$dir/tcache"
            value.startsWith("$OFFICIAL_CACHE/") -> "$dir/tcache" + value.substring(OFFICIAL_CACHE.length)
            else -> value
        }
    }

    /** The comma-separated elements of a string array extra, each as [path]. */
    fun paths(value: String, environmentDir: String?): String =
        if (environmentDir == null) value else value.split(',').joinToString(",") { path(it, environmentDir) }

    /**
     * The arguments of an `am` command, [args] starting with the command itself, with the
     * apps and files they name mapped: the component after `-n`/`--component`, the package
     * after `-p`/`--package`, the action after `-a`, the permission after
     * `--receiver-permission`, the key of every extra, the value of a string extra and the
     * data after `-d` when they are files, and the one argument without an option when it
     * is a component or a package (a value with `:` is a data URI and stays).
     *
     * Values of options not listed here stay. An option this does not know may take a value
     * that looks like an app, so the argument without an option is left alone after one.
     */
    fun amArguments(args: List<String>, environmentDir: String?): List<String> {
        if (args.isEmpty() || args[0] !in INTENT_COMMANDS) return args
        val out = ArrayList<String>(args.size)
        out += args[0]
        var unknown = false
        var i = 1
        fun value(map: (String) -> String) {
            if (i < args.size) out += map(args[i++])
        }
        while (i < args.size) {
            val option = args[i++]
            out += option
            when (option) {
                "-n", "--component" -> value(::component)
                "-p", "--package", "-a", "--receiver-permission", "--esn" -> value(::name)
                "-d" -> value { path(it, environmentDir) }
                in ONE_VALUE_OPTIONS -> value { it }
                in EXTRA_OPTIONS -> {
                    value(::name)
                    when (option) {
                        "-e", "--es" -> value { path(it, environmentDir) }
                        "--esa" -> value { paths(it, environmentDir) }
                        else -> value { it }
                    }
                }
                in FLAG_OPTIONS -> Unit
                else -> when {
                    option.startsWith("--grant-") || option.startsWith("--activity-") ||
                        option.startsWith("--receiver-") -> Unit
                    option.startsWith("-") -> unknown = true
                    else -> {
                        out[out.size - 1] = if (unknown || option.contains(':')) {
                            option
                        } else if (option.contains('/')) {
                            component(option)
                        } else {
                            name(option)
                        }
                    }
                }
            }
        }
        return out
    }
}
