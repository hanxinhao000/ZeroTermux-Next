package dev.zerotermux.terminal.data

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.core.app.ServiceCompat
import dev.zerotermux.R
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.SessionStart
import dev.zerotermux.environment.data.EnvironmentListing
import dev.zerotermux.environment.data.canReadSharedStorage
import dev.zerotermux.environment.data.detectRootManager
import dev.zerotermux.environment.data.environmentLaunchSpec
import dev.zerotermux.plugins.data.PluginEntryRunner
import dev.zerotermux.plugins.region.RegionCallOrigin
import dev.zerotermux.runtime.LaunchSpec
import dev.zerotermux.runtime.data.findSuPath
import dev.zerotermux.runtime.data.runtimePaths
import dev.zerotermux.terminal.ObservableTransport
import dev.zerotermux.terminal.TerminalScreenText
import dev.zerotermux.ssh.data.SshSessions
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The notification channel of the terminal service and of the short foreground start RUN_COMMAND needs. */
internal const val SESSIONS_CHANNEL_ID = "terminal_sessions"

/** Creates the channel; creating an existing one changes nothing. */
internal fun ensureSessionsChannel(context: Context) {
    context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(
        NotificationChannel(
            SESSIONS_CHANNEL_ID,
            context.getString(R.string.notification_channel_sessions),
            NotificationManager.IMPORTANCE_LOW,
        ),
    )
}

/** The foreground type of these services: it only exists from API 34, older systems take what the manifest declares. */
internal fun sessionsForegroundType(): Int =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
    } else {
        0
    }

/**
 * Keeps the process — and with it every pty child [SessionHost] spawned — alive while real
 * terminal sessions run, so leaving the app or switching pages never kills a shell. The
 * service mirrors [SessionHost.runningCount] into a one-line notification and stops itself
 * when nothing keeps it: no session, no background command and no wake lock.
 *
 * It also answers the intents of the official Termux service ([TermuxServiceActions]): an
 * execute request opens a terminal session or runs a background command, the wake lock keeps
 * the CPU and Wi-Fi awake, and stop ends the terminal sessions.
 *
 * The foreground type is `specialUse`: sessions are work the person explicitly started and
 * expects to keep running, which none of the typed categories (dataSync, remoteMessaging,
 * mediaPlayback…) describes honestly; the manifest carries the required subtype property.
 */
