package dev.zerotermux.plugins.data

import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.data.chrootOptions
import dev.zerotermux.environment.data.environmentRootfsDir
import dev.zerotermux.environment.data.requireProfile
import dev.zerotermux.environment.data.rootfsLoginShell
import dev.zerotermux.environment.data.sessionDnsContent
import dev.zerotermux.environment.data.writeIfChanged
import dev.zerotermux.plugins.PLUGIN_ID
import dev.zerotermux.runtime.ChrootBind
import dev.zerotermux.runtime.LaunchSpec
import dev.zerotermux.runtime.RuntimePaths
import dev.zerotermux.runtime.TERMUX_PREFIX
import dev.zerotermux.runtime.TERMUX_ZT_APPS
import dev.zerotermux.runtime.TERMUX_ZT_APPS_RELATIVE
import dev.zerotermux.runtime.data.ChrootLaunch
import dev.zerotermux.runtime.data.ZtLib
import java.io.File
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions

/**
 * Adds what a plugin script needs to a runtime engine [LaunchSpec]: the plugin's
 * files bound at the fixed location inside the environment (read-only where the
 * engine and the sealed permissions allow it), its data directory bound
 * read-write next to it, the `ZT_PLUGIN_*` variables, and the guest program
 * `sh <script>` fed the request on standard input.
 *
 * The base spec comes from the runtime launch builders unmodified; each function
 * returns a new spec and leaves the base untouched. The Termux environment only
 * runs on PRoot; rootfs environments run on PRoot or chroot-ng.
 *
 * A rootfs environment sees the package at `/opt/zerotermux/plugins/<id>` and the data at
 * `/var/lib/zerotermux/plugins/<id>`. The Termux environment keeps both out of the prefix,
 * which `termux-restore` clears: `$TERMUX_ZT_APPS/plugins/<id>` and `$TERMUX_ZT_APPS/data/<id>`,
 * mounted over directories in the environment's `apps` directory.
 */
internal object PluginScriptLaunch {

    /** Host-side locations and identity a plugin script needs inside the environment. */
    data class PluginFiles(
        /** The plugin's manifest id; also sent as ZT_PLUGIN_ID. */
        val id: String,
        /** Host directory holding the installed plugin files; sealed without write bits at install. */
        val dir: String,
        /** Host directory the plugin may write; bound read-write. */
        val dataDir: String,
    )

    private const val GUEST_OPT_PLUGINS = "/opt/zerotermux/plugins"
    private const val GUEST_VAR_PLUGINS = "/var/lib/zerotermux/plugins"
    private const val TERMUX_PLUGINS = "$TERMUX_ZT_APPS/plugins"
    private const val TERMUX_DATA = "$TERMUX_ZT_APPS/data"

    private val OWNER_RWX = setOf(
        PosixFilePermission.OWNER_READ,
        PosixFilePermission.OWNER_WRITE,
        PosixFilePermission.OWNER_EXECUTE,
    )

