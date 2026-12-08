package dev.zerotermux.verify

import java.io.File
import kotlin.system.exitProcess

/**
 * One broken constraint of doc/ARCHITECTURE.md, reported as "$path:$line 违反约束 N：...".
 */
internal data class Violation(
    val path: String,
    val line: Int,
    val constraint: Int,
    val detail: String,
) {
    override fun toString() = "$path:$line 违反约束 $constraint：$detail"
}

private const val ROOT_PACKAGE = "dev.zerotermux"

/**
 * Constraint 4's allowed edges, mirrored by the table in doc/ARCHITECTURE.md. Keep the
 * two in sync: an edge missing here fails the check, and the error message names the
 * table to update. `download` and `runtime` currently have no outgoing edges.
 */
private val ALLOWED_EDGES: Map<String, Set<String>> = mapOf(
    "ai" to setOf("environment", "ssh"),
    "catalog" to setOf("download", "environment", "plugins"),
    "environment" to setOf(
        "catalog", "download", "plugins", "report", "runtime", "settings", "ssh", "terminal",
    ),
    "plugins" to setOf("download", "environment", "runtime", "sync"),
    "repair" to setOf("environment"),
    "report" to setOf("environment", "ssh"),
    "settings" to setOf("ai", "plugins", "sync", "terminal"),
    "ssh" to setOf("environment", "terminal"),
    "sync" to setOf("settings", "ssh"),
    "terminal" to setOf("ai", "environment", "plugins", "runtime", "ssh"),
)

private data class ParsedSource(
    /** "app" for dev.zerotermux and dev.zerotermux.app.*, "common", a feature name, or null for a foreign package. */
    val feature: String?,
    /** "data", "ui" or "root": the layer inside the feature package. */
    val layer: String,
    val name: String,
    /** Source lines with comments and literal contents blanked to spaces, newlines kept. */
    val lines: List<String>,
    /** Line number to imported dev.zerotermux path, star imports included. */
    val imports: List<Pair<Int, String>>,
)

private val PACKAGE_DECL = Regex("""^package\s+([\w.]+)""", RegexOption.MULTILINE)
private val IMPORT_DECL = Regex("""^\s*import\s+(dev\.zerotermux\.[\w.]+)""")

/**
 * Checks one source file against constraints 1-7 and returns every violation. [path]
 * is the repository-relative path used in messages; the rules themselves key off the
 * file's `package` declaration, so a file cannot dodge them by sitting elsewhere.
 */
