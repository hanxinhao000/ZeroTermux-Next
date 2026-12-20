package dev.zerotermux.mcp.data

import dev.zerotermux.access.AccessLevel
import dev.zerotermux.access.AccessPermission
import dev.zerotermux.access.AccessScope
import dev.zerotermux.access.AccessZone
import dev.zerotermux.ai.AiApproval
import dev.zerotermux.mcp.McpCaller
import dev.zerotermux.mcp.McpCommandResult
import dev.zerotermux.mcp.McpCommandSource
import dev.zerotermux.mcp.McpFailReason
import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.mcp.McpPluginTool
import dev.zerotermux.mcp.McpProgressSink
import dev.zerotermux.mcp.McpReply
import dev.zerotermux.mcp.McpRuntimeProfile
import dev.zerotermux.mcp.McpToolError
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Zone levels, object scopes, per-item list filtering, the confirmation gate and
 * plugin-tool routing — the permission half of `tools/list` and `tools/call`.
 */
class McpToolsPermissionTest {

    private val fullAccess = FakeData.caller(AccessPermission(fullAccess = true))

    private fun callTool(
        handler: McpRequestHandler,
        caller: McpCaller,
        name: String,
        args: JSONObject = JSONObject(),
    ): JSONObject {
        val reply = post(
            handler, caller, "tools/call",
            FakeData.callParams(name, args),
            methodHeader = "tools/call", nameHeader = name,
        ) as McpReply.Json
        assertEquals(200, reply.status)
        return reply.json().result()
    }

    private fun toolNames(handler: McpRequestHandler, caller: McpCaller): List<String> {
        val reply = post(handler, caller, "tools/list") as McpReply.Json
        assertEquals(200, reply.status)
        val tools = reply.json().result().getJSONArray("tools")
        return (0 until tools.length()).map { tools.getJSONObject(it).getString("name") }
    }

    private fun structuredError(result: JSONObject): JSONObject =
        result.getJSONObject("structuredContent").getJSONObject("error")

    // -- maintenance -------------------------------------------------------------------

    @Test
    fun changingToolsAnswerBusyWhileTheAppRestoresItsData() {
        var reason: String? = "All data is being exported or imported."
        val envOps = FakeEnvironmentOps(environments = listOf(FakeData.environment(1)))
        val handler = fakeHandler(fakeBackend(environments = envOps, maintenance = { reason }))

        val start = callTool(handler, fullAccess, "environments/start", JSONObject().put("environmentId", 1))
        assertTrue(start.getBoolean("isError"))
        val error = structuredError(start)
        assertEquals("busy", error.optString("reason", error.optString("kind")))
        assertFalse(envOps.calls.any { it.startsWith("environments.start") })

        val create = callTool(handler, fullAccess, "environments/create", JSONObject().put("distribution", "debian"))
        assertTrue(create.getBoolean("isError"))

        // Reading stays possible, so a client can see why it waits.
        val list = callTool(handler, fullAccess, "environments/list")
        assertFalse(list.getBoolean("isError"))

        reason = null
        val after = callTool(handler, fullAccess, "environments/start", JSONObject().put("environmentId", 1))
        assertFalse(after.getBoolean("isError"))
    }

    // -- zone levels and object scopes ------------------------------------------------

    @Test
    fun outOfScopeEnvironmentIsDeniedBeforeTheBackend() {
        val envOps = FakeEnvironmentOps(
            environments = listOf(FakeData.environment(1), FakeData.environment(2)),
            details = mapOf(1L to FakeData.details(1), 2L to FakeData.details(2)),
        )
        val handler = fakeHandler(fakeBackend(environments = envOps))
        val scoped = FakeData.caller(
            AccessPermission(
                zones = mapOf(AccessZone.Environments to AccessLevel.Manage),
                environments = AccessScope.Selected(setOf(1L)),
            ),
        )

        val denied = callTool(handler, scoped, "environments/details", JSONObject().put("environmentId", 2))
        assertTrue(denied.getBoolean("isError"))
        assertEquals("permission_denied", structuredError(denied).getString("kind"))
        assertFalse(envOps.calls.any { it.startsWith("environments.details") })

        val allowed = callTool(handler, scoped, "environments/details", JSONObject().put("environmentId", 1))
        assertFalse(allowed.getBoolean("isError"))
        assertTrue(envOps.calls.contains("environments.details:1"))
    }

    @Test
    fun deleteAllChecksEveryIdAgainstTheScope() {
        val envOps = FakeEnvironmentOps(
            environments = listOf(FakeData.environment(1), FakeData.environment(2)),
        )
        val handler = fakeHandler(fakeBackend(environments = envOps))
        val scoped = FakeData.caller(
            AccessPermission(
                zones = mapOf(AccessZone.Environments to AccessLevel.Manage),
                environments = AccessScope.Selected(setOf(1L)),
            ),
        )

        val mixed = callTool(
            handler, scoped, "environments/delete-all",
            JSONObject().put("environmentIds", JSONArray().put(1).put(2)),
        )
        assertTrue(mixed.getBoolean("isError"))
        assertEquals("permission_denied", structuredError(mixed).getString("kind"))
        assertFalse(envOps.calls.any { it.startsWith("environments.deleteAll") })

        val inside = callTool(
            handler, scoped, "environments/delete-all",
            JSONObject().put("environmentIds", JSONArray().put(1)),
        )
        assertFalse(inside.getBoolean("isError"))
        assertTrue(envOps.calls.contains("environments.deleteAll:[1]"))
    }

