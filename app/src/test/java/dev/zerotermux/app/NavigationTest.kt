package dev.zerotermux.app

import dev.zerotermux.settings.Destination
import org.junit.Assert.assertEquals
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
}
