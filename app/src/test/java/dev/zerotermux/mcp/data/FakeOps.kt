package dev.zerotermux.mcp.data

import dev.zerotermux.access.AccessPermission
import dev.zerotermux.access.McpService
import dev.zerotermux.access.ServicePermission
import dev.zerotermux.mcp.McpAccessInfo
import dev.zerotermux.mcp.McpAccessTemplate
import dev.zerotermux.mcp.McpAiChat
import dev.zerotermux.mcp.McpAiCheckResult
import dev.zerotermux.mcp.McpAiConnection
import dev.zerotermux.mcp.McpAiConnectionPatch
import dev.zerotermux.mcp.McpAiSettings
import dev.zerotermux.mcp.McpAiSettingsPatch
import dev.zerotermux.mcp.McpAppSettings
import dev.zerotermux.mcp.McpCaller
import dev.zerotermux.mcp.McpCatalogEntry
import dev.zerotermux.mcp.McpCommandResult
import dev.zerotermux.mcp.McpCommandSource
import dev.zerotermux.mcp.McpEnvironment
import dev.zerotermux.mcp.McpEnvironmentDetails
import dev.zerotermux.mcp.McpEnvironmentEdit
import dev.zerotermux.mcp.McpEnvironmentExport
import dev.zerotermux.mcp.McpEnvironmentSpec
import dev.zerotermux.mcp.McpFileContent
import dev.zerotermux.mcp.McpFileEntry
import dev.zerotermux.mcp.McpFileWrite
import dev.zerotermux.mcp.McpHttpRequest
import dev.zerotermux.mcp.McpImportSource
import dev.zerotermux.mcp.McpKeyStroke
import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.mcp.McpPlugin
import dev.zerotermux.mcp.McpPluginCatalogState
import dev.zerotermux.mcp.McpPluginContributions
import dev.zerotermux.mcp.McpPluginInstallResult
import dev.zerotermux.mcp.McpPluginRunOutcome
import dev.zerotermux.mcp.McpPluginTool
import dev.zerotermux.mcp.McpPluginUiOpenResult
import dev.zerotermux.mcp.McpPluginUiSubmitResult
import dev.zerotermux.mcp.McpProgress
import dev.zerotermux.mcp.McpProgressSink
import dev.zerotermux.mcp.McpProtocol
import dev.zerotermux.mcp.McpRuntimeOption
import dev.zerotermux.mcp.McpRuntimeProfile
import dev.zerotermux.mcp.McpServiceInfo
import dev.zerotermux.mcp.McpServicePermission
import dev.zerotermux.mcp.McpSession
import dev.zerotermux.mcp.McpSessionKind
import dev.zerotermux.mcp.McpSessionRef
import dev.zerotermux.mcp.McpSettingsPatch
import dev.zerotermux.mcp.McpSshHost
import dev.zerotermux.mcp.McpSshHostDraft
import dev.zerotermux.mcp.McpSshKey
import dev.zerotermux.mcp.McpSshKeyDraft
import dev.zerotermux.mcp.McpSshSession
import dev.zerotermux.mcp.McpSyncConfigurePatch
import dev.zerotermux.mcp.McpSyncSettings
import dev.zerotermux.mcp.McpSyncStatus
import dev.zerotermux.mcp.McpToolError
import dev.zerotermux.mcp.McpToolResult
import dev.zerotermux.mcp.McpReply
import dev.zerotermux.mcp.McpFailReason
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/** Canned data and request builders shared by the mcp tests. */
internal object FakeData {

    val DEFAULT_SETTINGS = McpAppSettings(
        appearanceMode = "system", appearanceColor = "system", startPage = "environments",
        homeShowLocal = true, homeShowSsh = true, homeSshFirst = false,
        language = "system", bellVibrate = true, keyVibrate = false,
        gestureMode = false, motionScale = 1.0f,
    )

    fun environment(id: Long, name: String = "Env$id") = McpEnvironment(
        id = id, name = name, distribution = "debian", runtime = "proot",
        status = "stopped", storage = "internal", profileId = null,
        rootfsItemId = null, install = null, failure = null,
        lastUsedAt = null, sessionCount = 0,
    )

