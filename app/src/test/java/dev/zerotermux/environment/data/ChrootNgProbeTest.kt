package dev.zerotermux.environment.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** `libchrootng.so --probe` output parsing: the filter verdict line is indented. */
class ChrootNgProbeTest {

    /**
     * Real `--probe` output captured on emulator-5554 (arm64-v8a, Android 15) as the app uid:
     * exit code 0, seccomp filter WORKS, execmem OK. The filter line carries a two-space
     * indent, which is what the old `startsWith("filter")` check missed.
     */
    private val deviceOutput = """
        chroot-ng probe

        kernel:
          sysname   Linux
          release   6.6.30-android15-8-gdd9c02ccfe27-ab11987101-4k  (parsed 6.6)
          machine   aarch64
          seccomp-BPF floor (>=3.5): yes

        process:
          pagesize  4096
          hwcap     0xffb3ffff
          at_secure 0
          uid=10210 euid=10210 gid=10210 egid=10210

        seccomp:
          prctl(GET_SECCOMP)  present (current mode 0)
          filter RET_ERRNO    WORKS

        execmem (anon mmap RW -> mprotect RX -> execute):
          RESULT    OK (executed thunk)

        noexec mounts (statfs f_flags):
          / noexec=no  (f_type=0xef53)
          . noexec=no  (f_type=0xef53)

        verdict:
          primary in-process tier: LIKELY VIABLE
          hard prerequisites (kernel, execmem) pass. On REAL hardware
          the seccomp line above must also read 'filter RET_ERRNO WORKS';
          a rejection there (not under qemu) is itself a hard blocker.
    """.trimIndent()

    @Test
    fun `indented WORKS filter line means the probe passes`() {
        assertTrue(chrootNgProbeWorks(deviceOutput))
    }

    @Test
    fun `unindented filter line also passes`() {
        val output = deviceOutput.replace("  filter RET_ERRNO", "filter RET_ERRNO")
        assertTrue(chrootNgProbeWorks(output))
    }

    @Test
    fun `missing filter line fails`() {
        assertFalse(chrootNgProbeWorks(""))
        assertFalse(chrootNgProbeWorks("chroot-ng probe\nkernel: nothing\n"))
    }

    @Test
    fun `filter line without WORKS fails`() {
        val output = deviceOutput.replace("WORKS", "FAILS")
        assertFalse(chrootNgProbeWorks(output))
    }

    @Test
    fun `WORKS away from a filter line does not count`() {
        // The verdict text quotes 'filter RET_ERRNO WORKS' mid-sentence; only a line that
        // starts with filter after trimming may carry the verdict.
        val output = "verdict:\n  the seccomp line must read 'filter RET_ERRNO WORKS'\n"
        assertFalse(chrootNgProbeWorks(output))
    }
}
