package dev.zerotermux.environment.data

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.runtime.TERMUX_PREFIX
import dev.zerotermux.runtime.data.TERMUX_HOME
import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The login-shell rules the session launch and the backend's shell picker share:
 * rootfs sessions follow the session user's /etc/passwd line, Termux sessions follow
 * ~/.termux/shell, and setLoginShell rewrites exactly the field or link it owns.
 */
class LoginShellTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var filesDir: File

    @Before
    fun setUp() {
        filesDir = temporaryFolder.newFolder("files")
        assumeTrue(
            "executable bits need a POSIX filesystem",
            FileSystems.getDefault().supportedFileAttributeViews().contains("posix"),
        )
    }

    private fun environment(runtime: RuntimeKind, id: Long = 7) = LinuxEnvironment(
        id = id,
        distribution = if (runtime == RuntimeKind.Termux) Distribution.Termux else Distribution.Debian,
        runtime = runtime,
        storageBytes = 1_000_000_000L,
        status = EnvironmentStatus.Stopped,
    )

    /** environments/<id>/rootfs with etc/ and bin/ in place. */
    private fun rootfs(id: Long = 7): File =
        File(filesDir, "environments/$id/rootfs").apply {
            File(this, "etc").mkdirs()
            File(this, "bin").mkdirs()
        }

    private fun executable(file: File): File = file.apply {
        parentFile?.mkdirs()
        writeText("#!/bin/sh\n")
        Files.setPosixFilePermissions(toPath(), PosixFilePermissions.fromString("rwxr-xr-x"))
    }

    private fun writePasswd(rootfs: File, content: String) {
        File(rootfs, "etc/passwd").writeText(content)
    }

    private fun writeShells(rootfs: File, content: String) {
        File(rootfs, "etc/shells").writeText(content)
    }

    private fun termuxPrefix(id: Long = 7): File =
        File(filesDir, "environments/$id/files/usr").apply { File(this, "bin").mkdirs() }

    private fun termuxShellLink(id: Long = 7): File =
        File(filesDir, "environments/$id/files/home/.termux/shell")

    // region loginShellArgs

    @Test
    fun `login shells get -l and the rest get nothing`() {
        listOf("ash", "bash", "csh", "dash", "fish", "ksh", "mksh", "nu", "posh", "sh", "tcsh", "yash", "zsh")
            .forEach { name -> assertEquals(listOf("-l"), loginShellArgs("/bin/$name")) }
        assertTrue(loginShellArgs("/bin/busybox").isEmpty())
        assertTrue(loginShellArgs("/usr/bin/es").isEmpty())
        assertTrue(loginShellArgs("/data/data/com.termux/files/usr/bin/xonsh").isEmpty())
        assertTrue(loginShellArgs("/opt/zerotermux/plugin/run.sh").isEmpty())
    }

    // endregion

    // region rootfs passwd

    private val stockPasswd = """
        root:x:0:0:root:/root:/bin/bash
        daemon:x:1:1:daemon:/usr/sbin:/usr/sbin/nologin
        user:x:1000:1000:user:/home/user:/bin/sh
    """.trimIndent() + "\n"

    @Test
    fun `passwd zsh that exists becomes the session shell`() {
        val rootfs = rootfs()
        executable(File(rootfs, "usr/bin/zsh"))
        writePasswd(rootfs, stockPasswd.replace("/bin/bash", "/usr/bin/zsh"))

        assertEquals("/usr/bin/zsh", rootfsLoginShell(rootfs, 0))
    }

    @Test
    fun `passwd zsh that is missing falls back to bash then sh`() {
        val rootfs = rootfs()
        executable(File(rootfs, "bin/bash"))
        writePasswd(rootfs, stockPasswd.replace("/bin/bash", "/usr/bin/zsh"))

        assertEquals("/bin/bash", rootfsLoginShell(rootfs, 0))

        File(rootfs, "bin/bash").delete()
        executable(File(rootfs, "bin/sh"))
        assertEquals("/bin/sh", rootfsLoginShell(rootfs, 0))
    }

    @Test
    fun `every passwd rejection falls back with its own reason`() {
        val rootfs = rootfs()
        executable(File(rootfs, "bin/bash"))
        executable(File(rootfs, "bin/notexec-link-target"))

        // No passwd file at all.
        assertEquals("/bin/bash", rootfsLoginShell(rootfs, 0))

        // No line for the session uid.
        writePasswd(rootfs, "daemon:x:1:1:daemon:/usr/sbin:/usr/sbin/nologin\n")
        assertEquals("/bin/bash", rootfsLoginShell(rootfs, 0))

        // An empty shell field.
        writePasswd(rootfs, "root:x:0:0:root:/root:\n")
        assertEquals("/bin/bash", rootfsLoginShell(rootfs, 0))

        // A relative shell path.
        writePasswd(rootfs, "root:x:0:0:root:/root:bin/zsh\n")
        assertEquals("/bin/bash", rootfsLoginShell(rootfs, 0))

        // A shell file that exists but carries no execute bit.
        File(rootfs, "usr/bin/plain").apply { parentFile?.mkdirs(); writeText("x") }
        writePasswd(rootfs, "root:x:0:0:root:/root:/usr/bin/plain\n")
        assertEquals("/bin/bash", rootfsLoginShell(rootfs, 0))

        // nologin is executable but still a valid passwd answer — the file check is
        // the only gate, matching what the guest's own login would try.
        executable(File(rootfs, "usr/sbin/nologin"))
        writePasswd(rootfs, "root:x:0:0:root:/root:/usr/sbin/nologin\n")
        assertEquals("/usr/sbin/nologin", rootfsLoginShell(rootfs, 0))
    }

    @Test
    fun `the first matching passwd line wins like getpwuid`() {
        val rootfs = rootfs()
        executable(File(rootfs, "usr/bin/zsh"))
        executable(File(rootfs, "bin/bash"))
        writePasswd(
            rootfs,
            "root:x:0:0:root:/root:/bin/bash\n" +
                "root2:x:0:0:second:/root:/usr/bin/zsh\n",
        )
        assertEquals("/bin/bash", rootfsLoginShell(rootfs, 0))
    }

    @Test
    fun `passwdWithShell rewrites only the seventh field of the matching line`() {
        val updated = passwdWithShell(stockPasswd, 0, "/usr/bin/zsh")
        assertEquals(
            "root:x:0:0:root:/root:/usr/bin/zsh\n" +
                "daemon:x:1:1:daemon:/usr/sbin:/usr/sbin/nologin\n" +
                "user:x:1000:1000:user:/home/user:/bin/sh\n",
            updated,
        )
        // Every other byte — the other lines and the trailing newline — is untouched.
        assertEquals(stockPasswd.replace("/bin/bash", "/usr/bin/zsh"), updated)
    }

    @Test
    fun `passwdWithShell keeps fields past the seventh and a missing final newline`() {
        val content = "root:x:0:0:root:/root:/bin/bash:extra:fields"
        assertEquals(
            "root:x:0:0:root:/root:/usr/bin/zsh:extra:fields",
            passwdWithShell(content, 0, "/usr/bin/zsh"),
        )
        assertNull(passwdWithShell(content, 999, "/usr/bin/zsh"))
        assertNull(passwdWithShell("root:x:0:0\n", 0, "/usr/bin/zsh"))
    }

    @Test
    fun `passwdShellForUid reads the seventh field`() {
        assertEquals("/bin/bash", passwdShellForUid(stockPasswd, 0))
        assertEquals("/bin/sh", passwdShellForUid(stockPasswd, 1000))
        assertNull(passwdShellForUid(stockPasswd, 4242))
        assertNull(passwdShellForUid("root:x:0:0:root:/root:\n", 0))
    }

    // endregion

    // region Alpine rootfs layouts

    /** /bin/busybox plus the applet links Alpine's minirootfs ships. */
    private fun alpineBusybox(rootfs: File) {
        executable(File(rootfs, "bin/busybox"))
        // The unpacker stores archive symlinks relative to their directory; a
        // link the guest makes keeps its guest-absolute text. Both spellings
        // of the same applet must resolve.
        Files.createSymbolicLink(File(rootfs, "bin/sh").toPath(), File("busybox").toPath())
        Files.createSymbolicLink(File(rootfs, "bin/ash").toPath(), File("/bin/busybox").toPath())
    }

    @Test
    fun `alpine busybox shells honor the passwd choice`() {
        val rootfs = rootfs()
        alpineBusybox(rootfs)
        writePasswd(rootfs, "root:x:0:0:root:/root:/bin/ash\n")
        assertEquals("/bin/ash", rootfsLoginShell(rootfs, 0))
        writePasswd(rootfs, "root:x:0:0:root:/root:/bin/sh\n")
        assertEquals("/bin/sh", rootfsLoginShell(rootfs, 0))
    }

    @Test
    fun `alpine shells installed by apk honor the passwd choice`() {
        val rootfs = rootfs()
        alpineBusybox(rootfs)
        // apk add bash/zsh lands real files (bash) or link2symlink members
        // (zsh's versioned hard link); /etc/shells grows through add-shell.
        executable(File(rootfs, "bin/bash"))
        executable(File(rootfs, "usr/bin/zsh"))
        writePasswd(rootfs, "root:x:0:0:root:/root:/bin/bash\n")
        assertEquals("/bin/bash", rootfsLoginShell(rootfs, 0))
        writePasswd(rootfs, "root:x:0:0:root:/root:/usr/bin/zsh\n")
        assertEquals("/usr/bin/zsh", rootfsLoginShell(rootfs, 0))
    }

    /**
     * The on-disk shape a hard-link group gets under PRoot's --link2symlink —
     * also what RootfsUnpack writes for archive hard links and what chroot-ng
     * reads: [member] is a symlink to an absolute host path indirection, the
     * indirection a symlink to the backing file holding the content.
     */
    private fun link2SymlinkMember(rootfs: File, memberRel: String, indRel: String, backingRel: String) {
        val member = File(rootfs, memberRel)
        member.parentFile?.mkdirs()
        val indirection = File(rootfs, indRel)
        indirection.parentFile?.mkdirs()
        val backing = File(rootfs, backingRel)
        backing.parentFile?.mkdirs()
        executable(backing)
        // Link texts spell the canonical rootfs path plus the relative name —
        // the same spelling RootfsUnpack writes (linkRoot.resolve(rel)).
        val canonicalRoot = rootfs.canonicalFile.toPath()
        Files.createSymbolicLink(indirection.toPath(), canonicalRoot.resolve(backingRel))
        Files.createSymbolicLink(member.toPath(), canonicalRoot.resolve(indRel))
    }

    @Test
    fun `a passwd shell that is a link2symlink member still resolves`() {
        val rootfs = rootfs()
        alpineBusybox(rootfs)
        // apk add zsh under PRoot: link("/bin/zsh", "/bin/zsh-5.9.2") turns every
        // name of the group — /bin/zsh included — into an l2s member whose link
        // text is an absolute host path only the host side can follow.
        link2SymlinkMember(
            rootfs, "usr/bin/zsh", ".l2s/.l2s.zsh0001", ".l2s/.l2s.zsh0001.0002",
        )
        writePasswd(rootfs, "root:x:0:0:root:/root:/usr/bin/zsh\n")

        assertEquals("/usr/bin/zsh", rootfsLoginShell(rootfs, 0))
    }

    @Test
    fun `a link2symlink member beside its data resolves too`() {
        val rootfs = rootfs()
        alpineBusybox(rootfs)
        // Without PROOT_L2S_DIR the intermediates sit next to the member — the
        // shape the unpacker writes for archive hard-link groups.
        link2SymlinkMember(
            rootfs, "bin/zsh", "bin/.l2s.zsh0001", "bin/.l2s.zsh0001.0002",
        )
        writePasswd(rootfs, "root:x:0:0:root:/root:/bin/zsh\n")

        assertEquals("/bin/zsh", rootfsLoginShell(rootfs, 0))
    }

    @Test
    fun `availableShells lists link2symlink members`() {
        val rootfs = rootfs()
        alpineBusybox(rootfs)
        link2SymlinkMember(
            rootfs, "usr/bin/zsh", ".l2s/.l2s.zsh0001", ".l2s/.l2s.zsh0001.0002",
        )
        writeShells(rootfs, "/bin/sh\n/bin/ash\n/usr/bin/zsh\n")

        // /bin/sh and /bin/ash are one busybox file; zsh is its own backing file.
        assertEquals(listOf("/bin/sh", "/usr/bin/zsh"), rootfsAvailableShells(rootfs, null))
    }

    @Test
    fun `alpine passwd lines tolerate CRLF but not a padded shell path`() {
        val rootfs = rootfs()
        alpineBusybox(rootfs)
        writePasswd(rootfs, "root:x:0:0:root:/root:/bin/ash\r\n")
        assertEquals("/bin/ash", rootfsLoginShell(rootfs, 0))
        // A shell field carrying whitespace names no file; like the guest's own
        // lookup it is rejected rather than trimmed into something else.
        writePasswd(rootfs, "root:x:0:0:root:/root:/bin/ash \n")
        assertEquals("/bin/sh", rootfsLoginShell(rootfs, 0))
    }

    @Test
    fun `link2symlink texts outside the rootfs stay unresolved`() {
        val rootfs = rootfs()
        alpineBusybox(rootfs)
        // An l2s member whose indirection lives in another environment's
        // rootfs must not leak across: only texts inside this rootfs count.
        val other = rootfs(8)
        link2SymlinkMember(
            other, "usr/bin/zsh", ".l2s/.l2s.zsh0001", ".l2s/.l2s.zsh0001.0002",
        )
        val member = File(rootfs, "bin/zsh")
        member.parentFile?.mkdirs()
        Files.createSymbolicLink(
            member.toPath(), File(other, ".l2s/.l2s.zsh0001").toPath(),
        )
        writePasswd(rootfs, "root:x:0:0:root:/root:/bin/zsh\n")

        // The foreign indirection is outside this rootfs, so the shell falls
        // back to the bash-then-sh probe like any other dangling link.
        assertEquals("/bin/sh", rootfsLoginShell(rootfs, 0))
    }

    // endregion

    // region rootfs available shells and writes

    @Test
    fun `availableShells lists executable etc shells entries`() {
        val rootfs = rootfs()
        executable(File(rootfs, "bin/bash"))
        executable(File(rootfs, "usr/bin/zsh"))
        executable(File(rootfs, "bin/dash"))
        File(rootfs, "bin/notexec").apply { writeText("x") }
        writeShells(
            rootfs,
            "# comment\n\n/bin/bash\n/usr/bin/zsh # trailing\n/bin/dash\n/bin/notexec\n",
        )

        assertEquals(listOf("/bin/bash", "/usr/bin/zsh", "/bin/dash"), rootfsAvailableShells(rootfs, null))
        assertTrue(rootfsAvailableShells(File(filesDir, "environments/9/rootfs"), null).isEmpty())
    }

    @Test
    fun `availableShells dedupes spellings of one file and keeps the passwd one`() {
        val rootfs = rootfs()
        executable(File(rootfs, "usr/bin/zsh"))
        // usrmerge layout: /bin is a symlink into /usr/bin, so both spellings name one file.
        Files.createSymbolicLink(File(rootfs, "bin-link").toPath(), File(rootfs, "usr/bin").toPath())
        val binZsh = File(rootfs, "bin-link/zsh")
        writeShells(rootfs, "/bin-link/zsh\n/usr/bin/zsh\n")

        // Without a preference the first spelling wins; with one, the passwd spelling does.
        assertEquals(listOf("/bin-link/zsh"), rootfsAvailableShells(rootfs, null))
        assertEquals(listOf("/usr/bin/zsh"), rootfsAvailableShells(rootfs, "/usr/bin/zsh"))
        assertTrue(binZsh.isFile)
    }

    @Test
    fun `setLoginShell rewrites only the matching passwd line`() = runBlocking {
        val rootfs = rootfs()
        executable(File(rootfs, "bin/bash"))
        executable(File(rootfs, "usr/bin/zsh"))
        executable(File(rootfs, "bin/dash"))
        writePasswd(rootfs, stockPasswd)
        writeShells(rootfs, "/bin/bash\n/usr/bin/zsh\n/bin/dash\n")
        val env = environment(RuntimeKind.PRoot)

        assertTrue(environmentSetLoginShell(filesDir, null, env, null, "/usr/bin/zsh"))

        val expected = stockPasswd.replace("/bin/bash", "/usr/bin/zsh")
        assertEquals(expected, File(rootfs, "etc/passwd").readText())
        assertEquals("/usr/bin/zsh", environmentLoginShell(filesDir, env, null))
        assertEquals(listOf("/bin/bash", "/usr/bin/zsh", "/bin/dash"), environmentAvailableShells(filesDir, env, null))
    }

    @Test
    fun `setLoginShell preserves the passwd permission bits`() = runBlocking {
        val rootfs = rootfs()
        executable(File(rootfs, "usr/bin/zsh"))
        writePasswd(rootfs, stockPasswd)
        writeShells(rootfs, "/bin/bash\n/usr/bin/zsh\n")
        val passwd = File(rootfs, "etc/passwd")
        Files.setPosixFilePermissions(passwd.toPath(), PosixFilePermissions.fromString("rw-r-----"))

        assertTrue(environmentSetLoginShell(filesDir, null, environment(RuntimeKind.PRoot), null, "/usr/bin/zsh"))

        assertEquals(
            PosixFilePermissions.fromString("rw-r-----"),
            Files.getPosixFilePermissions(passwd.toPath()),
        )
    }

    @Test
    fun `setLoginShell refuses a shell outside the list and leaves passwd alone`() = runBlocking {
        val rootfs = rootfs()
        executable(File(rootfs, "usr/bin/zsh"))
        writePasswd(rootfs, stockPasswd)
        writeShells(rootfs, "/bin/bash\n")
        val before = File(rootfs, "etc/passwd").readText()

        // /usr/bin/zsh exists but is not in etc/shells, so it is not an allowed choice.
        assertFalse(environmentSetLoginShell(filesDir, null, environment(RuntimeKind.PRoot), null, "/usr/bin/zsh"))
        assertEquals(before, File(rootfs, "etc/passwd").readText())

        // A path that is not even absolute is refused the same way.
        assertFalse(environmentSetLoginShell(filesDir, null, environment(RuntimeKind.PRoot), null, "zsh"))
        assertEquals(before, File(rootfs, "etc/passwd").readText())
    }

    @Test
    fun `setLoginShell refuses when the uid has no passwd line`() = runBlocking {
        val rootfs = rootfs()
        executable(File(rootfs, "usr/bin/zsh"))
        writePasswd(rootfs, "daemon:x:1:1:daemon:/usr/sbin:/bin/sh\n")
        writeShells(rootfs, "/usr/bin/zsh\n")
        val before = File(rootfs, "etc/passwd").readText()

        assertFalse(environmentSetLoginShell(filesDir, null, environment(RuntimeKind.PRoot), null, "/usr/bin/zsh"))
        assertEquals(before, File(rootfs, "etc/passwd").readText())
    }

    @Test
    fun `setLoginShell works for chrootNg and chroot runtimes too`() = runBlocking {
        for (runtime in listOf(RuntimeKind.ChrootNg, RuntimeKind.Chroot)) {
            val rootfs = rootfs()
            executable(File(rootfs, "usr/bin/zsh"))
            writePasswd(rootfs, stockPasswd)
            writeShells(rootfs, "/bin/bash\n/usr/bin/zsh\n")

            assertTrue(environmentSetLoginShell(filesDir, null, environment(runtime), null, "/usr/bin/zsh"))
            assertEquals("/usr/bin/zsh", environmentLoginShell(filesDir, environment(runtime), null))
        }
    }

    @Test
    fun `the elevated write script stages content and preserves attributes`() {
        val script = loginShellWriteScript(
            "/data/envs/7/rootfs/etc/passwd", "/data/envs/7/.login-shell-x.passwd",
        )
        // Paths are shell-quoted; the swap clones attributes, swaps content, renames.
        assertTrue(script.lines().contains("P=/data/envs/7/rootfs/etc/passwd"))
        assertTrue(script.lines().contains("N=/data/envs/7/.login-shell-x.passwd"))
        assertTrue(script.lines().contains("cp -p \"\$P\" \"\$T\""))
        assertTrue(script.lines().contains("cat \"\$N\" > \"\$T\""))
        assertTrue(script.lines().contains("mv \"\$T\" \"\$P\""))
        assertTrue(script.startsWith("set -e\n"))
    }

    // endregion

    // region Termux

    @Test
    fun `termux session starts the login script when the prefix has one`() {
        val prefix = termuxPrefix()
        executable(File(prefix, "bin/login"))
        executable(File(prefix, "bin/bash"))

        assertEquals("$TERMUX_PREFIX/bin/login", termuxLoginShell(filesDir, 7))
        assertEquals("$TERMUX_PREFIX/bin/bash", termuxReportedShell(filesDir, 7))
    }

    @Test
    fun `termux without login starts the first shell and ignores the link`() {
        val prefix = termuxPrefix()
        executable(File(prefix, "bin/zsh"))
        executable(File(prefix, "bin/bash"))
        termuxShellLink().parentFile?.mkdirs()
        Files.createSymbolicLink(termuxShellLink().toPath(), File("$TERMUX_PREFIX/bin/zsh").toPath())

        // termux-app has no link handling of its own; only login reads ~/.termux/shell.
        assertEquals("$TERMUX_PREFIX/bin/bash", termuxLoginShell(filesDir, 7))
        assertEquals("$TERMUX_PREFIX/bin/bash", termuxReportedShell(filesDir, 7))
    }

    @Test
    fun `termux shell link selects the reported shell behind login`() = runBlocking {
        val prefix = termuxPrefix()
        executable(File(prefix, "bin/login"))
        executable(File(prefix, "bin/zsh"))
        executable(File(prefix, "bin/bash"))
        termuxShellLink().parentFile?.mkdirs()
        Files.createSymbolicLink(termuxShellLink().toPath(), File("$TERMUX_PREFIX/bin/zsh").toPath())

        assertEquals("$TERMUX_PREFIX/bin/login", termuxLoginShell(filesDir, 7))
        assertEquals("$TERMUX_PREFIX/bin/zsh", termuxReportedShell(filesDir, 7))
        assertEquals(
            listOf("$TERMUX_PREFIX/bin/bash", "$TERMUX_PREFIX/bin/zsh"),
            termuxAvailableShells(filesDir, 7),
        )
    }

    @Test
    fun `termux defaults to bash then sh without login`() {
        // Nothing installed: sh.
        assertEquals("$TERMUX_PREFIX/bin/sh", termuxLoginShell(filesDir, 7))

        // bash installed: the default order picks it.
        val prefix = termuxPrefix()
        executable(File(prefix, "bin/bash"))
        assertEquals("$TERMUX_PREFIX/bin/bash", termuxLoginShell(filesDir, 7))
    }

    @Test
    fun `termux rejects a link to a missing or forbidden target`() {
        val prefix = termuxPrefix()
        executable(File(prefix, "bin/bash"))
        executable(File(prefix, "bin/zsh"))
        executable(File(prefix, "bin/login"))
        termuxShellLink().parentFile?.mkdirs()

        // A link to a file that is not there falls back to the default.
        Files.createSymbolicLink(termuxShellLink().toPath(), File("$TERMUX_PREFIX/bin/fish").toPath())
        assertEquals("$TERMUX_PREFIX/bin/bash", termuxReportedShell(filesDir, 7))

        // The prefix's own login script would recurse; termux-tools rejects it by identity.
        Files.delete(termuxShellLink().toPath())
        Files.createSymbolicLink(termuxShellLink().toPath(), File("$TERMUX_PREFIX/bin/login").toPath())
        assertEquals("$TERMUX_PREFIX/bin/bash", termuxReportedShell(filesDir, 7))

        // A differently-spelled link resolving to the same file is rejected the same way.
        Files.createSymbolicLink(File(prefix, "bin/login-alias").toPath(), File("$TERMUX_PREFIX/bin/login").toPath())
        Files.delete(termuxShellLink().toPath())
        Files.createSymbolicLink(termuxShellLink().toPath(), File("$TERMUX_PREFIX/bin/login-alias").toPath())
        assertEquals("$TERMUX_PREFIX/bin/bash", termuxReportedShell(filesDir, 7))
    }

    @Test
    fun `termux busybox target runs as ash`() {
        val prefix = termuxPrefix()
        executable(File(prefix, "bin/login"))
        executable(File(prefix, "bin/busybox"))
        executable(File(prefix, "bin/ash"))
        termuxShellLink().parentFile?.mkdirs()
        Files.createSymbolicLink(termuxShellLink().toPath(), File("$TERMUX_PREFIX/bin/busybox").toPath())

        assertEquals("$TERMUX_PREFIX/bin/ash", termuxReportedShell(filesDir, 7))
    }

    @Test
    fun `termux executable file at the link path is itself the shell`() {
        executable(File(termuxPrefix(), "bin/login"))
        val link = termuxShellLink()
        link.parentFile?.mkdirs()
        executable(link)

        assertEquals("$TERMUX_HOME/.termux/shell", termuxReportedShell(filesDir, 7))
    }

    @Test
    fun `setLoginShell writes the termux shell link`() = runBlocking {
        // The link only takes effect behind login, which the bootstrap always ships.
        val prefix = termuxPrefix()
        executable(File(prefix, "bin/login"))
        executable(File(prefix, "bin/bash"))
        executable(File(prefix, "bin/zsh"))
        val env = environment(RuntimeKind.Termux)

        assertTrue(environmentSetLoginShell(filesDir, null, env, null, "$TERMUX_PREFIX/bin/zsh"))

        val link = termuxShellLink()
        assertTrue(Files.isSymbolicLink(link.toPath()))
        assertEquals("$TERMUX_PREFIX/bin/zsh", Files.readSymbolicLink(link.toPath()).toString())
        assertEquals("$TERMUX_PREFIX/bin/zsh", environmentLoginShell(filesDir, env, null))

        // Switching back rewrites the same link atomically.
        assertTrue(environmentSetLoginShell(filesDir, null, env, null, "$TERMUX_PREFIX/bin/bash"))
        assertEquals("$TERMUX_PREFIX/bin/bash", Files.readSymbolicLink(link.toPath()).toString())
    }

    @Test
    fun `setLoginShell refuses an uninstalled termux prefix`() = runBlocking {
        // No usr/ at all: no candidates, so nothing is an allowed choice.
        assertTrue(termuxAvailableShells(filesDir, 7).isEmpty())
        assertFalse(
            environmentSetLoginShell(filesDir, null, environment(RuntimeKind.Termux), null, "$TERMUX_PREFIX/bin/zsh"),
        )
        assertFalse(termuxShellLink().exists())
    }

    @Test
    fun `unreadable passwd falls back to bash without throwing`() {
        val rootfs = rootfs()
        executable(File(rootfs, "bin/bash"))
        // A directory at etc/passwd fails readText() with IOException on every OS and uid.
        File(rootfs, "etc/passwd").mkdirs()

        assertEquals("/bin/bash", rootfsLoginShell(rootfs, 0))
    }

    @Test
    fun `setLoginShell returns false when passwd write fails`() = runBlocking {
        val env = environment(RuntimeKind.PRoot)
        val rootfs = File(filesDir, "environments/${env.id}/rootfs")
        executable(File(rootfs, "bin/bash"))
        executable(File(rootfs, "bin/zsh"))
        File(rootfs, "etc/shells").apply {
            parentFile?.mkdirs()
            writeText("/bin/bash\n/bin/zsh\n")
        }
        val original = "root:x:0:0:root:/root:/bin/bash\n"
        val passwd = File(rootfs, "etc/passwd").apply { writeText(original) }
        val etcDir = passwd.parentFile!!
        Files.setPosixFilePermissions(etcDir.toPath(), PosixFilePermissions.fromString("r-xr-xr-x"))
        try {
            // Skip under root where DAC_OVERRIDE permits writing into a 0555 directory.
            val blocked = try {
                File.createTempFile(".probe", ".tmp", etcDir).delete()
                false
            } catch (_: java.io.IOException) {
                true
            }
            assumeTrue("requires non-root uid so 0555 blocks temp file creation", blocked)

            assertFalse(environmentSetLoginShell(filesDir, null, env, null, "/bin/zsh"))
            assertEquals(original, passwd.readText())
        } finally {
            Files.setPosixFilePermissions(etcDir.toPath(), PosixFilePermissions.fromString("rwxr-xr-x"))
        }
    }

    // endregion

    // region backend-facing dispatch

    @Test
    fun `avf and plugin runtimes report no shell support`() = runBlocking {
        for (runtime in listOf(RuntimeKind.Avf, RuntimeKind.Plugin)) {
            val env = environment(runtime)
            assertNull(environmentLoginShell(filesDir, env, null))
            assertNull(environmentAvailableShells(filesDir, env, null))
            assertFalse(environmentSetLoginShell(filesDir, null, env, null, "/bin/zsh"))
        }
    }

    // endregion
}
