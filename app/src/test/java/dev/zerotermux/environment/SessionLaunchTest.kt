package dev.zerotermux.environment

import dev.zerotermux.runtime.TEST_TERMUX_APP
import dev.zerotermux.environment.data.environmentLaunchSpec
import dev.zerotermux.environment.data.sessionDnsContent
import dev.zerotermux.environment.data.sessionLaunch
import dev.zerotermux.plugins.data.PluginScriptLaunch
import dev.zerotermux.runtime.LaunchSpec
import dev.zerotermux.runtime.RuntimePaths
import dev.zerotermux.runtime.TERMUX_PREFIX
import dev.zerotermux.runtime.data.ChrootLaunch
import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SessionLaunchTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val nld = "/data/app/~~abc==/dev.zerotermux-xyz==/lib/arm64"
    private val filesDir = "/data/user/0/dev.zerotermux/files"
    private val rootfs = "$filesDir/envs/debian/rootfs"
    private val home = "/root"
    private val bash = "/bin/bash"

    private fun paths() = RuntimePaths(
        nativeLibraryDir = nld,
        filesDir = filesDir,
        prootTempDir = "$filesDir/tmp",
        chrootNgTempDir = "$filesDir/cng-tmp",
        suPath = "/system/bin/su",
        environment = mapOf("PATH" to "/system/bin:/system/xbin"),
        termuxApp = TEST_TERMUX_APP,
    )

    private fun environment(runtime: RuntimeKind, distribution: Distribution? = null) =
        LinuxEnvironment(
            id = 7,
            distribution = distribution
                ?: if (runtime == RuntimeKind.Termux) Distribution.Termux else Distribution.Debian,
            runtime = runtime,
            storageBytes = 1_000_000_000L,
            status = EnvironmentStatus.Stopped,
        )

    private fun profile(runtime: RuntimeKind) =
        RuntimeProfile(defaultProfileId(runtime), runtime, name = null)

    private fun launch(
        runtime: RuntimeKind,
        profile: RuntimeProfile? = profile(runtime),
        rootfsDir: String = rootfs,
        homeDir: String = home,
        shell: String = bash,
        distribution: Distribution? = null,
        sharedStorageReadable: Boolean = true,
        rootManager: String? = null,
    ) = sessionLaunch(
        environment(runtime, distribution), profile, paths(), rootfsDir, homeDir, shell,
        sharedStorageReadable = sharedStorageReadable,
        rootManager = rootManager,
    )

    /** The "spec" argument of every -b option, in order. */
    private fun bindSpecs(args: List<String>): List<String> =
        args.windowed(2).filter { it[0] == "-b" }.map { it[1] }

    /** "VAR=VAL" pairs: PRoot's env -i list or chroot-ng's -E options. */
    private fun envMap(args: List<String>): Map<String, String> {
        val envIndex = args.indexOf("-i").takeIf { it >= 0 } ?: return chrootNgEnv(args)
        val pairs = args.subList(envIndex + 1, args.size - 2)
        return pairs.associate { it.substringBefore('=') to it.substringAfter('=') }
    }

    /** The shell command a chroot su spec carries on stdin, without the `exec` wrapper. */
    private fun suCommand(spec: LaunchSpec): String =
        spec.stdinScript!!.removePrefix("exec ").removeSuffix("\n")

    private fun chrootNgEnv(args: List<String>): Map<String, String> =
        args.windowed(2).filter { it[0] == "-E" }
            .associate { it[1].substringBefore('=') to it[1].substringAfter('=') }

    // region Termux

    @Test
    fun termuxEnvironmentLaunchesTheTermuxPrefixShell() {
        val termuxShell = "/data/data/com.termux/files/usr/bin/bash"
        val spec = launch(RuntimeKind.Termux, profile = null, shell = termuxShell)
        assertEquals("$nld/libproot.so", spec.executable)
        assertEquals(filesDir, spec.workingDirectory)
        val args = spec.arguments
        val binds = bindSpecs(args)
        // The environment's files/ is the guest's files directory, whole; the cache apart. The
        // rest of the environment directory is not shown to the session, and usr, home and
        // apps are plain directories, so a restore that removes and recreates usr works.
        assertTrue(binds.contains("$filesDir/environments/7/files:/data/data/com.termux/files"))
        assertTrue(binds.contains("$filesDir/environments/7/tcache:/data/data/com.termux/cache"))
        assertFalse(binds.any { it.endsWith(":$TERMUX_PREFIX") || it.endsWith("/files/home") })
        assertFalse(binds.contains("$filesDir/environments/7:/data/data/com.termux/files"))
        // The probed shell becomes a login shell.
        assertEquals(termuxShell, args[args.size - 2])
        assertEquals("-l", args.last())
        // Termux's home is the bound prefix home; the caller's homeDir does not apply.
        val env = envMap(args)
        assertEquals("/data/data/com.termux/files/home", env["HOME"])
        assertEquals(termuxShell, env["SHELL"])
        // The helper library is bound beside the plugins, never inside the prefix, and an
        // interactive shell does not name it: ZT_* variables belong to plugin scripts only.
        assertTrue(binds.contains("$filesDir/zerotermux/lib:/data/data/com.termux/files/apps/dev.zerotermux/lib"))
        assertTrue(binds.none { it.substringAfter(':').startsWith("$TERMUX_PREFIX/") })
        assertNull(env["ZT_PLUGIN_LIB"])
    }

    @Test
    fun termuxSessionBindsTheAmWrapperOverAppProcess() {
        val spec = launch(RuntimeKind.Termux, profile = null, shell = "$TERMUX_PREFIX/bin/bash")
        val binds = bindSpecs(spec.arguments)
        // The wrapper goes where /system/bin/app_process leads and the original stays reachable.
        val real = java.io.File("/system/bin/app_process").canonicalPath
        assertTrue(binds.contains("$filesDir/zerotermux/bin/zt-app-process:$real"))
        assertTrue(binds.contains("$real:/system/bin/zt-app-process-real"))
    }

    @Test
    fun termuxSessionRunsLoginWithoutAShellArgument() {
        // login runs the shell as a login shell itself, so it takes no -l of its own.
        val login = "$TERMUX_PREFIX/bin/login"
        val spec = launch(RuntimeKind.Termux, profile = null, shell = login)
        assertEquals(login, spec.arguments.last())
        assertFalse(spec.arguments.contains("-l"))
    }

    @Test
    fun termuxSessionCarriesTheTermuxShellEnvironment() {
        val spec = launch(RuntimeKind.Termux, profile = null, shell = "$TERMUX_PREFIX/bin/bash")
        val env = envMap(spec.arguments)
        assertEquals("0.118.0", env["TERMUX_VERSION"])
        assertEquals("dev.zerotermux", env["TERMUX_APP__PACKAGE_NAME"])
        assertEquals("$TERMUX_PREFIX", env["PREFIX"])
        assertEquals("$TERMUX_PREFIX/tmp", env["TMPDIR"])
        assertEquals("truecolor", env["COLORTERM"])
        assertNull(env["LD_LIBRARY_PATH"])
    }

    @Test
    fun termuxSessionKeepsTermuxsPathAndRoutesSuThroughPRootsLauncher() {
        val spec = launch(RuntimeKind.Termux, profile = null, shell = "$TERMUX_PREFIX/bin/bash")
        val env = envMap(spec.arguments)
        // PATH is Termux's own, so `command -v su` is $PREFIX/bin/su, and no ZT_* variable
        // of the su reaches the session: PRoot's own environment carries them.
        assertEquals("$TERMUX_PREFIX/bin", env["PATH"])
        assertTrue(env.keys.none { it.startsWith("ZT_TERMUX") || it.startsWith("ZT_ANDROID") })
        assertEquals("/system/bin/sh", spec.environment["PROOT_SU_LAUNCHER_SHELL"])
        assertEquals("$filesDir/zerotermux/bin/termux-su.sh", spec.environment["PROOT_SU_LAUNCHER"])
        assertEquals("$filesDir/environments/7", spec.environment["PROOT_SU_ENV_DIR"])
        assertEquals("$nld/libztroot.so", spec.environment["PROOT_SU_ROOT_PROGRAM"])
        assertNull(spec.environment["PROOT_SU_PTY"])
    }

    @Test
    fun termuxSessionAsksMagiskSuForAPseudoTerminalOnly() {
        val magisk = launch(RuntimeKind.Termux, profile = null, shell = "$TERMUX_PREFIX/bin/bash", rootManager = "Magisk")
        assertEquals("-i", magisk.environment["PROOT_SU_PTY"])
    }

    @Test
    fun launchWritesTheTermuxEnvironmentFileIntoAnInstalledPrefix() {
        val dir = temporaryFolder.newFolder("files")
        File(dir, "environments/7/files/usr/bin").mkdirs()
        File(dir, "environments/7/files/usr/bin/bash").writeText("")
        environmentLaunchSpec(
            dir, specPaths(dir), environment(RuntimeKind.Termux), null,
        )
        val file = File(dir, "environments/7/files/usr/etc/termux/termux.env")
        val text = file.readText()
        assertTrue(text.contains("export TERMUX_APP__PACKAGE_NAME=\"dev.zerotermux\"\n"))
        assertTrue(text.contains("export PREFIX=\"$TERMUX_PREFIX\"\n"))
    }

    @Test
    fun launchDoesNotCreateThePrefixWhenItIsNotInstalled() {
        val dir = temporaryFolder.newFolder("files")
        environmentLaunchSpec(
            dir, specPaths(dir), environment(RuntimeKind.Termux), null,
        )
        assertFalse(File(dir, "environments/7/files/usr").exists())
    }

    @Test
    fun launchLinksTheLastOpenedTermuxEnvironmentAsTheDefault() {
        val dir = temporaryFolder.newFolder("files")
        for (id in listOf(3L, 7L)) {
            File(dir, "environments/$id/files/usr/bin").mkdirs()
            File(dir, "environments/$id/files/home").mkdirs()
        }
        fun open(id: Long) = environmentLaunchSpec(
            dir, specPaths(dir), environment(RuntimeKind.Termux).copy(id = id), null,
        )
        fun linkedTo(name: String) = Files.readSymbolicLink(File(dir, name).toPath()).toString()

        open(3L)
        assertEquals(File(dir, "environments/3/files/usr").path, linkedTo("usr"))
        // Opening a session makes its environment the default, whatever was linked before.
        open(7L)
        assertEquals(File(dir, "environments/7/files/usr").path, linkedTo("usr"))
        assertEquals(File(dir, "environments/7/files/home").path, linkedTo("home"))
        assertEquals(File(dir, "environments/7/files/apps").path, linkedTo("apps"))
        open(3L)
        assertEquals(File(dir, "environments/3/files/usr").path, linkedTo("usr"))
        // Once the recorded default is gone, the links fall back to the lowest installed id.
        File(dir, "environments/3/files/usr").deleteRecursively()
        open(7L)
        assertEquals(File(dir, "environments/7/files/usr").path, linkedTo("usr"))
    }

    @Test
    fun launchRemovesTheDirectoriesTheEarlierLayoutMountedInThePrefix() {
        val dir = temporaryFolder.newFolder("files")
        val prefix = File(dir, "environments/7/files/usr")
        File(prefix, "bin").mkdirs()
        val lib = File(prefix, "opt/zerotermux/lib").apply { mkdirs() }
        File(prefix, "var/lib/zerotermux/plugins/p").mkdirs()
        File(prefix, "opt/other").mkdirs()
        // PRoot's placeholder for a bind target has no permissions at all.
        lib.setReadable(false); lib.setWritable(false); lib.setExecutable(false)
        environmentLaunchSpec(dir, specPaths(dir), environment(RuntimeKind.Termux), null)
        assertFalse(File(prefix, "opt/zerotermux").exists())
        assertFalse(File(prefix, "var/lib/zerotermux").exists())
        assertTrue("other packages' files stay", File(prefix, "opt/other").isDirectory)
    }

    @Test
    fun launchLeavesAPrefixWithoutTheEarlierLayoutAlone() {
        val dir = temporaryFolder.newFolder("files")
        File(dir, "environments/7/files/usr/bin").mkdirs()
        environmentLaunchSpec(dir, specPaths(dir), environment(RuntimeKind.Termux), null)
        assertTrue(File(dir, "environments/7/files/usr/bin").isDirectory)
        assertFalse(File(dir, "environments/7/files/usr/opt").exists())
    }

    @Test
    fun launchCreatesTheAmSocketDirectoryOfTheEnvironment() {
        val dir = temporaryFolder.newFolder("files")
        File(dir, "environments/7/files/usr/bin").mkdirs()
        environmentLaunchSpec(dir, specPaths(dir), environment(RuntimeKind.Termux), null)
        assertTrue(File(dir, "environments/7/files/apps/com.termux/termux-am").isDirectory)
    }

    @Test
    fun termuxSessionUnderMagiskAsksSuForAPseudoTerminal() {
        val spec = sessionLaunch(
            environment(RuntimeKind.Termux), null, paths(), "", "/", "$TERMUX_PREFIX/bin/bash",
            rootManager = "Magisk",
        )
        assertEquals("-i", spec.environment["PROOT_SU_PTY"])
        val kernelSu = sessionLaunch(
            environment(RuntimeKind.Termux), null, paths(), "", "/", "$TERMUX_PREFIX/bin/bash",
            rootManager = "KernelSU",
        )
        assertNull(kernelSu.environment["PROOT_SU_PTY"])
    }

    // endregion

    // region PRoot

    @Test
    fun prootDefaultProfile() {
        val spec = launch(RuntimeKind.PRoot)
        assertEquals("$nld/libproot.so", spec.executable)
        val args = spec.arguments
        assertTrue(args.contains("-0"))
        assertEquals(rootfs, args[args.indexOf("-r") + 1])
        assertEquals(home, args[args.indexOf("-w") + 1])
        val binds = bindSpecs(args)
        assertTrue(binds.contains("/sdcard:/sdcard"))
        assertFalse(binds.any { it.contains("resolv.conf") })
        // Login shell: the probed shell followed by -l.
        assertEquals(bash, args[args.size - 2])
        assertEquals("-l", args.last())
        val env = envMap(args)
        assertEquals(home, env["HOME"])
        assertEquals("root", env["USER"])
        assertEquals(bash, env["SHELL"])
        assertTrue(binds.contains("$filesDir/zerotermux/lib:/opt/zerotermux/lib"))
        assertEquals("/opt/zerotermux/lib/zt.sh", env["ZT_PLUGIN_LIB"])
    }

    @Test
    fun prootProfileMapsBindsDnsFakeRootAndHome() {
        // Same shape as the built-in "dev" example profile, plus a read-only bind.
        val devProfile = RuntimeProfile(
            id = "example-development", runtime = RuntimeKind.PRoot, name = "dev",
            sharedStorage = false,
            binds = listOf(
                DirectoryBind("/sdcard/Projects", "/root/projects"),
                DirectoryBind("/mnt/backup", "/mnt/backup", readOnly = true),
            ),
            dns = listOf("1.1.1.1", "8.8.8.8"),
            fakeRoot = false,
        )
        val spec = launch(RuntimeKind.PRoot, devProfile, homeDir = "/home/dev")
        val args = spec.arguments
        assertFalse(args.contains("-0"))
        val binds = bindSpecs(args)
        assertTrue(binds.contains("/sdcard/Projects:/root/projects"))
        // PRoot has no read-only bind: the readOnly directory mounts read-write.
        assertTrue(binds.contains("/mnt/backup:/mnt/backup"))
        assertFalse(binds.any { it.endsWith(":ro") })
        assertFalse(binds.contains("/sdcard:/sdcard"))
        // The profile's DNS servers bind the resolv.conf the caller writes.
        assertTrue(binds.contains("$filesDir/envs/debian/resolv.conf:/etc/resolv.conf"))
        assertEquals("/home/dev", args[args.indexOf("-w") + 1])
        val env = envMap(args)
        assertEquals("/home/dev", env["HOME"])
        assertEquals(bash, env["SHELL"])
        assertFalse(env.containsKey("USER"))
    }

    @Test
    fun prootProfileKeepsChrootOnlySettingsUnused() {
        // Settings a runtime does not use stay in the profile but change nothing.
        val profile = RuntimeProfile(
            "p-mixed", RuntimeKind.PRoot, null,
            isolate = true, memoryLimitMb = 512, cpuLimitPercent = 25,
            hostname = "box", readOnlyRoot = true,
        )
        val spec = launch(RuntimeKind.PRoot, profile)
        val args = spec.arguments
        assertTrue(args.contains("-0"))
        assertFalse(args.any { it.startsWith("--") && it.contains("memory") })
        assertEquals(
            setOf("HOME", "USER", "PATH", "TERM", "LANG", "SHELL", "ZT_PLUGIN_LIB"),
            envMap(args).keys,
        )
    }

    // endregion

    // region ChrootNg

    @Test
    fun chrootNgDefaultProfile() {
        val spec = launch(RuntimeKind.ChrootNg)
        assertEquals("$nld/libchrootng.so", spec.executable)
        val args = spec.arguments
        assertEquals("-u", args[0])
        assertEquals("-l", args[1])
        assertEquals(
            listOf(
                "/sys:/sys", "/dev/urandom:/dev/random", "/sdcard:/sdcard",
                "$filesDir/zerotermux/lib:/opt/zerotermux/lib:ro",
            ),
            bindSpecs(args),
        )
        val wIndex = args.indexOf("-w")
        assertEquals(home, args[wIndex + 1])
        // <rootfs> <program> <args> close the command line.
        assertEquals(rootfs, args[wIndex + 2])
        assertEquals(bash, args[wIndex + 3])
        assertEquals("-l", args[wIndex + 4])
        assertEquals(args.size, wIndex + 5)
        val env = envMap(args)
        assertEquals(home, env["HOME"])
        assertEquals("root", env["USER"])
        assertEquals(bash, env["SHELL"])
        assertEquals("/opt/zerotermux/lib/zt.sh", env["ZT_PLUGIN_LIB"])
        assertEquals(mapOf("TMPDIR" to "$filesDir/cng-tmp"), spec.environment)
    }

    @Test
    fun chrootNgReadOnlyBindsGetTheRoSuffix() {
        val profile = RuntimeProfile(
            "p-media", RuntimeKind.ChrootNg, "media",
            binds = listOf(
                DirectoryBind("/sdcard/DCIM", "/photos", readOnly = true),
                DirectoryBind("/data/share", "/share"),
            ),
            dns = listOf("9.9.9.9"),
        )
        val spec = launch(RuntimeKind.ChrootNg, profile)
        val binds = bindSpecs(spec.arguments)
        assertTrue(binds.contains("/sdcard/DCIM:/photos:ro"))
        assertTrue(binds.contains("/data/share:/share"))
        assertTrue(binds.contains("/sdcard:/sdcard"))
        assertTrue(binds.contains("$filesDir/envs/debian/resolv.conf:/etc/resolv.conf"))
    }

    @Test
    fun chrootNgAlwaysUsesItsFakeRoot() {
        // The profile's fakeRoot setting belongs to PRoot; chroot-ng always runs -u.
        val profile = RuntimeProfile("p-noroot", RuntimeKind.ChrootNg, null, fakeRoot = false)
        assertEquals("-u", launch(RuntimeKind.ChrootNg, profile).arguments[0])
    }

    // endregion

    // region Chroot

    @Test
    fun chrootDefaultProfile() {
        val spec = launch(RuntimeKind.Chroot)
        assertEquals("/system/bin/su", spec.executable)
        assertEquals(filesDir, spec.workingDirectory)
        val command = suCommand(spec)
        assertTrue(command.startsWith("'$nld/libruri.so' "))
        assertTrue(command.contains("-m BIND:/sdcard /sdcard"))
        assertTrue(command.contains("-W $home"))
        assertTrue(command.contains("-e HOME $home"))
        assertTrue(command.contains("-e USER root"))
        assertTrue(command.contains("-e SHELL $bash"))
        assertTrue(command.endsWith("$rootfs $bash -l"))
        // The default profile does not isolate: no -u, no limits, no hostname, no -R.
        assertFalse(command.split(" ").contains("-u"))
        assertFalse(command.split(" ").contains("-t"))
        assertFalse(command.split(" ").contains("-R"))
        assertFalse(command.contains("memory="))
        assertFalse(command.contains("cpupercent="))
        assertFalse(command.contains("resolv.conf"))
    }

    @Test
    fun chrootBindsReadOnlyPluginLib() {
        // The helper library mounts read-only where the engine supports it.
        val command = suCommand(launch(RuntimeKind.Chroot))
        assertTrue(command.contains("-M BIND:$filesDir/zerotermux/lib /opt/zerotermux/lib"))
        assertTrue(command.contains("-e ZT_PLUGIN_LIB /opt/zerotermux/lib/zt.sh"))
    }

    @Test
    fun chrootIsolatedProfileMapsEveryOption() {
        // Same shape as the built-in "server" example profile.
        val serverProfile = RuntimeProfile(
            id = "example-isolated", runtime = RuntimeKind.Chroot, name = "server",
            sharedStorage = false, isolate = true, memoryLimitMb = 2048,
            cpuLimitPercent = 50, hostname = "build-box", readOnlyRoot = true,
        )
        val spec = launch(RuntimeKind.Chroot, serverProfile, homeDir = "/home/server")
        val command = suCommand(spec)
        assertTrue(command.split(" ").contains("-u"))
        assertTrue(command.contains("-t build-box"))
        assertTrue(command.contains("-l memory=2048M"))
        assertTrue(command.contains("-l cpupercent=50"))
        assertTrue(command.split(" ").contains("-R"))
        assertFalse(command.contains("BIND:/sdcard"))
        assertTrue(command.contains("-W /home/server"))
        assertTrue(command.contains("-e HOME /home/server"))
        assertTrue(command.contains("-e SHELL $bash"))
        assertTrue(command.endsWith("$rootfs $bash -l"))
    }

    @Test
    fun chrootBindsDnsAndReadOnlyRoot() {
        val profile = RuntimeProfile(
            "p-chroot", RuntimeKind.Chroot, "custom",
            binds = listOf(DirectoryBind("/data/media", "/media", readOnly = true)),
            dns = listOf("1.1.1.1"),
            isolate = true, readOnlyRoot = true,
        )
        val command = suCommand(launch(RuntimeKind.Chroot, profile))
        // Read-only binds become -M, writable ones -m; resolv.conf joins them.
        assertTrue(command.contains("-M BIND:/data/media /media"))
        assertTrue(command.contains("-m BIND:/sdcard /sdcard"))
        assertTrue(command.contains("-m BIND:$filesDir/envs/debian/resolv.conf /etc/resolv.conf"))
        assertTrue(command.split(" ").contains("-R"))
    }

    @Test
    fun chrootHostnameIsDroppedWithoutIsolation() {
        val profile = RuntimeProfile(
            "p-hostname", RuntimeKind.Chroot, "named",
            isolate = false, hostname = "build-box",
        )
        val command = suCommand(launch(RuntimeKind.Chroot, profile))
        assertFalse(command.split(" ").contains("-t"))
        assertFalse(command.contains("build-box"))
    }

    // endregion

    // region resolv.conf content

    @Test
    fun dnsContentFollowsTheProfile() {
        val withDns = RuntimeProfile(
            "p-dns", RuntimeKind.PRoot, null, dns = listOf("1.1.1.1", "8.8.8.8"),
        )
        assertEquals(
            "nameserver 1.1.1.1\nnameserver 8.8.8.8\n",
            sessionDnsContent(withDns),
        )
        // No DNS servers: the rootfs keeps the resolv.conf its setup wrote.
        assertNull(sessionDnsContent(profile(RuntimeKind.PRoot)))
        assertEquals(
            "$filesDir/envs/debian/resolv.conf",
            ChrootLaunch.resolvConfPath(rootfs),
        )
    }

    @Test
    fun dnsContentRejectsBadServers() {
        val profile = RuntimeProfile("p-baddns", RuntimeKind.PRoot, null, dns = listOf("1.1.1.1 evil"))
        assertThrows(IllegalArgumentException::class.java) { sessionDnsContent(profile) }
    }

    // endregion

    // region paths with spaces and quotes

    @Test
    fun prootPathsWithSpacesAndQuotesStayVerbatim() {
        val spec = launch(
            RuntimeKind.PRoot,
            rootfsDir = "/data/my envs/de'bian/rootfs",
            homeDir = "/home/dev dir",
        )
        val args = spec.arguments
        // execve passes arguments through: no quoting inside the spec.
        assertEquals("/data/my envs/de'bian/rootfs", args[args.indexOf("-r") + 1])
        assertEquals("/home/dev dir", args[args.indexOf("-w") + 1])
    }

    @Test
    fun chrootNgPathsWithSpacesAndQuotesStayVerbatim() {
        val spec = launch(
            RuntimeKind.ChrootNg,
            rootfsDir = "/data/my envs/de'bian/rootfs",
            homeDir = "/home/dev dir",
        )
        val args = spec.arguments
        val wIndex = args.indexOf("-w")
        assertEquals("/home/dev dir", args[wIndex + 1])
        assertEquals("/data/my envs/de'bian/rootfs", args[wIndex + 2])
    }

    @Test
    fun chrootQuotesSpacesAndQuotesInsideTheSuCommand() {
        val spec = launch(
            RuntimeKind.Chroot,
            rootfsDir = "/data/my envs/de'bian/rootfs",
            homeDir = "/home/dev dir",
        )
        val command = suCommand(spec)
        assertTrue(command.contains("'/data/my envs/de'\\''bian/rootfs'"))
        assertTrue(command.contains("-W '/home/dev dir'"))
    }

    // endregion

    // region guards

    @Test
    fun rootfsRuntimesRequireTheirOwnProfile() {
        assertThrows(IllegalArgumentException::class.java) {
            launch(RuntimeKind.PRoot, profile = null)
        }
        assertThrows(IllegalArgumentException::class.java) {
            launch(RuntimeKind.ChrootNg, profile(RuntimeKind.PRoot))
        }
        assertThrows(IllegalArgumentException::class.java) {
            launch(RuntimeKind.Chroot, profile(RuntimeKind.ChrootNg))
        }
    }

    @Test
    fun avfHasNoSessionLaunch() {
        assertThrows(IllegalStateException::class.java) {
            launch(RuntimeKind.Avf, profile = null)
        }
    }

    @Test
    fun guestPathsMustBeAbsolute() {
        assertThrows(IllegalArgumentException::class.java) {
            launch(RuntimeKind.PRoot, homeDir = "relative/home")
        }
        assertThrows(IllegalArgumentException::class.java) {
            launch(RuntimeKind.PRoot, shell = "bin/bash")
        }
        assertThrows(IllegalArgumentException::class.java) {
            launch(RuntimeKind.PRoot, rootfsDir = "relative/rootfs")
        }
    }

    // endregion

    // region Arch keyring init

    private fun archRootfs(): File =
        temporaryFolder.newFolder("arch-rootfs").apply { mkdirs() }

    private fun keyringMarker(rootfsDir: File): File =
        File(rootfsDir, "var/lib/pacman/keyring-init")

    @Test
    fun archFirstLaunchWrapsTheShellInKeyringInit() {
        val rootfsDir = archRootfs()
        val spec = launch(
            RuntimeKind.PRoot,
            rootfsDir = rootfsDir.path,
            distribution = Distribution.Arch,
        )
        val args = spec.arguments
        // /bin/sh -c '<init>; exec <shell> -l' closes the command line.
        assertEquals("/bin/sh", args[args.size - 3])
        assertEquals("-c", args[args.size - 2])
        val command = args.last()
        assertTrue(command.contains("pacman-key --init"))
        assertTrue(command.contains("pacman-key --populate"))
        assertTrue(command.contains("keyring-init"))
        assertTrue(command.endsWith("exec $bash -l"))
        // The marker only exists inside the guest; the host file stays absent.
        assertFalse(keyringMarker(rootfsDir).exists())
    }

    @Test
    fun archLaunchIsPlainShellOnceKeyringInitialized() {
        val rootfsDir = archRootfs()
        keyringMarker(rootfsDir).apply { parentFile?.mkdirs() }.writeText("")
        val args = launch(
            RuntimeKind.PRoot,
            rootfsDir = rootfsDir.path,
            distribution = Distribution.Arch,
        ).arguments
        assertEquals(bash, args[args.size - 2])
        assertEquals("-l", args.last())
    }

    @Test
    fun nonArchLaunchNeverWrapsTheShell() {
        val rootfsDir = temporaryFolder.newFolder("debian-rootfs")
        val args = launch(
            RuntimeKind.PRoot,
            rootfsDir = rootfsDir.path,
            distribution = Distribution.Debian,
        ).arguments
        assertEquals(bash, args[args.size - 2])
        assertEquals("-l", args.last())
    }

    @Test
    fun archChrootLaunchWrapsTheShellInKeyringInit() {
        val rootfsDir = archRootfs()
        val command = launch(
            RuntimeKind.Chroot,
            rootfsDir = rootfsDir.path,
            distribution = Distribution.Arch,
        ).let(::suCommand)
        assertTrue(command.contains("pacman-key --init"))
        assertTrue(command.contains("/bin/sh"))
    }

    // endregion

    // region link2symlink dir

    private fun specFilesDir(): File {
        val dir = temporaryFolder.newFolder("files")
        File(dir, "environments/7/rootfs/bin").mkdirs()
        File(dir, "environments/7/rootfs/bin/bash").writeText("")
        return dir
    }

    private fun specPaths(dir: File) = RuntimePaths(
        nativeLibraryDir = nld,
        filesDir = dir.path,
        prootTempDir = "${dir.path}/tmp",
        chrootNgTempDir = "${dir.path}/cng-tmp",
        suPath = null,
        environment = mapOf("PATH" to "/system/bin:/system/xbin"),
        termuxApp = TEST_TERMUX_APP,
    )

    @Test
    fun prootLaunchGetsALink2SymlinkDirInsideTheRootfs() {
        val dir = specFilesDir()
        val spec = environmentLaunchSpec(
            dir, specPaths(dir),
            environment(RuntimeKind.PRoot), profile(RuntimeKind.PRoot),
        )!!
        val l2s = File(dir, "environments/7/rootfs/.l2s")
        assertTrue(l2s.isDirectory)
        assertEquals(l2s.canonicalPath, spec.environment["PROOT_L2S_DIR"])
    }

    @Test
    fun prootLaunchSkipsALink2SymlinkSymlink() {
        val dir = specFilesDir()
        val outside = temporaryFolder.newFolder("outside")
        Files.createSymbolicLink(
            File(dir, "environments/7/rootfs/.l2s").toPath(), outside.toPath(),
        )
        val spec = environmentLaunchSpec(
            dir, specPaths(dir),
            environment(RuntimeKind.PRoot), profile(RuntimeKind.PRoot),
        )!!
        assertFalse(spec.environment.containsKey("PROOT_L2S_DIR"))
        // The link itself is untouched and nothing was created inside the target.
        assertTrue(Files.isSymbolicLink(File(dir, "environments/7/rootfs/.l2s").toPath()))
        assertEquals(0, outside.list()?.size ?: 0)
    }

    @Test
    fun chrootNgLaunchHasNoLink2SymlinkDir() {
        val dir = specFilesDir()
        val spec = environmentLaunchSpec(
            dir, specPaths(dir),
            environment(RuntimeKind.ChrootNg), profile(RuntimeKind.ChrootNg),
        )!!
        assertFalse(spec.environment.containsKey("PROOT_L2S_DIR"))
        assertFalse(File(dir, "environments/7/rootfs/.l2s").exists())
    }

    @Test
    fun missingRootfsGetsNoLink2SymlinkDir() {
        val dir = temporaryFolder.newFolder("files")
        val spec = environmentLaunchSpec(
            dir, specPaths(dir),
            environment(RuntimeKind.PRoot), profile(RuntimeKind.PRoot),
        )!!
        assertFalse(spec.environment.containsKey("PROOT_L2S_DIR"))
        // The spec is still produced for a missing rootfs, but no directory is created for it.
        assertFalse(File(dir, "environments/7/rootfs").exists())
    }

    // endregion

    // region Alpine login shell

    private fun executable(file: File): File = file.apply {
        parentFile?.mkdirs()
        writeText("#!/bin/sh\n")
        Files.setPosixFilePermissions(toPath(), PosixFilePermissions.fromString("rwxr-xr-x"))
    }

    @Test
    fun alpinePasswdShellReachesProgramArgsAndShellEnv() {
        assumeTrue(
            "executable bits need a POSIX filesystem",
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
        )
        val dir = specFilesDir()
        val rootfsDir = File(dir, "environments/7/rootfs")
        // Stock Alpine: /bin/sh is a busybox symlink and the passwd shell the
        // user picked sits in a link2symlink group, the shape apk's hard links
        // leave under PRoot and the unpacker writes for archive hard links.
        executable(File(rootfsDir, "bin/busybox"))
        Files.createSymbolicLink(
            File(rootfsDir, "bin/sh").toPath(), File("busybox").toPath(),
        )
        val l2s = File(rootfsDir, ".l2s").apply { mkdirs() }
        executable(File(l2s, ".l2s.zsh0001.0002"))
        val canonicalL2s = l2s.canonicalFile.toPath()
        Files.createSymbolicLink(
            File(l2s, ".l2s.zsh0001").toPath(), canonicalL2s.resolve(".l2s.zsh0001.0002"),
        )
        File(rootfsDir, "usr/bin").mkdirs()
        Files.createSymbolicLink(
            File(rootfsDir, "usr/bin/zsh").toPath(), canonicalL2s.resolve(".l2s.zsh0001"),
        )
        File(rootfsDir, "etc").mkdirs()
        File(rootfsDir, "etc/passwd").writeText("root:x:0:0:root:/root:/usr/bin/zsh\n")

        val spec = environmentLaunchSpec(
            dir, specPaths(dir),
            environment(RuntimeKind.PRoot, Distribution.Alpine), profile(RuntimeKind.PRoot),
        )!!

        // The passwd shell — not the bash-then-sh probe — becomes the program,
        // its -l argument and the SHELL environment variable.
        val args = spec.arguments
        assertEquals("/usr/bin/zsh", args[args.size - 2])
        assertEquals("-l", args.last())
        assertEquals("/usr/bin/zsh", envMap(args)["SHELL"])
    }

    // endregion

    // region plugin helper library

    @Test
    fun pluginRuntimeLaunchBindsTheHelperLibrary() {
        val dir = specFilesDir()
        val spec = environmentLaunchSpec(
            dir, specPaths(dir),
            environment(RuntimeKind.Plugin), null,
        )!!
        val args = spec.arguments
        assertTrue(bindSpecs(args).contains("${dir.path}/zerotermux/lib:/opt/zerotermux/lib"))
        assertEquals("/opt/zerotermux/lib/zt.sh", envMap(args)["ZT_PLUGIN_LIB"])
        // PRoot underneath: no mountpoint is created inside the rootfs.
        assertFalse(File(dir, "environments/7/rootfs/opt").exists())
    }

    // endregion

    // region helper library mountpoint

    private fun specPathsWithSu(dir: File) = specPaths(dir).copy(suPath = "/system/bin/su")

    private fun libDir(dir: File) = File(dir, "environments/7/rootfs/opt/zerotermux/lib")

    @Test
    fun prootLaunchDoesNotCreateTheHelperLibraryDir() {
        val dir = specFilesDir()
        val spec = environmentLaunchSpec(
            dir, specPaths(dir),
            environment(RuntimeKind.PRoot), profile(RuntimeKind.PRoot),
        )!!
        assertTrue(bindSpecs(spec.arguments).contains("${dir.path}/zerotermux/lib:/opt/zerotermux/lib"))
        assertFalse(libDir(dir).exists())
    }

    @Test
    fun chrootNgLaunchDoesNotCreateTheHelperLibraryDir() {
        val dir = specFilesDir()
        val spec = environmentLaunchSpec(
            dir, specPaths(dir),
            environment(RuntimeKind.ChrootNg), profile(RuntimeKind.ChrootNg),
        )!!
        assertTrue(bindSpecs(spec.arguments).contains("${dir.path}/zerotermux/lib:/opt/zerotermux/lib:ro"))
        assertFalse(libDir(dir).exists())
    }

    @Test
    fun chrootLaunchDoesNotCreateTheHelperLibraryDir() {
        val dir = specFilesDir()
        val spec = environmentLaunchSpec(
            dir, specPathsWithSu(dir),
            environment(RuntimeKind.Chroot), profile(RuntimeKind.Chroot),
        )!!
        // ruri builds the mountpoint itself as root when it mounts the bind.
        assertTrue(suCommand(spec).contains("-M BIND:${dir.path}/zerotermux/lib /opt/zerotermux/lib"))
        assertFalse(libDir(dir).exists())
    }

    @Test
    fun chrootLaunchDoesNotWriteIntoAnUnwritableRootfs() {
        val dir = specFilesDir()
        val rootfsDir = File(dir, "environments/7/rootfs")
        // The ownership restore leaves the whole rootfs root-owned: the app cannot create
        // inside it, which is what crashed the launch when the spec build made the dir.
        assertTrue(rootfsDir.setWritable(false))
        try {
            val spec = environmentLaunchSpec(
                dir, specPathsWithSu(dir),
                environment(RuntimeKind.Chroot), profile(RuntimeKind.Chroot),
            )
            assertTrue(suCommand(spec!!).contains("libruri.so"))
        } finally {
            rootfsDir.setWritable(true)
        }
    }

    // endregion

    // region shared storage permission gate

    @Test
    fun sharedStorageHostPathDetectionMatchesAllPrefixesWithoutSiblingFalsePositives() {
        assertTrue(isSharedStoragePath("/sdcard"))
        assertTrue(isSharedStoragePath("/sdcard/"))
        assertTrue(isSharedStoragePath("/sdcard/Projects"))
        assertTrue(isSharedStoragePath("/storage/emulated/0/Download"))
        assertTrue(isSharedStoragePath("/storage/self/primary"))
        assertTrue(isSharedStoragePath("/mnt/sdcard/Music"))
        assertFalse(isSharedStoragePath("/sdcard/../data/local/tmp"))
        assertFalse(isSharedStoragePath("/sdcard2/other"))
        assertFalse(isSharedStoragePath("/mnt/backup"))
    }

    @Test
    fun prootAndChrootNgGateSharedStorageAndExtraBindsByPermissionAndProfile() {
        val mixedBinds = listOf(
            DirectoryBind("/sdcard/Projects", "/root/projects"),
            DirectoryBind("/storage/emulated/0/DCIM", "/root/dcim"),
            DirectoryBind("/storage/self/primary/Docs", "/root/docs"),
            DirectoryBind("/mnt/backup", "/mnt/backup", readOnly = true),
        )
        for (runtime in listOf(RuntimeKind.PRoot, RuntimeKind.ChrootNg)) {
            for (sharedStorageOn in listOf(true, false)) {
                for (readable in listOf(true, false)) {
                    val p = RuntimeProfile(
                        id = "gate-$runtime-$sharedStorageOn-$readable",
                        runtime = runtime,
                        name = "gate",
                        sharedStorage = sharedStorageOn,
                        binds = mixedBinds,
                    )
                    val spec = launch(runtime, profile = p, sharedStorageReadable = readable)
                    val binds = bindSpecs(spec.arguments)
                    val expectShared = sharedStorageOn && readable
                    assertEquals(
                        "runtime=$runtime sharedStorage=$sharedStorageOn readable=$readable",
                        expectShared,
                        binds.contains("/sdcard:/sdcard"),
                    )
                    assertEquals(readable, binds.any { it.startsWith("/sdcard/Projects:/root/projects") })
                    assertEquals(readable, binds.any { it.startsWith("/storage/emulated/0/DCIM:/root/dcim") })
                    assertEquals(readable, binds.any { it.startsWith("/storage/self/primary/Docs:/root/docs") })
                    // Non-shared-storage extra bind always stays regardless of permission.
                    val expectedNonShared = if (runtime == RuntimeKind.ChrootNg) "/mnt/backup:/mnt/backup:ro" else "/mnt/backup:/mnt/backup"
                    assertTrue(binds.contains(expectedNonShared))
                }
            }
        }
    }

    @Test
    fun chrootIgnoresSharedStoragePermissionFlag() {
        val mixedBinds = listOf(
            DirectoryBind("/sdcard/Projects", "/root/projects"),
            DirectoryBind("/mnt/backup", "/mnt/backup", readOnly = true),
        )
        for (sharedStorageOn in listOf(true, false)) {
            for (readable in listOf(true, false)) {
                val p = RuntimeProfile(
                    id = "gate-chroot-$sharedStorageOn-$readable",
                    runtime = RuntimeKind.Chroot,
                    name = "gate",
                    sharedStorage = sharedStorageOn,
                    binds = mixedBinds,
                )
                val spec = launch(RuntimeKind.Chroot, profile = p, sharedStorageReadable = readable)
                val cmd = suCommand(spec)
                assertEquals(sharedStorageOn, cmd.contains("BIND:/sdcard /sdcard"))
                assertTrue(cmd.contains("BIND:/sdcard/Projects /root/projects"))
                assertTrue(cmd.contains("BIND:/mnt/backup /mnt/backup"))
            }
        }
    }

    @Test
    fun pluginScriptLaunchOnProotAndChrootNgHonorsSharedStorageGate() {
        val dir = specFilesDir()
        val plugin = PluginScriptLaunch.PluginFiles(
            id = "sample",
            dir = "$filesDir/plugins/sample/1",
            dataDir = "$filesDir/plugin-data/sample",
        )
        val mixedBinds = listOf(
            DirectoryBind("/sdcard/Projects", "/root/projects"),
            DirectoryBind("/mnt/backup", "/mnt/backup"),
        )
        for (runtime in listOf(RuntimeKind.PRoot, RuntimeKind.ChrootNg)) {
            val profile = RuntimeProfile(
                id = "plugin-gate-$runtime",
                runtime = runtime,
                name = "gate",
                sharedStorage = true,
                binds = mixedBinds,
            )
            val baseDenied = environmentLaunchSpec(
                dir, specPaths(dir),
                environment(runtime), profile,
                sharedStorageReadable = false,
            )!!
            val scriptSpec = when (runtime) {
                RuntimeKind.PRoot -> PluginScriptLaunch.rootfsProot(baseDenied, plugin, "run.sh")
                RuntimeKind.ChrootNg -> PluginScriptLaunch.rootfsChrootNg(baseDenied, plugin, "run.sh")
                else -> error("unexpected")
            }
            val binds = bindSpecs(scriptSpec.arguments)
            assertFalse(binds.contains("/sdcard:/sdcard"))
            assertFalse(binds.any { it.startsWith("/sdcard/Projects:") })
            assertTrue(binds.contains("/mnt/backup:/mnt/backup"))
        }
    }

    // endregion

    // region session.open@1 starts

    @Test
    fun aChangedStartRunsItsCommandDirectoryAndVariablesInPRoot() {
        val start = SessionStart(listOf("/bin/sh", "-c", "exec tmux"), "/srv/app", mapOf("HOME" to home, "WORKSPACE" to "/srv/app"))
        val args = sessionLaunch(
            environment(RuntimeKind.PRoot), profile(RuntimeKind.PRoot), paths(), rootfs, home, bash, start = start,
        ).arguments
        assertEquals(listOf("/bin/sh", "-c", "exec tmux"), args.takeLast(3))
        assertEquals("/srv/app", args[args.indexOf("-w") + 1])
        assertTrue("WORKSPACE=/srv/app" in args)
    }

    @Test
    fun anUnchangedStartIsTheUsualLaunch() {
        val usual = launch(RuntimeKind.ChrootNg)
        val start = SessionStart(listOf(bash, "-l"), null, mapOf("HOME" to home, "SHELL" to bash) + dev.zerotermux.runtime.data.ZtLib.env(termux = false))
        val same = sessionLaunch(
            environment(RuntimeKind.ChrootNg), profile(RuntimeKind.ChrootNg), paths(), rootfs, home, bash, start = start,
        )
        assertEquals(usual, same)
    }

    @Test
    fun aChangedStartMovesTheTermuxWorkingDirectory() {
        val shell = "$TERMUX_PREFIX/bin/bash"
        val start = SessionStart(listOf(shell), "/data/data/com.termux/files/home/project", mapOf("SHELL" to shell))
        val args = sessionLaunch(
            environment(RuntimeKind.Termux), null, paths(), "", "/", shell, start = start,
        ).arguments
        assertEquals("/data/data/com.termux/files/home/project", args[args.indexOf("-w") + 1])
        assertEquals(shell, args.last())
    }

    @Test
    fun theTermuxSessionStartsInTheHomeWithoutAProperty() {
        val shell = "$TERMUX_PREFIX/bin/bash"
        val args = sessionLaunch(environment(RuntimeKind.Termux), null, paths(), "", "/", shell).arguments
        assertEquals("/data/data/com.termux/files/home", args[args.indexOf("-w") + 1])
    }

    @Test
    fun defaultWorkingDirectoryDecidesWhereANewTermuxSessionStarts() {
        val shell = "$TERMUX_PREFIX/bin/bash"
        val files = temporaryFolder.newFolder("files")
        File(files, "environments/7/files/home/work").mkdirs()
        File(files, "environments/7/files/home/.termux").mkdirs()
        val properties = File(files, "environments/7/files/home/.termux/termux.properties")
        val onDisk = paths().copy(filesDir = files.path)
        fun workDir(): String {
            val args = sessionLaunch(environment(RuntimeKind.Termux), null, onDisk, "", "/", shell).arguments
            return args[args.indexOf("-w") + 1]
        }
        properties.writeText("default-working-directory=/data/data/com.termux/files/home/work\n")
        assertEquals("/data/data/com.termux/files/home/work", workDir())
        // A path that is not a directory is ignored, and the property is read again on every start.
        properties.writeText("default-working-directory=/data/data/com.termux/files/home/missing\n")
        assertEquals("/data/data/com.termux/files/home", workDir())
        properties.writeText("default-working-directory=/data/data/com.termux/files/home/work\n")
        assertEquals("/data/data/com.termux/files/home/work", workDir())
    }

    @Test
    fun aLinkChosenWorkingDirectoryBeatsTheProperty() {
        val shell = "$TERMUX_PREFIX/bin/bash"
        val files = temporaryFolder.newFolder("files2")
        File(files, "environments/7/files/home/work").mkdirs()
        File(files, "environments/7/files/home/.termux").mkdirs()
        File(files, "environments/7/files/home/.termux/termux.properties")
            .writeText("default-working-directory=/data/data/com.termux/files/home/work\n")
        val start = SessionStart(listOf(shell), "/data/data/com.termux/files/home/other", mapOf("SHELL" to shell))
        val args = sessionLaunch(
            environment(RuntimeKind.Termux), null, paths().copy(filesDir = files.path), "", "/", shell, start = start,
        ).arguments
        assertEquals("/data/data/com.termux/files/home/other", args[args.indexOf("-w") + 1])
    }

    @Test
    fun startsTheHostCannotLaunchSayWhy() {
        assertNull(SessionStart(listOf("/bin/sh"), "/root", mapOf("A" to "b")).problem())
        assertTrue(SessionStart(emptyList(), null, emptyMap()).problem() != null)
        assertTrue(SessionStart(listOf(" "), null, emptyMap()).problem() != null)
        assertTrue(SessionStart(listOf("/bin/sh"), "relative", emptyMap()).problem() != null)
        assertTrue(SessionStart(listOf("/bin/sh"), null, mapOf("A=B" to "c")).problem() != null)
        assertTrue(SessionStart(listOf("/bin/sh"), null, mapOf("" to "c")).problem() != null)
        assertTrue(SessionStart(listOf("/bin/sh"), null, mapOf("A" to "c\u0000")).problem() != null)
    }

    // endregion
}
