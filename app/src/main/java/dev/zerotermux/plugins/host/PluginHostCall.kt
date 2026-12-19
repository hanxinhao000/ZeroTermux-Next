package dev.zerotermux.plugins.host

/**
 * The host-call channel's wire contract (doc/plugins.md, Host calls): a plugin script
 * writes one JSON object per line — `{"id", "call", "args"}` — to the request FIFO and
 * reads one `{"id", "ok", "result" | "error"}` line per request back from the response
 * FIFO. [HostCapability] names the phone abilities a manifest may allow for one run;
 * the channel refuses every call whose capability is not in the run's allowed set.
 */

/** A phone ability a plugin script may ask the app for while it runs. */
internal enum class HostCapability(val wireName: String) {
    Notify("notify"),
    Clipboard("clipboard"),
    Share("share"),
    Open("open"),
    PickFile("pick-file"),
    SaveFile("save-file"),
    Vibrate("vibrate"),
}

/** The call names the channel serves itself; anything else is unknown or forwarded. */
internal object HostCalls {
    const val NOTIFY = "notify"
    const val CLIPBOARD_GET = "clipboard.get"
    const val CLIPBOARD_SET = "clipboard.set"
    const val SHARE = "share"
    const val OPEN = "open"
    const val PICK_FILE = "pick-file"
    const val SAVE_FILE = "save-file"
    const val VIBRATE = "vibrate"

    /** Plugin-to-plugin call, forwarded to [PluginCallForwarder]; not a phone capability. */
    const val CALL = "call"

    /** Secret read, forwarded to [PluginSecretProvider]; not a phone capability. */
    const val SECRET_GET = "secret.get"
}

/** Calls the channel forwards to other app features instead of serving itself. */
internal val FORWARDED_HOST_CALLS = setOf(HostCalls.CALL, HostCalls.SECRET_GET)

/** The capability a served call needs; null for forwarded and unknown call names. */
internal fun hostCapabilityFor(call: String): HostCapability? = when (call) {
    HostCalls.NOTIFY -> HostCapability.Notify
    HostCalls.CLIPBOARD_GET, HostCalls.CLIPBOARD_SET -> HostCapability.Clipboard
    HostCalls.SHARE -> HostCapability.Share
    HostCalls.OPEN -> HostCapability.Open
    HostCalls.PICK_FILE -> HostCapability.PickFile
    HostCalls.SAVE_FILE -> HostCapability.SaveFile
    HostCalls.VIBRATE -> HostCapability.Vibrate
    else -> null
}

/**
 * A host call that failed on purpose; the message is a short sentence for the script,
 * never a stack trace or an internal detail. The channel turns it into `ok: false`.
 */
internal open class HostCallException(
    message: String,
    /**
     * Why the ability is unavailable, as the protocol 3 error vocabulary spells it
     * (`permission`, `unsupported`, `secret-unreadable`); null when the failure has no
     * such category. Protocol 2's channel ignores it.
     */
    val reason: String? = null,
) : Exception(message)

/** The phone refuses notifications for the app; the person can switch them on in system settings. */
internal class HostNotificationsOffException : HostCallException("notifications are not allowed", "permission")
