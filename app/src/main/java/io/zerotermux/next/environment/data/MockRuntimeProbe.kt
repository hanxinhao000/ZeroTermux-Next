package io.zerotermux.next.environment.data

import io.zerotermux.next.environment.RuntimeChecks
import io.zerotermux.next.environment.RuntimeSupport
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Whether chroot-ng and chroot can run here. The real checks run on the device: chroot-ng's probe
 * (arm64, seccomp, execmem), whether su answers for chroot, and whether the environment's root
 * filesystem works with each. The prototype passes them unless a debug switch reproduces a failure.
 * The switches last until the process ends.
 */
internal object MockRuntimeProbe {
    val chrootNgDeviceUnsupported = MutableStateFlow(false)
    val chrootNgEnvironmentUnsupported = MutableStateFlow(false)
    /** Whether su is available; off by default, as on most phones. */
    val rooted = MutableStateFlow(false)
    val chrootDeviceUnsupported = MutableStateFlow(false)
    val chrootEnvironmentUnsupported = MutableStateFlow(false)
    /** Every start fails as if the runtime never answered, whatever the runtime. */
    val notResponding = MutableStateFlow(false)
    /** Downloads stop partway, as on a dropped connection; resuming fails again until it is off. */
    val downloadInterrupted = MutableStateFlow(false)

    fun checks(): RuntimeChecks = checks(
        chrootNgDeviceUnsupported.value, chrootNgEnvironmentUnsupported.value,
        rooted.value, chrootDeviceUnsupported.value, chrootEnvironmentUnsupported.value,
    )

    fun checks(
        chrootNgDevice: Boolean,
        chrootNgEnvironment: Boolean,
        rooted: Boolean,
        chrootDevice: Boolean,
        chrootEnvironment: Boolean,
    ) = RuntimeChecks(
        chrootNg = when {
            chrootNgDevice -> RuntimeSupport.DeviceUnsupported
            chrootNgEnvironment -> RuntimeSupport.EnvironmentUnsupported
            else -> RuntimeSupport.Supported
        },
        chroot = when {
            !rooted -> RuntimeSupport.NotRooted
            chrootDevice -> RuntimeSupport.DeviceUnsupported
            chrootEnvironment -> RuntimeSupport.EnvironmentUnsupported
            else -> RuntimeSupport.Supported
        },
    )
}