internal fun checkSource(path: String, text: String): List<Violation> {
    val parsed = parse(path, text)
    val violations = mutableListOf<Violation>()
    val feature = parsed.feature
    val layer = parsed.layer
    if (feature != null) {
        parsed.imports.forEach { (line, target) ->
            val targetFeature = featureOfImport(target)
            if (isDataPackage(target) && feature != "app" && layer != "data") {
                violations += Violation(
                    path, line, 1,
                    "只有 app 包、MainActivity 和各 data/ 包可以引用 data/ 包\n" +
                        "  改法：把需要的数据作为参数传入，操作改为回调，由 app 层连接到 data",
                )
            }
            if (targetFeature == "app" && feature != "app") {
                violations += Violation(
                    path, line, 2,
                    "app 在最上层，app 以外的代码不能引用 app 包\n" +
                        "  改法：把被引用的类型移到所属功能包或 common，由 app 层引用它",
                )
            }
            if (feature == "common" && targetFeature != null && targetFeature != "common") {
                violations += Violation(
                    path, line, 3,
                    "common 在最下层，不能引用功能包\n" +
                        "  改法：把只属于某个功能的代码移到那个功能包",
                )
            }
            if (feature != "app" && feature != "common" &&
                targetFeature != null && targetFeature != "app" && targetFeature != "common" &&
                targetFeature != feature &&
                targetFeature !in (ALLOWED_EDGES[feature] ?: emptySet())
            ) {
                violations += Violation(
                    path, line, 4,
                    "$feature 不能依赖 $targetFeature：功能包之间只允许 " +
                        "doc/ARCHITECTURE.md 约束 4 表中的方向\n" +
                        "  改法：调整依赖方向；确需这一条边时，先在 doc/ARCHITECTURE.md 的依赖边表中加入并说明理由，再引用",
                )
            }
        }
    }
    val wrapsText = feature == "common" && parsed.name == "TextWrapping.kt"
    val prefsAllowed = layer == "data" || (feature == "app" && parsed.name == "PrototypeViewModel.kt")
    parsed.lines.forEachIndexed { index, line ->
        val lineNo = index + 1
        if (!wrapsText && "androidx.compose.ui.res.stringResource" in line) {
            violations += Violation(
                path, lineNo, 5,
                "文字只经项目的取词函数，不能直接使用 Compose 的 stringResource\n" +
                    "  改法：改为 import dev.zerotermux.common.stringResource",
            )
        }
        if (!wrapsText && "androidx.compose.ui.res.pluralStringResource" in line) {
            violations += Violation(
                path, lineNo, 5,
                "复数只经项目的取词函数，不能直接使用 Compose 的 pluralStringResource\n" +
                    "  改法：改为 import dev.zerotermux.common.pluralStringResource",
            )
        }
        if (!prefsAllowed && "SharedPreferences" in line) {
            violations += Violation(
                path, lineNo, 6,
                "SharedPreferences 只能由 data/ 包和 PrototypeViewModel 使用\n" +
                    "  改法：把读写移到该功能的 data/ 包，由 PrototypeViewModel 创建",
            )
        }
        if ("ProcessHandle" in line || ".toHandle(" in line) {
            violations += Violation(
                path, lineNo, 7,
                "JDK 的进程查询 API 不在 Android SDK 中，Kotlin 能编译只是因为本机 JDK 提供了它，" +
                    "API 26–33 的设备上第一次调用就会 NoClassDefFoundError\n" +
                    "  改法：进程树清理走进程表加 kill 命令，参考 plugins/data/PluginScriptRunner.kt",
            )
        }
    }
    return violations
}

/** Checks every .kt file under [sourcesDir]; paths are shown relative to [displayRoot]. */
internal fun checkDirectory(sourcesDir: File, displayRoot: File): List<Violation> =
    sourcesDir.walkTopDown()
        .filter { it.isFile && it.extension == "kt" }
        .sortedBy { it.path }
        .flatMap { file ->
            val path = displayRoot.toPath().relativize(file.toPath()).toString().replace('\\', '/')
            checkSource(path, file.readText())
        }
        .toList()

private fun parse(path: String, text: String): ParsedSource {
    val code = codeOnly(text)
    val lines = code.split('\n')
    val pkg = PACKAGE_DECL.find(code)?.groupValues?.get(1) ?: ""
    val imports = mutableListOf<Pair<Int, String>>()
    lines.forEachIndexed { index, line ->
        IMPORT_DECL.find(line)?.let { imports += (index + 1) to it.groupValues[1].trimEnd('.') }
    }
    return ParsedSource(
        feature = featureOf(pkg),
        layer = layerOf(pkg),
        name = path.substringAfterLast('/'),
        lines = lines,
        imports = imports,
    )
}

/** The feature a package belongs to: "app" covers dev.zerotermux and dev.zerotermux.app.*. */
private fun featureOf(pkg: String): String? = when {
    pkg == ROOT_PACKAGE -> "app"
    pkg.startsWith("$ROOT_PACKAGE.") -> pkg.removePrefix("$ROOT_PACKAGE.").substringBefore('.')
    else -> null
}

private fun layerOf(pkg: String): String {
    if (pkg == ROOT_PACKAGE) return "root"
    val rest = pkg.removePrefix("$ROOT_PACKAGE.")
    if (rest == pkg) return "root"
    val second = rest.split(".").getOrNull(1)
    return if (second == "data" || second == "ui") second else "root"
}

/**
 * The feature an imported dev.zerotermux path points into. `dev.zerotermux` itself and
 * `dev.zerotermux.app.*` resolve to "app" (MainActivity is the entry tier), "common" to
 * "common", R and BuildConfig to null, and anything else to its first segment — an unknown
 * feature name included, so new packages must be added to the table before use.
 */
