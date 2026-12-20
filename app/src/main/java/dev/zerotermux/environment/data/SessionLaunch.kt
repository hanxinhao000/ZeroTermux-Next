package dev.zerotermux.environment.data

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import androidx.core.content.ContextCompat
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.DirectoryBind
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.isSharedStoragePath
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.SessionStart
import dev.zerotermux.runtime.ChrootBind
import dev.zerotermux.runtime.ChrootOptions
import dev.zerotermux.runtime.LaunchSpec
import dev.zerotermux.runtime.RuntimePaths
import dev.zerotermux.runtime.TERMUX_PREFIX
import dev.zerotermux.runtime.data.ChrootLaunch
import dev.zerotermux.runtime.data.ChrootNgLaunch
import dev.zerotermux.runtime.data.FakeProcFiles
import dev.zerotermux.runtime.data.ProotLaunch
import dev.zerotermux.runtime.data.TERMUX_HOME
import dev.zerotermux.runtime.data.TermuxAm
import dev.zerotermux.runtime.data.TermuxSu
import dev.zerotermux.runtime.data.ZtLib
import dev.zerotermux.runtime.data.termuxEnvironmentFile
import dev.zerotermux.runtime.data.termuxShellEnvironment
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Where a rootfs environment's unpacked root filesystem lives: next to its home, under the
 * same per-environment directory the documents provider uses.
 */
internal fun environmentRootfsDir(filesDir: File, environment: LinuxEnvironment): File =
    File(filesDir, "environments/${environment.id}/rootfs")

/**
 * Whether the environment's own files really sit on this device — the line between a real
 * pty session and an environment that was never installed. Termux counts once its bootstrap
 * prefix is unpacked; a rootfs environment counts once its rootfs is fully installed
 * (directory plus the setup marker, so a session never attaches to a half-configured
 * rootfs); AVF has no files to check and never qualifies.
 */
internal fun environmentFilesPresent(filesDir: File, environment: LinuxEnvironment): Boolean =
    when (environment.runtime) {
        RuntimeKind.Termux -> termuxPrefixDir(filesDir, environment.id).isDirectory
        RuntimeKind.PRoot, RuntimeKind.ChrootNg, RuntimeKind.Chroot, RuntimeKind.Plugin ->
            rootfsConfigured(environmentRootfsDir(filesDir, environment)) &&
                rootfsReadyMarker(filesDir, environment.id).isFile
        RuntimeKind.Avf -> false
    }

/**
 * The command a plugin runtime's `start`/`status` response gave for new sessions in
 * [environmentId], or null for the rootfs shell. The environment backend writes it when a
 * runtime call answers and clears it when the runtime stops; sessions opened afterwards
 * run it inside the rootfs through the same PRoot launch plugin scripts use.
 */
internal object PluginSessionCommands {
    private val commands = HashMap<Long, String>()

    @Synchronized
    fun set(environmentId: Long, command: String?) {
        if (command.isNullOrBlank()) commands.remove(environmentId) else commands[environmentId] = command
    }

    @Synchronized
    fun get(environmentId: Long): String? = commands[environmentId]

    @Synchronized
    fun clear(environmentId: Long) {
        commands.remove(environmentId)
    }
}

/**
 * What `environment.start` links added for the sessions one start brings up: variables and
 * directory binds. The backend sets them before the start's work runs and clears them when
 * the environment stops; every session launched in between reads them here, so sessions the
 * person opens later in the same run get them too.
 */
internal object SessionAdditions {
    data class Added(val variables: Map<String, String>, val binds: List<DirectoryBind>) {
        val isEmpty: Boolean get() = variables.isEmpty() && binds.isEmpty()
    }

    private val none = Added(emptyMap(), emptyList())
    private val added = HashMap<Long, Added>()

    @Synchronized
    fun set(environmentId: Long, additions: Added) {
        if (additions.isEmpty) added.remove(environmentId) else added[environmentId] = additions
    }

    @Synchronized
    fun get(environmentId: Long): Added = added[environmentId] ?: none

    @Synchronized
    fun clear(environmentId: Long) {
        added.remove(environmentId)
    }
}

/**
 * The default shell of a Termux environment — the guest path of bash when the bootstrap
 * installed it, sh otherwise. The prefix location inside the guest is fixed by
 * [ProotLaunch.termuxLaunch]. Sessions start [termuxLoginShell]'s program, which is login
 * whenever the prefix has it, and login applies the ~/.termux/shell choice itself.
 */
