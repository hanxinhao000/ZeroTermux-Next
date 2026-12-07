package io.zerotermux.next.environment.data

import io.zerotermux.next.environment.ChrootNgSupport
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Whether chroot-ng can run here. The real check runs its probe on the device (arm64, seccomp,
 * execmem) and checks the environment's root filesystem; the prototype reports support unless a
 * debug switch reproduces either failure. The switches last until the process ends.
 */
internal object MockRuntimeProbe {
    val deviceUnsupported = MutableStateFlow(false)
    val environmentUnsupported = MutableStateFlow(false)

    fun chrootNgSupport(deviceUnsupported: Boolean, environmentUnsupported: Boolean): ChrootNgSupport = when {
        deviceUnsupported -> ChrootNgSupport.DeviceUnsupported
        environmentUnsupported -> ChrootNgSupport.EnvironmentUnsupported
        else -> ChrootNgSupport.Supported
    }
}
