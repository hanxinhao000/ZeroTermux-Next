package dev.zerotermux.environment.data

import android.system.Os
import android.util.Log
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.runtime.RuntimePaths
import dev.zerotermux.runtime.TERMUX_PREFIX
import dev.zerotermux.runtime.data.ChrootLaunch
import dev.zerotermux.runtime.data.TERMUX_CACHE
import dev.zerotermux.runtime.data.TERMUX_HOME
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val TAG = "LoginShell"

private fun logWarn(message: String, error: Throwable? = null) {
    if (error == null) Log.w(TAG, message) else Log.w(TAG, message, error)
}

/**
 * Shell basenames that accept `-l` as their login-shell flag. Anything else — busybox,
 * es, xonsh and scripts named otherwise — gets no flag rather than a rejected argument.
 */
private val LOGIN_ARG_SHELLS = setOf(
    "ash", "bash", "csh", "dash", "fish", "ksh", "mksh", "nu", "posh", "sh", "tcsh", "yash", "zsh",
)

/**
 * The argument list that turns [shell] — a guest-absolute path — into a login shell:
 * `-l` for the shells known to take it, nothing for the rest.
 */
internal fun loginShellArgs(shell: String): List<String> =
    if (File(shell).name in LOGIN_ARG_SHELLS) listOf("-l") else emptyList()

/**
 * The uid a rootfs session runs with, which decides whose /etc/passwd line applies:
 * every engine presents root except a PRoot profile with fake root off, where the
 * process keeps the app's own uid — a uid no stock passwd has an entry for.
 */
internal fun rootfsSessionUid(runtime: RuntimeKind, fakeRoot: Boolean?): Int =
    if (runtime == RuntimeKind.PRoot && fakeRoot == false) Os.getuid() else 0

/**
 * A guest file is an executable when it resolves to a regular file carrying at least
 * one execute bit — the same verdict the guest's root gets, independent of which uid
 * the app process itself runs with.
 */
internal fun isExecutableFile(file: File): Boolean {
    val path = file.toPath()
    if (!Files.isRegularFile(path)) return false
    return try {
        Files.getPosixFilePermissions(path).any { it.name.endsWith("EXECUTE") }
    } catch (e: IOException) {
        logWarn("cannot inspect permissions of ${file.path}: ${e.message}", e)
        false
    }
}

/**
 * The host file a guest path really is after following symlinks the way the guest
 * would: [mapGuestPath] turns a guest-absolute path into its host file, absolute
 * link targets stay inside that same guest view and relative ones resolve against
 * the link's own directory — so a rootfs's `/bin/zsh -> /usr/bin/zsh` lands on
 * `<rootfs>/usr/bin/zsh`, never on the device's /usr/bin. The depth cap mirrors the
 * kernel's ELOOP: a cyclic chain resolves to its last file and fails the checks.
 *
 * [hostRoot] is the rootfs's own directory when the guest view is one: an absolute
 * link target that resolves to nothing guest-side may still be a host path —
 * PRoot's link2symlink and the unpacker's hard-link groups leave member names as
 * symlinks to ".l2s."/".proot.l2s." intermediates whose texts only exist on the
 * host — so those are resolved host-side, confined to [hostRoot].
 */
private fun resolveGuestPath(
    mapGuestPath: (String) -> File,
    guestPath: String,
    hostRoot: File? = null,
    depth: Int = 0,
): File {
    if (depth > 40) return mapGuestPath(guestPath)
    val host = mapGuestPath(guestPath)
    if (!Files.isSymbolicLink(host.toPath())) return host
    val target = try {
        Files.readSymbolicLink(host.toPath()).toString()
    } catch (e: IOException) {
        logWarn("cannot read symlink ${host.path}: ${e.message}", e)
        return host
    }
    if (target.startsWith("/")) {
        val guestResolved = resolveGuestPath(mapGuestPath, target, hostRoot, depth + 1)
        if (guestResolved.exists() || Files.isSymbolicLink(guestResolved.toPath())) {
            return guestResolved
        }
        return resolveLink2SymlinkTarget(hostRoot, target) ?: guestResolved
    }
    val resolved = normalizeGuestPath("${guestPath.substringBeforeLast('/').ifEmpty { "" }}/$target")
    return resolveGuestPath(mapGuestPath, resolved, hostRoot, depth + 1)
}

