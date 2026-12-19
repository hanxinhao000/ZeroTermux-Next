package dev.zerotermux.app

import dev.zerotermux.plugins.PluginCallResult
import dev.zerotermux.plugins.PluginResponse
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginActionHostTest {

    @Test
    fun aFailedRunThatRefusedANotificationNamesTheSwitchWhileItIsOff() {
        val result = PluginCallResult.Failed(kind = null, message = "x", notifyRefused = true)
        assertTrue(notifyOffShown(result, notificationsAllowed = false))
    }

    @Test
    fun aRespondedRunThatRefusedANotificationNamesTheSwitchWhileItIsOff() {
        val result = PluginCallResult.Responded(PluginResponse(ok = true), notifyRefused = true)
        assertTrue(notifyOffShown(result, notificationsAllowed = false))
    }

    @Test
    fun aRunWithoutARefusedNotificationDoesNotNameTheSwitch() {
        // A rename that succeeds, or fails for its own reason, has nothing to do with notifications.
        assertFalse(notifyOffShown(PluginCallResult.Responded(PluginResponse(ok = true)), notificationsAllowed = false))
        assertFalse(notifyOffShown(PluginCallResult.Failed(kind = null, message = "x"), notificationsAllowed = false))
        assertFalse(notifyOffShown(PluginCallResult.Unsupported, notificationsAllowed = false))
    }

    @Test
    fun aRefusedRunDoesNotNameTheSwitchOnceNotificationsAreAllowed() {
        val result = PluginCallResult.Failed(kind = null, message = "x", notifyRefused = true)
        assertFalse(notifyOffShown(result, notificationsAllowed = true))
    }
}
