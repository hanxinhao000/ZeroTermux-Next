package dev.zerotermux.runtime

/**
 * What `libztroot.so` (app/src/main/cpp/ztroot/ztroot.h) reports on standard error: one
 * fixed failure line, and `PROGRESS` lines while a long job runs. Callers read the
 * structured fields instead of guessing at the system's English text.
 */
internal data class ZtRootError(
    val command: String,
    val step: String,
    /** The errno name (`ENOENT`, `EPERM`), or the condition's name where the failure is no errno. */
    val errno: String,
    val subject: String,
    val message: String,
) {
    /** A mount remains at or under a guarded directory; nothing was changed. */
    val mountsRemain: Boolean get() = step == STEP_MOUNTS && errno == "EBUSY"

    companion object {
        const val STEP_MOUNTS = "mounts"
        private const val PREFIX = "ztroot-error "
        private const val MESSAGE_KEY = " message="
        private val FIELDS = Regex("^cmd=(\\S+) step=(\\S+) errno=(\\S+) subject=(.*)$")

        /** The last failure line in [output], or null when there is none. */
        fun parse(output: String?): ZtRootError? {
            if (output == null) return null
            for (line in output.lineSequence().toList().asReversed()) {
                val error = parseLine(line.trimEnd('\r'))
                if (error != null) return error
            }
            return null
        }

        /** One `ztroot-error` line; the subject runs up to the last " message=". */
        fun parseLine(line: String): ZtRootError? {
            if (!line.startsWith(PREFIX)) return null
            val body = line.removePrefix(PREFIX)
            val cut = body.lastIndexOf(MESSAGE_KEY)
            if (cut < 0) return null
            val match = FIELDS.matchEntire(body.substring(0, cut)) ?: return null
            return ZtRootError(
                command = match.groupValues[1],
                step = match.groupValues[2],
                errno = match.groupValues[3],
                subject = match.groupValues[4],
                message = body.substring(cut + MESSAGE_KEY.length),
            )
        }
    }
}

/** One `PROGRESS <done> <total>` line; [total] is 0 while the job does not know it. */
internal data class ZtRootProgress(val done: Long, val total: Long) {
    companion object {
        private const val PREFIX = "PROGRESS "

        fun parseLine(line: String): ZtRootProgress? {
            if (!line.startsWith(PREFIX)) return null
            val parts = line.removePrefix(PREFIX).trimEnd('\r').split(' ')
            if (parts.size != 2) return null
            val done = parts[0].toLongOrNull() ?: return null
            val total = parts[1].toLongOrNull() ?: return null
            return ZtRootProgress(done, total)
        }

        /** [output] without its progress lines. */
        fun strip(output: String): String =
            output.lineSequence().filter { parseLine(it) == null }.joinToString("\n")
    }
}