    /**
     * Ensures the plugin and data mountpoints exist under [hostRoot] with owner rwx
     * permissions so PRoot does not materialize 000 placeholder directories, and repairs
     * any existing mountpoint missing owner rwx back to 0700. [hostRoot] is the rootfs
     * directory, or the environment directory for [RuntimeKind.Termux].
     */
    fun ensureMountPoints(hostRoot: File, runtime: RuntimeKind, pluginId: String) {
        requireSafeId(pluginId)
        for (rel in mountPointDirectories(runtime, pluginId)) {
            val dir = File(hostRoot, rel)
            val path = dir.toPath()
            // Do not follow a symlink inside the environment to create or chmod a host target.
            if (Files.isSymbolicLink(path)) continue
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    dir.parentFile?.mkdirs()
                    Files.createDirectory(path, PosixFilePermissions.asFileAttribute(OWNER_RWX))
                    continue
                } catch (_: FileAlreadyExistsException) {
                    // Fall through to the existing-directory check below.
                }
            }
            if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                val current = Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS)
                if (!current.containsAll(OWNER_RWX)) {
                    Files.setPosixFilePermissions(path, OWNER_RWX)
                }
            }
        }
    }

    /**
     * Removes the mountpoints [ensureMountPoints] made under [hostRoot] for [pluginId], so an
     * uninstalled plugin leaves nothing in the environment. Only empty directories go: a
     * mountpoint is a placeholder, and anything inside it is not ours to delete.
     */
    fun removeMountPoints(hostRoot: File, runtime: RuntimeKind, pluginId: String) {
        requireSafeId(pluginId)
        for (rel in mountPointDirectories(runtime, pluginId)) {
            val path = File(hostRoot, rel).toPath()
            if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) continue
            try {
                Files.delete(path)
            } catch (_: DirectoryNotEmptyException) {
                // Left alone on purpose, see above.
            }
        }
    }

    /** Mountpoints for [pluginId] relative to the host root, package directory first. */
    private fun mountPointDirectories(runtime: RuntimeKind, pluginId: String): List<String> =
        if (runtime == RuntimeKind.Termux) {
            listOf("$TERMUX_ZT_APPS_RELATIVE/plugins/$pluginId", "$TERMUX_ZT_APPS_RELATIVE/data/$pluginId")
        } else {
            listOf(
                "${GUEST_OPT_PLUGINS.removePrefix("/")}/$pluginId",
                "${GUEST_VAR_PLUGINS.removePrefix("/")}/$pluginId",
            )
        }

    /** The guest path where [pluginId]'s writable data directory appears inside [runtime]. */
    fun guestDataDir(runtime: RuntimeKind, pluginId: String): String {
        requireSafeId(pluginId)
        return if (runtime == RuntimeKind.Termux) "$TERMUX_DATA/$pluginId" else "$GUEST_VAR_PLUGINS/$pluginId"
    }

    /** The guest path where [pluginId]'s package directory appears inside [runtime]. */
    fun guestPluginDir(runtime: RuntimeKind, pluginId: String): String {
        requireSafeId(pluginId)
        return if (runtime == RuntimeKind.Termux) "$TERMUX_PLUGINS/$pluginId" else "$GUEST_OPT_PLUGINS/$pluginId"
    }

    /**
     * Termux environment: the prefix paths sit under the bound com.termux prefix.
     * [extraEnv] holds the request's `ZT_*` variables as `KEY`/`value` pairs;
     * [requestFile] names a file inside the data directory whose guest path becomes
     * `ZT_REQUEST` — the session run mode's request delivery.
     */
    fun termuxProot(
        base: LaunchSpec,
        plugin: PluginFiles,
        script: String,
        extraEnv: Map<String, String> = emptyMap(),
        requestFile: String? = null,
    ): LaunchSpec {
        val guestPlugin = guestPluginDir(RuntimeKind.Termux, plugin.id)
        val guestData = guestDataDir(RuntimeKind.Termux, plugin.id)
        return base.withPluginProot(
            envPath = "$TERMUX_PREFIX/bin/env",
            binds = pluginBinds(plugin, guestPlugin, guestData, readOnly = false),
            // Interactive Termux sessions carry no ZT_* variable, a plugin script does.
            envPairs = pluginEnvPairs(plugin.id, guestPlugin, guestData, extraEnv, requestFile) +
                ZtLib.env(termux = true).let { "${it.first}=${it.second}" },
            program = listOf("$TERMUX_PREFIX/bin/sh", guestScriptPath(guestPlugin, script)),
        )
    }

    /** Rootfs environment on PRoot. */
    fun rootfsProot(
        base: LaunchSpec,
        plugin: PluginFiles,
        script: String,
        extraEnv: Map<String, String> = emptyMap(),
        requestFile: String? = null,
    ): LaunchSpec {
        val guestPlugin = "$GUEST_OPT_PLUGINS/${plugin.id}"
        val guestData = "$GUEST_VAR_PLUGINS/${plugin.id}"
        return base.withPluginProot(
            envPath = "/usr/bin/env",
            binds = pluginBinds(plugin, guestPlugin, guestData, readOnly = false),
            envPairs = pluginEnvPairs(plugin.id, guestPlugin, guestData, extraEnv, requestFile),
            program = listOf("/bin/sh", guestScriptPath(guestPlugin, script)),
        )
    }

    /** Rootfs environment on chroot-ng, whose binds take a `:ro` suffix for read-only. */
    fun rootfsChrootNg(
        base: LaunchSpec,
        plugin: PluginFiles,
        script: String,
        extraEnv: Map<String, String> = emptyMap(),
        requestFile: String? = null,
    ): LaunchSpec {
        val guestPlugin = "$GUEST_OPT_PLUGINS/${plugin.id}"
        val guestData = "$GUEST_VAR_PLUGINS/${plugin.id}"
        return base.withPluginChrootNg(
            binds = pluginBinds(plugin, guestPlugin, guestData, readOnly = true),
            envPairs = pluginEnvPairs(plugin.id, guestPlugin, guestData, extraEnv, requestFile)
                .flatMap { listOf("-E", it) },
            program = listOf("/bin/sh", guestScriptPath(guestPlugin, script)),
        )
    }

    /**
     * Rootfs environment on ruri chroot. Its launch is a `su -c` command string, so the
     * plugin binds and variables cannot be patched into an existing spec — the spec is
     * built here from the same profile options the session launch derives, plus the
     * plugin's own mounts: `-M` keeps the sealed files read-only, `-m` leaves the data
     * directory writable.
     */
    fun rootfsChroot(
        paths: RuntimePaths,
        filesDir: File,
        environment: LinuxEnvironment,
        profile: RuntimeProfile?,
        plugin: PluginFiles,
        script: String,
        extraEnv: Map<String, String> = emptyMap(),
        requestFile: String? = null,
    ): LaunchSpec {
        val p = requireProfile(profile, environment)
        val rootfs = environmentRootfsDir(filesDir, environment)
        // The profile's DNS list must land in resolv.conf before the launch binds it.
        sessionDnsContent(p)?.let { content ->
            writeIfChanged(
                File(ChrootLaunch.resolvConfPath(rootfs.path)).apply { parentFile?.mkdirs() },
                content,
            )
        }
        val guestPlugin = "$GUEST_OPT_PLUGINS/${plugin.id}"
        val guestData = "$GUEST_VAR_PLUGINS/${plugin.id}"
        val base = chrootOptions(p)
        val options = base.copy(
            // Like every other script launch, the helper library binds read-only and names
            // itself; ruri creates its mountpoint inside the rootfs as root.
            extraBinds = base.extraBinds + pluginChrootBinds(plugin, guestPlugin, guestData) +
                ZtLib.bind(filesDir, termux = false),
        )
        val homeDir = if (p.fakeRoot == false) "/" else "/root"
        val env = linkedMapOf<String, String>()
        // A chroot session always runs as root, so uid 0's passwd line is the login shell.
        env += mapOf("HOME" to homeDir, "SHELL" to rootfsLoginShell(rootfs, 0)) + ZtLib.env(termux = false)
        env += pluginEnvMap(plugin.id, guestPlugin, guestData)
        env += extraEnv
        if (requestFile != null) env["ZT_REQUEST"] = "$guestData/$requestFile"
        val launch = ChrootLaunch.launch(
            paths = paths,
            rootfs = rootfs.path,
            options = options,
            program = "/bin/sh",
            args = listOf(guestScriptPath(guestPlugin, script)),
            extraEnv = env,
            workDir = homeDir,
        )
        // The script runs as root and may write into the writable data directory; those files must
        // belong to the app again afterwards or the data directory stops being readable by it.
        return launch.copy(
            stdinScript = ChrootLaunch.handBackAfter(paths, launch.stdinScript.orEmpty(), plugin.dataDir, filesDir.path),
        )
    }

    /**
     * `-b SRC:DST` pairs. PRoot has no read-only bind, so under it the plugin
     * directory is bound normally; the installed files carry no write permission
     * bits, which denies writes unless the profile's fake root passes the checks
     * as root — either way a change is caught by the integrity check at the next
     * scan. chroot-ng gets `SRC:DST:ro` outright. The data directory stays
     * writable on both.
     */
    private fun pluginBinds(plugin: PluginFiles, guestPlugin: String, guestData: String, readOnly: Boolean): List<String> {
        requireSafeId(plugin.id)
        val pluginBind = if (readOnly) "${plugin.dir}:$guestPlugin:ro" else "${plugin.dir}:$guestPlugin"
        return listOf("-b", pluginBind, "-b", "${plugin.dataDir}:$guestData")
    }

    /**
     * `KEY=VALUE` guest environment pairs; chroot-ng turns them into `-E` args.
     * [requestFile] is a plain file name inside the data directory: the guest sees the
     * data directory at [guestData], so `ZT_REQUEST` points at `<guestData>/<requestFile>`.
     */
    private fun pluginEnvPairs(
        id: String,
        guestPlugin: String,
        guestData: String,
        extraEnv: Map<String, String>,
        requestFile: String?,
    ): List<String> = buildList {
        add("ZT_PLUGIN_DIR=$guestPlugin")
        add("ZT_PLUGIN_DATA=$guestData")
        add("ZT_PLUGIN_ID=$id")
        addAll(extraEnvPairs(extraEnv))
        if (requestFile != null) add("ZT_REQUEST=$guestData/$requestFile")
    }

    /** The request's `ZT_*` variables as `KEY=VALUE` pairs, after the plugin's own. */
    private fun extraEnvPairs(extraEnv: Map<String, String>): List<String> =
        extraEnv.map { "${it.key}=${it.value}" }

    /** ruri binds: the sealed plugin files mount read-only, the data directory writable. */
    private fun pluginChrootBinds(
        plugin: PluginFiles,
        guestPlugin: String,
        guestData: String,
    ): List<ChrootBind> {
        requireSafeId(plugin.id)
        return listOf(
            ChrootBind(plugin.dir, guestPlugin, readOnly = true),
            ChrootBind(plugin.dataDir, guestData),
        )
    }

    /** The ZT_PLUGIN_* variables as a map; ruri's `-e` args take key and value separately. */
    private fun pluginEnvMap(id: String, guestPlugin: String, guestData: String): Map<String, String> =
        linkedMapOf(
            "ZT_PLUGIN_DIR" to guestPlugin,
            "ZT_PLUGIN_DATA" to guestData,
            "ZT_PLUGIN_ID" to id,
        )

    /**
     * PRoot specs run `env -i` pairs and then the guest program; everything
     * before the `env` executable is engine options. Plugin binds join the
     * options, the ZT_PLUGIN_* pairs join the environment, and the program
     * becomes `sh <script>`.
     */
    private fun LaunchSpec.withPluginProot(
        envPath: String,
        binds: List<String>,
        envPairs: List<String>,
        program: List<String>,
    ): LaunchSpec {
        val envIndex = arguments.indexOf(envPath)
        require(envIndex >= 0 && arguments.getOrNull(envIndex + 1) == "-i") {
            "not a PRoot launch spec: $envPath is not followed by -i"
        }
        var programStart = envIndex + 2
        // env -i treats every leading argument containing '=' as an assignment,
        // so the first argument without one is the guest program.
        while (programStart < arguments.size && '=' in arguments[programStart]) {
            programStart++
        }
        val bindIndex = pluginBindIndex(envIndex, binds)
        val args = arguments.subList(0, bindIndex) + binds +
            arguments.subList(bindIndex, envIndex) +
            arguments.subList(envIndex, programStart) + envPairs + program
        return copy(arguments = args)
    }

    /**
     * Where the plugin binds slot into the engine options. PRoot applies binds
     * in order, so they must follow every bind whose guest path contains them —
     * the Termux prefix bind — because a later mount covers what an earlier one
     * placed beneath it. They must also precede the session's own binds under
     * the same guest parent: PRoot materializes a bind's missing guest parents
     * from the real rootfs, so a plugin bind placed after the zt.sh bind
     * exposes the rootfs's real directory over it. With no containing bind the
     * plugins lead the options.
     */
    private fun LaunchSpec.pluginBindIndex(envIndex: Int, binds: List<String>): Int {
        val pluginGuests = binds.mapNotNull { it.split(':').getOrNull(1) }
        var insertAt = -1
        var i = 0
        while (i + 1 < envIndex) {
            if (arguments[i] == "-b") {
                val guest = arguments[i + 1].split(':').getOrNull(1).orEmpty()
                val contains = guest == "/" || pluginGuests.any {
                    it == guest || it.startsWith("$guest/")
                }
                if (guest.isNotEmpty() && contains) insertAt = i + 2
                i += 2
            } else {
                i++
            }
        }
        if (insertAt >= 0) return insertAt
        return arguments.indexOf("-b").takeIf { it in 0 until envIndex } ?: envIndex
    }

    /**
     * chroot-ng specs take `-b` binds and `-E` variables as options before
     * `-w <dir> <rootfs> <program>`; plugin options join the existing ones and
     * the program becomes `sh <script>`.
     */
    private fun LaunchSpec.withPluginChrootNg(
        binds: List<String>,
        envPairs: List<String>,
        program: List<String>,
    ): LaunchSpec {
        val wIndex = arguments.indexOf("-w")
        // A PRoot spec has -w too, but its env executable and -i follow the work
        // directory where chroot-ng puts <rootfs> <program>; -i there means PRoot.
        require(
            wIndex >= 0 && wIndex + 2 < arguments.size &&
                arguments.getOrNull(wIndex + 3) != "-i",
        ) {
            "not a chroot-ng launch spec: -w <dir> <rootfs> <program> is missing"
        }
        val programStart = wIndex + 3
        val args = arguments.subList(0, wIndex) + binds + envPairs +
            arguments.subList(wIndex, programStart) + program
        return copy(arguments = args)
    }

    /**
     * The script path is relative to the plugin root and stays inside the
     * read-only bind; the manifest already validates it, and this keeps a bad
     * value from resolving outside the mount inside the guest.
     */
    private fun guestScriptPath(pluginDir: String, script: String): String {
        require(script.isNotBlank() && script.none { it == '\\' } && !script.startsWith("/")) {
            "bad plugin script path: $script"
        }
        require(script.split('/').none { it.isEmpty() || it == "." || it == ".." }) {
            "bad plugin script path: $script"
        }
        return "$pluginDir/$script"
    }

    /** The id becomes a path segment and an env value; the manifest's own format keeps it a plain segment. */
    private fun requireSafeId(id: String) {
        require(PLUGIN_ID.matches(id)) { "bad plugin id: $id" }
    }
}