    @Test
    fun fullAccessBypassesZonesAndScopes() {
        val settingsOps = FakeSettingsOps()
        val handler = fakeHandler(fakeBackend(settings = settingsOps))
        val result = callTool(handler, fullAccess, "settings/modify", JSONObject().put("bellVibrate", false))
        assertFalse(result.getBoolean("isError"))
        assertTrue(settingsOps.calls.contains("settings.modify"))
    }

    @Test
    fun sessionListAndCallsFollowTheObjectScopes() {
        val sessions = FakeSessionOps(
            sessions = listOf(
                FakeData.envSession("7", environmentId = 1),
                FakeData.envSession("8", environmentId = 2),
                FakeData.sshSession("ssh-home", hostId = "home"),
                FakeData.sshSession("ssh-work", hostId = "work"),
            ),
        )
        val handler = fakeHandler(fakeBackend(sessions = sessions))
        val scoped = FakeData.caller(
            AccessPermission(
                zones = mapOf(AccessZone.Sessions to AccessLevel.Operate),
                environments = AccessScope.Selected(setOf(1L)),
                sshHosts = AccessScope.Selected(setOf("home")),
                approval = AiApproval.None,
            ),
        )

        val list = callTool(handler, scoped, "sessions/list")
        val visible = list.getJSONObject("structuredContent").getJSONArray("sessions")
        val ids = (0 until visible.length()).map { visible.getJSONObject(it).getString("id") }
        assertEquals(listOf("7", "ssh-home"), ids)
        assertEquals("2 sessions", list.getJSONArray("content").getJSONObject(0).getString("text"))

        for (denied in listOf("8", "ssh-work")) {
            val result = callTool(handler, scoped, "sessions/screen", JSONObject().put("sessionId", denied))
            assertTrue("$denied must be denied", result.getBoolean("isError"))
            assertEquals("permission_denied", structuredError(result).getString("kind"))
        }
        assertFalse(sessions.calls.any { it.startsWith("sessions.screen") })

        val allowed = callTool(handler, scoped, "sessions/screen", JSONObject().put("sessionId", "7"))
        assertFalse(allowed.getBoolean("isError"))
        assertTrue(sessions.calls.contains("sessions.screen:7"))
    }

    @Test
    fun environmentListFiltersByScopeAndReportsVisibleCount() {
        val envOps = FakeEnvironmentOps(
            environments = listOf(
                FakeData.environment(1),
                FakeData.environment(2),
                FakeData.environment(3),
            ),
        )
        val handler = fakeHandler(fakeBackend(environments = envOps))
        val scoped = FakeData.caller(
            AccessPermission(
                zones = mapOf(AccessZone.Environments to AccessLevel.ReadOnly),
                environments = AccessScope.Selected(setOf(1L, 3L)),
            ),
        )

        val list = callTool(handler, scoped, "environments/list")
        assertFalse(list.getBoolean("isError"))
        val visible = list.getJSONObject("structuredContent").getJSONArray("environments")
        val ids = (0 until visible.length()).map { visible.getJSONObject(it).getLong("id") }
        assertEquals(listOf(1L, 3L), ids)
        assertEquals("2 environments", list.getJSONArray("content").getJSONObject(0).getString("text"))
    }

    @Test
    fun sshListFiltersByScopeAndReportsVisibleCount() {
        val ssh = FakeSshOps(hosts = listOf(FakeData.host("home"), FakeData.host("work")))
        val handler = fakeHandler(fakeBackend(ssh = ssh))
        val scoped = FakeData.caller(
            AccessPermission(
                zones = mapOf(AccessZone.Ssh to AccessLevel.ReadOnly),
                sshHosts = AccessScope.Selected(setOf("home")),
            ),
        )

        val list = callTool(handler, scoped, "ssh/list")
        assertFalse(list.getBoolean("isError"))
        val visible = list.getJSONObject("structuredContent").getJSONArray("hosts")
        val ids = (0 until visible.length()).map { visible.getJSONObject(it).getString("id") }
        assertEquals(listOf("home"), ids)
        assertEquals("1 hosts", list.getJSONArray("content").getJSONObject(0).getString("text"))
    }

    @Test
    fun sshConnectFollowsTheHostScope() {
        val ssh = FakeSshOps(hosts = listOf(FakeData.host("home"), FakeData.host("work")))
        val handler = fakeHandler(fakeBackend(ssh = ssh))
        val scoped = FakeData.caller(
            AccessPermission(
                zones = mapOf(AccessZone.Ssh to AccessLevel.Operate),
                sshHosts = AccessScope.Selected(setOf("home")),
            ),
        )

        val denied = callTool(handler, scoped, "ssh/connect", JSONObject().put("hostId", "work"))
        assertTrue(denied.getBoolean("isError"))
        assertEquals("permission_denied", structuredError(denied).getString("kind"))
        assertFalse(ssh.calls.any { it.startsWith("ssh.connect") })

        val allowed = callTool(handler, scoped, "ssh/connect", JSONObject().put("hostId", "home"))
        assertFalse(allowed.getBoolean("isError"))
        assertTrue(ssh.calls.contains("ssh.connect:home"))
    }

