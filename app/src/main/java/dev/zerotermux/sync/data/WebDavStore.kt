package dev.zerotermux.sync.data

import dev.zerotermux.sync.SyncFailure
import java.io.IOException
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * A [SyncFileStore] over plain WebDAV (RFC 4918): PROPFIND for stat, GET/PUT for the objects,
 * MKCOL for the collection. HTTPS only — cleartext would carry the password and the sync
 * passphrase's ciphertext in the open, and [allowInsecureHttp] exists solely for the local
 * test server; production configurations reject `http` before a store is ever built.
 *
 * OkHttp rather than HttpURLConnection because the JDK client refuses non-standard methods
 * (MKCOL, PROPFIND) at `setRequestMethod` on every platform, Android included.
 */
internal class WebDavStore(
    baseUrl: String,
    private val username: String,
    private val password: String?,
    private val allowInsecureHttp: Boolean = false,
) : SyncFileStore {
    private val base = baseUrl.trimEnd('/')
    private var directoryReady = false

    private val client = OkHttpClient.Builder()
        .connectTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    init {
        val scheme = java.net.URI(base).scheme
        require(scheme == "https" || (allowInsecureHttp && scheme == "http")) {
            "WebDAV sync requires an https address"
        }
    }

    override suspend fun makeDirectories() {
        if (directoryReady) return
        withContext(Dispatchers.IO) {
            val response = execute("MKCOL", base, null)
            try {
                when (response.code) {
                    201, 200 -> Unit
                    // 405 means the collection already exists on servers that answer that way.
                    405 -> Unit
                    401, 403 ->
                        throw SyncException(SyncFailure.Auth, "the WebDAV server refused the credentials")
                    409 ->
                        throw SyncException(SyncFailure.Remote, "the WebDAV parent collection does not exist")
                    else -> throw SyncException(SyncFailure.Remote, "MKCOL answered HTTP ${response.code}")
                }
            } finally {
                response.close()
            }
        }
        directoryReady = true
    }

    override suspend fun stat(obj: SyncObject): SyncFileStat? = withContext(Dispatchers.IO) {
        val response = execute("PROPFIND", "${base}/${obj.fileName}", PROPFIND_BODY)
        try {
            when (response.code) {
                207 -> parseStat(response.body?.string().orEmpty())
                404 -> null
                401, 403 ->
                    throw SyncException(SyncFailure.Auth, "the WebDAV server refused the credentials")
                else -> throw SyncException(SyncFailure.Remote, "PROPFIND answered HTTP ${response.code}")
            }
        } finally {
            response.close()
        }
    }

    override suspend fun read(obj: SyncObject): SyncFileRead? = withContext(Dispatchers.IO) {
        val response = execute("GET", "${base}/${obj.fileName}", null)
        try {
            when (response.code) {
                // The ETag is the version token a later conditional PUT presents back; a
                // server that sends none leaves it null and the write fails as Unsupported.
                200 -> SyncFileRead(
                    data = response.body?.bytes() ?: ByteArray(0),
                    version = response.header("ETag"),
                )
                404 -> null
                401, 403 ->
                    throw SyncException(SyncFailure.Auth, "the WebDAV server refused the credentials")
                else -> throw SyncException(SyncFailure.Remote, "GET answered HTTP ${response.code}")
            }
        } finally {
            response.close()
        }
    }

    override suspend fun write(obj: SyncObject, data: ByteArray, expect: SyncExpectation) {
        makeDirectories()
        val precondition = when (expect) {
            is SyncExpectation.Absent -> "If-None-Match" to "*"
            is SyncExpectation.Match -> {
                val etag = expect.version
                    ?: throw SyncException(SyncFailure.Unsupported, "the server reports no ETag")
                "If-Match" to etag
            }
        }
        withContext(Dispatchers.IO) {
            val response = execute(
                "PUT", "${base}/${obj.fileName}", data,
                contentType = "application/octet-stream",
                extraHeaders = listOf(precondition),
            )
            try {
                when (response.code) {
                    200, 201, 204 -> Unit
                    412 -> throw SyncException(
                        SyncFailure.RemoteChanged,
                        "the remote object changed since it was read",
                    )
                    401, 403 ->
                        throw SyncException(SyncFailure.Auth, "the WebDAV server refused the credentials")
                    404, 409 ->
                        throw SyncException(SyncFailure.Remote, "the WebDAV collection is missing")
                    else -> throw SyncException(SyncFailure.Remote, "PUT answered HTTP ${response.code}")
                }
            } finally {
                response.close()
            }
        }
    }

    private fun execute(
        method: String,
        url: String,
        data: ByteArray?,
        contentType: String = "text/xml; charset=utf-8",
        extraHeaders: List<Pair<String, String>> = emptyList(),
    ): okhttp3.Response = try {
        val body = data?.toRequestBody(contentType.toMediaType())
        val builder = Request.Builder().url(url)
        if (method == "PROPFIND") builder.header("Depth", "0")
        extraHeaders.forEach { (name, value) -> builder.header(name, value) }
        if (username.isNotEmpty()) {
            val token = Base64.getEncoder().encodeToString("$username:${password.orEmpty()}".toByteArray())
            builder.header("Authorization", "Basic $token")
        }
        client.newCall(builder.method(method, body).build()).execute()
    } catch (e: IOException) {
        throw SyncException(SyncFailure.Network, e.message ?: "the WebDAV server is unreachable", e)
    }

    /**
     * PROPFIND answers 207 Multi-Status; the single response's prop block carries the length and
     * the HTTP-date modification time. Prefixes on element names vary between servers, so the
     * local names are matched loosely.
     */
    private fun parseStat(body: String): SyncFileStat {
        val length = Regex("<(?:[A-Za-z_][\\w.-]*:)?getcontentlength>\\s*(\\d+)")
            .find(body)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val modified = Regex("<(?:[A-Za-z_][\\w.-]*:)?getlastmodified>\\s*([^<]+)")
            .find(body)?.groupValues?.get(1)?.trim()
            ?.let { runCatching { Instant.from(DateTimeFormatter.RFC_1123_DATE_TIME.parse(it)).toEpochMilli() }.getOrNull() }
        return SyncFileStat(length, modified)
    }

    private companion object {
        const val TIMEOUT_MS = 30_000L
        val PROPFIND_BODY = ("<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<D:propfind xmlns:D=\"DAV:\"><D:prop>" +
            "<D:resourcetype/><D:getcontentlength/><D:getlastmodified/>" +
            "</D:prop></D:propfind>").toByteArray(Charsets.UTF_8)
    }
}