internal fun termuxShell(filesDir: File, id: Long): String {
    return if (File(termuxPrefixDir(filesDir, id), "bin/bash").isFile) {
        "$TERMUX_PREFIX/bin/bash"
    } else {
        "$TERMUX_PREFIX/bin/sh"
    }
}

/** The default shell inside a rootfs environment: /bin/bash when present, /bin/sh otherwise. */
internal fun rootfsShell(rootfsDir: File): String =
    if (File(rootfsDir, "bin/bash").isFile) "/bin/bash" else "/bin/sh"

/**
 * The LaunchSpec that opens a login shell in [environment]. The caller probes
 * the environment first and passes the result: [shell] is the guest-absolute
 * path of its bash when present, sh otherwise, and [homeDir] is the
 * guest-absolute home directory the shell starts in and gets as HOME.
 * [rootfsDir] is the host path of the environment's rootfs; Termux ignores it
 * together with [homeDir] and [profile] because its prefix layout is fixed — its
 * own `environments/<id>` directory supplies the bound files/ and tcache/.
 *
 * A non-empty [sessionDnsContent] result means the caller must write it to
 * [ChrootLaunch.resolvConfPath] before launch: every engine binds that file
 * over /etc/resolv.conf (PRoot and chroot-ng through a -b entry, chroot
 * through ruri's own resolv.conf bind).
 *
 * [rootManager] is what [detectRootManager] found; a Termux session tells its `su` wrapper
 * whether the Android su is MagiskSU from it (see [TermuxSu.launcherEnv]).
 */
internal fun sessionLaunch(
    environment: LinuxEnvironment,
    profile: RuntimeProfile?,
    paths: RuntimePaths,
    rootfsDir: String,
    homeDir: String,
    shell: String,
    sharedStorageReadable: Boolean = true,
    rootManager: String? = null,
    start: SessionStart? = null,
    startDirectory: String? = null,
): LaunchSpec {
    require(shell.startsWith("/")) { "shell must be an absolute guest path: $shell" }
    require(homeDir.startsWith("/")) { "homeDir must be an absolute guest path: $homeDir" }
    return when (environment.runtime) {
        RuntimeKind.Termux -> {
            val filesDir = File(paths.filesDir)
            val envDir = termuxEnvDir(filesDir, environment.id)
            ProotLaunch.termuxLaunch(
                paths,
                envDir.path,
                start?.command?.first() ?: shell,
                start?.command?.drop(1) ?: loginShellArgs(shell),
                // A start's variables are added to the session's own, as SessionStart documents.
                termuxSessionEnv(paths, environment.id, shell) + start?.variables.orEmpty(),
                binds = listOf(ZtLib.bind(filesDir, termux = true)) +
                    TermuxAm.binds(filesDir) +
                    SessionAdditions.get(environment.id).binds.map { ChrootBind(it.host, it.guest, it.readOnly) },
                suPath = paths.suPath,
                suLauncher = TermuxSu.launcherEnv(
                    filesDir, paths.nativeLibraryDir, envDir, magiskSu = rootManager == MAGISK_ROOT_MANAGER,
                ),
                workDir = start?.workingDirectory ?: startDirectory
                    ?: readTermuxProperties(filesDir, environment.id).defaultWorkingDirectory,
            )
        }
        RuntimeKind.Avf -> error("AVF environments have no session launch yet")
        RuntimeKind.Plugin -> error("plugin runtimes build their launch in environmentLaunchSpec")
        RuntimeKind.PRoot, RuntimeKind.ChrootNg, RuntimeKind.Chroot ->
            rootfsSession(environment, profile, paths, rootfsDir, homeDir, shell, sharedStorageReadable, start)
    }
}

/**
 * The resolv.conf content for [profile]'s DNS servers, or null when the
 * profile sets none and the rootfs keeps the file its setup wrote. The caller
 * writes a non-null result to [ChrootLaunch.resolvConfPath] before launch.
 */
internal fun sessionDnsContent(profile: RuntimeProfile): String? =
    profile.dns.takeIf { it.isNotEmpty() }?.let(ChrootLaunch::resolvConfContent)

/**
 * The LaunchSpec that runs a login shell — or, once the caller swaps the program, a plugin
 * script — in [environment]. Returns null for runtimes with no launch path (AVF). For rootfs
 * runtimes the profile's DNS servers are written to resolv.conf first, which every engine
 * binds into the environment. The caller checks [environmentFilesPresent] itself: a missing
 * rootfs still produces a spec, it just cannot start.
 */
