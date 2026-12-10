package dev.zerotermux.ai

/**
 * Whether a command only reads, for the "run read-only commands" setting. It is decided here, from
 * the command text alone, and never taken from the AI's answer: a model that called every command
 * read-only would otherwise get past the confirmation. Only what clearly reads without touching
 * sensitive content runs at once; everything else waits for the person. The output of every command
 * the AI runs is sent to the model's provider, so reading keys, tokens or environment variables is
 * treated like a change. The check reads the command text only; it does not resolve symlinks.
 */
internal fun isReadOnlyCommand(command: String): Boolean {
    val text = command.trim()
    // Control characters end or rewrite the line (CR submits it early, LF chains commands) and
    // unreadable ones can hide inside any word — both checked before trimming, which would
    // otherwise hide them at the edges (CR counts here too: the shared rule leaves it to the
    // confirmation bar, but it is never read-only) — while history expansion can substitute an
    // earlier command, and each of ! | ; & > < ` $ \ can hide a change or a sensitive read
    // inside what looks like one word.
    if (text.isEmpty() || containsForbiddenCommandChars(command) || '\r' in command || text.any { it in UNSAFE_CHARACTERS }) return false
    val words = text.split(WHITESPACE)
    val name = words.first()
    val args = words.drop(1)
    // A leading VAR=value changes the environment of whatever follows; a path could name any program.
    if ('=' in name || '/' in name) return false
    // --version and --help only mean "prints and exits" for tools known to answer them that way.
    if (args.size == 1 && args[0] in VERSION_QUERY_FLAGS && name in VERSION_QUERY_TOOLS) return true
    return when {
        name in FILE_READING_TOOLS -> readsFilesSafely(name, args)
        name == "ps" -> args.all { it in SAFE_PS_ARGS }
        name in READ_ONLY_TOOLS -> true
        name == "command" -> args.firstOrNull() == "-v"
        name == "date" || name == "hostname" -> args.isEmpty()
        else -> false
    }
}

/**
 * File-reading tools still only read when nothing they touch can be private: no recursion that
 * would sweep up hidden files, no wildcards whose expansion cannot be seen here, no absolute, home
 * or parent paths, and no known sensitive names.
 */
private fun readsFilesSafely(name: String, args: List<String>): Boolean {
    val toolIsSafe = when (name) {
        "find" -> args.none { it in FIND_ACTIONS }
        "file" -> args.none { it.isFileCompileOption() }
        "tail" -> args.none { it.followsOutput() }
        "grep" -> !hasGrepRecursion(args)
        "ls" -> !hasLsRecursion(args)
        else -> true
    }
    if (!toolIsSafe) return false
    if (args.any { it.touchesSensitiveName() }) return false
    if (args.any { arg -> arg.any { it in GLOB_CHARACTERS } }) return false
    return args.filter { !it.startsWith("-") }.none { it.isEscapingPath() }
}

/** grep flags that walk every subdirectory; the home folder's hidden files would come along. */
private fun hasGrepRecursion(args: List<String>): Boolean = args.withIndex().any { (index, arg) ->
    arg == "--recursive" ||
        arg == "--dereference-recursive" ||
        arg == "--directories=recurse" ||
        (arg == "-d" || arg == "--directories") && args.getOrNull(index + 1) == "recurse" ||
        arg.isShortOptionCluster() && arg.drop(1).any { it == 'r' || it == 'R' }
}

private fun hasLsRecursion(args: List<String>): Boolean = args.any {
    it == "--recursive" || it.isShortOptionCluster() && 'R' in it.drop(1)
}

/** file -C compiles a magic file, which writes; --compile is its long form. */
private fun String.isFileCompileOption(): Boolean =
    this == "--compile" || isShortOptionCluster() && drop(1).contains('C')

/** tail -f, -F and --follow never end; they would keep the AI waiting forever. */
private fun String.followsOutput(): Boolean =
    startsWith("--follow") || isShortOptionCluster() && drop(1).any { it == 'f' || it == 'F' }