    @Test
    fun sshSaveAndDeleteFollowHostScopeAndZoneLevels() {
        val ssh = FakeSshOps(hosts = listOf(FakeData.host("home"), FakeData.host("work")))
        val handler = fakeHandler(fakeBackend(ssh = ssh))
        val operate = FakeData.caller(
            AccessPermission(
                zones = mapOf(AccessZone.Ssh to AccessLevel.Operate),
                sshHosts = AccessScope.Selected(setOf("home")),
            ),
        )

        // Operate allows creating new hosts and editing in-scope hosts, but not out-of-scope or delete.
        val deniedEdit = callTool(
            handler, operate, "ssh/save",
            JSONObject().put("id", "work").put("address", "10.0.0.2").put("username", "root"),
        )
        assertTrue(deniedEdit.getBoolean("isError"))
        assertEquals("permission_denied", structuredError(deniedEdit).getString("kind"))

        val allowedEdit = callTool(
            handler, operate, "ssh/save",
            JSONObject().put("id", "home").put("address", "10.0.0.1").put("username", "me"),
        )
        assertFalse(allowedEdit.getBoolean("isError"))
        assertTrue(ssh.calls.contains("ssh.saveHost:home"))

        val allowedCreate = callTool(
            handler, operate, "ssh/save",
            JSONObject().put("address", "10.0.0.3").put("username", "me"),
        )
        assertFalse(allowedCreate.getBoolean("isError"))
        assertTrue(ssh.calls.contains("ssh.saveHost:new"))

        val deniedDeleteLevel = callTool(handler, operate, "ssh/delete", JSONObject().put("hostId", "home"))
        assertTrue(deniedDeleteLevel.getBoolean("isError"))
        assertEquals("permission_denied", structuredError(deniedDeleteLevel).getString("kind"))

        val manage = FakeData.caller(
            AccessPermission(
                zones = mapOf(AccessZone.Ssh to AccessLevel.Manage),
                sshHosts = AccessScope.Selected(setOf("home")),
            ),
        )
        val deniedDeleteScope = callTool(handler, manage, "ssh/delete", JSONObject().put("hostId", "work"))
        assertTrue(deniedDeleteScope.getBoolean("isError"))
        assertEquals("permission_denied", structuredError(deniedDeleteScope).getString("kind"))

        val allowedDelete = callTool(handler, manage, "ssh/delete", JSONObject().put("hostId", "home"))
        assertFalse(allowedDelete.getBoolean("isError"))
        assertTrue(ssh.calls.contains("ssh.deleteHost:home"))
    }

    @Test
    fun sshKeyToolsFollowZoneLevels() {
        val ssh = FakeSshOps()
        val handler = fakeHandler(fakeBackend(ssh = ssh))
        val readOnly = FakeData.caller(AccessPermission(zones = mapOf(AccessZone.Ssh to AccessLevel.ReadOnly)))
        val operate = FakeData.caller(AccessPermission(zones = mapOf(AccessZone.Ssh to AccessLevel.Operate)))
        val manage = FakeData.caller(AccessPermission(zones = mapOf(AccessZone.Ssh to AccessLevel.Manage)))

        assertFalse(callTool(handler, readOnly, "ssh/keys").getBoolean("isError"))
        assertTrue(callTool(handler, readOnly, "ssh/save-key", JSONObject().put("name", "k")).getBoolean("isError"))

        val created = callTool(handler, operate, "ssh/save-key", JSONObject().put("name", "k"))
        assertFalse(created.getBoolean("isError"))
        val keyId = created.getJSONObject("structuredContent").getString("id")
        assertTrue(callTool(handler, operate, "ssh/delete-key", JSONObject().put("keyId", keyId)).getBoolean("isError"))

        val deleted = callTool(handler, manage, "ssh/delete-key", JSONObject().put("keyId", keyId))
        assertFalse(deleted.getBoolean("isError"))
        assertTrue(ssh.calls.contains("ssh.deleteKey:$keyId"))
    }

    @Test
    fun unresolvableTargetFailsClosed() = runBlocking {
        // A session list that cannot be read must not degrade to "unscoped":
        // the call fails instead of checking nothing.
        val broken = object : FakeSessionOps() {
            override suspend fun list() =
                McpOpResult.Failed(McpToolError.Failed(McpFailReason.Unavailable, "backend down"))
        }
        val handler = fakeHandler(fakeBackend(sessions = broken))
        val result = callTool(
            handler, fullAccess, "sessions/screen", JSONObject().put("sessionId", "7"),
        )
        assertTrue(result.getBoolean("isError"))
        val error = structuredError(result)
        assertEquals("failed", error.getString("kind"))
        assertEquals("unavailable", error.getString("reason"))
    }

    @Test
    fun unknownSessionIsNotFound() {
        val sessions = FakeSessionOps(sessions = listOf(FakeData.envSession("7", 1)))
        val handler = fakeHandler(fakeBackend(sessions = sessions))
        val result = callTool(handler, fullAccess, "sessions/screen", JSONObject().put("sessionId", "nope"))
        assertTrue(result.getBoolean("isError"))
        assertEquals("not_found", structuredError(result).getString("kind"))
    }

    // -- the confirmation gate ----------------------------------------------------------

    @Test
    fun gatedCommandWaitsForThePersonAndDenialStopsIt() = runBlocking {
        val gate = McpConfirmationGate()
        val sessions = FakeSessionOps(sessions = listOf(FakeData.envSession("7", 1)))
        val handler = fakeHandler(fakeBackend(sessions = sessions, gate = gate))
        val caller = FakeData.caller(
            AccessPermission(
                zones = mapOf(AccessZone.Sessions to AccessLevel.Operate),
                approval = AiApproval.Every,
            ),
        )
        val args = JSONObject().put("sessionId", "7").put("command", "rm -rf /tmp/x")

        val deferred = async {
            rpc(
                handler, caller, "tools/call",
                FakeData.callParams("sessions/run-command", args),
                methodHeader = "tools/call", nameHeader = "sessions/run-command",
            )
        }
        val pending = withTimeout(5_000) { gate.pending.first { it.isNotEmpty() } }.single()
        assertEquals("rm -rf /tmp/x", pending.command)
        assertEquals("svc1", pending.serviceId)
        assertEquals("Test Service", pending.serviceName)
        assertEquals("7", pending.sessionKey)
        assertEquals(1L, pending.environmentId)

        gate.answer(pending.id, run = false)
        val reply = deferred.await() as McpReply.Json
        val result = reply.json().result()
        assertTrue(result.getBoolean("isError"))
        assertEquals("user_denied", structuredError(result).getString("kind"))
        assertFalse(sessions.calls.any { it.startsWith("sessions.runCommand") })
        assertTrue(gate.pending.value.isEmpty())
    }

