package dev.zerotermux.runtime

/**
 * A host path bound into the chroot at [guestPath]; [readOnly] mounts it
 * read-only. Both paths are absolute.
 */
internal data class ChrootBind(
    val hostPath: String,
    val guestPath: String,
    val readOnly: Boolean = false,
)

/**
 * Tunable options of the "需要 root · chroot" runtime (ruri), saved per
 * environment by the runtime configuration scheme. Every field defaults to
 * the least surprising value for a distribution environment; the reason
 * sits next to the default.
 *
 * This build of libruri.so is compiled without libcap and libseccomp (the
 * Android NDK ships neither), so ruri cannot add or drop capabilities and
 * cannot install seccomp filters; those options are therefore absent here.
 * .rurienv tracking, mounts and cgroup limits stay enabled.
 */
internal data class ChrootOptions(
    /**
     * Extra host paths bound into the container; empty by default — nothing
     * is mounted that the user did not ask for.
     */
    val extraBinds: List<ChrootBind> = emptyList(),
    /**
     * Whether shared storage is bound; on by default because environments
     * routinely need the user's files.
     */
    val bindSharedStorage: Boolean = true,
    /**
     * Where shared storage appears inside; /sdcard matches the path Android
     * apps and common distributions already use.
     */
    val sharedStorageMountPoint: String = "/sdcard",
    /**
     * Mount-namespace isolation; on by default so container mounts stay
     * private and [hostname] can take effect. ruri warns and continues on
     * kernels without namespace support.
     */
    val unshare: Boolean = true,
    /**
     * cgroup memory cap in MiB; null means unlimited — the right value
     * depends on the device, so it is opt-in.
     */
    val memoryLimitMb: Int? = null,
    /**
     * cgroup CPU quota as ruri's cpupercent: a percentage of one CPU in the
     * range 1–100. Null means unlimited.
     */
    val cpuPercent: Int? = null,
    /**
     * DNS servers for /etc/resolv.conf; empty keeps the resolv.conf the
     * rootfs setup wrote into the image.
     */
    val dnsServers: List<String> = emptyList(),
    /**
     * Container hostname; only takes effect together with [unshare], because
     * ruri applies it inside the UTS namespace. Null keeps the host name.
     */
    val hostname: String? = null,
    /**
     * Mount the rootfs read-only; off by default because package managers
     * and caches need to write.
     */
    val readOnlyRootfs: Boolean = false,
)

/**
 * One step of the ordered teardown a chroot environment needs before its
 * rootfs may be deleted;
 * [dev.zerotermux.runtime.data.ChrootLaunch.teardownSteps] returns them in
 * execution order.
 */
internal sealed interface ChrootTeardownStep {
    /** Runs this spec to completion: `ruri -U` kills the container and unmounts its mounts. */
    data class Stop(val spec: LaunchSpec) : ChrootTeardownStep
    /**
     * The point where the caller proves the teardown left nothing behind:
     * no mounts under [rootfs] in any alias spelling and no `.rurienv`.
     * A failed proof runs the recovery spec once, then re-checks; state
     * still reported means the deletion must not proceed.
     */
    data class VerifyUnmounted(val rootfs: String) : ChrootTeardownStep
}
