package dev.zerotermux.plugins.data.js

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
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
 * the engine's interrupt handler enforces. Each script runs on a thread of its own, in
 * arrival order: its chunks stay in order without locks around the runtime, and a script
 * that runs to its deadline delays only itself, not the other plugins' links.
 */
internal class JsEngineService : Service() {
    private lateinit var messenger: Messenger

    private class Slot(val thread: HandlerThread, val handler: Handler) {
        /** The native runtime; only touched on [thread]. */
        var engine = 0L
    }

    /** Script key to its thread and runtime; only touched on the main thread, which routes messages. */
    private val slots = HashMap<String, Slot>()

    override fun onCreate() {
        super.onCreate()
        messenger = Messenger(
            Handler(Looper.getMainLooper()) { message ->
                route(message)
                true
            },
        )
    }

    override fun onBind(intent: Intent): IBinder = messenger.binder

    override fun onDestroy() {
        slots.values.forEach(::close)
        slots.clear()
        super.onDestroy()
    }

    /** Hands [message] to its script's thread; the message is recycled once this returns, so its parts are copied. */
    private fun route(message: Message) {
        val data = Bundle(message.data)
        val replyTo = message.replyTo
        val key = data.getString(JsEngineWire.KEY) ?: return
        when (message.what) {
            JsEngineWire.LOAD -> {
                val slot = slots.getOrPut(key) {
                    val thread = HandlerThread("$TAG $key").apply { start() }
                    Slot(thread, Handler(thread.looper))
                }
                slot.handler.post { reply(replyTo, JsEngineWire.LOADED, load(slot, data).apply { putString(JsEngineWire.KEY, key) }) }
            }
            JsEngineWire.INVOKE -> {
                val slot = slots[key]
                if (slot == null) {
                    reply(replyTo, JsEngineWire.ANSWER, notLoaded().apply { putInt(JsEngineWire.ID, data.getInt(JsEngineWire.ID)) })
                } else {
                    slot.handler.post { reply(replyTo, JsEngineWire.ANSWER, invoke(slot, data).apply { putInt(JsEngineWire.ID, data.getInt(JsEngineWire.ID)) }) }
                }
            }
            JsEngineWire.UNLOAD -> slots.remove(key)?.let(::close)
        }
    }

    private fun close(slot: Slot) {
        slot.handler.post {
            if (slot.engine != 0L) JsNative.destroy(slot.engine)
            slot.engine = 0L
        }
        slot.thread.quitSafely()
    }

    private fun load(slot: Slot, data: Bundle): Bundle {
        if (slot.engine != 0L) JsNative.destroy(slot.engine)
        slot.engine = 0L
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
            slot.engine = handle
        }
        return answer
    }

    private fun notLoaded() = Bundle().apply {
        putString(JsEngineWire.STATUS, JsEngineWire.STATUS_ERROR)
        putString(JsEngineWire.ERROR, "the script is not loaded")
    }

    private fun invoke(slot: Slot, data: Bundle): Bundle {
        val call = data.getByteArray(JsEngineWire.CALL)
        val bytes = data.getByteArray(JsEngineWire.BYTES)
        if (slot.engine == 0L || call == null || bytes == null) return notLoaded()
        val answer = Bundle()
        val begun = System.nanoTime()
        val result = JsNative.invoke(slot.engine, call, bytes, data.getLong(JsEngineWire.DEADLINE_MS))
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
