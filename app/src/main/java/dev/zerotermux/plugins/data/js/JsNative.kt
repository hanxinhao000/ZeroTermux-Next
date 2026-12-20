package dev.zerotermux.plugins.data.js

/**
 * QuickJS-ng behind app/src/main/cpp/js/ztjs.c (libztjs.so, built by tools/upstream.py).
 * Only [JsEngineService] calls it, so the library is only ever loaded in the isolated
 * process. Text crosses as UTF-8 byte arrays; see ztjs.c for why.
 */
internal object JsNative {
    init {
        System.loadLibrary("ztjs")
    }

    /** A runtime and context limited to [memoryBytes] of heap and [stackBytes] of stack; 0 when out of memory. */
    @JvmStatic
    external fun create(memoryBytes: Long, stackBytes: Long): Long

    @JvmStatic
    external fun destroy(handle: Long)

    /** Runs [source]'s top level; null when it defined a global `intercept`, otherwise why not (UTF-8). */
    @JvmStatic
    external fun load(handle: Long, source: ByteArray, name: String, deadlineMs: Long): ByteArray?

    /**
     * Calls `intercept` with [call] (UTF-8 JSON) whose `args.bytes` is [bytes]. Answers
     * `[status, outcome, bytes, reason or error, logs]`: status is a [JsEngineWire] status
     * word, the rest UTF-8 byte arrays or null, logs an array of them.
     */
    @JvmStatic
    external fun invoke(handle: Long, call: ByteArray, bytes: ByteArray, deadlineMs: Long): Array<Any?>
}
