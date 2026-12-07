package io.zerotermux.next.runtime.data

import java.io.File

/**
 * Files a rootfs needs before first boot, written after extraction. Only file writes happen
 * here; running anything inside the rootfs is the launcher's job.
 */
internal object RootfsSetup {

    private const val RESOLV_CONF = "/etc/resolv.conf"
    private const val HOSTS = "/etc/hosts"

    private val RESOLV_CONF_TEXT = "nameserver 8.8.8.8\nnameserver 1.1.1.1\n"
    private val HOSTS_TEXT = "127.0.0.1\tlocalhost\n::1\tlocalhost ip6-localhost ip6-loopback\n"

    /**
     * Writes resolv.conf and hosts into [rootfs] and returns the written files as paths inside
     * the rootfs. resolv.conf in the images is a symlink into /run for systemd-resolved, which
     * does not exist under PRoot, so whatever is there is removed before the real file is
     * written; hosts is replaced the same way so a link cannot redirect the write outside.
     */
    fun configure(rootfs: File): List<String> {
        val written = mutableListOf<String>()
        write(rootfs, RESOLV_CONF, RESOLV_CONF_TEXT).also { written += it }
        write(rootfs, HOSTS, HOSTS_TEXT).also { written += it }
        return written
    }

    private fun write(rootfs: File, path: String, text: String): String {
        val file = File(rootfs, path.removePrefix("/"))
        file.parentFile?.mkdirs()
        file.delete()
        file.writeText(text)
        return path
    }
}
