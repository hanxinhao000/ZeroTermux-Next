package dev.zerotermux.plugins.data.program

import dev.zerotermux.plugins.ProgramEnd
import dev.zerotermux.plugins.ProgramKey
import dev.zerotermux.plugins.ProgramLimits
import dev.zerotermux.plugins.ProgramRun
import dev.zerotermux.plugins.ProgramStartReason
import dev.zerotermux.plugins.ProgramState
import dev.zerotermux.plugins.ProgramUnavailableReason
import dev.zerotermux.plugins.data.PluginRegionRegistry
import dev.zerotermux.plugins.data.rpc.RpcCodes
import dev.zerotermux.plugins.data.rpc.RpcError
import dev.zerotermux.plugins.data.rpc.RpcHandler
import dev.zerotermux.plugins.data.rpc.RpcReply
import dev.zerotermux.plugins.data.rpc.RpcResult
import dev.zerotermux.plugins.data.rpc.RpcSession
import dev.zerotermux.plugins.data.rpc.RpcSessionEvents
import dev.zerotermux.plugins.region.RegionBehavior
import dev.zerotermux.plugins.region.RegionCatalog
import dev.zerotermux.plugins.region.RegionCategory
import dev.zerotermux.plugins.region.RegionId
import dev.zerotermux.plugins.region.RegionRegisterResult
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/** How a call through an instance went. */
internal sealed interface ProgramCall {
    data class Answered(val result: RpcResult) : ProgramCall

    /** The program could not be used; [start] says why. */
    data class NotStarted(val start: ProgramStart) : ProgramCall
}

/**
 * One plugin's program in one environment: starts on demand, speaks protocol 3 over the
 * process, stops when idle, and backs off or pauses when it keeps crashing (spec section
 * 3). Everything a stopped process leaves behind (region links, subscriptions) is removed
 * here, so the registry never holds links to a program that is not running.
 */
