package dev.zerotermux.plugins.data.js

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.util.Log
import dev.zerotermux.BuildConfig

/**
 * Runs plugins' JS intercept scripts (`engine: "js"`) in an isolated process
 * (`android:isolatedProcess`): the process has no permissions, cannot read the app's files
 * and reaches nothing but the app through this binding. A script that crashes the engine
 * ends this process only; the app sees the binding die and lets the chunk through.
 *
 * Every script gets its own runtime, limited in memory and stack, and every call a deadline
 * the engine's interrupt handler enforces. All of it runs on one thread, in arrival order,
 * which keeps each session's chunks in order without locks around the runtimes.
 */
internal class JsEngineService : Service() {
    private val thread = HandlerThread(TAG)
    private lateinit var messenger: Messenger

    /** Script key to native runtime handle; only touched on [thread]. */
    private val engines = HashMap<String, Long>()

    override fun onCreate() {
        super.onCreate()
        thread.start()
        messenger = Messenger(
            Handler(thread.looper) { message ->
                handle(message)
                true
            },
        )
    }

    override fun onBind(intent: Intent): IBinder = messenger.binder

    override fun onDestroy() {
        Handler(thread.looper).post {
            engines.values.forEach(JsNative::destroy)
            engines.clear()
        }
        thread.quitSafely()
        super.onDestroy()
    }

    private fun handle(message: Message) {
        val data = message.data
        val key = data.getString(JsEngineWire.KEY) ?: return
        when (message.what) {
            JsEngineWire.LOAD -> reply(message.replyTo, JsEngineWire.LOADED, load(key, data).apply { putString(JsEngineWire.KEY, key) })
            JsEngineWire.INVOKE -> reply(message.replyTo, JsEngineWire.ANSWER, invoke(key, data).apply { putInt(JsEngineWire.ID, data.getInt(JsEngineWire.ID)) })
            JsEngineWire.UNLOAD -> engines.remove(key)?.let(JsNative::destroy)
        }
    }

    private fun load(key: String, data: Bundle): Bundle {
        engines.remove(key)?.let(JsNative::destroy)
        val answer = Bundle()
        val source = data.getByteArray(JsEngineWire.SOURCE)
        val name = data.getString(JsEngineWire.NAME)
        if (source == null || name == null) return answer.apply { putString(JsEngineWire.ERROR, "the load message is incomplete") }
        val handle = JsNative.create(data.getLong(JsEngineWire.MEMORY_BYTES), data.getLong(JsEngineWire.STACK_BYTES))
        if (handle == 0L) return answer.apply { putString(JsEngineWire.ERROR, "the engine could not be created") }
        val problem = JsNative.load(handle, source, name, data.getLong(JsEngineWire.DEADLINE_MS))
        if (problem != null) {
            JsNative.destroy(handle)
            answer.putString(JsEngineWire.ERROR, String(problem, Charsets.UTF_8))
        } else {
            engines[key] = handle
        }
        return answer
    }

    private fun invoke(key: String, data: Bundle): Bundle {
        val answer = Bundle()
        val handle = engines[key]
        val call = data.getByteArray(JsEngineWire.CALL)
        val bytes = data.getByteArray(JsEngineWire.BYTES)
        if (handle == null || call == null || bytes == null) {
            return answer.apply {
                putString(JsEngineWire.STATUS, JsEngineWire.STATUS_ERROR)
                putString(JsEngineWire.ERROR, "the script is not loaded")
            }
        }
        val begun = System.nanoTime()
        val result = JsNative.invoke(handle, call, bytes, data.getLong(JsEngineWire.DEADLINE_MS))
        val status = result[0] as String
        // The engine's own share of a link's round trip, for the latency measurement of plan E6.
        if (BuildConfig.DEBUG_TOOLS) Log.d(TAG, "invoke bytes=${bytes.size} us=${(System.nanoTime() - begun) / 1_000} $status")
        answer.putString(JsEngineWire.STATUS, status)
        (result[1] as ByteArray?)?.let { answer.putString(JsEngineWire.OUTCOME, String(it, Charsets.UTF_8)) }
        (result[2] as ByteArray?)?.let { answer.putByteArray(JsEngineWire.BYTES, it) }
        (result[3] as ByteArray?)?.let {
            answer.putString(if (status == JsEngineWire.STATUS_OK) JsEngineWire.REASON else JsEngineWire.ERROR, String(it, Charsets.UTF_8))
        }
        @Suppress("UNCHECKED_CAST")
        val logs = result[4] as Array<ByteArray>
        if (logs.isNotEmpty()) answer.putStringArrayList(JsEngineWire.LOGS, logs.mapTo(ArrayList()) { String(it, Charsets.UTF_8) })
        return answer
    }

    private fun reply(to: Messenger?, what: Int, data: Bundle) {
        to ?: return
        val message = Message.obtain(null, what)
        message.data = data
        try {
            to.send(message)
        } catch (e: RemoteException) {
            // The app process is gone; it rebinds and reloads when it comes back.
            Log.w(TAG, "the answer could not reach the app", e)
        }
    }

    private companion object {
        const val TAG = "ZtJsEngine"
    }
}