    fun envSession(id: String = "7", environmentId: Long = 1) = McpSession(
        id = id, kind = McpSessionKind.Environment, environmentId = environmentId,
        sshHostId = null, number = 1, directory = null, title = null,
        lastCommand = null, runningProgram = null, exitCode = null,
        connection = null, openedAt = null, lastActiveAt = null,
    )

    fun sshSession(id: String = "ssh-1", hostId: String = "home") = McpSession(
        id = id, kind = McpSessionKind.Ssh, environmentId = null, sshHostId = hostId,
        number = 1, directory = null, title = null, lastCommand = null,
        runningProgram = null, exitCode = null, connection = "connected",
        openedAt = null, lastActiveAt = null,
    )

    fun host(id: String = "home") = McpSshHost(
        id = id, name = "Home", address = "192.168.1.2", username = "me",
        port = 22, systemPrettyName = null, lastConnectedAt = null,
    )

    fun details(id: Long, env: McpEnvironment = environment(id)) = McpEnvironmentDetails(
        environment = env, declaredRuntimes = emptyList(), osId = "debian",
        osPrettyName = "Debian GNU/Linux", loginShell = null, availableShells = null,
        exportable = true, sessions = listOf(McpSessionRef("7", 1, null, null)), startedAt = null,
    )

    fun plugin(id: String = "demo.plugin") = McpPlugin(
        id = id, name = "Demo", version = "1.0", summary = null, enabled = true,
        capabilities = listOf("terminal-actions"), environments = emptyList(),
        tampered = false, outdatedSchema = false, developer = null,
    )

    fun caller(
        permission: AccessPermission?,
        serviceId: String = "svc1",
        serviceName: String = "Test Service",
    ): McpCaller = McpCaller(
        service = McpService(
            id = serviceId, name = serviceName, pathSegment = "seg-$serviceId",
            permission = ServicePermission.Custom(permission ?: AccessPermission()),
        ),
        permission = permission,
    )

    fun httpRequest(
        caller: McpCaller,
        body: String,
        version: String? = McpProtocol.VERSION,
        methodHeader: String? = null,
        nameHeader: String? = null,
    ) = McpHttpRequest(
        caller = caller, body = body,
        protocolVersionHeader = version,
        methodHeader = methodHeader,
        nameHeader = nameHeader,
    )

    fun rpc(
        method: String,
        params: JSONObject? = null,
        id: Any? = 1,
        notification: Boolean = false,
    ): String {
        val json = JSONObject().put("jsonrpc", "2.0").put("method", method)
        if (!notification) json.put("id", id ?: 1)
        if (params != null) json.put("params", params)
        return json.toString()
    }

    fun callParams(name: String, arguments: JSONObject? = null, progressToken: Any? = null): JSONObject {
        val params = JSONObject().put("name", name)
        if (arguments != null) params.put("arguments", arguments)
        if (progressToken != null) {
            params.put("_meta", JSONObject().put("progressToken", progressToken))
        }
        return params
    }
}

/** Assembles a [McpBackend] out of the per-zone fakes. */
internal fun fakeBackend(
    environments: FakeEnvironmentOps = FakeEnvironmentOps(),
    sessions: FakeSessionOps = FakeSessionOps(),
    files: FakeFileOps = FakeFileOps(),
    ssh: FakeSshOps = FakeSshOps(),
    plugins: FakePluginOps = FakePluginOps(),
    sync: FakeSyncOps = FakeSyncOps(),
    profiles: FakeProfileOps = FakeProfileOps(),
    settings: FakeSettingsOps = FakeSettingsOps(),
    access: FakeAccessOps = FakeAccessOps(),
    ai: FakeAiOps = FakeAiOps(),
    pluginTools: FakePluginToolProvider = FakePluginToolProvider(),
    gate: McpConfirmationGate = McpConfirmationGate(),
    maintenance: () -> String? = { null },
): McpBackend = McpBackend(environments, sessions, files, ssh, plugins, sync, profiles, settings, access, ai, pluginTools, gate, maintenance)