    @Test
    fun approvedCommandRunsAndMarksItsSource() = runBlocking {
        val gate = McpConfirmationGate()
        val sessions = FakeSessionOps(sessions = listOf(FakeData.envSession("7", 1)))
        val handler = fakeHandler(fakeBackend(sessions = sessions, gate = gate))
        val caller = FakeData.caller(
            AccessPermission(
                zones = mapOf(AccessZone.Sessions to AccessLevel.Operate),
                approval = AiApproval.Every,
            ),
        )
        val args = JSONObject().put("sessionId", "7").put("command", "apt upgrade")

        val deferred = async {
            rpc(
                handler, caller, "tools/call",
                FakeData.callParams("sessions/run-command", args),
                methodHeader = "tools/call", nameHeader = "sessions/run-command",
            )
        }
        val pending = withTimeout(5_000) { gate.pending.first { it.isNotEmpty() } }.single()
        gate.answer(pending.id, run = true)

        val reply = deferred.await() as McpReply.Json
        val result = reply.json().result()
        assertFalse(result.getBoolean("isError"))
        assertTrue(sessions.calls.any { it.startsWith("sessions.runCommand:7:apt upgrade") })
        assertEquals("svc1", sessions.lastCommandSource?.serviceId)
        assertEquals("Test Service", sessions.lastCommandSource?.serviceName)
    }

    @Test
    fun readOnlyCommandSkipsTheGate() {
        val gate = McpConfirmationGate()
        val sessions = FakeSessionOps(sessions = listOf(FakeData.envSession("7", 1)))
        val handler = fakeHandler(fakeBackend(sessions = sessions, gate = gate))
        val caller = FakeData.caller(
            AccessPermission(
                zones = mapOf(AccessZone.Sessions to AccessLevel.Operate),
                approval = AiApproval.ReadOnly,
            ),
        )
        val args = JSONObject().put("sessionId", "7").put("command", "ls")
        val result = callTool(handler, caller, "sessions/run-command", args)
        assertFalse(result.getBoolean("isError"))
        assertTrue(gate.pending.value.isEmpty())
        assertTrue(sessions.calls.any { it.startsWith("sessions.runCommand") })
    }

    @Test
    fun sendKeysEveryApprovalConfirmsEnterAndDenialStopsIt() = runBlocking {
        val gate = McpConfirmationGate()
        val sessions = FakeSessionOps(sessions = listOf(FakeData.envSession("7", 1)))
        val handler = fakeHandler(fakeBackend(sessions = sessions, gate = gate))
        val caller = FakeData.caller(
            AccessPermission(
                zones = mapOf(AccessZone.Sessions to AccessLevel.Operate),
                approval = AiApproval.Every,
            ),
        )
        val args = JSONObject()
            .put("sessionId", "7")
            .put(
                "keys",
                JSONArray()
                    .put(JSONObject().put("type", "text").put("text", "ls"))
                    .put(JSONObject().put("type", "key").put("key", "enter")),
            )

        val deniedDeferred = async {
            rpc(
                handler, caller, "tools/call",
                FakeData.callParams("sessions/send-keys", args),
                methodHeader = "tools/call", nameHeader = "sessions/send-keys",
            )
        }
        val deniedPending = withTimeout(5_000) { gate.pending.first { it.isNotEmpty() } }.single()
        assertEquals("ls", deniedPending.command)
        gate.answer(deniedPending.id, run = false)

        val deniedResult = (deniedDeferred.await() as McpReply.Json).json().result()
        assertTrue(deniedResult.getBoolean("isError"))
        assertEquals("user_denied", structuredError(deniedResult).getString("kind"))
        assertFalse(sessions.calls.any { it.startsWith("sessions.sendKeys") })

        val allowedDeferred = async {
            rpc(
                handler, caller, "tools/call",
                FakeData.callParams("sessions/send-keys", args),
                methodHeader = "tools/call", nameHeader = "sessions/send-keys",
            )
        }
        val allowedPending = withTimeout(5_000) { gate.pending.first { it.isNotEmpty() } }.single()
        assertEquals("ls", allowedPending.command)
        gate.answer(allowedPending.id, run = true)

        val allowedResult = (allowedDeferred.await() as McpReply.Json).json().result()
        assertFalse(allowedResult.getBoolean("isError"))
        assertTrue(sessions.calls.contains("sessions.sendKeys:7:2"))
    }

