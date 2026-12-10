package dev.zerotermux.app

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PluginKind
import dev.zerotermux.plugins.PluginRun
import dev.zerotermux.plugins.PluginRunMode
import dev.zerotermux.plugins.PluginRunProgress
import dev.zerotermux.plugins.PluginRunResult
import dev.zerotermux.plugins.PluginRunState
import dev.zerotermux.plugins.ScriptFailureKind

class PluginRunsTest {

    private fun run(
        id: String,
        state: PluginRunState = PluginRunState.Running,
        mode: PluginRunMode = PluginRunMode.Background,
        result: PluginRunResult? = null,
    ) = PluginRun(
        id = id,
        pluginId = "dev.example.mirror",
        contributionId = "switch",
        environmentId = 7,
        kind = PluginKind.Action,
        mode = mode,
        title = LocalizedText(mapOf("en" to "Switch mirror", "zh" to "切换镜像")),
        sessionId = if (mode == PluginRunMode.Session) 42L else null,
        startedAt = 1_700_000_000_000,
        progress = PluginRunProgress.Fraction(0.4),
        status = "working",
        state = state,
        finishedAt = result?.let { 1_700_000_060_000 },
    )

    @Test
    fun codecRoundTripsEveryFieldAndResult() {
        val results = listOf(
            PluginRunResult.Succeeded(message = "done", open = "https://example.com"),
            PluginRunResult.Failed(ScriptFailureKind.Timeout, "slow", null),
            PluginRunResult.Failed(null, "denied", "vnc://host:1"),
            PluginRunResult.Cancelled,
            PluginRunResult.Interrupted,
            PluginRunResult.SessionEnded(exitCode = 0),
            PluginRunResult.SessionEnded(exitCode = null),
        )
        for (result in results) {
            val original = run(
                "run-1",
                state = PluginRunState.Finished(result),
                result = result,
            )
            val decoded = PluginRunRecordCodec.decode(PluginRunRecordCodec.encode(mapOf("run-1" to original)))
            assertEquals(mapOf("run-1" to original), decoded)
        }
    }

    @Test
    fun codecKeepsSessionRunsApartFromBackgroundOnes() {
        val session = run(
            "run-2",
            state = PluginRunState.Finished(PluginRunResult.SessionEnded(3)),
            mode = PluginRunMode.Session,
            result = PluginRunResult.SessionEnded(3),
        )
        val decoded = PluginRunRecordCodec.decode(PluginRunRecordCodec.encode(mapOf("run-2" to session)))
        val restored = decoded.getValue("run-2")
        assertEquals(PluginRunMode.Session, restored.mode)
        assertEquals(42L, restored.sessionId)
        assertEquals(PluginRunResult.SessionEnded(3), (restored.state as PluginRunState.Finished).result)
    }

    @Test
    fun codecMarksStillRunningRecordsInterrupted() {
        // The run's process died with the app: on the next launch it reads as interrupted,
        // which the interface shows apart from a cancelled or failed run.
        val raw = PluginRunRecordCodec.encode(
            mapOf(
                "run-3" to run("run-3"),
                "run-4" to run("run-4", state = PluginRunState.Finished(PluginRunResult.Cancelled)),
            ),
        )
        val decoded = PluginRunRecordCodec.decode(raw)
        assertEquals(
            PluginRunResult.Interrupted,
            (decoded.getValue("run-3").state as PluginRunState.Finished).result,
        )
        assertEquals(
            PluginRunResult.Cancelled,
            (decoded.getValue("run-4").state as PluginRunState.Finished).result,
        )
    }

    @Test
    fun codecDecodesCorruptDataToEmpty() {
        assertTrue(PluginRunRecordCodec.decode(null).isEmpty())
        assertTrue(PluginRunRecordCodec.decode("not json").isEmpty())
        assertTrue(PluginRunRecordCodec.decode("{}").isEmpty())
    }

    @Test
    fun codecToleratesMissingOptionalFields() {
        // Records written before a field existed still decode: no title, no progress,
        // no status, and a finished run without finishedAt.
        val raw = JSONArray().put(
            JSONObject()
                .put("id", "run-5")
                .put("pluginId", "dev.example.mirror")
                .put("contributionId", "info")
                .put("environmentId", 3)
                .put("kind", "info")
                .put("state", "finished")
                .put("startedAt", 1L)
                .put("result", JSONObject().put("type", "succeeded")),
        ).toString()
        val restored = PluginRunRecordCodec.decode(raw).getValue("run-5")
        assertNull(restored.title)
        assertEquals(PluginRunProgress.Unknown, restored.progress)
        assertNull(restored.status)
        assertNull(restored.sessionId)
        assertEquals(
            PluginRunResult.Succeeded(null, null),
            (restored.state as PluginRunState.Finished).result,
        )
    }
}
