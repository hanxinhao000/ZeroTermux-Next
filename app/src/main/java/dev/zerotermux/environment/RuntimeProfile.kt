package dev.zerotermux.environment

import java.io.Serializable
import java.net.InetAddress

/** A host directory made visible inside the environment. */
internal data class DirectoryBind(val host: String, val guest: String, val readOnly: Boolean = false) : Serializable

/**
 * A named set of runtime settings for one rootfs runtime. Environments refer to a profile, so
 * editing it changes every environment that uses it; an environment that needs its own settings
 * gets a copy. Each runtime has a built-in default profile that can be edited but not deleted.
 * Settings that a runtime does not use are kept but not shown for it.
 */
internal data class RuntimeProfile(
    val id: String,
    val runtime: RuntimeKind,
    /** Null for the built-in default, which is always called "Default" in the person's language. */
    val name: String?,
    /** The phone's shared storage at /sdcard inside the environment. */
    val sharedStorage: Boolean = true,
    val binds: List<DirectoryBind> = emptyList(),
    /** DNS servers written into the environment's resolv.conf; empty keeps the servers the rootfs setup wrote. */
    val dns: List<String> = emptyList(),
    /** PRoot: programs see themselves as root, which package managers expect. */
    val fakeRoot: Boolean = true,
    /** chroot: separate process, mount and host name spaces from Android. */
    val isolate: Boolean = false,
    /** chroot: memory limit in MB; null means no limit. */
    val memoryLimitMb: Int? = null,
    /** chroot: share of total CPU time, 1 to 100 percent; null means no limit. */
    val cpuLimitPercent: Int? = null,
    /** chroot: host name inside the environment; only applies with [isolate]. Null keeps the device's. */
    val hostname: String? = null,
    /** chroot: mount the root filesystem read-only, so only bound directories can be written. */
    val readOnlyRoot: Boolean = false,
) : Serializable {
    val builtIn: Boolean get() = id == defaultProfileId(runtime)
}

internal fun defaultProfileId(runtime: RuntimeKind): String = "default-${runtime.name}"

/** The profile an environment uses: the one it refers to, or its runtime's default. */
internal fun List<RuntimeProfile>.profileFor(environment: LinuxEnvironment): RuntimeProfile? =
    firstOrNull { it.id == environment.profileId && it.runtime == environment.runtime }
        ?: firstOrNull { it.id == defaultProfileId(environment.runtime) }

/**
 * Guest paths a bind may target: absolute, but never the container's root itself —
 * mounting over "/" would hide the whole rootfs, and ruri rejects it at launch.
 */
internal fun isValidBindGuest(path: String): Boolean = path.startsWith("/") && path != "/"

private val DNS_SERVER_CANDIDATE = Regex("""\d{1,3}(\.\d{1,3}){3}""")
private val IPV6_CANDIDATE = Regex("""[0-9A-Fa-f:.]+""")

/**
 * Splits the profile editor's DNS text into server addresses: commas, spaces and
 * line breaks separate entries. Each must be an IP literal — resolv.conf's
 * nameserver takes no names — so one bad entry makes the whole text invalid
 * (null) instead of being dropped silently or crashing the launch check later.
 */
internal fun parseDnsServers(text: String): List<String>? {
    val servers = text.split(',', ' ', '\n', '\t', '\r')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
    return servers.takeIf { list -> list.all(::isDnsServerAddress) }
}

private fun isDnsServerAddress(token: String): Boolean {
    if (token.any(Char::isWhitespace)) return false
    // Only plausible literals reach InetAddress, which parses them in place —
    // anything else would turn this UI check into a DNS lookup.
    val candidate = DNS_SERVER_CANDIDATE.matches(token) ||
        (IPV6_CANDIDATE.matches(token) && ':' in token)
    if (!candidate) return false
    return runCatching { InetAddress.getByName(token) }.getOrNull() != null
}
