package dev.zerotermux.fullbackup.ui

import dev.zerotermux.fullbackup.FullBackupContents
import dev.zerotermux.fullbackup.FullBackupError
import dev.zerotermux.fullbackup.FullBackupImportStage
import dev.zerotermux.fullbackup.FullBackupPackageInfo
import dev.zerotermux.fullbackup.FullBackupState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a reader is told when the data package dialog changes panel or refuses a passphrase. */
class FullBackupAccessibilityTest {
    private val contents = FullBackupContents(environments = 1, plugins = 0, sshHosts = 0, sshKeys = 0, bytes = 10)

    @Test
    fun refusalShowsUntilTheFieldIsEdited() {
        assertTrue(wrongPassphraseShown(wrong = true, edited = false))
        assertFalse(wrongPassphraseShown(wrong = true, edited = true))
    }

    @Test
    fun noRefusalNeverShows() {
        assertFalse(wrongPassphraseShown(wrong = false, edited = false))
        assertFalse(wrongPassphraseShown(wrong = false, edited = true))
    }

    @Test
    fun outcomePanelsTakeTheFocus() {
        val taking = listOf(
            FullBackupState.Exported(bytes = 1, contents = contents),
            FullBackupState.ExportFailed(FullBackupError.Storage),
            FullBackupState.ImportConfirm(FullBackupPackageInfo("2026-12-21T00:00:00Z", "1.0.0", contents), contents),
            FullBackupState.ImportFailed(FullBackupError.Damaged),
        )
        taking.forEach { assertTrue("$it", takesReaderFocus(it)) }
    }

    @Test
    fun fieldAndProgressPanelsKeepTheirOwnFocus() {
        val keeping = listOf(
            null,
            FullBackupState.Idle,
            FullBackupState.Exporting(progress = 0.5f, cancelling = false),
            FullBackupState.ImportPassphrase(wrong = false),
            FullBackupState.ImportPassphrase(wrong = true),
            FullBackupState.ImportReading,
            FullBackupState.Importing(FullBackupImportStage.Unpacking, progress = null, cancelling = false),
            FullBackupState.ImportDone,
        )
        keeping.forEach { assertFalse("$it", takesReaderFocus(it)) }
        assertEquals(8, keeping.size)
    }
}
