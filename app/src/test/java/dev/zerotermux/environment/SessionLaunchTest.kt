package dev.zerotermux.environment

import dev.zerotermux.environment.data.environmentLaunchSpec
import dev.zerotermux.environment.data.sessionDnsContent
import dev.zerotermux.environment.data.sessionLaunch
import dev.zerotermux.runtime.LaunchSpec
import dev.zerotermux.runtime.RuntimePaths
import dev.zerotermux.runtime.TERMUX_PREFIX
import dev.zerotermux.runtime.data.ChrootLaunch
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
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
    )

    private fun environment(runtime: RuntimeKind, distribution: Distribution? = null) =
        LinuxEnvironment(
            id = 7,
            distribution = distribution
                ?: if (runtime == RuntimeKind.Termux) Distribution.Termux else Distribution.Debian,
            runtime = runtime,
            storage = "1 GB",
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
    ) = sessionLaunch(
        environment(runtime, distribution), profile, paths(), rootfsDir, homeDir, shell,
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
        // The environment's own directory is bound onto the fixed com.termux paths.
        assertTrue(binds.contains("$filesDir/environments/7/usr:/data/data/com.termux/files/usr"))
        assertTrue(binds.contains("$filesDir/environments/7/home:/data/data/com.termux/files/home"))
        assertTrue(binds.contains("$filesDir/environments/7/tcache:/data/data/com.termux/cache"))
        // The probed shell becomes a login shell.
        assertEquals(termuxShell, args[args.size - 2])
        assertEquals("-l", args.last())
        // Termux's home is the bound prefix home; the caller's homeDir does not apply.
        val env = envMap(args)
        assertEquals("/data/data/com.termux/files/home", env["HOME"])
        assertEquals(termuxShell, env["SHELL"])
        // The helper library binds inside the prefix and names itself for scripts.
        assertTrue(binds.contains("$filesDir/zerotermux/lib:$TERMUX_PREFIX/opt/zerotermux/lib"))
        assertEquals("$TERMUX_PREFIX/opt/zerotermux/lib/zt.sh", env["ZT_PLUGIN_LIB"])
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

    private fun specPathsWithSu(dir: File) = RuntimePaths(
        nativeLibraryDir = nld,
        filesDir = dir.path,
        prootTempDir = "${dir.path}/tmp",
        chrootNgTempDir = "${dir.path}/cng-tmp",
        suPath = "/system/bin/su",
    )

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
        assertTrue(spec.arguments[1].contains("-M BIND:${dir.path}/zerotermux/lib /opt/zerotermux/lib"))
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
            assertTrue(spec!!.arguments[1].contains("libruri.so"))
        } finally {
            rootfsDir.setWritable(true)
        }
    }

    // endregion
}
