package dev.zerotermux.plugins.data.js

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** One plugin version's JS intercept script; a new version is a new script. */
internal data class JsScript(val pluginId: String, val version: String, val path: String) {
    val key: String get() = "$pluginId@$version/$path"
}

/** How one call of a script's `intercept` ended. */
internal sealed interface JsAnswer {
    /** The script's `zt.log` lines for this call. */
    val logs: List<String>

    /** It returned [outcome] (null when the field was missing or not a string) with optional rewritten [bytes] and [reason]. */
    class Returned(val outcome: String?, val bytes: ByteArray?, val reason: String?, override val logs: List<String>) : JsAnswer

    /** It threw, returned something other than an object, or could not be loaded: [message]. */
    class Failed(val message: String, override val logs: List<String> = emptyList()) : JsAnswer

    /** It ran past its deadline and was interrupted, or the answer came too late. */
    class TimedOut(override val logs: List<String> = emptyList()) : JsAnswer

    /** The engine process ended during the call. */
    data object Crashed : JsAnswer {
        override val logs: List<String> = emptyList()
    }
}

internal sealed interface JsCall {
    data class Answered(val answer: JsAnswer) : JsCall

    /** The engine is still starting or the script still loading; the chunk goes through as it was. */
    data object NotReady : JsCall
}

/**
 * What the calls in flight when the engine process ended are told. Every script shares the
 * process, so a crash caused by one script ends the others' calls too; only when a single call
 * was running is it known whose crash it was. With several in flight nobody is blamed (null):
 * their chunks pass as if the engine had not been ready, and the culprit trips the breaker with
 * its own next calls.
 */
internal fun answerForEndedEngine(inFlight: Int): JsAnswer? = if (inFlight == 1) JsAnswer.Crashed else null

/** Runs JS stream links; [JsEngines] in the app, a fake in tests. */
internal interface JsLinkRunner {
    /**
     * Calls [script]'s `intercept` with [call] and its `args.bytes` set to [bytes], waiting at
     * most [deadlineMs].
     */
    suspend fun invoke(script: JsScript, call: JSONObject, bytes: ByteArray, deadlineMs: Long): JsCall

    /** The scripts some enabled plugin links now: loaded ahead of their first chunk, the rest dropped. */
    fun retain(scripts: Set<JsScript>)
}

/** What each script may use; configuration rather than constants, like the stream budgets. */
internal data class JsLimits(
    val memoryBytes: Long = 16L * 1024 * 1024,
    val stackBytes: Long = 256L * 1024,
    /** How long a script's top level may run when it loads. */
    val loadMs: Long = 1000,
    /** Scripts travel to the engine in one Binder transaction, which is limited to about 1 MiB in all. */
    val maxScriptBytes: Int = 256 * 1024,
)

/**
 * The app's side of [JsEngineService]: binds it while some enabled plugin has a JS link,
 * loads each linked script once per engine process, and turns calls into messages.
 *
 * The binding outlives a crash of the engine: the system restarts the service and connects
 * again, and the scripts are loaded anew; calls made meanwhile are [JsCall.NotReady].
 */
