package dev.zerotermux.runtime

import dev.zerotermux.runtime.data.BUILTIN_SU_PASSTHROUGH_PATHS
import dev.zerotermux.runtime.data.ChrootNgLaunch
import dev.zerotermux.runtime.data.FakeProcFiles
import dev.zerotermux.runtime.data.ProotLaunch
import dev.zerotermux.runtime.data.TermuxSu
import dev.zerotermux.runtime.data.suPassthroughPaths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

class RuntimeLaunchTest {

    private val nld = "/data/app/~~abc==/dev.zerotermux-xyz==/lib/arm64"
    private val filesDir = "/data/user/0/dev.zerotermux/files"
    private val rootfs = "/data/user/0/dev.zerotermux/files/envs/debian/rootfs"
    private val termuxDir = "$filesDir/environments/7"

    private fun paths() = RuntimePaths(
        nativeLibraryDir = nld,
        filesDir = filesDir,
        prootTempDir = "$filesDir/tmp",
        chrootNgTempDir = "$filesDir/cng-tmp",
        suPath = "/system/bin/su",
        environment = mapOf("PATH" to "/system/bin:/system/xbin"),
        termuxApp = TEST_TERMUX_APP,
    )

    /** The "spec" argument of every -b/--bind option, in order. */
    private fun bindSpecs(args: List<String>): List<String> =
        args.windowed(2).filter { it[0] == "-b" }.map { it[1] }

    /** The "VAR=VAL" payload of every -E option, in order. */
    private fun envSpecs(args: List<String>): List<String> =
        args.windowed(2).filter { it[0] == "-E" }.map { it[1] }

    private fun envMap(specs: List<String>): Map<String, String> =
        specs.associate { it.substringBefore('=') to it.substringAfter('=') }

    // region termuxLaunch

    @Test
    fun termuxLaunchBindsTheTermuxPrefix() {
        val spec = ProotLaunch.termuxLaunch(
            paths(), termuxDir, "/data/data/com.termux/files/usr/bin/bash", listOf("-c", "uname -a"),
        )
        assertEquals("$nld/libproot.so", spec.executable)
        assertEquals(filesDir, spec.workingDirectory)
        assertEquals(
            listOf(
                "--kill-on-exit",
                "-b", "$termuxDir/tcache:/data/data/com.termux/cache",
                "-b", "$termuxDir/files:/data/data/com.termux/files",
                "-w", "/data/data/com.termux/files/home",
                "/data/data/com.termux/files/usr/bin/env", "-i",
            ),
            spec.arguments.take(9),
        )
    }

    @Test
    fun termuxLaunchReportsEveryBindItPassedToPRoot() {
        val extra = ChrootBind("$filesDir/zt-lib", "/data/data/com.termux/files/home/.zt", readOnly = true)
        val spec = ProotLaunch.termuxLaunch(
            paths(), termuxDir, "/bin/sh", emptyList(), binds = listOf(extra),
        )
        assertEquals(
            listOf(
                ChrootBind("$termuxDir/usr", "/data/data/com.termux/files/usr"),
                ChrootBind("$termuxDir/home", "/data/data/com.termux/files/home"),
                ChrootBind("$termuxDir/tcache", "/data/data/com.termux/cache"),
                extra,
            ),
            spec.directoryBinds,
        )
        // The table and the -b arguments are the same list, so a mapped path is one PRoot can see.
        assertEquals(
            spec.directoryBinds.map { "${it.hostPath}:${it.guestPath}" },
            bindSpecs(spec.arguments),
        )
    }

    @Test
    fun termuxLaunchSetsTheTermuxEnvironment() {
        val spec = ProotLaunch.termuxLaunch(paths(), termuxDir, "/data/data/com.termux/files/usr/bin/true", emptyList())
        val envIndex = spec.arguments.indexOf("-i")
        val envPairs = spec.arguments.subList(envIndex + 1, spec.arguments.size - 1)
        assertEquals(
            mapOf(
                "HOME" to "/data/data/com.termux/files/home",
                "PREFIX" to "/data/data/com.termux/files/usr",
                "TMPDIR" to "/data/data/com.termux/files/usr/tmp",
                "PATH" to "/data/data/com.termux/files/usr/bin",
                "LANG" to "en_US.UTF-8",
                "TERM" to "xterm-256color",
                "ANDROID_ROOT" to "/system",
                "ANDROID_DATA" to "/data",
            ),
            envMap(envPairs),
        )
        // The guest command follows the environment.
        assertEquals("/data/data/com.termux/files/usr/bin/true", spec.arguments.last())
    }