private fun featureOfImport(importPath: String): String? {
    val segs = importPath.removePrefix("$ROOT_PACKAGE.").split(".")
    return when (segs[0]) {
        "R", "BuildConfig" -> null
        "app", "common" -> segs[0]
        "MainActivity" -> "app"
        else -> segs[0]
    }
}

/** Whether an imported path names a `data/` package, e.g. dev.zerotermux.ssh.data.SshKeyStore. */
private fun isDataPackage(importPath: String): Boolean {
    val segs = importPath.removePrefix("$ROOT_PACKAGE.").split(".")
    return segs.size >= 2 && segs[1] == "data"
}

private const val CODE = 0
private const val LINE_COMMENT = 1
private const val BLOCK_COMMENT = 2
private const val STRING = 3
private const val CHAR = 4
private const val TRIPLE_STRING = 5

/**
 * Blanks comments and the contents of string, char and raw-string literals to spaces,
 * keeping newlines so line numbers still match the source. Kotlin block comments nest.
 */
private fun codeOnly(text: String): String {
    val out = StringBuilder(text.length)
    var i = 0
    var state = CODE
    var blockDepth = 0
    fun blank(c: Char) = out.append(if (c == '\n') '\n' else ' ')
    while (i < text.length) {
        when (state) {
            CODE -> when {
                text.startsWith("//", i) -> {
                    state = LINE_COMMENT
                    i += 2
                }
                text.startsWith("/*", i) -> {
                    state = BLOCK_COMMENT
                    blockDepth = 1
                    i += 2
                }
                text.startsWith("\"\"\"", i) -> {
                    state = TRIPLE_STRING
                    i += 3
                }
                text[i] == '"' -> {
                    state = STRING
                    i++
                }
                text[i] == '\'' -> {
                    state = CHAR
                    i++
                }
                else -> {
                    out.append(text[i])
                    i++
                }
            }
            LINE_COMMENT -> {
                if (text[i] == '\n') {
                    state = CODE
                    out.append('\n')
                } else {
                    out.append(' ')
                }
                i++
            }
            BLOCK_COMMENT -> when {
                text.startsWith("/*", i) -> {
                    blockDepth++
                    i += 2
                }
                text.startsWith("*/", i) -> {
                    blockDepth--
                    i += 2
                    if (blockDepth == 0) state = CODE
                }
                else -> {
                    blank(text[i])
                    i++
                }
            }
            STRING -> when {
                text[i] == '\\' -> {
                    out.append(' ')
                    i++
                    if (i < text.length) {
                        blank(text[i])
                        i++
                    }
                }
                text[i] == '"' -> {
                    state = CODE
                    out.append('"')
                    i++
                }
                else -> {
                    blank(text[i])
                    i++
                }
            }
            CHAR -> when {
                text[i] == '\\' -> {
                    out.append(' ')
                    i++
                    if (i < text.length) {
                        blank(text[i])
                        i++
                    }
                }
                text[i] == '\'' -> {
                    state = CODE
                    out.append('\'')
                    i++
                }
                else -> {
                    blank(text[i])
                    i++
                }
            }
            TRIPLE_STRING -> {
                if (text.startsWith("\"\"\"", i)) {
                    state = CODE
                    i += 3
                } else {
                    blank(text[i])
                    i++
                }
            }
        }
    }
    return out.toString()
}

fun main(args: Array<String>) {
    if (args.size != 1) {
        System.err.println("checkArchitecture: usage: ArchitectureCheckKt <repository root>")
        exitProcess(2)
    }
    val root = File(args[0])
    val sourcesDir = File(root, "app/src/main/java")
    if (!sourcesDir.isDirectory) {
        System.err.println("checkArchitecture: ${sourcesDir.path} is not a directory")
        exitProcess(2)
    }
    val violations = checkDirectory(sourcesDir, root)
    if (violations.isEmpty()) {
        println("checkArchitecture: all rules passed")
        return
    }
    violations.forEach(::println)
    println("checkArchitecture: ${violations.size} violations of the constraints in doc/ARCHITECTURE.md")
    exitProcess(1)
}
