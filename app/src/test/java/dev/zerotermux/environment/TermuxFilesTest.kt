package dev.zerotermux.environment

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TermuxFilesTest {

    @Test
    fun fileMethodsAreTheOnesThatNameFilesInTheOfficialClients() {
        val table = TermuxFileTable.BY_METHOD
        assertEquals(listOf(TermuxFileExtra("file", TermuxFileAccess.Write)), table["CameraPhoto"])
        assertEquals(listOf(TermuxFileExtra("file", TermuxFileAccess.Write)), table["StorageGet"])
        assertEquals(listOf(TermuxFileExtra("file", TermuxFileAccess.Write)), table["MicRecorder"])
        assertEquals(listOf(TermuxFileExtra("path", TermuxFileAccess.Write)), table["Download"])
        assertEquals(listOf(TermuxFileExtra("file", TermuxFileAccess.Read)), table["Share"])
        assertEquals(listOf(TermuxFileExtra("file", TermuxFileAccess.Read)), table["Wallpaper"])
        assertEquals(listOf(TermuxFileExtra("file", TermuxFileAccess.Read)), table["MediaPlayer"])
        assertNull(table["Vibrate"])
    }

    @Test
    fun stringExtraValueIndexFindsTheValueAfterTheKey() {
        val args = listOf("broadcast", "-n", "x/y", "--es", "api_method", "Share", "-e", "file", "/p")
        assertEquals(5, AmArguments.stringExtraValueIndex(args, "api_method"))
        assertEquals(8, AmArguments.stringExtraValueIndex(args, "file"))
    }

    @Test
    fun stringExtraValueIndexIgnoresTheKeyInValuePosition() {
        val args = listOf("broadcast", "--es", "other", "file", "--es", "x", "y")
        assertNull(AmArguments.stringExtraValueIndex(args, "file"))
    }

    @Test
    fun stringExtraValueIndexOfAnExtraWithoutValueIsNull() {
        assertNull(AmArguments.stringExtraValueIndex(listOf("broadcast", "--es", "file"), "file"))
        assertNull(AmArguments.stringExtraValueIndex(emptyList(), "file"))
    }

    @Test
    fun targetPackageComesFromComponentOrPackageOption() {
        assertEquals("dev.zerotermux.api", AmArguments.targetPackage(listOf("broadcast", "-n", "dev.zerotermux.api/.Receiver")))
        assertEquals("dev.zerotermux.api", AmArguments.targetPackage(listOf("broadcast", "-p", "dev.zerotermux.api")))
        assertEquals("dev.zerotermux.api", AmArguments.targetPackage(listOf("broadcast", "--component", "dev.zerotermux.api/.R")))
        assertNull(AmArguments.targetPackage(listOf("broadcast", "-a", "x")))
        assertNull(AmArguments.targetPackage(listOf("broadcast", "-n")))
    }

    @Test
    fun guestPathsAreTheEnvironmentAndItsCache() {
        assertEquals("/data/data/com.termux/files/home", TermuxGuestPaths.HOME)
        assertEquals("/data/data/com.termux/cache", TermuxGuestPaths.CACHE)
    }
}