    @Test
    fun sendKeysReadOnlySkipsSafeCommandAndGatesNewlinesAndControlChars() = runBlocking {
        val gate = McpConfirmationGate()
        val sessions = FakeSessionOps(sessions = listOf(FakeData.envSession("7", 1)))
        val handler = fakeHandler(fakeBackend(sessions = sessions, gate = gate))
        val caller = FakeData.caller(
            AccessPermission(
                zones = mapOf(AccessZone.Sessions to AccessLevel.Operate),
                approval = AiApproval.ReadOnly,
            ),
        )

        val safeArgs = JSONObject()
            .put("sessionId", "7")
            .put(
                "keys",
                JSONArray()
                    .put(JSONObject().put("type", "text").put("text", "ls"))
                    .put(JSONObject().put("type", "key").put("key", "enter")),
            )
        val safeResult = callTool(handler, caller, "sessions/send-keys", safeArgs)
        assertFalse(safeResult.getBoolean("isError"))
        assertTrue(gate.pending.value.isEmpty())
        assertTrue(sessions.calls.contains("sessions.sendKeys:7:2"))

        val newlineArgs = JSONObject()
            .put("sessionId", "7")
            .put("keys", JSONArray().put(JSONObject().put("type", "text").put("text", "rm -rf /tmp/x\n")))
        val newlineDeferred = async {
            rpc(
                handler, caller, "tools/call",
                FakeData.callParams("sessions/send-keys", newlineArgs),
                methodHeader = "tools/call", nameHeader = "sessions/send-keys",
            )
        }
        val newlinePending = withTimeout(5_000) { gate.pending.first { it.isNotEmpty() } }.single()
        assertEquals("rm -rf /tmp/x", newlinePending.command)
        gate.answer(newlinePending.id, run = false)
        val newlineResult = (newlineDeferred.await() as McpReply.Json).json().result()
        assertTrue(newlineResult.getBoolean("isError"))
        assertEquals("user_denied", structuredError(newlineResult).getString("kind"))

        val controlArgs = JSONObject()
            .put("sessionId", "7")
            .put("keys", JSONArray().put(JSONObject().put("type", "text").put("text", "echo hi\u0003")))
        val controlDeferred = async {
            rpc(
                handler, caller, "tools/call",
                FakeData.callParams("sessions/send-keys", controlArgs),
                methodHeader = "tools/call", nameHeader = "sessions/send-keys",
            )
        }
        val controlPending = withTimeout(5_000) { gate.pending.first { it.isNotEmpty() } }.single()
        assertEquals("echo hi\u0003", controlPending.command)
        gate.answer(controlPending.id, run = false)
        val controlResult = (controlDeferred.await() as McpReply.Json).json().result()
        assertTrue(controlResult.getBoolean("isError"))
        assertEquals("user_denied", structuredError(controlResult).getString("kind"))
    }

    @Test
    fun sendKeysSplitAcrossTwoCallsGatesSecondEnter() = runBlocking {
        val gate = McpConfirmationGate()
        val sessions = FakeSessionOps(sessions = listOf(FakeData.envSession("7", 1)))
        val handler = fakeHandler(fakeBackend(sessions = sessions, gate = gate))
        val caller = FakeData.caller(
            AccessPermission(
                zones = mapOf(AccessZone.Sessions to AccessLevel.Operate),
                approval = AiApproval.ReadOnly,
            ),
        )

        val textOnly = JSONObject()
            .put("sessionId", "7")
            .put("keys", JSONArray().put(JSONObject().put("type", "text").put("text", "rm -rf /tmp/x")))
        val firstResult = callTool(handler, caller, "sessions/send-keys", textOnly)
        assertFalse(firstResult.getBoolean("isError"))
        assertTrue(gate.pending.value.isEmpty())
        assertEquals(1, sessions.calls.count { it.startsWith("sessions.sendKeys") })

        val enterOnly = JSONObject()
            .put("sessionId", "7")
            .put("keys", JSONArray().put(JSONObject().put("type", "key").put("key", "enter")))
        val deniedDeferred = async {
            rpc(
                handler, caller, "tools/call",
                FakeData.callParams("sessions/send-keys", enterOnly),
                methodHeader = "tools/call", nameHeader = "sessions/send-keys",
            )
        }
        val pending = withTimeout(5_000) { gate.pending.first { it.isNotEmpty() } }.single()
        assertEquals("rm -rf /tmp/x", pending.command)
        gate.answer(pending.id, run = false)

        val deniedResult = (deniedDeferred.await() as McpReply.Json).json().result()
        assertTrue(deniedResult.getBoolean("isError"))
        assertEquals("user_denied", structuredError(deniedResult).getString("kind"))
        assertEquals(1, sessions.calls.count { it.startsWith("sessions.sendKeys") })

        val approvedDeferred = async {
            rpc(
                handler, caller, "tools/call",
                FakeData.callParams("sessions/send-keys", enterOnly),
                methodHeader = "tools/call", nameHeader = "sessions/send-keys",
            )
        }
        val pendingRetry = withTimeout(5_000) { gate.pending.first { it.isNotEmpty() } }.single()
        assertEquals("rm -rf /tmp/x", pendingRetry.command)
        gate.answer(pendingRetry.id, run = true)

        val approvedResult = (approvedDeferred.await() as McpReply.Json).json().result()
        assertFalse(approvedResult.getBoolean("isError"))
        assertEquals(2, sessions.calls.count { it.startsWith("sessions.sendKeys") })
    }

    @Test
    fun toolExceptionBecomesGenericFailureAndIsLogged() {
        val logs = mutableListOf<Pair<String, Throwable>>()
        val sessions = object : FakeSessionOps(listOf(FakeData.envSession("7", 1))) {
            override suspend fun runCommand(
                sessionKey: String,
                command: String,
                timeoutMs: Long,
                source: McpCommandSource,
                progress: McpProgressSink?,
            ): McpOpResult<McpCommandResult> = throw RuntimeException("pty host died")
        }
        val handler = fakeHandler(
            fakeBackend(sessions = sessions),
            McpErrorLog { message, error -> logs += message to error },
        )
        val caller = FakeData.caller(
            AccessPermission(
                zones = mapOf(AccessZone.Sessions to AccessLevel.Operate),
                approval = AiApproval.ReadOnly,
            ),
        )
        val args = JSONObject().put("sessionId", "7").put("command", "ls")
        val result = callTool(handler, caller, "sessions/run-command", args)

        // The client gets the generic failure; the exception text stays in the log.
        assertTrue(result.getBoolean("isError"))
        val error = structuredError(result)
        assertEquals("failed", error.getString("kind"))
        assertEquals(McpFailReason.Unknown.wireName, error.getString("reason"))
        assertFalse(result.toString().contains("pty host died"))
        val (message, thrown) = logs.single()
        assertTrue(message.contains("sessions/run-command"))
        assertTrue(message.contains("svc1"))
        assertEquals("pty host died", thrown.message)
    }