internal fun environmentLaunchSpec(
    filesDir: File,
    paths: RuntimePaths,
    environment: LinuxEnvironment,
    profile: RuntimeProfile?,
    sharedStorageReadable: Boolean = true,
    rootManager: String? = null,
    /** How the session's program starts when a `session.open@1` link changed it; null for the usual login shell. */
    start: SessionStart? = null,
    /** The guest directory a Termux session starts in when no link chose one; null for the environment default. */
    startDirectory: String? = null,
): LaunchSpec? = when (environment.runtime) {
    RuntimeKind.Termux -> {
        prepareTermuxEnvironment(filesDir, environment.id, paths)
        sessionLaunch(
            environment, null, paths,
            rootfsDir = "", homeDir = "/",
            shell = termuxLoginShell(filesDir, environment.id),
            sharedStorageReadable = sharedStorageReadable,
            rootManager = rootManager,
            start = start,
            startDirectory = startDirectory,
        )
    }
    RuntimeKind.PRoot, RuntimeKind.ChrootNg, RuntimeKind.Chroot -> {
        val rootfs = environmentRootfsDir(filesDir, environment)
        // The profile's DNS list must land in resolv.conf before the launch binds it.
        profile?.let { sessionDnsContent(it) }?.let { content ->
            writeIfChanged(
                File(ChrootLaunch.resolvConfPath(rootfs.path)).apply { parentFile?.mkdirs() },
                content,
            )
        }
        if (environment.runtime == RuntimeKind.PRoot) writeFakeProcFiles(rootfs)
        sessionLaunch(
            environment, profile, paths,
            rootfsDir = rootfs.path,
            homeDir = rootfsHome(profile),
            shell = rootfsLoginShell(rootfs, rootfsSessionUid(environment.runtime, profile?.fakeRoot)),
            sharedStorageReadable = sharedStorageReadable,
            start = start,
        ).let { spec ->
            if (environment.runtime == RuntimeKind.PRoot) spec.withLink2SymlinkDir(rootfs) else spec
        }
    }
    RuntimeKind.Plugin -> pluginRuntimeLaunch(filesDir, paths, environment, start)
        .withLink2SymlinkDir(environmentRootfsDir(filesDir, environment))
    RuntimeKind.Avf -> null
}

/**
 * Brings [id]'s Termux files up to date before a launch. Launching a session makes [id] the
 * default environment and re-points the default links. The environment's own files are
 * written only while its prefix is installed: creating them here would make an uninstalled
 * environment look installed. `$PREFIX/etc/termux/termux.env` is rewritten so an app update
 * reaches it, and the am socket directory exists before the first session asks for it.
 */
private fun prepareTermuxEnvironment(filesDir: File, id: Long, paths: RuntimePaths) {
    if (termuxPrefixDir(filesDir, id).isDirectory) recordLastOpenedTermux(filesDir, id)
    syncTermuxDefaultLinks(filesDir)
    if (!termuxPrefixDir(filesDir, id).isDirectory) return
    val content = termuxEnvironmentFile(termuxShellEnvironment(id, paths.termuxApp, paths.environment))
    writeIfChanged(File(termuxPrefixDir(filesDir, id), "etc/termux/termux.env"), content)
    File(termuxAppsDir(filesDir, id), "com.termux/termux-am").mkdirs()
    ZtLib.ensureTermuxDirectories(termuxEnvDir(filesDir, id))
    ZtLib.removeLegacyPrefixDirectories(termuxPrefixDir(filesDir, id))
}

/**
 * How [environment]'s sessions start when nothing changes it: the login shell, the home
 * directory and the variables the host sets (with what `environment.start@1` links added),
 * as `session.open@1` links receive them. Null for runtimes with no session launch (AVF).
 * Reads the guest's passwd and shell choice, so it runs off the main thread like the launch.
 */
internal fun sessionStartDefaults(
    paths: RuntimePaths,
    environment: LinuxEnvironment,
    profile: RuntimeProfile?,
): SessionStart? = when (environment.runtime) {
    RuntimeKind.Termux -> {
        val shell = termuxLoginShell(File(paths.filesDir), environment.id)
        SessionStart(listOf(shell) + loginShellArgs(shell), null, termuxSessionEnv(paths, environment.id, shell))
    }
    RuntimeKind.PRoot, RuntimeKind.ChrootNg, RuntimeKind.Chroot -> {
        val rootfs = environmentRootfsDir(File(paths.filesDir), environment)
        val shell = rootfsLoginShell(rootfs, rootfsSessionUid(environment.runtime, profile?.fakeRoot))
        SessionStart(listOf(shell) + loginShellArgs(shell), null, rootfsSessionEnv(environment.id, rootfsHome(profile), shell))
    }
    RuntimeKind.Plugin -> {
        val shell = rootfsLoginShell(environmentRootfsDir(File(paths.filesDir), environment), 0)
        val (program, args) = pluginRuntimeCommand(environment, shell)
        SessionStart(listOf(program) + args, null, rootfsSessionEnv(environment.id, "/root", shell))
    }
    RuntimeKind.Avf -> null
}

