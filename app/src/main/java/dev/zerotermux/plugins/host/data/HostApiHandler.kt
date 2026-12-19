package dev.zerotermux.plugins.host.data

import dev.zerotermux.plugins.host.HostApiCapability
import dev.zerotermux.plugins.host.HostApiCodes
import dev.zerotermux.plugins.host.HostApiEnvironments
import dev.zerotermux.plugins.host.HostApiError
import dev.zerotermux.plugins.host.HostApiEvent
import dev.zerotermux.plugins.host.HostApiEventQueue
import dev.zerotermux.plugins.host.HostApiLogLevel
import dev.zerotermux.plugins.host.HostApiLogSink
import dev.zerotermux.plugins.host.HostApiMethods
import dev.zerotermux.plugins.host.HostApiPluginCalls
import dev.zerotermux.plugins.host.HostApiSessions
import dev.zerotermux.plugins.host.HostApiViews
import dev.zerotermux.plugins.host.HostCallException
import dev.zerotermux.plugins.host.HostClipboard
import dev.zerotermux.plugins.host.HostEnvironmentInfo
import dev.zerotermux.plugins.host.HostNotifier
import dev.zerotermux.plugins.host.HostSessionInfo
import dev.zerotermux.plugins.host.HostVibrator
import dev.zerotermux.plugins.host.PluginHostUi
import dev.zerotermux.plugins.host.PluginSecretProvider
import dev.zerotermux.plugins.openablePluginUri
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/** Everything one plugin instance's handler may reach; a null backend answers "unsupported". */
internal data class HostApiContext(
    val pluginId: String,
    /** The manifest's declared capabilities. */
    val capabilities: Set<HostApiCapability>,
    /** Names from the manifest's `contributes.secrets`. */
    val secretNames: Set<String>,
    val environmentId: Long,
    val guestDataDir: String,
    val dataDir: File,
    val environments: HostApiEnvironments? = null,
    val sessions: HostApiSessions? = null,
    val notifier: HostNotifier? = null,
    val clipboard: HostClipboard? = null,
    val vibrator: HostVibrator? = null,
    val ui: PluginHostUi? = null,
    val secrets: PluginSecretProvider? = null,
    val storage: PluginStateStore? = null,
    val calls: HostApiPluginCalls? = null,
    val views: HostApiViews? = null,
    val events: HostApiEventQueue? = null,
    val log: HostApiLogSink? = null,
    val clockMs: () -> Long = System::currentTimeMillis,
)

/** The wire form of an environment, as `environment/get` and the `environment.*` events report it. */
internal fun HostEnvironmentInfo.toWire(): Map<String, Any?> = mapOf(
    "id" to id,
    "name" to name,
    "os" to mapOf("id" to osId, "idLike" to osIdLike, "versionId" to osVersionId),
    "runtime" to runtime,
    "root" to root,
    "state" to state,
)

/** The wire form of a session, as `session/get` and the `session.list` event report it. */
internal fun HostSessionInfo.toWire(): Map<String, Any?> = mapOf(
    "id" to id,
    "number" to number,
    "environmentId" to environmentId,
    "title" to title,
    "origin" to origin,
    "startedAt" to startedAt,
    "ended" to ended,
)

/**
 * Serves the protocol 3 host API for one plugin instance. [handle] takes a method and its
 * parsed `params` and returns the `result` or throws [HostApiError]; the transport turns
 * either into a JSON-RPC line. The capability gate is the first step, so an undeclared
 * method never reaches decoding or a backend. `log/write` is a notification: the transport
 * discards its result and errors.
 */
internal class HostApiHandler(private val ctx: HostApiContext) {
    private val notifySeq = AtomicInteger()
    private var logWindowStart = 0L
    private var logInWindow = 0
    private var logDropped = 0

    suspend fun handle(method: String, params: Map<String, Any?>): Any? {
        if (!HostApiMethods.handles(method)) {
            throw HostApiError(HostApiCodes.METHOD_NOT_FOUND, "method not found")
        }
        HostApiMethods.capabilityOf(method)?.let(::require)
        val p = Params(params)
        return try {
            dispatch(method, p)
        } catch (e: HostCallException) {
            throw callFailure(e)
        } catch (e: PluginStateTooLarge) {
            throw HostApiError(HostApiCodes.TOO_LARGE, e.message ?: "too large")
        } catch (e: IOException) {
            throw HostApiError(HostApiCodes.INTERNAL_ERROR, "storage failed")
        }
    }

