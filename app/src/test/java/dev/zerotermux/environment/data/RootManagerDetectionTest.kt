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
        // 1. 无管理器 + 无 su -> NotRooted
        assertEquals(
            RuntimeSupport.NotRooted,
            resolveChrootSupport(
                hasRuri = true,
                suPath = null,
                rootAccess = RootAccess.Unasked,
                detectRootManager = { null },
            ),
        )

        // 2. 检测到管理器 + 无 su -> RootManagerGrantRequired(managerName)
        assertEquals(
            RuntimeSupport.RootManagerGrantRequired("KernelSU"),
            resolveChrootSupport(
                hasRuri = true,
                suPath = null,
                rootAccess = RootAccess.Unasked,
                detectRootManager = { "KernelSU" },
            ),
        )

        // 3. 无管理器 + 有 su -> 沿用 RootAccess 状态
        assertEquals(
            RuntimeSupport.Unasked,
            resolveChrootSupport(
                hasRuri = true,
                suPath = "/system/bin/su",
                rootAccess = RootAccess.Unasked,
                detectRootManager = { error("must not scan managers when su exists") },
            ),
        )

        // 4. 检测到管理器 + 有 su -> 真有 su 时行为不变，按 RootAccess 状态流转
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

        val expectedPackages = KNOWN_ROOT_MANAGERS.map { it.packageName }.toSet()
        assertEquals(expectedPackages, declaredPackages)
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
