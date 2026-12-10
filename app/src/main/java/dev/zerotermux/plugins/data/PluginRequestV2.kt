package dev.zerotermux.plugins.data

import java.util.Locale
import org.json.JSONObject
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.plugins.PluginKind

/**
 * Builds the protocol-2 request a plugin script receives (doc/plugins.md, Script protocol):
 * one JSON object on standard input plus the `ZT_*` environment variables that let POSIX sh
 * scripts read it without a JSON parser.
 *
 * TEMPORARY: the request's field content — the `environment` block especially — is owned by
 * the manifest task, which replaces [environmentOf] and [encode] with its own implementation
 * once the environment records carry os-release data. Everything here follows spec §3 so the
 * swap is a drop-in.
 */
internal object PluginRequestV2 {

    /** The `os` block: the environment's os-release ID, ID_LIKE words and VERSION_ID. */
    data class OsInfo(val id: String, val idLike: List<String>, val versionId: String?)

    /** The `environment` block; null in the request means "not tied to an environment". */
    data class Environment(
        val id: Long,
        val os: OsInfo,
        /** `proot`, `chroot`, `chroot-ng`, `termux` or `plugin`. */
        val runtime: String,
        /** Whether scripts run as uid 0 (PRoot fake root, chroot real root). */
        val root: Boolean,
    )

    /** The encoded request: [json] goes to standard input, [envPairs] into the launch spec. */
    data class Encoded(val json: String, val envPairs: List<String>)

    /**
     * The interface language tag sent as `locale` (a BCP 47 tag like `zh-CN`). The plugins
     * package cannot see the settings package, so the app layer installs the resolver once;
     * the default follows the device locale until then.
     */
    var locale: () -> String = { Locale.getDefault().toLanguageTag() }

    /** The request JSON and the `ZT_*` variable pairs for one call. */
    fun encode(
        kind: PluginKind,
        locale: String,
        environment: Environment?,
        values: Map<String, Any?>,
    ): Encoded {
        val valuesJson = JSONObject()
        for ((key, value) in values) {
            valuesJson.put(key, JSONObject.wrap(value))
        }
        val json = JSONObject()
            .put("protocol", PluginScriptProtocol.PROTOCOL_VERSION)
            .put("kind", kind.wireName)
            .put("locale", locale)
            .put("environment", environment?.let(::environmentJson) ?: JSONObject.NULL)
            .put("values", valuesJson)
            .toString()
        return Encoded(json, envPairs(kind, locale, environment, values))
    }

    private fun environmentJson(environment: Environment): JSONObject {
        val os = JSONObject()
            .put("id", environment.os.id)
            .put("idLike", org.json.JSONArray(environment.os.idLike))
        environment.os.versionId?.let { os.put("versionId", it) }
        return JSONObject()
            .put("id", environment.id)
            .put("os", os)
            .put("runtime", environment.runtime)
            .put("root", environment.root)
    }

    /**
     * The `ZT_*` pairs, in spec order. `values` contributes `ZT_VALUE_<key>` for each
     * top-level string, number or boolean whose key is plain `[A-Za-z0-9_]`; objects,
     * arrays and nulls stay JSON-only. A null [environment] still sets the variables,
     * empty, so scripts can rely on their presence.
     */
    private fun envPairs(
        kind: PluginKind,
        locale: String,
        environment: Environment?,
        values: Map<String, Any?>,
    ): List<String> {
        val pairs = mutableListOf(
            "ZT_PROTOCOL=${PluginScriptProtocol.PROTOCOL_VERSION}",
            "ZT_KIND=${kind.wireName}",
            "ZT_LOCALE=$locale",
            "ZT_ENV_ID=${environment?.id ?: ""}",
            "ZT_OS_ID=${environment?.os?.id ?: ""}",
            "ZT_OS_ID_LIKE=${environment?.os?.idLike?.joinToString(" ").orEmpty()}",
            "ZT_OS_VERSION_ID=${environment?.os?.versionId.orEmpty()}",
            "ZT_RUNTIME=${environment?.runtime.orEmpty()}",
            "ZT_ROOT=${if (environment?.root == true) "1" else "0"}",
        )
        for ((key, value) in values) {
            if (!VALUE_KEY.matches(key)) continue
            val text = when (value) {
                is String -> value
                is Number -> value.toString()
                is Boolean -> value.toString()
                else -> continue
            }
            pairs += "ZT_VALUE_$key=$text"
        }
        return pairs
    }

    /**
     * TEMPORARY derivation of the request's `environment` block from what the app knows
     * today. The manifest task replaces this once environment records carry the os-release
     * fields (spec §1): [OsInfo.idLike] and [OsInfo.versionId] are best-effort guesses here.
     */
    fun environmentOf(environment: LinuxEnvironment, profile: RuntimeProfile?): Environment =
        Environment(
            id = environment.id,
            os = osOf(environment),
            runtime = runtimeName(environment.runtime),
            root = when (environment.runtime) {
                // PRoot fakes root only when the profile asks for it; chroot is real root.
                RuntimeKind.PRoot -> profile?.fakeRoot ?: true
                RuntimeKind.Plugin, RuntimeKind.Chroot -> true
                RuntimeKind.ChrootNg, RuntimeKind.Termux, RuntimeKind.Avf -> false
            },
        )

    private fun osOf(environment: LinuxEnvironment): OsInfo {
        if (environment.runtime == RuntimeKind.Termux ||
            environment.distribution == Distribution.Termux
        ) {
            return OsInfo("termux", emptyList(), null)
        }
        // The catalog's distribution id is the closest thing to os-release ID today.
        val catalogId = environment.rootfs?.distribution?.lowercase()?.takeIf { it.isNotBlank() }
        val id = catalogId ?: when (environment.distribution) {
            Distribution.Debian -> "debian"
            Distribution.Ubuntu -> "ubuntu"
            Distribution.Alpine -> "alpine"
            Distribution.Kali -> "kali"
            Distribution.Arch -> "arch"
            Distribution.Fedora -> "fedora"
            Distribution.Rocky -> "rocky"
            Distribution.OpenSuse -> "opensuse"
            Distribution.OpenEuler -> "openeuler"
            Distribution.Void -> "void"
            Distribution.Termux, Distribution.Other -> ""
        }
        return OsInfo(id, OS_ID_LIKE[id].orEmpty(), null)
    }

    private fun runtimeName(runtime: RuntimeKind): String = when (runtime) {
        RuntimeKind.PRoot -> "proot"
        RuntimeKind.ChrootNg -> "chroot-ng"
        RuntimeKind.Chroot -> "chroot"
        RuntimeKind.Termux -> "termux"
        RuntimeKind.Plugin -> "plugin"
        RuntimeKind.Avf -> "avf"
    }

    /**
     * os-release `ID_LIKE` guesses for the distributions the app ships, used only until the
     * environment records carry the real values. Mirrors the well-known upstream values.
     */
    private val OS_ID_LIKE = mapOf(
        "ubuntu" to listOf("debian"),
        "kali" to listOf("debian"),
        "rocky" to listOf("rhel", "centos", "fedora"),
        "almalinux" to listOf("rhel", "centos", "fedora"),
        "openeuler" to listOf("rhel", "centos", "fedora"),
        "archarm" to listOf("arch"),
        "opensuse-leap" to listOf("suse", "opensuse"),
        "opensuse-tumbleweed" to listOf("suse", "opensuse"),
        "opensuse" to listOf("suse", "opensuse"),
    )

    private val VALUE_KEY = Regex("[A-Za-z0-9_]+")
}