    // -- plugin tools ---------------------------------------------------------------------

    @Test
    fun pluginToolsAreNamespacedListedAndRouted() {
        val provider = FakePluginToolProvider(
            tools = listOf(
                McpPluginTool(
                    pluginId = "demo.plugin", name = "deploy", title = null,
                    description = "Deploys the app", inputSchema = JSONObject().put("type", "object"),
                ),
            ),
        )
        val handler = fakeHandler(fakeBackend(pluginTools = provider))
        val caller = FakeData.caller(
            AccessPermission(zones = mapOf(AccessZone.Plugins to AccessLevel.Operate)),
        )

        val names = toolNames(handler, caller)
        assertTrue("plugin.demo.plugin.deploy" in names)

        val result = callTool(handler, caller, "plugin.demo.plugin.deploy")
        assertFalse(result.getBoolean("isError"))
        assertEquals("plugin demo.plugin says hi", result.getJSONArray("content").getJSONObject(0).getString("text"))
        assertTrue(provider.calls.contains("pluginTools.call:plugin.demo.plugin.deploy"))
    }

    @Test
    fun pluginToolsHideAndDenyWithoutThePluginsZone() {
        val provider = FakePluginToolProvider(
            tools = listOf(
                McpPluginTool(
                    pluginId = "demo.plugin", name = "deploy", title = null,
                    description = "Deploys the app", inputSchema = JSONObject().put("type", "object"),
                ),
            ),
        )
        val handler = fakeHandler(fakeBackend(pluginTools = provider))
        val caller = FakeData.caller(
            AccessPermission(zones = mapOf(AccessZone.Environments to AccessLevel.Manage)),
        )

        assertFalse("plugin.demo.plugin.deploy" in toolNames(handler, caller))

        val result = callTool(handler, caller, "plugin.demo.plugin.deploy")
        assertTrue(result.getBoolean("isError"))
        assertEquals("permission_denied", structuredError(result).getString("kind"))
        assertFalse(provider.calls.any { it.startsWith("pluginTools.call") })
    }

    // -- settings ---------------------------------------------------------------------------

    @Test
    fun emptySettingsPatchIsInvalid() {
        val settingsOps = FakeSettingsOps()
        val handler = fakeHandler(fakeBackend(settings = settingsOps))
        val result = callTool(handler, fullAccess, "settings/modify", JSONObject())
        assertTrue(result.getBoolean("isError"))
        val error = structuredError(result)
        assertEquals("failed", error.getString("kind"))
        assertEquals("invalid-argument", error.getString("reason"))
        assertFalse(settingsOps.calls.contains("settings.modify"))
    }

    @Test
    fun syncSettingsToolsUseSettingsZoneLevels() {
        val syncOps = FakeSyncOps()
        val handler = fakeHandler(fakeBackend(sync = syncOps))
        val syncOnly = FakeData.caller(AccessPermission(zones = mapOf(AccessZone.Sync to AccessLevel.Operate)))
        val settingsReadOnly = FakeData.caller(AccessPermission(zones = mapOf(AccessZone.Settings to AccessLevel.ReadOnly)))
        val settingsOperate = FakeData.caller(AccessPermission(zones = mapOf(AccessZone.Settings to AccessLevel.Operate)))

        // sync/settings and sync/configure live under Settings, not Sync.
        assertFalse("sync/settings" in toolNames(handler, syncOnly))
        assertFalse("sync/configure" in toolNames(handler, syncOnly))
        assertTrue("sync/settings" in toolNames(handler, settingsReadOnly))
        assertFalse("sync/configure" in toolNames(handler, settingsReadOnly))
        assertTrue("sync/configure" in toolNames(handler, settingsOperate))

        val readAllowed = callTool(handler, settingsReadOnly, "sync/settings")
        assertFalse(readAllowed.getBoolean("isError"))
        assertTrue(syncOps.calls.contains("sync.settings"))

        val writeDenied = callTool(
            handler,
            settingsReadOnly,
            "sync/configure",
            JSONObject().put("autoSync", true),
        )
        assertTrue(writeDenied.getBoolean("isError"))
        assertEquals("permission_denied", structuredError(writeDenied).getString("kind"))

        val writeEmpty = callTool(handler, settingsOperate, "sync/configure", JSONObject())
        assertTrue(writeEmpty.getBoolean("isError"))
        assertEquals("invalid-argument", structuredError(writeEmpty).getString("reason"))

        val writeAllowed = callTool(
            handler,
            settingsOperate,
            "sync/configure",
            JSONObject().put("autoSync", true),
        )
        assertFalse(writeAllowed.getBoolean("isError"))
        assertTrue(syncOps.calls.contains("sync.configure"))
    }

