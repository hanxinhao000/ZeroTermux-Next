package dev.zerotermux.plugins.host.data

import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import dev.zerotermux.plugins.host.FORWARDED_HOST_CALLS
import dev.zerotermux.plugins.host.HostCalls
import dev.zerotermux.plugins.host.HostCallException
import dev.zerotermux.plugins.host.HostCapability
import dev.zerotermux.plugins.host.HostNotificationsOffException
import dev.zerotermux.plugins.host.PluginHostChannelConfig
import dev.zerotermux.plugins.host.PluginHostUi
import dev.zerotermux.plugins.host.hostCapabilityFor
import dev.zerotermux.plugins.openablePluginUri

/**
 * Dispatches one decoded host call to its capability implementation. The capability
 * gate runs here: a call whose [HostCapability] is not in the run's allowed set —
 * or whose name is unknown — is refused before any backend is touched. The two
 * forwarded calls (`call`, `secret.get`) bypass the capability set; they exist only
 * when their bridge is wired.
 *
 * Argument shapes (all JSON values inside `args`):
 * - `notify`: `{title, body, id?}` → `{id}` — the notification's tag.
 * - `clipboard.get`: `{}` → `{text}` (empty string when the clipboard is empty).
 * - `clipboard.set`: `{text}` → null.
 * - `share`: `{text}` or `{path, title?}` → null; `path` is a guest path resolved
 *   through the run's file resolver.
 * - `open`: `{uri}` → `{opened}`; the URI passes `openablePluginUri` first.
 * - `pick-file`: `{}` → `{path, name}` or `{cancelled: true}`.
 * - `save-file`: `{path, name?, mimeType?}` → `{saved: true}` or `{saved: false, cancelled: true}`.
 * - `vibrate`: `{ms}` → null; 1 to [MAX_VIBRATE_MS].
 * - `call`: `{plugin, operation, args?}` → the forwarder's result.
 * - `secret.get`: `{name}` → the secret string.
 */
internal class PluginHostCalls(private val config: PluginHostChannelConfig) {

    /** Distinguishes auto notification tags within one run. */
    private val notifySeq = AtomicInteger()

    /**
     * Whether a `notify` call of this run was refused because notifications are off. Each run
     * has its own dispatcher, so the run's result can say so without the app-wide denial set.
     */
    @Volatile
    var notifyRefused = false
        private set

    suspend fun handle(request: PluginHostProtocol.HostRequest): Any? {
        val call = request.call
        if (call in FORWARDED_HOST_CALLS) return forwarded(call, request.args)
        val capability = hostCapabilityFor(call)
            ?: throw HostCallException("unknown call")
        if (capability !in config.allowed) throw HostCallException("capability not allowed")
        return when (call) {
            HostCalls.NOTIFY -> notify(request.args)
            HostCalls.CLIPBOARD_GET -> clipboardGet()
            HostCalls.CLIPBOARD_SET -> clipboardSet(request.args)
            HostCalls.SHARE -> share(request.args)
            HostCalls.OPEN -> open(request.args)
            HostCalls.PICK_FILE -> pickFile()
            HostCalls.SAVE_FILE -> saveFile(request.args)
            HostCalls.VIBRATE -> vibrate(request.args)
            else -> throw HostCallException("unknown call")
        }
    }

    // -- phone capabilities ---------------------------------------------------

