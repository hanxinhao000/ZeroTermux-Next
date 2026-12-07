package io.zerotermux.next.runtime

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import io.zerotermux.next.runtime.data.RootfsCatalog
import io.zerotermux.next.runtime.data.RootfsSetup

class RootfsCatalogTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val buildsPage = """
        <html>
        <head><title>Index of /images/debian/trixie/arm64/default/</title></head>
        <body>
        <h1>Index of /images/debian/trixie/arm64/default/</h1><hr><pre><a href="../">../</a>
        <a href="20261205_05%3A24/">20261205_05:24/</a>                                    05-Dec-2026 07:04                   -
        <a href="20261204_05%3A24/">20261204_05:24/</a>                                    04-Dec-2026 07:01                   -
        <a href="20261206_05%3A24/">20261206_05:24/</a>                                    06-Dec-2026 07:03                   -
        <a href="other/">other/</a>
        <a href="20261207_05%3A24">not-a-directory</a>
        </pre><hr></body>
        </html>
    """.trimIndent()

    private val sha256Sums = """
        4bc0a47bbc16bcefeb486702c672b622cde2f4f4ecfa9312d2848d19db13c551  rootfs.tar.xz
        c74c5d1967e2402f4a2b96431d081a84fb8dc8aad9b954bf608a7d5aa32a557c  rootfs.squashfs
        7c8227aa080c63ef36760e374e3d396c6a6df511da4b51afdefb7b7c199276eb  disk.qcow2
        d210c4bae225c3ebd96ae27b3a895ffe5a16522da61e0545a053199b33dc6669  meta.tar.xz
        b7d9ef12a74ac7113c434365e031d3188545e208cd9b38997a96d4470761eca5  incus.tar.xz
        39c38acdbee4c21014ce4019ead4dc98745b0a08654c07ab7bc134f92550c8b0  image.yaml
        997a3dc2b151d03e85b1338e1c5b7c497a1ae3e4461bf512da9359caa1f714c1  build.log
        93ace73f7c5acc54fad0074464c4e667595eb3ded01b3ea66514319dd814b28a  delta-20261205_05:24.vcdiff
        e3de3e03dc67129a8f420cfbdf5b79a4f54d2f7113f27fc1b785780ae4f2d1e5  delta-20261205_05:24.qcow2.vcdiff
    """.trimIndent()

    @Test
    fun parseBuildsReturnsDirectoryNamesOldestFirst() {
        assertEquals(
            listOf("20261204_05:24", "20261205_05:24", "20261206_05:24"),
            RootfsCatalog.parseBuilds(buildsPage),
        )
    }

    @Test
    fun parseBuildsIgnoresEverythingElse() {
        assertTrue(RootfsCatalog.parseBuilds("").isEmpty())
        assertTrue(RootfsCatalog.parseBuilds("<a href=\"../\">../</a>").isEmpty())
        assertTrue(RootfsCatalog.parseBuilds("<a href=\"other/\">other/</a>").isEmpty())
        assertTrue(RootfsCatalog.parseBuilds("<a href=\"20261207_05%3A24\">file</a>").isEmpty())
        assertTrue(RootfsCatalog.parseBuilds("no links at all").isEmpty())
    }

    @Test
    fun parseSha256SumsFindsTheNamedFile() {
        assertEquals(
            "4bc0a47bbc16bcefeb486702c672b622cde2f4f4ecfa9312d2848d19db13c551",
            RootfsCatalog.parseSha256Sums(sha256Sums),
        )
        assertEquals(
            "7c8227aa080c63ef36760e374e3d396c6a6df511da4b51afdefb7b7c199276eb",
            RootfsCatalog.parseSha256Sums(sha256Sums, "disk.qcow2"),
        )
        assertNull(RootfsCatalog.parseSha256Sums(sha256Sums, "rootfs.tar.zst"))
        assertNull(RootfsCatalog.parseSha256Sums(""))
    }

    @Test
    fun parseSha256SumsReadsOnlyWellFormedLines() {
        val hash = "a".repeat(64)
        val text = "garbage\n${"b".repeat(63)}  rootfs.tar.xz\n$hash *rootfs.tar.xz\n"
        assertEquals(hash, RootfsCatalog.parseSha256Sums(text))
    }

    @Test
    fun imageForMapsAbiAndBuildsTheUrl() {
        assertEquals(
            RootfsImage(
                distribution = "debian",
                release = "trixie",
                arch = "arm64",
                build = "20261206_05:24",
                url = "https://images.linuxcontainers.org/images/debian/trixie/arm64/default/20261206_05:24/rootfs.tar.xz",
                sha256 = "4bc0a47bbc16bcefeb486702c672b622cde2f4f4ecfa9312d2848d19db13c551",
            ),
            RootfsCatalog.imageFor("debian", "trixie", "arm64-v8a", "20261206_05:24", sha256Sums),
        )
    }

    @Test
    fun imageForMapsX86_64ToAmd64() {
        val image = RootfsCatalog.imageFor("ubuntu", "resolute", "x86_64", "20261206_07:42", sha256Sums)
        assertEquals("amd64", image?.arch)
        assertEquals(
            "https://images.linuxcontainers.org/images/ubuntu/resolute/amd64/default/20261206_07:42/rootfs.tar.xz",
            image?.url,
        )
    }

    @Test
    fun imageForRejectsWhatItCannotName() {
        assertNull(RootfsCatalog.imageFor("debian", "trixie", "armeabi-v7a", "20261206_05:24", sha256Sums))
        assertNull(RootfsCatalog.imageFor("debian", "trixie", "arm64", "20261206_05:24", sha256Sums))
        assertNull(RootfsCatalog.imageFor("debian", "trixie", "arm64-v8a", "20261206_05:24", ""))
        assertNull(
            RootfsCatalog.imageFor(
                "debian", "trixie", "arm64-v8a", "20261206_05:24",
                sha256Sums.replace("rootfs.tar.xz", "other.tar.xz"),
            ),
        )
    }

    @Test
    fun abiMappingAndDirectoryUrl() {
        assertEquals("arm64", RootfsCatalog.archForAbi("arm64-v8a"))
        assertEquals("amd64", RootfsCatalog.archForAbi("x86_64"))
        assertNull(RootfsCatalog.archForAbi("x86"))
        assertNull(RootfsCatalog.archForAbi("arm64"))
        assertEquals(
            "https://images.linuxcontainers.org/images/alpine/3.25/arm64/default",
            RootfsCatalog.directoryUrl("alpine", "3.25", "arm64"),
        )
    }

    @Test
    fun releasesCoverTheSupportedDistros() {
        assertEquals(listOf("debian", "ubuntu", "alpine"), RootfsCatalog.releases.map { it.distribution })
        assertEquals(listOf("trixie", "resolute", "3.25"), RootfsCatalog.releases.map { it.release })
    }

    @Test
    fun verifyChecksTheFileHash() {
        val file = temporaryFolder.newFile("rootfs.tar.xz")
        file.writeBytes("fake rootfs".toByteArray())
        val sha = sha256(file)
        assertTrue(RootfsCatalog.verify(file, sha))
        assertTrue(RootfsCatalog.verify(file, sha.uppercase()))
        assertFalse(RootfsCatalog.verify(file, "0".repeat(64)))
        assertFalse(RootfsCatalog.verify(file, "not-a-sha256"))
    }

    @Test
    fun setupWritesResolvConfAndHosts() {
        val rootfs = temporaryFolder.newFolder("rootfs")
        assertEquals(listOf("/etc/resolv.conf", "/etc/hosts"), RootfsSetup.configure(rootfs))
        assertEquals(
            "nameserver 8.8.8.8\nnameserver 1.1.1.1\n",
            File(rootfs, "etc/resolv.conf").readText(),
        )
        assertEquals(
            "127.0.0.1\tlocalhost\n::1\tlocalhost ip6-localhost ip6-loopback\n",
            File(rootfs, "etc/hosts").readText(),
        )
    }

    @Test
    fun setupReplacesSymlinkedResolvConfWithoutTouchingItsTarget() {
        val rootfs = temporaryFolder.newFolder("rootfs")
        val etc = File(rootfs, "etc").apply { mkdirs() }
        val target = File(temporaryFolder.root, "systemd-resolv.conf")
            .apply { writeText("nameserver 127.0.0.53\n") }
        Files.createSymbolicLink(File(etc, "resolv.conf").toPath(), target.toPath())

        RootfsSetup.configure(rootfs)

        val resolv = File(etc, "resolv.conf")
        assertFalse(Files.isSymbolicLink(resolv.toPath()))
        assertEquals("nameserver 8.8.8.8\nnameserver 1.1.1.1\n", resolv.readText())
        assertEquals("nameserver 127.0.0.53\n", target.readText())
    }

    @Test
    fun setupOverwritesExistingFiles() {
        val rootfs = temporaryFolder.newFolder("rootfs")
        val etc = File(rootfs, "etc").apply { mkdirs() }
        File(etc, "resolv.conf").writeText("nameserver 192.168.1.1\n")
        File(etc, "hosts").writeText("127.0.0.1 oldname\n")

        RootfsSetup.configure(rootfs)

        assertEquals("nameserver 8.8.8.8\nnameserver 1.1.1.1\n", File(etc, "resolv.conf").readText())
        assertEquals(
            "127.0.0.1\tlocalhost\n::1\tlocalhost ip6-localhost ip6-loopback\n",
            File(etc, "hosts").readText(),
        )
    }

    private fun sha256(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes())
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}
