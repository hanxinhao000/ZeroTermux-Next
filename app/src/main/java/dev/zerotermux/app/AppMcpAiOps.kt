package dev.zerotermux.app

import android.content.Context
import dev.zerotermux.ai.AgentContext
import dev.zerotermux.ai.AgentReply
import dev.zerotermux.ai.AgentText
import dev.zerotermux.ai.AgentTurn
import dev.zerotermux.ai.AiApproval
import dev.zerotermux.ai.AiChatStatus
import dev.zerotermux.ai.AiCheck
import dev.zerotermux.ai.AiConnection
import dev.zerotermux.ai.AiFailure
import dev.zerotermux.ai.AiFormat
import dev.zerotermux.ai.AiSettings
import dev.zerotermux.ai.data.AiSettingsStore
import dev.zerotermux.ai.isValidAiAddress
import dev.zerotermux.environment.data.EnvironmentListing
import dev.zerotermux.environment.data.RuntimeProfiles
import dev.zerotermux.environment.profileFor
import dev.zerotermux.mcp.McpAiChat
import dev.zerotermux.mcp.McpAiChatEntry
import dev.zerotermux.mcp.McpAiChatStep
import dev.zerotermux.mcp.McpAiCheckResult
import dev.zerotermux.mcp.McpAiConnection
import dev.zerotermux.mcp.McpAiConnectionPatch
import dev.zerotermux.mcp.McpAiSettings
import dev.zerotermux.mcp.McpAiSettingsPatch
import dev.zerotermux.mcp.McpFailReason
import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.mcp.McpToolError
import dev.zerotermux.mcp.data.McpAiOps
import dev.zerotermux.ssh.SshConnection
import dev.zerotermux.ssh.data.SshHostStore
import dev.zerotermux.ssh.data.SshSessions
import dev.zerotermux.terminal.AgentState
import dev.zerotermux.terminal.TerminalAgent
import dev.zerotermux.terminal.TerminalTransport
import dev.zerotermux.terminal.TerminalWorkspace
import dev.zerotermux.terminal.data.RealSessions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The app's [McpAiOps]: drives the same [AiSettingsStore], [dev.zerotermux.ai.data.RealAi],
 * and [TerminalWorkspace] that the phone UI uses.
 */
