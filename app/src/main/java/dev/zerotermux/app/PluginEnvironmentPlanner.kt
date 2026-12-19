package dev.zerotermux.app

import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.ROOTFS_RUNTIMES
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.data.normalizedName
import dev.zerotermux.environment.profileFor
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.PluginChange
import dev.zerotermux.plugins.PluginEnvironmentChange
import dev.zerotermux.plugins.PluginEnvironmentPlan
import dev.zerotermux.plugins.PluginEnvironmentPlanResult
import dev.zerotermux.plugins.PluginNewProfile
import dev.zerotermux.plugins.PluginShellChange
import dev.zerotermux.plugins.data.environmentChangeRefusal

/**
 * Checks an `environment` response against the plugin's standing and the environment's
 * current state, and turns it into the lines the person confirms. The login shell is passed
 * in because reading it is a suspending call: [currentShell] and [availableShells] matter
 * only when the response asks for one.
 */
internal fun planPluginEnvironmentChange(
    plugin: InstalledPlugin,
    pluginName: String,
    environment: LinuxEnvironment,
    change: PluginEnvironmentChange,
    profiles: List<RuntimeProfile>,
    newProfileId: () -> String,
    currentShell: String?,
    availableShells: List<String>?,
): PluginEnvironmentPlanResult {
    environmentChangeRefusal(plugin, environment)?.let { return PluginEnvironmentPlanResult.Invalid(it) }

    val name = change.name?.let { requested ->
        val after = normalizedName(requested)
        PluginChange(environment.customName, after).takeIf { it.before != it.after }
    }

    var profile: PluginChange<RuntimeProfile>? = null
    var createsProfile = false
    var newProfileSettings = 0
    if (change.profile != null || change.newProfile != null) {
        if (environment.runtime !in ROOTFS_RUNTIMES) {
            return PluginEnvironmentPlanResult.Invalid("runtime ${environment.runtime} has no configurations")
        }
        val before = profiles.profileFor(environment)
            ?: return PluginEnvironmentPlanResult.Invalid("environment has no current configuration")
        val after = if (change.newProfile != null) {
            createsProfile = true
            newProfileSettings = change.newProfile.settingCount()
            change.newProfile.toProfile(newProfileId(), environment.runtime, pluginName)
        } else {
            profiles.firstOrNull { it.id == change.profile && it.runtime == environment.runtime }
                ?: return PluginEnvironmentPlanResult.Invalid(
                    "no configuration '${change.profile}' for runtime ${environment.runtime}",
                )
        }
        if (createsProfile || after.id != before.id) profile = PluginChange(before, after)
    }

    var loginShell: PluginShellChange? = null
    if (change.loginShell != null) {
        if (availableShells == null) {
            return PluginEnvironmentPlanResult.Invalid("runtime offers no login shell choice")
        }
        if (change.loginShell !in availableShells) {
            return PluginEnvironmentPlanResult.Invalid("login shell '${change.loginShell}' is not offered")
        }
        if (change.loginShell != currentShell) loginShell = PluginShellChange(currentShell, change.loginShell)
    }

    return PluginEnvironmentPlanResult.Ready(
        PluginEnvironmentPlan(environment, name, profile, createsProfile, newProfileSettings, loginShell),
    )
}

private fun PluginNewProfile.settingCount(): Int = listOfNotNull(
    sharedStorage, binds, dns, fakeRoot, isolate, memoryLimitMb, cpuLimitPercent, hostname, readOnlyRoot,
).size

/** The writes a confirmed plan makes; the app backs them with the environment backend and profile store. */
internal interface PluginEnvironmentWriter {
    fun rename(id: Long, name: String)
    fun clearName(id: Long)

    /** False when the profile store cannot take the new profile. */
    fun saveProfile(profile: RuntimeProfile): Boolean
    fun setProfile(id: Long, profileId: String)
    suspend fun setLoginShell(id: Long, shell: String): Boolean
}

/**
 * Writes a confirmed [plan]: the name, then the configuration (saved first when new), then
 * the login shell. False when a part could not be stored; parts written before it stay.
 */
internal suspend fun writePluginEnvironmentPlan(plan: PluginEnvironmentPlan, writer: PluginEnvironmentWriter): Boolean {
    val id = plan.environment.id
    plan.name?.let { name ->
        if (name.after == null) writer.clearName(id) else writer.rename(id, name.after)
    }
    plan.profile?.let { profile ->
        if (plan.createsProfile && !writer.saveProfile(profile.after)) return false
        writer.setProfile(id, profile.after.id)
    }
    plan.loginShell?.let { shell -> if (!writer.setLoginShell(id, shell.after)) return false }
    return true
}