    private fun notify(args: Map<String, Any?>): Any? {
        val notifier = config.notify ?: throw HostCallException("not available")
        val title = args.reqString("title")
        val body = args.reqString("body")
        val tag = "${config.pluginId}:${args.optString("id")?.takeIf { it.isNotBlank() }
            ?: "auto-${notifySeq.getAndIncrement()}"}"
        try {
            notifier.notify(title, body, tag)
        } catch (e: HostNotificationsOffException) {
            notifyRefused = true
            PluginNotifyDenials.denied(config.pluginId)
            throw e
        }
        PluginNotifyDenials.delivered(config.pluginId)
        return mapOf("id" to tag)
    }

    private fun clipboardGet(): Any? {
        val clipboard = config.clipboard ?: throw HostCallException("not available")
        return mapOf("text" to (clipboard.get() ?: ""))
    }

    private fun clipboardSet(args: Map<String, Any?>): Any? {
        val clipboard = config.clipboard ?: throw HostCallException("not available")
        clipboard.set(args.reqString("text"))
        return null
    }

    private suspend fun share(args: Map<String, Any?>): Any? {
        val ui = config.ui ?: throw HostCallException("not available")
        val text = args.optString("text")
        val path = args.optString("path")
        val title = args.optString("title")
        when {
            text != null && path != null ->
                throw HostCallException("give text or path, not both")
            text != null -> {
                requireForeground(ui)
                ui.shareText(text, title)
            }
            path != null -> {
                requireForeground(ui)
                val file = resolveGuestFile(path)
                    ?: throw HostCallException("file not found")
                if (!file.isFile) throw HostCallException("file not found")
                ui.shareFile(file, title)
            }
            else -> throw HostCallException("missing text or path")
        }
        return null
    }

    private suspend fun open(args: Map<String, Any?>): Any? {
        val ui = config.ui ?: throw HostCallException("not available")
        val uri = openablePluginUri(args.reqString("uri"))
            ?: throw HostCallException("address not allowed")
        return mapOf("opened" to ui.open(uri))
    }

    private suspend fun pickFile(): Any? {
        val ui = config.ui ?: throw HostCallException("not available")
        requireForeground(ui)
        val picked = ui.pickFile(config.dataDir)
            ?: return mapOf("cancelled" to true)
        requireSafeSegment(picked.storedName)
        return mapOf(
            "path" to "${config.guestDataDir.trimEnd('/')}/${picked.storedName}",
            "name" to (picked.displayName ?: picked.storedName),
        )
    }

    private suspend fun saveFile(args: Map<String, Any?>): Any? {
        val ui = config.ui ?: throw HostCallException("not available")
        requireForeground(ui)
        val path = args.reqString("path")
        val file = resolveGuestFile(path)
            ?: throw HostCallException("file not found")
        if (!file.isFile) throw HostCallException("file not found")
        val suggestedName = args.optString("name")?.takeIf { it.isNotBlank() } ?: file.name
        val mimeType = args.optString("mimeType")?.takeIf { it.isNotBlank() }
        val saved = ui.saveFile(file, suggestedName, mimeType)
        return if (saved) {
            mapOf("saved" to true)
        } else {
            mapOf("saved" to false, "cancelled" to true)
        }
    }

    private fun vibrate(args: Map<String, Any?>): Any? {
        val vibrator = config.vibrator ?: throw HostCallException("not available")
        val ms = args.reqLong("ms")
        if (ms !in 1..MAX_VIBRATE_MS) {
            throw HostCallException("duration must be 1 to $MAX_VIBRATE_MS ms")
        }
        vibrator.vibrate(ms)
        return null
    }

    // -- forwarded calls --------------------------------------------------------

    private suspend fun forwarded(call: String, args: Map<String, Any?>): Any? = when (call) {
        HostCalls.CALL -> {
            val forwarder = config.forwarder ?: throw HostCallException("not available")
            forwarder.forward(
                pluginId = args.reqString("plugin"),
                operationId = args.reqString("operation"),
                args = args["args"].asStringMap(),
            )
        }
        HostCalls.SECRET_GET -> {
            val secrets = config.secrets ?: throw HostCallException("not available")
            secrets.secret(args.reqString("name"))
                ?: throw HostCallException("secret not found")
        }
        else -> throw HostCallException("unknown call")
    }

    // -- helpers ---------------------------------------------------------------

    private fun requireForeground(ui: PluginHostUi) {
        if (!ui.foreground) throw HostCallException("the app is not in the foreground")
    }

    private fun resolveGuestFile(path: String): File? {
        val resolver = config.resolveGuestFile ?: return defaultFileResolver(path)
        return resolver(path)
    }

    private fun defaultFileResolver(path: String): File? =
        resolveGuestDataFile(config.guestDataDir, config.dataDir, path)

    private fun requireSafeSegment(name: String) {
        if (!isSafeFileSegment(name)) throw HostCallException("bad file name")
    }

    private fun Map<String, Any?>.reqString(key: String): String =
        optString(key) ?: throw HostCallException("missing $key")

    private fun Map<String, Any?>.optString(key: String): String? =
        this[key] as? String

    private fun Map<String, Any?>.reqLong(key: String): Long {
        val value = this[key] as? Number
            ?: throw HostCallException("missing $key")
        return value.toLong()
    }

    private fun Any?.asStringMap(): Map<String, Any?> = when (this) {
        null -> emptyMap()
        is Map<*, *> -> this.entries
            .filter { it.key is String }
            .associate { (it.key as String) to it.value }
        else -> emptyMap()
    }

    private companion object {
        /** Vibrate's ceiling; longer requests are refused rather than silently clamped. */
        const val MAX_VIBRATE_MS = 60_000L
    }
}

/**
 * Maps a guest path under [guestDataDir] into [dataDir] with a canonical-path containment
 * check, so a symlink inside the data directory cannot point a share or save outside it.
 * Returns null for any path outside the directory. Shared by both protocol generations'
 * host calls.
 */
internal fun resolveGuestDataFile(guestDataDir: String, dataDir: File, path: String): File? {
    val guestData = guestDataDir.trimEnd('/')
    if (path != guestData && !path.startsWith("$guestData/")) return null
    val relative = path.removePrefix(guestData).trimStart('/')
    if (relative.isEmpty()) return null
    val segments = relative.split('/')
    if (segments.any { it.isEmpty() || it == "." || it == ".." }) return null
    val root = dataDir.canonicalFile
    val target = File(root, segments.joinToString("/")).canonicalFile
    return target.takeIf { it.path.startsWith(root.path + File.separator) }
}

/** Whether [name] stays a single path segment inside a directory. */
internal fun isSafeFileSegment(name: String): Boolean =
    !(name.isEmpty() || name == "." || name == ".." || '/' in name || '\\' in name)
