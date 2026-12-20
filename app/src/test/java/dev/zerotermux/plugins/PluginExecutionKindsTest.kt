package dev.zerotermux.plugins

import dev.zerotermux.R
import dev.zerotermux.plugins.region.RegionBehavior
import dev.zerotermux.plugins.region.RegionContracts
import dev.zerotermux.plugins.region.RegionOrder
import dev.zerotermux.plugins.ui.behaviorRiskBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginExecutionKindsTest {
    private fun intercept(engine: InterceptEngine?, script: String?) = InterceptDeclaration(
        region = RegionContracts.SessionOutput.id,
        may = setOf(RegionBehavior.ModifyArgs),
        order = RegionOrder.Normal,
        experimental = false,
        script = script,
        engine = engine,
    )

    private fun manifest(
        intercepts: List<InterceptDeclaration> = emptyList(),
        contributions: PluginContributions = PluginContributions(),
    ) = PluginManifest(
        id = "dev.example.tools",
        version = "1.0.0",
        minAppVersion = 1,
        name = LocalizedText(mapOf("en" to "Tools")),
        summary = LocalizedText(mapOf("en" to "")),
        description = LocalizedText(mapOf("en" to "")),
        developer = "dev",
        license = "GPL-3.0-or-later",
        sourceUrl = "https://example.com",
        environments = null,
        capabilities = emptySet(),
        requires = PluginRequires(),
        contributions = contributions,
        schema = 3,
        intercepts = intercepts,
    )

    @Test
    fun jsInterceptsAloneRunOnlyInTheEngine() {
        val m = manifest(listOf(intercept(InterceptEngine.Js, "filter.js")))
        assertTrue(m.usesJsEngine)
        assertFalse(m.runsEnvironmentCode)
        assertTrue(m.runsOnlyJs)
    }

    @Test
    fun oneShotInterceptScriptsRunInTheEnvironment() {
        val m = manifest(listOf(intercept(null, "filter.sh")))
        assertFalse(m.usesJsEngine)
        assertTrue(m.runsEnvironmentCode)
        assertFalse(m.runsOnlyJs)
    }

    @Test
    fun aProgramOrScriptContributionAddsEnvironmentCode() {
        val js = listOf(intercept(InterceptEngine.Js, "filter.js"))
        val withProgram = manifest(js, PluginContributions(program = ProgramContribution("main.sh")))
        assertTrue(withProgram.usesJsEngine)
        assertTrue(withProgram.runsEnvironmentCode)
        assertFalse(withProgram.runsOnlyJs)

        val withInfoRow = manifest(
            js,
            PluginContributions(infoRows = listOf(InfoRowContribution("row", LocalizedText(mapOf("en" to "Row")), "row.sh"))),
        )
        assertTrue(withInfoRow.runsEnvironmentCode)
    }

    @Test
    fun aPluginWithoutInterceptsIsNeitherJsNorOnlyJs() {
        val m = manifest()
        assertFalse(m.usesJsEngine)
        assertFalse(m.runsOnlyJs)
    }

    @Test
    fun riskTextFollowsTheCodeThatRuns() {
        assertEquals(R.string.plugin_behavior_risk_body_js, behaviorRiskBody(usesJsEngine = true, runsEnvironmentCode = false))
        assertEquals(R.string.plugin_behavior_risk_body_both, behaviorRiskBody(usesJsEngine = true, runsEnvironmentCode = true))
        assertEquals(R.string.plugin_behavior_risk_body, behaviorRiskBody(usesJsEngine = false, runsEnvironmentCode = true))
        assertEquals(R.string.plugin_behavior_risk_body, behaviorRiskBody(usesJsEngine = false, runsEnvironmentCode = false))
    }
}