internal class JsEngines(
    context: Context,
    private val scope: CoroutineScope,
    /** Reads a script's source from its installed version, or null when it cannot be read. */
    private val source: (JsScript) -> ByteArray?,
    private val limits: JsLimits = JsLimits(),
) : JsLinkRunner {
    private val app = context.applicationContext
    private val lock = Any()
    private val ids = AtomicInteger()
    private val pending = ConcurrentHashMap<Int, CompletableDeferred<Ended>>()

    /** Where the engine's answers arrive; its thread starts with the first binding. */
    private val replies: Messenger by lazy {
        val thread = HandlerThread(TAG).apply { start() }
        Messenger(
            Handler(thread.looper) { message ->
                onReply(message)
                true
            },
        )
    }

    /** How a call in [pending] ended; [answer] is null when the engine process ended and no one is to blame. */
    private class Ended(val answer: JsAnswer?)

    private sealed interface Load {
        data object Loading : Load
        data object Ready : Load
        data class Failed(val message: String) : Load
    }

    // Guarded by [lock].
    private var wanted = emptySet<JsScript>()
    private var bound = false
    private var service: Messenger? = null
    private val loads = HashMap<String, Load>()

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val scripts = synchronized(lock) {
                service = Messenger(binder)
                loads.clear()
                wanted
            }
            scripts.forEach(::load)
        }

        override fun onServiceDisconnected(name: ComponentName) {
            synchronized(lock) {
                service = null
                loads.clear()
            }
            Log.w(TAG, "the JS engine process ended")
            failPending()
        }

        override fun onBindingDied(name: ComponentName) {
            // The system will not reconnect this binding; a new one starts the service again.
            synchronized(lock) {
                service = null
                loads.clear()
                if (bound) {
                    app.unbindService(this)
                    bound = false
                }
            }
            failPending()
            retain(synchronized(lock) { wanted })
        }
    }

    override fun retain(scripts: Set<JsScript>) {
        val (gone, start, connected) = synchronized(lock) {
            val keys = scripts.mapTo(HashSet()) { it.key }
            val gone = loads.keys.filter { it !in keys }
            gone.forEach(loads::remove)
            wanted = scripts
            var start = false
            if (scripts.isEmpty() && bound) {
                app.unbindService(connection)
                bound = false
                service = null
                loads.clear()
            } else if (scripts.isNotEmpty() && !bound) {
                start = true
                bound = true
            }
            Triple(gone, start, service)
        }
        if (start) {
            val intent = Intent(app, JsEngineService::class.java)
            if (!app.bindService(intent, connection, Context.BIND_AUTO_CREATE)) {
                synchronized(lock) { bound = false }
                Log.w(TAG, "the JS engine service could not be bound")
            }
        }
        connected ?: return
        gone.forEach { key -> send(connected, JsEngineWire.UNLOAD, Bundle().apply { putString(JsEngineWire.KEY, key) }) }
        scripts.forEach(::load)
    }

    override suspend fun invoke(script: JsScript, call: JSONObject, bytes: ByteArray, deadlineMs: Long): JsCall {
        val (target, load) = synchronized(lock) { service to loads[script.key] }
        when {
            target == null -> return JsCall.NotReady
            load is Load.Failed -> return JsCall.Answered(JsAnswer.Failed(load.message))
            load == null -> {
                // A load whose message could not be sent is tried again with the next chunk.
                load(script)
                return JsCall.NotReady
            }
            load != Load.Ready -> return JsCall.NotReady
        }
        val id = ids.incrementAndGet()
        val answer = CompletableDeferred<Ended>()
        pending[id] = answer
        val data = Bundle().apply {
            putString(JsEngineWire.KEY, script.key)
            putInt(JsEngineWire.ID, id)
            putByteArray(JsEngineWire.CALL, call.toString().toByteArray(Charsets.UTF_8))
            putByteArray(JsEngineWire.BYTES, bytes)
            putLong(JsEngineWire.DEADLINE_MS, deadlineMs)
        }
        try {
            if (!send(checkNotNull(target), JsEngineWire.INVOKE, data)) return JsCall.Answered(JsAnswer.Crashed)
            val ended = withTimeoutOrNull(deadlineMs) { answer.await() } ?: return JsCall.Answered(JsAnswer.TimedOut())
            return ended.answer?.let(JsCall::Answered) ?: JsCall.NotReady
        } finally {
            pending.remove(id)
        }
    }

    private fun load(script: JsScript) {
        val target = synchronized(lock) {
            if (script !in wanted || loads[script.key] != null) return
            loads[script.key] = Load.Loading
            service
        } ?: return
        scope.launch(Dispatchers.IO) {
            val bytes = source(script)
            val problem = when {
                bytes == null -> "the script ${script.path} cannot be read"
                bytes.size > limits.maxScriptBytes -> "the script ${script.path} is larger than ${limits.maxScriptBytes} bytes"
                else -> null
            }
            if (problem != null) {
                loaded(script.key, problem)
                return@launch
            }
            val data = Bundle().apply {
                putString(JsEngineWire.KEY, script.key)
                putByteArray(JsEngineWire.SOURCE, bytes)
                putString(JsEngineWire.NAME, script.path)
                putLong(JsEngineWire.MEMORY_BYTES, limits.memoryBytes)
                putLong(JsEngineWire.STACK_BYTES, limits.stackBytes)
                putLong(JsEngineWire.DEADLINE_MS, limits.loadMs)
            }
            if (!send(target, JsEngineWire.LOAD, data)) synchronized(lock) { loads.remove(script.key) }
        }
    }

    private fun loaded(key: String, problem: String?) {
        synchronized(lock) {
            // A load answered after the script was dropped, or for an earlier engine process, is stale.
            if (loads[key] != Load.Loading) return
            loads[key] = if (problem == null) Load.Ready else Load.Failed(problem)
        }
        if (problem != null) Log.w(TAG, "$key did not load: $problem")
    }

    private fun onReply(message: Message) {
        val data = message.data
        when (message.what) {
            JsEngineWire.LOADED -> loaded(data.getString(JsEngineWire.KEY) ?: return, data.getString(JsEngineWire.ERROR))
            JsEngineWire.ANSWER -> {
                val logs = data.getStringArrayList(JsEngineWire.LOGS).orEmpty()
                val answer = when (data.getString(JsEngineWire.STATUS)) {
                    JsEngineWire.STATUS_OK -> JsAnswer.Returned(
                        data.getString(JsEngineWire.OUTCOME),
                        data.getByteArray(JsEngineWire.BYTES),
                        data.getString(JsEngineWire.REASON),
                        logs,
                    )
                    JsEngineWire.STATUS_TIMEOUT -> JsAnswer.TimedOut(logs)
                    else -> JsAnswer.Failed(data.getString(JsEngineWire.ERROR) ?: "the script failed", logs)
                }
                pending[data.getInt(JsEngineWire.ID)]?.complete(Ended(answer))
            }
        }
    }

    /** Sends [what]; false when the engine process is gone. */
    private fun send(target: Messenger, what: Int, data: Bundle): Boolean {
        val message = Message.obtain(null, what)
        message.data = data
        message.replyTo = replies
        return try {
            target.send(message)
            true
        } catch (e: RemoteException) {
            Log.w(TAG, "the JS engine could not be reached", e)
            false
        }
    }

    private fun failPending() {
        val calls = pending.values.filterNot { it.isCompleted }
        val answer = answerForEndedEngine(calls.size)
        calls.forEach { it.complete(Ended(answer)) }
    }

    private companion object {
        const val TAG = "ZtJsEngine"
    }
}
