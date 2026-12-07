package io.zerotermux.next.environment

/** A host directory made visible inside the environment. */
internal data class DirectoryBind(val host: String, val guest: String, val readOnly: Boolean = false)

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
    /** DNS servers written into the environment; empty follows the device's network. */
    val dns: List<String> = emptyList(),
    /** PRoot: programs see themselves as root, which package managers expect. */
    val fakeRoot: Boolean = true,
    /** chroot: separate process, mount and host name spaces from Android. */
    val isolate: Boolean = false,
    /** chroot: memory limit in MB; null means no limit. */
    val memoryLimitMb: Int? = null,
    /** chroot: CPU limit as a percentage of one core times the core count; null means no limit. */
    val cpuLimitPercent: Int? = null,
    /** chroot: drop capabilities that can change the Android system, such as loading kernel modules. */
    val dropCapabilities: Boolean = true,
    /** chroot: host name inside the environment; null keeps the device's. */
    val hostname: String? = null,
    /** chroot: mount the root filesystem read-only, so only bound directories can be written. */
    val readOnlyRoot: Boolean = false,
) {
    val builtIn: Boolean get() = id == defaultProfileId(runtime)
}

internal fun defaultProfileId(runtime: RuntimeKind): String = "default-${runtime.name}"

/** The profile an environment uses: the one it refers to, or its runtime's default. */
internal fun List<RuntimeProfile>.profileFor(environment: LinuxEnvironment): RuntimeProfile? =
    firstOrNull { it.id == environment.profileId && it.runtime == environment.runtime }
        ?: firstOrNull { it.id == defaultProfileId(environment.runtime) }
