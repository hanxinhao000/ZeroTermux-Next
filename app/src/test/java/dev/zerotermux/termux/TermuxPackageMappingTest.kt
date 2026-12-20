package dev.zerotermux.termux

import org.junit.Assert.assertEquals
import org.junit.Test

class TermuxPackageMappingTest {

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
        // A plugin keeps the official Java package, so a relative class is relative to that one.
        assertEquals(
            "dev.zerotermux.api/com.termux.api.TermuxApiReceiver",
            TermuxPackageMapping.component("com.termux.api/.TermuxApiReceiver"),
        )
        assertEquals(
            "dev.zerotermux.api/com.termux.api.activities.Main",
            TermuxPackageMapping.component("com.termux.api/com.termux.api.activities.Main"),
        )
        assertEquals("dev.zerotermux/.Main", TermuxPackageMapping.component("com.termux/.Main"))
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
    fun anAmCommandOfAnotherKindIsNotTouched() {
        val args = listOf("force-stop", "com.termux")
        assertEquals(args, TermuxPackageMapping.amArguments(args))
        assertEquals(emptyList<String>(), TermuxPackageMapping.amArguments(emptyList()))
    }

    @Test
    fun anAmCommandIsMappedByWhatEachArgumentNames() {
        assertEquals(
            listOf(
                "broadcast", "--user", "0", "-a", "dev.zerotermux.app.reload_style", "-n", "dev.zerotermux.api/com.termux.api.R",
                "--es", "dev.zerotermux.K", "/data/data/com.termux/files/home/f", "--es", "socket_input", "com.termux.api://listen", "dev.zerotermux",
            ),
            TermuxPackageMapping.amArguments(
                listOf(
                    "broadcast", "--user", "0", "-a", "com.termux.app.reload_style", "-n", "com.termux.api/.R",
                    "--es", "com.termux.K", "/data/data/com.termux/files/home/f",
                    "--es", "socket_input", "com.termux.api://listen", "com.termux",
                ),
            ),
        )
    }

    @Test
    fun anOptionWithNoValueLeftDoesNotFail() {
        // A truncated command is am's to refuse; the mapping must not crash on it.
        assertEquals(listOf("start", "-n"), TermuxPackageMapping.amArguments(listOf("start", "-n")))
        assertEquals(listOf("start", "--es", "dev.zerotermux.K"), TermuxPackageMapping.amArguments(listOf("start", "--es", "com.termux.K")))
    }
}
