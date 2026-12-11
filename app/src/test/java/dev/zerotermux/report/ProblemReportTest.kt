package dev.zerotermux.report

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentFailure
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RootfsInstall
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeSupport
import dev.zerotermux.environment.SuDiagnostics
import dev.zerotermux.environment.SuFailureKind
import dev.zerotermux.environment.SuStep
import dev.zerotermux.ssh.RemoteSystem
import dev.zerotermux.ssh.SshConnectException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProblemReportTest {

    private fun report(
        kind: ProblemKind = ProblemKind.Crash,
        code: String = "java.lang.IllegalStateException",
        stack: String? = "java.lang.IllegalStateException: boom\n\tat dev.zerotermux.Foo.bar(Foo.kt:12)",
    ) = ProblemReport(
        kind = kind,
        code = code,
        occurredAt = 1_700_000_000_000L,
        device = DeviceInfo("Google", "Pixel 8", "15", 35),
        app = AppInfo("0.1", 1, "debug"),
        environment = ReportEnvironment("proot", "debian", null),
        phase = null,
        stack = stack,
    )

    @Test
    fun `toJson carries the format version and every field`() {
        val json = report().toJson()
        val obj = JSONObject(json)
        assertEquals(PROBLEM_REPORT_FORMAT, obj.getString("format"))
        assertEquals(PROBLEM_REPORT_SCHEMA, obj.getInt("schema"))
        assertEquals("crash", obj.getString("kind"))
        assertEquals("java.lang.IllegalStateException", obj.getString("code"))
        assertEquals(1_700_000_000_000L, obj.getLong("occurredAt"))
        assertEquals("Pixel 8", obj.getJSONObject("device").getString("model"))
        assertEquals(35, obj.getJSONObject("device").getInt("sdk"))
        assertEquals("0.1", obj.getJSONObject("app").getString("versionName"))
        assertEquals("proot", obj.getJSONObject("environment").getString("runtime"))
        assertTrue(obj.getString("stack").contains("Foo.kt:12"))
    }

    @Test
    fun `optional fields stay out of the json when absent`() {
        val json = report(stack = null).copy(environment = null).toJson()
        val obj = JSONObject(json)
        assertFalse(obj.has("environment"))
        assertFalse(obj.has("stack"))
        assertFalse(obj.has("phase"))
    }

    @Test
    fun `parseProblemReport round-trips a stored report`() {
        val original = report(kind = ProblemKind.Install, code = "install.download", stack = null)
            .copy(phase = "download")
        val parsed = parseProblemReport(original.toJson())
        assertEquals(original.kind, parsed?.kind)
        assertEquals(original.code, parsed?.code)
        assertEquals(original.occurredAt, parsed?.occurredAt)
        assertEquals(original.device, parsed?.device)
        assertEquals(original.app, parsed?.app)
        assertEquals(original.environment, parsed?.environment)
        assertEquals(original.phase, parsed?.phase)
        assertNull(parsed?.stack)
    }

    @Test
    fun `plugin fields round-trip`() {
        val plugin = report(kind = ProblemKind.Plugin, code = "plugin.timeout", stack = null)
            .copy(plugin = ReportPlugin("dev.example.tool", "1.2.0", "restart"))
        val pluginJson = JSONObject(plugin.toJson())
        assertEquals("plugin", pluginJson.getString("kind"))
        assertEquals("dev.example.tool", pluginJson.getJSONObject("plugin").getString("id"))
        assertEquals("restart", pluginJson.getJSONObject("plugin").getString("action"))
        assertEquals(plugin.plugin, parseProblemReport(plugin.toJson())?.plugin)

    }

    @Test
    fun `drafts build their codes from the failure`() {
        assertEquals("sync.remote.webdav", syncReportDraft("remote", "webdav").code)
        assertEquals("ai.malformed", aiReportDraft("malformed").code)
        assertEquals("data.environments_unreadable", environmentRecordsReportDraft().code)
    }

    @Test
    fun `parseProblemReport rejects foreign or broken payloads`() {
        assertNull(parseProblemReport(""))
        assertNull(parseProblemReport("not json"))
        assertNull(parseProblemReport(JSONObject().put("format", "other").toString()))
        assertNull(
            parseProblemReport(
                report().toJson().let { JSONObject(it).put("schema", 99).toString() }
            )
        )
        assertNull(
            parseProblemReport(
                JSONObject(report().toJson()).put("code", "").toString()
            )
        )
    }

    // region sanitization

    @Test
    fun `sanitize removes configured sensitive values before anything else`() {
        val text = "connect to 192.168.1.20 as deploy failed; see https://192.168.1.20:8443/x"
        val out = sanitizeReportText(text, listOf("192.168.1.20", "deploy"))
        assertFalse(out.contains("192.168.1.20"))
        assertFalse(out.contains("deploy"))
        assertTrue(out.contains("<url>"))
    }

    @Test
    fun `sanitize strips urls credentials paths ips and tokens`() {
        val text = """
            java.lang.RuntimeException: GET https://user:pw@example.com/a/b?token=abc123 failed
            	at dev.zerotermux.sync.data.SftpSyncStore.fetch(SftpSyncStore.kt:88)
            	password=hunter2 token=abcdef0123456789 Authorization: Bearer sekrit.token.value
            	file /data/user/0/dev.zerotermux/files/rootfs/etc/os-release missing
            	remote 10.0.0.7:2222 key C:\Users\me\.ssh\id_ed25519
            	blob 0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef
        """.trimIndent()
        val out = sanitizeReportText(text, emptyList())
        assertFalse(out.contains("example.com"))
        assertFalse(out.contains("hunter2"))
        assertFalse(out.contains("abcdef0123456789"))
        assertFalse(out.contains("sekrit"))
        assertFalse(out.contains("/data/user"))
        assertFalse(out.contains("10.0.0.7"))
        assertFalse(out.contains("C:\\Users"))
        assertFalse(out.contains("0123456789abcdef0123456789abcdef"))
        // What a report needs stays: the exception, the code location, the key name.
        assertTrue(out.contains("java.lang.RuntimeException"))
        assertTrue(out.contains("SftpSyncStore.kt:88"))
        assertTrue(out.contains("password="))
        assertTrue(out.contains("token="))
        assertTrue(out.contains("Authorization: Bearer"))
    }

    @Test
    fun `sanitize keeps the credential key and redacts only its value`() {
        val out = sanitizeReportText("pwd = 's3cret value' next", emptyList())
        assertTrue(out.startsWith("pwd = "))
        assertFalse(out.contains("s3cret"))
    }

    @Test
    fun `sanitize does not eat ordinary words or short values`() {
        val text = "at dev.zerotermux.Foo.bar(Foo.kt:12) Token bucket api version 1.2.3"
        val out = sanitizeReportText(text, listOf("ab"))
        assertEquals(text, out)
    }

    @Test
    fun `boundStackTrace caps runaway traces`() {
        val long = (1..500).joinToString("\n") { "\tat dev.zerotermux.Foo.f$it(Foo.kt:$it)" }
        val bounded = boundStackTrace(long)
        assertTrue(bounded.lines().size <= STACK_MAX_LINES + 1)
        assertTrue(bounded.endsWith("…"))
        val huge = "x".repeat(STACK_MAX_CHARS + 100)
        assertTrue(boundStackTrace(huge).length <= STACK_MAX_CHARS + 2)
    }

    // endregion

    // region drafts

    private fun environment(
        failure: EnvironmentFailure? = null,
        runtime: RuntimeKind = RuntimeKind.PRoot,
        distribution: Distribution = Distribution.Debian,
        rootfsDistribution: String? = "debian",
    ) = LinuxEnvironment(
        id = 7,
        distribution = distribution,
        runtime = runtime,
        storage = "internal",
        status = EnvironmentStatus.Failed,
        customName = "my box",
        failure = failure,
        rootfs = rootfsDistribution?.let {
            dev.zerotermux.environment.RootfsSource(
                itemId = "debian-13",
                url = "rootfs/debian-13.tar.xz",
                sha256 = "0".repeat(64),
                size = 1,
                chunkSize = null,
                chunkSha256 = emptyList(),
                format = "zerotermux-rootfs",
                compression = "xz",
                distribution = it,
                release = "trixie",
                installedSize = 1,
            )
        },
    )

    @Test
    fun `environment draft maps each failure to a stable code`() {
        assertEquals(
            "install.download",
            environmentReportDraft(environment(EnvironmentFailure.Install.Download)).code,
        )
        assertEquals(
            "install.space",
            environmentReportDraft(environment(EnvironmentFailure.Install.Space)).code,
        )
        assertEquals(
            "start.check.not_rooted",
            environmentReportDraft(environment(EnvironmentFailure.RuntimeCheck(RuntimeSupport.NotRooted))).code,
        )
        assertEquals(
            "start.no_response",
            environmentReportDraft(environment(failure = null)).code,
        )
        val draft = environmentReportDraft(environment(EnvironmentFailure.Install.Files))
        assertEquals(ProblemKind.Install, draft.kind)
        assertEquals("proot", draft.runtime)
        assertEquals("debian", draft.distribution)
    }

    @Test
    fun `environment draft carries su diagnostics for a chroot check failure`() {
        val su = SuDiagnostics(
            step = SuStep.Check,
            kind = SuFailureKind.ExitedNonZero,
            suPath = "/system/bin/su",
            exitCode = 1,
            output = "su: permission denied\nuid=0(root) would be here",
        )
        val draft = environmentReportDraft(
            environment(
                EnvironmentFailure.RuntimeCheck(RuntimeSupport.RootRefused, su),
                runtime = RuntimeKind.Chroot,
            ),
        )
        assertEquals("start.check.root_refused", draft.code)
        assertEquals(
            ReportDetail(
                step = "check",
                kind = "exit_nonzero",
                su = "/system/bin/su",
                exit = 1,
                output = su.output,
            ),
            draft.detail,
        )
        // The detail survives the wire format and the stored-report read-back.
        val wire = report(kind = ProblemKind.Start, code = draft.code, stack = null)
            .copy(environment = ReportEnvironment("chroot", "debian", null), detail = draft.detail)
            .toJson()
        val detail = JSONObject(wire).getJSONObject("detail")
        assertEquals("check", detail.getString("step"))
        assertEquals("exit_nonzero", detail.getString("kind"))
        assertEquals("/system/bin/su", detail.getString("su"))
        assertEquals(1, detail.getInt("exit"))
        assertEquals(su.output, detail.getString("output"))
        assertEquals(draft.detail, parseProblemReport(wire)?.detail)
        // Failures without su diagnostics — and non-chroot checks — send no detail.
        assertNull(
            environmentReportDraft(
                environment(EnvironmentFailure.RuntimeCheck(RuntimeSupport.NotRooted)),
            ).detail,
        )
        assertNull(
            environmentReportDraft(
                environment(
                    EnvironmentFailure.RuntimeCheck(RuntimeSupport.RootFailed),
                    runtime = RuntimeKind.Chroot,
                ),
            ).detail,
        )
    }

    @Test
    fun `environment draft carries root manager name when manager grant is required`() {
        val draft = environmentReportDraft(
            environment(
                EnvironmentFailure.RuntimeCheck(RuntimeSupport.RootManagerGrantRequired("KernelSU")),
                runtime = RuntimeKind.Chroot,
            ),
        )
        assertEquals("start.check.root_manager_grant_required", draft.code)
        assertEquals(
            ReportDetail(
                step = "check",
                kind = null,
                su = null,
                exit = null,
                output = null,
                manager = "KernelSU",
            ),
            draft.detail,
        )
        val wire = report(kind = ProblemKind.Start, code = draft.code, stack = null)
            .copy(environment = ReportEnvironment("chroot", "debian", null), detail = draft.detail)
            .toJson()
        val detail = JSONObject(wire).getJSONObject("detail")
        assertEquals("check", detail.getString("step"))
        assertEquals("KernelSU", detail.getString("manager"))
        assertEquals(draft.detail, parseProblemReport(wire)?.detail)
    }

    @Test
    fun `install draft carries phase runtime and distribution`() {
        val draft = installReportDraft(
            EnvironmentFailure.Install.Verify,
            RootfsInstall.Phase.Unpack,
            RuntimeKind.ChrootNg,
            "alpine",
        )
        assertEquals("install.verify", draft.code)
        assertEquals("unpack", draft.phase)
        assertEquals("chroot-ng", draft.runtime)
        assertEquals("alpine", draft.distribution)
    }

    @Test
    fun `interrupted download draft matches a real download failure`() {
        val draft = interruptedDownloadDraft(RuntimeKind.PRoot, "ubuntu")
        assertEquals(ProblemKind.Install, draft.kind)
        assertEquals("install.download", draft.code)
        assertEquals("download", draft.phase)
        assertEquals("proot", draft.runtime)
        assertEquals("ubuntu", draft.distribution)
    }

    @Test
    fun `ssh draft maps connection kinds and keeps only the system id`() {
        val system = RemoteSystem("debian", "Debian GNU/Linux 13")
        assertEquals(
            "ssh.auth_failed",
            sshReportDraft(SshConnectException.Kind.AuthFailed, system).code,
        )
        assertEquals(
            "ssh.host_key_refused",
            sshReportDraft(SshConnectException.Kind.HostKeyRefused, null).code,
        )
        assertEquals("ssh.disconnect", sshReportDraft(null, system).code)
        val draft = sshReportDraft(SshConnectException.Kind.Session, system)
        assertEquals(ProblemKind.Ssh, draft.kind)
        assertEquals("debian", draft.system)
    }

    @Test
    fun `crash draft uses the exception class as code and keeps the trace`() {
        val failure = IllegalStateException("boom")
        val draft = crashReportDraft(failure)
        assertEquals(ProblemKind.Crash, draft.kind)
        assertEquals("java.lang.IllegalStateException", draft.code)
        assertTrue(draft.stack!!.contains("IllegalStateException"))
        // The assembled report sanitizes the trace.
        val assembled = ProblemReport(
            kind = draft.kind,
            code = draft.code,
            occurredAt = draft.occurredAt,
            device = DeviceInfo("m", "m", "15", 35),
            app = AppInfo("0.1", 1, "debug"),
            stack = boundStackTrace(sanitizeReportText(draft.stack!!, listOf("secret-host"))),
        )
        assertTrue(assembled.stack!!.isNotBlank())
    }

    @Test
    fun `runtime ids match the documented wire names`() {
        assertEquals("proot", runtimeReportId(RuntimeKind.PRoot))
        assertEquals("chroot-ng", runtimeReportId(RuntimeKind.ChrootNg))
        assertEquals("chroot", runtimeReportId(RuntimeKind.Chroot))
        assertEquals("termux", runtimeReportId(RuntimeKind.Termux))
        assertEquals("avf", runtimeReportId(RuntimeKind.Avf))
    }

    // endregion
}