private fun rootfsHome(profile: RuntimeProfile?): String = if (profile?.fakeRoot == false) "/" else "/root"

// The host's own variables win over what environment.start@1 links added.
private fun termuxSessionEnv(paths: RuntimePaths, environmentId: Long, shell: String): Map<String, String> =
    SessionAdditions.get(environmentId).variables +
        termuxShellEnvironment(environmentId, paths.termuxApp, paths.environment) +
        mapOf("SHELL" to shell)

private fun rootfsSessionEnv(environmentId: Long, homeDir: String, shell: String): Map<String, String> =
    SessionAdditions.get(environmentId).variables + mapOf("HOME" to homeDir, "SHELL" to shell) + ZtLib.env(termux = false)

private fun pluginRuntimeCommand(environment: LinuxEnvironment, shell: String): Pair<String, List<String>> {
    val command = PluginSessionCommands.get(environment.id)
    return if (command.isNullOrBlank()) shell to loginShellArgs(shell) else "/bin/sh" to listOf("-c", command)
}

/**
 * The LaunchSpec for a plugin-runtime environment's sessions and scripts: the rootfs runs
 * under PRoot like the most compatible rootfs runtime, as root with no profile binds — a
 * plugin environment has no runtime profile. When the plugin's `start`/`status` answer
 * carried a `command`, sessions run it through `sh -c` instead of opening a shell, which
 * is how a plugin exposes an SSH endpoint or another attach command.
 */
private fun pluginRuntimeLaunch(
    filesDir: File,
    paths: RuntimePaths,
    environment: LinuxEnvironment,
    start: SessionStart?,
): LaunchSpec {
    val rootfs = environmentRootfsDir(filesDir, environment).path
    // The PRoot launch binds the /proc stand-ins; they are rewritten per launch like PRoot's.
    writeFakeProcFiles(File(rootfs))
    val shell = rootfsLoginShell(File(rootfs), 0)
    val added = SessionAdditions.get(environment.id)
    val (program, args) = start?.command?.let { it.first() to it.drop(1) } ?: pluginRuntimeCommand(environment, shell)
    return ProotLaunch.rootfsLaunch(
        paths = paths,
        rootfs = rootfs,
        program = program,
        args = args,
        extraEnv = rootfsSessionEnv(environment.id, "/root", shell) + (start?.variables.orEmpty()),
        fakeRoot = true,
        binds = listOf(ZtLib.bind(filesDir, termux = false)) +
            added.binds.map { ChrootBind(it.host, it.guest, it.readOnly) },
        workDir = start?.workingDirectory ?: "/root",
    )
}

/**
 * The stand-ins for the /proc files Android denies, which every PRoot rootfs launch binds.
 * They are rewritten on each launch because the binds are writable from inside the guest —
 * a file the guest left alone keeps its content and is not touched again.
 */
private fun writeFakeProcFiles(rootfs: File) {
    val dir = File(FakeProcFiles.sysdataDir(rootfs.path))
    File(dir, "sys_empty").mkdirs()
    val cpus = (0 until Runtime.getRuntime().availableProcessors()).toList()
    FakeProcFiles.contents(cpus).forEach { (name, text) -> writeIfChanged(File(dir, name), text) }
}

/**
 * Writes [content] to [file] only when it differs, through a temporary file and an atomic
 * rename: the file a launch binds must never be observed empty or half-written, and a
 * launch that changes nothing must not rewrite what the previous session left behind.
 */
internal fun writeIfChanged(file: File, content: String) {
    val existing = if (file.isFile) {
        try {
            file.readText()
        } catch (_: IOException) {
            null
        }
    } else {
        null
    }
    if (existing == content) return
    file.parentFile?.mkdirs()
    // A unique name per write: launches run concurrently (plugin info rows start together),
    // and a shared temporary name let one launch rename away the file another was writing.
    val temp = File.createTempFile(".${file.name}.", ".tmp", file.parentFile)
    temp.writeText(content)
    // The temporary file sits beside the target, so the rename never crosses filesystems.
    try {
        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        if (temp.exists()) temp.delete()
    }
}

