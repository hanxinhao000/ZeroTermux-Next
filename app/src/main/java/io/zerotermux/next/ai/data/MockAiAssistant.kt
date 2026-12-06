package io.zerotermux.next.ai.data

import io.zerotermux.next.R
import io.zerotermux.next.ai.AiCheck
import io.zerotermux.next.ai.AiConnection
import io.zerotermux.next.ai.AiFormat
import io.zerotermux.next.ai.AiSuggestion
import io.zerotermux.next.ai.PackageManager
import kotlinx.coroutines.delay

/**
 * Stands in for the AI service until requests are sent for real: it recognizes a handful of common
 * requests in Chinese and English and answers with the matching command for the environment's
 * package manager. Anything else gets an answer without a command.
 */
internal object MockAiAssistant {
    private const val THINKING_MS = 700L

    /** Tries the connection the way the real client will: a small request, timed. */
    suspend fun check(connection: AiConnection): AiCheck {
        delay(900)
        return if (connection.apiKeySet) AiCheck.Reachable(latencyMs = 320) else AiCheck.Failed(R.string.ai_check_no_key)
    }

    /** The models the service lists for this key. */
    suspend fun models(format: AiFormat): List<String> {
        delay(600)
        return when (format) {
            AiFormat.OpenAi -> listOf("gpt-4o", "gpt-4o-mini", "gpt-4.1", "gpt-4.1-mini")
            AiFormat.Anthropic -> listOf("claude-opus-5-5", "claude-sonnet-5-5", "claude-haiku-5-5")
        }
    }

    suspend fun suggest(request: String, packages: PackageManager): AiSuggestion {
        delay(THINKING_MS)
        val text = request.lowercase()
        fun has(vararg words: String) = words.any { it in text }
        val target = Regex("""(?:安装|install)\s*([a-z0-9][a-z0-9.+_-]*)""").find(text)?.groupValues?.get(1)
        return when {
            target != null -> AiSuggestion("${packages.install} $target", R.string.ai_explain_install, listOf(target))
            has("更新", "升级", "update", "upgrade") -> AiSuggestion(packages.upgrade, R.string.ai_explain_upgrade)
            has("磁盘", "空间", "disk", "storage") -> AiSuggestion("df -h", R.string.ai_explain_disk)
            has("内存", "memory", "ram") -> AiSuggestion("free -h", R.string.ai_explain_memory)
            has("进程", "占用", "process", "cpu") -> AiSuggestion("ps aux --sort=-%cpu | head -n 10", R.string.ai_explain_processes)
            has("端口", "监听", "port", "listen") -> AiSuggestion("ss -tlnp", R.string.ai_explain_ports)
            has("查找", "搜索", "找文件", "find") -> AiSuggestion("find . -name \"*.log\"", R.string.ai_explain_find)
            has("压缩", "打包", "compress", "archive") -> AiSuggestion("tar -czf archive.tar.gz folder/", R.string.ai_explain_archive)
            has("解压", "extract", "unpack") -> AiSuggestion("tar -xzf archive.tar.gz", R.string.ai_explain_extract)
            has("文件", "目录", "列出", "list", "files") -> AiSuggestion("ls -la", R.string.ai_explain_list)
            else -> AiSuggestion(null, R.string.ai_explain_unknown)
        }
    }
}