/**
 * The host file a link2symlink member's absolute link text names, or null when
 * [target] is not link2symlink machinery or resolves outside [hostRoot]. Only
 * ".l2s."/".proot.l2s." intermediate names qualify — the same recognition
 * proot-distro's l2s rewrite uses — so an ordinary absolute link that happens to
 * land inside the rootfs keeps its guest-dangling verdict.
 */
private fun resolveLink2SymlinkTarget(hostRoot: File?, target: String): File? {
    if (hostRoot == null) return null
    val name = target.substringAfterLast('/')
    if (!name.startsWith(".l2s.") && !name.startsWith(".proot.l2s.")) return null
    val resolved = try {
        File(target).canonicalFile
    } catch (e: IOException) {
        logWarn("cannot resolve link2symlink target $target (${e.message})", e)
        return null
    }
    val root = try {
        hostRoot.canonicalFile
    } catch (e: IOException) {
        logWarn("cannot resolve rootfs ${hostRoot.path} (${e.message})", e)
        return null
    }
    return resolved.takeIf {
        it.toPath() == root.toPath() || it.toPath().startsWith(root.toPath())
    }
}

/** The host file behind a guest-absolute path inside a rootfs environment. */
private fun rootfsGuestFile(rootfsDir: File, guestPath: String): File =
    resolveGuestPath({ File(rootfsDir, it.removePrefix("/")) }, guestPath, hostRoot = rootfsDir)

// -- rootfs /etc/passwd -------------------------------------------------------

/**
 * The first /etc/passwd line whose uid field is [uid], as its colon-separated fields,
 * or null when the file has no such entry. getpwuid answers the same first match, so
 * `chsh` inside the guest edits exactly this line.
 */
private fun passwdEntryForUid(content: String, uid: Int): List<String>? =
    content.lineSequence()
        .map { it.split(':') }
        .firstOrNull { fields -> fields.size >= 3 && fields[2].toIntOrNull() == uid }

/** The shell field (seventh, index 6) of [uid]'s passwd line; null when absent or empty. */
internal fun passwdShellForUid(content: String, uid: Int): String? =
    passwdEntryForUid(content, uid)?.getOrNull(6)?.ifEmpty { null }

/**
 * [content] rewritten so [uid]'s first passwd line carries [shell] in its seventh
 * field; every other byte — other lines, the line's remaining fields — is preserved.
 * Null when no line matches [uid] or the match has no seventh field.
 */
internal fun passwdWithShell(content: String, uid: Int, shell: String): String? {
    val lines = content.split('\n').toMutableList()
    for (index in lines.indices) {
        val fields = lines[index].split(':')
        if (fields.size < 7 || fields[2].toIntOrNull() != uid) continue
        val head = fields.subList(0, 6).joinToString(":")
        val tail = if (fields.size > 7) ":" + fields.subList(7, fields.size).joinToString(":") else ""
        lines[index] = "$head:$shell$tail"
        return lines.joinToString("\n")
    }
    return null
}

/**
 * The shell a rootfs session starts: [uid]'s /etc/passwd shell when it names an
 * executable inside the rootfs, the traditional bash-then-sh probe otherwise. Every
 * rejection is logged with its reason — a passwd edit the user made is honored or
 * reported, never silently skipped.
 */
internal fun rootfsLoginShell(rootfsDir: File, uid: Int): String {
    val passwd = File(rootfsDir, "etc/passwd")
    val content = try {
        passwd.readText()
    } catch (e: IOException) {
        logWarn("rootfs ${rootfsDir.path}: ${passwd.path} unreadable (${e.message}), using default shell", e)
        return rootfsShell(rootfsDir)
    }
    val fields = passwdEntryForUid(content, uid)
    if (fields == null) {
        logWarn("rootfs ${rootfsDir.path}: no passwd entry for uid $uid, using default shell")
        return rootfsShell(rootfsDir)
    }
    val shell = fields.getOrNull(6)?.takeIf { it.isNotEmpty() }
    if (shell == null) {
        logWarn("rootfs ${rootfsDir.path}: uid $uid has an empty shell field, using default shell")
        return rootfsShell(rootfsDir)
    }
    if (!shell.startsWith("/")) {
        logWarn("rootfs ${rootfsDir.path}: uid $uid shell '$shell' is not absolute, using default shell")
        return rootfsShell(rootfsDir)
    }
    if (!isExecutableFile(rootfsGuestFile(rootfsDir, shell))) {
        logWarn("rootfs ${rootfsDir.path}: uid $uid shell '$shell' is not executable, using default shell")
        return rootfsShell(rootfsDir)
    }
    return shell
}

