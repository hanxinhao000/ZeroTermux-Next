package dev.zerotermux.environment.data

import dev.zerotermux.environment.RuntimeSupport
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class RootManagerDetectionTest {

    @Test
    fun `four combinations of manager detection and su availability`() {
        // 1. No manager and no su: NotRooted.
        assertEquals(
            RuntimeSupport.NotRooted,
            resolveChrootSupport(
                hasRuri = true,
                suPath = null,
                rootAccess = RootAccess.Unasked,
                detectRootManager = { null },
            ),
        )

        // 2. A manager found and no su: RootManagerGrantRequired(managerName).
        assertEquals(
            RuntimeSupport.RootManagerGrantRequired("KernelSU"),
            resolveChrootSupport(
                hasRuri = true,
                suPath = null,
                rootAccess = RootAccess.Unasked,
                detectRootManager = { "KernelSU" },
            ),
        )

        // 3. No manager but su present: the existing RootAccess states.
        assertEquals(
            RuntimeSupport.Unasked,
            resolveChrootSupport(
                hasRuri = true,
                suPath = "/system/bin/su",
                rootAccess = RootAccess.Unasked,
                detectRootManager = { error("must not scan managers when su exists") },
            ),
        )

        // 4. A manager found and su present: su wins, RootAccess moves on as before.
        assertEquals(
            RuntimeSupport.Unasked,
            resolveChrootSupport(
                hasRuri = true,
                suPath = "/system/bin/su",
                rootAccess = RootAccess.ManagerGrantRequired("KernelSU"),
                detectRootManager = { "KernelSU" },
            ),
        )
        assertEquals(
            RuntimeSupport.Supported,
            resolveChrootSupport(
                hasRuri = true,
                suPath = "/system/bin/su",
                rootAccess = RootAccess.Allowed,
                detectRootManager = { "KernelSU" },
            ),
        )
        assertEquals(
            RuntimeSupport.RootRefused,
            resolveChrootSupport(
                hasRuri = true,
                suPath = "/system/bin/su",
                rootAccess = RootAccess.Refused,
                detectRootManager = { "KernelSU" },
            ),
        )
        assertEquals(
            RuntimeSupport.RootFailed,
            resolveChrootSupport(
                hasRuri = true,
                suPath = "/system/bin/su",
                rootAccess = RootAccess.Failed,
                detectRootManager = { "KernelSU" },
            ),
        )
    }

    @Test
    fun `missing ruri reports DeviceUnsupported regardless of manager or su`() {
        assertEquals(
            RuntimeSupport.DeviceUnsupported,
            resolveChrootSupport(
                hasRuri = false,
                suPath = null,
                rootAccess = RootAccess.Unasked,
                detectRootManager = { "KernelSU" },
            ),
        )
    }

    @Test
    fun `manifest queries package list matches known root managers`() {
        val manifestFile = listOf(
            "src/main/AndroidManifest.xml",
            "app/src/main/AndroidManifest.xml",
        ).map(::File).firstOrNull(File::isFile)
            ?: error("AndroidManifest.xml not found from ${File(".").absolutePath}")

        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(manifestFile)
        val queriesNodes = doc.getElementsByTagName("queries")
        assertTrue("AndroidManifest.xml must declare <queries>", queriesNodes.length > 0)

        val declaredPackages = mutableSetOf<String>()
        for (i in 0 until queriesNodes.length) {
            val queriesElement = queriesNodes.item(i) as Element
            val packageNodes = queriesElement.getElementsByTagName("package")
            for (j in 0 until packageNodes.length) {
                val pkgElement = packageNodes.item(j) as Element
                val name = pkgElement.getAttribute("android:name")
                if (name.isNotEmpty()) declaredPackages += name
            }
        }

        // Root managers, plus this app's own plugin packages (dev.zerotermux.*) so that the
        // Termux environment can read the plugins' versions. Nothing else may be declared.
        val expectedPackages = KNOWN_ROOT_MANAGERS.map { it.packageName }.toSet()
        val ownPlugins = declaredPackages.filter { it.startsWith("dev.zerotermux.") }.toSet()
        assertEquals(expectedPackages, declaredPackages - ownPlugins)
        assertTrue("the Termux:API plugin must be declared", "dev.zerotermux.api" in ownPlugins)
        assertTrue("only dev.zerotermux plugin packages may be added", ownPlugins.all { it.matches(Regex("dev\\.zerotermux\\.[a-z]+")) })
    }

    @Test
    fun `detectInstalledRootManager returns display name without package name`() {
        assertNull(detectInstalledRootManager { false })
        assertEquals(
            "KernelSU",
            detectInstalledRootManager { it == "me.weishu.kernelsu" },
        )
        assertEquals(
            "KernelSU Next",
            detectInstalledRootManager { it == "com.rifsxd.ksunext" },
        )
        assertEquals(
            "APatch",
            detectInstalledRootManager { it == "me.bmax.apatch" },
        )
        assertEquals(
            "Magisk",
            detectInstalledRootManager { it == "com.topjohnwu.magisk" },
        )
    }
}
