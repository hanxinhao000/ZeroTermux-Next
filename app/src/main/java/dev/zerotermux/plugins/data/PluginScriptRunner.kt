package dev.zerotermux.plugins.data

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import dev.zerotermux.plugins.PluginRequest
import dev.zerotermux.plugins.PluginScriptResult
import dev.zerotermux.runtime.LaunchSpec

/**
 * Runs one plugin script call: spawns the engine [LaunchSpec], writes the
 * encoded request to the script's standard input and closes it, then collects
 * standard output (capped, killing the process past the cap) and the tail of
 * standard error in parallel. On timeout the process is destroyed, then forced
 * after a grace period.
 *
 * The process handling is plain JVM so unit tests can point a [LaunchSpec]
 * straight at `/bin/sh -c ...`.
 */
internal object PluginScriptRunner {

    private const val READ_BUFFER = 8 * 1024

    /**
     * Runs [request] under [spec]. [timeoutMs] must be positive; [maxOutput] is
     * the standard-output cap in bytes. A failure to spawn the process (missing
     * engine binary, bad working directory) throws [IOException] instead of
     * producing a [PluginScriptResult].
     */
    suspend fun run(
        spec: LaunchSpec,
        request: PluginRequest,
        timeoutMs: Long,
        maxOutput: Int = PluginScriptProtocol.DEFAULT_MAX_OUTPUT,
    ): PluginScriptResult {
        require(timeoutMs > 0) { "timeoutMs must be positive" }
        require(maxOutput > 0) { "maxOutput must be positive" }
        return withContext(Dispatchers.IO) {
            val process = ProcessBuilder(listOf(spec.executable) + spec.arguments)
                .apply {
                    environment().putAll(spec.environment)
                    directory(File(spec.workingDirectory))
                }
                .start()
            coroutineScope {
                val stdin = async { writeRequest(process.outputStream, request) }
                val stdout = async {
                    readStdout(process.inputStream, maxOutput) { process.destroyForcibly() }
                }
                val stderr = async { readStderr(process.errorStream) }

                val timedOut = !process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
                if (timedOut) {
                    process.destroy()
                    if (!process.waitFor(PluginScriptProtocol.KILL_GRACE_MS, TimeUnit.MILLISECONDS)) {
                        process.destroyForcibly()
                    }
                }
                process.waitFor()
                // The readers still drain what the script wrote before exiting; closing
                // the pipes now would cut that off. Only a grandchild still holding them
                // open keeps a reader waiting past the grace period, and then closing our
                // ends releases it.
                val drained = withTimeoutOrNull(PluginScriptProtocol.KILL_GRACE_MS) {
                    stdout.join()
                    stderr.join()
                }
                if (drained == null) {
                    runCatching { process.inputStream.close() }
                    runCatching { process.errorStream.close() }
                }
                stdin.await()
                val out = stdout.await()
                val err = stderr.await()
                PluginScriptProtocol.interpret(
                    exitCode = process.exitValue(),
                    timedOut = timedOut,
                    stdoutOverflowed = out.overflowed,
                    stdout = out.text,
                    stderrTail = err,
                )
            }
        }
    }

    /** Writes the request and closes standard input so the script sees end of file. */
    private fun writeRequest(stream: OutputStream, request: PluginRequest) {
        try {
            stream.use {
                it.write(PluginScriptProtocol.encodeRequest(request).toByteArray(StandardCharsets.UTF_8))
            }
        } catch (e: IOException) {
            // The script may exit before reading its request; its exit status and
            // standard error describe the failure better than a broken pipe does.
        }
    }

    private class Stdout(val text: String, val overflowed: Boolean)

    /**
     * Reads standard output up to [maxOutput] bytes. Past the cap the process is
     * killed through [onOverflow] and the partial output is discarded.
     */
    private fun readStdout(input: InputStream, maxOutput: Int, onOverflow: () -> Unit): Stdout {
        val buffer = ByteArrayOutputStream()
        val chunk = ByteArray(READ_BUFFER)
        var total = 0L
        while (true) {
            val read = try {
                input.read(chunk)
            } catch (e: IOException) {
                -1 // the stream was closed after the process died
            }
            if (read < 0) break
            total += read
            if (total > maxOutput) {
                onOverflow()
                return Stdout("", overflowed = true)
            }
            buffer.write(chunk, 0, read)
        }
        return Stdout(String(buffer.toByteArray(), StandardCharsets.UTF_8), overflowed = false)
    }

    /** Reads standard error, keeping only the last [PluginScriptProtocol.STDERR_TAIL_BYTES]. */
    private fun readStderr(input: InputStream): String {
        val buffer = ByteArrayOutputStream()
        val chunk = ByteArray(READ_BUFFER)
        while (true) {
            val read = try {
                input.read(chunk)
            } catch (e: IOException) {
                -1
            }
            if (read < 0) break
            buffer.write(chunk, 0, read)
            if (buffer.size() > PluginScriptProtocol.STDERR_TAIL_BYTES) {
                val all = buffer.toByteArray()
                buffer.reset()
                buffer.write(all, all.size - PluginScriptProtocol.STDERR_TAIL_BYTES, PluginScriptProtocol.STDERR_TAIL_BYTES)
            }
        }
        return String(buffer.toByteArray(), StandardCharsets.UTF_8)
    }
}
