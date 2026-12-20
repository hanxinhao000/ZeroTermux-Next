package dev.zerotermux.server.data

import android.content.Context
import dev.zerotermux.R
import dev.zerotermux.access.RemoteCertificate
import dev.zerotermux.access.data.AccessTemplateStore
import dev.zerotermux.access.data.McpServiceStore
import dev.zerotermux.access.data.RemoteAccessStore
import dev.zerotermux.common.RepairMode
import dev.zerotermux.common.RepairSession
import dev.zerotermux.remote.RemoteBackend
import dev.zerotermux.remote.RemoteEventDomain
import dev.zerotermux.remote.RemoteEvents
import dev.zerotermux.remote.data.PairingManager
import dev.zerotermux.remote.data.RemoteAssets
import dev.zerotermux.remote.data.RemoteRequestHandler
import dev.zerotermux.remote.data.RemoteTls
import dev.zerotermux.server.AccessListenerError
import dev.zerotermux.server.AccessListenerStatus
import dev.zerotermux.server.AccessServerStatus
import dev.zerotermux.server.McpEndpointHandler
import java.net.InetAddress
import javax.net.ssl.SSLContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The app's two local-network listeners and the state that tells the settings pages what
 * they are doing. [reconcile] is the only place bind decisions happen: it runs on every
 * settings/config change and every LAN-address notification, (re)binds each listener to
 * the current address set, and records why an enabled listener cannot run. Socket work is
 * quick but blocking, so reconciles serialize on [reconcileMutex] off the caller's thread.
 *
 * The status flow is derived, not stored: listener runtimes, the stores' enabled/port
 * values and the reconcile-time blocker combine into [AccessServerStatus] on every
 * emission, so a client connecting or a socket dying shows up without a reconcile.
 */
/**
 * The loopback addresses the MCP listener binds on top of the LAN set. IPv6 is listed
 * where the device has it: a bind it refuses is skipped by [SocketListener.bind] like any
 * other refused address. Byte-array construction never resolves a name.
 */
private val LOOPBACK_ADDRESSES: List<InetAddress> = listOf(
    InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)),
    InetAddress.getByAddress(ByteArray(16).also { it[15] = 1 }),
)