internal fun fakeHandler(
    backend: McpBackend,
    errorLog: McpErrorLog = McpErrorLog.Logcat,
): McpRequestHandler = McpRequestHandler(backend, "TestServer", "9.9.9", errorLog)

// -- request helpers -------------------------------------------------------------

/** Sends one JSON-RPC request through [handler] and returns the reply. */
internal fun post(
    handler: McpRequestHandler,
    caller: McpCaller,
    method: String,
    params: JSONObject? = null,
    id: Any? = 1,
    version: String? = McpProtocol.VERSION,
    methodHeader: String? = method,
    nameHeader: String? = null,
    notification: Boolean = false,
): McpReply = runBlocking {
    rpc(handler, caller, method, params, id, version, methodHeader, nameHeader, notification)
}

/** The suspend form of [post], for tests that need the call in flight. */
internal suspend fun rpc(
    handler: McpRequestHandler,
    caller: McpCaller,
    method: String,
    params: JSONObject? = null,
    id: Any? = 1,
    version: String? = McpProtocol.VERSION,
    methodHeader: String? = method,
    nameHeader: String? = null,
    notification: Boolean = false,
): McpReply = handler.handle(
    FakeData.httpRequest(
        caller = caller,
        body = FakeData.rpc(method, params, id, notification),
        version = version,
        methodHeader = methodHeader,
        nameHeader = nameHeader,
    ),
)

/** Sends a raw body — for parse-error tests that cannot build a valid request. */
internal fun rawPost(
    handler: McpRequestHandler,
    caller: McpCaller,
    body: String,
    version: String? = McpProtocol.VERSION,
    methodHeader: String? = null,
    nameHeader: String? = null,
): McpReply = runBlocking {
    handler.handle(FakeData.httpRequest(caller, body, version, methodHeader, nameHeader))
}

// -- reply helpers ---------------------------------------------------------------

internal fun McpReply.Json.json(): JSONObject = JSONObject(body)
internal fun JSONObject.error(): JSONObject = getJSONObject("error")
internal fun JSONObject.errorCode(): Int = error().getInt("code")
internal fun JSONObject.result(): JSONObject = getJSONObject("result")

// -- per-zone fakes -------------------------------------------------------------

internal open class FakeEnvironmentOps(
    environments: List<McpEnvironment> = emptyList(),
    details: Map<Long, McpEnvironmentDetails> = emptyMap(),
    catalogEntries: List<McpCatalogEntry> = emptyList(),
) : McpEnvironmentOps {
    val calls = mutableListOf<String>()
    val environments = environments.toMutableList()
    private val detailById = details
    private val catalogEntries = catalogEntries
    private var nextId = 100L

    override suspend fun list() = record("environments.list") { McpOpResult.Ok(environments.toList()) }
    override suspend fun details(id: Long) = record("environments.details:$id") {
        detailById[id]?.let { McpOpResult.Ok(it) }
            ?: McpOpResult.Failed(McpToolError.NotFound("environment $id"))
    }
    override suspend fun catalog() = record("environments.catalog") { McpOpResult.Ok(catalogEntries) }
    override suspend fun runtimes() = record("environments.runtimes") { McpOpResult.Ok(emptyList<McpRuntimeOption>()) }
    override suspend fun start(id: Long) = record("environments.start:$id") { McpOpResult.Ok(Unit) }
    override suspend fun stop(id: Long) = record("environments.stop:$id") { McpOpResult.Ok(Unit) }
    override suspend fun repair(id: Long) = record("environments.repair:$id") { McpOpResult.Ok(Unit) }
    override suspend fun create(spec: McpEnvironmentSpec) = record("environments.create:${spec.distribution}") {
        McpOpResult.Ok(nextId++)
    }
    override suspend fun install(id: Long) = record("environments.install:$id") { McpOpResult.Ok(Unit) }
    override suspend fun cancelInstall(id: Long) = record("environments.cancelInstall:$id") { McpOpResult.Ok(Unit) }
    override suspend fun edit(id: Long, edit: McpEnvironmentEdit) = record("environments.edit:$id") { McpOpResult.Ok(Unit) }
    override suspend fun delete(id: Long) = record("environments.delete:$id") { McpOpResult.Ok(Unit) }
    override suspend fun deleteAll(ids: Set<Long>) = record("environments.deleteAll:${ids.sorted()}") { McpOpResult.Ok(Unit) }
    override suspend fun clone(id: Long, name: String?) = record("environments.clone:$id") { McpOpResult.Ok(nextId++) }
    override suspend fun export(id: Long, progress: McpProgressSink?) = record("environments.export:$id") {
        McpOpResult.Ok(McpEnvironmentExport("env-$id-backup.zip", 1234))
    }
    override suspend fun import(source: McpImportSource, progress: McpProgressSink?) = record("environments.import:${source.path}") {
        McpOpResult.Ok(nextId++)
    }

    private fun <T> record(call: String, block: () -> McpOpResult<T>): McpOpResult<T> {
        calls += call
        return block()
    }
}

