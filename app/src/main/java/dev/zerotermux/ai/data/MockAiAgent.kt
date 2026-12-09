package dev.zerotermux.ai.data

import dev.zerotermux.R
import dev.zerotermux.ai.AgentReply
import dev.zerotermux.ai.AgentStep
import dev.zerotermux.ai.AgentText
import dev.zerotermux.ai.AgentTurn
import dev.zerotermux.environment.Distribution
import kotlinx.coroutines.delay

/**
 * Stands in for the AI until requests are sent for real. Like the real agent it is asked for the
 * next step with everything that happened so far, and follows a script for a few common tasks in
 * Chinese and English: installing a package, updating packages, checking disk space and memory.
 * When a step the task depends on was skipped, it says the task was not done instead of going on.
 */
internal object MockAiAgent {
    private const val THINKING_MS = 900L

    /** [distribution] is null for SSH hosts, whose system is not known yet; apt is the common case there. */
    suspend fun next(task: String, history: List<AgentTurn>, distribution: Distribution?): AgentReply {
        delay(THINKING_MS)
        val script = script(task.lowercase(), PackageManager.of(distribution))
        val skipped = history.zip(script.steps).firstOrNull { (turn, planned) -> !turn.ran && planned.essential }
        if (skipped != null) return skipped.second.skipped ?: script.done
        return script.steps.getOrNull(history.size)?.let { AgentReply.Run(it.step) } ?: script.done
    }

    private fun res(id: Int, vararg args: String) = AgentText.Res(id, args.toList())
    private fun done(id: Int, vararg args: String) = AgentReply.Finished(res(id, *args))

    private class Planned(
        val step: AgentStep,
        val essential: Boolean,
        /** The ending to report when the person skips this step; every essential step needs one. */
        val skipped: AgentReply.Finished? = null,
    )

    private class Script(val steps: List<Planned>, val done: AgentReply.Finished)

    private fun script(task: String, packages: PackageManager): Script {
        fun has(vararg words: String) = words.any { it in task }
        val target = Regex("""(?:安装|install)\s*([a-z0-9][a-z0-9.+_-]*)""").find(task)?.groupValues?.get(1)
        return when {
            target != null -> {
                val version = if (target == "git") "2.47.1" else "1.0.0"
                Script(
                    listOf(
                        Planned(AgentStep("command -v $target", res(R.string.ai_step_check_installed, target)), essential = false),
                        Planned(
                            AgentStep(
                                packages.refresh, res(R.string.ai_step_refresh),
                                output = listOf("Hit:1 http://deb.debian.org/debian trixie InRelease", "Reading package lists... Done"),
                            ),
                            essential = false,
                        ),
                        Planned(
                            AgentStep(
                                "${packages.install} $target", res(R.string.ai_step_install, target),
                                output = listOf("Reading package lists... Done", "Unpacking $target ($version) ...", "Setting up $target ($version) ..."),
                            ),
                            essential = true,
                            skipped = done(R.string.ai_done_install_skipped, target),
                        ),
                        Planned(
                            AgentStep("$target --version", res(R.string.ai_step_verify, target), listOf("$target version $version")),
                            essential = true,
                            skipped = done(R.string.ai_done_install_unverified, target),
                        ),
                    ),
                    done = done(R.string.ai_done_install, target, version),
                )
            }
            has("更新", "升级", "update", "upgrade") -> Script(
                listOf(
                    Planned(
                        AgentStep(
                            packages.refresh, res(R.string.ai_step_refresh),
                            output = listOf("Hit:1 http://deb.debian.org/debian trixie InRelease", "12 packages can be upgraded."),
                        ),
                        essential = false,
                    ),
                    Planned(
                        AgentStep(
                            packages.upgrade, res(R.string.ai_step_upgrade),
                            output = listOf("12 upgraded, 0 newly installed, 0 to remove.", "Setting up libssl3 (3.3.2-1) ..."),
                        ),
                        essential = true,
                        skipped = done(R.string.ai_done_upgrade_skipped),
                    ),
                ),
                done = done(R.string.ai_done_upgrade),
            )
            has("磁盘", "空间", "disk", "storage") -> Script(
                listOf(
                    Planned(
                        AgentStep(
                            "df -h /", res(R.string.ai_step_disk),
                            output = listOf("Filesystem      Size  Used Avail Use% Mounted on", "/dev/vda1        32G   13G   18G  41% /"),
                        ),
                        essential = true,
                        skipped = done(R.string.ai_done_check_skipped),
                    ),
                    Planned(
                        AgentStep(
                            "du -h -d 1 .", res(R.string.ai_step_largest),
                            output = listOf("2.1G    ./projects", "640M    ./.cache", "180M    ./downloads", "2.9G    ."),
                        ),
                        essential = true,
                        skipped = done(R.string.ai_done_check_skipped),
                    ),
                ),
                done = done(R.string.ai_done_disk),
            )
            has("内存", "memory", "ram") -> Script(
                listOf(
                    Planned(
                        AgentStep(
                            "free -h", res(R.string.ai_step_memory),
                            output = listOf("               total        used        free", "Mem:           3.8Gi       1.2Gi       2.1Gi"),
                        ),
                        essential = true,
                        skipped = done(R.string.ai_done_check_skipped),
                    ),
                ),
                done = done(R.string.ai_done_memory),
            )
            else -> Script(emptyList(), done(R.string.ai_done_unknown))
        }
    }
}

/** The package manager the scripted commands use, from the environment's distribution. */
private enum class PackageManager(val refresh: String, val install: String, val upgrade: String) {
    Apt("sudo apt update", "sudo apt install -y", "sudo apt upgrade -y"),
    Apk("apk update", "apk add", "apk upgrade"),
    Pkg("pkg update", "pkg install -y", "pkg upgrade -y"),
    ;

    companion object {
        fun of(distribution: Distribution?): PackageManager = when (distribution) {
            Distribution.Alpine -> Apk
            Distribution.Termux -> Pkg
            // apt covers Debian-likes and the generic bucket the catalog's other distros land in.
            Distribution.Debian, Distribution.Ubuntu, Distribution.Other, null -> Apt
            Distribution.Kali, Distribution.Arch, Distribution.Fedora, Distribution.Rocky, Distribution.OpenSuse, Distribution.OpenEuler, Distribution.Void -> Apt
        }
    }
}
