package dev.zerotermux.app

import dev.zerotermux.environment.CatalogRootfs
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.PackageOrigin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/** Which package the first-run card recommends: the flagged one, or nothing when none is flagged. */
class FirstRunRecommendationTest {

    private fun pkg(id: String, recommended: Boolean = false) = CatalogRootfs(
        id = id,
        origin = PackageOrigin.Official,
        name = id,
        summary = "summary",
        sizeBytes = 1024,
        installedSizeBytes = 2048,
        arch = setOf("arm64"),
        distribution = Distribution.Debian,
        recommended = recommended,
    )

    @Test
    fun flaggedPackageIsRecommended() {
        val ubuntu = pkg("ubuntu", recommended = true)
        val catalog = listOf(pkg("debian"), ubuntu, pkg("alpine"))
        assertSame(ubuntu, firstRunRecommendation(catalog))
    }

    @Test
    fun noFlagMeansNoRecommendation() {
        assertNull(firstRunRecommendation(listOf(pkg("debian"), pkg("ubuntu"))))
        assertNull(firstRunRecommendation(emptyList()))
    }

    @Test
    fun firstFlagWinsWhenSeveralAreMarked() {
        val first = pkg("first", recommended = true)
        val catalog = listOf(first, pkg("second", recommended = true))
        assertEquals("first", firstRunRecommendation(catalog)?.id)
    }
}
