package dev.zerotermux.termux

import org.junit.Assert.assertEquals
import org.junit.Test

class TermuxPackageMappingTest {

    private val dir = "/data/user/0/dev.zerotermux/files/environments/3"

    @Test
    fun namesDeriveFromTheNewPrefix() {
        assertEquals("dev.zerotermux", TermuxPackageMapping.name("com.termux"))
        assertEquals("dev.zerotermux.api", TermuxPackageMapping.name("com.termux.api"))
        assertEquals("dev.zerotermux.permission.RUN_COMMAND", TermuxPackageMapping.name("com.termux.permission.RUN_COMMAND"))
        assertEquals("dev.zerotermux.RUN_COMMAND_PATH", TermuxPackageMapping.name("com.termux.RUN_COMMAND_PATH"))
        assertEquals("dev.zerotermux.service_execute", TermuxPackageMapping.name("com.termux.service_execute"))
    }

    @Test
    fun otherNamesStay() {
        for (name in listOf(
            "", "com", "com.term", "com.termuxfoo", "com.termux2.api", "xcom.termux", "org.com.termux",
            "android.intent.action.VIEW", "dev.zerotermux", "COM.TERMUX", "com.termux/x",
        )) {
            assertEquals(name, TermuxPackageMapping.name(name))
        }
    }

    @Test
    fun componentsFollowTheirPackage() {
        assertEquals("dev.zerotermux.api/.TermuxApiReceiver", TermuxPackageMapping.component("com.termux.api/.TermuxApiReceiver"))
        assertEquals(
            "dev.zerotermux/dev.zerotermux.app.TermuxOpenReceiver",
            TermuxPackageMapping.component("com.termux/com.termux.app.TermuxOpenReceiver"),
        )
        assertEquals("dev.zerotermux/org.other.Class", TermuxPackageMapping.component("com.termux/org.other.Class"))
    }

    @Test
    fun componentsOfOtherPackagesStay() {
        for (value in listOf(
            "com.example/com.termux.Y", "com.termuxfoo/.Main", "com.termux.api", "", "/", "org.x/.Y",
        )) {
            assertEquals(value, TermuxPackageMapping.component(value))
        }
        // An empty class is kept as written, never invented or dropped.
        assertEquals("dev.zerotermux/", TermuxPackageMapping.component("com.termux/"))
    }

    @Test
    fun pathsInTheEnvironmentBecomeTheRealDirectory() {
        assertEquals("$dir/home/a.jpg", TermuxPackageMapping.path("/data/data/com.termux/files/home/a.jpg", dir))
        assertEquals("$dir/usr/bin/x", TermuxPackageMapping.path("/data/data/com.termux/files/usr/bin/x", "$dir/"))
        assertEquals(dir, TermuxPackageMapping.path("/data/data/com.termux/files", dir))
        assertEquals("$dir/tcache", TermuxPackageMapping.path("/data/data/com.termux/cache", dir))
        assertEquals("$dir/tcache/x", TermuxPackageMapping.path("/data/data/com.termux/cache/x", dir))
    }

    @Test
    fun otherPathsStay() {
        for (value in listOf(
            "", "/", "/sdcard/a", "relative/files", "/data/data/com.termux", "/data/data/com.termux/filesx/a",
            "/data/data/com.termuxfoo/files/a", "/data/data/dev.zerotermux/files/a", "/data/data/com.termux/cachex",
            "content://com.termux.files/a", "data/data/com.termux/files/a",
        )) {
            assertEquals(value, TermuxPackageMapping.path(value, dir))
        }
        assertEquals("/data/data/com.termux/files/a", TermuxPackageMapping.path("/data/data/com.termux/files/a", null))
    }

    @Test
    fun aListOfPathsIsMappedElementByElement() {
        assertEquals(
            "$dir/home/a,/sdcard/b,,$dir/tcache/c",
            TermuxPackageMapping.paths("/data/data/com.termux/files/home/a,/sdcard/b,,/data/data/com.termux/cache/c", dir),
        )
        assertEquals("a,b", TermuxPackageMapping.paths("a,b", null))
        assertEquals("", TermuxPackageMapping.paths("", dir))
    }

    @Test
    fun anAmCommandOfAnotherKindIsNotTouched() {
        val args = listOf("force-stop", "com.termux")
        assertEquals(args, TermuxPackageMapping.amArguments(args, dir))
        assertEquals(emptyList<String>(), TermuxPackageMapping.amArguments(emptyList(), dir))
    }

    @Test
    fun anAmCommandIsMappedByWhatEachArgumentNames() {
        assertEquals(
            listOf(
                "broadcast", "--user", "0", "-a", "dev.zerotermux.app.reload_style", "-n", "dev.zerotermux.api/.R",
                "--es", "dev.zerotermux.K", "$dir/home/f", "--es", "socket_input", "com.termux.api://listen", "dev.zerotermux",
            ),
            TermuxPackageMapping.amArguments(
                listOf(
                    "broadcast", "--user", "0", "-a", "com.termux.app.reload_style", "-n", "com.termux.api/.R",
                    "--es", "com.termux.K", "/data/data/com.termux/files/home/f",
                    "--es", "socket_input", "com.termux.api://listen", "com.termux",
                ),
                dir,
            ),
        )
    }

    @Test
    fun anOptionWithNoValueLeftDoesNotFail() {
        // A truncated command is am's to refuse; the mapping must not crash on it.
        assertEquals(listOf("start", "-n"), TermuxPackageMapping.amArguments(listOf("start", "-n"), dir))
        assertEquals(listOf("start", "--es", "dev.zerotermux.K"), TermuxPackageMapping.amArguments(listOf("start", "--es", "com.termux.K"), dir))
    }
}