private fun String.isShortOptionCluster(): Boolean =
    startsWith("-") && !startsWith("--") && length > 1

private fun String.touchesSensitiveName(): Boolean =
    SENSITIVE_NAMES.any { contains(it) } || SENSITIVE_SUFFIXES.any { endsWith(it) }

/**
 * Commands that must ask even under "run everything": control characters can hide a second
 * command or rewrite the line, unreadable ones can show a different command than the one typed,
 * and readers of keys, credentials or the environment hand them to the model's provider.
 * Everything else — including commands the read-only check rejects for changing things —
 * runs at once in that mode, by the person's choice.
 */
internal fun alwaysRequiresConfirmation(command: String): Boolean {
    // Checked before trimming, which would otherwise hide them at the edges; CR counts here
    // because it submits the line early, even though the shared rule lets it reach the bar.
    if (containsForbiddenCommandChars(command) || '\r' in command) return true
    val words = command.trim().split(WHITESPACE)
    if (words.firstOrNull() in SENSITIVE_READERS) return true
    return words.any { it.touchesSensitiveName() }
}

/** Absolute, home and parent paths can all reach files the command line does not name safely. */
private fun String.isEscapingPath(): Boolean =
    startsWith("/") || startsWith("~") || split('/').any { it == ".." }

private const val UNSAFE_CHARACTERS = "|;&><`$!\\"
private val WHITESPACE = Regex("\\s+")
private const val GLOB_CHARACTERS = "*?["

/** Tools that print status or their arguments and never open file contents. */
private val READ_ONLY_TOOLS = setOf(
    "pwd", "df", "free", "uptime", "uname", "whoami", "id", "which", "type", "echo",
    "lsblk", "lscpu", "nproc", "realpath", "basename", "dirname",
)

/**
 * ps arguments that only list processes. `ps e` and friends print every process's environment —
 * keys and tokens included — and the output goes to the provider, so anything outside this list,
 * including `-o` formats and user filters, asks first.
 */
private val SAFE_PS_ARGS = setOf(
    "aux", "ax", "-A", "-a", "-ef", "-f", "-l", "-u", "-w", "-ww",
    "--no-headers", "--version", "--help",
)

/** Tools whose --version or --help prints and exits; for anything else the flags prove nothing. */
private val VERSION_QUERY_TOOLS = setOf(
    "git", "node", "npm", "python", "python3", "pip", "pip3", "java", "javac", "gcc", "clang",
    "make", "cmake", "cargo", "rustc", "ruby", "perl", "curl", "wget", "ssh", "tar", "bash",
    "vim", "nano", "apt", "apk", "pkg", "dpkg", "docker",
)
private val VERSION_QUERY_FLAGS = setOf("--version", "--help")

/** Tools that read file contents or listings; their arguments get the sensitive-read checks. */
private val FILE_READING_TOOLS = setOf("cat", "head", "tail", "grep", "wc", "file", "stat", "find", "ls", "du")

/** find options that delete files, write listings or run other commands. */
private val FIND_ACTIONS = setOf("-delete", "-exec", "-execdir", "-ok", "-okdir", "-fprint", "-fprint0", "-fprintf", "-fls")

/** Names that mark keys, credentials, environment dumps and environment files. */
private val SENSITIVE_NAMES = setOf(
    ".ssh", ".gnupg", ".env", ".netrc", ".npmrc", ".pypirc", ".git-credentials",
    ".aws", ".kube", ".docker", "shadow", "id_rsa", "id_ed25519", "id_ecdsa", "environ",
)

/** Commands whose whole purpose is printing the environment or the command history. */
private val SENSITIVE_READERS = setOf(
    "printenv", "env", "set", "export", "declare", "typeset", "readonly", "history", "alias",
)

/** File endings that mark keys and certificates. */
private val SENSITIVE_SUFFIXES = setOf(".pem", ".key", ".p12", ".pfx")
