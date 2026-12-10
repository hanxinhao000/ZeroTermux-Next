package dev.zerotermux.plugins

import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.OsReleaseInfo
import dev.zerotermux.environment.PackageManager
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.plugins.scriptRunsAsRoot

/**
 * The os-release word a [Distribution] bucket stands for, for example plugins whose
 * catalog `worksIn` lists buckets: `termux` for the native environment, each bucket's own
 * `ID`, and null for [Distribution.Other], which names no single os.
 */
internal val Distribution.pluginOsWord: String?
    get() = when (this) {
        Distribution.Termux -> "termux"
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
        Distribution.Other -> null
    }

/**
 * The package-manager keys a manifest may name in `requires.commands[].packages`, taken from
 * the one distribution-to-manager table so plugin declarations and installs never disagree.
 */
internal val PACKAGE_MANAGER_KEYS: Set<String> =
    PackageManager.entries.mapTo(linkedSetOf(), PackageManager::manifestKey)

/**
 * Whether [words] — the manifest's `environments` list — covers [environment]. A word matches
 * the guest's os-release `ID` or any `ID_LIKE` word, or is the literal `termux` for the
 * native environment. An environment whose os-release could not be read matches nothing but
 * a manifest that omits `environments` (the caller checks that null case).
 */
internal fun environmentsMatch(words: Set<String>, environment: LinuxEnvironment): Boolean {
    val os = environment.osRelease ?: OsReleaseInfo.EMPTY
    if (os.id in words) return true
    return os.idLike.any { it in words }
}

/**
 * The single place deciding whether [manifest]'s script contributions appear in
 * [environment]: `environments` matches the os-release identity, `requires.root` needs the
 * given [root] (whether scripts run as uid 0 there), and every `requires.commands` entry
 * must name the environment's package manager — the package names themselves only matter
 * when something actually checks or installs them.
 */
internal fun PluginManifest.scriptsApplyTo(environment: LinuxEnvironment, root: Boolean): Boolean {
    val environments = environments
    if (environments != null && !environmentsMatch(environments, environment)) return false
    if (requires.root && !root) return false
    if (requires.commands.isEmpty()) return true
    val key = PackageManager.of(environment.distribution)?.manifestKey ?: return false
    return requires.commands.all { key in it.packages }
}

/**
 * One `requires.commands` entry resolved against an environment: the package its package
 * manager would install for the command, and the install command line. Null parts mean the
 * environment's package manager is not among the entry's keys — the contribution does not
 * appear there anyway ([PluginManifest.scriptsApplyTo] already answers false).
 */
internal data class RequiredCommandPlan(
    /** The command `command -v` checks for. */
    val name: String,
    /** The package providing it on the environment's package manager. */
    val packageName: String?,
    /** `pm.install` plus the package name — the command line an install session runs. */
    val installCommand: String?,
)

/**
 * The install plan for every declared command in [environment], in declaration order —
 * what the run flow shows the user before installing missing commands: which commands were
 * absent (`name`), which packages cover them (`packageName`) and the exact command to run
 * (`installCommand`). Empty when the manifest declares no commands.
 */
internal fun PluginManifest.requirementPlan(environment: LinuxEnvironment): List<RequiredCommandPlan> {
    val manager = PackageManager.of(environment.distribution)
    return requires.commands.map { command ->
        val pkg = manager?.let { command.packages[it.manifestKey] }
        RequiredCommandPlan(
            name = command.name,
            packageName = pkg,
            installCommand = if (manager != null && pkg != null) "${manager.install} $pkg" else null,
        )
    }
}

/**
 * Whether [environment]'s script contributions may run for this manifest, with [profile]
 * resolving PRoot's fake root — the single check every script-contribution caller shares:
 * environment listing, task planning and the runtime's own gate all ask here.
 */
internal fun PluginManifest.scriptsApplyTo(
    environment: LinuxEnvironment,
    profile: RuntimeProfile?,
): Boolean = scriptsApplyTo(environment, scriptRunsAsRoot(environment.runtime, profile))
