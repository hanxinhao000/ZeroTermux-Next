package dev.zerotermux.report

import org.json.JSONObject

/**
 * What a problem report is allowed to carry (doc/runtime.md, "Problem reports"): the failure
 * kind and the app's own error code, when it happened, the device and app versions, the
 * runtime method and distribution in use, and — for crashes — the sanitized call stack.
 * Terminal content, commands, file names, host addresses, user names, keys and anything the
 * person typed are never part of it; [sanitizeReportText] strips what a stack trace could
 * still pick up.
 */
internal const val PROBLEM_REPORT_FORMAT = "zerotermux-problem-report"
internal const val PROBLEM_REPORT_SCHEMA = 1

/** Where a report came from; serialized lowercase. */
internal enum class ProblemKind { Crash, Start, Install, Ssh, Delete, Export, Sync, Plugin, Data, Shell, Ai }

/** Where one report stands between preview and upload. */
internal enum class SendState { Idle, Sending, Sent, Failed }

internal data class DeviceInfo(
    val manufacturer: String,
    val model: String,
    val android: String,
    val sdk: Int,
)

internal data class AppInfo(
    val versionName: String,
    val versionCode: Long,
    val buildType: String,
)

/** Runtime method, distribution and remote system in use; each part null when unknown. */
internal data class ReportEnvironment(
    val runtime: String? = null,
    val distribution: String? = null,
    val system: String? = null,
)

/**
 * What a start failure adds beyond kind and code: which su step failed (check,
 * ownership or launch) and what su itself showed — the resolved su path, its exit
 * code and the head of its output. [su], [exit] and [output] stay null for failures
 * that never reached a running su. [su] is the app's own resolved path, not user
 * content, so it is sent verbatim while [output] goes through the same sanitizing
 * as a stack trace.
 */
internal data class ReportDetail(
    val step: String,
    val kind: String? = null,
    val su: String?,
    val exit: Int?,
    val output: String?,
    val manager: String? = null,
)

/**
 * The plugin a plugin report is about: its published id and version and the action that
 * failed. These are the same public identifiers the plugin catalog lists; nothing the script
 * printed is included.
 */
internal data class ReportPlugin(
    val id: String,
    val version: String,
    val action: String? = null,
)

/** One report as it is sent; also what the preview page lists field by field. */
internal data class ProblemReport(
    val kind: ProblemKind,
    val code: String,
    val occurredAt: Long,
    val device: DeviceInfo,
    val app: AppInfo,
    val environment: ReportEnvironment? = null,
    val phase: String? = null,
    val stack: String? = null,
    val detail: ReportDetail? = null,
    val plugin: ReportPlugin? = null,
)

/** The open report on the preview page: its content, the JSON that will be posted, and the send state. */
internal data class ProblemReportSession(
    val report: ProblemReport,
    val json: String,
    val state: SendState,
    /** True for the crash report saved at crash time; sending it clears the pending file. */
    val pendingCrash: Boolean = false,
)

internal fun ProblemReport.toJson(): String = JSONObject().apply {
    put("format", PROBLEM_REPORT_FORMAT)
    put("schema", PROBLEM_REPORT_SCHEMA)
    put("kind", kind.name.lowercase())
    put("code", code)
    put("occurredAt", occurredAt)
    put("app", JSONObject().apply {
        put("versionName", app.versionName)
        put("versionCode", app.versionCode)
        put("buildType", app.buildType)
    })
    put("device", JSONObject().apply {
        put("manufacturer", device.manufacturer)
        put("model", device.model)
        put("android", device.android)
        put("sdk", device.sdk)
    })
    environment?.let { env ->
        val obj = JSONObject()
        env.runtime?.let { obj.put("runtime", it) }
        env.distribution?.let { obj.put("distribution", it) }
        env.system?.let { obj.put("system", it) }
        if (obj.length() > 0) put("environment", obj)
    }
    phase?.let { put("phase", it) }
    stack?.let { put("stack", it) }
    detail?.let { d ->
        val obj = JSONObject().put("step", d.step)
        d.kind?.let { obj.put("kind", it) }
        d.su?.let { obj.put("su", it) }
        d.exit?.let { obj.put("exit", it) }
        d.output?.let { obj.put("output", it) }
        d.manager?.let { obj.put("manager", it) }
        put("detail", obj)
    }
    plugin?.let { p ->
        val obj = JSONObject().put("id", p.id).put("version", p.version)
        p.action?.let { obj.put("action", it) }
        put("plugin", obj)
    }
}.toString()

