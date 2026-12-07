package io.zerotermux.next.runtime

import io.zerotermux.next.runtime.data.TERMUX_INFO_JSON_ENTRY
import io.zerotermux.next.runtime.data.inspectBackup
import io.zerotermux.next.runtime.data.parseSystemInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LegacyBackupRootfsTest {

    private val prefix = "data/data/com.termux/files"
    private val infoEntry = TERMUX_INFO_JSON_ENTRY
    private val debianRootfs = "$prefix/home/Debian"
    private val debianOsRelease = "$debianRootfs/etc/os-release"
    private val debianOsReleaseLib = "$debianRootfs/usr/lib/os-release"
    private val alpineRootfs = "$prefix/home/Alpine"
    private val alpineOsReleaseLib = "$alpineRootfs/usr/lib/os-release"

    private val debianOsReleaseText = """
        PRETTY_NAME="Debian GNU/Linux 12 (bookworm)"
        NAME="Debian GNU/Linux"
        VERSION_ID="12"
        VERSION="12 (bookworm)"
        VERSION_CODENAME=bookworm
        ID=debian
        HOME_URL="https://www.debian.org/"
    """.trimIndent()

    private val alpineOsReleaseText = """
        NAME="Alpine Linux"
        ID=alpine
        VERSION_ID=3.19.0
        PRETTY_NAME="Alpine Linux v3.19"
        HOME_URL="https://alpinelinux.org/"
    """.trimIndent()

    private val startScript = """
        #!/data/data/com.termux/files/usr/bin/sh
        # Start the Debian rootfs kept inside this backup with the bundled PRoot
        export RFSML=/data/data/com.termux/files/home/Debian
        export PROOT_BIN=/data/data/com.termux/files/home/proot/bin/proot
        exec ${'$'}PROOT_BIN --kill-on-exit -r ${'$'}RFSML -0 -w /root \
            /usr/bin/env -i HOME=/root /bin/bash -l
    """.trimIndent()

    @Test
    fun infoEntryPathMatchesTheOriginalLayout() {
        assertEquals("data/data/com.termux/files/xinhao_system.infoJson", infoEntry)
    }

    @Test
    fun parsesSystemNameAndTime() {
        val info = parseSystemInfo(
            """{"dir":"/data/data/com.termux/files","systemName":"Debian12","time":1700000000000}"""
        )
        assertEquals(LegacySystemInfo("Debian12", 1700000000000L), info)
    }

    @Test
    fun parsesSystemNameWithoutTime() {
        assertEquals(
            LegacySystemInfo("Debian12", null),
            parseSystemInfo("""{"systemName":"Debian12"}"""),
        )
        assertEquals(
            LegacySystemInfo("Debian 12", null),
            parseSystemInfo("""{"dir":"x","systemName":"Debian 12","extra":{"a":[1,2]},"flag":true}"""),
        )
    }

    @Test
    fun parsesTimeFromStringAndDecimal() {
        assertEquals(
            1700000000000L,
            parseSystemInfo("""{"systemName":"x","time":"1700000000000"}""")?.createdAt,
        )
        assertEquals(
            1700000000000L,
            parseSystemInfo("""{"systemName":"x","time":1.7e12}""")?.createdAt,
        )
    }

    @Test
    fun parsesEscapedCharactersInSystemName() {
        assertEquals(
            LegacySystemInfo("Debian \"12\" \\ box", null),
            parseSystemInfo("""{"systemName":"Debian \"12\" \\ box"}"""),
        )
    }

    @Test
    fun rejectsMalformedJson() {
        listOf(
            "",
            "not json",
            "[1,2,3]",
            "42",
            "\"Debian12\"",
            "{",
            """{"systemName":"x",""",
            """{"systemName":"x",}""",
            """{"systemName":"x"} trailing""",
            """{"systemName":"x"}}""",
            """{'systemName':'x'}""",
            """{"systemName":"x","time":12e}""",
        ).forEach {
            assertNull("should reject: $it", parseSystemInfo(it))
        }
    }

    @Test
    fun rejectsMissingOrWronglyTypedSystemName() {
        listOf(
            """{}""",
            """{"dir":"/data/data/com.termux/files"}""",
            """{"systemName":123}""",
            """{"systemName":null}""",
            """{"systemName":true}""",
            """{"systemName":{"name":"x"}}""",
        ).forEach {
            assertNull("should reject: $it", parseSystemInfo(it))
        }
    }

    @Test
    fun rejectsWronglyTypedTime() {
        listOf(
            """{"systemName":"x","time":"soon"}""",
            """{"systemName":"x","time":true}""",
            """{"systemName":"x","time":{}}""",
            """{"systemName":"x","time":[1]}""",
            """{"systemName":"x","time":1.5}""",
        ).forEach {
            assertNull("should reject: $it", parseSystemInfo(it))
        }
    }

    @Test
    fun inspectionSuppliesSystemNameForImport() {
        val result = inspect(
            entries = withScript(),
            texts = mapOf(infoEntry to """{"systemName":"Debian12","time":1700000000000}"""),
        )
        assertEquals("Debian12", result?.systemName)
    }

    @Test
    fun inspectionHasNoSystemNameWithoutUsableInfoFile() {
        assertNull(inspect(entries = coreEntries())?.systemName)
        assertNull(
            inspect(entries = coreEntries(), texts = mapOf(infoEntry to "{broken"))?.systemName,
        )
    }

    @Test
    fun inspectionIsNullWhenEntriesAreNotABackup() {
        assertNull(inspect(entries = emptyList()))
        assertNull(inspect(entries = listOf("some/other/file.txt")))
        assertNull(inspect(entries = listOf("data/data/com.example/files/usr/bin/sh")))
    }

    @Test
    fun readsArchitectureOfFirstElfInUsrBin() {
        val result = inspect(
            entries = coreEntries() + "$prefix/usr/bin/tool",
            bytes = mapOf("$prefix/usr/bin/tool" to elfBytes(2, 1, 183)),
        )
        assertEquals(ElfArchitecture.Arm64, result?.usrBinArchitecture)
    }

    @Test
    fun skipsNonElfFilesWhenReadingArchitecture() {
        val result = inspect(
            entries = coreEntries() + "$prefix/usr/bin/env" + "$prefix/usr/bin/tool",
            bytes = mapOf(
                "$prefix/usr/bin/env" to "#!/bin/sh\nexec foo\n".toByteArray(),
                "$prefix/usr/bin/tool" to elfBytes(2, 1, 62),
            ),
        )
        assertEquals(ElfArchitecture.X86_64, result?.usrBinArchitecture)
    }

    @Test
    fun architectureIsUnknownWithoutUsableElves() {
        val noBin = inspect(entries = listOf("$prefix/usr", "$prefix/home"))
        assertEquals(ElfArchitecture.Unknown, noBin?.usrBinArchitecture)

        val notElf = inspect(
            entries = coreEntries() + "$prefix/usr/bin/tool",
            bytes = mapOf("$prefix/usr/bin/tool" to "plain text".toByteArray()),
        )
        assertEquals(ElfArchitecture.Unknown, notElf?.usrBinArchitecture)
    }

    @Test
    fun findsRootfsPointedToByLaunchScript() {
        val result = inspect(
            entries = withScript() + debianOsRelease,
            texts = mapOf(
                "$prefix/home/start.sh" to startScript,
                debianOsRelease to debianOsReleaseText,
            ),
        )
        assertEquals(
            listOf(
                EmbeddedRootfs(
                    debianRootfs, "debian", "12", "Debian GNU/Linux 12 (bookworm)", fromScript = true,
                )
            ),
            result?.embeddedRootfs,
        )
    }

    @Test
    fun launchScriptVariantsAreUnderstood() {
        val debianPath = "/data/data/com.termux/files/home/Debian"
        val scripts = listOf(
            "export RFSML=$debianPath\nexec proot -r ${'$'}RFSML",
            "export RFSML=$debianPath\nexec proot -r ${'$'}{RFSML}",
            "export RFSML=$debianPath\nexec proot -r \"${'$'}RFSML\"",
            "export RFSML=\"$debianPath\"\nexec proot -r ${'$'}RFSML",
            "export BASE=/data/data/com.termux/files/home\n" +
                "export RFSML=${'$'}BASE/Debian\nexec proot -r ${'$'}RFSML",
            "export RFSML=$debianPath\nexec proot --rootfs=${'$'}RFSML",
            "exec proot -r $debianPath",
            "exec proot --rootfs=$debianPath -r $debianPath",
        )
        scripts.forEach { script ->
            val result = inspect(
                entries = withScript() + debianOsRelease,
                texts = mapOf(
                    "$prefix/home/start.sh" to script,
                    debianOsRelease to debianOsReleaseText,
                ),
            )
            assertEquals(
                "script should resolve: $script",
                debianRootfs,
                result?.embeddedRootfs?.singleOrNull()?.pathInArchive,
            )
        }
    }

    @Test
    fun findsLauncherInHomeSubdirectory() {
        val scriptEntry = "$prefix/home/tools/start.sh"
        val result = inspect(
            entries = coreEntries() + scriptEntry + debianOsRelease,
            texts = mapOf(
                scriptEntry to "exec proot -r /data/data/com.termux/files/home/Debian",
                debianOsRelease to debianOsReleaseText,
            ),
        )
        assertEquals(debianRootfs, result?.embeddedRootfs?.singleOrNull()?.pathInArchive)
        assertEquals(true, result?.embeddedRootfs?.singleOrNull()?.fromScript)
    }

    @Test
    fun ignoresNonStartScriptsInHomeSubdirectories() {
        val scriptEntry = "$prefix/home/tools/deploy.sh"
        val result = inspect(
            entries = coreEntries() + scriptEntry + debianOsRelease,
            texts = mapOf(
                scriptEntry to "exec proot -r /data/data/com.termux/files/home/Debian",
                debianOsRelease to debianOsReleaseText,
            ),
        )
        // The script is not a candidate, so the rootfs is only found through os-release.
        assertEquals(
            listOf(EmbeddedRootfs(debianRootfs, "debian", "12", "Debian GNU/Linux 12 (bookworm)", false)),
            result?.embeddedRootfs,
        )
    }

    @Test
    fun scriptResultWinsOverOsReleaseScan() {
        val result = inspect(
            entries = withScript() + debianOsRelease + debianOsReleaseLib,
            texts = mapOf(
                "$prefix/home/start.sh" to startScript,
                debianOsRelease to debianOsReleaseText,
                debianOsReleaseLib to debianOsReleaseText,
            ),
        )
        assertEquals(1, result?.embeddedRootfs?.size)
        assertEquals(true, result?.embeddedRootfs?.singleOrNull()?.fromScript)
    }

    @Test
    fun findsRootfsOutsideHomeThroughScript() {
        val optRootfs = "$prefix/opt/debian"
        val optOsRelease = "$optRootfs/etc/os-release"
        val result = inspect(
            entries = withScript() + optOsRelease,
            texts = mapOf(
                "$prefix/home/start.sh" to
                    "export RFSML=/data/data/com.termux/files/opt/debian\n" +
                    "exec proot -r ${'$'}RFSML",
                optOsRelease to alpineOsReleaseText,
            ),
        )
        assertEquals(
            listOf(EmbeddedRootfs(optRootfs, "alpine", "3.19.0", "Alpine Linux v3.19", true)),
            result?.embeddedRootfs,
        )
    }

    @Test
    fun ignoresLaunchersItCannotUnderstand() {
        val debianPath = "/data/data/com.termux/files/home/Debian"
        val scripts = listOf(
            // Glued short option and spaced long option are not the supported forms.
            "export RFSML=$debianPath\nexec proot -r${'$'}RFSML",
            "export RFSML=$debianPath\nexec proot --rootfs ${'$'}RFSML",
            // Single quotes suppress expansion, so the path stays literal.
            "export RFSML=$debianPath\nexec proot -r '${'$'}RFSML'",
            // Plain assignments are not exports.
            "RFSML=$debianPath\nexec proot -r ${'$'}RFSML",
            // Command substitution and unexported variables stay unresolved.
            "exec proot -r ${'$'}(echo $debianPath)",
            "exec proot -r /data/data/com.termux/files/home/${'$'}Distro",
            // A commented-out launcher line does not count.
            "# exec proot -r $debianPath",
            // No rootfs argument at all, and not a PRoot script.
            "exec proot -0 -w /root /bin/bash",
            "rm -rf /data/data/com.termux/files/home/Debian",
        )
        scripts.forEach { script ->
            val result = inspect(
                entries = withScript(),
                texts = mapOf("$prefix/home/start.sh" to script),
            )
            assertEquals(
                "script should not resolve: $script",
                emptyList<EmbeddedRootfs>(),
                result?.embeddedRootfs,
            )
        }
    }

    @Test
    fun findsRootfsByOsReleaseWithoutScript() {
        val result = inspect(
            entries = coreEntries() + debianOsRelease + alpineOsReleaseLib +
                "$prefix/home/Downloads/notes.txt",
            texts = mapOf(
                debianOsRelease to debianOsReleaseText,
                alpineOsReleaseLib to alpineOsReleaseText,
            ),
        )
        assertEquals(
            listOf(
                EmbeddedRootfs(debianRootfs, "debian", "12", "Debian GNU/Linux 12 (bookworm)", false),
                EmbeddedRootfs(alpineRootfs, "alpine", "3.19.0", "Alpine Linux v3.19", false),
            ),
            result?.embeddedRootfs,
        )
    }

    @Test
    fun readsOsReleaseFieldsThroughSymlinkedEtcFile() {
        // Debian's etc/os-release is a symlink to ../usr/lib/os-release; the archive keeps the
        // link entry, but reading it as a regular file yields nothing.
        val result = inspect(
            entries = coreEntries() + debianOsRelease + debianOsReleaseLib,
            texts = mapOf(debianOsReleaseLib to debianOsReleaseText),
        )
        assertEquals(
            listOf(
                EmbeddedRootfs(debianRootfs, "debian", "12", "Debian GNU/Linux 12 (bookworm)", false),
            ),
            result?.embeddedRootfs,
        )
    }

    @Test
    fun fallsBackWhenEtcHoldsOnlyTheLinkTarget() {
        val result = inspect(
            entries = coreEntries() + debianOsRelease + debianOsReleaseLib,
            texts = mapOf(
                debianOsRelease to "../usr/lib/os-release",
                debianOsReleaseLib to debianOsReleaseText,
            ),
        )
        assertEquals(
            listOf(
                EmbeddedRootfs(debianRootfs, "debian", "12", "Debian GNU/Linux 12 (bookworm)", false),
            ),
            result?.embeddedRootfs,
        )
    }

    @Test
    fun listsRootfsWithoutOsReleaseMetadata() {
        val bareRootfs = "$prefix/home/busybox"
        val result = inspect(
            entries = coreEntries() + "$bareRootfs/etc/os-release",
            texts = mapOf("$bareRootfs/etc/os-release" to "# empty os-release\n"),
        )
        assertEquals(
            listOf(EmbeddedRootfs(bareRootfs, null, null, null, false)),
            result?.embeddedRootfs,
        )
    }

    private fun coreEntries(): List<String> = listOf(
        "$prefix/usr",
        "$prefix/usr/bin",
        "$prefix/usr/bin/sh",
        "$prefix/home",
        infoEntry,
    )

    private fun withScript(): List<String> = coreEntries() + "$prefix/home/start.sh"

    private fun inspect(
        entries: List<String>,
        texts: Map<String, String> = emptyMap(),
        bytes: Map<String, ByteArray> = emptyMap(),
    ) = inspectBackup(entries, { path -> texts[path] }, { path -> bytes[path] })

    private fun elfBytes(elfClass: Int, byteOrder: Int, machine: Int): ByteArray {
        val header = ByteArray(64)
        header[0] = 0x7F.toByte()
        header[1] = 'E'.code.toByte()
        header[2] = 'L'.code.toByte()
        header[3] = 'F'.code.toByte()
        header[4] = elfClass.toByte()
        header[5] = byteOrder.toByte()
        header[6] = 1
        if (byteOrder == 1) {
            header[18] = (machine and 0xFF).toByte()
            header[19] = (machine shr 8).toByte()
        } else {
            header[18] = (machine shr 8).toByte()
            header[19] = (machine and 0xFF).toByte()
        }
        return header
    }
}
