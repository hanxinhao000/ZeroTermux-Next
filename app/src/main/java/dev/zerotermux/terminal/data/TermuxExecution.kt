package dev.zerotermux.terminal.data

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import dev.zerotermux.environment.TermuxGuestPaths
import dev.zerotermux.environment.data.EnvironmentListing
import dev.zerotermux.environment.data.GuestLookup
import dev.zerotermux.environment.data.GuestPathLookup
import dev.zerotermux.environment.data.defaultTermuxEnvironment
import dev.zerotermux.environment.data.termuxEnvDir
import dev.zerotermux.runtime.LaunchSpec
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicLong

/**
 * Where the Termux environment's `$PREFIX/..` (the `files` directory of the official package)
 * is in the guest. An environment's directory `environments/<id>` is that `files` directory on
 * the host, so a host path under it maps to the same relative path under this one.
 */
internal const val GUEST_FILES_DIR = "/data/data/com.termux/files"

/**
 * Where a program lives. A host path inside an environment maps as [environmentPathOf] says; a
 * guest path (`/data/data/com.termux/files/...`, the form other apps and the official packages
 * use) names the file in the default Termux environment, [defaultEnvironmentId], since that is
 * the environment those apps act in. Null when neither form applies.
 */
internal fun programPlace(environmentsDir: String, defaultEnvironmentId: Long?, canonicalPath: String): EnvironmentPath? {
    if (canonicalPath == GUEST_FILES_DIR || canonicalPath.startsWith("$GUEST_FILES_DIR/")) {
        val id = defaultEnvironmentId ?: return null
        val inside = canonicalPath.removePrefix(GUEST_FILES_DIR)
        return if (inside.length > 1) EnvironmentPath(id, canonicalPath) else null
    }
    return environmentPathOf(environmentsDir, canonicalPath)
}

/** The place of the program [executable] names, resolved against the default Termux environment for guest paths. */
internal fun placeOfProgram(context: Context, executable: String): EnvironmentPath? {
    val root = File(context.filesDir, "environments").canonicalPath
    val defaultId = defaultTermuxEnvironment(EnvironmentListing.backend(context).snapshot.value.environments)?.id
    return programPlace(root, defaultId, File(executable).canonicalPath)
}

/** The Termux environment requests act in when they name none: the one whose session was used last. */
internal fun defaultTermuxEnvironmentId(context: Context): Long? =
    defaultTermuxEnvironment(EnvironmentListing.backend(context).snapshot.value.environments)?.id

/**
 * Where a request's result goes: its PendingIntent first, then its result directory, the order
 * the official service uses. A request with neither has nowhere to report, so nothing is sent;
 * a directory that cannot be written is logged, since the caller has no other way to hear of it.
 */
internal class ResultDelivery(
    private val context: Context,
    private val pending: PendingIntent?,
    private val files: TermuxResultFiles?,
    private val environmentId: Long,
) {
    val expectsResult: Boolean get() = pending != null || files != null

    fun deliver(data: TermuxResultData, executable: String) {
        pending?.let { sendTermuxResult(context, it, data) }
        val request = files ?: return
        val lookup = GuestPathLookup(termuxEnvDir(context.filesDir, environmentId))
        val directory = resultDirectory(lookup, canonicalTermuxPath(request.directory))
        val error = directory.second
            ?: writeTermuxResultFiles(checkNotNull(directory.first), request, data, executableBasename(executable))
        if (error != null) Log.w(TAG, "the result of $executable could not be written: ${error.message}")
    }
}

/**
 * The directory a result is written to. Inside the environment's files it is created when it is
 * missing; anywhere else, shared storage for one, it has to exist already. The error text names
 * the directory as the official one does.
 */
internal fun resultDirectory(lookup: GuestPathLookup, guestPath: String): Pair<File?, TermuxResultError?> {
    val inside = guestPath == TermuxGuestPaths.FILES || guestPath.startsWith(TermuxGuestPaths.FILES + "/")
    val directory = if (inside) {
        when (val found = lookup.lookup(guestPath)) {
            is GuestLookup.Existing -> found.file
            is GuestLookup.Creatable, GuestLookup.Missing -> createGuestDirectories(lookup, guestPath)
            else -> null
        }
    } else {
        File(guestPath).takeIf { it.exists() }
    }
    val suffix = "\nResult Directory Absolute Path: \"$guestPath\""
    if (directory == null) {
        return null to TermuxResultError(150, "The result directory not found at path \"$guestPath\".$suffix", FILE_ERROR_TYPE)
    }
    if (!directory.isDirectory) {
        return null to TermuxResultError(154, "Non-directory file found at result directory path \"$guestPath\".$suffix", FILE_ERROR_TYPE)
    }
    if (!directory.canWrite()) {
        return null to TermuxResultError(
            403,
            "The result directory at path \"$guestPath\" is not writable. Permission Denied.$suffix",
            FILE_ERROR_TYPE,
        )
    }
    return directory to null
}

