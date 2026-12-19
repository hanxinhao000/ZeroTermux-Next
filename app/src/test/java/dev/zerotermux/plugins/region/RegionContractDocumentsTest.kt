package dev.zerotermux.plugins.region

import com.fasterxml.jackson.databind.ObjectMapper
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Keeps doc/schema/regions in step with the contracts in [RegionContracts]: one file per
 * region version, each equal to what the code exports and valid against
 * doc/schema/region-contract.schema.json. The code is the source of truth; the files are
 * generated from it.
 *
 * After changing a contract, rewrite the files by running the tests with the system
 * property set, for example
 * `./gradlew :app:testDebugUnitTest --tests '*RegionContractDocumentsTest' -Dzt.exportRegions=true`
 * (build.gradle.kts forwards it to the test JVM), then review and commit the diff. The
 * export also deletes files whose region no longer exists.
 */
class RegionContractDocumentsTest {

    private val mapper = ObjectMapper()
    private val factory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)

    private fun docDir(path: String): File =
        listOf(File("../doc/$path"), File("doc/$path")).firstOrNull { it.exists() }
            ?: throw AssertionError("doc/$path not found")

    private val regionsDir: File get() = docDir("schema/regions")
    private val schemaFile: File get() = docDir("schema/region-contract.schema.json")

    private val howToExport =
        "Re-export with: ./gradlew :app:testDebugUnitTest --tests '*RegionContractDocumentsTest' " +
            "-Dzt.exportRegions=true, then review and commit doc/schema/regions."

    private fun exportIfAsked() {
        if (System.getProperty("zt.exportRegions") != "true") return
        val expected = RegionContracts.all.associateBy(RegionContractJson::fileName)
        regionsDir.listFiles { file -> file.extension == "json" && file.name !in expected }
            ?.forEach { it.delete() }
        expected.forEach { (name, contract) ->
            File(regionsDir, name).writeText(RegionContractJson.toText(contract), Charsets.UTF_8)
        }
    }

    @Test
    fun `region files match the contracts the code exports`() {
        exportIfAsked()
        val expected = RegionContracts.all.associateBy(RegionContractJson::fileName)
        val present = regionsDir.listFiles { file -> file.isFile }.orEmpty().map { it.name }.toSet()

        assertEquals(
            "doc/schema/regions has files with no contract, or contracts without a file. $howToExport",
            expected.keys.sorted(),
            present.sorted(),
        )
        expected.forEach { (name, contract) ->
            val onDisk = mapper.readTree(File(regionsDir, name))
            assertEquals(
                "doc/schema/regions/$name differs from the code's contract. $howToExport",
                RegionContractJson.toNode(contract),
                onDisk,
            )
        }
    }

    @Test
    fun `region files validate against the schema`() {
        val schema = factory.getSchema(schemaFile.inputStream())
        RegionContracts.all.forEach { contract ->
            val name = RegionContractJson.fileName(contract)
            val errors = schema.validate(mapper.readTree(File(regionsDir, name)))
            assertTrue("$name does not validate: $errors. $howToExport", errors.isEmpty())
        }
    }

    @Test
    fun `the schema rejects documents that stray from the contract shape`() {
        val schema = factory.getSchema(schemaFile.inputStream())
        val good = RegionContractJson.toNode(RegionContracts.EnvironmentStart)
        assertTrue(schema.validate(good).isEmpty())

        val unknownKey = good.deepCopy().apply { put("extra", 1) }
        assertTrue("an unknown key passed", schema.validate(unknownKey).isNotEmpty())

        val badCategory = good.deepCopy().apply { put("category", "async") }
        assertTrue("an unknown category passed", schema.validate(badCategory).isNotEmpty())

        val badAccess = good.deepCopy()
        (badAccess.get("args").get(0) as com.fasterxml.jackson.databind.node.ObjectNode).put("access", "write")
        assertTrue("an unknown access passed", schema.validate(badAccess).isNotEmpty())

        val badBehavior = good.deepCopy()
        (badBehavior.get("behaviors") as com.fasterxml.jackson.databind.node.ObjectNode)
            .putObject("rewrite").put("sensitivity", "normal").put("experimental", false)
        assertTrue("an unknown behavior passed", schema.validate(badBehavior).isNotEmpty())
    }
}
