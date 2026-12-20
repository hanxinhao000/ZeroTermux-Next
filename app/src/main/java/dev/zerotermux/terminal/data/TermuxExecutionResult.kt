package dev.zerotermux.terminal.data

import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/*
 * The result of a command a plugin or another app started, in the form the official Termux
 * service sends it (termux-app e61a5be: ResultSender, ResultData, ExecutionCommand). The codes,
 * the bundle keys and their types, the truncation and the file formats are the official ones,
 * so a caller written for the official app reads this one's results unchanged.
 */

/** The official error codes: `Activity.RESULT_OK` is "no error", `RESULT_FIRST_USER + 1` is "failed". */
internal const val ERRNO_SUCCESS = -1
internal const val ERRNO_CANCELLED = 0
internal const val ERRNO_FAILED = 2

internal const val ERROR_TYPE = "Error"
internal const val FILE_ERROR_TYPE = "FileUtils Error"
internal const val RESULT_SENDER_ERROR_TYPE = "ResultSender Error"

/** The most output bytes a PendingIntent result carries; the official transaction size limit. */
internal const val RESULT_TRANSACTION_LIMIT = 100 * 1024

/** One reason a command did not run or its result could not be delivered. */
internal data class TermuxResultError(
    val code: Int,
    val message: String,
    val type: String = ERROR_TYPE,
)

/** What a command produced: its output, its exit code once it ran, and every error met on the way. */
internal data class TermuxResultData(
    val stdout: String = "",
    val stderr: String = "",
    val exitCode: Int? = null,
    val errors: List<TermuxResultError> = emptyList(),
) {
    val failed: Boolean get() = errors.isNotEmpty()

    /** The code of the last error, or the success code. */
    val errCode: Int get() = errors.lastOrNull()?.code ?: ERRNO_SUCCESS

    fun withError(error: TermuxResultError) = copy(errors = errors + error)
}

/** A result for a request that never ran, carrying [message] as its error. */
internal fun termuxFailure(message: String, code: Int = ERRNO_FAILED, type: String = ERROR_TYPE): TermuxResultData =
    TermuxResultData(errors = listOf(TermuxResultError(code, message, type)))

internal fun termuxFailureOf(error: TermuxResultError): TermuxResultData = TermuxResultData(errors = listOf(error))

/**
 * Cuts [text] to [maxLength] characters the way the official service does: the end is kept,
 * unless [fromEnd] is set and the start is kept instead.
 */
internal fun truncatedOutput(text: String?, maxLength: Int, fromEnd: Boolean): String? {
    if (text == null) return null
    if (maxLength < 0 || text.length < maxLength) return text
    return if (fromEnd) text.substring(0, maxLength) else text.substring(text.length - maxLength)
}

/** The backtick-fenced form of [text] the official log and file formats use; [codeBlock] puts it on its own lines. */
internal fun markdownCode(text: String?, codeBlock: Boolean): String? {
    if (text == null) return null
    if (text.isEmpty()) return ""
    var longest = 0
    var run = 0
    for (c in text) {
        if (c == '`') run++ else run = 0
        if (run > longest) longest = run
    }
    val fence = "`".repeat(longest + if (codeBlock) 3 else 1)
    if (codeBlock) return "$fence\n$text\n$fence"
    val padded = (if (text.startsWith("`")) " $text" else text).let { if (it.endsWith("`")) "$it " else it }
    return "$fence$padded$fence"
}

/** One error as the official `Error.getErrorLogString` prints it, which is also what `errmsg` carries. */
internal fun errorLogString(error: TermuxResultError): String {
    val label = if (error.type == ERROR_TYPE) "Error Message" else "Error Message (${error.type})"
    return "Error Code: `${error.code}`\n$label:\n```\n${error.message}\n```\n"
}

internal fun errorsLogString(errors: List<TermuxResultError>): String = errors.joinToString("\n", transform = ::errorLogString)

/**
 * The extras of the result bundle, in the official key order and with the official types: the
 * output lengths are strings, `exitCode` is absent while the command has none, and `errmsg` is
 * null unless the command failed. Output is cut to the transaction limit, split in two when both
 * streams have text; the error text to a quarter of it, keeping its start.
 */
