package dev.zerotermux.termux

/**
 * The names the official Termux packages use for the apps they talk to, mapped to what
 * this app installs (doc/runtime.md, "Runtime engine").
 *
 * The official packages write `com.termux` and `com.termux.*` into their scripts and binaries:
 * package, component, action, extra key and permission names all derive from it. The apps
 * installed here derive the same names from `dev.zerotermux`, so the rule is one prefix
 * swap ([name]). File paths are not touched here: how a file reaches an app is the file
 * broker's business.
 *
 * [amArguments] applies the rule to the arguments of an `am` command. The app_process wrapper
 * (`assets/termux-am/app_process`) is a shell script that does the same inside a session,
 * where no Kotlin runs; the two are tested against each other, so a change here needs the
 * same change there.
 */
internal object TermuxPackageMapping {

    const val OFFICIAL_PACKAGE = "com.termux"
    const val PACKAGE = "dev.zerotermux"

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

    /** Extras with a key and a value; the key is a name, the value stays. */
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
     * A component, `PACKAGE/CLASS`. The main app's classes live in the renamed Java package, so
     * a class written out in full follows it and `.Class` follows by itself. A companion
     * plugin has a new application id but keeps the official Java package (`com.termux.api`
     * inside `dev.zerotermux.api`): its classes are named as the official one writes them, and
     * `.Class` is relative to that Java package, not to the application id, which no class
     * lives in. A value without the package/class form is not a component and stays.
     */
    fun component(value: String): String {
        val slash = value.indexOf('/')
        if (slash < 0) return value
        val pkg = value.substring(0, slash)
        val mapped = name(pkg)
        if (mapped == pkg) return value
        val cls = value.substring(slash + 1)
        val mappedClass = when {
            pkg == OFFICIAL_PACKAGE -> if (cls.startsWith("$OFFICIAL_PACKAGE.")) name(cls) else cls
            cls.startsWith(".") -> pkg + cls
            else -> cls
        }
        return "$mapped/$mappedClass"
    }

    /**
     * The arguments of an `am` command, [args] starting with the command itself, with the
     * apps and files they name mapped: the component after `-n`/`--component`, the package
     * after `-p`/`--package`, the action after `-a`, the permission after
     * `--receiver-permission`, the key of every extra, and the one argument without an
     * option when it is a component or a package (a value with `:` is a data URI and stays).
     *
     * Values of options not listed here stay. An option this does not know may take a value
     * that looks like an app, so the argument without an option is left alone after one.
     */
    fun amArguments(args: List<String>): List<String> {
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
                "-d" -> value { it }
                in ONE_VALUE_OPTIONS -> value { it }
                in EXTRA_OPTIONS -> {
                    value(::name)
                    value { it }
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
