package dev.zerotermux.runtime

import dev.zerotermux.runtime.data.ChrootLaunch
import dev.zerotermux.runtime.data.findOnPath
import dev.zerotermux.runtime.data.resolveSuPath
import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import dev.zerotermux.verify.runTestProcess

class RuriLaunchTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val nld = "/data/app/~~abc==/dev.zerotermux-xyz==/lib/arm64"
    private val filesDir = "/data/user/0/dev.zerotermux/files"
    private val rootfs = "/data/user/0/dev.zerotermux/files/envs/debian/rootfs"

    private fun paths() = RuntimePaths(
        nativeLibraryDir = nld,
        filesDir = filesDir,
        prootTempDir = "$filesDir/tmp",
        chrootNgTempDir = "$filesDir/cng-tmp",
        suPath = "/system/bin/su",
        environment = mapOf("PATH" to "/system/bin:/system/xbin"),
    )

    private fun launch(
        options: ChrootOptions = ChrootOptions(),
        program: String = "/bin/bash",
        args: List<String> = emptyList(),
        extraEnv: Map<String, String> = emptyMap(),
        workDir: String? = null,
        rootfsDir: String = rootfs,
    ) = ChrootLaunch.launch(paths(), rootfsDir, options, program, args, extraEnv, workDir)

    private fun argv(
        options: ChrootOptions = ChrootOptions(),
        program: String = "/bin/bash",
        args: List<String> = emptyList(),
        extraEnv: Map<String, String> = emptyMap(),
        workDir: String? = null,
        rootfsDir: String = rootfs,
    ) = ChrootLaunch.ruriArguments(rootfsDir, options, program, args, extraEnv, workDir)

    /** The "-e KEY VALUE" triples before the rootfs, as a map. */
    private fun envPairs(args: List<String>): Map<String, String> {
        val env = linkedMapOf<String, String>()
        var i = 0
        while (i + 2 < args.size) {
            if (args[i] == "-e") {
                env[args[i + 1]] = args[i + 2]
                i += 3
            } else {
                i++
            }
        }
        return env
    }

    /** The feature-flag names passed through `--set-flag`. */
    private fun setFlags(args: List<String>): List<String> {
        val flags = mutableListOf<String>()
        var i = 0
        while (i + 1 < args.size) {
            if (args[i] == "--set-flag") {
                flags += args[i + 1]
                i += 2
            } else {
                i++
            }
        }
        return flags
    }

    private fun expectIllegalArgument(block: () -> Unit) {
        try {
            block()
            fail("expected IllegalArgumentException")
        } catch (expected: IllegalArgumentException) {
        }
    }

    // region launch

    @Test
    fun launchWrapsRuriInSuCommand() {
        val spec = launch()
        assertEquals("/system/bin/su", spec.executable)
        assertEquals(filesDir, spec.workingDirectory)
        // su inherits the app environment: KernelSU rebuilds PATH from it, and a
        // cleared environment would leave only /data/adb/ksu/bin on PATH.
        assertEquals(mapOf("PATH" to "/system/bin:/system/xbin"), spec.environment)
        // --mount-master puts ruri's binds in the global mount namespace so they
        // outlive the app process and a later ruri -U can still see them.
        assertEquals(listOf("--mount-master"), spec.arguments)
        assertEquals(
            "exec '$nld/libruri.so' -u " +
                "--set-flag no_cpuset_cgroup --set-flag no_pids_cgroup " +
                "--set-flag no_io_cgroup --set-flag no_freezer_cgroup " +
                "--set-flag no_memory_cgroup --set-flag no_cpupercent_cgroup " +
                "--set-flag dev_nodes=+tty " +
                "-m BIND:/sdcard /sdcard " +
                "-e HOME /root -e USER root " +
                "-e PATH /usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin " +
                "-e TERM xterm-256color -e LANG C.UTF-8 " +
                "$rootfs /bin/bash\n",
            spec.stdinScript,
        )
    }

    @Test
    fun ruriArgumentsDefault() {
        assertEquals(
            listOf(
                "-u",
                "--set-flag", "no_cpuset_cgroup",
                "--set-flag", "no_pids_cgroup",
                "--set-flag", "no_io_cgroup",
                "--set-flag", "no_freezer_cgroup",
                "--set-flag", "no_memory_cgroup",
                "--set-flag", "no_cpupercent_cgroup",
                "--set-flag", "dev_nodes=+tty",
                "-m", "BIND:/sdcard", "/sdcard",
                "-e", "HOME", "/root",
                "-e", "USER", "root",
                "-e", "PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
                "-e", "TERM", "xterm-256color",
                "-e", "LANG", "C.UTF-8",
                rootfs, "/bin/bash",
            ),
            argv(),
        )
    }

    @Test
    fun guestEnvMatchesTheOtherRootfsEngines() {
        val env = envPairs(argv(extraEnv = mapOf("LC_ALL" to "C.UTF-8", "TERM" to "xterm")))
        assertEquals(
            mapOf(
                "HOME" to "/root",
                "USER" to "root",
                "PATH" to "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
                "TERM" to "xterm",
                "LANG" to "C.UTF-8",
                "LC_ALL" to "C.UTF-8",
            ),
            env,
        )
    }

    @Test
    fun envPairsRuriCannotRepresentAreDropped() {
        // ruri writes env into .rurienv as quoted k2v3 array elements with no
        // escaping, and its parser rejects empty elements outright — one bad
        // value makes every later `ruri -U` fail, so unsafe pairs never reach -e.
        val env = envPairs(
            argv(
                extraEnv = mapOf(
                    "ZT_OS_ID_LIKE" to "",
                    "ZT_OS_VERSION_ID" to "",
                    "ZT_VALUE_QUOTE" to "a\"b",
                    "ZT_VALUE_BRACKET" to "a]b",
                    "ZT_VALUE_BACKSLASH" to "a\\b",
                    "ZT_VALUE_TRAILING_BACKSLASH" to "a\\",
                    "ZT_SAFE" to "a b,c;d=e",
                    "ZT_NEWLINE" to "a\nb",
                ),
            ),
        )
        listOf(
            "ZT_OS_ID_LIKE", "ZT_OS_VERSION_ID", "ZT_VALUE_QUOTE",
            "ZT_VALUE_BRACKET", "ZT_VALUE_BACKSLASH", "ZT_VALUE_TRAILING_BACKSLASH",
        ).forEach { assertFalse("$it must not reach ruri", env.containsKey(it)) }
        assertEquals("a b,c;d=e", env["ZT_SAFE"])
        assertEquals("a\nb", env["ZT_NEWLINE"])
        // The fixed guest environment is untouched.
        assertEquals("/root", env["HOME"])
        assertEquals("root", env["USER"])
    }

    @Test
    fun namespaceAndRootfsFlags() {
        val args = argv(
            ChrootOptions(unshare = false, readOnlyRootfs = true),
        )
        assertFalse(args.contains("-u"))
        assertTrue(args.contains("-R"))
        // The guest command still closes the line.
        assertEquals(rootfs, args[args.size - 2])
        assertEquals("/bin/bash", args.last())
    }

    @Test
    fun hostnameNeedsUnshare() {
        val args = argv(ChrootOptions(hostname = "debian"))
        val index = args.indexOf("-t")
        assertEquals("debian", args[index + 1])
        expectIllegalArgument {
            argv(ChrootOptions(unshare = false, hostname = "debian"))
        }
        expectIllegalArgument {
            argv(ChrootOptions(hostname = "  "))
        }
    }

    @Test
    fun cgroupLimits() {
        val args = argv(ChrootOptions(memoryLimitMb = 512, cpuPercent = 50))
        val memory = args.indexOf("memory=512M")
        assertEquals("-l", args[memory - 1])
        val cpu = args.indexOf("cpupercent=50")
        assertEquals("-l", args[cpu - 1])
    }

    /** The cgroup `no_*` feature flags passed through `--set-flag`. */
    private fun cgroupFlags(args: List<String>) =
        setFlags(args).filter { it.startsWith("no_") && it.endsWith("_cgroup") }

    @Test
    fun `cgroup flags disable only the controllers without a limit`() {
        // ruri joins every detected controller even without a configured
        // limit; the app can only set memory and cpupercent, so the rest
        // must be switched off or each launch prints an attach warning.
        assertEquals(
            listOf(
                "no_cpuset_cgroup",
                "no_pids_cgroup",
                "no_io_cgroup",
                "no_freezer_cgroup",
                "no_memory_cgroup",
                "no_cpupercent_cgroup",
            ),
            cgroupFlags(argv()),
        )
        assertEquals(
            listOf("no_cpuset_cgroup", "no_pids_cgroup", "no_io_cgroup", "no_freezer_cgroup"),
            cgroupFlags(argv(ChrootOptions(memoryLimitMb = 512, cpuPercent = 50))),
        )
        assertEquals(
            listOf(
                "no_cpuset_cgroup",
                "no_pids_cgroup",
                "no_io_cgroup",
                "no_freezer_cgroup",
                "no_cpupercent_cgroup",
            ),
            cgroupFlags(argv(ChrootOptions(memoryLimitMb = 512))),
        )
        // The blanket no_cgroup flag is never emitted: on unshare containers
        // it reroutes the setup into setup_cgroup2, which exits when
        // /sys/fs/cgroup is not a writable cgroup2.
        assertFalse(cgroupFlags(argv()).contains("no_cgroup"))
    }

    @Test
    fun `dev tty is a real node so shells keep job control`() {
        // ruri defaults /dev/tty to a /dev/null symlink: it opens fine but
        // tcgetpgrp fails, so busybox ash and bash report "can't access
        // tty" and disable job control. The session pty is already the
        // controlling terminal; the flag makes ruri mknod the real node.
        assertTrue(setFlags(argv()).contains("dev_nodes=+tty"))
    }

    @Test
    fun invalidLimitsAndRootfsThrow() {
        expectIllegalArgument { argv(ChrootOptions(memoryLimitMb = 0)) }
        expectIllegalArgument { argv(ChrootOptions(memoryLimitMb = -1)) }
        expectIllegalArgument { argv(ChrootOptions(cpuPercent = 0)) }
        expectIllegalArgument { argv(ChrootOptions(cpuPercent = 101)) }
        expectIllegalArgument { argv(rootfsDir = "relative/rootfs") }
        expectIllegalArgument { argv(rootfsDir = "/") }
    }

    @Test
    fun extraBindsAndSharedStorage() {
        val args = argv(
            ChrootOptions(
                extraBinds = listOf(
                    ChrootBind("/data/media", "/media", readOnly = true),
                    ChrootBind("/persist", "/persist"),
                ),
                bindSharedStorage = false,
            ),
        )
        val ro = args.indexOf("BIND:/data/media")
        assertEquals("-M", args[ro - 1])
        assertEquals("/media", args[ro + 1])
        val rw = args.indexOf("BIND:/persist")
        assertEquals("-m", args[rw - 1])
        assertEquals("/persist", args[rw + 1])
        assertFalse(args.contains("/sdcard"))
    }

    @Test
    fun sharedStorageMountPoint() {
        val args = argv(
            ChrootOptions(sharedStorageMountPoint = "/storage/emulated/0"),
        )
        val index = args.indexOf("BIND:/sdcard")
        assertEquals("-m", args[index - 1])
        assertEquals("/storage/emulated/0", args[index + 1])
    }

    @Test
    fun invalidBindsThrow() {
        expectIllegalArgument {
            argv(ChrootOptions(extraBinds = listOf(ChrootBind("relative", "/mnt"))))
        }
        expectIllegalArgument {
            argv(ChrootOptions(extraBinds = listOf(ChrootBind("/data", "relative"))))
        }
        expectIllegalArgument {
            argv(ChrootOptions(extraBinds = listOf(ChrootBind("/data", "/"))))
        }
        expectIllegalArgument {
            argv(ChrootOptions(sharedStorageMountPoint = "/"))
        }
    }

    @Test
    fun dnsServersBindResolvConf() {
        val args = argv(ChrootOptions(dnsServers = listOf("1.1.1.1", "8.8.8.8")))
        val index = args.indexOf("BIND:${filesDir}/envs/debian/resolv.conf")
        assertEquals("-m", args[index - 1])
        assertEquals("/etc/resolv.conf", args[index + 1])
        assertEquals(
            "nameserver 1.1.1.1\nnameserver 8.8.8.8\n",
            ChrootLaunch.resolvConfContent(listOf("1.1.1.1", "8.8.8.8")),
        )
    }

    @Test
    fun invalidDnsServersThrow() {
        expectIllegalArgument { argv(ChrootOptions(dnsServers = listOf(" "))) }
        expectIllegalArgument { argv(ChrootOptions(dnsServers = listOf("1.1.1.1 evil"))) }
        expectIllegalArgument { ChrootLaunch.resolvConfContent(emptyList()) }
        assertEquals("/resolv.conf", ChrootLaunch.resolvConfPath("/rootfs"))
    }

    @Test
    fun workDirBecomesDashW() {
        val args = argv(workDir = "/home/dev")
        val index = args.indexOf("-W")
        assertEquals("/home/dev", args[index + 1])
        // -W is an option: it precedes the rootfs, the guest command still closes the line.
        assertTrue(index < args.indexOf(rootfs))
        assertEquals(rootfs, args[args.size - 2])
        assertEquals("/bin/bash", args.last())
    }

    @Test
    fun workDirIsOptionalAndValidated() {
        // Null keeps ruri's own default (/): no -W is emitted.
        assertFalse(argv().contains("-W"))
        expectIllegalArgument { argv(workDir = "relative/dir") }
        expectIllegalArgument { launch(workDir = "home") }
    }

    // endregion

    // region escaping

    @Test
    fun shellQuotePassesSafeArgumentsThrough() {
        assertEquals("-c", ChrootLaunch.shellQuote("-c"))
        assertEquals("/data/x", ChrootLaunch.shellQuote("/data/x"))
        assertEquals("memory=512M", ChrootLaunch.shellQuote("memory=512M"))
        assertEquals("BIND:/sdcard", ChrootLaunch.shellQuote("BIND:/sdcard"))
    }

    @Test
    fun shellQuoteWrapsAndEscapes() {
        assertEquals("'a b'", ChrootLaunch.shellQuote("a b"))
        assertEquals("''", ChrootLaunch.shellQuote(""))
        assertEquals("'it'\\''s'", ChrootLaunch.shellQuote("it's"))
        assertEquals("'a'\\''b c'", ChrootLaunch.shellQuote("a'b c"))
        assertEquals("100%", ChrootLaunch.shellQuote("100%"))
    }

    @Test
    fun launchQuotesSpacesAndQuotes() {
        val spec = ChrootLaunch.launch(
            paths(),
            "/opt/my rootfs",
            ChrootOptions(unshare = false, bindSharedStorage = false),
            "/opt/my bin/tool",
            listOf("it's", "a b"),
        )
        assertEquals(
            "exec '$nld/libruri.so' " +
                "--set-flag no_cpuset_cgroup --set-flag no_pids_cgroup " +
                "--set-flag no_io_cgroup --set-flag no_freezer_cgroup " +
                "--set-flag no_memory_cgroup --set-flag no_cpupercent_cgroup " +
                "--set-flag dev_nodes=+tty " +
                "-e HOME /root -e USER root " +
                "-e PATH /usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin " +
                "-e TERM xterm-256color -e LANG C.UTF-8 " +
                "'/opt/my rootfs' '/opt/my bin/tool' 'it'\\''s' 'a b'\n",
            spec.stdinScript,
        )
    }

    // endregion

    // region stop

    private val handBack: String
        get() = ChrootLaunch.handBackIfPresent("$filesDir/plugin-data", filesDir)

    @Test
    fun stopBuildsRuriUmount() {
        val spec = ChrootLaunch.stop(paths(), rootfs)
        assertEquals("/system/bin/su", spec.executable)
        assertEquals(filesDir, spec.workingDirectory)
        // ruri -U unmounts in the same global namespace the launch used; the
        // root shell then removes the root-owned umounted marker ruri drops.
        assertEquals(listOf("--mount-master"), spec.arguments)
        assertEquals(
            "'$nld/libruri.so' -U $rootfs\n" +
                "s=\$?\n" +
                "rm -f $rootfs/.ruri_umounted\n" +
                handBack +
                "exit \$s\n",
            spec.stdinScript,
        )
    }

    @Test
    fun stopQuotesTheRootfs() {
        val spec = ChrootLaunch.stop(paths(), "/data/my envs/debian/rootfs")
        assertEquals(
            "'$nld/libruri.so' -U '/data/my envs/debian/rootfs'\n" +
                "s=\$?\n" +
                "rm -f '/data/my envs/debian/rootfs/.ruri_umounted'\n" +
                handBack +
                "exit \$s\n",
            spec.stdinScript,
        )
        expectIllegalArgument { ChrootLaunch.stop(paths(), "relative/rootfs") }
        expectIllegalArgument { ChrootLaunch.stop(paths(), "/") }
    }

    // endregion

    // region mountsUnder

    private fun mountsUnder(rootfsDir: String, text: String) =
        ChrootLaunch.mountsUnder(rootfsDir, text)

    @Test
    fun mountsUnderFindsTheRootfsAndItsChildren() {
        val text = """
            proc ${rootfs}/proc proc rw,relatime 0 0
            sysfs ${rootfs}/sys sysfs rw,relatime 0 0
            tmpfs ${rootfs}/dev/shm tmpfs rw,nosuid 0 0
            /dev/block/dm-4 $rootfs ext4 ro,relatime 0 0
            tmpfs /dev tmpfs rw,seclabel 0 0
            /dev/fuse /storage/emulated fuse rw 0 0
        """.trimIndent()
        assertEquals(
            listOf("${rootfs}/proc", "${rootfs}/sys", "${rootfs}/dev/shm", rootfs),
            mountsUnder(rootfs, text),
        )
    }

    @Test
    fun mountsUnderUnescapesOctalSequences() {
        val text = """
            /dev/x ${rootfs}/my\040dir ext4 rw,relatime 0 0
            /dev/y ${rootfs}/back\134slash ext4 rw,relatime 0 0
            /dev/z /other/path ext4 rw,relatime 0 0
        """.trimIndent()
        assertEquals(
            listOf("${rootfs}/my dir", "${rootfs}/back\\slash"),
            mountsUnder(rootfs, text),
        )
    }

    @Test
    fun mountsUnderSkipsSamePrefixSiblings() {
        val text = """
            tmpfs ${rootfs}2/data tmpfs rw 0 0
            tmpfs ${rootfs}-old/x tmpfs rw 0 0
            tmpfs ${rootfs.substringBeforeLast('/')}/rootfs-x/y tmpfs rw 0 0
            tmpfs ${rootfs}/proc proc rw 0 0
        """.trimIndent()
        assertEquals(listOf("${rootfs}/proc"), mountsUnder(rootfs, text))
    }

    @Test
    fun mountsUnderResolvesSymlinkedRootfs() {
        assumeTrue(
            "symlinks need a POSIX filesystem",
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
        )
        // /proc/mounts always lists resolved paths, while callers hand over the path they
        // stored — on device /data/user/0/<pkg> is a symlink to /data/data/<pkg>. The mount
        // check must compare canonical paths or a live mount reads as absent.
        val base = temporaryFolder.newFolder("base")
        val real = File(base, "real/rootfs").apply { mkdirs() }
        Files.createSymbolicLink(File(base, "link").toPath(), File(base, "real").toPath())
        val realRoot = real.canonicalPath
        val text = "dev $realRoot/proc proc rw,relatime 0 0\ndev $realRoot-sibling tmpfs rw 0 0\n"
        assertEquals(
            listOf("$realRoot/proc"),
            mountsUnder(File(base, "link/rootfs").path, text),
        )
    }

    @Test
    fun mountsUnderHandlesTrailingSlashAndEmptyInput() {
        val text = "tmpfs ${rootfs}/dev tmpfs rw 0 0\n"
        assertEquals(listOf("${rootfs}/dev"), mountsUnder("$rootfs/", text))
        assertEquals(emptyList<String>(), mountsUnder(rootfs, ""))
        assertEquals(emptyList<String>(), mountsUnder(rootfs, "not a mounts file\n"))
        expectIllegalArgument { mountsUnder("relative/rootfs", text) }
    }

    @Test
    fun mountsUnderSeesAliasedSpellingsOfTheSameTree() {
        // Mount propagation leaves copies of the same mount spelled through
        // every alias of the app directory — /data/data, /data/user/0 and
        // /data_mirror — so comparing only the canonical prefix misses two
        // thirds of the table. The environments/<id>/rootfs tail is common to
        // all spellings and decides instead.
        val envRoot = "/data/data/dev.zerotermux/files/environments/4/rootfs"
        val text = """
            tmpfs $envRoot/dev tmpfs rw,relatime 0 0
            fuse /data/user/0/dev.zerotermux/files/environments/4/rootfs/sdcard fuse rw 0 0
            tmpfs /data_mirror/data_ce/dev.zerotermux/files/environments/4/rootfs/proc tmpfs rw 0 0
            tmpfs /data/data/dev.zerotermux/files/environments/40/rootfs/proc tmpfs rw 0 0
            tmpfs /data/data/dev.zerotermux/files/environments/4/rootfs-old/x tmpfs rw 0 0
        """.trimIndent()
        val found = mountsUnder(envRoot, text)
        assertEquals(3, found.size)
        assertTrue(found.any { it == "$envRoot/dev" })
        assertTrue(found.any { it.endsWith("/environments/4/rootfs/sdcard") })
        assertTrue(found.any { it.contains("data_mirror") && it.endsWith("/proc") })
    }

    @Test
    fun unmountedSpecMatchesMountsUnderEverySpelling() {
        // The su-side check must refuse mounts recorded through any alias of
        // the environment directory, not only the canonical spelling.
        val spec = ChrootLaunch.unmountedSpec(
            paths(),
            "/data/user/0/dev.zerotermux/files/environments/4/rootfs",
            "exit 0",
        )
        val script = spec.stdinScript.orEmpty()
        assertTrue(script.contains("\"/files/environments/4/rootfs\""))
        assertTrue(script.contains("\"/files/environments/4/rootfs/\""))
    }

    // endregion

    // region mountGuardScript

    /**
     * Runs the generated guard plus a marker command through the real sh: the
     * marker file exists exactly when the guard let the script continue, which
     * is the contract every su spec relies on — refuse means nothing after the
     * guard runs.
     */
    private fun runGuard(directory: String, mounts: File): Pair<Int, File> {
        val marker = File(temporaryFolder.root, "guard-ran-${System.nanoTime()}")
        val script = ChrootLaunch.mountGuardScript(directory, mounts.path) +
            "touch ${ChrootLaunch.shellQuote(marker.path)}\n"
        val result = runTestProcess(listOf("/bin/sh", "-c", script), mergeStderr = true)
            ?: error("/bin/sh did not start")
        return result.exitCode to marker
    }

    private fun mountsFixture(text: String): File =
        File(temporaryFolder.root, "mounts-${System.nanoTime()}").apply { writeText(text) }

    @Test
    fun `mount guard refuses a mount at the directory itself`() {
        val dir = temporaryFolder.newFolder("rootfs")
        val mounts = mountsFixture("tmpfs ${dir.canonicalPath} tmpfs rw,relatime 0 0\n")
        val (exit, marker) = runGuard(dir.path, mounts)
        assertTrue(exit != 0)
        assertFalse(marker.exists())
    }

    @Test
    fun `mount guard refuses a mount under the directory`() {
        val dir = temporaryFolder.newFolder("rootfs")
        val mounts = mountsFixture(
            "tmpfs ${dir.canonicalPath}/sdcard fuse rw,relatime 0 0\n" +
                "tmpfs /other tmpfs rw,relatime 0 0\n",
        )
        val (exit, marker) = runGuard(dir.path, mounts)
        assertTrue(exit != 0)
        assertFalse(marker.exists())
    }

    @Test
    fun `mount guard matches the octal-escaped spelling`() {
        // /proc/mounts writes space as \040; a directory whose canonical path
        // contains one must still be caught, or a spaced env dir reads clean.
        val dir = temporaryFolder.newFolder("my env")
        val escaped = ChrootLaunch.procMountsEscape(dir.canonicalPath)
        val mounts = mountsFixture("tmpfs $escaped/proc proc rw,relatime 0 0\n")
        val (exit, marker) = runGuard(dir.path, mounts)
        assertTrue(exit != 0)
        assertFalse(marker.exists())
    }

    @Test
    fun `mount guard matches aliased spellings by path tail`() {
        // Mount propagation records the same tree under every alias of the app
        // directory; only the tail below them is common to all spellings.
        val dir = File(temporaryFolder.root, "files/environments/4/rootfs")
        dir.mkdirs()
        val mounts = mountsFixture(
            "fuse /data/user/0/other.pkg/files/environments/4/rootfs/sdcard fuse rw 0 0\n",
        )
        val (exit, marker) = runGuard(dir.path, mounts)
        assertTrue(exit != 0)
        assertFalse(marker.exists())
    }

    @Test
    fun `mount guard resolves a symlinked directory`() {
        assumeTrue(
            "symlinks need a POSIX filesystem",
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
        )
        val real = temporaryFolder.newFolder("real")
        val link = File(temporaryFolder.root, "link")
        Files.createSymbolicLink(link.toPath(), real.toPath())
        val mounts = mountsFixture("tmpfs ${real.canonicalPath}/proc proc rw 0 0\n")
        val (exit, marker) = runGuard(link.path, mounts)
        assertTrue(exit != 0)
        assertFalse(marker.exists())
    }

    @Test
    fun `mount guard lets unrelated and sibling mounts through`() {
        val dir = File(temporaryFolder.root, "files/environments/4/rootfs")
        dir.mkdirs()
        val canon = dir.canonicalPath
        val mounts = mountsFixture(
            "/dev/block/dm-4 / ext4 ro,relatime 0 0\n" +
                "tmpfs $canon-sibling/proc tmpfs rw 0 0\n" +
                "tmpfs ${canon}2/data tmpfs rw 0 0\n" +
                "tmpfs /data/user/0/other.pkg/files/environments/40/rootfs/proc tmpfs rw 0 0\n",
        )
        val (exit, marker) = runGuard(dir.path, mounts)
        assertEquals(0, exit)
        assertTrue(marker.exists())
    }

    @Test
    fun `mount guard refuses when the mounts table is unreadable`() {
        val dir = temporaryFolder.newFolder("rootfs")
        val missing = File(temporaryFolder.root, "no-such-mounts")
        val (exit, marker) = runGuard(dir.path, missing)
        assertTrue(exit != 0)
        assertFalse(marker.exists())
    }

    @Test
    fun `mount guard lets an empty mounts table through`() {
        val dir = temporaryFolder.newFolder("rootfs")
        val mounts = mountsFixture("")
        val (exit, marker) = runGuard(dir.path, mounts)
        assertEquals(0, exit)
        assertTrue(marker.exists())
    }

    // endregion

    // region teardownSteps

    @Test
    fun teardownStepsStopThenVerifyMounts() {
        val steps = ChrootLaunch.teardownSteps(paths(), rootfs)
        assertEquals(2, steps.size)
        // Step 1 is the ruri -U spec; step 2 is the mounts check on the same rootfs.
        val stop = steps[0] as ChrootTeardownStep.Stop
        assertEquals(ChrootLaunch.stop(paths(), rootfs), stop.spec)
        val verify = steps[1] as ChrootTeardownStep.VerifyUnmounted
        assertEquals(rootfs, verify.rootfs)
    }

    @Test
    fun teardownStepsNormalizeTheRootfs() {
        val steps = ChrootLaunch.teardownSteps(paths(), "$rootfs/")
        val stop = steps[0] as ChrootTeardownStep.Stop
        assertEquals(ChrootLaunch.stop(paths(), rootfs), stop.spec)
        val verify = steps[1] as ChrootTeardownStep.VerifyUnmounted
        assertEquals(rootfs, verify.rootfs)
        expectIllegalArgument { ChrootLaunch.teardownSteps(paths(), "relative/rootfs") }
        expectIllegalArgument { ChrootLaunch.teardownSteps(paths(), "/") }
    }

    @Test
    fun launchWithoutSuOnPathIsRefused() {
        expectIllegalArgument {
            ChrootLaunch.launch(paths().copy(suPath = null), rootfs, ChrootOptions(), "/bin/bash", emptyList(), emptyMap(), null)
        }
    }

    @Test
    fun suIsTakenFromTheFirstPathDirectoryThatHasIt() {
        // Magisk injects su into /system_ext/bin, ahead of an emulator's shell-only /system/xbin/su.
        val present = setOf("/system_ext/bin/su", "/system/xbin/su")
        val found = findOnPath("su", "/product/bin::/system_ext/bin:/system/bin:/system/xbin") { it.path in present }
        assertEquals("/system_ext/bin/su", found)
        assertEquals(null, findOnPath("su", "/system/bin:/vendor/bin") { false })
    }

    @Test
    fun suFallsBackToDebugRamdiskOnlyAfterPath() {
        // When PATH already provides su, PATH wins over /debug_ramdisk/su.
        val bothPresent = setOf("/system_ext/bin/su", "/debug_ramdisk/su")
        assertEquals(
            "/system_ext/bin/su",
            resolveSuPath("/product/bin:/system_ext/bin:/system/bin") { it.path in bothPresent },
        )
        // When PATH has no visible su, /debug_ramdisk/su is picked as fallback.
        val ramdiskOnly = setOf("/debug_ramdisk/su")
        assertEquals(
            "/debug_ramdisk/su",
            resolveSuPath("/product/bin:/system/bin:/system/xbin") { it.path in ramdiskOnly },
        )
        // When neither PATH nor fallback exists, null is returned.
        assertEquals(null, resolveSuPath("/product/bin:/system/bin") { false })
    }

    // endregion

    // region recoverSpec

    @Test
    fun recoverSpecRunsInTheMountMasterNamespace() {
        val spec = ChrootLaunch.recoverSpec(paths(), rootfs)
        assertEquals("/system/bin/su", spec.executable)
        assertEquals(listOf("--mount-master"), spec.arguments)
        assertEquals(paths().environment, spec.environment)
        assertTrue(spec.stdinScript.orEmpty().isNotEmpty())
    }

    @Test
    fun recoverSpecKillsProcessesRootedAtTheRootfs() {
        // ruri -U exits before its process sweep when .rurienv is corrupt, so
        // recovery finds container processes the way ruri's own fallback does:
        // /proc/<pid>/root resolving to the container directory.
        val script = ChrootLaunch.recoverSpec(paths(), rootfs).stdinScript.orEmpty()
        assertTrue(script.contains("/proc/[0-9]*/root"))
        assertTrue(script.contains("readlink -f"))
        assertTrue(script.contains("""[ "${'$'}target" = $rootfs ]"""))
        assertTrue(script.contains("kill -9"))
    }

    @Test
    fun recoverSpecUnmountsEverySpellingUnderTheRootfs() {
        // The mount sweep must see the same aliases unmountedSpec does —
        // /data/user/0 and /data_mirror spellings carry the same mounts.
        val script = ChrootLaunch.recoverSpec(paths(), rootfs).stdinScript.orEmpty()
        assertTrue(script.contains("/proc/mounts"))
        assertTrue(script.contains("umount"))
        assertTrue(script.contains("""*"/files/envs/debian/rootfs""""))
        assertTrue(script.contains("""*"/files/envs/debian/rootfs/"*"""))
    }

    @Test
    fun recoverSpecDecodesOctalEscapesBeforeUnmounting() {
        // /proc/mounts writes space/tab/newline/backslash as \NNN; umount needs
        // the real path, so the script decodes the field before calling it.
        val script = ChrootLaunch.recoverSpec(paths(), rootfs).stdinScript.orEmpty()
        assertTrue(script.contains("printf '%b"))
    }

    @Test
    fun recoverSpecRemovesTheTrackingFiles() {
        // .rurienv is immutable once written; recovery strips the flag before rm,
        // and takes the .ruri_umounted marker with it.
        val script = ChrootLaunch.recoverSpec(paths(), rootfs).stdinScript.orEmpty()
        assertTrue(script.contains("chattr -i $rootfs/${ChrootLaunch.RURI_ENV_FILE}"))
        assertTrue(script.contains("$rootfs/.ruri_umounted"))
    }

    // endregion

    // region teardownProbeSpec

    @Test
    fun teardownProbeSpecRefusesWhileTheTrackingFileExists() {
        // ruri deletes .rurienv itself on a successful -U; a surviving file means
        // the unmount never ran, so the probe must fail on it even with clean mounts.
        val spec = ChrootLaunch.teardownProbeSpec(paths(), rootfs)
        val script = spec.stdinScript.orEmpty()
        assertTrue(script.contains("/proc/mounts"))
        assertTrue(script.contains("[ ! -f $rootfs/${ChrootLaunch.RURI_ENV_FILE} ]"))
        // The file check runs only after the mount scan passed.
        assertTrue(script.indexOf(".rurienv") > script.indexOf("done < /proc/mounts"))
    }

    @Test
    fun teardownProbeSpecMatchesAliasedMounts() {
        val spec = ChrootLaunch.teardownProbeSpec(paths(), rootfs)
        val script = spec.stdinScript.orEmpty()
        assertTrue(script.contains("""*"/files/envs/debian/rootfs""""))
        assertTrue(script.contains("""*"/files/envs/debian/rootfs/"*"""))
    }

    // endregion
}
