package io.zerotermux.next.ai.data

import io.zerotermux.next.R
import io.zerotermux.next.ai.AgentReply
import io.zerotermux.next.ai.AgentStep
import io.zerotermux.next.ai.PackageManager
import kotlinx.coroutines.delay

/**
 * Stands in for the AI until requests are sent for real. It is asked for the next step after each
 * command, as the real agent will be, and follows a script for a few common tasks in Chinese and
 * English: installing a package, updating packages, checking disk space and checking memory.
 */
internal object MockAiAgent {
    private const val THINKING_MS = 900L

    suspend fun next(task: String, completed: Int, packages: PackageManager): AgentReply {
        delay(THINKING_MS)
        val (steps, finished) = script(task.lowercase(), packages)
        return steps.getOrNull(completed)?.let { AgentReply.Run(it) } ?: finished
    }

    private fun script(task: String, packages: PackageManager): Pair<List<AgentStep>, AgentReply.Finished> {
        fun has(vararg words: String) = words.any { it in task }
        val target = Regex("""(?:安装|install)\s*([a-z0-9][a-z0-9.+_-]*)""").find(task)?.groupValues?.get(1)
        return when {
            target != null -> {
                val version = if (target == "git") "2.47.1" else "1.0.0"
                listOf(
                    AgentStep("command -v $target", readOnly = true, R.string.ai_step_check_installed, listOf(target)),
                    AgentStep(
                        packages.refresh, readOnly = false, R.string.ai_step_refresh,
                        output = listOf("Hit:1 http://deb.debian.org/debian trixie InRelease", "Reading package lists... Done"),
                    ),
                    AgentStep(
                        "${packages.install} $target", readOnly = false, R.string.ai_step_install, listOf(target),
                        output = listOf("Reading package lists... Done", "Unpacking $target ($version) ...", "Setting up $target ($version) ..."),
                    ),
                    AgentStep("$target --version", readOnly = true, R.string.ai_step_verify, listOf(target), listOf("$target version $version")),
                ) to AgentReply.Finished(R.string.ai_done_install, listOf(target, version))
            }
            has("更新", "升级", "update", "upgrade") -> listOf(
                AgentStep(
                    packages.refresh, readOnly = false, R.string.ai_step_refresh,
                    output = listOf("Hit:1 http://deb.debian.org/debian trixie InRelease", "12 packages can be upgraded."),
                ),
                AgentStep(
                    packages.upgrade, readOnly = false, R.string.ai_step_upgrade,
                    output = listOf("12 upgraded, 0 newly installed, 0 to remove.", "Setting up libssl3 (3.3.2-1) ..."),
                ),
            ) to AgentReply.Finished(R.string.ai_done_upgrade)
            has("磁盘", "空间", "disk", "storage") -> listOf(
                AgentStep(
                    "df -h /", readOnly = true, R.string.ai_step_disk,
                    output = listOf("Filesystem      Size  Used Avail Use% Mounted on", "/dev/vda1        32G   13G   18G  41% /"),
                ),
                AgentStep(
                    "du -sh ~/* | sort -h | tail -n 3", readOnly = true, R.string.ai_step_largest,
                    output = listOf("180M    /home/dev/downloads", "640M    /home/dev/.cache", "2.1G    /home/dev/projects"),
                ),
            ) to AgentReply.Finished(R.string.ai_done_disk)
            has("内存", "memory", "ram") -> listOf(
                AgentStep(
                    "free -h", readOnly = true, R.string.ai_step_memory,
                    output = listOf("               total        used        free", "Mem:           3.8Gi       1.2Gi       2.1Gi"),
                ),
            ) to AgentReply.Finished(R.string.ai_done_memory)
            else -> emptyList<AgentStep>() to AgentReply.Finished(R.string.ai_done_unknown)
        }
    }
}