    @Test
    fun termuxLaunchExtraEnvOverridesAndAdds() {
        val spec = ProotLaunch.termuxLaunch(
            paths(), termuxDir, "/data/data/com.termux/files/usr/bin/true", emptyList(),
            mapOf("TERM" to "xterm", "LC_ALL" to "C.UTF-8"),
        )
        val envIndex = spec.arguments.indexOf("-i")
        val env = envMap(spec.arguments.subList(envIndex + 1, spec.arguments.size - 1))
        assertEquals("xterm", env["TERM"])
        assertEquals("C.UTF-8", env["LC_ALL"])
        assertEquals(9, env.size)
    }

    @Test
    fun termuxLaunchEnvironmentCarriesEngineVariablesAndSuPassthrough() {
        val spec = ProotLaunch.termuxLaunch(
            paths(), termuxDir, "/data/data/com.termux/files/usr/bin/true", emptyList(), suPath = null,
        )
        assertEquals(
            mapOf(
                "LD_LIBRARY_PATH" to nld,
                "PROOT_LOADER" to "$nld/libproot_loader.so",
                "PROOT_TMP_DIR" to "$filesDir/tmp",
                "PROOT_PASSTHROUGH_EXEC" to BUILTIN_SU_PASSTHROUGH_PATHS.joinToString(":"),
            ),
            spec.environment,
        )
    }

    @Test
    fun suPassthroughAppendsResolvedSuOutsideTheBuiltInList() {
        assertEquals(BUILTIN_SU_PASSTHROUGH_PATHS + "/custom/su", suPassthroughPaths("/custom/su"))
        val spec = ProotLaunch.termuxLaunch(
            paths(), termuxDir, "/data/data/com.termux/files/usr/bin/true", emptyList(), suPath = "/custom/su",
        )
        assertEquals(
            (BUILTIN_SU_PASSTHROUGH_PATHS + "/custom/su").joinToString(":"),
            spec.environment["PROOT_PASSTHROUGH_EXEC"],
        )
    }

    @Test
    fun suPassthroughDoesNotRepeatResolvedSuAlreadyInTheBuiltInList() {
        assertEquals(BUILTIN_SU_PASSTHROUGH_PATHS, suPassthroughPaths("/system/bin/su"))
    }

    @Test
    fun suPassthroughIsTheBuiltInListWithoutResolvedSu() {
        assertEquals(BUILTIN_SU_PASSTHROUGH_PATHS, suPassthroughPaths(null))
    }

    @Test
    fun suPassthroughDropsInvalidResolvedSu() {
        for (bad in listOf("relative/su", "/", "/bad path/su", "/a:b/su", "/tab\tsu", "/line\nsu")) {
            assertEquals(bad, BUILTIN_SU_PASSTHROUGH_PATHS, suPassthroughPaths(bad))
        }
    }

    // endregion

    // region TermuxSu

    @Test
    fun termuxSuNamesTheHostScriptsToPRootAndBindsNothingInTheGuest() {
        val env = TermuxSu.launcherEnv(File(filesDir), nld, File(termuxDir), magiskSu = false)
        assertEquals(
            mapOf(
                "PROOT_SU_LAUNCHER_SHELL" to "/system/bin/sh",
                "PROOT_SU_LAUNCHER" to "$filesDir/zerotermux/bin/termux-su.sh",
                "PROOT_SU_ENV_DIR" to termuxDir,
                "PROOT_SU_ROOT_PROGRAM" to "$nld/libztroot.so",
            ),
            env,
        )
    }

    @Test
    fun termuxSuAsksMagiskSuForAPseudoTerminalOnly() {
        val magisk = TermuxSu.launcherEnv(File(filesDir), nld, File(termuxDir), magiskSu = true)
        assertEquals("-i", magisk["PROOT_SU_PTY"])
        val other = TermuxSu.launcherEnv(File(filesDir), nld, File(termuxDir), magiskSu = false)
        assertFalse(other.containsKey("PROOT_SU_PTY"))
    }

