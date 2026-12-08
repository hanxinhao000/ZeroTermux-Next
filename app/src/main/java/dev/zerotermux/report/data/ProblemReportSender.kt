package dev.zerotermux.report.data

import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal sealed interface SendResult {
    data object Sent : SendResult
    data object Failed : SendResult
}

/**
 * Posts one report JSON to the configured endpoint (doc/runtime.md, "Problem reports"). Plain
 * HttpURLConnection like the download site and assistant clients; the receiver answers 2xx.
 * [allowInsecureHttp] stays off for release builds so a plain-http endpoint can only ever be a
 * local test server.
 */
internal class ProblemReportSender(
    private val endpoint: String,
    private val allowInsecureHttp: Boolean = false,
    private val connectTimeoutMs: Int = 10_000,
    private val readTimeoutMs: Int = 30_000,
) {
    private val url = endpoint.trimEnd('/') + REPORT_PATH

    suspend fun send(json: String): SendResult {
        if (endpoint.isBlank()) return SendResult.Failed
        if (!allowInsecureHttp && !url.startsWith("https://")) return SendResult.Failed
        return withContext(Dispatchers.IO) {
            try {
                val connection = URL(url).openConnection() as HttpURLConnection
                try {
                    connection.requestMethod = "POST"
                    connection.connectTimeout = connectTimeoutMs
                    connection.readTimeout = readTimeoutMs
                    connection.doOutput = true
                    connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    connection.outputStream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
                    if (connection.responseCode in 200..299) SendResult.Sent else SendResult.Failed
                } finally {
                    connection.disconnect()
                }
            } catch (e: Exception) {
                SendResult.Failed
            }
        }
    }

    private companion object {
        const val REPORT_PATH = "/v1/reports"
    }
}
