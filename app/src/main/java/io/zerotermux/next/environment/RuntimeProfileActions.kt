package io.zerotermux.next.environment

/** What the profile screens can do to saved profiles. The app layer connects them to the store. */
internal class RuntimeProfileActions(
    val save: (RuntimeProfile) -> Unit,
    /** Deletes a profile; environments that used it go back to their runtime's default. */
    val delete: (String) -> Unit,
    val newId: () -> String,
)

/** How many environments use each profile, counting environments without one toward their default. */
internal fun profileUsage(environments: List<LinuxEnvironment>): Map<String, Int> =
    environments.filter { it.runtime.rootfs }
        .groupingBy { it.profileId ?: defaultProfileId(it.runtime) }
        .eachCount()
