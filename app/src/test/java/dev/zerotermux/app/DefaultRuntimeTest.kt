package dev.zerotermux.app

import dev.zerotermux.environment.RuntimeChecks
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeSupport
import dev.zerotermux.environment.defaultRuntime
import org.junit.Assert.assertEquals
import org.junit.Test

/** The creation page's default runtime respects what this device can actually run. */
class DefaultRuntimeTest {

    private fun checks(chrootNg: RuntimeSupport, chroot: RuntimeSupport) =
        RuntimeChecks(chrootNg = chrootNg, chroot = chroot)

    @Test
    fun `an unsupported first choice yields to a runnable declared runtime`() {
        // chroot-ng is listed before chroot, but this device cannot run it; the default
        // must be chroot, not the first declared entry.
        val result = defaultRuntime(
            checks(RuntimeSupport.DeviceUnsupported, RuntimeSupport.Supported),
            setOf(RuntimeKind.ChrootNg, RuntimeKind.Chroot),
        )
        assertEquals(RuntimeKind.Chroot, result)
    }

    @Test
    fun `a package declaring only unsupported runtimes keeps the first for its reason`() {
        val result = defaultRuntime(
            checks(RuntimeSupport.DeviceUnsupported, RuntimeSupport.Supported),
            setOf(RuntimeKind.ChrootNg),
        )
        assertEquals(RuntimeKind.ChrootNg, result)
    }

    @Test
    fun `an undeclared runtime set still prefers proot`() {
        val result = defaultRuntime(
            checks(RuntimeSupport.DeviceUnsupported, RuntimeSupport.DeviceUnsupported),
            null,
        )
        assertEquals(RuntimeKind.PRoot, result)
    }

    @Test
    fun `root manager grant required keeps chroot selectable when it is the only allowed option`() {
        val result = defaultRuntime(
            checks(RuntimeSupport.DeviceUnsupported, RuntimeSupport.RootManagerGrantRequired("KernelSU")),
            setOf(RuntimeKind.ChrootNg, RuntimeKind.Chroot),
        )
        assertEquals(RuntimeKind.Chroot, result)
    }
}