    private suspend fun dispatch(method: String, p: Params): Any? = when (method) {
        "environment/get" -> {
            p.none()
            environments().current().toWire()
        }
        "environment/list" -> {
            p.none()
            mapOf("environments" to environments().list().map { it.toWire() })
        }
        "session/get" -> {
            p.only("session")
            val id = p.reqLong("session")
            val session = sessions().get(id) ?: throw HostApiError.notFound("session")
            session.toWire()
        }
        "session/list" -> {
            p.none()
            mapOf("sessions" to sessions().list().map { it.toWire() })
        }
        "ui/update" -> uiUpdate(p)
        "phone/notify" -> notify(p)
        "phone/readClipboard" -> {
            p.none()
            mapOf("text" to (backend(ctx.clipboard).get() ?: ""))
        }
        "phone/writeClipboard" -> {
            p.only("text")
            backend(ctx.clipboard).set(p.reqString("text"))
            emptyMap<String, Any?>()
        }
        "phone/share" -> share(p)
        "phone/open" -> open(p)
        "phone/pickFile" -> pickFile(p)
        "phone/saveFile" -> saveFile(p)
        "phone/vibrate" -> vibrate(p)
        "secret/get" -> secretGet(p)
        "storage/get" -> storageGet(p)
        "storage/set" -> storageSet(p)
        "storage/delete" -> storageDelete(p)
        "storage/list" -> storageList(p)
        "plugin/call" -> pluginCall(p)
        "event/subscribe" -> subscribe(p)
        "event/unsubscribe" -> unsubscribe(p)
        "log/write" -> logWrite(p)
        else -> throw HostApiError(HostApiCodes.METHOD_NOT_FOUND, "method not found")
    }

    private fun require(capability: HostApiCapability) {
        if (capability !in ctx.capabilities) {
            throw HostApiError(
                HostApiCodes.CAPABILITY_NOT_GRANTED,
                "capability not granted",
                mapOf("capability" to capability.wireName),
            )
        }
    }

    // -- plugin interface ---------------------------------------------------

    private fun uiUpdate(p: Params): Any? {
        p.only("view", "values", "items", "options", "page", "close", "message", "apply", "environment")
        val view = p.reqString("view")
        // Gate before the page is touched: an update asking to change the environment is
        // invalid as a whole without the capability.
        if (p.has("environment")) require(HostApiCapability.ModifyEnvironment)
        val fields = p.raw.filterKeys { it != "view" }
        backend(ctx.views).update(view, fields)
        return emptyMap<String, Any?>()
    }

    // -- phone abilities ------------------------------------------------------

    private fun notify(p: Params): Any? {
        p.only("title", "body", "id")
        val title = p.reqString("title")
        val body = p.reqString("body")
        val id = p.optString("id")?.takeIf { it.isNotBlank() } ?: "auto-${notifySeq.getAndIncrement()}"
        val tag = "${ctx.pluginId}:$id"
        backend(ctx.notifier).notify(title, body, tag)
        return mapOf("id" to tag)
    }

    private suspend fun share(p: Params): Any? {
        p.only("text", "path", "title")
        val ui = backend(ctx.ui)
        val text = p.optString("text")
        val path = p.optString("path")
        if ((text == null) == (path == null)) {
            throw HostApiError.invalid("", "give exactly one of text and path")
        }
        requireForeground(ui)
        if (text != null) {
            ui.shareText(text, p.optString("title"))
        } else {
            ui.shareFile(guestFile(path!!), p.optString("title"))
        }
        return emptyMap<String, Any?>()
    }

    private suspend fun open(p: Params): Any? {
        p.only("uri")
        val ui = backend(ctx.ui)
        val uri = openablePluginUri(p.reqString("uri"))
            ?: throw HostApiError.denied("address-not-allowed", "address not allowed")
        return mapOf("opened" to ui.open(uri))
    }