    @Test
    fun termuxLaunchGivesPRootTheLauncherVariablesAndNoneToTheGuest() {
        val su = TermuxSu.launcherEnv(File(filesDir), nld, File(termuxDir), magiskSu = true)
        val spec = ProotLaunch.termuxLaunch(
            paths(), termuxDir, "/data/data/com.termux/files/usr/bin/true", emptyList(),
            suPath = null, suLauncher = su,
        )
        assertEquals(su, spec.environment.filterKeys { it.startsWith("PROOT_SU_") })
        assertFalse(spec.arguments.any { it.startsWith("PROOT_SU_") })
    }

    @Test
    fun termuxLaunchWithoutALauncherLeavesSuToPassThroughAlone() {
        val spec = ProotLaunch.termuxLaunch(
            paths(), termuxDir, "/data/data/com.termux/files/usr/bin/true", emptyList(), suPath = null,
        )
        assertTrue(spec.environment.keys.none { it.startsWith("PROOT_SU_") })
    }

    @Test
    fun rootfsLaunchNeverGetsTheLauncher() {
        val spec = ProotLaunch.rootfsLaunch(paths(), rootfs, "/bin/sh", emptyList(), fakeRoot = true)
        assertTrue(spec.environment.keys.none { it.startsWith("PROOT_SU_") || it == "PROOT_PASSTHROUGH_EXEC" })
    }

