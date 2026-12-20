package dev.zerotermux.environment

/**
 * Names of the socket hand-over between the main app and the Termux:API plugin.
 *
 * The `termux-api` client of an environment listens on two sockets and tells the plugin their
 * addresses in the `socket_output` and `socket_input` extras. The plugin does not share this
 * app's uid, so the system refuses its connection; the main app, which does share it, connects
 * and passes the connected descriptor to the plugin over Binder.
 */
internal object TermuxApiSocketIntents {
    /** The lease token: one per forwarded termux-api call, carried by its broadcast. */
    const val LEASE_EXTRA = "dev.zerotermux.API_SOCKET_LEASE"

    /** The extra with the address of the socket the plugin writes its result to. */
    const val OUTPUT_EXTRA = "socket_output"

    /** The extra with the address of the socket the plugin reads the command's standard input from. */
    const val INPUT_EXTRA = "socket_input"
}

/** The two sockets of one call; the code is what travels in the Binder transaction. */
internal enum class ApiSocketChannel(val code: Int) {
    Output(0),
    Input(1),
    ;

    companion object {
        fun ofCode(code: Int): ApiSocketChannel? = entries.firstOrNull { it.code == code }
    }
}

/**
 * The Binder protocol of the bound service `dev.zerotermux.plugins.data.PluginApiSocketService`.
 * Every transaction starts with the interface token [DESCRIPTOR] and the lease token (a string).
 *
 * - [CONNECT]: an int [ApiSocketChannel] code and a boolean that is true when the plugin will
 *   send a descriptor over this connection; the reply carries the connected socket's descriptor.
 * - [SEND_DESCRIPTOR]: a descriptor to pass to the command through the output socket.
 * - [RELEASE]: the plugin is done with the call.
 */
internal object ApiSocketTransactions {
    const val DESCRIPTOR = "dev.zerotermux.plugins.ApiSockets"
    const val CONNECT = 1
    const val SEND_DESCRIPTOR = 2
    const val RELEASE = 3
}

/**
 * The termux-api methods that need the Termux:API plugin to be visible while they run. The
 * plugin does not share this app's uid, so it is a background app when a command arrives, and the
 * system then refuses it the camera, the microphone, the location, the clipboard and starting an
 * activity. The main app is in front, so it starts the plugin's transparent relay activity
 * instead of sending the broadcast, and the plugin runs the request while that activity is up.
 *
 * Taken from the methods of the official Termux:API's receiver that open the camera, record,
 * locate, read the clipboard, start activities (dialogs, pickers, the share sheet, settings, the
 * fingerprint prompt, NFC, calls) or ask for a runtime permission.
 */
internal object TermuxApiForeground {
    /** The relay activity in the plugin, which sends the request to the plugin's own receiver. */
    const val RELAY_CLASS = "com.termux.api.activities.ForegroundRelayActivity"

    private val METHODS = setOf(
        "Brightness", "CallLog", "CameraPhoto", "Clipboard", "ContactList", "Dialog", "Fingerprint",
        "InfraredFrequencies", "InfraredTransmit", "Location", "MicRecorder", "Nfc", "NotificationList",
        "SAF", "Share", "SmsInbox", "SmsSend", "SpeechToText", "StorageGet", "TelephonyCall",
        "TelephonyCellInfo", "TelephonyDeviceInfo", "Torch", "Usb", "WifiScanInfo",
    )

    fun needsForeground(method: String?): Boolean = method in METHODS
}