internal class AppMcpAiOps(
    private val store: AiSettingsStore,
    private val checkConnection: suspend (AiConnection, String?) -> AiCheck,
    private val listModels: suspend (AiFormat, String, String?) -> List<String>,
    private val nextReply: suspend (String, List<AgentTurn>, AgentContext) -> AgentReply,
    private val workspace: TerminalWorkspace,
    private val resolveSession: suspend (String) -> SessionBinding?,
    private val resolveText: (AgentText) -> String,
    private val waitSettleMs: Long = CHAT_WAIT_SETTLE_MS,
    private val ensureRuntime: (String) -> Unit = { workspace.runtime(it) },
) : McpAiOps {

    internal class SessionBinding(
        val context: AgentContext,
        val alive: Boolean,
        val attachTransport: suspend () -> TerminalTransport?,
    )

    override suspend fun read(): McpOpResult<McpAiSettings> =
        McpOpResult.Ok(store.settings.value.toMcp())

    override suspend fun modify(patch: McpAiSettingsPatch): McpOpResult<McpAiSettings> {
        if (patch.isEmpty) return invalid("nothing to change")
        if (patch.clearConnection && patch.connection != null) {
            return invalid("cannot both clear and update connection")
        }

        val current = store.settings.value
        val nextApproval = patch.approval?.let { word ->
            parseApproval(word) ?: return invalid("invalid approval: $word")
        }

        val nextConnection = if (patch.connection != null) {
            val connPatch = patch.connection
            val prior = current.connection
            val format = connPatch.format?.let { word ->
                parseFormat(word) ?: return invalid("invalid format: $word")
            } ?: prior?.format ?: return invalid("connection format is required")
            val address = connPatch.address?.trim()?.takeIf { it.isNotEmpty() }
                ?: prior?.address
                ?: return invalid("connection address is required")
            if (!isValidAiAddress(address)) {
                return invalid("invalid AI address")
            }
            val model = connPatch.model?.trim() ?: prior?.model ?: ""
            val contextLength = if (connPatch.contextLengthSet) {
                val len = connPatch.contextLength
                if (len != null && len <= 0) return invalid("contextLength must be positive")
                len
            } else {
                null
            }
            AiConnection(
                format = format,
                address = address,
                model = model,
                apiKeySet = prior?.apiKeySet == true || !connPatch.apiKey.isNullOrBlank(),
                contextLength = contextLength,
            )
        } else {
            null
        }

        // Validation succeeded for the whole patch; apply every change together.
        patch.enabled?.let { store.setEnabled(it) }
        patch.sendContext?.let { store.setSendContext(it) }
        nextApproval?.let { store.setApproval(it) }
        if (patch.clearConnection) {
            store.removeConnection()
        } else if (nextConnection != null) {
            store.saveConnection(nextConnection, patch.connection?.apiKey)
        }

        return McpOpResult.Ok(store.settings.value.toMcp())
    }

    override suspend fun check(connection: McpAiConnectionPatch?): McpOpResult<McpAiCheckResult> {
        val resolved = resolveConnection(connection)
            ?: return McpOpResult.Ok(McpAiCheckResult.Failed(AiFailure.NoConnection.wireWord()))
        val (conn, apiKey) = resolved
        val result = checkConnection(conn, apiKey)
        return McpOpResult.Ok(
            when (result) {
                is AiCheck.Reachable -> McpAiCheckResult.Ok(result.latencyMs)
                is AiCheck.Failed -> McpAiCheckResult.Failed(result.failure.wireWord())
            },
        )
    }

    override suspend fun models(connection: McpAiConnectionPatch?): McpOpResult<List<String>> {
        val resolved = resolveConnection(connection) ?: return McpOpResult.Ok(emptyList())
        val (conn, apiKey) = resolved
        return McpOpResult.Ok(listModels(conn.format, conn.address, apiKey))
    }

    override suspend fun chatHistory(sessionKey: String): McpOpResult<McpAiChat> {
        resolveSession(sessionKey) ?: return notFound(sessionKey)
        return McpOpResult.Ok(chatSnapshot(sessionKey))
    }

    override suspend fun chatSend(sessionKey: String, text: String): McpOpResult<McpAiChat> {
        val binding = resolveSession(sessionKey) ?: return notFound(sessionKey)
        if (!binding.alive) return unavailable("session $sessionKey has ended")
        val current = store.settings.value
        if (!current.ready) return unavailable("AI assistant is not enabled or configured")

        if (workspace.transport(sessionKey) == null) {
            val transport = binding.attachTransport()
                ?: return unavailable("session $sessionKey has no running process")
            workspace.attach(sessionKey, transport)
        }
        // Start the screen runtime if no UI surface has opened this session yet.
        ensureRuntime(sessionKey)

        workspace.start(
            key = sessionKey,
            task = text,
            next = { task, history -> nextReply(task, history, binding.context) },
            approval = current.approval,
        )
        val agent = workspace.existingAgent(sessionKey)
        if (agent != null) {
            awaitSettled(agent)
        }
        return McpOpResult.Ok(chatSnapshot(sessionKey))
    }

    override suspend fun chatAnswer(sessionKey: String, approved: Boolean): McpOpResult<McpAiChat> {
        resolveSession(sessionKey) ?: return notFound(sessionKey)
        val agent = workspace.existingAgent(sessionKey)
            ?: return McpOpResult.Ok(McpAiChat(emptyList(), "idle", null))
        if (agent.state !is AgentState.Asking) {
            return McpOpResult.Ok(chatSnapshot(sessionKey))
        }
        val priorEntries = agent.chatState.value.entries.size
        agent.answer(approved)
        awaitSettled(agent, entriesBefore = priorEntries)
        return McpOpResult.Ok(chatSnapshot(sessionKey))
    }

    /**
     * Waits until the agent reaches an interactive pause (`Asking`) or finishes the turn
     * (`!active`), bounded by [waitSettleMs] so an HTTP tool call never hangs indefinitely.
     * [entriesBefore] is set when the agent was already paused: the stale pause in the
     * published chat must not settle the wait before the answer has added an entry.
     */
    private suspend fun awaitSettled(agent: TerminalAgent, entriesBefore: Int? = null) {
        if (waitSettleMs <= 0L) return
        withTimeoutOrNull(waitSettleMs) {
            agent.chatState.first { state ->
                val advanced = entriesBefore == null || state.entries.size > entriesBefore
                advanced && (
                    state.status == AiChatStatus.AwaitingConfirmation ||
                        (state.status == AiChatStatus.Idle && !agent.active)
                    )
            }
        }
    }

    private fun resolveConnection(patch: McpAiConnectionPatch?): Pair<AiConnection, String?>? {
        val saved = store.settings.value.connection
        if (patch == null) {
            return saved?.let { it to null }
        }
        val format = patch.format?.let { parseFormat(it) } ?: saved?.format ?: return null
        val address = patch.address?.trim()?.takeIf { it.isNotEmpty() } ?: saved?.address ?: return null
        val model = patch.model?.trim() ?: saved?.model ?: ""
        val conn = AiConnection(
            format = format,
            address = address,
            model = model,
            apiKeySet = saved?.apiKeySet == true || !patch.apiKey.isNullOrBlank(),
            contextLength = patch.contextLength ?: saved?.contextLength,
        )
        return conn to patch.apiKey?.takeIf { it.isNotBlank() }
    }

    private fun chatSnapshot(sessionKey: String): McpAiChat {
        val agent = workspace.existingAgent(sessionKey)
            ?: return McpAiChat(emptyList(), "idle", null)
        val state = agent.chatState.value
        val entries = state.entries.mapNotNull { turn -> turn.toMcp() }.toMutableList()
        val agentState = agent.state
        if (agentState is AgentState.Failed) {
            val failureWord = agentState.failure.wireWord()
            val lastFailed = (entries.lastOrNull() as? McpAiChatEntry.Failed)?.failure
            if (lastFailed != failureWord) {
                entries += McpAiChatEntry.Failed(failureWord)
            }
        }
        val awaiting = (agentState as? AgentState.Asking)?.step?.let { step ->
            McpAiChatStep(
                command = step.command,
                description = resolveText(step.purpose).takeIf { it.isNotBlank() },
            )
        }
        val status = if (awaiting != null) "awaiting" else state.status.wireWord()
        return McpAiChat(entries = entries, status = status, awaiting = awaiting)
    }

    private fun AgentTurn.toMcp(): McpAiChatEntry? = when (this) {
        is AgentTurn.Human -> McpAiChatEntry.Human(text)
        is AgentTurn.Ai -> {
            val content = text.value
            if (content.isBlank()) null else McpAiChatEntry.Ai(content)
        }
        is AgentTurn.Command -> McpAiChatEntry.Command(
            step = McpAiChatStep(
                command = step.command,
                description = resolveText(step.purpose).takeIf { it.isNotBlank() },
            ),
            ran = ran,
            output = output,
        )
        is AgentTurn.Compacted -> McpAiChatEntry.Compacted(summary)
        is AgentTurn.ModelSwitched -> McpAiChatEntry.Model(model)
        is AgentTurn.Failed -> McpAiChatEntry.Failed(failure.wireWord())
    }

    private fun AiSettings.toMcp(): McpAiSettings = McpAiSettings(
        enabled = enabled,
        sendContext = sendContext,
        approval = approval.wireWord(),
        connection = connection?.let {
            McpAiConnection(
                format = it.format.wireWord(),
                address = it.address,
                model = it.model,
                apiKeySet = it.apiKeySet,
                contextLength = it.contextLength,
            )
        },
    )

    private fun AiFormat.wireWord(): String = when (this) {
        AiFormat.OpenAi -> "openai"
        AiFormat.Anthropic -> "anthropic"
    }

    private fun parseFormat(word: String): AiFormat? = when (word.lowercase()) {
        "openai" -> AiFormat.OpenAi
        "anthropic" -> AiFormat.Anthropic
        else -> null
    }

    private fun AiApproval.wireWord(): String = when (this) {
        AiApproval.ReadOnly -> "read-only"
        AiApproval.Every -> "every"
        AiApproval.None -> "none"
    }

    private fun parseApproval(word: String): AiApproval? = when (word.lowercase()) {
        "read-only" -> AiApproval.ReadOnly
        "every" -> AiApproval.Every
        "none" -> AiApproval.None
        else -> null
    }

    private fun AiChatStatus.wireWord(): String = when (this) {
        AiChatStatus.Idle -> "idle"
        AiChatStatus.Thinking -> "thinking"
        AiChatStatus.AwaitingConfirmation -> "awaiting"
        AiChatStatus.RunningCommand -> "running"
        AiChatStatus.Compacting -> "compacting"
    }

    private fun AiFailure.wireWord(): String = when (this) {
        AiFailure.NoKey -> "no_key"
        AiFailure.KeyUnreadable -> "key_unreadable"
        AiFailure.NoConnection -> "no_connection"
        AiFailure.Unreachable -> "unreachable"
        AiFailure.Timeout -> "timeout"
        AiFailure.Unauthorized -> "unauthorized"
        AiFailure.RateLimited -> "rate_limited"
        AiFailure.Rejected -> "rejected"
        AiFailure.Server -> "server"
        AiFailure.Malformed -> "malformed"
        AiFailure.Unexpected -> "unexpected"
    }

    private fun <T> invalid(detail: String): McpOpResult<T> =
        McpOpResult.Failed(McpToolError.Failed(McpFailReason.InvalidArgument, detail))

    private fun <T> notFound(sessionKey: String): McpOpResult<T> =
        McpOpResult.Failed(McpToolError.NotFound("session $sessionKey"))

    private fun <T> unavailable(detail: String): McpOpResult<T> =
        McpOpResult.Failed(McpToolError.Failed(McpFailReason.Unavailable, detail))

    companion object {
        private const val CHAT_WAIT_SETTLE_MS = 30_000L

        fun create(context: Context): AppMcpAiOps {
            val app = context.applicationContext
            val store = AppAiHost.settings(app)
            val client = AppAiHost.client(app)
            val workspace = AppAiHost.workspace(app)
            val envBackend = EnvironmentListing.backend(app)
            val localHost = RealSessions.host(app)
            val sshHost = SshSessions.host(app)

            return AppMcpAiOps(
                store = store,
                checkConnection = client::check,
                listModels = client::models,
                nextReply = client::next,
                workspace = workspace,
                resolveSession = { sessionKey ->
                    val localId = sessionKey.toLongOrNull()
                    if (localId != null) {
                        val snapshot = envBackend.snapshot.value
                        val session = snapshot.terminals.firstOrNull { it.id == localId }
                        val env = session?.let { s -> snapshot.environments.firstOrNull { it.id == s.environmentId } }
                        if (session != null && env != null) {
                            val agentContext = AgentContext(
                                system = env.rootfs?.distribution ?: env.distribution.name.lowercase(),
                                distribution = env.distribution,
                            )
                            val alive = !workspace.isEnded(sessionKey)
                            SessionBinding(
                                context = agentContext,
                                alive = alive,
                                attachTransport = {
                                    val profile = RuntimeProfiles.store(app).profiles.value.profileFor(env)
                                    withContext(Dispatchers.IO) {
                                        localHost.transport(session, env, profile)
                                    }
                                },
                            )
                        } else {
                            null
                        }
                    } else {
                        val sshSession = sshHost.records.value.firstOrNull { it.id == sessionKey }
                        if (sshSession != null) {
                            val host = SshHostStore.create(app).hosts.value.firstOrNull { it.id == sshSession.hostId }
                            SessionBinding(
                                context = AgentContext(
                                    system = host?.system?.id,
                                    distribution = host?.system?.distribution,
                                ),
                                alive = sshSession.connection == SshConnection.Connected,
                                attachTransport = { sshHost.transport(sessionKey) },
                            )
                        } else {
                            null
                        }
                    }
                },
                resolveText = { text ->
                    when (text) {
                        is AgentText.Literal -> text.text
                        is AgentText.Res -> app.getString(text.id, *text.args.toTypedArray())
                    }
                },
            )
        }
    }
}