    private suspend fun pickFile(p: Params): Any? {
        p.none()
        val ui = backend(ctx.ui)
        requireForeground(ui)
        val picked = ui.pickFile(ctx.dataDir) ?: return mapOf("cancelled" to true)
        if (!isSafeFileSegment(picked.storedName)) {
            throw HostApiError(HostApiCodes.INTERNAL_ERROR, "bad file name")
        }
        return mapOf(
            "path" to "${ctx.guestDataDir.trimEnd('/')}/${picked.storedName}",
            "name" to (picked.displayName ?: picked.storedName),
        )
    }

    private suspend fun saveFile(p: Params): Any? {
        p.only("path", "name", "mimeType")
        val ui = backend(ctx.ui)
        requireForeground(ui)
        val file = guestFile(p.reqString("path"))
        val name = p.optString("name")?.takeIf { it.isNotBlank() } ?: file.name
        val mime = p.optString("mimeType")?.takeIf { it.isNotBlank() }
        return if (ui.saveFile(file, name, mime)) {
            mapOf("saved" to true)
        } else {
            mapOf("saved" to false, "cancelled" to true)
        }
    }

    private fun vibrate(p: Params): Any? {
        p.only("ms")
        val vibrator = backend(ctx.vibrator)
        val ms = p.reqLong("ms")
        if (ms !in 1..MAX_VIBRATE_MS) throw HostApiError.invalid("ms", "must be 1 to $MAX_VIBRATE_MS")
        vibrator.vibrate(ms)
        return emptyMap<String, Any?>()
    }

    // -- secrets, storage, plugin calls -----------------------------------------

    private suspend fun secretGet(p: Params): Any? {
        p.only("name")
        val name = p.reqString("name")
        if (name !in ctx.secretNames) throw HostApiError.notFound("secret")
        val value = backend(ctx.secrets).secret(name) ?: throw HostApiError.notFound("secret")
        return mapOf("value" to value)
    }

    private fun storageGet(p: Params): Any? {
        p.only("key", "scope")
        val entry = backend(ctx.storage).get(ctx.pluginId, envScope(p), key(p))
        return if (entry.exists) mapOf("value" to entry.value) else mapOf("value" to null, "exists" to false)
    }

    private fun storageSet(p: Params): Any? {
        p.only("key", "value", "scope")
        if (!p.has("value")) throw HostApiError.invalid("value", "missing")
        backend(ctx.storage).set(ctx.pluginId, envScope(p), key(p), p.raw["value"])
        return emptyMap<String, Any?>()
    }

    private fun storageDelete(p: Params): Any? {
        p.only("key", "scope")
        return mapOf("deleted" to backend(ctx.storage).delete(ctx.pluginId, envScope(p), key(p)))
    }

    private fun storageList(p: Params): Any? {
        p.only("prefix", "scope")
        val keys = backend(ctx.storage).list(ctx.pluginId, envScope(p), p.optString("prefix") ?: "")
        return mapOf("keys" to keys)
    }

    /** The environment id for `scope: environment`, null for the plugin scope. */
    private fun envScope(p: Params): Long? = when (p.optString("scope")) {
        null, "plugin" -> null
        "environment" -> ctx.environmentId
        else -> throw HostApiError.invalid("scope", "must be plugin or environment")
    }

    private fun key(p: Params): String {
        val key = p.reqString("key")
        if (key.length !in 1..MAX_KEY_LENGTH || !KEY.matches(key)) {
            throw HostApiError.invalid("key", "1 to $MAX_KEY_LENGTH characters of A-Z a-z 0-9 . _ : -")
        }
        return key
    }

    private suspend fun pluginCall(p: Params): Any? {
        p.only("plugin", "operation", "args")
        val plugin = p.reqString("plugin")
        val operation = p.reqString("operation")
        val args = when (val raw = p.raw["args"]) {
            null -> emptyMap()
            is Map<*, *> -> raw.entries.associate { it.key as String to it.value }
            else -> throw HostApiError.invalid("args", "must be an object")
        }
        return mapOf("result" to backend(ctx.calls).call(plugin, operation, args))
    }

    // -- events and log -----------------------------------------------------------