    @Test
    fun everyZoneHasAtLeastOneAllowedAndDeniedTool() {
        val cases = listOf(
            Triple(AccessZone.Environments, "environments/list", JSONObject()),
            Triple(AccessZone.Sessions, "sessions/list", JSONObject()),
            Triple(AccessZone.Files, "files/list", JSONObject().put("environmentId", 1).put("path", "/")),
            Triple(AccessZone.Ssh, "ssh/list", JSONObject()),
            Triple(AccessZone.Plugins, "plugins/list", JSONObject()),
            Triple(AccessZone.Sync, "sync/status", JSONObject()),
            Triple(AccessZone.RuntimeProfiles, "profiles/list", JSONObject()),
            Triple(AccessZone.Settings, "settings/read", JSONObject()),
        )
        for ((zone, toolName, args) in cases) {
            val handler = fakeHandler(
                fakeBackend(
                    environments = FakeEnvironmentOps(environments = listOf(FakeData.environment(1))),
                ),
            )
            val allowedCaller = FakeData.caller(
                AccessPermission(zones = mapOf(zone to AccessLevel.ReadOnly)),
            )
            val allowed = callTool(handler, allowedCaller, toolName, args)
            assertFalse("$toolName should succeed with $zone ReadOnly", allowed.getBoolean("isError"))

            val deniedCaller = FakeData.caller(AccessPermission())
            val denied = callTool(handler, deniedCaller, toolName, args)
            assertTrue("$toolName should be denied without $zone", denied.getBoolean("isError"))
            assertEquals("permission_denied", structuredError(denied).getString("kind"))
        }
    }

    @Test
    fun profilesDeleteRequiresManageLevel() = runBlocking {
        val custom = McpRuntimeProfile(
            id = "custom-1",
            runtime = "proot",
            name = "Custom",
            builtIn = false,
            sharedStorage = true,
            binds = emptyList(),
            dns = emptyList(),
            fakeRoot = true,
            isolate = false,
            memoryLimitMb = null,
            cpuLimitPercent = null,
            hostname = null,
            readOnlyRoot = false,
        )
        val profileOps = FakeProfileOps(profiles = listOf(custom))
        val handler = fakeHandler(fakeBackend(profiles = profileOps))
        val args = JSONObject().put("profileId", "custom-1")

        val operateCaller = FakeData.caller(
            AccessPermission(zones = mapOf(AccessZone.RuntimeProfiles to AccessLevel.Operate)),
        )
        val denied = callTool(handler, operateCaller, "profiles/delete", args)
        assertTrue(denied.getBoolean("isError"))
        assertEquals("permission_denied", structuredError(denied).getString("kind"))
        assertTrue(profileOps.calls.isEmpty())

        val manageCaller = FakeData.caller(
            AccessPermission(zones = mapOf(AccessZone.RuntimeProfiles to AccessLevel.Manage)),
        )
        val allowed = callTool(handler, manageCaller, "profiles/delete", args)
        assertFalse(allowed.getBoolean("isError"))
        assertTrue(profileOps.calls.contains("profiles.delete:custom-1"))
    }

    @Test
    fun profilesSaveAcceptsOmittedIdAndReturnsGeneratedProfile() = runBlocking {
        val profileOps = FakeProfileOps()
        val handler = fakeHandler(fakeBackend(profiles = profileOps))
        val operateCaller = FakeData.caller(
            AccessPermission(zones = mapOf(AccessZone.RuntimeProfiles to AccessLevel.Operate)),
        )
        val profileJson = JSONObject()
            .put("runtime", "proot")
            .put("name", "Fresh profile")
            .put("sharedStorage", true)
            .put("binds", JSONArray())
            .put("dns", JSONArray())
            .put("fakeRoot", true)
            .put("isolate", false)
            .put("readOnlyRoot", false)

        val result = callTool(handler, operateCaller, "profiles/save", JSONObject().put("profile", profileJson))
        assertFalse(result.getBoolean("isError"))
        val saved = result.getJSONObject("structuredContent").getJSONObject("profile")
        assertTrue(saved.getString("id").isNotBlank())
        assertEquals("Fresh profile", saved.getString("name"))
    }

    @Test
    fun fullAccessStillConfirmsSensitiveCommands() = runBlocking {
        val gate = McpConfirmationGate()
        val sessions = FakeSessionOps(sessions = listOf(FakeData.envSession("7", 1)))
        val handler = fakeHandler(fakeBackend(sessions = sessions, gate = gate))
        val args = JSONObject().put("sessionId", "7").put("command", "cat ~/.ssh/id_rsa")

        val deferred = async {
            rpc(
                handler, fullAccess, "tools/call",
                FakeData.callParams("sessions/run-command", args),
                methodHeader = "tools/call", nameHeader = "sessions/run-command",
            )
        }
        val pending = withTimeout(5_000) { gate.pending.first { it.isNotEmpty() } }.single()
        assertEquals("cat ~/.ssh/id_rsa", pending.command)
        gate.answer(pending.id, run = false)

        val reply = deferred.await() as McpReply.Json
        val result = reply.json().result()
        assertTrue(result.getBoolean("isError"))
        assertEquals("user_denied", structuredError(result).getString("kind"))
        assertFalse(sessions.calls.any { it.startsWith("sessions.runCommand") })
    }