/**
 * Replaces the guest program of a session [LaunchSpec] — the same surgery the plugin script
 * launcher does, for callers that are not plugin scripts (a `run: session` contribution's
 * `sh <script>` comes through [dev.zerotermux.plugins.data.PluginScriptLaunch] instead).
 * Returns null for engines without a recognized program position (chroot/ruri, AVF).
 */
internal fun LaunchSpec.withGuestProgram(program: String, args: List<String>): LaunchSpec? {
    val replacement = listOf(program) + args
    return when {
        // PRoot specs run `<env> -i KEY=VALUE… <program> <args…>`; the first argument
        // without '=' after the env executable is the program.
        executable.endsWith("libproot.so") -> {
            var envIndex = -1
            for (i in 0 until arguments.size - 1) {
                if (arguments[i].endsWith("/env") && arguments[i + 1] == "-i") {
                    envIndex = i
                    break
                }
            }
            if (envIndex < 0) return null
            var programStart = envIndex + 2
            while (programStart < arguments.size && '=' in arguments[programStart]) programStart++
            if (programStart >= arguments.size) return null
            copy(arguments = arguments.subList(0, programStart) + replacement)
        }
        // chroot-ng specs end `<workdir> <rootfs> <program> <args…>` after `-w`.
        executable.endsWith("libchrootng.so") -> {
            val wIndex = arguments.indexOf("-w")
            val programStart = wIndex + 3
            if (wIndex < 0 || programStart >= arguments.size) return null
            copy(arguments = arguments.subList(0, programStart) + replacement)
        }
        else -> null
    }
}

private fun rootfsSession(
    environment: LinuxEnvironment,
    profile: RuntimeProfile?,
    paths: RuntimePaths,
    rootfsDir: String,
    homeDir: String,
    shell: String,
    sharedStorageReadable: Boolean,
    start: SessionStart?,
): LaunchSpec {
    val p = requireProfile(profile, environment)
    require(rootfsDir.startsWith("/")) { "rootfsDir must be an absolute host path: $rootfsDir" }
    // Every shell and plugin script gets the helper library bound and named, so
    // `. "$ZT_PLUGIN_LIB"` works the same in sessions and in script calls.
    val added = SessionAdditions.get(environment.id)
    val guestEnv = rootfsSessionEnv(environment.id, homeDir, shell) + (start?.variables.orEmpty())
    val ztBind = ZtLib.bind(File(paths.filesDir), termux = false)
    val addedBinds = added.binds.map { ChrootBind(it.host, it.guest, it.readOnly) }
    // A link that left the login shell alone keeps Arch's one-shot keyring init in front of it.
    val (program, guestArgs) = start?.command
        ?.takeIf { it != listOf(shell) + loginShellArgs(shell) }
        ?.let { it.first() to it.drop(1) }
        ?: guestCommand(environment, rootfsDir, shell)
    val workDir = start?.workingDirectory ?: homeDir
    return when (environment.runtime) {
        RuntimeKind.PRoot -> ProotLaunch.rootfsLaunch(
            paths = paths,
            rootfs = rootfsDir,
            program = program,
            args = guestArgs,
            extraEnv = guestEnv,
            fakeRoot = p.fakeRoot,
            binds = sessionBinds(p, rootfsDir, sharedStorageReadable) + ztBind + addedBinds,
            workDir = workDir,
        )
        RuntimeKind.ChrootNg -> ChrootNgLaunch.rootfsLaunch(
            paths = paths,
            rootfs = rootfsDir,
            program = program,
            args = guestArgs,
            extraEnv = guestEnv,
            // chroot-ng's -u is its standard mode; the profile's fakeRoot
            // setting belongs to PRoot alone.
            fakeRoot = true,
            binds = sessionBinds(p, rootfsDir, sharedStorageReadable) + ztBind + addedBinds,
            workDir = workDir,
        )
        RuntimeKind.Chroot -> ChrootLaunch.launch(
            paths = paths,
            rootfs = rootfsDir,
            options = chrootOptions(p).let { it.copy(extraBinds = it.extraBinds + ztBind + addedBinds) },
            program = program,
            args = guestArgs,
            extraEnv = guestEnv,
            workDir = workDir,
        )
        else -> error("not a rootfs runtime: ${environment.runtime}")
    }
}