internal fun termuxResultFields(data: TermuxResultData): Map<String, Any?> {
    var stdout = data.stdout
    var stderr = data.stderr
    val stdoutLength = stdout.length.toString()
    val stderrLength = stderr.length.toString()
    val stdoutCut: String?
    val stderrCut: String?
    when {
        stderr.isEmpty() -> {
            stdoutCut = truncatedOutput(stdout, RESULT_TRANSACTION_LIMIT, fromEnd = false)
            stderrCut = null
        }
        stdout.isEmpty() -> {
            stdoutCut = null
            stderrCut = truncatedOutput(stderr, RESULT_TRANSACTION_LIMIT, fromEnd = false)
        }
        else -> {
            stdoutCut = truncatedOutput(stdout, RESULT_TRANSACTION_LIMIT / 2, fromEnd = false)
            stderrCut = truncatedOutput(stderr, RESULT_TRANSACTION_LIMIT / 2, fromEnd = false)
        }
    }
    if (stdoutCut != null && stdoutCut.length < stdout.length) stdout = stdoutCut
    if (stderrCut != null && stderrCut.length < stderr.length) stderr = stderrCut
    var errmsg = if (data.failed) errorsLogString(data.errors).ifEmpty { null } else null
    truncatedOutput(errmsg, RESULT_TRANSACTION_LIMIT / 4, fromEnd = true)?.let { errmsg = it }
    return linkedMapOf<String, Any?>(
        "stdout" to stdout,
        "stdout_original_length" to stdoutLength,
        "stderr" to stderr,
        "stderr_original_length" to stderrLength,
    ).apply {
        data.exitCode?.let { put("exitCode", it) }
        put("err", data.errCode)
        put("errmsg", errmsg)
    }
}

/** [termuxResultFields] as the Bundle the caller's PendingIntent receives under `result`. */
internal fun termuxResultBundle(data: TermuxResultData): Bundle = Bundle().apply {
    for ((key, value) in termuxResultFields(data)) {
        when (value) {
            is Int -> putInt(key, value)
            else -> putString(key, value as String?)
        }
    }
}

private const val TAG = "TermuxExecutionResult"

/** Sends [data] to the caller through its PendingIntent, as the official service does: the bundle in `result`, code `RESULT_OK`. */
internal fun sendTermuxResult(context: Context, pending: PendingIntent, data: TermuxResultData) {
    val intent = Intent().putExtra(TermuxServiceActions.RESULT_EXTRA, termuxResultBundle(data))
    try {
        pending.send(context, Activity.RESULT_OK, intent)
    } catch (e: PendingIntent.CanceledException) {
        Log.d(TAG, "the caller cancelled its result", e)
    }
}

/** The timestamp the official service puts in result file names. */
internal fun resultTimestamp(now: Date = Date()): String = SimpleDateFormat("yyyy.MM.dd_HH.mm.ss.SSS", Locale.US).format(now)

private fun resultSenderError(code: Int, message: String) = TermuxResultError(code, message, RESULT_SENDER_ERROR_TYPE)

private fun fileError(code: Int, message: String) = TermuxResultError(code, message, FILE_ERROR_TYPE)

/**
 * The text of a single result file, the official default formats unless the caller gave its
 * own `String.format` patterns. Null with an error when a pattern cannot be applied.
 */