    @Test
    fun pluginUiToolsCheckZoneLevelsAndEnvironmentScope() {
        val pluginOps = FakePluginOps()
        val handler = fakeHandler(
            fakeBackend(
                environments = FakeEnvironmentOps(environments = listOf(FakeData.environment(1), FakeData.environment(2))),
                plugins = pluginOps,
            ),
        )
        val readOnly = FakeData.caller(
            AccessPermission(
                zones = mapOf(AccessZone.Plugins to AccessLevel.ReadOnly),
                environments = AccessScope.Selected(setOf(1L)),
            ),
        )

        val names = toolNames(handler, readOnly)
        assertTrue(names.contains("plugins/contributions"))
        assertTrue(names.contains("plugins/ui-open"))
        assertFalse(names.contains("plugins/ui-submit"))

        val contrib = callTool(handler, readOnly, "plugins/contributions")
        assertFalse(contrib.getBoolean("isError"))
        assertTrue(pluginOps.calls.contains("plugins.contributions"))

        val openAllowed = callTool(
            handler, readOnly, "plugins/ui-open",
            JSONObject().put("pluginId", "dev.example.p").put("targetId", "main").put("environmentId", 1),
        )
        assertFalse(openAllowed.getBoolean("isError"))
        assertTrue(pluginOps.calls.contains("plugins.uiOpen:dev.example.p:main:1"))

        val openOutOfScope = callTool(
            handler, readOnly, "plugins/ui-open",
            JSONObject().put("pluginId", "dev.example.p").put("targetId", "main").put("environmentId", 2),
        )
        assertTrue(openOutOfScope.getBoolean("isError"))
        assertEquals("permission_denied", structuredError(openOutOfScope).getString("kind"))

        val submitDenied = callTool(
            handler, readOnly, "plugins/ui-submit",
            JSONObject()
                .put("pluginId", "dev.example.p")
                .put("targetId", "main")
                .put("environmentId", 1)
                .put("component", "save"),
        )
        assertTrue(submitDenied.getBoolean("isError"))
        assertEquals("permission_denied", structuredError(submitDenied).getString("kind"))

        val operate = FakeData.caller(
            AccessPermission(
                zones = mapOf(AccessZone.Plugins to AccessLevel.Operate),
                environments = AccessScope.Selected(setOf(1L)),
            ),
        )
        assertTrue(toolNames(handler, operate).contains("plugins/ui-submit"))
        val submitAllowed = callTool(
            handler, operate, "plugins/ui-submit",
            JSONObject()
                .put("pluginId", "dev.example.p")
                .put("targetId", "main")
                .put("environmentId", 1)
                .put("component", "save"),
        )
        assertFalse(submitAllowed.getBoolean("isError"))
        assertTrue(pluginOps.calls.contains("plugins.uiSubmit:dev.example.p:main:1:save"))
    }

    @Test
    fun aiSettingsToolsGateReadOnlyAndOperate() {
        val aiOps = FakeAiOps()
        val handler = fakeHandler(fakeBackend(ai = aiOps))
        val readOnly = FakeData.caller(AccessPermission(zones = mapOf(AccessZone.Settings to AccessLevel.ReadOnly)))
        val operate = FakeData.caller(AccessPermission(zones = mapOf(AccessZone.Settings to AccessLevel.Operate)))

        assertFalse(callTool(handler, readOnly, "ai/read").getBoolean("isError"))
        assertFalse(callTool(handler, readOnly, "ai/check").getBoolean("isError"))
        assertFalse(callTool(handler, readOnly, "ai/models").getBoolean("isError"))

        val deniedModify = callTool(handler, readOnly, "ai/modify", JSONObject().put("enabled", false))
        assertTrue(deniedModify.getBoolean("isError"))
        assertEquals("permission_denied", structuredError(deniedModify).getString("kind"))
        assertFalse(aiOps.calls.contains("ai.modify"))

        assertFalse(callTool(handler, operate, "ai/modify", JSONObject().put("enabled", false)).getBoolean("isError"))
        assertTrue(aiOps.calls.contains("ai.modify"))
    }

    @Test
    fun aiChatToolsRespectSessionScopeAndLevel() {
        val aiOps = FakeAiOps()
        val sessions = FakeSessionOps(sessions = listOf(FakeData.envSession("10", 1), FakeData.envSession("20", 2)))
        val handler = fakeHandler(fakeBackend(sessions = sessions, ai = aiOps))
        val readOnly = FakeData.caller(
            AccessPermission(
                zones = mapOf(AccessZone.Sessions to AccessLevel.ReadOnly),
                environments = AccessScope.Selected(setOf(1L)),
            ),
        )
        val operate = FakeData.caller(
            AccessPermission(
                zones = mapOf(AccessZone.Sessions to AccessLevel.Operate),
                environments = AccessScope.Selected(setOf(1L)),
            ),
        )

        assertFalse(callTool(handler, readOnly, "ai/chat-history", JSONObject().put("sessionId", "10")).getBoolean("isError"))
        val outOfScope = callTool(handler, readOnly, "ai/chat-history", JSONObject().put("sessionId", "20"))
        assertTrue(outOfScope.getBoolean("isError"))
        assertEquals("permission_denied", structuredError(outOfScope).getString("kind"))

        val deniedSend = callTool(handler, readOnly, "ai/chat-send", JSONObject().put("sessionId", "10").put("text", "hi"))
        assertTrue(deniedSend.getBoolean("isError"))
        assertEquals("permission_denied", structuredError(deniedSend).getString("kind"))

        assertFalse(callTool(handler, operate, "ai/chat-send", JSONObject().put("sessionId", "10").put("text", "hi")).getBoolean("isError"))
        assertFalse(callTool(handler, operate, "ai/chat-answer", JSONObject().put("sessionId", "10").put("approved", true)).getBoolean("isError"))
        val outOfScopeSend = callTool(handler, operate, "ai/chat-send", JSONObject().put("sessionId", "20").put("text", "hi"))
        assertTrue(outOfScopeSend.getBoolean("isError"))
        assertEquals("permission_denied", structuredError(outOfScopeSend).getString("kind"))
    }
}