internal class ProgramInstance(
    val key: ProgramKey,
    private val scope: CoroutineScope,
    private val launcher: ProgramLauncher,
    private val registry: PluginRegionRegistry,
    private val api: ProgramApi,
    private val limits: ProgramLimits,
    private val catalog: RegionCatalog,
    /** Why the instance cannot start now, from conditions and the background rule; null when it can. */
    private val blocker: (ProgramKey) -> ProgramUnavailableReason?,
    /** Whether [RegionId] is declared with a `script` for this plugin: a one-shot script handles it, never the program. */
    private val scriptRegion: (ProgramKey, RegionId) -> Boolean = { _, _ -> false },
    private val listener: ProgramRunListener = ProgramRunListener {},
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** One process generation; a stale callback compares against [current] and gives up. */
    private inner class Run(
        val reason: ProgramStartReason,
        val startedAt: Long,
    ) {
        /** Null until the launcher returned a process (and for a launch that failed). */
        var process: ProgramProcess? = null
        var session: RpcSession? = null
        val handshaken = CompletableDeferred<Unit>()
        val exited = CompletableDeferred<Int?>()
        val regions = ConcurrentHashMap.newKeySet<RegionId>()
        var subscribed = false

        @Volatile
        var handshakeMs: Long? = null
        val violations = ArrayDeque<Long>()
        var timeouts = 0
    }

    private val lock = Any()
    private val mutableState = MutableStateFlow<ProgramState>(ProgramState.Stopped)
    val state: StateFlow<ProgramState> get() = mutableState

    private var current: Run? = null
    private var ready: CompletableDeferred<ProgramStart>? = null
    private var idleJob: Job? = null
    private var restartJob: Job? = null
    private val crashTimes = ArrayDeque<Long>()
    private var consecutiveCrashes = 0
    private var runningSince = 0L
    private var views = 0

    /** Pages the program supplies are open; the instance does not idle-stop while any is. */
    fun viewOpened() {
        synchronized(lock) { views++ }
        refreshIdle()
    }

    fun viewClosed() {
        synchronized(lock) { if (views > 0) views-- }
        refreshIdle()
    }

    /**
     * Brings the instance to running, starting it when it is stopped. A call arriving while
     * it starts waits for the same handshake. Stopping, backoff and not-yet-ready come back
     * as [ProgramStart.NotReady] so a chain skips the link instead of waiting.
     */
    suspend fun ensureRunning(reason: ProgramStartReason): ProgramStart {
        val waiting = synchronized(lock) {
            when (mutableState.value) {
                ProgramState.Running -> return ProgramStart.Ready
                ProgramState.Starting -> ready!!
                ProgramState.Stopping, is ProgramState.Backoff -> return ProgramStart.NotReady
                ProgramState.Paused -> return ProgramStart.Paused
                ProgramState.Stopped, is ProgramState.Unavailable -> {
                    val blocked = blocker(key)
                    if (blocked != null) {
                        mutableState.value = ProgramState.Unavailable(blocked)
                        return ProgramStart.Unavailable(blocked)
                    }
                    beginStart(reason)
                }
            }
        }
        return waiting.await()
    }

    /** Starts if needed (the handshake counts against [timeoutMs]), then sends one request. */
    suspend fun call(
        method: String,
        params: JSONObject,
        timeoutMs: Long?,
        reason: ProgramStartReason = ProgramStartReason.Call,
    ): ProgramCall {
        val begun = clock()
        val start = if (timeoutMs == null) {
            ensureRunning(reason)
        } else {
            withTimeoutOrNull(timeoutMs) { ensureRunning(reason) } ?: ProgramStart.NotReady
        }
        if (start != ProgramStart.Ready) return ProgramCall.NotStarted(start)
        val session = synchronized(lock) { current?.session } ?: return ProgramCall.NotStarted(ProgramStart.NotReady)
        val left = timeoutMs?.let { (it - (clock() - begun)).coerceAtLeast(1) }
        return ProgramCall.Answered(session.request(method, params, left))
    }

    /** A notification to the running program; false when it is not running. */
    fun notify(method: String, params: JSONObject): Boolean =
        synchronized(lock) { current?.session }?.notify(method, params) ?: false

    /** The environment or plugin asked it to stop; the program is told to shut down first. */
    suspend fun stop(end: ProgramEnd = ProgramEnd.Stopped) = withContext(NonCancellable) {
        // A start in progress settles first so there is a process to shut down or nothing to stop.
        synchronized(lock) { ready }?.await()
        val run = synchronized(lock) {
            idleJob?.cancel()
            restartJob?.cancel()
            val run = current
            if (run == null) {
                if (mutableState.value is ProgramState.Backoff) mutableState.value = ProgramState.Stopped
                return@withContext
            }
            if (mutableState.value == ProgramState.Stopping) return@withContext
            mutableState.value = ProgramState.Stopping
            run
        }
        val session = run.session
        if (run.handshaken.isCompleted && session != null) {
            withTimeoutOrNull(limits.shutdownTimeoutMs) { session.request("shutdown") }
            session.notify("exit")
        }
        run.process?.closeInput()
        withTimeoutOrNull(limits.exitGraceMs) { run.exited.await() }
        retire(run, end, crashed = false)
    }

    /** A person's "restart": forgets the crash history, then starts the program again. */
    suspend fun restart(): ProgramStart {
        stop()
        synchronized(lock) {
            crashTimes.clear()
            consecutiveCrashes = 0
            if (mutableState.value == ProgramState.Paused) mutableState.value = ProgramState.Stopped
        }
        return ensureRunning(ProgramStartReason.Restart)
    }

    /** The plugin was updated or re-enabled: stop and clear any pause. */
    suspend fun reset() {
        stop()
        synchronized(lock) {
            crashTimes.clear()
            consecutiveCrashes = 0
            mutableState.value = ProgramState.Stopped
        }
    }

    /** Re-evaluates the conditions of a stopped instance so [state] shows why it cannot run. */
    fun refreshAvailability() {
        synchronized(lock) {
            val now = mutableState.value
            if (now == ProgramState.Stopped || now is ProgramState.Unavailable) {
                mutableState.value = blocker(key)?.let { ProgramState.Unavailable(it) } ?: ProgramState.Stopped
            }
        }
    }

    // Must be called under [lock].
    private fun beginStart(reason: ProgramStartReason): CompletableDeferred<ProgramStart> {
        val deferred = CompletableDeferred<ProgramStart>()
        ready = deferred
        mutableState.value = ProgramState.Starting
        val run = Run(reason, clock())
        current = run
        scope.launch { runStart(run, deferred) }
        return deferred
    }

    private suspend fun runStart(run: Run, deferred: CompletableDeferred<ProgramStart>) {
        val launch = try {
            launcher.launch(key, run.reason)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            null
        }
        if (launch == null) {
            retire(run, ProgramEnd.LaunchFailed, crashed = true)
            return
        }
        val session = RpcSession(
            transport = launch.process,
            scope = scope,
            handler = HostHandler(run),
            events = SessionEvents(run),
        )
        run.process = launch.process
        run.session = session
        val begun = clock()
        launch.process.start(
            onBytes = { chunk, offset, length -> session.accept(chunk, offset, length) },
            onEnded = { code ->
                run.exited.complete(code)
                session.inputEnded()
                scope.launch { onProcessEnded(run, code) }
            },
        )
        val answer = withTimeoutOrNull(limits.handshakeTimeoutMs) {
            session.request("initialize", launch.initialize)
        }
        val result = (answer as? RpcResult.Ok)?.result as? JSONObject
        if (result == null || result.opt("protocol") != 3) {
            if (answer != null) session.notify("exit")
            retire(run, ProgramEnd.HandshakeFailed, crashed = true)
            return
        }
        val registrations = registerFromHandshake(run, result)
        val subscriptions = subscribeFromHandshake(run, result)
        val accepted = synchronized(lock) {
            if (current !== run) return@synchronized false
            run.handshakeMs = clock() - begun
            mutableState.value = ProgramState.Running
            runningSince = clock()
            ready = null
            true
        }
        if (!accepted) return
        session.notify("initialized", JSONObject().put("registrations", registrations).put("subscriptions", subscriptions))
        run.handshaken.complete(Unit)
        deferred.complete(ProgramStart.Ready)
        refreshIdle()
    }

    private fun registerFromHandshake(run: Run, result: JSONObject): JSONArray {
        val out = JSONArray()
        val items = result.optJSONArray("registrations") ?: return out
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val region = item.optString("region")
            val outcome = registerRegion(run, item)
            out.put(JSONObject().put("region", region).apply { putOutcome(this, outcome) })
        }
        return out
    }

    private suspend fun subscribeFromHandshake(run: Run, result: JSONObject): JSONArray {
        val out = JSONArray()
        val items = result.optJSONArray("subscriptions") ?: return out
        val events = (0 until items.length()).mapNotNull { items.optString(it).ifEmpty { null } }
        if (events.isEmpty()) return out
        for (status in api.subscribe(key, events)) {
            if (status.refusal == null) run.subscribed = true
            out.put(
                JSONObject().put("event", status.event)
                    .put("status", if (status.refusal == null) "subscribed" else "refused")
                    .apply { status.refusal?.let { put("reason", it) } },
            )
        }
        return out
    }

    private fun putOutcome(target: JSONObject, outcome: RegionRegisterResult) {
        when (outcome) {
            is RegionRegisterResult.Registered -> target.put("status", "registered")
            RegionRegisterResult.NotDeclared -> target.put("status", "refused").put("reason", "not-declared")
            RegionRegisterResult.NoBehaviors -> target.put("status", "refused").put("reason", "no-behaviors")
            is RegionRegisterResult.BeyondDeclaration -> target.put("status", "refused")
                .put("reason", "beyond-declaration")
                .put("beyond", JSONArray(outcome.beyond.map { it.wireName }))
        }
    }

    private fun registerRegion(run: Run, params: JSONObject): RegionRegisterResult {
        val region = RegionId.parse(params.optString("region")) ?: return RegionRegisterResult.NotDeclared
        if (scriptRegion(key, region)) return RegionRegisterResult.NotDeclared
        val names = params.optJSONArray("behaviors")
        val behaviors = names?.let { array ->
            (0 until array.length()).mapNotNull { RegionBehavior.parse(array.optString(it)) }.toSet()
        }.orEmpty()
        val sessions = params.optJSONArray("sessions")?.let { array ->
            (0 until array.length()).map { array.optLong(it) }.toSet()
        }
        val outcome = registry.register(key.pluginId, region, behaviors, key.environmentId, sessions)
        if (outcome is RegionRegisterResult.Registered) {
            run.regions.add(region)
            refreshIdle()
        }
        return outcome
    }

    private suspend fun onProcessEnded(run: Run, code: Int?) {
        val stopping = synchronized(lock) {
            if (current !== run) return
            mutableState.value == ProgramState.Stopping
        }
        // A requested stop finishes in stop(); anything else is the program dying on its own.
        if (stopping) return
        retire(run, if (run.handshaken.isCompleted) ProgramEnd.Exited else ProgramEnd.HandshakeFailed, crashed = true)
    }

    /**
     * Ends [run] once: kills what is left, removes its links, records it and chooses the
     * next state. [crashed] feeds the backoff and pause rules; a requested stop does not.
     */
    private suspend fun retire(run: Run, end: ProgramEnd, crashed: Boolean) {
        val first = synchronized(lock) {
            if (current !== run) return
            current = null
            idleJob?.cancel()
            true
        }
        if (!first) return
        run.session?.close()
        val killError = run.process?.terminate()
        registry.unregisterEnvironment(key.pluginId, key.environmentId)
        api.instanceStopped(key)
        val exitCode = if (run.exited.isCompleted) run.exited.getCompleted() else null
        listener.onRun(
            ProgramRun(
                key, run.reason, run.startedAt, run.handshakeMs, end, exitCode,
                (run.process?.stderrTail ?: "") + (killError?.let { "\n[cleanup failed: ${it.message}]" } ?: ""),
            ),
        )
        val waiters = synchronized(lock) {
            val waiters = ready
            ready = null
            waiters
        }
        waiters?.complete(ProgramStart.Failed)
        synchronized(lock) {
            if (crashed) {
                afterCrash(run, end)
            } else {
                mutableState.value = blocker(key)?.let { ProgramState.Unavailable(it) } ?: ProgramState.Stopped
            }
        }
    }

    // Must be called under [lock].
    private fun afterCrash(run: Run, end: ProgramEnd) {
        val now = clock()
        crashTimes.addLast(now)
        while (crashTimes.isNotEmpty() && now - crashTimes.first() > limits.crashWindowMs) crashTimes.removeFirst()
        consecutiveCrashes = if (run.handshakeMs != null && now - runningSince >= limits.stableRunMs) 1 else consecutiveCrashes + 1
        if (crashTimes.size >= limits.maxCrashesInWindow) {
            mutableState.value = ProgramState.Paused
            return
        }
        val inUse = run.regions.isNotEmpty() || run.subscribed || views > 0
        if (!inUse) {
            mutableState.value = blocker(key)?.let { ProgramState.Unavailable(it) } ?: ProgramState.Stopped
            return
        }
        val delayMs = limits.backoffMs[(consecutiveCrashes - 1).coerceIn(0, limits.backoffMs.lastIndex)]
        mutableState.value = ProgramState.Backoff(now + delayMs)
        restartJob = scope.launch {
            delay(delayMs)
            synchronized(lock) {
                if (mutableState.value !is ProgramState.Backoff) return@launch
                val blocked = blocker(key)
                if (blocked != null) {
                    mutableState.value = ProgramState.Unavailable(blocked)
                } else {
                    beginStart(ProgramStartReason.Restart)
                }
            }
        }
    }

    /** Re-arms the idle timer: running with nothing in flight, no open page and no stream link. */
    private fun refreshIdle() {
        synchronized(lock) {
            idleJob?.cancel()
            idleJob = null
            val run = current ?: return
            if (mutableState.value != ProgramState.Running || !isIdle(run)) return
            idleJob = scope.launch {
                delay(limits.idleStopMs)
                val stillIdle = synchronized(lock) { current === run && isIdle(run) }
                // Stopping cancels the idle timer, so it runs as its own job rather than inside it.
                if (stillIdle) scope.launch { stop(ProgramEnd.Idle) }
            }
        }
    }

    // Must be called under [lock].
    private fun isIdle(run: Run): Boolean {
        if ((run.session?.busyCount ?: 0) > 0 || views > 0) return false
        // Block and notify links die with the process and cost nothing to lose; a stream
        // link covering an open session would drop output the program is still reading.
        return run.regions.none { catalog.find(it)?.category == RegionCategory.Streaming }
    }

    private inner class SessionEvents(private val run: Run) : RpcSessionEvents {
        override fun onViolation(detail: String) {
            val over = synchronized(lock) {
                val now = clock()
                run.violations.addLast(now)
                while (run.violations.isNotEmpty() && now - run.violations.first() > limits.violationWindowMs) {
                    run.violations.removeFirst()
                }
                run.violations.size > limits.maxViolations
            }
            if (over) scope.launch { retire(run, ProgramEnd.ProtocolError, crashed = true) }
        }

        override fun onRequestTimedOut(method: String) {
            val hung = synchronized(lock) { ++run.timeouts >= limits.maxConsecutiveTimeouts }
            if (hung) scope.launch { retire(run, ProgramEnd.Hung, crashed = true) }
        }

        override fun onAnswered() {
            synchronized(lock) { run.timeouts = 0 }
        }

        override fun onBusyChanged(count: Int) = refreshIdle()
    }

    /** Answers what the program asks of the host. */
    private inner class HostHandler(private val run: Run) : RpcHandler {
        override suspend fun onRequest(method: String, params: JSONObject): RpcReply {
            // Registrations from the handshake are applied before any request is served, so
            // the program's first calls see the links it asked for.
            run.handshaken.await()
            return when (method) {
                "region/register" -> {
                    when (val outcome = registerRegion(run, params)) {
                        is RegionRegisterResult.Registered -> RpcReply.Ok(JSONObject().put("status", "registered"))
                        RegionRegisterResult.NotDeclared ->
                            RpcReply.Err(RpcError(-32002, "region not declared", JSONObject().put("region", params.optString("region"))))
                        RegionRegisterResult.NoBehaviors ->
                            RpcReply.Err(RpcError(RpcCodes.INVALID_PARAMS, "no behaviors"))
                        is RegionRegisterResult.BeyondDeclaration -> RpcReply.Err(
                            RpcError(
                                -32002, "beyond declaration",
                                JSONObject().put("beyond", JSONArray(outcome.beyond.map { it.wireName })),
                            ),
                        )
                    }
                }
                "region/unregister" -> {
                    val region = RegionId.parse(params.optString("region"))
                        ?: return RpcReply.Err(RpcError(RpcCodes.INVALID_PARAMS, "invalid region"))
                    val removed = registry.unregister(key.pluginId, region, key.environmentId)
                    run.regions.remove(region)
                    refreshIdle()
                    RpcReply.Ok(JSONObject().put("removed", removed))
                }
                else -> api.onRequest(key, method, params)
            }
        }

        override fun onNotification(method: String, params: JSONObject) = api.onNotification(key, method, params)
    }
}
