package dev.zerotermux.app

import dev.zerotermux.environment.Distribution
import dev.zerotermux.settings.Destination
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class NavigationTest {

    @Test
    fun pluginDetailOpenedFromDetailsReturnsToDetails() {
        val nav = AppNavigation(Destination.Environments)
        nav.environmentId = 7L
        nav.page = Page.Details
        nav.pluginId = "dev.example.test"
        nav.pluginFromDetails = true
        nav.page = Page.PluginDetail

        nav.back(environmentExists = true)

        assertEquals(Page.Details, nav.page)
        assertEquals(7L, nav.environmentId)

        nav.back(environmentExists = true)
        assertNull(nav.page)
        assertNull(nav.environmentId)
    }

    @Test
    fun pluginDetailOpenedFromMarketReturnsToTopLevel() {
        val nav = AppNavigation(Destination.Plugins)
        nav.pluginId = "dev.example.test"
        nav.pluginFromDetails = false
        nav.page = Page.PluginDetail

        nav.back(environmentExists = true)

        assertNull(nav.page)
        assertNull(nav.pluginId)
    }

    @Test
    fun resetToTopClearsEveryPageArgument() {
        val nav = AppNavigation(Destination.Plugins)
        nav.page = Page.SshKeyDetail
        nav.sshKeyId = "key-1"
        nav.environmentId = 7L
        nav.terminalSessionId = 3L
        nav.sshSessionId = "session-1"
        nav.pluginId = "dev.example.test"
        nav.licenseId = "mit"
        nav.createFor = Distribution.Alpine
        nav.permissionsFromSettings = true
        nav.terminalFromDetails = true
        nav.pluginFromDetails = true

        nav.resetToTop()

        assertNull(nav.page)
        assertNull(nav.environmentId)
        assertNull(nav.terminalSessionId)
        assertNull(nav.sshSessionId)
        assertNull(nav.pluginId)
        assertNull(nav.sshKeyId)
        assertNull(nav.licenseId)
        assertNull(nav.createFor)
        assertFalse(nav.permissionsFromSettings)
        assertFalse(nav.terminalFromDetails)
        assertFalse(nav.pluginFromDetails)
    }
}
