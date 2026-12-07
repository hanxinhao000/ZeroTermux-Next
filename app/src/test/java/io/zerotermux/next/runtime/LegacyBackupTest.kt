package io.zerotermux.next.runtime

import io.zerotermux.next.runtime.data.candidateDirectories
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
}
