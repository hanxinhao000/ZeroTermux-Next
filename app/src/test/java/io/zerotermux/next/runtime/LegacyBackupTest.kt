package io.zerotermux.next.runtime

import io.zerotermux.next.runtime.data.candidateDirectories
import io.zerotermux.next.runtime.data.elfArchitecture
import io.zerotermux.next.runtime.data.exportLayout
import io.zerotermux.next.runtime.data.exportManifest
import io.zerotermux.next.runtime.data.recognize
import io.zerotermux.next.runtime.data.requiredEntries
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class LegacyBackupTest {

    @Test
    fun listsBothOriginalBackupLocations() {
        assertEquals(
            listOf(
                "/sdcard/xinhao/data",
                "/sdcard/Android/data/com.termux/files/xinhao/data",
            ),
            candidateDirectories("/sdcard", "/sdcard/Android/data/com.termux/files"),
        )
    }

    @Test
    fun recognizesEachCompressionBySuffix() {
        assertEquals(LegacyCompression.Gzip, recognize("backup.tar.gz")?.compression)
        assertEquals(LegacyCompression.Bzip2, recognize("backup.tar.bz2")?.compression)
        assertEquals(LegacyCompression.Xz, recognize("backup.tar.xz")?.compression)
        assertEquals(LegacyCompression.Compress, recognize("backup.tar.Z")?.compression)
        assertEquals(LegacyCompression.Compress, recognize("backup.tar.z")?.compression)
    }

    @Test
    fun recognizesSuffixesRegardlessOfCase() {
        assertEquals(LegacyCompression.Gzip, recognize("BACKUP.TAR.GZ")?.compression)
        assertEquals(LegacyCompression.Bzip2, recognize("Backup.Tar.Bz2")?.compression)
        assertEquals(LegacyCompression.Xz, recognize("bAcKuP.tAr.Xz")?.compression)
        assertEquals(LegacyCompression.Compress, recognize("Backup.Tar.Z")?.compression)
    }

    @Test
    fun ignoresNonBackupNames() {
        listOf(
            "backup.zip", "backup.gz", "backup.tar", "backup.tgz", "backup.tar.gz.bak",
            "notes.txt", "", ".hidden",
        ).forEach {
            assertNull("$it should not be a backup", recognize(it))
        }
    }

    @Test
    fun parsesTimestampInDeviceTimeZone() {
        val expected = LocalDateTime.of(2024, 5, 1, 12, 30, 0)
            .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val file = recognize("2024_05_01_12_30_00.tar.gz")
        assertEquals(expected, file?.createdAt)
        assertEquals(LegacyCompression.Gzip, file?.compression)
    }

    @Test
    fun fullPathIsKeptAndOnlyTheNameIsParsed() {
        val file = recognize("/sdcard/xinhao/data/2024_01_02_03_04_05.tar.xz")
        assertEquals("/sdcard/xinhao/data/2024_01_02_03_04_05.tar.xz", file?.path)
        assertEquals(LegacyCompression.Xz, file?.compression)
        assertEquals(
            LocalDateTime.of(2024, 1, 2, 3, 4, 5)
                .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(),
            file?.createdAt,
        )
    }

    @Test
    fun renamedFilesAreStillBackupsWithoutTimestamp() {
        listOf("my backup.tar.xz", "2024_05_01.tar.bz2", "backup 2024_05_01_12_30_00.tar.gz").forEach {
            val file = recognize(it)
            assertNotNull("$it should still be a backup", file)
            assertNull("$it should have no timestamp", file?.createdAt)
        }
    }

    @Test
    fun malformedTimestampsAreDroppedButFileStillCounts() {
        listOf(
            "2024_13_01_12_30_00.tar.gz", "2024_02_30_12_30_00.tar.gz",
            "2024_05_01_12_30.tar.gz", "2024_05_01_12_30_00_extra.tar.gz",
            "abcd_ef_gh_ij_kl_mn.tar.gz",
        ).forEach {
            val file = recognize(it)
            assertNotNull("$it should still be a backup", file)
            assertNull("$it should have no timestamp", file?.createdAt)
        }
    }

    @Test
    fun importKeepsOnlyUsrAndHome() {
        assertEquals(
            listOf("data/data/com.termux/files/usr", "data/data/com.termux/files/home"),
            requiredEntries,
        )
    }

    @Test
    fun exportUsesTheSameOriginalEntryPaths() {
        assertEquals(
            listOf("data/data/com.termux/files/usr", "data/data/com.termux/files/home"),
            exportLayout,
        )
    }

    @Test
    fun readsElfMachineForEachArchitecture() {
        assertEquals(ElfArchitecture.Arm64, elfArchitecture(elfHeader(2, 1, 183)))
        assertEquals(ElfArchitecture.Arm, elfArchitecture(elfHeader(1, 1, 40)))
        assertEquals(ElfArchitecture.X86_64, elfArchitecture(elfHeader(2, 1, 62)))
        assertEquals(ElfArchitecture.X86, elfArchitecture(elfHeader(1, 1, 3)))
    }

    @Test
    fun readsBigEndianElfHeaders() {
        assertEquals(ElfArchitecture.Arm64, elfArchitecture(elfHeader(2, 2, 183)))
        assertEquals(ElfArchitecture.Arm, elfArchitecture(elfHeader(1, 2, 40)))
        assertEquals(ElfArchitecture.X86_64, elfArchitecture(elfHeader(2, 2, 62)))
        assertEquals(ElfArchitecture.X86, elfArchitecture(elfHeader(1, 2, 3)))
    }

    @Test
    fun reportsUnknownForNonElfHeaders() {
        assertEquals(ElfArchitecture.Unknown, elfArchitecture(ByteArray(64)))
        assertEquals(ElfArchitecture.Unknown, elfArchitecture("not an elf header".toByteArray()))
        assertEquals(ElfArchitecture.Unknown, elfArchitecture(ByteArray(10)))
    }

    @Test
    fun reportsUnknownForMalformedOrUnsupportedElves() {
        assertEquals(ElfArchitecture.Unknown, elfArchitecture(elfHeader(0, 1, 183)))
        assertEquals(ElfArchitecture.Unknown, elfArchitecture(elfHeader(2, 0, 183)))
        assertEquals(ElfArchitecture.Unknown, elfArchitecture(elfHeader(2, 3, 183)))
        assertEquals(ElfArchitecture.Unknown, elfArchitecture(elfHeader(2, 1, 8)))
        assertEquals(ElfArchitecture.Unknown, elfArchitecture(elfHeader(2, 1, 243)))
    }

    @Test
    fun writesManifestJson() {
        assertEquals(
            """{"format":"zerotermux-backup","name":"Debian box","createdAt":1700000000000,"runtime":"proot"}""",
            exportManifest("Debian box", "proot", 1700000000000),
        )
    }

    @Test
    fun escapesManifestStrings() {
        assertEquals(
            """{"format":"zerotermux-backup","name":"a\"b\\c\nd","createdAt":1,"runtime":"r"}""",
            exportManifest("a\"b\\c\nd", "r", 1),
        )
    }

    private fun elfHeader(elfClass: Int, byteOrder: Int, machine: Int): ByteArray {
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
