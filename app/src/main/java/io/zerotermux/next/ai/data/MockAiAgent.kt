package io.zerotermux.next.ai.data

import io.zerotermux.next.R
import io.zerotermux.next.ai.AgentReply
import io.zerotermux.next.ai.AgentStep
import io.zerotermux.next.ai.AgentTurn
import io.zerotermux.next.environment.Distribution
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
                        Planned(AgentStep("command -v $target", R.string.ai_step_check_installed, listOf(target)), essential = false),
                        Planned(
                            AgentStep(
                                packages.refresh, R.string.ai_step_refresh,
                                output = listOf("Hit:1 http://deb.debian.org/debian trixie InRelease", "Reading package lists... Done"),
                            ),
                            essential = false,
                        ),
                        Planned(
                            AgentStep(
                                "${packages.install} $target", R.string.ai_step_install, listOf(target),
                                output = listOf("Reading package lists... Done", "Unpacking $target ($version) ...", "Setting up $target ($version) ..."),
                            ),
                            essential = true,
                            skipped = AgentReply.Finished(R.string.ai_done_install_skipped, listOf(target)),
                        ),
                        Planned(
                            AgentStep("$target --version", R.string.ai_step_verify, listOf(target), listOf("$target version $version")),
                            essential = true,
                            skipped = AgentReply.Finished(R.string.ai_done_install_unverified, listOf(target)),
                        ),
                    ),
                    done = AgentReply.Finished(R.string.ai_done_install, listOf(target, version)),
                )
            }
            has("更新", "升级", "update", "upgrade") -> Script(
                listOf(
                    Planned(
                        AgentStep(
                            packages.refresh, R.string.ai_step_refresh,
                            output = listOf("Hit:1 http://deb.debian.org/debian trixie InRelease", "12 packages can be upgraded."),
                        ),
                        essential = false,
                    ),
                    Planned(
                        AgentStep(
                            packages.upgrade, R.string.ai_step_upgrade,
                            output = listOf("12 upgraded, 0 newly installed, 0 to remove.", "Setting up libssl3 (3.3.2-1) ..."),
                        ),
                        essential = true,
                        skipped = AgentReply.Finished(R.string.ai_done_upgrade_skipped),
                    ),
                ),
                done = AgentReply.Finished(R.string.ai_done_upgrade),
            )
            has("磁盘", "空间", "disk", "storage") -> Script(
                listOf(
                    Planned(
                        AgentStep(
                            "df -h /", R.string.ai_step_disk,
                            output = listOf("Filesystem      Size  Used Avail Use% Mounted on", "/dev/vda1        32G   13G   18G  41% /"),
                        ),
                        essential = true,
                        skipped = AgentReply.Finished(R.string.ai_done_check_skipped),
                    ),
                    Planned(
                        AgentStep(
                            "du -h -d 1 .", R.string.ai_step_largest,
                            output = listOf("2.1G    ./projects", "640M    ./.cache", "180M    ./downloads", "2.9G    ."),
                        ),
                        essential = true,
                        skipped = AgentReply.Finished(R.string.ai_done_check_skipped),
                    ),
                ),
                done = AgentReply.Finished(R.string.ai_done_disk),
            )
            has("内存", "memory", "ram") -> Script(
                listOf(
                    Planned(
                        AgentStep(
                            "free -h", R.string.ai_step_memory,
                            output = listOf("               total        used        free", "Mem:           3.8Gi       1.2Gi       2.1Gi"),
                        ),
                        essential = true,
                        skipped = AgentReply.Finished(R.string.ai_done_check_skipped),
                    ),
                ),
                done = AgentReply.Finished(R.string.ai_done_memory),
            )
            else -> Script(emptyList(), AgentReply.Finished(R.string.ai_done_unknown))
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
        }
    }
}