/**
 * The shells a rootfs session may be pointed at: the executable entries of the
 * rootfs's /etc/shells, deduplicated by the file they resolve to — /bin/zsh and
 * /usr/bin/zsh are one file on usrmerge systems. When several spellings share a
 * file, [preferred] (the shell /etc/passwd currently names) keeps its spelling.
 */
internal fun rootfsAvailableShells(rootfsDir: File, preferred: String?): List<String> {
    val shellsFile = File(rootfsDir, "etc/shells")
    val content = try {
        shellsFile.readText()
    } catch (e: IOException) {
        logWarn("rootfs ${rootfsDir.path}: ${shellsFile.path} unreadable (${e.message})", e)
        return emptyList()
    }
    val byTarget = LinkedHashMap<String, String>()
    for (raw in content.split('\n')) {
        val line = raw.substringBefore('#').trim()
        if (line.isEmpty() || !line.startsWith("/")) continue
        val host = rootfsGuestFile(rootfsDir, line)
        if (!isExecutableFile(host)) continue
        val target = try {
            host.canonicalPath
        } catch (e: IOException) {
            logWarn("rootfs ${rootfsDir.path}: cannot canonicalize ${host.path} (${e.message})", e)
            continue
        }
        val kept = byTarget[target]
        if (kept == null || (kept != preferred && line == preferred)) {
            byTarget[target] = line
        }
    }
    return byTarget.values.toList()
}

/**
 * The rootfs's /etc/passwd text with [uid]'s seventh field set to [shell], or null —
 * the reason logged — when [shell] is not in [allowed], the user has no passwd line,
 * or the file is unreadable. Shared by the direct write and the su-mediated one so
 * both enforce the same gate before touching anything.
 */
internal fun rootfsUpdatedPasswd(
    rootfsDir: File,
    uid: Int,
    shell: String,
    allowed: List<String>,
): String? {
    if (shell !in allowed) {
        logWarn("rootfs ${rootfsDir.path}: refusing unlisted shell '$shell'")
        return null
    }
    val passwd = File(rootfsDir, "etc/passwd")
    val content = try {
        passwd.readText()
    } catch (e: IOException) {
        logWarn("rootfs ${rootfsDir.path}: ${passwd.path} unreadable (${e.message}), login shell unchanged", e)
        return null
    }
    if (passwdEntryForUid(content, uid) == null) {
        logWarn("rootfs ${rootfsDir.path}: no passwd entry for uid $uid, login shell unchanged")
        return null
    }
    return passwdWithShell(content, uid, shell) ?: run {
        logWarn("rootfs ${rootfsDir.path}: uid $uid's passwd line has no shell field, login shell unchanged")
        null
    }
}

/**
 * Writes already-validated passwd [content] over the rootfs's etc/passwd: a temporary
 * file beside the target, an atomic rename, and the original permission bits copied
 * over — the PRoot and chroot-ng rootfs trees stay app-owned, so the renamed file
 * keeps its owner. False, with the reason logged, when the write fails.
 */
