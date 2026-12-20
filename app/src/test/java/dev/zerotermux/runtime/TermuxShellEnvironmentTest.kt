package dev.zerotermux.runtime

import dev.zerotermux.runtime.data.TERMUX_OFFICIAL_VERSION
import dev.zerotermux.runtime.data.TermuxAppInfo
import dev.zerotermux.runtime.data.termuxEnvironmentFile
import dev.zerotermux.runtime.data.termuxShellEnvironment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TermuxShellEnvironmentTest {

    private val app = TermuxAppInfo(
        packageName = "dev.zerotermux",
        versionName = "1.2.3",
        versionCode = 123L,
        pid = 4242,
        uid = 10214,
        userId = 0,
        targetSdk = 35,
        isDebuggable = false,
        apkPath = "/data/app/~~abc==/dev.zerotermux-xyz==/base.apk",
        installedOnExternalStorage = false,
        apkRelease = null,
        seProcessContext = null,
        seFileContext = null,
        seInfo = null,
        profileOwner = null,
        amSocketServerEnabled = true,
        apiVersionName = null,
    )

    private val system = mapOf(
        "ANDROID_ROOT" to "/system",
        "ANDROID_DATA" to "/data",
        "ANDROID_ART_ROOT" to "/apex/com.android.art",
        "BOOTCLASSPATH" to "/apex/com.android.art/javalib/core-oj.jar",
        "PATH" to "/system/bin:/system/xbin",
        "LD_LIBRARY_PATH" to "/system/lib64",
        "HOME" to "/",
        "UNRELATED" to "x",
    )

    private fun env(
        info: TermuxAppInfo = app,
        systemEnvironment: Map<String, String> = system,
        id: Long = 7,
    ) = termuxShellEnvironment(id, info, systemEnvironment)

    @Test
    fun everyVariableHasTheOfficialNameAndValue() {
        val expected = mapOf(
            "ANDROID_ROOT" to "/system",
            "ANDROID_DATA" to "/data",
            "ANDROID_ART_ROOT" to "/apex/com.android.art",
            "BOOTCLASSPATH" to "/apex/com.android.art/javalib/core-oj.jar",
            "COLORTERM" to "truecolor",
            "LANG" to "en_US.UTF-8",
            "TERM" to "xterm-256color",
            "TERMUX_VERSION" to "0.118.0",
            "TERMUX_APP__VERSION_NAME" to "1.2.3",
            "TERMUX_APP__VERSION_CODE" to "123",
            "TERMUX_APP__PACKAGE_NAME" to "dev.zerotermux",
            "TERMUX_APP__PID" to "4242",
            "TERMUX_APP__UID" to "10214",
            "TERMUX_APP__TARGET_SDK" to "35",
            "TERMUX_APP__IS_DEBUGGABLE_BUILD" to "false",
            "TERMUX_APP__APK_PATH" to "/data/app/~~abc==/dev.zerotermux-xyz==/base.apk",
            "TERMUX_APP__IS_INSTALLED_ON_EXTERNAL_STORAGE" to "false",
            "TERMUX_APP__PACKAGE_MANAGER" to "apt",
            "TERMUX_APP__PACKAGE_VARIANT" to "apt-android-7",
            "TERMUX_APP__AM_SOCKET_SERVER_ENABLED" to "true",
            "TERMUX_APP__FILES_DIR" to "/data/data/com.termux/files",
            "TERMUX_APP__USER_ID" to "0",
            "HOME" to "/data/data/com.termux/files/home",
            "PREFIX" to "/data/data/com.termux/files/usr",
            "TMPDIR" to "/data/data/com.termux/files/usr/tmp",
            "PATH" to "/data/data/com.termux/files/usr/bin",
            "PWD" to "/data/data/com.termux/files/home",
        )
        assertEquals(expected, env())
    }

    @Test
    fun optionalFieldsAreOmittedWhenTheAppDoesNotHaveThem() {
        val env = env()
        for (name in listOf(
            "TERMUX_APP__APK_RELEASE",
            "TERMUX_APP__SE_PROCESS_CONTEXT",
            "TERMUX_APP__SE_FILE_CONTEXT",
            "TERMUX_APP__SE_INFO",
            "TERMUX_APP__PROFILE_OWNER",
            "TERMUX_API_APP__VERSION_NAME",
        )) {
            assertFalse(name, env.containsKey(name))
        }
    }

    @Test
    fun presentOptionalFieldsAreWritten() {
        val info = app.copy(
            apkRelease = "GITHUB",
            seProcessContext = "u:r:untrusted_app:s0:c1,c257",
            seFileContext = "u:object_r:app_data_file:s0:c1,c257",
            seInfo = "default:targetSdkVersion=35:complete",
            profileOwner = "dev.example.owner",
            apiVersionName = "2.0.0",
        )
        val env = env(info)
        assertEquals("GITHUB", env["TERMUX_APP__APK_RELEASE"])
        assertEquals("u:r:untrusted_app:s0:c1,c257", env["TERMUX_APP__SE_PROCESS_CONTEXT"])
        assertEquals("u:object_r:app_data_file:s0:c1,c257", env["TERMUX_APP__SE_FILE_CONTEXT"])
        assertEquals("default:targetSdkVersion=35:complete", env["TERMUX_APP__SE_INFO"])
        assertEquals("dev.example.owner", env["TERMUX_APP__PROFILE_OWNER"])
        assertEquals("2.0.0", env["TERMUX_API_APP__VERSION_NAME"])
    }

    @Test
    fun amSocketServerFlagFollowsTheProperty() {
        assertEquals("false", env(app.copy(amSocketServerEnabled = false))["TERMUX_APP__AM_SOCKET_SERVER_ENABLED"])
    }

    @Test
    fun androidVariablesAreCopiedOnlyWhenTheSystemSetsThem() {
        val env = env(systemEnvironment = mapOf("ANDROID_ROOT" to "/system"))
        assertEquals("/system", env["ANDROID_ROOT"])
        assertFalse(env.containsKey("ANDROID_DATA"))
        assertFalse(env.containsKey("BOOTCLASSPATH"))
        assertFalse(env.containsKey("UNRELATED"))
    }

    @Test
    fun theTermuxLayerOverridesTheSystemValues() {
        val env = env()
        assertEquals("/data/data/com.termux/files/home", env["HOME"])
        assertEquals("/data/data/com.termux/files/usr/bin", env["PATH"])
        assertFalse(env.containsKey("LD_LIBRARY_PATH"))
    }

    @Test
    fun theOfficialVersionIsNotThisAppsVersion() {
        val env = env()
        assertEquals(TERMUX_OFFICIAL_VERSION, env["TERMUX_VERSION"])
        assertEquals("1.2.3", env["TERMUX_APP__VERSION_NAME"])
    }

    @Test
    fun theEnvironmentIdDoesNotChangeAnyValue() {
        assertEquals(env(id = 1), env(id = 99))
    }

    @Test
    fun termuxEnvFileIsSortedDotenvWithEscapedValues() {
        val file = termuxEnvironmentFile(
            mapOf(
                "B" to "say \"hi\"",
                "A" to "\$HOME `x` \\ y",
            ),
        )
        assertEquals(
            "export A=\"\\\$HOME \\`x\\` \\\\ y\"\n" +
                "export B=\"say \\\"hi\\\"\"\n",
            file,
        )
    }

    @Test
    fun termuxEnvFileOfTheFullEnvironmentHasOneLinePerVariable() {
        val env = env()
        val lines = termuxEnvironmentFile(env).lines().filter { it.isNotEmpty() }
        assertEquals(env.size, lines.size)
        assertTrue(lines.all { it.startsWith("export ") && it.endsWith("\"") })
    }
}