/** Reads back a stored crash report for the preview; null when the file is not a report. */
internal fun parseProblemReport(json: String): ProblemReport? = runCatching {
    val obj = JSONObject(json)
    if (obj.optString("format") != PROBLEM_REPORT_FORMAT) return null
    if (obj.optInt("schema") != PROBLEM_REPORT_SCHEMA) return null
    val kind = ProblemKind.entries.firstOrNull { it.name.equals(obj.optString("kind"), ignoreCase = true) }
        ?: return null
    val code = obj.optString("code").takeIf { it.isNotBlank() && it.length <= 128 } ?: return null
    val occurredAt = obj.optLong("occurredAt").takeIf { it > 0 } ?: return null
    val appObj = obj.optJSONObject("app") ?: return null
    val deviceObj = obj.optJSONObject("device") ?: return null
    ProblemReport(
        kind = kind,
        code = code,
        occurredAt = occurredAt,
        device = DeviceInfo(
            manufacturer = deviceObj.optString("manufacturer"),
            model = deviceObj.optString("model"),
            android = deviceObj.optString("android"),
            sdk = deviceObj.optInt("sdk"),
        ),
        app = AppInfo(
            versionName = appObj.optString("versionName"),
            versionCode = appObj.optLong("versionCode"),
            buildType = appObj.optString("buildType"),
        ),
        environment = obj.optJSONObject("environment")?.let { env ->
            ReportEnvironment(
                runtime = env.optString("runtime").ifEmpty { null },
                distribution = env.optString("distribution").ifEmpty { null },
                system = env.optString("system").ifEmpty { null },
            )
        },
        phase = obj.optString("phase").ifEmpty { null },
        stack = obj.optString("stack").ifEmpty { null },
        detail = obj.optJSONObject("detail")?.let { d ->
            ReportDetail(
                step = d.optString("step"),
                kind = d.optString("kind").ifEmpty { null },
                su = d.optString("su").ifEmpty { null },
                exit = if (d.has("exit") && !d.isNull("exit")) d.optInt("exit") else null,
                output = d.optString("output").ifEmpty { null },
                manager = d.optString("manager").ifEmpty { null },
            )
        },
        plugin = obj.optJSONObject("plugin")?.let { p ->
            ReportPlugin(
                id = p.optString("id"),
                version = p.optString("version"),
                action = p.optString("action").ifEmpty { null },
            )
        },
    )
}.getOrNull()

private const val REDACTED = "<redacted>"
/** URL-safe on purpose: a sensitive value inside a URL must not stop the URL rule matching. */
private const val SENSITIVE_VALUE = "redacted"
private const val PATH_PLACEHOLDER = "<path>"
private const val URL_PLACEHOLDER = "<url>"
private const val TOKEN_PLACEHOLDER = "<token>"
private const val IP_PLACEHOLDER = "<ip>"

/** Values shorter than this are too easy to hit by accident inside ordinary words. */
private const val SENSITIVE_MIN_LENGTH = 3

// Each rule exists because a stack trace can carry it: a path or URL the person touched, a
// credential in a key=value or Bearer pair, an IP address, or a long opaque token. The
// configured sensitive values go first so host addresses and names never survive inside URLs.
private fun sensitivePattern(value: String) =
    Regex("(?<![A-Za-z0-9_.])" + Regex.escape(value) + "(?![A-Za-z0-9_.])")