    @Test
    fun termuxSuLauncherWritesTheMarkerTheBackendChecks() {
        val program = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, "src/main/cpp/ztroot/cmd_nsexec.c") }
            .first { it.isFile }
        assertTrue(program.readText().contains("\"${TermuxSu.ROOT_USED_NAME}\""))
    }

    // endregion

    // region ProotLaunch.rootfsLaunch

    @Test
    fun prootRootfsLaunchFakeRoot() {
        val spec = ProotLaunch.rootfsLaunch(
            paths(), rootfs, "/bin/bash", listOf("-l"), fakeRoot = true,
        )
        assertEquals("$nld/libproot.so", spec.executable)
        assertEquals(filesDir, spec.workingDirectory)
        val args = spec.arguments

        assertEquals("--kill-on-exit", args[0])
        assertTrue(args.contains("--link2symlink"))
        assertTrue(args.contains("--sysvipc"))
        assertTrue(args.contains("-L"))
        assertTrue(args.contains("-0"))
        assertEquals(
            "--kernel-release=\\Linux\\localhost\\6.17.0-zerotermux" +
                "\\#1 SMP PREEMPT_DYNAMIC Fri, 10 Oct 2026 00:00:00 +0000\\aarch64\\localdomain\\-1\\",
            args.first { it.startsWith("--kernel-release=") },
        )

        // Options come before the guest command; -r precedes the binds, -w the env.
        assertTrue(args.indexOf("-0") < args.indexOf("-r"))
        assertEquals(rootfs, args[args.indexOf("-r") + 1])
        assertTrue(args.indexOf("-r") < args.indexOf("-w"))
        assertEquals("/root", args[args.indexOf("-w") + 1])

        val binds = bindSpecs(args)
        assertEquals(
            listOf(
                "/dev", "/proc", "/sys",
                "/dev/urandom:/dev/random",
                "/proc/self/fd:/dev/fd",
                "/proc/self/fd/0:/dev/stdin",
                "/proc/self/fd/1:/dev/stdout",
                "/proc/self/fd/2:/dev/stderr",
                "$rootfs/tmp:/dev/shm",
            ) + FakeProcFiles.binds(FakeProcFiles.sysdataDir(rootfs))
                .windowed(2).filter { it[0] == "-b" }.map { it[1] },
            binds,
        )

        val envIndex = args.indexOf("-i")
        val env = envMap(args.subList(envIndex + 1, args.size - 2))
        assertEquals(
            mapOf(
                "HOME" to "/root",
                "USER" to "root",
                "PATH" to "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
                "TERM" to "xterm-256color",
                "LANG" to "C.UTF-8",
            ),
            env,
        )
        // The guest command is the last two arguments.
        assertEquals("/bin/bash", args[args.size - 2])
        assertEquals("-l", args.last())
        assertEquals(
            mapOf(
                "LD_LIBRARY_PATH" to nld,
                "PROOT_LOADER" to "$nld/libproot_loader.so",
                "PROOT_TMP_DIR" to "$filesDir/tmp",
            ),
            spec.environment,
        )
    }

    @Test
    fun prootRootfsLaunchWithoutFakeRoot() {
        val spec = ProotLaunch.rootfsLaunch(
            paths(), rootfs, "/bin/sh", emptyList(), fakeRoot = false,
        )
        val args = spec.arguments
        assertFalse(args.contains("-0"))
        assertEquals("/", args[args.indexOf("-w") + 1])
        val envIndex = args.indexOf("-i")
        val env = envMap(args.subList(envIndex + 1, args.size - 1))
        assertEquals("/", env["HOME"])
        assertFalse(env.containsKey("USER"))
        assertEquals("/bin/sh", args.last())
    }

    @Test
    fun prootRootfsLaunchGuestEnvHasNoHostVariables() {
        val spec = ProotLaunch.rootfsLaunch(
            paths(), rootfs, "/bin/sh", emptyList(),
            mapOf("LC_ALL" to "C"), fakeRoot = true,
        )
        val envIndex = spec.arguments.indexOf("-i")
        val env = envMap(spec.arguments.subList(envIndex + 1, spec.arguments.size - 1))
        assertEquals(setOf("HOME", "USER", "PATH", "TERM", "LANG", "LC_ALL"), env.keys)
        // Engine variables belong to the host process, never to the guest.
        assertFalse(env.keys.any { it.startsWith("PROOT_") || it == "LD_LIBRARY_PATH" })
    }

    @Test
    fun prootRootfsLaunchBindsAndWorkDir() {
        val spec = ProotLaunch.rootfsLaunch(
            paths(), rootfs, "/bin/bash", listOf("-l"),
            fakeRoot = true,
            binds = listOf(
                ChrootBind("/sdcard", "/sdcard"),
                ChrootBind("/data/media", "/media", readOnly = true),
            ),
            workDir = "/home/dev",
        )
        val args = spec.arguments
        val binds = bindSpecs(args)
        assertTrue(binds.contains("/sdcard:/sdcard"))
        assertTrue(binds.contains("/data/media:/media"))
        // PRoot has no read-only bind: the readOnly directory mounts read-write.
        assertFalse(binds.any { it.endsWith(":ro") })
        assertEquals("/home/dev", args[args.indexOf("-w") + 1])
        // The binds join the built-in ones before -w.
        assertTrue(args.indexOf("-r") < args.indexOf("/sdcard:/sdcard"))
        assertTrue(args.indexOf("/data/media:/media") < args.indexOf("-w"))
        // HOME stays fakeRoot-derived; the caller overrides it through extraEnv.
        val envIndex = args.indexOf("-i")
        val env = envMap(args.subList(envIndex + 1, args.size - 2))
        assertEquals("/root", env["HOME"])
    }

    @Test
    fun prootRootfsLaunchRejectsBadBindsAndWorkDir() {
        assertThrows(IllegalArgumentException::class.java) {
            ProotLaunch.rootfsLaunch(
                paths(), rootfs, "/bin/sh", emptyList(), fakeRoot = true,
                binds = listOf(ChrootBind("relative", "/mnt")),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            ProotLaunch.rootfsLaunch(
                paths(), rootfs, "/bin/sh", emptyList(), fakeRoot = true,
                binds = listOf(ChrootBind("/data", "relative")),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            ProotLaunch.rootfsLaunch(
                paths(), rootfs, "/bin/sh", emptyList(), fakeRoot = true,
                binds = listOf(ChrootBind("/data", "/")),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            ProotLaunch.rootfsLaunch(
                paths(), rootfs, "/bin/sh", emptyList(), fakeRoot = true,
                workDir = "relative/dir",
            )
        }
    }

    // endregion

    // region ChrootNgLaunch.rootfsLaunch

    @Test
    fun chrootNgLaunchFakeRoot() {
        val spec = ChrootNgLaunch.rootfsLaunch(
            paths(), rootfs, "/bin/bash", listOf("-l"), fakeRoot = true,
        )
        assertEquals("$nld/libchrootng.so", spec.executable)
        assertEquals(filesDir, spec.workingDirectory)
        val args = spec.arguments

        assertEquals("-u", args[0])
        assertEquals("-l", args[1])
        assertEquals(listOf("/sys:/sys", "/dev/urandom:/dev/random"), bindSpecs(args))

        val wIndex = args.indexOf("-w")
        assertEquals("/root", args[wIndex + 1])
        // <rootfs> <program> <args...> close the command line.
        assertEquals(rootfs, args[wIndex + 2])
        assertEquals("/bin/bash", args[wIndex + 3])
        assertEquals("-l", args[wIndex + 4])
        assertEquals(args.size, wIndex + 5)

        val env = envMap(envSpecs(args))
        assertEquals(
            mapOf(
                "HOME" to "/root",
                "USER" to "root",
                "PATH" to "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
                "TERM" to "xterm-256color",
                "LANG" to "C.UTF-8",
            ),
            env,
        )
        assertEquals(mapOf("TMPDIR" to "$filesDir/cng-tmp"), spec.environment)
    }

    @Test
    fun chrootNgLaunchWithoutFakeRoot() {
        val spec = ChrootNgLaunch.rootfsLaunch(
            paths(), rootfs, "/bin/sh", emptyList(), fakeRoot = false,
        )
        val args = spec.arguments
        assertFalse(args.contains("-u"))
        assertEquals("/", args[args.indexOf("-w") + 1])
        val env = envMap(envSpecs(args))
        assertEquals("/", env["HOME"])
        assertFalse(env.containsKey("USER"))
        assertEquals(rootfs, args[args.indexOf("-w") + 2])
        assertEquals("/bin/sh", args.last())
    }

    @Test
    fun chrootNgLaunchExtraEnvOverridesAndAdds() {
        val spec = ChrootNgLaunch.rootfsLaunch(
            paths(), rootfs, "/bin/sh", emptyList(),
            mapOf("TERM" to "screen-256color", "LC_ALL" to "C"), fakeRoot = true,
        )
        val specs = envSpecs(spec.arguments)
        val env = envMap(specs)
        assertEquals("screen-256color", env["TERM"])
        assertEquals("C", env["LC_ALL"])
        assertEquals(6, env.size)
        // A repeated name keeps the last value: TERM appears exactly once.
        assertEquals(1, specs.count { it.startsWith("TERM=") })
        // The guest never sees the host TMPDIR; it is chroot-ng's own variable.
        assertFalse(specs.any { it.startsWith("TMPDIR=") })
        assertEquals(mapOf("TMPDIR" to "$filesDir/cng-tmp"), spec.environment)
    }

    @Test
    fun chrootNgLaunchBindsAndWorkDir() {
        val spec = ChrootNgLaunch.rootfsLaunch(
            paths(), rootfs, "/bin/bash", listOf("-l"), fakeRoot = true,
            binds = listOf(
                ChrootBind("/sdcard", "/sdcard"),
                ChrootBind("/data/media", "/media", readOnly = true),
                ChrootBind("/persist", "/persist"),
            ),
            workDir = "/home/dev",
        )
        val args = spec.arguments
        // The built-in binds come first; the caller's follow in order.
        assertEquals(
            listOf(
                "/sys:/sys", "/dev/urandom:/dev/random",
                "/sdcard:/sdcard", "/data/media:/media:ro", "/persist:/persist",
            ),
            bindSpecs(args),
        )
        assertEquals("/home/dev", args[args.indexOf("-w") + 1])
    }

    @Test
    fun chrootNgLaunchRejectsBadBindsAndWorkDir() {
        assertThrows(IllegalArgumentException::class.java) {
            ChrootNgLaunch.rootfsLaunch(
                paths(), rootfs, "/bin/sh", emptyList(), fakeRoot = true,
                binds = listOf(ChrootBind("/data", "relative")),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            ChrootNgLaunch.rootfsLaunch(
                paths(), rootfs, "/bin/sh", emptyList(), fakeRoot = true,
                workDir = "relative/dir",
            )
        }
    }

    // endregion

    // region FakeProcFiles

    @Test
    fun fakeProcFilesCoverTheProotDistroList() {
        val files = FakeProcFiles.contents(listOf(0, 1, 2, 3, 4, 5, 6, 7))
        assertEquals(
            setOf(
                "loadavg", "stat", "uptime", "version", "vmstat",
                "sysctl_entry_cap_last_cap", "sysctl_inotify_max_user_watches",
                "sysctl_kernel_overflowuid", "sysctl_kernel_overflowgid",
            ),
            files.keys,
        )
        assertEquals("40\n", files["sysctl_entry_cap_last_cap"])
        assertEquals("4096\n", files["sysctl_inotify_max_user_watches"])
        assertEquals("65534\n", files["sysctl_kernel_overflowuid"])
        assertEquals("65534\n", files["sysctl_kernel_overflowgid"])
        assertTrue(files.getValue("version").startsWith("Linux version 6.17.0-zerotermux "))
        assertTrue(files.getValue("version").contains("#1 SMP PREEMPT_DYNAMIC"))
        assertTrue(files.getValue("loadavg").matches(Regex("""\d+\.\d+ \d+\.\d+ \d+\.\d+ \d+/\d+ \d+\n""")))
        // The file ends with a newline, so lines() yields a trailing empty element.
        val vmstatLines = files.getValue("vmstat").lines().filter { it.isNotEmpty() }
        assertTrue(vmstatLines.size > 100)
        val badVmstatLines = vmstatLines.filterNot { it.matches(Regex("""\w+ \d+""")) }
        assertTrue("vmstat lines not matching 'name value': $badVmstatLines", badVmstatLines.isEmpty())
    }

    @Test
    fun fakeProcBindsMatchContentsOneToOne() {
        val dir = "/data/user/0/dev.zerotermux/files/envs/debian/sysdata"
        val files = FakeProcFiles.contents(listOf(0))
        val specs = bindSpecs(FakeProcFiles.binds(dir))
        val guestPaths = mapOf(
            "sys_empty" to "/sys/fs/selinux",
            "loadavg" to "/proc/loadavg",
            "stat" to "/proc/stat",
            "uptime" to "/proc/uptime",
            "version" to "/proc/version",
            "vmstat" to "/proc/vmstat",
            "sysctl_entry_cap_last_cap" to "/proc/sys/kernel/cap_last_cap",
            "sysctl_inotify_max_user_watches" to "/proc/sys/fs/inotify/max_user_watches",
            "sysctl_kernel_overflowuid" to "/proc/sys/kernel/overflowuid",
            "sysctl_kernel_overflowgid" to "/proc/sys/kernel/overflowgid",
        )
        assertEquals(guestPaths.size, specs.size)
        for ((name, guest) in guestPaths) {
            assertTrue("missing bind for $name", specs.contains("$dir/$name:$guest"))
        }
        // Every file the caller writes is bound; nothing else is.
        val boundNames = specs.map { it.removePrefix("$dir/").substringBefore(':') }.toSet()
        assertEquals(files.keys + "sys_empty", boundNames)
    }

    @Test
    fun fakeProcStatAgreesWithUptime() {
        val cpus = listOf(0, 2, 5, 7)
        val files = FakeProcFiles.contents(cpus)
        val statLines = files.getValue("stat").lines()
        val cpuLines = statLines.filter { it.startsWith("cpu") }
        // One aggregate line plus one line per requested CPU id.
        assertEquals(cpus.size + 1, cpuLines.size)
        assertEquals(listOf("cpu0", "cpu2", "cpu5", "cpu7"), cpuLines.drop(1).map { it.substringBefore(' ') })

        fun counters(line: String) = line.split(' ').filter { it.isNotEmpty() }.drop(1).map { it.toInt() }
        val perCpu = cpuLines.drop(1).map(::counters)
        val aggregate = counters(cpuLines.first())
        val totals = IntArray(10) { column -> perCpu.sumOf { it[column] } }
        assertEquals(totals.toList(), aggregate)

        // /proc/uptime's idle field is the summed idle column in seconds.
        val idleTicks = perCpu.sumOf { it[3] }
        val idle = idleTicks / 100
        val fraction = (idleTicks % 100).toString().padStart(2, '0')
        assertEquals("124.08 $idle.$fraction\n", files.getValue("uptime"))

        // The non-CPU tail is present.
        assertTrue(statLines.any { it.startsWith("intr ") })
        assertTrue(statLines.any { it.startsWith("ctxt ") })
        assertTrue(statLines.any { it.startsWith("btime ") })
        assertTrue(statLines.any { it.startsWith("processes ") })
        assertTrue(statLines.any { it.startsWith("softirq ") })
    }

    @Test
    fun fakeProcContentsHandleArbitraryCpuLists() {
        val single = FakeProcFiles.contents(emptyList())
        assertEquals(2, single.getValue("stat").lines().count { it.startsWith("cpu") })
        val many = FakeProcFiles.contents((0..20).toList())
        assertEquals(22, many.getValue("stat").lines().count { it.startsWith("cpu") })
    }

    @Test
    fun fakeProcSysdataDirFollowsTheRootfs() {
        assertEquals("/data/user/0/files/envs/debian/sysdata", FakeProcFiles.sysdataDir("/data/user/0/files/envs/debian/rootfs"))
        try {
            FakeProcFiles.sysdataDir("relative/rootfs")
            fail("expected IllegalArgumentException")
        } catch (expected: IllegalArgumentException) {
        }
    }

    // endregion
}
