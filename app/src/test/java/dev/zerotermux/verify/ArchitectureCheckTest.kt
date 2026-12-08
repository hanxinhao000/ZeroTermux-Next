package dev.zerotermux.verify

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchitectureCheckTest {

    private fun check(path: String, vararg lines: String) =
        checkSource(path, lines.joinToString("\n"))

    private fun source(pkg: String, vararg body: String) =
        (listOf("package $pkg") + body).joinToString("\n")

    @Test
    fun dataPackagesAreJudgedByPackageDeclarationNotPath() {
        // The path says ui/ but the package says data/: the package wins, no violation.
        val dataInUiPath = check(
            "app/src/main/java/dev/zerotermux/environment/ui/Fake.kt",
            source(
                "dev.zerotermux.environment.data",
                "import dev.zerotermux.environment.data.EnvironmentRecords",
                "class Fake",
            ),
        )
        assertEquals(emptyList<Violation>(), dataInUiPath)

        // The path says data/ but the package says ui/: the old path exemption is gone.
        val uiInDataPath = check(
            "app/src/main/java/dev/zerotermux/environment/data/Fake.kt",
            source(
                "dev.zerotermux.environment.ui",
                "import dev.zerotermux.environment.data.EnvironmentRecords",
                "class Fake",
            ),
        )
        assertEquals(listOf(1), uiInDataPath.map { it.constraint })
    }

    @Test
    fun onlyAppMainActivityAndDataMayReferenceDataPackages() {
        val uiReachingData = check(
            "app/src/main/java/dev/zerotermux/environment/ui/Fake.kt",
            source(
                "dev.zerotermux.environment.ui",
                "import dev.zerotermux.ssh.data.SshKeyStore",
                "class Fake",
            ),
        )
        // environment -> ssh is an allowed edge, so only constraint 1 fires.
        assertEquals(listOf(1), uiReachingData.map { it.constraint })

        val modelReachingData = check(
            "app/src/main/java/dev/zerotermux/environment/Fake.kt",
            source(
                "dev.zerotermux.environment",
                "import dev.zerotermux.environment.data.EnvironmentRecords",
                "class Fake",
            ),
        )
        assertEquals(listOf(1), modelReachingData.map { it.constraint })

        val dataReachingData = check(
            "app/src/main/java/dev/zerotermux/terminal/data/Fake.kt",
            source(
                "dev.zerotermux.terminal.data",
                "import dev.zerotermux.ssh.data.SshSessions",
                "class Fake",
            ),
        )
        assertEquals(emptyList<Violation>(), dataReachingData)

        val appReachingData = check(
            "app/src/main/java/dev/zerotermux/app/Fake.kt",
            source(
                "dev.zerotermux.app",
                "import dev.zerotermux.ai.data.AiKeyStore",
                "class Fake",
            ),
        )
        assertEquals(emptyList<Violation>(), appReachingData)

        val entryReachingData = check(
            "app/src/main/java/dev/zerotermux/MainActivity.kt",
            source(
                "dev.zerotermux",
                "import dev.zerotermux.settings.data.AppLanguages",
                "class Fake",
            ),
        )
        assertEquals(emptyList<Violation>(), entryReachingData)
    }

    @Test
    fun appIsTheTopLayer() {
        val featureReachingApp = check(
            "app/src/main/java/dev/zerotermux/environment/ui/Fake.kt",
            source(
                "dev.zerotermux.environment.ui",
                "import dev.zerotermux.app.ZeroTermuxApp",
                "class Fake",
            ),
        )
        // Constraint 2 covers the app package; the dependency rule skips app targets.
        assertEquals(listOf(2), featureReachingApp.map { it.constraint })

        val featureReachingEntry = check(
            "app/src/main/java/dev/zerotermux/environment/ui/Fake.kt",
            source(
                "dev.zerotermux.environment.ui",
                "import dev.zerotermux.MainActivity",
                "class Fake",
            ),
        )
        // MainActivity resolves to the app tier, so constraint 2 fires here too.
        assertEquals(listOf(2), featureReachingEntry.map { it.constraint })

        val appReachingApp = check(
            "app/src/main/java/dev/zerotermux/app/Fake.kt",
            source(
                "dev.zerotermux.app",
                "import dev.zerotermux.app.Navigation",
                "class Fake",
            ),
        )
        assertEquals(emptyList<Violation>(), appReachingApp)

        val entryReachingApp = check(
            "app/src/main/java/dev/zerotermux/MainActivity.kt",
            source(
                "dev.zerotermux",
                "import dev.zerotermux.app.ZeroTermuxApp",
                "class Fake",
            ),
        )
        assertEquals(emptyList<Violation>(), entryReachingApp)
    }

    @Test
    fun commonSitsAtTheBottom() {
        val commonReachingFeature = check(
            "app/src/main/java/dev/zerotermux/common/Fake.kt",
            source(
                "dev.zerotermux.common",
                "import dev.zerotermux.environment.LinuxEnvironment",
                "class Fake",
            ),
        )
        assertEquals(listOf(3), commonReachingFeature.map { it.constraint })

        val commonReachingResources = check(
            "app/src/main/java/dev/zerotermux/common/Fake.kt",
            source(
                "dev.zerotermux.common",
                "import dev.zerotermux.common.Theme",
                "import dev.zerotermux.R",
                "import dev.zerotermux.BuildConfig",
                "class Fake",
            ),
        )
        assertEquals(emptyList<Violation>(), commonReachingResources)
    }

    @Test
    fun featureDependenciesFollowTheTable() {
        val unlistedEdge = check(
            "app/src/main/java/dev/zerotermux/ssh/data/Fake.kt",
            source(
                "dev.zerotermux.ssh.data",
                "import dev.zerotermux.sync.data.LocalSyncSettings",
                "class Fake",
            ),
        )
        assertEquals(listOf(4), unlistedEdge.map { it.constraint })
        assertTrue(unlistedEdge.single().detail.contains("ssh"))
        assertTrue(unlistedEdge.single().detail.contains("sync"))
        assertTrue(unlistedEdge.single().detail.contains("ARCHITECTURE.md"))

        val listedEdge = check(
            "app/src/main/java/dev/zerotermux/environment/ui/Fake.kt",
            source(
                "dev.zerotermux.environment.ui",
                "import dev.zerotermux.plugins.PluginEntry",
                "class Fake",
            ),
        )
        assertEquals(emptyList<Violation>(), listedEdge)

        val leafFeatureReachingUp = check(
            "app/src/main/java/dev/zerotermux/download/data/Fake.kt",
            source(
                "dev.zerotermux.download.data",
                "import dev.zerotermux.environment.RuntimeKind",
                "class Fake",
            ),
        )
        assertEquals(listOf(4), leafFeatureReachingUp.map { it.constraint })

        // common is the bottom layer: every feature may reference it without a table edge.
        val featureReachingCommon = check(
            "app/src/main/java/dev/zerotermux/terminal/Fake.kt",
            source(
                "dev.zerotermux.terminal",
                "import dev.zerotermux.common.Theme",
                "class Fake",
            ),
        )
        assertEquals(emptyList<Violation>(), featureReachingCommon)

        // A package outside the table must be added to doc/ARCHITECTURE.md before use.
        val newTarget = check(
            "app/src/main/java/dev/zerotermux/environment/ui/Fake.kt",
            source(
                "dev.zerotermux.environment.ui",
                "import dev.zerotermux.newtool.Widget",
                "class Fake",
            ),
        )
        assertEquals(listOf(4), newTarget.map { it.constraint })

        val newSource = check(
            "app/src/main/java/dev/zerotermux/newtool/Fake.kt",
            source(
                "dev.zerotermux.newtool",
                "import dev.zerotermux.environment.LinuxEnvironment",
                "class Fake",
            ),
        )
        assertEquals(listOf(4), newSource.map { it.constraint })
    }

    @Test
    fun textMustGoThroughTheProjectWrappers() {
        val directStringResource = check(
            "app/src/main/java/dev/zerotermux/environment/ui/Fake.kt",
            source(
                "dev.zerotermux.environment.ui",
                "import androidx.compose.ui.res.stringResource",
                "class Fake",
            ),
        )
        assertEquals(listOf(5), directStringResource.map { it.constraint })

        val directPlural = check(
            "app/src/main/java/dev/zerotermux/environment/ui/Fake.kt",
            source(
                "dev.zerotermux.environment.ui",
                "import androidx.compose.ui.res.pluralStringResource",
                "class Fake",
            ),
        )
        assertEquals(listOf(5), directPlural.map { it.constraint })

        val wrapperItself = check(
            "app/src/main/java/dev/zerotermux/common/TextWrapping.kt",
            source(
                "dev.zerotermux.common",
                "import androidx.compose.ui.res.stringResource",
                "import androidx.compose.ui.res.pluralStringResource",
                "fun stringResource() {}",
            ),
        )
        assertEquals(emptyList<Violation>(), wrapperItself)

        // Prose mentioning the Compose functions is not a use.
        val commentOnly = check(
            "app/src/main/java/dev/zerotermux/environment/ui/Fake.kt",
            source(
                "dev.zerotermux.environment.ui",
                "// androidx.compose.ui.res.stringResource is banned here",
                "/* androidx.compose.ui.res.pluralStringResource too */",
                "class Fake",
            ),
        )
        assertEquals(emptyList<Violation>(), commentOnly)
    }

    @Test
    fun sharedPreferencesStayInTheDataLayer() {
        val uiTouchingPrefs = check(
            "app/src/main/java/dev/zerotermux/environment/ui/Fake.kt",
            source(
                "dev.zerotermux.environment.ui",
                "class Fake { fun f(c: android.content.Context) = c.getSharedPreferences(\"x\", 0) }",
            ),
        )
        assertEquals(listOf(6), uiTouchingPrefs.map { it.constraint })

        val dataTouchingPrefs = check(
            "app/src/main/java/dev/zerotermux/settings/data/Fake.kt",
            source(
                "dev.zerotermux.settings.data",
                "import android.content.SharedPreferences",
                "class Fake(private val p: SharedPreferences)",
            ),
        )
        assertEquals(emptyList<Violation>(), dataTouchingPrefs)

        val viewModelTouchingPrefs = check(
            "app/src/main/java/dev/zerotermux/app/PrototypeViewModel.kt",
            source(
                "dev.zerotermux.app",
                "class Fake { fun f(c: android.content.Context) = c.getSharedPreferences(\"x\", 0) }",
            ),
        )
        assertEquals(emptyList<Violation>(), viewModelTouchingPrefs)

        val otherAppFileTouchingPrefs = check(
            "app/src/main/java/dev/zerotermux/app/Fake.kt",
            source(
                "dev.zerotermux.app",
                "class Fake { fun f(c: android.content.Context) = c.getSharedPreferences(\"x\", 0) }",
            ),
        )
        assertEquals(listOf(6), otherAppFileTouchingPrefs.map { it.constraint })

        // A comment naming SharedPreferences is not a use.
        val commentOnly = check(
            "app/src/main/java/dev/zerotermux/environment/ui/Fake.kt",
            source(
                "dev.zerotermux.environment.ui",
                "// storage goes through SharedPreferences in data/",
                "class Fake",
            ),
        )
        assertEquals(emptyList<Violation>(), commentOnly)
    }

    @Test
    fun processQueryApisAreBanned() {
        val processHandle = check(
            "app/src/main/java/dev/zerotermux/plugins/data/Fake.kt",
            source(
                "dev.zerotermux.plugins.data",
                "class Fake { fun f() = ProcessHandle.current() }",
            ),
        )
        assertEquals(listOf(7), processHandle.map { it.constraint })

        val toHandle = check(
            "app/src/main/java/dev/zerotermux/plugins/data/Fake.kt",
            source(
                "dev.zerotermux.plugins.data",
                "class Fake { fun f(p: Process) = p.toHandle() }",
            ),
        )
        assertEquals(listOf(7), toHandle.map { it.constraint })

        val commentOnly = check(
            "app/src/main/java/dev/zerotermux/plugins/data/Fake.kt",
            source(
                "dev.zerotermux.plugins.data",
                "// ProcessHandle would be nicer here but is not in the SDK",
                "class Fake",
            ),
        )
        assertEquals(emptyList<Violation>(), commentOnly)
    }

    @Test
    fun reportsTheViolatingLine() {
        val violations = check(
            "app/src/main/java/dev/zerotermux/sync/ui/Fake.kt",
            source(
                "dev.zerotermux.sync.ui",
                "import dev.zerotermux.common.Theme",
                "",
                "import dev.zerotermux.ssh.data.SshKeyStore",
                "class Fake",
            ),
        )
        // ui -> ssh.data breaks constraint 1; sync -> ssh is an allowed edge.
        assertEquals(listOf(1), violations.map { it.constraint })
        assertEquals(4, violations.single().line)
        assertTrue(violations.single().toString().startsWith("app/src/main/java/dev/zerotermux/sync/ui/Fake.kt:4"))
    }

    @Test
    fun checkDirectoryFindsViolationsUnderTheSourceRoot() {
        val root = Files.createTempDirectory("arch-check").toFile()
        try {
            val javaDir = File(root, "app/src/main/java")
            val badDir = File(javaDir, "dev/zerotermux/ssh/ui").apply { mkdirs() }
            val bad = File(badDir, "Bad.kt").apply {
                writeText(
                    source(
                        "dev.zerotermux.ssh.ui",
                        "import dev.zerotermux.sync.data.LocalSyncSettings",
                        "class Bad",
                    )
                )
            }
            val goodDir = File(javaDir, "dev/zerotermux/common").apply { mkdirs() }
            val good = File(goodDir, "Good.kt").apply {
                writeText(
                    source(
                        "dev.zerotermux.common",
                        "import dev.zerotermux.common.Theme",
                        "class Good",
                    )
                )
            }
            val violations = checkDirectory(javaDir, root)
            assertEquals(2, violations.size)
            assertTrue(violations.all { it.constraint == 1 || it.constraint == 4 })
            assertTrue(violations.any { it.path.endsWith("ssh/ui/Bad.kt") && it.constraint == 1 })
            assertTrue(violations.any { it.path.endsWith("ssh/ui/Bad.kt") && it.constraint == 4 })
            assertTrue(good.isFile && bad.isFile)
        } finally {
            root.deleteRecursively()
        }
    }
}