internal open class FakeSessionOps(
    sessions: List<McpSession> = emptyList(),
) : McpSessionOps {
    val calls = mutableListOf<String>()
    val sessions = sessions.toMutableList()

    /** Set false to make runCommand skip its canned progress reports. */
    var reportProgress = true

    /** The last command source runCommand saw, for the "哪个 MCP 服务" marker. */
    var lastCommandSource: McpCommandSource? = null
        private set

    private var nextNumber = 1

    override suspend fun list() = record("sessions.list") { McpOpResult.Ok(sessions.toList()) }

    override suspend fun open(environmentId: Long, title: String?): McpOpResult<McpSession> = record("sessions.open:$environmentId") {
        val session = FakeData.envSession("sess-${nextNumber}", environmentId).copy(number = nextNumber++)
        sessions += session
        McpOpResult.Ok(session)
    }

    override suspend fun close(sessionKey: String) = record("sessions.close:$sessionKey") {
        sessions.removeAll { it.id == sessionKey }
        McpOpResult.Ok(Unit)
    }

    override suspend fun screen(sessionKey: String) = record("sessions.screen:$sessionKey") {
        if (sessions.any { it.id == sessionKey }) {
            McpOpResult.Ok("screen of $sessionKey")
        } else {
            McpOpResult.Failed(McpToolError.NotFound("session $sessionKey"))
        }
    }

    override suspend fun sendKeys(sessionKey: String, strokes: List<McpKeyStroke>) =
        record("sessions.sendKeys:$sessionKey:${strokes.size}") { McpOpResult.Ok(Unit) }

    override suspend fun runCommand(
        sessionKey: String,
        command: String,
        timeoutMs: Long,
        source: McpCommandSource,
        progress: McpProgressSink?,
    ): McpOpResult<McpCommandResult> {
        calls += "sessions.runCommand:$sessionKey:$command"
        lastCommandSource = source
        if (reportProgress) {
            progress?.report(McpProgress(0.5, "halfway"))
            progress?.report(McpProgress(null, "still waiting"))
        }
        return McpOpResult.Ok(McpCommandResult(exitCode = 0, output = listOf("done"), timedOut = false))
    }

    private fun <T> record(call: String, block: () -> McpOpResult<T>): McpOpResult<T> {
        calls += call
        return block()
    }
}

internal class FakeFileOps(
    private val entries: Map<String, List<McpFileEntry>> = emptyMap(),
    private val contents: Map<String, McpFileContent> = emptyMap(),
) : McpFileOps {
    val calls = mutableListOf<String>()

    override suspend fun list(environmentId: Long, path: String): McpOpResult<List<McpFileEntry>> {
        calls += "files.list:$environmentId:$path"
        return McpOpResult.Ok(entries["$environmentId:$path"].orEmpty())
    }

    override suspend fun read(environmentId: Long, path: String, maxBytes: Int): McpOpResult<McpFileContent> {
        calls += "files.read:$environmentId:$path"
        return contents["$environmentId:$path"]?.let { McpOpResult.Ok(it) }
            ?: McpOpResult.Failed(McpToolError.NotFound("file $path"))
    }

    override suspend fun write(environmentId: Long, path: String, content: McpFileWrite): McpOpResult<Unit> {
        calls += "files.write:$environmentId:$path"
        return McpOpResult.Ok(Unit)
    }

    override suspend fun delete(environmentId: Long, path: String, recursive: Boolean): McpOpResult<Unit> {
        calls += "files.delete:$environmentId:$path:$recursive"
        return McpOpResult.Ok(Unit)
    }
}