/**
 * Arch's pacman ships with an empty keyring and its Landlock sandbox on; the sandbox
 * switch is already off in pacman.conf, but the keyring can only be built by running
 * pacman-key inside the guest. The first session wraps the login shell in a one-shot
 * init command and drops a marker on success, so every later launch goes straight to
 * the shell; a failed init leaves no marker and the next session retries.
 */
private fun guestCommand(
    environment: LinuxEnvironment,
    rootfsDir: String,
    shell: String,
): Pair<String, List<String>> {
    if (environment.distribution == Distribution.Arch &&
        !File(rootfsDir, "var/lib/pacman/keyring-init").isFile
    ) {
        return "/bin/sh" to listOf("-c", archKeyringInitCommand(shell))
    }
    return shell to loginShellArgs(shell)
}

private fun archKeyringInitCommand(shell: String): String =
    "mkdir -p /var/lib/pacman && pacman-key --init && pacman-key --populate" +
        " && touch /var/lib/pacman/keyring-init" +
        "; exec $shell${loginShellArgs(shell).joinToString("") { " $it" }}"

/**
 * Pins PRoot's --link2symlink backing store at <rootfs>/.l2s and exports it as
 * PROOT_L2S_DIR. Without it every hard link's intermediate lands next to the
 * original and is deleted with it, so libzypp's link()+rename loses the solv
 * cache (termux/proot#111). The directory must be a real one — a guest-planted
 * symlink would aim proot's backing writes anywhere — so the variable stays
 * unset and proot keeps its next-to-original placement when it is not.
 */
private fun LaunchSpec.withLink2SymlinkDir(rootfs: File): LaunchSpec {
    if (!rootfs.isDirectory) return this
    val dir = File(rootfs, ".l2s")
    if (Files.isSymbolicLink(dir.toPath())) return this
    if (!dir.isDirectory) dir.mkdirs()
    if (!dir.isDirectory) return this
    // proot realpaths its -r argument; the value must carry the same spelling for
    // its guest-visible link targets to resolve back inside the rootfs.
    return copy(environment = environment + ("PROOT_L2S_DIR" to dir.canonicalPath))
}

internal fun requireProfile(profile: RuntimeProfile?, environment: LinuxEnvironment): RuntimeProfile {
    requireNotNull(profile) {
        "environment ${environment.id} runs on ${environment.runtime} but has no runtime profile"
    }
    require(profile.runtime == environment.runtime) {
        "profile ${profile.id} is for ${profile.runtime}, not ${environment.runtime}"
    }
    return profile
}

/**
 * Whether the app may read the phone's shared storage now. PRoot and chroot-ng run with the
 * app's own uid, so without this grant a /sdcard or shared-storage bind is an unreadable stub
 * inside the guest.
 */
internal fun canReadSharedStorage(context: Context): Boolean =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Environment.isExternalStorageManager()
    } else {
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED
    }

/** The binds PRoot and chroot-ng share: extra directories, shared storage, resolv.conf. */
private fun sessionBinds(
    profile: RuntimeProfile,
    rootfsDir: String,
    sharedStorageReadable: Boolean,
): List<ChrootBind> {
    // Without the grant the phone's storage is unreadable to the app's uid: such binds would
    // only show empty stubs, so they stay out until it is granted. The profile keeps them.
    val binds = profile.binds
        .filter { sharedStorageReadable || !isSharedStoragePath(it.host) }
        .map { ChrootBind(it.host, it.guest, it.readOnly) }
        .toMutableList()
    if (profile.sharedStorage && sharedStorageReadable) binds += ChrootBind("/sdcard", "/sdcard")
    if (profile.dns.isNotEmpty()) {
        binds += ChrootBind(ChrootLaunch.resolvConfPath(rootfsDir), "/etc/resolv.conf")
    }
    return binds
}

internal fun chrootOptions(profile: RuntimeProfile) = ChrootOptions(
    extraBinds = profile.binds.map { ChrootBind(it.host, it.guest, it.readOnly) },
    bindSharedStorage = profile.sharedStorage,
    unshare = profile.isolate,
    memoryLimitMb = profile.memoryLimitMb,
    cpuPercent = profile.cpuLimitPercent,
    dnsServers = profile.dns,
    // Without a private mount namespace ruri cannot apply a hostname; the
    // profile keeps the field for runtimes that can use it, so drop it here.
    hostname = profile.hostname.takeIf { profile.isolate },
    readOnlyRootfs = profile.readOnlyRoot,
)
