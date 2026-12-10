package dev.zerotermux.environment.ui

import dev.zerotermux.environment.EnvironmentFailure
import dev.zerotermux.environment.RuntimeSupport
import dev.zerotermux.environment.SuDiagnostics
import dev.zerotermux.environment.SuFailureKind
import dev.zerotermux.environment.SuStep
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The failure line a failed environment shows: an ownership-restore failure names that
 * step instead of blaming the root request, while the probe's own failures keep the
 * runtime support wording.
 */
class FailureTextTest {

    private fun check(su: SuDiagnostics?) =
        EnvironmentFailure.RuntimeCheck(RuntimeSupport.RootFailed, su)

    private fun su(step: SuStep) = SuDiagnostics(
        step = step,
        kind = SuFailureKind.ExitedNonZero,
        suPath = "/system_ext/bin/su",
        exitCode = 126,
        output = "find: exec chown: Argument list too long",
    )

    @Test
    fun ownershipRestoreFailureIsRecognized() {
        assertTrue(check(su(SuStep.Ownership)).isOwnershipRestore())
    }

    @Test
    fun rootCheckAndLaunchFailuresKeepTheSupportWording() {
        for (step in listOf(SuStep.Check, SuStep.Launch)) {
            assertFalse(check(su(step)).isOwnershipRestore())
        }
        assertFalse(check(null).isOwnershipRestore())
    }
}