internal class AccessServer(
    val mcpStore: McpServiceStore,
    val remoteStore: RemoteAccessStore,
    val templateStore: AccessTemplateStore,
    private val remoteHandler: RemoteRequestHandler,
    /**
     * The pairing state machine [remoteHandler] authenticates against — exposed so the
     * pairing UI can [PairingManager.start] a code the handler's [PairingManager.submit]
     * then redeems. Callers must pass the same instance they built the handler with.
     */
    val pairingManager: PairingManager,
    private val mcpHandler: McpEndpointHandler,
    /**
     * The app-side invalidation feed `GET /api/events` streams; [create] merges the
     * access stores' own changes into it before the route sees it.
     */
    private val events: RemoteEvents,
    /** Remote access's display name, for confirmations and command markers. */
    remoteAccessName: () -> String,
    private val tlsProvider: () -> SSLContext?,
    private val lanSource: LanAddressSource,
    private val scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis,
    private val exportStaging: McpBackupStaging? = null,
    private val uploadStaging: McpBackupStaging? = null,
    /**
     * Repair mode holds both listeners: an enabled one stays switched on in settings but
     * does not bind until the session ends, so nothing outside can drive the app meanwhile.
     */
    private val repairMode: StateFlow<RepairSession?> = RepairMode.session,
) {
    private val downloadRoute = exportStaging?.let(::McpBackupDownloadRoute)
    private val uploadRoute = uploadStaging?.let(::McpBackupUploadRoute)
    private val mcpRoute = McpHttpRoute(
        mcpStore,
        { templateStore.templates.value },
        mcpHandler,
        downloadRoute,
        uploadRoute,
    )
    private val remoteRoute = RemoteHttpRoute(
        remoteHandler,
        mcpHandler,
        events,
        remoteAccessName,
        downloadRoute,
        uploadRoute,
    )
    private val mcpListener = SocketListener(
        scope,
        mcpRoute::route,
        now,
        maxContentLength = ::mcpMaxContentLength,
    )
    private val remoteListener = SocketListener(
        scope,
        remoteRoute::route,
        now,
        maxContentLength = ::remoteMaxContentLength,
    )

    private val reconcileMutex = Mutex()
    // Read by publishStatus on the runtime collector's thread as well as written by reconcile.
    @Volatile private var mcpBlocker: AccessListenerError? = null
    @Volatile private var remoteBlocker: AccessListenerError? = null
    private val publishLock = Any()
    private var networkWatch: AutoCloseable? = null

    // The TLS context is rebuilt only when the configured certificate changes — a fresh
    // SSLContext per reconcile would look like a TLS change to SocketListener and rebind
    // every time.
    private var tlsComputed = false
    private var tlsFor: RemoteCertificate? = null
    private var tlsContext: SSLContext? = null

    private val _status = MutableStateFlow(
        AccessServerStatus(
            disabledStatus(mcpStore.settings.value.port),
            disabledStatus(remoteStore.config.value.port),
        ),
    )
    val status: StateFlow<AccessServerStatus> = _status.asStateFlow()

    init {
        // Registered before any reconcile can run: a network change landing between the
        // first bind and a late registration would otherwise never trigger a rebind.
        networkWatch = lanSource.watch { scheduleReconcile() }
        scope.launch {
            launch { mcpStore.settings.collect { scheduleReconcile() } }
            launch { remoteStore.config.collect { scheduleReconcile() } }
            launch { repairMode.map { it != null }.distinctUntilChanged().collect { scheduleReconcile() } }
            launch {
                combine(mcpListener.runtime, remoteListener.runtime) { mcp, remote -> mcp to remote }
                    .collect { publishStatus() }
            }
            scheduleReconcile()
        }
    }

    private fun mcpMaxContentLength(path: String): Long {
        if (uploadStaging == null) return HttpLimits.MAX_BODY_BYTES
        val segments = path.split('/').filter(String::isNotEmpty)
        return if (segments.size == 4 &&
            segments[0] == "mcp" &&
            segments[2] == "backups" &&
            segments[3] == "upload"
        ) {
            McpBackupUploadRoute.MAX_BYTES
        } else {
            HttpLimits.MAX_BODY_BYTES
        }
    }

    private fun remoteMaxContentLength(path: String): Long =
        if (uploadStaging != null && path == RemoteHttpRoute.BACKUP_UPLOAD_PATH) {
            McpBackupUploadRoute.MAX_BYTES
        } else {
            HttpLimits.MAX_BODY_BYTES
        }

    /** Stops both listeners and the network watch; the scope belongs to the caller. */
    fun close() {
        networkWatch?.close()
        networkWatch = null
        mcpListener.close()
        remoteListener.close()
    }

    private fun scheduleReconcile() {
        scope.launch {
            reconcileMutex.withLock { reconcile() }
        }
    }

    /**
     * Reads the stores and the LAN set, then binds or unbinds each listener. Runs on the
     * caller's coroutine — serialized by [reconcileMutex] — and never on the main thread
     * in production because [scope] is a background one.
     */
    private fun reconcile() {
        val lan = lanSource.current()
        val held = repairMode.value != null

        val mcpSettings = mcpStore.settings.value
        mcpBlocker = when {
            !mcpSettings.enabled -> {
                mcpListener.close()
                null
            }
            held -> {
                mcpListener.close()
                AccessListenerError.RepairMode
            }
            // Loopback is bound even with no network: a client on this device reaches MCP
            // without one, so there is no NoNetwork state for MCP.
            else -> {
                val bound = mcpListener.bind((lan + LOOPBACK_ADDRESSES).distinct(), mcpSettings.port, null)
                if (bound == 0) AccessListenerError.BindFailed else null
            }
        }

        val remoteConfig = remoteStore.config.value
        val tls = if (remoteConfig.enabled && !held) currentTlsContext() else null
        remoteBlocker = when {
            !remoteConfig.enabled -> {
                remoteListener.close()
                null
            }
            held -> {
                remoteListener.close()
                AccessListenerError.RepairMode
            }
            // A missing certificate is the durable problem; it outranks a transient
            // no-network state the person cannot fix from here anyway.
            tls == null -> {
                remoteListener.close()
                AccessListenerError.NoCertificate
            }
            lan.isEmpty() -> {
                remoteListener.close()
                AccessListenerError.NoNetwork
            }
            else -> {
                val bound = remoteListener.bind(lan, remoteConfig.port, tls)
                if (bound == 0) AccessListenerError.BindFailed else null
            }
        }
        publishStatus()
    }

    private fun currentTlsContext(): SSLContext? {
        val certificate = remoteStore.config.value.certificate
        if (!tlsComputed || tlsFor != certificate) {
            tlsComputed = true
            tlsFor = certificate
            tlsContext = tlsProvider()
        }
        return tlsContext
    }

    // Reconcile and the runtime collector both publish; without the lock a collector that read
    // the old blocker can store its status after reconcile stored the new one, and nothing
    // publishes again to correct it.
    private fun publishStatus() = synchronized(publishLock) {
        val mcpSettings = mcpStore.settings.value
        val remoteConfig = remoteStore.config.value
        _status.value = AccessServerStatus(
            mcp = statusOf(mcpSettings.enabled, mcpSettings.port, mcpListener.runtime.value, mcpBlocker),
            remoteAccess = statusOf(remoteConfig.enabled, remoteConfig.port, remoteListener.runtime.value, remoteBlocker),
        )
    }

    private fun statusOf(
        enabled: Boolean,
        port: Int,
        runtime: ListenerRuntime,
        blocker: AccessListenerError?,
    ): AccessListenerStatus {
        val error = if (!enabled) {
            null
        } else {
            blocker ?: if (runtime.acceptFailed) AccessListenerError.AcceptFailed else null
        }
        return AccessListenerStatus(
            enabled = enabled,
            running = enabled && error == null && runtime.boundAddresses.isNotEmpty(),
            port = port,
            addresses = runtime.boundAddresses,
            connectedClients = runtime.connectedClients,
            lastConnectedAt = runtime.lastConnectedAt,
            error = error,
        )
    }

    private fun disabledStatus(port: Int): AccessListenerStatus = AccessListenerStatus(
        enabled = false,
        running = false,
        port = port,
        addresses = emptyList(),
        connectedClients = 0,
        lastConnectedAt = null,
        error = null,
    )

    companion object {
        /**
         * The production wiring: the three access stores on their own preference files,
         * the remote request handler over the app's [RemoteBackend], the static web
         * assets, the remote TLS context over the store's sealed certificate key, the MCP
         * endpoint handler over the app's protocol engine, the app's [RemoteEvents] feed
         * plus this server's own access-store changes, and the real LAN watcher.
         */
        fun create(
            context: Context,
            remoteBackend: RemoteBackend,
            mcpHandler: McpEndpointHandler,
            events: RemoteEvents,
        ): AccessServer {
            val app = context.applicationContext
            val mcpStore = McpServiceStore(
                app.getSharedPreferences(McpServiceStore.PREFERENCES_NAME, Context.MODE_PRIVATE),
            )
            val remoteStore = RemoteAccessStore(
                app.getSharedPreferences(RemoteAccessStore.PREFERENCES_NAME, Context.MODE_PRIVATE),
            )
            val templateStore = AccessTemplateStore(
                app.getSharedPreferences(AccessTemplateStore.PREFERENCES_NAME, Context.MODE_PRIVATE),
            )
            val assets = RemoteAssets.fromAssetManager(app.assets)
            val pairing = PairingManager(remoteStore)
            val remoteHandler = RemoteRequestHandler(
                store = remoteStore,
                pairing = pairing,
                backend = remoteBackend,
                templates = { templateStore.templates.value },
                assets = assets,
                templateFlow = templateStore.templates,
            )
            return AccessServer(
                mcpStore = mcpStore,
                remoteStore = remoteStore,
                templateStore = templateStore,
                remoteHandler = remoteHandler,
                pairingManager = pairing,
                mcpHandler = mcpHandler,
                events = RemoteEvents {
                    merge(events.invalidations(), accessInvalidations(remoteStore, mcpStore, templateStore))
                },
                remoteAccessName = { app.getString(R.string.remote_access) },
                tlsProvider = { RemoteTls.sslContext(remoteStore) },
                lanSource = AndroidLanAddressSource(app),
                scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
                exportStaging = McpBackupDownloadRoute.staging(app.filesDir),
                uploadStaging = McpBackupUploadRoute.staging(app.filesDir),
            )
        }

        /**
         * The `access` domain's own changes: the three stores this server owns. The remote
         * config is projected without `lastAccessAt` — every authenticated request stamps
         * it, and an invalidate caused by the page's own refetch would loop forever.
         */
        private fun accessInvalidations(
            remoteStore: RemoteAccessStore,
            mcpStore: McpServiceStore,
            templateStore: AccessTemplateStore,
        ) = merge(
            remoteStore.config
                .map { config ->
                    config.copy(
                        pairedBrowsers = config.pairedBrowsers.map { it.copy(lastAccessAt = null) },
                    )
                }
                .distinctUntilChanged()
                .map { setOf(RemoteEventDomain.ACCESS) },
            mcpStore.services.map { setOf(RemoteEventDomain.ACCESS) },
            mcpStore.settings.map { setOf(RemoteEventDomain.ACCESS) },
            templateStore.templates.map { setOf(RemoteEventDomain.ACCESS) },
        )
    }
}
