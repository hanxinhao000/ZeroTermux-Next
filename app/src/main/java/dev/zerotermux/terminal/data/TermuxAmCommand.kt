package dev.zerotermux.terminal.data

/**
 * The `am` command the Termux environment sends through the socket, read into what it asks
 * for. The official termux-am-library runs the whole `am` command set; this reads the commands
 * the Termux packages use (start, startservice, broadcast) and their options, and refuses the
 * rest with a message and exit code 1, so nothing is run half-understood.
 */

/** What the command does with its intent. */
internal enum class AmVerb { START, START_SERVICE, START_FOREGROUND_SERVICE, BROADCAST }

/** The type of one extra, as the `--e*` option names it. */
internal enum class AmExtraType { STRING, BOOLEAN, INT, LONG, FLOAT, URI, COMPONENT }

internal data class AmExtra(val key: String, val type: AmExtraType, val value: String)

internal data class AmCommand(
    val verb: AmVerb,
    val action: String?,
    val data: String?,
    val mimeType: String?,
    val categories: List<String>,
    val component: String?,
    val packageName: String?,
    val extras: List<AmExtra>,
    val flags: Int,
)

/** The outcome of reading a command line: the command, or the message the `am` tool prints. */
internal sealed interface AmParse {
    data class Ok(val command: AmCommand) : AmParse
    data class Refused(val message: String) : AmParse
}

/**
 * Splits a command line the way a POSIX shell does for the cases termux-am sends: whitespace
 * separates arguments, single quotes keep everything literal, double quotes keep whitespace and
 * honor a backslash before `"`, `\` and `$`, and a backslash outside quotes escapes the next
 * character. An unterminated quote is an error, not a silently shorter argument.
 */
internal fun tokenizeAmCommand(line: String): List<String>? {
    val out = ArrayList<String>()
    val current = StringBuilder()
    var inToken = false
    var i = 0
    while (i < line.length) {
        val c = line[i]
        when {
            c == '\'' -> {
                val end = line.indexOf('\'', i + 1)
                if (end < 0) return null
                current.append(line, i + 1, end)
                inToken = true
                i = end + 1
            }
            c == '"' -> {
                inToken = true
                i++
                var closed = false
                while (i < line.length) {
                    val d = line[i]
                    if (d == '"') {
                        closed = true
                        i++
                        break
                    }
                    if (d == '\\' && i + 1 < line.length && line[i + 1] in "\"\\$") {
                        current.append(line[i + 1])
                        i += 2
                    } else {
                        current.append(d)
                        i++
                    }
                }
                if (!closed) return null
            }
            c == '\\' -> {
                if (i + 1 < line.length) current.append(line[i + 1])
                inToken = true
                i += 2
            }
            c.isWhitespace() -> {
                if (inToken) {
                    out += current.toString()
                    current.clear()
                    inToken = false
                }
                i++
            }
            else -> {
                current.append(c)
                inToken = true
                i++
            }
        }
    }
    if (inToken) out += current.toString()
    return out
}

/**
 * Reads the `am` arguments (the command without the leading `am`). The verb comes first; the
 * options follow in any order. Names are not checked here: whether a component or a package
 * exists is the system's answer, given when the command runs.
 */
internal fun parseAmCommand(args: List<String>): AmParse {
    if (args.isEmpty()) return AmParse.Refused(AM_USAGE)
    val verb = when (args[0]) {
        "start", "start-activity" -> AmVerb.START
        "startservice", "start-service" -> AmVerb.START_SERVICE
        "start-foreground-service" -> AmVerb.START_FOREGROUND_SERVICE
        "broadcast" -> AmVerb.BROADCAST
        else -> return AmParse.Refused("Error: Unknown command: ${args[0]}")
    }
    var action: String? = null
    var data: String? = null
    var mimeType: String? = null
    val categories = ArrayList<String>()
    var component: String? = null
    var packageName: String? = null
    val extras = ArrayList<AmExtra>()
    var flags = 0
    var i = 1
    fun next(): String? = if (i < args.size) args[i++] else null
    while (i < args.size) {
        val option = args[i++]
        val missing = AmParse.Refused("Error: Option $option requires a value")
        when (option) {
            "-a" -> action = next() ?: return missing
            "-d" -> data = next() ?: return missing
            "-t" -> mimeType = next() ?: return missing
            "-c" -> categories += next() ?: return missing
            "-n" -> component = next() ?: return missing
            "-p" -> packageName = next() ?: return missing
            "-f" -> {
                val text = next() ?: return missing
                flags = parseAmFlags(text) ?: return AmParse.Refused("Error: Invalid flags for $option: $text")
            }
            "-e", "--es" -> extras += extraOf(option, AmExtraType.STRING, ::next) ?: return missingPair(option)
            "--ez" -> extras += extraOf(option, AmExtraType.BOOLEAN, ::next) ?: return missingPair(option)
            "--ei" -> extras += extraOf(option, AmExtraType.INT, ::next) ?: return missingPair(option)
            "--el" -> extras += extraOf(option, AmExtraType.LONG, ::next) ?: return missingPair(option)
            "--ef" -> extras += extraOf(option, AmExtraType.FLOAT, ::next) ?: return missingPair(option)
            "--eu" -> extras += extraOf(option, AmExtraType.URI, ::next) ?: return missingPair(option)
            "--ecn" -> extras += extraOf(option, AmExtraType.COMPONENT, ::next) ?: return missingPair(option)
            // The user is always the app's own; the option names one and changes nothing here.
            "--user" -> next() ?: return missing
            // The official termux scripts name the component as the last argument, not with -n.
            // Android's am reads a bare last argument with a `/` as a component and any other
            // bare name as the package, which the intent is then limited to. A `:` is a data URI,
            // not supported here, so it is still refused.
            else -> when {
                option.startsWith("-") || option.contains(':') -> return AmParse.Refused("Error: Unknown option: $option")
                option.contains('/') && component == null -> component = option
                !option.contains('/') && packageName == null -> packageName = option
                else -> return AmParse.Refused("Error: Unknown option: $option")
            }
        }
    }
    return AmParse.Ok(
        AmCommand(verb, action, data, mimeType, categories, component, packageName, extras, flags),
    )
}

/** An extra from its key and value, both taken from [next]; null when either is missing. */
private fun extraOf(option: String, type: AmExtraType, next: () -> String?): AmExtra? {
    val key = next() ?: return null
    val value = next() ?: return null
    return AmExtra(key, type, value)
}

private fun missingPair(option: String): AmParse.Refused =
    AmParse.Refused("Error: Option $option requires a key and a value")

/** Flags as the `am` tool reads them: decimal, or hexadecimal with a `0x` prefix. */
internal fun parseAmFlags(text: String): Int? =
    if (text.startsWith("0x") || text.startsWith("0X")) {
        text.substring(2).toLongOrNull(16)?.takeIf { it in 0..0xFFFFFFFFL }?.toInt()
    } else {
        text.toLongOrNull()?.takeIf { it in Int.MIN_VALUE.toLong()..0xFFFFFFFFL }?.toInt()
    }

internal const val AM_USAGE = "Usage: am [start|startservice|broadcast] [options]"
