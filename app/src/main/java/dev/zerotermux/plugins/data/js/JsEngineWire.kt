package dev.zerotermux.plugins.data.js

/**
 * The messages between the app and [JsEngineService], one [android.os.Messenger] each way.
 * Messengers rather than an AIDL interface: every exchange is one-way and ordered, and a
 * Bundle of strings and byte arrays is all that crosses.
 */
internal object JsEngineWire {
    /** App to engine: evaluate [SOURCE] as script [KEY] under the limits; answered by [LOADED]. */
    const val LOAD = 1

    /** App to engine: run script [KEY]'s `intercept` on [CALL] and [BYTES]; answered by [ANSWER]. */
    const val INVOKE = 2

    /** App to engine: drop script [KEY]'s runtime. No answer. */
    const val UNLOAD = 3

    /** Engine to app: [KEY] loaded, or [ERROR] says why not. */
    const val LOADED = 11

    /** Engine to app: how call [ID] ended. */
    const val ANSWER = 12

    const val KEY = "key"
    const val ID = "id"
    const val SOURCE = "source"
    const val NAME = "name"
    const val MEMORY_BYTES = "memoryBytes"
    const val STACK_BYTES = "stackBytes"
    const val DEADLINE_MS = "deadlineMs"

    /** The call object as UTF-8 JSON, without `args.bytes`, which travels as raw [BYTES]. */
    const val CALL = "call"
    const val BYTES = "bytes"

    /** `ok`, `error` or `timeout`. */
    const val STATUS = "status"
    const val OUTCOME = "outcome"
    const val REASON = "reason"
    const val ERROR = "error"

    /** The call's `zt.log` lines, UTF-8. */
    const val LOGS = "logs"

    const val STATUS_OK = "ok"
    const val STATUS_ERROR = "error"
    const val STATUS_TIMEOUT = "timeout"
}