internal fun writeRootfsPasswd(rootfsDir: File, content: String): Boolean {
    val passwd = File(rootfsDir, "etc/passwd")
    return try {
        val permissions = Files.getPosixFilePermissions(passwd.toPath())
        passwd.parentFile?.mkdirs()
        val temporary = File.createTempFile(".passwd.", ".tmp", passwd.parentFile)
        try {
            temporary.writeText(content)
            Files.setPosixFilePermissions(temporary.toPath(), permissions)
            Files.move(
                temporary.toPath(),
                passwd.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } finally {
            if (temporary.exists()) temporary.delete()
        }
        true
    } catch (e: IOException) {
        logWarn("rootfs ${rootfsDir.path}: ${passwd.path} write failed (${e.message})", e)
        false
    }
}

/**
 * The script a root-owned rootfs's passwd write runs through su: [stagingPath]
 * already holds the new content — [rootfsUpdatedPasswd]'s output, written by the
 * app — and the script clones the live file's mode, owner and timestamps onto a
 * sibling temporary, swaps in the staged content and renames it over the target,
 * so the write stays atomic and the attributes survive. `cp -p` plus a truncating
 * `cat` keeps the temporary's inode, which is what carries the copied attributes.
 */
internal fun loginShellWriteScript(passwdPath: String, stagingPath: String): String = buildString {
    append("set -e\n")
    append("P=").append(ChrootLaunch.shellQuote(passwdPath)).append('\n')
    append("N=").append(ChrootLaunch.shellQuote(stagingPath)).append('\n')
    append("T=\"\$P.ztmp\"\n")
    append("rm -f \"\$T\"\n")
    append("cp -p \"\$P\" \"\$T\"\n")
    append("cat \"\$N\" > \"\$T\"\n")
    append("mv \"\$T\" \"\$P\"\n")
    append("rm -f \"\$N\"\n")
}

/**
 * The elevated half of the rootfs passwd write: for a rootfs whose files are
 * root-owned — a chroot environment after its ownership restore, or one that ran
 * chroot before switching runtimes, marked by `.owners-restored` — the app cannot
 * create the temporary file inside etc/, so a su script lands the staged content.
 * The staging file and the script itself live in the environment directory, which
 * stays app-owned. False when there is no su or the script fails.
 */
private suspend fun writeRootfsPasswdElevated(
    paths: RuntimePaths?,
    envDir: File,
    passwd: File,
    updated: String,
): Boolean {
    val p = paths?.takeIf { it.suPath != null } ?: return false
    return try {
        val staging = File.createTempFile(".login-shell-", ".passwd", envDir)
        val script = File.createTempFile(".login-shell-", ".sh", envDir)
        try {
            staging.writeText(updated)
            script.writeText(loginShellWriteScript(passwd.path, staging.path))
            val spec = ChrootLaunch.suSpec(p, "sh ${ChrootLaunch.shellQuote(script.path)}")
            val outcome = runLaunchSpec(spec, LOGIN_SHELL_WRITE_TIMEOUT_MS)
            if (!outcome.ok) {
                logWarn(
                    "rootfs ${passwd.path}: elevated passwd write failed " +
                        "(exit=${outcome.exitCode}, timedOut=${outcome.timedOut}): ${outcome.output}",
                )
            }
            outcome.ok
        } finally {
            staging.delete()
            script.delete()
        }
    } catch (e: IOException) {
        logWarn("rootfs ${passwd.path}: elevated passwd write failed (${e.message})", e)
        false
    }
}

private const val LOGIN_SHELL_WRITE_TIMEOUT_MS = 30_000L

// -- Termux -------------------------------------------------------------------

/**
 * Maps a guest-absolute path of a Termux session to the host file behind it: the
 * bound prefix, home and cache directories land on the environment's own
 * directories, everything else is the same absolute path on the host.
 */
private fun termuxHostFile(filesDir: File, id: Long, guestPath: String): File {
    fun under(prefix: String, dir: File): File? = when {
        guestPath == prefix -> dir
        guestPath.startsWith("$prefix/") -> File(dir, guestPath.removePrefix("$prefix/"))
        else -> null
    }
    return under(TERMUX_PREFIX, termuxPrefixDir(filesDir, id))
        ?: under(TERMUX_HOME, termuxHomeDir(filesDir, id))
        ?: under(TERMUX_CACHE, termuxCacheDir(filesDir, id))
        ?: File(guestPath)
}

/** The host file behind a guest-absolute path of a Termux session, links followed guest-side. */
private fun termuxGuestFile(filesDir: File, id: Long, guestPath: String): File =
    resolveGuestPath({ termuxHostFile(filesDir, id, it) }, guestPath)

/** Lexical cleanup of a guest path: "." and ".." resolve without touching the filesystem. */
private fun normalizeGuestPath(path: String): String {
    val segments = ArrayDeque<String>()
    for (segment in path.split('/')) {
        when (segment) {
            "", "." -> Unit
            ".." -> if (segments.isNotEmpty()) segments.removeLast()
            else -> segments.addLast(segment)
        }
    }
    return "/" + segments.joinToString("/")
}

/**
 * The guest path ~/.termux/shell selects, or null when there is no usable choice.
 * Follows termux-tools' convention (scripts/login.in, scripts/chsh.in in
 * termux/termux-tools): the file may be a symlink to the shell or an executable
 * file itself; its target must be an executable regular file and must not be the
 * prefix's `login` script, which would recurse. A canonical target named busybox
 * runs as the prefix's ash, matching what termux-app's own session setup did.
 */
private fun termuxShellChoice(filesDir: File, id: Long): String? {
    val link = File(termuxHomeDir(filesDir, id), ".termux/shell")
    val path = link.toPath()
    val guest: String
    when {
        Files.isSymbolicLink(path) -> {
            val raw = try {
                Files.readSymbolicLink(path).toString()
            } catch (e: IOException) {
                logWarn("termux environment $id: ${link.path} unreadable (${e.message}), using default shell", e)
                return null
            }
            guest = if (raw.startsWith("/")) {
                raw
            } else {
                normalizeGuestPath("${TERMUX_HOME}/.termux/$raw")
            }
        }
        link.isFile -> guest = "${TERMUX_HOME}/.termux/shell"
        else -> return null
    }
    val host = termuxGuestFile(filesDir, id, guest)
    if (!isExecutableFile(host)) {
        logWarn("termux environment $id: ${link.path} target '$guest' is not executable, using default shell")
        return null
    }
    // termux-tools' login.in rejects the prefix's own login script by file identity
    // (`-ef`), not by spelling: any link chain resolving to it would recurse the same way.
    val loginHost = termuxGuestFile(filesDir, id, "$TERMUX_PREFIX/bin/login")
    if (Files.exists(loginHost.toPath())) {
        val isLogin = try {
            Files.isSameFile(host.toPath(), loginHost.toPath())
        } catch (e: IOException) {
            logWarn("termux environment $id: cannot verify ${link.path} against login (${e.message}), using default shell", e)
            return null
        }
        if (isLogin) {
            logWarn("termux environment $id: ${link.path} resolves to $TERMUX_PREFIX/bin/login, using default shell")
            return null
        }
    }
    if (host.name == "busybox") return "$TERMUX_PREFIX/bin/ash"
    return guest
}

/**
 * The program a Termux session starts. termux-app runs the prefix's login script when it
 * exists: login reads ~/.termux/shell itself, sets SHELL, the termux-exec preload and the
 * motd, then runs the shell as a login shell. Without login, termux-app starts the first of
 * the remaining shells, which [loginShellArgs] makes a login shell.
 */
internal fun termuxLoginShell(filesDir: File, id: Long): String =
    TERMUX_SESSION_PROGRAMS
        .map { "$TERMUX_PREFIX/bin/$it" }
        .firstOrNull { isExecutableFile(termuxGuestFile(filesDir, id, it)) }
        ?: termuxShell(filesDir, id)

/** The programs termux-app tries to start a Termux session, in its order. */
private val TERMUX_SESSION_PROGRAMS = listOf("login", "bash", "zsh", "fish", "sh")

/**
 * The shell a Termux session will run, as the interface reports it: when login starts the
 * session, the ~/.termux/shell choice login itself would make, else the default; otherwise
 * the program [termuxLoginShell] starts.
 */
internal fun termuxReportedShell(filesDir: File, id: Long): String {
    val program = termuxLoginShell(filesDir, id)
    return if (program == "$TERMUX_PREFIX/bin/login") {
        termuxShellChoice(filesDir, id) ?: termuxShell(filesDir, id)
    } else {
        program
    }
}

/**
 * The shells a Termux session may be pointed at: the executable candidates in
 * the environment's $PREFIX/bin, as guest-absolute paths.
 */
internal fun termuxAvailableShells(filesDir: File, id: Long): List<String> =
    TERMUX_SHELL_CANDIDATES
        .map { "$TERMUX_PREFIX/bin/$it" }
        .filter { isExecutableFile(termuxGuestFile(filesDir, id, it)) }

/**
 * Points the environment's ~/.termux/shell at [shell] — a guest-absolute path —
 * the way termux-tools' `chsh -s` does: a symlink whose target is the absolute
 * path. Written through a temporary link and an atomic rename so a session never
 * observes a half-made choice. False, with the reason logged, when [shell] is not
 * in [allowed] or the write fails.
 */
internal fun writeTermuxLoginShell(
    filesDir: File,
    id: Long,
    shell: String,
    allowed: List<String>,
): Boolean {
    if (shell !in allowed) {
        logWarn("termux environment $id: refusing unlisted shell '$shell'")
        return false
    }
    val dir = File(termuxHomeDir(filesDir, id), ".termux")
    val target = File(dir, "shell")
    return try {
        dir.mkdirs()
        val temporary = File(dir, ".shell.tmp")
        try {
            Files.deleteIfExists(temporary.toPath())
            Files.createSymbolicLink(temporary.toPath(), File(shell).toPath())
            Files.move(
                temporary.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } finally {
            Files.deleteIfExists(temporary.toPath())
        }
        true
    } catch (e: IOException) {
        logWarn("termux environment $id: ~/.termux/shell write failed (${e.message})", e)
        false
    }
}

/** Shell names probed for the "shells" picker, in the order they are offered. */
private val TERMUX_SHELL_CANDIDATES = listOf(
    "bash", "zsh", "fish", "dash", "ksh", "mksh", "sh", "ash", "tcsh", "csh", "nu", "posh", "yash",
    "xonsh", "elvish",
)

// -- backend-facing resolution -------------------------------------------------

/**
 * The shell [environment]'s next session starts — what `loginShell` reports:
 * Termux follows ~/.termux/shell, rootfs environments their session user's passwd
 * line. Null where the runtime has no session shell to choose (AVF, plugin
 * runtimes): the backend expresses "unsupported" as null on all three calls.
 */
internal suspend fun environmentLoginShell(
    filesDir: File,
    environment: LinuxEnvironment,
    profile: RuntimeProfile?,
): String? = withContext(Dispatchers.IO) {
    when (environment.runtime) {
        RuntimeKind.Termux -> termuxReportedShell(filesDir, environment.id)
        RuntimeKind.PRoot, RuntimeKind.ChrootNg, RuntimeKind.Chroot ->
            rootfsLoginShell(
                environmentRootfsDir(filesDir, environment),
                rootfsSessionUid(environment.runtime, profile?.fakeRoot),
            )
        else -> null
    }
}

/**
 * The guest-absolute shells [environment]'s sessions may start with — what
 * `availableShells` reports. Null like [environmentLoginShell] for runtimes with
 * no choice; an empty list means the runtime supports one but found no shell.
 */
internal suspend fun environmentAvailableShells(
    filesDir: File,
    environment: LinuxEnvironment,
    profile: RuntimeProfile?,
): List<String>? = withContext(Dispatchers.IO) {
    when (environment.runtime) {
        RuntimeKind.Termux -> termuxAvailableShells(filesDir, environment.id)
        RuntimeKind.PRoot, RuntimeKind.ChrootNg, RuntimeKind.Chroot -> {
            val rootfs = environmentRootfsDir(filesDir, environment)
            rootfsAvailableShells(
                rootfs,
                rootfsLoginShell(rootfs, rootfsSessionUid(environment.runtime, profile?.fakeRoot)),
            )
        }
        else -> null
    }
}

/**
 * Points [environment]'s future sessions at [shell] — what `setLoginShell` does.
 * [shell] must come from [environmentAvailableShells]; a running environment picks
 * the change up from its next session. False when the runtime is unsupported, the
 * environment's files are gone, the shell is not listed, or the write failed —
 * [paths] is null only where no su path exists (the tests' fake backend).
 */
internal suspend fun environmentSetLoginShell(
    filesDir: File,
    paths: RuntimePaths?,
    environment: LinuxEnvironment,
    profile: RuntimeProfile?,
    shell: String,
): Boolean = withContext(Dispatchers.IO) {
    when (environment.runtime) {
        RuntimeKind.Termux -> writeTermuxLoginShell(
            filesDir, environment.id, shell, termuxAvailableShells(filesDir, environment.id),
        )
        RuntimeKind.PRoot, RuntimeKind.ChrootNg, RuntimeKind.Chroot -> {
            val rootfs = environmentRootfsDir(filesDir, environment)
            val uid = rootfsSessionUid(environment.runtime, profile?.fakeRoot)
            val allowed = rootfsAvailableShells(
                rootfs, rootfsLoginShell(rootfs, uid),
            )
            val updated = rootfsUpdatedPasswd(rootfs, uid, shell, allowed)
                ?: return@withContext false
            // `.owners-restored` marks a rootfs the ownership pass made root-owned;
            // until it lands the tree is still app-owned and writes directly.
            val envDir = rootfs.parentFile ?: return@withContext false
            if (File(envDir, ChrootOwnership.RESTORED_NAME).isFile) {
                writeRootfsPasswdElevated(paths, envDir, File(rootfs, "etc/passwd"), updated)
            } else {
                writeRootfsPasswd(rootfs, updated)
            }
        }
        else -> false
    }
}
