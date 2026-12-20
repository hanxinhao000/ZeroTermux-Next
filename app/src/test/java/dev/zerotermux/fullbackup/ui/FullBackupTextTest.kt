package dev.zerotermux.fullbackup.ui

import dev.zerotermux.R
import dev.zerotermux.fullbackup.FullBackupContents
import dev.zerotermux.fullbackup.FullBackupError
import dev.zerotermux.fullbackup.FullBackupImportStage
import dev.zerotermux.fullbackup.FullBackupPackageInfo
import dev.zerotermux.fullbackup.FullBackupState
import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FullBackupTextTest {
    // Passphrase for a new export

    @Test
    fun anExportMayStartOnlyWithTheSameNonEmptyPassphraseTwice() {
        assertTrue(newPassphraseReady("correct horse", "correct horse"))
        assertFalse(newPassphraseReady("", ""))
        assertFalse(newPassphraseReady("abc", ""))
        assertFalse(newPassphraseReady("abc", "abd"))
        assertFalse(newPassphraseReady("abc", "ABC"))
    }

    @Test
    fun aSingleCharacterOrSpacePassphraseIsAccepted() {
        // Length rules belong to the person; the format only needs something to derive a key from.
        assertTrue(newPassphraseReady("x", "x"))
        assertTrue(newPassphraseReady(" ", " "))
        assertTrue(newPassphraseReady("口令", "口令"))
    }

    @Test
    fun aMismatchShowsOnlyOnceTheSecondFieldHoldsSomething() {
        assertFalse(newPassphraseMismatch("abc", ""))
        assertFalse(newPassphraseMismatch("abc", "abc"))
        assertTrue(newPassphraseMismatch("abc", "ab"))
        assertTrue(newPassphraseMismatch("", "a"))
    }

    // Sizes and times

    @Test
    fun sizesReadInTheLargestFittingUnit() {
        assertEquals("0 B", fullBackupSize(0))
        assertEquals("1023 B", fullBackupSize(1023))
        assertEquals("1.0 KB", fullBackupSize(1024))
        assertEquals("1.5 MB", fullBackupSize(1_572_864))
        assertEquals("12 MB", fullBackupSize(12L * 1024 * 1024))
        assertEquals("2.5 GB", fullBackupSize(2_684_354_560L))
        assertEquals("1.0 TB", fullBackupSize(1L shl 40))
    }

    @Test
    fun aNegativeOrHugeSizeStillReads() {
        assertEquals("0 B", fullBackupSize(-5))
        assertEquals("8388608 TB", fullBackupSize(Long.MAX_VALUE))
    }

    @Test
    fun theCreationTimeFollowsTheZoneAndLanguage() {
        val shanghai = packageCreatedText("2026-12-20T16:30:00Z", ZoneId.of("Asia/Shanghai"), Locale.US)
        assertNotNull(shanghai)
        // Midnight crossed by the zone: 16:30 UTC is 00:30 on the 21st in Shanghai.
        assertTrue(shanghai!!, shanghai.contains("21"))
        val utc = packageCreatedText("2026-12-20T16:30:00Z", ZoneId.of("UTC"), Locale.US)!!
        assertTrue(utc, utc.contains("20"))
    }

    @Test
    fun anUnreadableCreationTimeIsLeftOut() {
        assertNull(packageCreatedText("", ZoneId.of("UTC"), Locale.US))
        assertNull(packageCreatedText("yesterday", ZoneId.of("UTC"), Locale.US))
        assertNull(packageCreatedText("2026-12-20", ZoneId.of("UTC"), Locale.US))
    }

    // What blocks the page

    private val contents = FullBackupContents(1, 2, 3, 4, 5)

    @Test
    fun stepsThatMustNotBeInterruptedLockThePage() {
        val busy = listOf(
            FullBackupState.Exporting(null, false),
            FullBackupState.Exporting(0.5f, true),
            FullBackupState.ImportReading,
            FullBackupState.Importing(FullBackupImportStage.Unpacking, 0.1f, false),
            FullBackupState.Importing(FullBackupImportStage.Switching, null, false),
            FullBackupState.ImportDone,
        )
        busy.forEach { assertTrue("$it", it.isBusy) }
    }

    @Test
    fun idleResultsAndQuestionsLeaveThePageUsable() {
        val info = FullBackupPackageInfo("2026-12-20T00:00:00Z", "1.0", contents)
        val free = listOf(
            FullBackupState.Idle,
            FullBackupState.Exported(10, contents),
            FullBackupState.ExportFailed(FullBackupError.Storage),
            FullBackupState.ImportPassphrase(false),
            FullBackupState.ImportPassphrase(true),
            FullBackupState.ImportConfirm(info, contents),
            FullBackupState.ImportFailed(FullBackupError.Damaged),
        )
        free.forEach { assertFalse("$it", it.isBusy) }
    }

    // Messages

    private val allErrors = listOf(
        FullBackupError.NotFullPackage,
        FullBackupError.NewerPackage("2.0"),
        FullBackupError.NewerPackage(null),
        FullBackupError.WrongPassphrase,
        FullBackupError.Truncated,
        FullBackupError.Damaged,
        FullBackupError.ChecksumMismatch,
        FullBackupError.UnsafeEntry,
        FullBackupError.NotEnoughSpace(10, 5),
        FullBackupError.NeedsRoot,
        FullBackupError.EnvironmentsRunning(2),
        FullBackupError.Storage,
    )

    @Test
    fun everyFailureKindHasItsOwnMessage() {
        val ids = allErrors.map { it.messageRes() }
        // The two newer-package messages differ on purpose; every other kind is one message.
        assertEquals(allErrors.size, ids.toSet().size)
        assertTrue(ids.none { it == 0 })
    }

    @Test
    fun aNewerPackageNamesTheVersionOnlyWhenKnown() {
        assertEquals(R.string.full_backup_error_newer_version, FullBackupError.NewerPackage("2.0").messageRes())
        assertEquals(R.string.full_backup_error_newer, FullBackupError.NewerPackage(null).messageRes())
    }

    @Test
    fun runningEnvironmentsUseThePluralMessage() {
        assertEquals(R.plurals.full_backup_error_running, FullBackupError.EnvironmentsRunning(1).messageRes())
        assertEquals(R.plurals.full_backup_error_running, FullBackupError.EnvironmentsRunning(7).messageRes())
    }
}
