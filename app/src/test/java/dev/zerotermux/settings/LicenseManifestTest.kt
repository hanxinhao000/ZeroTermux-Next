package dev.zerotermux.settings

import dev.zerotermux.settings.data.LicenseAssets
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The open-source licenses page is only honest while assets/licenses.json lists everything the
 * APK ships. These tests fail when a new upstream registry or a new Gradle dependency is not
 * covered by the manifest.
 */
class LicenseManifestTest {

    private val manifest: LicenseCatalog by lazy { loadManifest() }

    private fun repoFile(vararg candidates: String): File =
        candidates.map(::File).firstOrNull { it.exists() }
            ?: throw AssertionError("none of ${candidates.joinToString()} found")

    private fun manifestFile(): File = repoFile(
        "src/main/assets/licenses.json",
        "app/src/main/assets/licenses.json",
    )

    private fun textsDir(): File = repoFile(
        "src/main/assets/licenses",
        "app/src/main/assets/licenses",
    )

    private fun upstreamDir(): File = repoFile("../upstream", "upstream")

    private fun shippedDependenciesFile(): File = repoFile(
        "build/generated/shipped-dependencies.txt",
        "app/build/generated/shipped-dependencies.txt",
    )

    private fun loadManifest(): LicenseCatalog {
        val parsed = LicenseAssets.parse(manifestFile().readText())
        assertNotNull("licenses.json did not parse", parsed)
        return parsed!!
    }

    /** Registries the APK ships; a registry marked "shipped_in_app": false is not in the APK. */
    private fun upstreamNames(): Set<String> = upstreamDir().listFiles { file -> file.extension == "json" }
        ?.map { JSONObject(it.readText()) }
        // The Termux plugin apps and their libraries are separate APKs, not part of this APK.
        ?.filter { it.optBoolean("shipped_in_app", true) }
        ?.map { it.getString("name") }
        ?.toSet()
        ?: emptySet()

    /**
     * "group:artifact" coordinates resolved on the runtime classpath of every build type,
     * transitives included. Written by the generateShippedDependencies Gradle task, which
     * every unit test task depends on.
     */
    private fun shippedCoordinates(): Set<String> =
        shippedDependenciesFile().readLines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()

    @Test
    fun manifestListsEveryUpstreamRegistry() {
        val covered = manifest.components.mapNotNull { it.upstream }.toSet()
        val missing = upstreamNames() - covered
        assertTrue("upstream registries missing from licenses.json: ${missing.joinToString()}", missing.isEmpty())
    }

    @Test
    fun manifestHasNoUnknownUpstreamRegistries() {
        val known = upstreamNames()
        val unknown = manifest.components.mapNotNull { it.upstream }.filter { it !in known }.toSet()
        assertTrue("licenses.json upstream fields without a registry: ${unknown.joinToString()}", unknown.isEmpty())
    }

    @Test
    fun manifestListsEveryShippedGradleDependency() {
        val covered = manifest.components.flatMap { it.maven }.toSet()
        val shipped = shippedCoordinates()
        assertTrue("resolved dependency list is empty", shipped.isNotEmpty())
        val missing = shipped - covered
        assertTrue("Gradle dependencies missing from licenses.json: ${missing.joinToString()}", missing.isEmpty())
    }

    @Test
    fun everyComponentHasABundledLicenseText() {
        val dir = textsDir()
        manifest.components.forEach { component ->
            val file = File(dir, component.licenseText)
            assertTrue("missing license text ${component.licenseText} for ${component.id}", file.isFile)
            assertTrue("empty license text ${component.licenseText}", file.readText().isNotBlank())
        }
    }

    @Test
    fun componentFieldsAreWellFormed() {
        val ids = manifest.components.map { it.id }
        assertEquals("duplicate component ids", ids.size, ids.toSet().size)
        manifest.components.forEach { component ->
            assertTrue("${component.id}: blank name", component.name.isNotBlank())
            assertTrue("${component.id}: blank license", component.license.en.isNotBlank())
            component.purpose?.let { assertTrue("${component.id}: blank purpose", it.en.isNotBlank()) }
            component.modifications?.let { assertTrue("${component.id}: blank modifications", it.en.isNotBlank()) }
            component.maven.forEach { coord ->
                val parts = coord.split(":")
                assertEquals("${component.id}: bad maven coordinate $coord", 2, parts.size)
                assertTrue("${component.id}: bad maven coordinate $coord", parts.all { it.isNotBlank() })
            }
            if (component.modified) {
                assertNotNull("${component.id}: modified without a modifications note", component.modifications)
            }
        }
    }

    @Test
    fun parseRejectsMalformedManifest() {
        assertNull(LicenseAssets.parse("{not json"))
        assertNull(LicenseAssets.parse("{}"))
        assertNull(LicenseAssets.parse("""{"components": [{"id": "x"}]}"""))
    }

    @Test
    fun parseResolvesDefaultLicenseText() {
        val catalog = LicenseAssets.parse(
            """{"releasePage": "https://example.com", "components": [
                {"id": "a", "name": "A", "license": "MIT"}
            ]}""",
        )
        assertNotNull(catalog)
        assertEquals("MIT.txt", catalog?.components?.single()?.licenseText)
        assertEquals("A", catalog?.component("a")?.name)
        assertNull(catalog?.component("missing"))
    }
}