internal class FakeSshOps(
    hosts: List<McpSshHost> = emptyList(),
    keys: List<McpSshKey> = emptyList(),
) : McpSshOps {
    val calls = mutableListOf<String>()
    private val hosts = hosts.toMutableList()
    private val keys = keys.toMutableList()

    override suspend fun listHosts(): McpOpResult<List<McpSshHost>> {
        calls += "ssh.listHosts"
        return McpOpResult.Ok(hosts.toList())
    }

    override suspend fun connect(hostId: String): McpOpResult<McpSshSession> {
        calls += "ssh.connect:$hostId"
        if (hosts.none { it.id == hostId }) {
            return McpOpResult.Failed(McpToolError.NotFound("host $hostId"))
        }
        return McpOpResult.Ok(
            McpSshSession(sessionKey = "ssh-$hostId-1", hostId = hostId, number = 1, connection = "connected", openedAt = 1L),
        )
    }

    override suspend fun saveHost(draft: McpSshHostDraft): McpOpResult<McpSshHost> {
        calls += "ssh.saveHost:${draft.id ?: "new"}"
        val id = draft.id ?: "host-${hosts.size + 1}"
        val saved = McpSshHost(
            id = id,
            name = draft.name?.ifBlank { draft.address } ?: draft.address,
            address = draft.address,
            username = draft.username,
            port = draft.port,
            authMethod = draft.authMethod,
            keyId = draft.keyId,
            systemPrettyName = null,
            lastConnectedAt = null,
        )
        val index = hosts.indexOfFirst { it.id == id }
        if (index >= 0) hosts[index] = saved else hosts += saved
        return McpOpResult.Ok(saved)
    }

    override suspend fun deleteHost(hostId: String): McpOpResult<Unit> {
        calls += "ssh.deleteHost:$hostId"
        if (!hosts.removeAll { it.id == hostId }) {
            return McpOpResult.Failed(McpToolError.NotFound("host $hostId"))
        }
        return McpOpResult.Ok(Unit)
    }

    override suspend fun listKeys(): McpOpResult<List<McpSshKey>> {
        calls += "ssh.listKeys"
        return McpOpResult.Ok(keys.toList())
    }

    override suspend fun saveKey(draft: McpSshKeyDraft): McpOpResult<McpSshKey> {
        calls += "ssh.saveKey:${draft.id ?: "new"}"
        val id = draft.id ?: "key-${keys.size + 1}"
        val saved = McpSshKey(
            id = id,
            name = draft.name,
            type = draft.type ?: "ed25519",
            origin = if (draft.privateKey != null) "imported" else "generated",
            hasPassphrase = !draft.passphrase.isNullOrEmpty(),
            publicKey = "ssh-ed25519 AAAA ${draft.name}",
            fingerprint = "SHA256:fake",
            usedBy = emptyList(),
            createdAt = 1L,
        )
        val index = keys.indexOfFirst { it.id == id }
        if (index >= 0) keys[index] = saved else keys += saved
        return McpOpResult.Ok(saved)
    }

    override suspend fun deleteKey(keyId: String): McpOpResult<Unit> {
        calls += "ssh.deleteKey:$keyId"
        if (!keys.removeAll { it.id == keyId }) {
            return McpOpResult.Failed(McpToolError.NotFound("key $keyId"))
        }
        return McpOpResult.Ok(Unit)
    }
}