private val URL_PATTERN = Regex("""https?://[^\s"'<>\)\]]+""")
private val CREDENTIAL_PATTERN = Regex(
    """(?i)\b(password|passwd|pwd|passphrase|secret|token|api[-_]?key|apikey|private[-_]?key|access[-_]?key|authorization|credential|pin)\b(\s*[:=]\s*)(?!(?i)bearer\b)("[^"]*"|'[^']*'|[^\s,;&]+)""",
)
private val BEARER_PATTERN = Regex("""(?i)\bbearer\s+[A-Za-z0-9._~+/=-]+""")
private val POSIX_PATH_PATTERN = Regex(
    """(?<![A-Za-z0-9_.])/(?:data|storage|sdcard|mnt|home|root|etc|usr|var|tmp|proc|sys|dev|apex|system|vendor|product|odm|acct|cache|bugreports)(?:/[^\s"'<>\)\]}]*)?|(?<![A-Za-z0-9_.])/(?:[^\s/"'<>\)\]}]+/)+[^\s/"'<>\)\]}]*""",
)
private val WINDOWS_PATH_PATTERN = Regex(
    """(?<![A-Za-z0-9_])[A-Za-z]:[\\/][^\s"'<>\)\]}]*|\\\\[^\s"'<>\)\]}]+""",
)
private val IP_PATTERN = Regex("""\b\d{1,3}(?:\.\d{1,3}){3}(?::\d{1,5})?\b""")
private val LONG_TOKEN_PATTERN = Regex("""(?<![A-Za-z0-9_])[A-Za-z0-9_-]{40,}(?![A-Za-z0-9_])|\b[0-9a-fA-F]{32,}\b""")

/**
 * Removes what a report must not carry from free text such as a stack trace: the values the
 * person configured ([sensitive]: host addresses, user names, environment names, key names),
 * URLs, credential pairs, absolute paths, IP addresses and long opaque tokens. Code locations
 * (`at dev.zerotermux.foo(Bar.kt:12)`) and exception class names survive untouched.
 */
internal fun sanitizeReportText(text: String, sensitive: List<String>): String {
    var result = text
    sensitive.asSequence()
        .map { it.trim() }
        .filter { it.length >= SENSITIVE_MIN_LENGTH }
        .distinct()
        .sortedByDescending { it.length }
        .forEach { value -> result = result.replace(sensitivePattern(value), SENSITIVE_VALUE) }
    result = result.replace(URL_PATTERN, URL_PLACEHOLDER)
    // Bearer first: inside "Authorization: Bearer x" the credential rule would otherwise
    // consume only the word Bearer and leave the token itself behind.
    result = result.replace(BEARER_PATTERN, "Bearer $REDACTED")
    result = result.replace(CREDENTIAL_PATTERN) { match ->
        match.groupValues[1] + match.groupValues[2] + REDACTED
    }
    result = result.replace(POSIX_PATH_PATTERN, PATH_PLACEHOLDER)
    result = result.replace(WINDOWS_PATH_PATTERN, PATH_PLACEHOLDER)
    result = result.replace(IP_PATTERN, IP_PLACEHOLDER)
    result = result.replace(LONG_TOKEN_PATTERN, TOKEN_PLACEHOLDER)
    return result
}

internal const val STACK_MAX_LINES = 120
internal const val STACK_MAX_CHARS = 48 * 1024

/** Keeps a crash trace useful without letting one runaway stack grow the report. */
internal fun boundStackTrace(stack: String): String {
    val lines = stack.lines()
    var result = if (lines.size > STACK_MAX_LINES) {
        lines.take(STACK_MAX_LINES).joinToString("\n") + "\n…"
    } else {
        stack
    }
    if (result.length > STACK_MAX_CHARS) result = result.take(STACK_MAX_CHARS) + "\n…"
    return result
}
