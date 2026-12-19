package dev.zerotermux.plugins

import dev.zerotermux.plugins.data.PluginPackages
import dev.zerotermux.plugins.data.PluginPackages.PackageResult
import dev.zerotermux.plugins.data.PluginRegionRegistry
import dev.zerotermux.plugins.data.parsePluginManifest
import dev.zerotermux.plugins.region.RegionBehavior
import dev.zerotermux.plugins.region.RegionDeclareResult
import dev.zerotermux.plugins.region.RegionRegisterResult
import dev.zerotermux.plugins.region.Schema2Key
import dev.zerotermux.plugins.region.declaredChanges
import dev.zerotermux.plugins.region.describe
import dev.zerotermux.plugins.region.translateSchema2
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test

/**
 * The schema 2 translation over the compatibility corpus (`plugin-compat/official`,
 * `plugin-compat/regression`): the registry accepts every translation, the impact list the
 * translation yields equals `declaredChanges` item by item (research 3.5), and the
 * translation's text form matches its golden file under `plugin-compat/translation`.
 *
 * Regenerating the golden files (rewrites them in the source tree; review the diff):
 *
 *     ZT_COMPAT_WRITE_GOLDEN=1 ./gradlew :app:cleanTestDebugUnitTest :app:testDebugUnitTest \
 *         --tests 'dev.zerotermux.plugins.PluginTranslationCompatTest'
 */
class PluginTranslationCompatTest {

    private val writeMode = System.getenv("ZT_COMPAT_WRITE_GOLDEN") == "1"

    private val compatRoot = File(
        checkNotNull(javaClass.classLoader?.getResource("plugin-compat")) { "plugin-compat is missing" }.toURI(),
    )

    private val corpus: List<Pair<String, PluginManifest>> by lazy {
        val official = File(compatRoot, "official").listFiles { f -> f.isDirectory }.orEmpty()
            .flatMap { dir ->
                dir.listFiles { f -> f.extension == "ztplugin" }.orEmpty().map { "${dir.name}-${it.nameWithoutExtension}" to it }
            }
        val regression = File(compatRoot, "regression").listFiles { f -> f.extension == "ztplugin" }.orEmpty()
            .map { it.nameWithoutExtension to it }
        (official + regression).sortedBy { it.first }.map { (name, file) ->
            val result = PluginPackages.inspect(file) { parsePluginManifest(it, 99) }
            assertTrue("$name was rejected: $result", result is PackageResult.Success)
            name to (result as PackageResult.Success).manifest
        }
    }

    @Test
    fun `the corpus is all there`() {
        assertEquals(10, corpus.size)
    }

    @Test
    fun `the registry accepts and registers every translation`() {
        val registry = PluginRegionRegistry()
        corpus.forEach { (name, manifest) ->
            val declarations = translateSchema2(manifest).declarations
            assertEquals(name, RegionDeclareResult.Accepted, registry.declare(name, 0L, declarations))
            declarations.forEach {
                assertTrue(name, registry.register(name, it.region, it.may) is RegionRegisterResult.Registered)
            }
        }
    }

    @Test
    fun `old plugins never get more than observing, supplying and replacing their own runtime`() {
        corpus.forEach { (name, manifest) ->
            translateSchema2(manifest).declarations.forEach { declaration ->
                assertFalse("$name ${declaration.region}", RegionBehavior.Cancel in declaration.may)
                assertFalse("$name ${declaration.region}", RegionBehavior.ModifyArgs in declaration.may)
                if (RegionBehavior.Replace in declaration.may) {
                    assertTrue(
                        "$name ${declaration.region}",
                        translateSchema2(manifest).parts.any { it.key == Schema2Key.Runtimes },
                    )
                }
            }
        }
    }

    @Test
    fun `the translation yields the same impact list as declaredChanges`() {
        corpus.forEach { (name, manifest) ->
            assertEquals(name, declaredChanges(manifest), translateSchema2(manifest).declaredChanges())
        }
    }

    @Test
    fun `the translations match their golden files`() {
        val dir = goldenDir()
        if (writeMode) {
            dir.mkdirs()
            dir.listFiles { f -> f.extension == "txt" }.orEmpty().forEach { it.delete() }
            corpus.forEach { (name, manifest) -> File(dir, "$name.txt").writeText(translateSchema2(manifest).describe()) }
            return
        }
        assumeFalse(writeMode)
        assertEquals(
            "golden files do not match the corpus",
            corpus.map { "${it.first}.txt" },
            dir.listFiles { f -> f.extension == "txt" }.orEmpty().map { it.name }.sorted(),
        )
        corpus.forEach { (name, manifest) ->
            assertEquals(name, File(dir, "$name.txt").readText(), translateSchema2(manifest).describe())
        }
    }

    /** The golden directory in the source tree, so write mode updates the files that get committed. */
    private fun goldenDir(): File {
        val source = File("src/test/resources/plugin-compat/translation")
        return if (File("src/test/resources/plugin-compat").isDirectory) source else File(compatRoot, "translation")
    }
}