internal class FakePluginOps(
    plugins: List<McpPlugin> = emptyList(),
    catalog: McpPluginCatalogState = McpPluginCatalogState.Unavailable,
) : McpPluginOps {
    val calls = mutableListOf<String>()
    private val plugins = plugins.toMutableList()
    private val catalogState = catalog

    override suspend fun list(): McpOpResult<List<McpPlugin>> {
        calls += "plugins.list"
        return McpOpResult.Ok(plugins.toList())
    }

    override suspend fun catalog(): McpOpResult<McpPluginCatalogState> {
        calls += "plugins.catalog"
        return McpOpResult.Ok(catalogState)
    }

    override suspend fun install(pluginId: String, progress: McpProgressSink?): McpOpResult<McpPluginInstallResult> {
        calls += "plugins.install:$pluginId"
        progress?.report(McpProgress(1.0, "installed"))
        return McpOpResult.Ok(McpPluginInstallResult(pluginId = pluginId, name = "Demo", message = "Installed"))
    }

    override suspend fun setEnabled(pluginId: String, enabled: Boolean): McpOpResult<Unit> {
        calls += "plugins.setEnabled:$pluginId:$enabled"
        return McpOpResult.Ok(Unit)
    }

    override suspend fun uninstall(pluginId: String): McpOpResult<Unit> {
        calls += "plugins.uninstall:$pluginId"
        return McpOpResult.Ok(Unit)
    }

    override suspend fun run(
        pluginId: String,
        contributionId: String,
        environmentId: Long,
        values: JSONObject?,
        progress: McpProgressSink?,
    ): McpOpResult<McpPluginRunOutcome> {
        calls += "plugins.run:$pluginId:$contributionId"
        return McpOpResult.Ok(McpPluginRunOutcome(status = "succeeded", message = null, sessionKey = null, exitCode = 0))
    }

    override suspend fun contributions(): McpOpResult<McpPluginContributions> {
        calls += "plugins.contributions"
        return McpOpResult.Ok(
            McpPluginContributions(
                pages = emptyList(),
                panels = emptyList(),
                keyLayouts = emptyList(),
                colorSchemes = emptyList(),
                terminalActions = emptyList(),
            ),
        )
    }

    override suspend fun uiOpen(
        pluginId: String,
        targetId: String,
        environmentId: Long,
    ): McpOpResult<McpPluginUiOpenResult> {
        calls += "plugins.uiOpen:$pluginId:$targetId:$environmentId"
        return McpOpResult.Ok(
            McpPluginUiOpenResult(
                title = targetId,
                info = null,
                components = JSONArray(),
                values = JSONObject(),
                items = JSONArray(),
                options = JSONObject(),
                status = "ready",
                progress = null,
                message = null,
            ),
        )
    }

    override suspend fun uiSubmit(
        pluginId: String,
        targetId: String,
        environmentId: Long,
        component: String,
        values: JSONObject?,
        rowId: String?,
        progress: McpProgressSink?,
    ): McpOpResult<McpPluginUiSubmitResult> {
        calls += "plugins.uiSubmit:$pluginId:$targetId:$environmentId:$component"
        return McpOpResult.Ok(
            McpPluginUiSubmitResult(
                ok = true,
                message = null,
                updates = JSONObject(),
            ),
        )
    }
}

internal class FakeSyncOps(
    private val status: McpSyncStatus = McpSyncStatus(
        configured = false, running = false, outcome = null, at = null,
        keysSkippedForPassphrase = false,
    ),
    initialSettings: McpSyncSettings = McpSyncSettings(
        configured = false,
        method = null,
        address = null,
        username = null,
        directory = null,
        port = null,
        authMethod = null,
        keyId = null,
        autoSync = false,
        keySyncEnabled = false,
        webdavPasswordSet = false,
        workersTokenSet = false,
    ),
) : McpSyncOps {
    val calls = mutableListOf<String>()
    private var currentSettings = initialSettings

    override suspend fun status(): McpOpResult<McpSyncStatus> {
        calls += "sync.status"
        return McpOpResult.Ok(status)
    }

    override suspend fun syncNow(): McpOpResult<McpSyncStatus> {
        calls += "sync.run"
        return McpOpResult.Ok(status.copy(running = false, outcome = "synced"))
    }

    override suspend fun settings(): McpOpResult<McpSyncSettings> {
        calls += "sync.settings"
        return McpOpResult.Ok(currentSettings)
    }

    override suspend fun configure(patch: McpSyncConfigurePatch): McpOpResult<McpSyncSettings> {
        calls += "sync.configure"
        currentSettings = currentSettings.copy(
            configured = true,
            method = patch.method ?: currentSettings.method ?: "webdav",
            address = patch.address ?: currentSettings.address,
            username = patch.username ?: currentSettings.username,
            directory = patch.directory ?: currentSettings.directory,
            port = patch.port ?: currentSettings.port,
            authMethod = patch.authMethod ?: currentSettings.authMethod,
            keyId = if (patch.keyIdSet) patch.keyId?.ifEmpty { null } else currentSettings.keyId,
            autoSync = patch.autoSync ?: currentSettings.autoSync,
            keySyncEnabled = if (patch.passphraseSet) !patch.passphrase.isNullOrEmpty() else currentSettings.keySyncEnabled,
            webdavPasswordSet = if (patch.webdavPasswordSet) !patch.webdavPassword.isNullOrEmpty() else currentSettings.webdavPasswordSet,
            workersTokenSet = if (patch.workersTokenSet) !patch.workersToken.isNullOrEmpty() else currentSettings.workersTokenSet,
        )
        return McpOpResult.Ok(currentSettings)
    }
}

