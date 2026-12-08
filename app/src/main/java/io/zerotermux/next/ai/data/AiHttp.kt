package io.zerotermux.next.ai.data

import io.zerotermux.next.ai.AiFailure
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** One HTTP request the AI client sends: method, absolute URL, headers and an optional UTF-8 body. */
internal data class AiHttpCall(
    val method: String,
    val url: String,
    val headers: List<Pair<String, String>>,
    val body: String?,
)

/** What came back, whatever the status: [status] is the HTTP code and [body] the decoded text. */
internal data class AiHttpResponse(val status: Int, val body: String)

/** A request that never got a usable answer; [failure] is the kind the UI shows. */
internal class AiHttpException(val failure: AiFailure) : Exception(failure.name)

/**
 * The only network code the AI feature has: JDK's HttpURLConnection, no extra dependencies.
 * Transport problems become [AiHttpException] with a failure kind; every HTTP status — errors
 * included — comes back as an [AiHttpResponse] for the caller to interpret.
 */
internal object AiHttp {
    suspend fun call(call: AiHttpCall, connectTimeoutMs: Int, readTimeoutMs: Int): AiHttpResponse =
        withContext(Dispatchers.IO) {
            val connection = URL(call.url).openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = connectTimeoutMs
                connection.readTimeout = readTimeoutMs
                connection.requestMethod = call.method
                // API redirects are answered, not followed: a 3xx is a failure kind, not a new request.
                connection.instanceFollowRedirects = false
                connection.setRequestProperty("Accept", "application/json")
                call.headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
                if (call.body != null) {
                    connection.doOutput = true
                    val bytes = call.body.toByteArray(StandardCharsets.UTF_8)
                    connection.setFixedLengthStreamingMode(bytes.size)
                    connection.outputStream.use { it.write(bytes) }
                }
                val status = connection.responseCode
                val stream = if (status in 200..299) connection.inputStream else connection.errorStream
                val body = stream?.use { it.readBytes().toString(StandardCharsets.UTF_8) }.orEmpty()
                AiHttpResponse(status, body)
            } catch (e: SocketTimeoutException) {
                throw AiHttpException(AiFailure.Timeout)
            } catch (e: IOException) {
                throw AiHttpException(AiFailure.Unreachable)
            } finally {
                connection.disconnect()
            }
        }
}
