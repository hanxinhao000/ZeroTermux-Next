package dev.zerotermux.terminal.data

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.util.Log
import dev.zerotermux.environment.data.EnvironmentListing
import dev.zerotermux.environment.data.defaultTermuxEnvironment
import dev.zerotermux.runtime.LaunchSpec
import java.io.ByteArrayOutputStream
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
)

/** Output kept per stream; the lengths still count everything written, as the official result does. */
internal const val TERMUX_OUTPUT_LIMIT = 512 * 1024

private const val TAG = "TermuxExecution"

/**
 * Runs [spec] without a terminal and returns its exit code with stdout and stderr kept apart,
 * the way a background command reports. Blocks until the process ends; callers run it on an
 * IO dispatcher. The process gets the spec's variables only, like a session does.
 */
internal fun runBackgroundCommand(
    spec: LaunchSpec,
    outputLimit: Int = TERMUX_OUTPUT_LIMIT,
    stdin: String? = null,
): TermuxCommandResult {
    val process = ProcessBuilder(listOf(spec.executable) + spec.arguments).apply {
        environment().clear()
        environment().putAll(spec.environment)
        directory(File(spec.workingDirectory))
    }.start()
    val stdout = OutputCapture(process.inputStream, outputLimit)
    val stderr = OutputCapture(process.errorStream, outputLimit)
    stdout.start()
    stderr.start()
    process.outputStream.use { stream ->
        // No script means the command reads an empty stdin, not an open pipe it waits on.
        try {
            (stdin ?: spec.stdinScript)?.let { stream.write(it.toByteArray(Charsets.UTF_8)) }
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
        stdoutLength = stdout.totalBytes(),
        stderr = stderr.text(),
        stderrLength = stderr.totalBytes(),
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

/** Sends [result] to the caller through its PendingIntent, in the `result` extra the official service uses. */
internal fun sendTermuxResult(context: Context, pending: PendingIntent, result: Bundle) {
    val intent = Intent().putExtra(TermuxServiceActions.RESULT_EXTRA, result)
    try {
        pending.send(context, 0, intent)
    } catch (e: PendingIntent.CanceledException) {
        Log.w(TAG, "the caller cancelled its result", e)
    }
}

/** The result of a background command in the official bundle form. */
internal fun termuxResultBundle(result: TermuxCommandResult): Bundle = Bundle().apply {
    putString("stdout", result.stdout)
    putLong("stdout_original_length", result.stdoutLength)
    putString("stderr", result.stderr)
    putLong("stderr_original_length", result.stderrLength)
    putInt("exitCode", result.exitCode)
    putInt("err", 0)
}

/** A request that did not run: the official `err` and `errmsg` fields carry the reason. */
internal fun termuxFailureBundle(reason: String): Bundle = Bundle().apply {
    putString("stdout", "")
    putLong("stdout_original_length", 0)
    putString("stderr", "")
    putLong("stderr_original_length", 0)
    putInt("exitCode", -1)
    putInt("err", 1)
    putString("errmsg", reason)
}

/**
 * Drains one stream on its own thread so neither pipe fills while the other is read. Keeps the
 * first [limit] bytes and counts the rest.
 */
private class OutputCapture(private val input: InputStream, private val limit: Int) {
    private val kept = ByteArrayOutputStream()
    private val total = AtomicLong(0)
    private val thread = Thread {
        val buffer = ByteArray(8192)
        input.use { stream ->
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                total.addAndGet(read.toLong())
                synchronized(kept) {
                    val room = limit - kept.size()
                    if (room > 0) kept.write(buffer, 0, minOf(room, read))
                }
            }
        }
    }

    fun start() = thread.start()

    fun join() = thread.join()

    fun totalBytes(): Long = total.get()

    fun text(): String = synchronized(kept) { String(kept.toByteArray(), Charsets.UTF_8) }
}
