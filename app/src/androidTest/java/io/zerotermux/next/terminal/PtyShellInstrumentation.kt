package io.zerotermux.next.terminal

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import android.util.Log
import io.zerotermux.next.runtime.LaunchSpec
import io.zerotermux.next.terminal.data.PtyProcess
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Instrumented check for [PtyProcess], run on a device or emulator with
 *
 *   adb shell am instrument -w io.zerotermux.next.test/io.zerotermux.next.terminal.PtyShellInstrumentation
 *
 * It is a bare [Instrumentation] on purpose: the project has no androidx.test
 * dependency, and this check needs none. A pass finishes with
 * INSTRUMENTATION_CODE: -1 and a "pty check passed" status line; a failure
 * reports the stack through logcat (tag PtyShellInstrumentation) and finishes
 * with INSTRUMENTATION_CODE: 0.
 */
class PtyShellInstrumentation : Instrumentation() {

    // A bare Instrumentation only reaches onStart once onCreate starts its thread.
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        try {
            runCheck()
            sendStatus(
                Activity.RESULT_OK,
                Bundle().apply {
                    putString(Instrumentation.REPORT_KEY_STREAMRESULT, "pty check passed")
                },
            )
            finish(Activity.RESULT_OK, Bundle())
        } catch (t: Throwable) {
            Log.e(TAG, "pty check failed", t)
            sendStatus(
                Activity.RESULT_CANCELED,
                Bundle().apply {
                    putString(
                        Instrumentation.REPORT_KEY_STREAMRESULT,
                        "pty check failed: ${t.message}\n${t.stackTraceToString()}",
                    )
                },
            )
            finish(Activity.RESULT_CANCELED, Bundle())
        }
    }

    private fun runCheck() {
        val spec = LaunchSpec(
            executable = "/system/bin/sh",
            arguments = listOf("-c", "echo hi; stty size"),
            environment = mapOf("TERM" to "xterm-256color"),
            workingDirectory = "/",
        )
        val transport = PtyProcess.start(spec, columns = 80, rows = 24)
        try {
            val text = runBlocking {
                withTimeout(TIMEOUT_MS) {
                    val out = StringBuilder()
                    transport.output.collect { out.append(String(it, Charsets.UTF_8)) }
                    // The output flow completes at hangup; wait for the reaper too.
                    transport.exitStatus.first { it != null }
                    out.toString()
                }
            }
            check("hi" in text) { "pty output is missing 'hi': $text" }
            check("24 80" in text) { "stty size did not report rows=24 cols=80: $text" }
            check(transport.exitStatus.value == 0) {
                "unexpected exit status: ${transport.exitStatus.value}"
            }
        } finally {
            transport.close()
        }
    }

    private companion object {
        const val TAG = "PtyShellInstrumentation"
        const val TIMEOUT_MS = 10_000L
    }
}
