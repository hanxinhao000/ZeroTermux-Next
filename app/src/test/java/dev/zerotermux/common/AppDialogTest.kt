package dev.zerotermux.common

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Test

class AppDialogTest {
    @Test
    fun thePanelMayBeAsTallAsTheWindowLessItsMargins() {
        assertEquals(368.dp, dialogPanelMaxHeight(400.dp))
        assertEquals(700.dp, dialogPanelMaxHeight(740.dp, margin = 20.dp))
    }

    @Test
    fun aWindowSmallerThanTheMarginsLeavesNoNegativeHeight() {
        assertEquals(0.dp, dialogPanelMaxHeight(20.dp))
        assertEquals(0.dp, dialogPanelMaxHeight(0.dp))
    }

    @Test
    fun theKeyboardIsNotTakenOffAgain() {
        // The window already shrank for the keyboard: a 320 dp window gives exactly 288 dp.
        assertEquals(288.dp, dialogPanelMaxHeight(320.dp))
    }
}
