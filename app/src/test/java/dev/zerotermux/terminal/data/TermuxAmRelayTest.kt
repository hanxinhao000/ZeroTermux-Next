package dev.zerotermux.terminal.data

import dev.zerotermux.environment.TermuxApiForeground
import dev.zerotermux.environment.TermuxApiSocketIntents
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TermuxAmRelayTest {

    private fun broadcast(
        method: String?,
        lease: Boolean = true,
        verb: AmVerb = AmVerb.BROADCAST,
        component: String? = "dev.zerotermux.api/com.termux.api.TermuxApiReceiver",
        packageName: String? = null,
    ): AmCommand {
        val extras = buildList {
            method?.let { add(AmExtra("api_method", AmExtraType.STRING, it)) }
            add(AmExtra("socket_output", AmExtraType.STRING, "out"))
            if (lease) add(AmExtra(TermuxApiSocketIntents.LEASE_EXTRA, AmExtraType.STRING, "api-1"))
        }
        return AmCommand(verb, null, null, null, emptyList(), component, packageName, extras, 0)
    }

    @Test
    fun methodsThatNeedTheCameraTheMicrophoneOrAnActivityAreRelayed() {
        listOf("CameraPhoto", "MicRecorder", "Location", "Clipboard", "Dialog", "StorageGet", "Share", "Fingerprint").forEach {
            assertEquals(it, "dev.zerotermux.api/${TermuxApiForeground.RELAY_CLASS}", relayComponent(broadcast(it)))
        }
    }

    @Test
    fun methodsThatWorkInTheBackgroundAreSentAsBroadcasts() {
        listOf("BatteryStatus", "Toast", "Vibrate", "Notification", "WifiConnectionInfo", "Volume").forEach {
            assertNull(it, relayComponent(broadcast(it)))
        }
        assertFalse(TermuxApiForeground.needsForeground(null))
    }

    @Test
    fun onlyBrokeredBroadcastsAreRelayed() {
        assertNull(relayComponent(broadcast("CameraPhoto", lease = false)))
        assertNull(relayComponent(broadcast("CameraPhoto", verb = AmVerb.START)))
        assertNull(relayComponent(broadcast(null)))
    }

    @Test
    fun theRelayIsInThePackageTheCallWasAddressedTo() {
        assertEquals(
            "dev.zerotermux.boot/${TermuxApiForeground.RELAY_CLASS}",
            relayComponent(broadcast("Dialog", component = null, packageName = "dev.zerotermux.boot")),
        )
        assertNull(relayComponent(broadcast("Dialog", component = null, packageName = null)))
    }

    @Test
    fun theRelayClassIsTheOneThePluginPatchAdds() {
        assertTrue(TermuxApiForeground.RELAY_CLASS.endsWith(".ForegroundRelayActivity"))
    }
}