/** A host path inside a Termux environment, with the guest path of the same file. */
internal data class EnvironmentPath(val environmentId: Long, val guestPath: String)

/**
 * Maps [canonicalPath] (already symlink-resolved) to its environment and guest path. Null when
 * the path is not inside [environmentsDir], or names only the environment's own directory:
 * a program has to be inside an environment to run in it.
 */
internal fun environmentPathOf(environmentsDir: String, canonicalPath: String): EnvironmentPath? {
    val prefix = environmentsDir.trimEnd('/') + "/"
    if (!canonicalPath.startsWith(prefix)) return null
    val rest = canonicalPath.removePrefix(prefix)
    val id = rest.substringBefore('/').toLongOrNull()?.takeIf { it > 0 } ?: return null
    val inside = rest.substringAfter('/', missingDelimiterValue = "")
    if (inside.isEmpty()) return null
    return EnvironmentPath(id, "$GUEST_FILES_DIR/$inside")
}

/** The outcome of a background command: its exit code and the output it wrote, with the full lengths. */
internal data class TermuxCommandResult(
    val exitCode: Int,
    val stdout: String,
    val stdoutLength: Long,
    val stderr: String,
    val stderrLength: Long,
) {
    fun toData() = TermuxResultData(stdout = stdout, stderr = stderr, exitCode = exitCode)
}

private const val TAG = "TermuxExecution"

/**
 * Runs [spec] without a terminal and returns its exit code with stdout and stderr kept apart,
 * the way the official app shell reports them: output is read by lines, each line ends in `\n`
 * whatever ended it in the program, and only the last [outputLimit] characters are kept while
 * the lengths count everything. Blocks until the process ends; callers run it on an IO
 * dispatcher. The process gets the spec's variables only, like a session does.
 * [onOutputLine] gets every line with the name of its stream, for the request's log level.
 */
internal fun runBackgroundCommand(
    spec: LaunchSpec,
    outputLimit: Int = RESULT_TRANSACTION_LIMIT,
    stdin: String? = null,
    onOutputLine: ((stream: String, line: String) -> Unit)? = null,
    onStarted: (Process) -> Unit = {},
): TermuxCommandResult {
    val process = ProcessBuilder(listOf(spec.executable) + spec.arguments).apply {
        environment().clear()
        environment().putAll(spec.environment)
        directory(File(spec.workingDirectory))
    }.start()
    onStarted(process)
    val stdout = OutputCapture(process.inputStream, outputLimit) { onOutputLine?.invoke("stdout", it) }
    val stderr = OutputCapture(process.errorStream, outputLimit) { onOutputLine?.invoke("stderr", it) }
    stdout.start()
    stderr.start()
    process.outputStream.use { stream ->
        // No script means the command reads an empty stdin, not an open pipe it waits on.
        try {
            // The official service ends the text with a newline before it closes the pipe.
            val text = if (stdin.isNullOrEmpty()) spec.stdinScript else stdin + "\n"
            text?.let { stream.write(it.toByteArray(Charsets.UTF_8)) }
        } catch (e: IOException) {
            // The command exited before reading its script; its exit code is the answer, not this write.
            Log.w(TAG, "background command ${spec.executable} ended before its script was written", e)
        }
    }
    val exit = process.waitFor()
    stdout.join()
    stderr.join()
    return TermuxCommandResult(
        exitCode = exit,
        stdout = stdout.text(),
        stdoutLength = stdout.totalChars(),
        stderr = stderr.text(),
        stderrLength = stderr.totalChars(),
    )
}

/** The PendingIntent a caller put in [extra] to receive the result of its request; null when it sent none. */
internal fun termuxPendingResult(intent: Intent, extra: String): PendingIntent? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        intent.getParcelableExtra(extra, PendingIntent::class.java)
    } else {
        @Suppress("DEPRECATION")
        intent.getParcelableExtra(extra)
    }

/**
 * Drains one stream on its own thread so neither pipe fills while the other is read. Reads
 * lines like the official stream reader, keeps the last [limit] characters of them and counts
 * all of them.
 */
private class OutputCapture(
    private val input: InputStream,
    private val limit: Int,
    private val onLine: (String) -> Unit,
) {
    private val kept = StringBuilder()
    private val total = AtomicLong(0)
    private val thread = Thread {
        input.bufferedReader(Charsets.UTF_8).use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                onLine(line)
                total.addAndGet(line.length + 1L)
                synchronized(kept) {
                    kept.append(line).append('\n')
                    // Trimming at twice the limit keeps the cost per line constant.
                    if (kept.length > 2 * limit) kept.delete(0, kept.length - limit)
                }
            }
        }
    }

    fun start() = thread.start()

    fun join() = thread.join()

    fun totalChars(): Long = total.get()

    fun text(): String = synchronized(kept) { kept.substring(maxOf(0, kept.length - limit)) }
}