    private fun subscribe(p: Params): Any? {
        p.only("events")
        val queue = backend(ctx.events)
        val subscribed = ArrayList<String>()
        val refused = ArrayList<Map<String, Any?>>()
        for (name in p.stringList("events")) {
            val event = HostApiEvent.parse(name)
            when {
                event == null -> refused += mapOf("event" to name, "reason" to "unknown-event")
                event.capability !in ctx.capabilities -> refused += mapOf("event" to name, "reason" to "capability")
                else -> {
                    queue.subscribe(event)
                    subscribed += name
                }
            }
        }
        return mapOf("subscribed" to subscribed, "refused" to refused)
    }

    private fun unsubscribe(p: Params): Any? {
        p.only("events")
        val queue = backend(ctx.events)
        p.stringList("events").mapNotNull(HostApiEvent::parse).forEach(queue::unsubscribe)
        return emptyMap<String, Any?>()
    }

    private fun logWrite(p: Params): Any? {
        p.only("level", "message", "data")
        val level = HostApiLogLevel.entries.firstOrNull { it.wireName == p.reqString("level") }
            ?: throw HostApiError.invalid("level", "must be debug, info, warn or error")
        val message = p.reqString("message")
        if (message.toByteArray().size > MAX_LOG_BYTES) throw HostApiError.invalid("message", "over 4 KiB")
        val data = p.raw["data"]
        if (encodeJson(data).toByteArray().size > MAX_LOG_BYTES) throw HostApiError.invalid("data", "over 4 KiB")
        val sink = backend(ctx.log)
        val now = ctx.clockMs()
        if (now - logWindowStart >= LOG_WINDOW_MS || now < logWindowStart) {
            logWindowStart = now
            logInWindow = 0
        }
        if (logInWindow >= MAX_LOGS_PER_SECOND) {
            logDropped++
            return null
        }
        logInWindow++
        sink.write(level, message, data, logDropped)
        logDropped = 0
        return null
    }

    // -- helpers --------------------------------------------------------------------

    private fun <T : Any> backend(value: T?): T =
        value ?: throw HostApiError.notAvailable("unsupported", "not available")

    private fun environments() = backend(ctx.environments)
    private fun sessions() = backend(ctx.sessions)

    private fun requireForeground(ui: PluginHostUi) {
        if (!ui.foreground) throw HostApiError.notAvailable("foreground", "the app is not in the foreground")
    }

    private fun guestFile(path: String): File {
        val file = resolveGuestDataFile(ctx.guestDataDir, ctx.dataDir, path)
        if (file == null || !file.isFile) throw HostApiError.notFound("file")
        return file
    }

    private fun callFailure(e: HostCallException): HostApiError = when (e.reason) {
        "permission", "unsupported", "secret-unreadable" ->
            HostApiError.notAvailable(e.reason, e.message ?: "not available")
        else -> HostApiError(HostApiCodes.INTERNAL_ERROR, e.message ?: "internal error")
    }

    /** Strict view of a request's params: unknown members and wrong types are `-32602`. */
    private class Params(val raw: Map<String, Any?>) {
        fun has(key: String) = raw.containsKey(key)

        fun only(vararg allowed: String) {
            raw.keys.firstOrNull { it !in allowed }?.let { throw HostApiError.invalid(it, "unknown member") }
        }

        fun none() = only()

        fun optString(key: String): String? = when (val v = raw[key]) {
            null -> null
            is String -> v
            else -> throw HostApiError.invalid(key, "must be a string")
        }

        fun reqString(key: String): String = optString(key) ?: throw HostApiError.invalid(key, "missing")

        fun reqLong(key: String): Long {
            val v = raw[key] ?: throw HostApiError.invalid(key, "missing")
            if (v !is Number || v is Double || v is Float) throw HostApiError.invalid(key, "must be an integer")
            return v.toLong()
        }

        fun stringList(key: String): List<String> {
            val v = raw[key] as? List<*> ?: throw HostApiError.invalid(key, "must be an array")
            return v.map { it as? String ?: throw HostApiError.invalid(key, "must hold strings") }
        }
    }

    private companion object {
        const val MAX_VIBRATE_MS = 60_000L
        const val MAX_KEY_LENGTH = 128
        val KEY = Regex("[A-Za-z0-9._:-]+")
        const val MAX_LOG_BYTES = 4096
        const val MAX_LOGS_PER_SECOND = 50
        const val LOG_WINDOW_MS = 1000L
    }
}