internal class FakeProfileOps(
    profiles: List<McpRuntimeProfile> = emptyList(),
) : McpProfileOps {
    val calls = mutableListOf<String>()
    private val profiles = profiles.toMutableList()

    override suspend fun list(): McpOpResult<List<McpRuntimeProfile>> {
        calls += "profiles.list"
        return McpOpResult.Ok(profiles.toList())
    }

    override suspend fun save(profile: McpRuntimeProfile): McpOpResult<McpRuntimeProfile> {
        val resolvedId = profile.id.trim().ifEmpty { "generated-${profiles.size + 1}" }
        val saved = profile.copy(id = resolvedId)
        calls += "profiles.save:$resolvedId"
        val index = profiles.indexOfFirst { it.id == resolvedId }
        if (index >= 0) profiles[index] = saved else profiles += saved
        return McpOpResult.Ok(saved)
    }

    override suspend fun delete(profileId: String): McpOpResult<Unit> {
        calls += "profiles.delete:$profileId"
        val index = profiles.indexOfFirst { it.id == profileId }
        if (index < 0) return McpOpResult.Failed(McpToolError.NotFound("profile $profileId"))
        if (profiles[index].builtIn) {
            return McpOpResult.Failed(
                McpToolError.Failed(McpFailReason.InvalidArgument, "built-in default profiles cannot be deleted"),
            )
        }
        profiles.removeAt(index)
        return McpOpResult.Ok(Unit)
    }
}

internal class FakeSettingsOps(
    settings: McpAppSettings = FakeData.DEFAULT_SETTINGS,
) : McpSettingsOps {
    val calls = mutableListOf<String>()
    private var settings = settings

    override suspend fun read(): McpOpResult<McpAppSettings> {
        calls += "settings.read"
        return McpOpResult.Ok(settings)
    }

    override suspend fun modify(patch: McpSettingsPatch): McpOpResult<McpAppSettings> {
        calls += "settings.modify"
        settings = settings.copy(
            appearanceMode = patch.appearanceMode ?: settings.appearanceMode,
            bellVibrate = patch.bellVibrate ?: settings.bellVibrate,
        )
        return McpOpResult.Ok(settings)
    }
}

