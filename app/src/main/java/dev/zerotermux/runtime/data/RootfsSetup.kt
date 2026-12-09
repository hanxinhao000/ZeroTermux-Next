package dev.zerotermux.runtime.data

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission

/**
 * A group the app process belongs to on the Android side, named the way libc resolves it.
 * Rootfs setup copies these into the guest's /etc/group.
 */
internal data class GuestGroup(val gid: Int, val name: String)

/**
 * Files a rootfs needs before first boot, written after extraction. Only file writes happen
 * here; running anything inside the rootfs is the launcher's job.
 */
internal object RootfsSetup {

    private const val RESOLV_CONF = "/etc/resolv.conf"
    private const val HOSTS = "/etc/hosts"
    private const val GROUP = "/etc/group"
    private const val PACMAN_CONF = "/etc/pacman.conf"

    private val RESOLV_CONF_TEXT = "nameserver 8.8.8.8\nnameserver 1.1.1.1\n"
    private val HOSTS_TEXT = "127.0.0.1\tlocalhost\n::1\tlocalhost ip6-localhost ip6-loopback\n"

    /**
     * World-readable on purpose: these are system files every guest user must read. The
     * app's private umask would leave them 0600, and the chroot ownership restore's bulk
     * chown would then make them root:root 0600 — apt's sandboxed `_apt` could not even
     * read resolv.conf, let alone hosts.
     */
    private val CONFIG_FILE_PERMISSIONS = setOf(
        PosixFilePermission.OWNER_READ,
        PosixFilePermission.OWNER_WRITE,
        PosixFilePermission.GROUP_READ,
        PosixFilePermission.OTHERS_READ,
    )

    /**
     * Writes resolv.conf and hosts into [rootfs] and returns the written files as paths inside
     * the rootfs. resolv.conf in the images is a symlink into /run for systemd-resolved, which
     * does not exist under PRoot, so whatever is there is removed before the real file is
     * written; hosts is replaced the same way so a link cannot redirect the write outside.
     *
     * [groups] and [userName] describe the app process's Android-side credentials: every
     * group gets an `aid_<name>` entry in /etc/group so guest tools can resolve the gids
     * the runtime passes through (proot-distro's register_android_ids does the same).
     * [archLinux] marks an Arch-family rootfs, whose pacman.conf gets its Landlock
     * sandbox disabled for PRoot.
     */
    fun configure(
        rootfs: File,
        userName: String?,
        groups: List<GuestGroup>,
        archLinux: Boolean,
    ): List<String> {
        val written = mutableListOf<String>()
        write(rootfs, RESOLV_CONF, RESOLV_CONF_TEXT).also { written += it }
        write(rootfs, HOSTS, HOSTS_TEXT).also { written += it }
        appendGroupEntries(rootfs, userName, groups)?.let { written += it }
        configureArchPacman(rootfs, archLinux)?.let { written += it }
        return written
    }

    private fun write(rootfs: File, path: String, text: String): String {
        val file = File(rootfs, path.removePrefix("/"))
        file.parentFile?.mkdirs()
        file.delete()
        file.writeText(text)
        Files.setPosixFilePermissions(file.toPath(), CONFIG_FILE_PERMISSIONS)
        return path
    }

    /**
     * Appends one `aid_<name>:x:<gid>:root,aid_<user>` line per [groups] entry to
     * /etc/group, skipping lines already present so a retried setup stays idempotent.
     * A missing /etc/group is left alone — the file is the distro's own account
     * database and nothing here can reconstruct it. A symlinked one is replaced by
     * a real file holding its content plus the new lines, the same way resolv.conf
     * is handled.
     */
    private fun appendGroupEntries(rootfs: File, userName: String?, groups: List<GuestGroup>): String? {
        if (groups.isEmpty()) return null
        val file = File(rootfs, GROUP.removePrefix("/"))
        if (!file.isFile) return null
        val memberSuffix = userName?.let { ",aid_$it" }.orEmpty()
        val additions = groups.map { "aid_${it.name}:x:${it.gid}:root$memberSuffix" }
        val existing = file.readText()
        val present = existing.lines().toSet()
        val missing = additions.filter { it !in present }
        if (missing.isEmpty()) return null
        val content = buildString {
            append(existing)
            if (isNotEmpty() && last() != '\n') append('\n')
            missing.forEach { append(it).append('\n') }
        }
        file.delete()
        file.writeText(content)
        Files.setPosixFilePermissions(file.toPath(), CONFIG_FILE_PERMISSIONS)
        return GROUP
    }

    /**
     * pacman.conf keeps its DisableSandbox* switches commented in the shipped images;
     * under PRoot the sandbox cannot work (setuid to the 'alpm' user fails), so the
     * options are uncommented — or added under [options] when the image's pacman.conf
     * lacks them entirely. An Arch rootfs without pacman.conf is left alone.
     */
    private fun configureArchPacman(rootfs: File, archLinux: Boolean): String? {
        if (!archLinux) return null
        val file = File(rootfs, PACMAN_CONF.removePrefix("/"))
        if (!file.isFile) return null
        val original = file.readText()
        val updated = pacmanConfWithSandboxDisabled(original)
        if (updated == original) return null
        file.delete()
        file.writeText(updated)
        Files.setPosixFilePermissions(file.toPath(), CONFIG_FILE_PERMISSIONS)
        return PACMAN_CONF
    }

    private val PACMAN_SANDBOX_OPTIONS = listOf("DisableSandboxFilesystem", "DisableSandboxSyscalls")

    /**
     * Rewrites every line naming a DisableSandbox* option — commented or not — to the
     * bare enabled form, then inserts whichever option never appeared under [options]
     * (or in a fresh [options] section when the file has none). Pure: unit tests feed
     * it pacman.conf samples directly.
     */
    internal fun pacmanConfWithSandboxDisabled(text: String): String {
        var result = text
        val missing = mutableListOf<String>()
        for (option in PACMAN_SANDBOX_OPTIONS) {
            val line = Regex("^[ \\t]*#?[ \\t]*$option\\b[^\\n]*$", RegexOption.MULTILINE)
            if (line.containsMatchIn(result)) {
                result = line.replace(result, option)
            } else {
                missing += option
            }
        }
        if (missing.isEmpty()) return result
        val insertion = missing.joinToString("\n")
        val optionsHeader = Regex("^\\[options\\][ \\t]*$", RegexOption.MULTILINE)
        val header = optionsHeader.find(result)
        return if (header != null) {
            // The header's own line ending stays, so the inserted lines need none of their own.
            result.replaceRange(header.range, "${header.value}\n$insertion")
        } else {
            "[options]\n$insertion\n$result"
        }
    }
}