internal class TerminalSessionService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** Background commands still running; each one keeps the service up until it ends. */
    private val backgroundTasks = MutableStateFlow(0)

    /** Names of the background commands running, for the `no-shell-with-name` mode. */
    private val runningTaskNames = mutableMapOf<String, Int>()

    /** Background commands whose caller waits for the result; a stop request kills these. */
    private val tasks: MutableSet<Process> = ConcurrentHashMap.newKeySet()
    private val killedTasks: MutableSet<Process> = ConcurrentHashMap.newKeySet()

    /** Sessions whose caller waits for the result and that a stop request ended. */
    private val stoppedSessions: MutableSet<Long> = ConcurrentHashMap.newKeySet()
    private val watchedSessions: MutableSet<Long> = ConcurrentHashMap.newKeySet()

    /** Whether the wake lock is held; the service stays up while it is. */
    private val wakeHeld = MutableStateFlow(false)
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val foregroundType = sessionsForegroundType()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureSessionsChannel(this)
        scope.launch {
            // Local ptys and SSH sessions share this one foreground lifetime; either kind
            // alone keeps the process — and every session in it — alive.
            combine(
                RealSessions.host(this@TerminalSessionService).runningCount,
                SshSessions.host(this@TerminalSessionService).runningCount,
                backgroundTasks,
                wakeHeld,
            ) { pty, ssh, tasks, wake -> Triple(pty + ssh, tasks, wake) }.collectLatest { (sessions, tasks, wake) ->
                if (sessions <= 0 && tasks <= 0 && !wake) {
                    ServiceCompat.stopForeground(this@TerminalSessionService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    stopSelf()
                } else {
                    ServiceCompat.startForeground(
                        this@TerminalSessionService,
                        NOTIFICATION_ID,
                        notification(sessions),
                        foregroundType,
                    )
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // startForegroundService gives a few seconds; the collector above posts the real one.
        val running = RealSessions.host(this).runningCount.value +
            SshSessions.host(this).runningCount.value
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification(running.coerceAtLeast(1)),
            foregroundType,
        )
        when (intent?.action) {
            TermuxServiceActions.EXECUTE -> execute(intent)
            TermuxServiceActions.STOP -> stopTerminalSessions()
            TermuxServiceActions.WAKE_LOCK -> setWakeLock(true)
            TermuxServiceActions.WAKE_UNLOCK -> setWakeLock(false)
            // A start without an action is how the app itself starts the service for a session.
            null -> Unit
            else -> Log.w(TAG, "ignored an intent action the terminal service does not answer")
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        // The service only dies with its sessions already gone, or when the system takes it;
        // sessions themselves are process-level and outlive it either way.
        releaseWakeLocks()
        scope.cancel()
        super.onDestroy()
    }

    /**
     * Reads an execute request and runs it. A refused request is reported back to the caller
     * when it asked for a result, and logged otherwise; nothing starts.
     */
    private fun execute(intent: Intent) {
        val pending = termuxPendingResult(intent, TermuxServiceActions.EXTRA_PENDING_INTENT)
        val parsed = parseTermuxExecute(executeInputOf(intent))
        val request = when (parsed) {
            is TermuxExecuteParse.Accepted -> parsed.request
            is TermuxExecuteParse.Refused -> {
                Log.w(TAG, "execute refused: ${parsed.reason}")
                // The official service has not read the caller's PendingIntent yet for an
                // unknown runner, so nothing goes back for it.
                if (parsed.reportable) {
                    pending?.let { sendTermuxResult(this, it, termuxFailure(parsed.reason)) }
                }
                return
            }
        }
        // Both runners start from the same launch: the guest program in the environment its
        // host path names. The environment is the one the executable lives in, not a setting;
        // a session without a program is a login shell of the default environment.
        val place = request.executable?.let { placeOfProgram(this, it) }
        val environmentId = place?.environmentId ?: defaultTermuxEnvironmentId(this).takeIf { request.executable == null }
        if (environmentId == null) {
            Log.w(TAG, "execute refused: $NOT_IN_ENVIRONMENT")
            pending?.let { sendTermuxResult(this, it, termuxFailure(NOT_IN_ENVIRONMENT)) }
            return
        }
        val delivery = ResultDelivery(this, pending, request.resultFiles, environmentId)
        when (request.runner) {
            TermuxRunner.TERMINAL_SESSION -> openSession(request, place, environmentId, delivery)
            TermuxRunner.APP_SHELL -> runInBackground(request, place, environmentId, delivery)
        }
    }

    /** Opens a new terminal session that runs the program, like a session the person opened. */
    private fun openSession(
        request: TermuxExecuteRequest,
        place: EnvironmentPath?,
        environmentId: Long,
        delivery: ResultDelivery,
    ) {
        val commandId = nextCommandId()
        // A caller waiting for the result keeps the service up until it has been sent: the
        // service stops itself when the last session ends, which would cancel the watcher of a
        // command that exits at once (found on a device: its result never arrived).
        if (delivery.expectsResult) backgroundTasks.value += 1
        scope.launch {
            try {
                startSession(request, place, environmentId, delivery, commandId)
            } finally {
                if (delivery.expectsResult) backgroundTasks.value -= 1
            }
        }
    }

    private suspend fun startSession(
        request: TermuxExecuteRequest,
        place: EnvironmentPath?,
        environmentId: Long,
        delivery: ResultDelivery,
        commandId: Int,
    ) {
        withContext<Unit>(Dispatchers.IO) {
            val backend = EnvironmentListing.backend(this@TerminalSessionService)
            val host = RealSessions.host(this@TerminalSessionService)
            val environment = environmentOf(environmentId)
            if (environment == null) {
                delivery.deliver(termuxFailure(NOT_IN_ENVIRONMENT), request.executable.orEmpty())
                return@withContext
            }
            val name = request.shellName
            if (request.shellCreateMode == TermuxShellCreateMode.NO_SHELL_WITH_NAME) {
                val running = backend.snapshot.value.terminals.any {
                    it.environmentId == environmentId && it.title == name && !host.isStopped(it.id)
                }
                // A session of that name is the one the request wants; nothing new starts.
                if (running) {
                    handleSessionAction(request.sessionAction)
                    return@withContext
                }
            }
            val failed = { reason: String? ->
                val label = "($commandId) ${request.commandLabel}"
                Log.w(TAG, "execute could not start a session for $label: $reason")
                delivery.deliver(
                    termuxFailure("Failed to execute \"$label\" termux session command"),
                    request.executable.orEmpty(),
                )
            }
            // A session can only open in a running environment, and after the app process
            // died or the device restarted every environment is stopped: the request starts it.
            val awaited = PluginEntryRunner.awaitRunning(
                backend.snapshot, { id -> backend.start(id, RegionCallOrigin.Plugin) }, environment.id,
            )
            if (awaited !is PluginEntryRunner.AwaitResult.Running) {
                failed("the environment did not start: $awaited")
                return@withContext
            }
            val sessionId = backend.newSession(environment.id, name, RegionCallOrigin.Plugin)
            val record = backend.snapshot.value.terminals.firstOrNull { it.id == sessionId }
            if (sessionId == null || record == null) {
                failed(null)
                return@withContext
            }
            if (place != null) {
                val spec = launchFor(environment, request, place)
                if (spec == null) {
                    failed("the environment cannot run programs")
                    return@withContext
                }
                host.setOverride(sessionId, SessionOverride(spec))
            }
            if (!host.ensure(record, environment, null) { _, e -> Log.w(TAG, "execute could not start session $sessionId", e) }) {
                failed(null)
                return@withContext
            }
            handleSessionAction(request.sessionAction)
            if (delivery.expectsResult) watchSession(sessionId, request, delivery)
        }
    }

    /**
     * Sends the result of a session once its program ends: the screen the person would read as
     * the output, and the status the program exited with. A session the stop request ended
     * reports the kill the official service reports.
     */
    private suspend fun watchSession(sessionId: Long, request: TermuxExecuteRequest, delivery: ResultDelivery) {
        val transport = RealSessions.host(this).transport(sessionId) as? ObservableTransport ?: return
        val observer = transport.attachObserver()
        val screen = TerminalScreenText()
        screen.feed(observer.snapshot)
        watchedSessions += sessionId
        try {
            observer.output.collect { screen.feed(it) }
        } finally {
            watchedSessions -= sessionId
        }
        val status = observer.exitStatus.first { it != null }
        val killed = stoppedSessions.remove(sessionId)
        val data = TermuxResultData(
            stdout = screen.text(),
            exitCode = if (killed) KILLED_EXIT_CODE else status,
            errors = if (killed) listOf(TermuxResultError(ERRNO_FAILED, SIGKILL_MESSAGE)) else emptyList(),
        )
        delivery.deliver(data, request.executable.orEmpty())
    }

    /** Runs the program with no terminal and sends its output to the caller. */
    private fun runInBackground(
        request: TermuxExecuteRequest,
        place: EnvironmentPath?,
        environmentId: Long,
        delivery: ResultDelivery,
    ) {
        val name = request.shellName
        // A task of that name is the one the request wants; nothing new starts.
        if (request.shellCreateMode == TermuxShellCreateMode.NO_SHELL_WITH_NAME && name != null && runningTaskNames[name] != null) {
            return
        }
        val label = "(${nextCommandId()}) ${request.commandLabel}"
        if (place == null) {
            delivery.deliver(termuxFailure("Executable not set \"$label\" for shell command"), "")
            return
        }
        backgroundTasks.value += 1
        name?.let { runningTaskNames.merge(it, 1, Int::plus) }
        scope.launch {
            val data = withContext(Dispatchers.IO) {
                try {
                    val environment = environmentOf(environmentId)
                        ?: return@withContext termuxFailure(NOT_IN_ENVIRONMENT)
                    val spec = launchFor(environment, request, place)
                        ?: return@withContext termuxFailure("the environment cannot run programs")
                    RealSessions.host(this@TerminalSessionService).commandStarting(environment)
                    val log: ((String, String) -> Unit)? = request.logLevel?.takeIf { it > 0 }?.let {
                        { stream: String, line: String -> Log.v(OUTPUT_TAG, "[$stream] $line"); Unit }
                    }
                    var started: Process? = null
                    val outcome = try {
                        runBackgroundCommand(spec, stdin = request.stdin, onOutputLine = log, onStarted = { process ->
                            started = process
                            if (delivery.expectsResult) tasks += process
                        })
                    } finally {
                        started?.let { tasks -= it }
                    }
                    val data = outcome.toData()
                    if (started?.let { killedTasks.remove(it) } == true) {
                        data.withError(TermuxResultError(ERRNO_FAILED, SIGKILL_MESSAGE)).copy(exitCode = KILLED_EXIT_CODE)
                    } else {
                        data
                    }
                } catch (e: IOException) {
                    Log.w(TAG, "background command ${request.executable} could not run", e)
                    termuxFailure("Failed to execute \"$label\" app shell command")
                }
            }
            backgroundTasks.value -= 1
            name?.let { runningTaskNames.compute(it) { _, count -> count?.minus(1)?.takeIf { left -> left > 0 } } }
            delivery.deliver(data, request.executable.orEmpty())
        }
    }

    /**
     * What a new session does to the screen. The official service opens its activity for the
     * first two actions; here that is the app, which needs the "display over other apps"
     * permission when it is started from a service, as in the official app. Which session the
     * app then shows is the app's own state.
     */
    private fun handleSessionAction(action: Int) {
        val opens = action == TermuxServiceActions.SESSION_ACTION_SWITCH_AND_OPEN ||
            action == TermuxServiceActions.SESSION_ACTION_KEEP_AND_OPEN
        if (!opens) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !Settings.canDrawOverlays(this)) {
            Log.w(TAG, "the app was not opened for the new session: display over other apps is not allowed")
            return
        }
        val launch = packageManager.getLaunchIntentForPackage(packageName) ?: return
        startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** The raw extras of an execute intent. */
    private fun executeInputOf(intent: Intent) = TermuxExecuteInput(
        dataPath = intent.data?.takeIf { it.scheme == TermuxServiceActions.DATA_SCHEME }
            ?.let { uri -> uri.path.orEmpty() + uri.fragment?.let { "#$it" }.orEmpty() },
        arguments = intent.getStringArrayExtra(TermuxServiceActions.EXTRA_ARGUMENTS)?.toList()?.takeIf { it.isNotEmpty() },
        workingDirectory = intent.getStringExtra(TermuxServiceActions.EXTRA_CWD),
        background = intent.getBooleanExtra(TermuxServiceActions.EXTRA_BACKGROUND, false),
        runnerName = intent.getStringExtra(TermuxServiceActions.EXTRA_RUNNER),
        stdin = intent.getStringExtra(TermuxServiceActions.EXTRA_STDIN),
        commandLabel = intent.getStringExtra(TermuxServiceActions.EXTRA_LABEL),
        shellName = intent.getStringExtra(TermuxServiceActions.EXTRA_SHELL_NAME),
        shellCreateMode = intent.getStringExtra(TermuxServiceActions.EXTRA_SHELL_CREATE_MODE),
        sessionAction = intent.getStringExtra(TermuxServiceActions.EXTRA_SESSION_ACTION),
        commandDescription = intent.getStringExtra(TermuxServiceActions.EXTRA_COMMAND_DESCRIPTION),
        commandHelp = intent.getStringExtra(TermuxServiceActions.EXTRA_COMMAND_HELP),
        pluginApiHelp = intent.getStringExtra(TermuxServiceActions.EXTRA_PLUGIN_API_HELP),
        logLevel = intent.getStringExtra(TermuxServiceActions.EXTRA_BACKGROUND_CUSTOM_LOG_LEVEL),
        resultDirectory = intent.getStringExtra(TermuxServiceActions.EXTRA_RESULT_DIRECTORY),
        resultSingleFile = intent.getBooleanExtra(TermuxServiceActions.EXTRA_RESULT_SINGLE_FILE, false),
        resultFileBasename = intent.getStringExtra(TermuxServiceActions.EXTRA_RESULT_FILE_BASENAME),
        resultFileOutputFormat = intent.getStringExtra(TermuxServiceActions.EXTRA_RESULT_FILE_OUTPUT_FORMAT),
        resultFileErrorFormat = intent.getStringExtra(TermuxServiceActions.EXTRA_RESULT_FILE_ERROR_FORMAT),
        resultFilesSuffix = intent.getStringExtra(TermuxServiceActions.EXTRA_RESULT_FILES_SUFFIX),
    )

    /** The launch of the guest program, as a session of [environment] starts it. */
    private fun launchFor(
        environment: LinuxEnvironment,
        request: TermuxExecuteRequest,
        place: EnvironmentPath,
    ): LaunchSpec? {
        val start = SessionStart(
            command = listOf(place.guestPath) + request.arguments,
            workingDirectory = request.workingDirectory ?: "$GUEST_FILES_DIR/home",
            variables = emptyMap(),
        )
        return environmentLaunchSpec(
            filesDir,
            runtimePaths(this).copy(suPath = findSuPath()),
            environment,
            profile = null,
            sharedStorageReadable = canReadSharedStorage(this),
            rootManager = detectRootManager(this),
            start = start,
        )
    }

    /** The environment record for [id] when it is a Termux environment; null otherwise. */
    private fun environmentOf(id: Long): LinuxEnvironment? =
        EnvironmentListing.backend(this).snapshot.value.environments
            .firstOrNull { it.id == id && it.runtime == RuntimeKind.Termux }

    /** Ends every terminal session and releases the wake lock: the service's own "exit". */
    private fun stopTerminalSessions() {
        // The callers waiting for a result are told their command was killed, not that it ended.
        stoppedSessions += watchedSessions
        tasks.forEach { process ->
            killedTasks += process
            process.destroyForcibly()
        }
        RealSessions.host(this).closeAll()
        setWakeLock(false)
    }

    /**
     * Holds or releases the CPU and Wi-Fi locks. Acquisition is idempotent, so a repeated wake
     * request does not stack locks the release would then have to count.
     */
    private fun setWakeLock(held: Boolean) {
        if (held) {
            if (wakeLock == null) {
                wakeLock = getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
                    .apply {
                        setReferenceCounted(false)
                        acquire()
                    }
            }
            if (wifiLock == null) {
                wifiLock = getSystemService(WifiManager::class.java)
                    .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, WIFI_LOCK_TAG)
                    .apply {
                        setReferenceCounted(false)
                        acquire()
                    }
            }
        } else {
            releaseWakeLocks()
        }
        wakeHeld.value = held
    }

    private fun releaseWakeLocks() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        wifiLock?.let { if (it.isHeld) it.release() }
        wifiLock = null
    }

    private fun notification(count: Int): Notification {
        val launch = packageManager.getLaunchIntentForPackage(packageName)
        val pending = launch?.let {
            PendingIntent.getActivity(
                this, 0, it,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        }
        return Notification.Builder(this, SESSIONS_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_terminal)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(resources.getQuantityString(R.plurals.sessions_running, count, count))
            .setContentIntent(pending)
            .setOngoing(true)
            .build()
    }

    private companion object {
        const val TAG = "TerminalSessionService"
        const val NOTIFICATION_ID = 1

        /** The tags the official service uses, so a wake lock dump reads the same. */
        const val WAKE_LOCK_TAG = "termux:service-wakelock"
        const val WIFI_LOCK_TAG = "termux:service-wifilock"

        const val NOT_IN_ENVIRONMENT = "the executable is not inside a Termux environment"
        const val OUTPUT_TAG = "ZeroTermuxCommand"

        /** The status of a command ended with SIGKILL, and the reason the official service gives for it. */
        const val KILLED_EXIT_CODE = 137
        const val SIGKILL_MESSAGE = "Sending SIGKILL to process on user request or because android is killing the execution service"

        /** The official shell ids count up from zero for every command the service starts. */
        private val commandIds = AtomicInteger(0)

        fun nextCommandId(): Int = commandIds.getAndIncrement()
    }
}