internal class FakeAccessOps(
    templates: List<McpAccessTemplate> = emptyList(),
    services: List<McpServiceInfo> = emptyList(),
    private val info: McpAccessInfo = McpAccessInfo(
        enabled = false,
        port = 8443,
        certificateSource = "generated",
        certificate = null,
        pairedBrowsers = emptyList(),
    ),
) : McpAccessOps {
    val calls = mutableListOf<String>()
    private val templateList = templates.toMutableList()
    private val serviceList = services.toMutableList()

    override suspend fun listTemplates(): McpOpResult<List<McpAccessTemplate>> {
        calls += "access.templates"
        return McpOpResult.Ok(templateList.toList())
    }

    override suspend fun saveTemplate(template: McpAccessTemplate): McpOpResult<McpAccessTemplate> {
        calls += "access.templates.save:${template.id}"
        if (template.permission.fullAccess) return McpOpResult.Failed(McpToolError.PermissionDenied)
        return McpOpResult.Ok(template)
    }

    override suspend fun deleteTemplate(templateId: String): McpOpResult<Unit> {
        calls += "access.templates.delete:$templateId"
        return McpOpResult.Ok(Unit)
    }

    override suspend fun listServices(): McpOpResult<List<McpServiceInfo>> {
        calls += "access.services"
        return McpOpResult.Ok(serviceList.toList())
    }

    override suspend fun updateServicePermission(
        serviceId: String,
        permission: McpServicePermission,
    ): McpOpResult<Unit> {
        calls += "access.services.permission:$serviceId"
        val isFull = when (permission) {
            is McpServicePermission.TemplateRef -> permission.templateId == "builtin-full-access"
            is McpServicePermission.Custom -> permission.permission.fullAccess
        }
        if (isFull) return McpOpResult.Failed(McpToolError.PermissionDenied)
        return McpOpResult.Ok(Unit)
    }

    override suspend fun accessInfo(): McpOpResult<McpAccessInfo> {
        calls += "access.info"
        return McpOpResult.Ok(info)
    }
}

internal class FakePluginToolProvider(
    tools: List<McpPluginTool> = emptyList(),
) : McpPluginToolProvider {
    val calls = mutableListOf<String>()
    private val toolList = tools.toMutableList()

    override suspend fun tools(): List<McpPluginTool> {
        calls += "pluginTools.tools"
        return toolList.toList()
    }

    override suspend fun call(tool: McpPluginTool, arguments: JSONObject): McpToolResult {
        calls += "pluginTools.call:${tool.qualifiedName}"
        return McpToolResult.Ok("plugin ${tool.pluginId} says hi", JSONObject().put("echo", arguments.toString()))
    }
}

internal class FakeAiOps(
    settings: McpAiSettings = McpAiSettings(
        enabled = true,
        sendContext = true,
        approval = "read-only",
        connection = McpAiConnection("openai", "https://api.example.com/v1", "gpt-5", apiKeySet = true),
    ),
) : McpAiOps {
    val calls = mutableListOf<String>()
    private var settings = settings
    private val chats = mutableMapOf<String, McpAiChat>()

    override suspend fun read(): McpOpResult<McpAiSettings> {
        calls += "ai.read"
        return McpOpResult.Ok(settings)
    }

    override suspend fun modify(patch: McpAiSettingsPatch): McpOpResult<McpAiSettings> {
        calls += "ai.modify"
        settings = settings.copy(
            enabled = patch.enabled ?: settings.enabled,
            sendContext = patch.sendContext ?: settings.sendContext,
            approval = patch.approval ?: settings.approval,
        )
        return McpOpResult.Ok(settings)
    }

    override suspend fun check(connection: McpAiConnectionPatch?): McpOpResult<McpAiCheckResult> {
        calls += "ai.check"
        return McpOpResult.Ok(McpAiCheckResult.Ok(latencyMs = 42))
    }

    override suspend fun models(connection: McpAiConnectionPatch?): McpOpResult<List<String>> {
        calls += "ai.models"
        return McpOpResult.Ok(listOf("gpt-5"))
    }

    override suspend fun chatHistory(sessionKey: String): McpOpResult<McpAiChat> {
        calls += "ai.chatHistory:$sessionKey"
        return McpOpResult.Ok(chats[sessionKey] ?: McpAiChat(emptyList(), "idle", null))
    }

    override suspend fun chatSend(sessionKey: String, text: String): McpOpResult<McpAiChat> {
        calls += "ai.chatSend:$sessionKey"
        val chat = McpAiChat(emptyList(), "idle", null)
        chats[sessionKey] = chat
        return McpOpResult.Ok(chat)
    }

    override suspend fun chatAnswer(sessionKey: String, approved: Boolean): McpOpResult<McpAiChat> {
        calls += "ai.chatAnswer:$sessionKey:$approved"
        return McpOpResult.Ok(chats[sessionKey] ?: McpAiChat(emptyList(), "idle", null))
    }
}