private fun singleFileText(files: TermuxResultFiles, data: TermuxResultData): Pair<String?, TermuxResultError?> {
    val exitCode = data.exitCode?.toString().orEmpty()
    val errmsg = if (data.failed) errorsLogString(data.errors) else ""
    if (data.failed) {
        val format = files.errorFormat
        try {
            return if (format == null) {
                String.format(
                    FORMAT_FAILED,
                    markdownCode(data.errCode.toString(), false),
                    markdownCode(errmsg, true),
                    markdownCode(data.stdout, true),
                    markdownCode(data.stderr, true),
                    markdownCode(exitCode, false),
                ) to null
            } else {
                String.format(format, data.errCode, errmsg, data.stdout, data.stderr, exitCode) to null
            }
        } catch (e: java.util.IllegalFormatException) {
            return null to resultSenderError(102, "Formatting result error failed.\nException: ${e.message}")
        }
    }
    val format = files.outputFormat
    try {
        val text = when {
            format != null -> String.format(format, data.stdout, data.stderr, exitCode)
            data.stderr.isEmpty() && exitCode == "0" -> String.format(FORMAT_STDOUT, data.stdout)
            data.stderr.isEmpty() -> String.format(FORMAT_STDOUT_EXIT, data.stdout, markdownCode(exitCode, false))
            else -> String.format(
                FORMAT_STDOUT_STDERR_EXIT,
                markdownCode(data.stdout, true),
                markdownCode(data.stderr, true),
                markdownCode(exitCode, false),
            )
        }
        return text to null
    } catch (e: java.util.IllegalFormatException) {
        return null to resultSenderError(103, "Formatting result output failed.\nException: ${e.message}")
    }
}

private const val FORMAT_STDOUT = "%1\$s%n"
private const val FORMAT_STDOUT_EXIT = "%1\$s%n%n%n%nexit_code=%2\$s%n"
private const val FORMAT_STDOUT_STDERR_EXIT = "stdout=%n%1\$s%n%n%n%nstderr=%n%2\$s%n%n%n%nexit_code=%3\$s%n"
private const val FORMAT_FAILED =
    "err=%1\$s%n%n%n%nerrmsg=%n%2\$s%n%n%n%nstdout=%n%3\$s%n%n%n%nstderr=%n%4\$s%n%n%n%nexit_code=%5\$s%n"

/**
 * Writes the result into [directory] the way the official service does: one file when the
 * request asked for a single file, otherwise `stdout`, `stderr`, `exit_code` and `errmsg` files
 * with the request's suffix, and `err` last through a temporary file, so a caller that waits for
 * `err` finds everything else already written. [executableName] names the default single file.
 * Returns the error that stopped it, or null.
 */
internal fun writeTermuxResultFiles(
    directory: File,
    files: TermuxResultFiles,
    data: TermuxResultData,
    executableName: String,
    now: Date = Date(),
): TermuxResultError? {
    try {
        if (files.singleFile) {
            val basename = files.basename ?: "$executableName-${resultTimestamp(now)}.log"
            if (basename.isEmpty() || basename.contains("/")) {
                return resultSenderError(
                    100,
                    "The result file basename \"$basename\" is null, empty or contains forward slashes \"/\".",
                )
            }
            val (text, error) = singleFileText(files, data)
            if (error != null || text == null) return error
            val temporary = File(directory, "$basename-${resultTimestamp(now)}")
            temporary.writeText(text)
            moveReplacing(temporary, File(directory, basename))
            return null
        }
        val suffix = files.suffix.orEmpty()
        if (suffix.contains("/")) {
            return resultSenderError(101, "The result files suffix \"$suffix\" contains forward slashes \"/\".")
        }
        if (data.stdout.isNotEmpty()) File(directory, "stdout$suffix").writeText(data.stdout)
        if (data.stderr.isNotEmpty()) File(directory, "stderr$suffix").writeText(data.stderr)
        data.exitCode?.let { File(directory, "exit_code$suffix").writeText(it.toString()) }
        if (data.failed) {
            val errmsg = errorsLogString(data.errors)
            if (errmsg.isNotEmpty()) File(directory, "errmsg$suffix").writeText(errmsg)
        }
        val temporaryName = "err-${resultTimestamp(now)}" + if (suffix.isNotEmpty()) "-$suffix" else ""
        val temporary = File(directory, temporaryName)
        temporary.writeText(data.errCode.toString())
        moveReplacing(temporary, File(directory, "err$suffix"))
        return null
    } catch (e: IOException) {
        return fileError(FILE_WRITE_FAILED, "Writing the result file failed.\nException: ${e.message}")
    }
}

private const val FILE_WRITE_FAILED = 300

private fun moveReplacing(from: File, to: File) {
    if (to.exists() && !to.delete()) throw IOException("cannot replace ${to.name}")
    if (!from.renameTo(to)) throw IOException("cannot move ${from.name} to ${to.name}")
}
