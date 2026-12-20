package dev.zerotermux.terminal.data

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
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
import dev.zerotermux.plugins.region.RegionCallOrigin
import dev.zerotermux.runtime.LaunchSpec
import dev.zerotermux.runtime.data.findSuPath
import dev.zerotermux.runtime.data.runtimePaths
import dev.zerotermux.ssh.data.SshSessions
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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

    /** Whether the wake lock is held; the service stays up while it is. */
    private val wakeHeld = MutableStateFlow(false)
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    /** The type only exists from API 34; older systems take whatever the manifest declares. */
    private val foregroundType =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_sessions),
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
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
                    // A Termux session's commands reach the am socket of its environment, so
                    // the socket is up before the session's shell can ask for it.
                    RealSessions.host(this@TerminalSessionService).liveSessions().values.toSet().forEach { id ->
                        if (environmentOf(id) != null) TermuxAmSockets.ensure(this@TerminalSessionService, filesDir, id)
                    }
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
     * Reads an execute request and runs it. A refused request is reported back when the caller
     * asked for a result, and logged otherwise; nothing starts.
     */
    private fun execute(intent: Intent) {
        val pending = pendingResult(intent)
        val dataPath = intent.data?.takeIf { it.scheme == TermuxServiceActions.DATA_SCHEME }?.path
        val parsed = parseTermuxExecute(
            dataPath = dataPath,
            arguments = intent.getStringArrayExtra(TermuxServiceActions.EXTRA_ARGUMENTS)?.toList(),
            workingDirectory = intent.getStringExtra(TermuxServiceActions.EXTRA_CWD),
            background = intent.getBooleanExtra(TermuxServiceActions.EXTRA_BACKGROUND, false),
            runnerName = intent.getStringExtra(TermuxServiceActions.EXTRA_RUNNER),
        )
        val request = when (parsed) {
            is TermuxExecuteParse.Accepted -> parsed.request
            is TermuxExecuteParse.Refused -> {
                Log.w(TAG, "execute refused: ${parsed.reason}")
                pending?.let { sendResult(it, failure(parsed.reason)) }
                return
            }
        }
        // Both runners start from the same launch: the guest program in the environment its
        // host path names. The environment is the one the executable lives in, not a setting.
        val place = environmentFor(request.executable)
        if (place == null) {
            Log.w(TAG, "execute refused: the executable is not inside a Termux environment")
            pending?.let { sendResult(it, failure(NOT_IN_ENVIRONMENT)) }
            return
        }
        when (request.runner) {
            TermuxRunner.TERMINAL_SESSION -> openSession(request, place)
            TermuxRunner.APP_SHELL -> runInBackground(request, place, pending)
        }
    }

    /** Opens a new terminal session that runs the program, like a session the person opened. */
    private fun openSession(request: TermuxExecuteRequest, place: EnvironmentPath) {
        scope.launch {
            withContext<Unit>(Dispatchers.IO) {
                val backend = EnvironmentListing.backend(this@TerminalSessionService)
                val environment = environmentOf(place.environmentId) ?: return@withContext
                val sessionId = backend.newSession(environment.id, null, RegionCallOrigin.Plugin) ?: return@withContext
                val record = backend.snapshot.value.terminals.firstOrNull { it.id == sessionId } ?: return@withContext
                val spec = launchFor(environment, request, place) ?: return@withContext
                val host = RealSessions.host(this@TerminalSessionService)
                host.setOverride(sessionId, SessionOverride(spec))
                host.ensure(record, environment, null) { _, e ->
                    Log.w(TAG, "execute could not start session $sessionId", e)
                }
            }
        }
    }

    /** Runs the program with no terminal and sends its output to the caller's PendingIntent. */
    private fun runInBackground(request: TermuxExecuteRequest, place: EnvironmentPath, pending: PendingIntent?) {
        backgroundTasks.value += 1
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    val environment = environmentOf(place.environmentId)
                        ?: return@withContext failure(NOT_IN_ENVIRONMENT)
                    val spec = launchFor(environment, request, place)
                        ?: return@withContext failure("the environment cannot run programs")
                    commandResult(runBackgroundCommand(spec))
                } catch (e: IOException) {
                    Log.w(TAG, "background command ${request.executable} could not run", e)
                    failure(e.message ?: "the command could not run")
                }
            }
            backgroundTasks.value -= 1
            pending?.let { sendResult(it, result) }
        }
    }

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

    /** The environment an executable path is inside, by its canonical location. */
    private fun environmentFor(executable: String): EnvironmentPath? {
        val root = File(filesDir, "environments").canonicalPath
        return environmentPathOf(root, File(executable).canonicalPath)
    }

    /** Ends every terminal session and releases the wake lock: the service's own "exit". */
    private fun stopTerminalSessions() {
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

    /** The PendingIntent the caller asked the result to go to; null when it asked for none. */
    private fun pendingResult(intent: Intent): PendingIntent? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(TermuxServiceActions.EXTRA_PENDING_INTENT, PendingIntent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(TermuxServiceActions.EXTRA_PENDING_INTENT)
        }

    private fun sendResult(pending: PendingIntent, result: Bundle) {
        val intent = Intent().putExtra(TermuxServiceActions.RESULT_EXTRA, result)
        try {
            pending.send(this, 0, intent)
        } catch (e: PendingIntent.CanceledException) {
            Log.w(TAG, "the caller cancelled its result", e)
        }
    }

    private fun commandResult(result: TermuxCommandResult): Bundle = Bundle().apply {
        putString("stdout", result.stdout)
        putLong("stdout_original_length", result.stdoutLength)
        putString("stderr", result.stderr)
        putLong("stderr_original_length", result.stderrLength)
        putInt("exitCode", result.exitCode)
        putInt("err", 0)
    }

    private fun failure(reason: String): Bundle = Bundle().apply {
        putString("stdout", "")
        putLong("stdout_original_length", 0)
        putString("stderr", "")
        putLong("stderr_original_length", 0)
        putInt("exitCode", -1)
        putInt("err", 1)
        putString("errmsg", reason)
    }

    private fun notification(count: Int): Notification {
        val launch = packageManager.getLaunchIntentForPackage(packageName)
        val pending = launch?.let {
            PendingIntent.getActivity(
                this, 0, it,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_terminal)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(resources.getQuantityString(R.plurals.sessions_running, count, count))
            .setContentIntent(pending)
            .setOngoing(true)
            .build()
    }

    private companion object {
        const val TAG = "TerminalSessionService"
        const val CHANNEL_ID = "terminal_sessions"
        const val NOTIFICATION_ID = 1

        /** The tags the official service uses, so a wake lock dump reads the same. */
        const val WAKE_LOCK_TAG = "termux:service-wakelock"
        const val WIFI_LOCK_TAG = "termux:service-wifilock"

        const val NOT_IN_ENVIRONMENT = "the executable is not inside a Termux environment"
    }
}
