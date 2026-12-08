package dev.zerotermux.environment.data

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.FIRST_USER_ENVIRONMENT_ID
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RootfsSource
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EnvironmentRecordsTest {

    @Test
    fun `legacy created list becomes user records`() {
        val envs = decodeEnvironmentRecords(saved = null, created = "Debian,Ubuntu")
        assertEquals(2, envs.size)
        assertEquals(FIRST_USER_ENVIRONMENT_ID, envs[0].id)
        assertEquals(Distribution.Debian, envs[0].distribution)
        assertEquals(Distribution.Ubuntu, envs[1].distribution)
        assertTrue(envs.all { it.runtime == RuntimeKind.PRoot && it.status.name == "Stopped" })
    }

    @Test
    fun `records round trip keeps identity name runtime profile and rootfs`() {
        val source = RootfsSource(
            itemId = "debian-13",
            url = "debian/dists/trixie/main/binary/arm64/",
            sha256 = "ab12",
            size = 100,
            chunkSize = 50,
            chunkSha256 = listOf("cd34"),
            format = "tar.zst",
            compression = "zstd",
            distribution = "debian",
            release = "trixie",
            installedSize = 300,
        )
        val env = LinuxEnvironment(
            id = 7,
            distribution = Distribution.Alpine,
            runtime = RuntimeKind.ChrootNg,
            storage = "1 GB",
            status = dev.zerotermux.environment.EnvironmentStatus.Stopped,
            customName = "build box",
            declaredRuntimes = setOf(RuntimeKind.PRoot, RuntimeKind.ChrootNg),
            profileId = "default-ChrootNg",
            rootfs = source,
        )
        val decoded = decodeEnvironmentRecords(encodeEnvironmentRecords(listOf(env)), created = "")
        assertEquals(1, decoded.size)
        val back = decoded.single()
        assertEquals(7L, back.id)
        assertEquals(Distribution.Alpine, back.distribution)
        assertEquals("build box", back.customName)
        assertEquals(RuntimeKind.ChrootNg, back.runtime)
        assertEquals(setOf(RuntimeKind.PRoot, RuntimeKind.ChrootNg), back.declaredRuntimes)
        assertEquals("default-ChrootNg", back.profileId)
        assertEquals(source, back.rootfs)
    }

    @Test
    fun `builtin ids and non rootfs runtimes never persist`() {
        val termux = LinuxEnvironment(
            id = 3, distribution = Distribution.Termux, runtime = RuntimeKind.Termux,
            storage = "0 MB", status = dev.zerotermux.environment.EnvironmentStatus.Ready,
        )
        val user = newEnvironmentRecord(4, Distribution.Debian).copy(runtime = RuntimeKind.Avf)
        val json = encodeEnvironmentRecords(listOf(termux, user))
        val array = JSONArray(json)
        assertEquals(1, array.length())
        assertEquals(4, array.getJSONObject(0).getLong("id"))
        // Avf is not a rootfs runtime, so the record falls back to PRoot on decode.
        assertEquals(RuntimeKind.PRoot, decodeEnvironmentRecords(json, "").single().runtime)
    }

    @Test
    fun `broken records are skipped not fatal`() {
        val json = """[{"id":4,"distribution":"Debian"},{"id":2,"distribution":"Ubuntu"},"junk",{"id":9}]"""
        val envs = decodeEnvironmentRecords(json, "")
        assertEquals(1, envs.size)
        assertEquals(4L, envs.single().id)
        assertNull(envs.single().rootfs)
    }
}
