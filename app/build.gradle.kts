import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "io.zerotermux.next"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.zerotermux.next"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1"
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    buildTypes {
        getByName("debug") {
            buildConfigField("boolean", "SAMPLE_TOOLS", "true")
        }
        getByName("release") {
            buildConfigField("boolean", "SAMPLE_TOOLS", "false")
        }
        // Optimized like a release (R8, not debuggable) so demos show real smoothness, but keeps the
        // sample-data switch and installs with the debug key.
        create("demo") {
            initWith(getByName("release"))
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("debug")
            buildConfigField("boolean", "SAMPLE_TOOLS", "true")
            matchingFallbacks += listOf("release")
        }
    }

    packaging {
        jniLibs {
            // PRoot and its loader must exist as files in the native library directory to run.
            useLegacyPackaging = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.04.01"))
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("androidx.compose.animation:animation")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    // Installs the baseline profiles that Compose libraries ship, so scrolling is precompiled instead of JIT-warmed.
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    debugImplementation("androidx.compose.ui:ui-tooling")
    testImplementation("junit:junit:4.13.2")
    // Android ships org.json, but unit tests run on the JVM against empty stubs; this is the real one.
    testImplementation("org.json:json:20260814")
}

/**
 * Enforces the boundaries listed in doc/ARCHITECTURE.md on every .kt file under src/main/java.
 * Kept as a plain task with declared inputs so it also runs under the configuration cache.
 */
abstract class CheckArchitectureTask : DefaultTask() {

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @get:Internal
    abstract val repositoryRoot: Property<File>

    @TaskAction
    fun run() {
        val root = repositoryRoot.get().toPath()
        val violations = mutableListOf<String>()
        sources.files.sortedBy { it.path }.forEach { file ->
            val path = root.relativize(file.toPath()).toString().replace('\\', '/')
            file.readLines().forEachIndexed { index, line -> checkLine(path, index + 1, line, violations) }
        }
        if (violations.isEmpty()) {
            logger.lifecycle("checkArchitecture: all rules passed")
        } else {
            throw GradleException(violations.joinToString("\n"))
        }
    }

    private fun checkLine(path: String, line: Int, text: String, violations: MutableList<String>) {
        val at = "$path:$line"
        val projectImport = text.trimStart().startsWith("import io.zerotermux.next.")
        val inApp = "/next/app/" in path || path.endsWith("/next/MainActivity.kt")
        if (projectImport && ".data." in text && !inApp && "/data/" !in path) {
            violations += "$at 违反 R1：只有 app 层和数据层可以引用 data 包，界面、模型和公共代码都不行\n" +
                "  改法：把需要的数据作为参数传入，操作改为回调，由 app 层连接到 data"
        }
        if (projectImport && "import io.zerotermux.next.app." in text && !inApp) {
            violations += "$at 违反 R5：app 层在最上层，功能包不能引用它\n" +
                "  改法：把被引用的类型移到所属功能包或 common，由 app 层引用它"
        }
        val ownOrResources = "import io.zerotermux.next.common." in text ||
            text.trim() == "import io.zerotermux.next.R" || text.trim() == "import io.zerotermux.next.BuildConfig"
        if ("/next/common/" in path && projectImport && !ownOrResources) {
            violations += "$at 违反 R6：common 在最下层，不能引用功能包\n" +
                "  改法：把只属于某个功能的代码移到那个功能包"
        }
        val wrapsText = path.endsWith("/common/TextWrapping.kt")
        if (!wrapsText && "androidx.compose.ui.res.stringResource" in text) {
            violations += "$at 违反 R2：文字只经项目的取词函数，不能直接使用 Compose 的 stringResource\n" +
                "  改法：改为 import io.zerotermux.next.common.stringResource"
        }
        if (!wrapsText && "androidx.compose.ui.res.pluralStringResource" in text) {
            violations += "$at 违反 R3：复数只经项目的取词函数，不能直接使用 Compose 的 pluralStringResource\n" +
                "  改法：改为 import io.zerotermux.next.common.pluralStringResource"
        }
        val allowedPrefs = "/data/" in path || path.endsWith("/app/PrototypeViewModel.kt")
        if (!allowedPrefs && "SharedPreferences" in text) {
            violations += "$at 违反 R4：本地存储只在数据层，SharedPreferences 只能由 data/ 包和 PrototypeViewModel 使用\n" +
                "  改法：把读写移到该功能的 data/ 包，由 PrototypeViewModel 创建"
        }
    }
}

/**
 * Requires every Markdown document in the repository to exist in both Chinese and English, as
 * decided in doc/decisions/0021-bilingual-text.md. Kept as a plain task with declared inputs so it
 * also runs under the configuration cache.
 */
abstract class CheckDocsTask : DefaultTask() {

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val documents: ConfigurableFileCollection

    @get:Internal
    abstract val repositoryRoot: Property<File>

    @TaskAction
    fun run() {
        val root = repositoryRoot.get().toPath()
        val missing = documents.files
            .map { root.relativize(it.toPath()).toString().replace('\\', '/') }
            .filter { it.endsWith(".md") }
            .sorted()
            .mapNotNull { path ->
                val counterpart = if (path.endsWith(".en.md")) {
                    path.removeSuffix(".en.md") + ".md"
                } else {
                    path.removeSuffix(".md") + ".en.md"
                }
                counterpart.takeUnless { File(root.toFile(), it).isFile }?.let { "$path -> $it" }
            }
        if (missing.isEmpty()) {
            logger.lifecycle("checkDocs: every document has both language versions")
        } else {
            throw GradleException(
                "Missing document counterparts (see doc/decisions/0021-bilingual-text.md):\n" +
                    missing.joinToString("\n") { "  $it" }
            )
        }
    }
}

val architectureSources = fileTree("src/main/java") {
    include("**/*.kt")
}
val repositoryRootDir = rootDir

val checkArchitecture = tasks.register<CheckArchitectureTask>("checkArchitecture") {
    group = "verification"
    description = "Checks the package and resource rules listed in doc/ARCHITECTURE.md"
    sources.from(architectureSources)
    repositoryRoot.set(repositoryRootDir)
}

val docsTree = fileTree(rootDir) {
    // Public documents live at the top level and under doc/. The top-level README carries both
    // languages in one file, so it has no counterpart.
    include("*.md", "doc/**/*.md")
    exclude("README.md")
}

val checkDocs = tasks.register<CheckDocsTask>("checkDocs") {
    group = "verification"
    description = "Checks that every document has both Chinese and English versions"
    documents.from(docsTree)
    repositoryRoot.set(repositoryRootDir)
}

val runtimeJniLibsDir = File(projectDir, "src/main/jniLibs")
// chroot-ng ships for arm64 only; tools/upstream.py prepare generates all of them.
val runtimeLibPaths = listOf("arm64-v8a", "x86_64").flatMap { abi ->
    listOf("libproot.so", "libproot_loader.so", "libtalloc.so", "libandroid-shmem.so")
        .map { "$abi/$it" }
} + "arm64-v8a/libchrootng.so"

val checkRuntimeLibs = tasks.register("checkRuntimeLibs") {
    group = "verification"
    description = "Checks that the runtime libraries have been generated"
    doLast {
        val missingRuntime = runtimeLibPaths.filterNot { File(runtimeJniLibsDir, it).isFile }
        if (missingRuntime.isNotEmpty()) {
            throw GradleException(
                "Missing runtime libraries in app/src/main/jniLibs: " +
                    "${missingRuntime.joinToString()}. " +
                    "Run `python3 tools/upstream.py prepare` first (chroot-ng also needs the Android NDK)."
            )
        }
    }
}

abstract class GenerateUpstreamAssetsTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val registry: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun copy() {
        val target = outputDir.get().asFile.resolve("upstream")
        target.deleteRecursively()
        registry.get().asFile.copyTo(target.resolve(registry.get().asFile.name))
    }
}

// Registered as a generated asset directory so every task reading assets, lint included,
// depends on the copy.
val generateUpstreamAssets = tasks.register<GenerateUpstreamAssetsTask>("generateUpstreamAssets") {
    description = "Copies the upstream registry files the app reads into generated assets"
    registry.set(rootProject.layout.projectDirectory.file("upstream/termux-bootstrap.json"))
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(
            generateUpstreamAssets,
            GenerateUpstreamAssetsTask::outputDir,
        )
    }
}

tasks.named("preBuild") {
    dependsOn(checkRuntimeLibs)
}

tasks.named("check") {
    dependsOn(checkArchitecture, checkDocs)
}
