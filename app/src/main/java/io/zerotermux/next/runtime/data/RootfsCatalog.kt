package io.zerotermux.next.runtime.data

import java.io.File
import java.security.MessageDigest
import io.zerotermux.next.runtime.RootfsImage
import io.zerotermux.next.runtime.RootfsRelease

/**
 * The rootfs images published at https://images.linuxcontainers.org under
 * images/<distribution>/<release>/<arch>/default/<build>/. Everything here works on texts and
 * files the caller already has; downloading is left to the wiring.
 */
internal object RootfsCatalog {

    private const val BASE_URL = "https://images.linuxcontainers.org/images"
    private const val ROOTFS_FILE = "rootfs.tar.xz"

    private val HREF = Regex("""href="([^"]*)"""")
    private val BUILD_NAME = Regex("""\d{8}_\d{2}:\d{2}""")
    private val SUMS_LINE = Regex("""^([0-9a-fA-F]{64})[ \t]+\*?(.+?)[ \t]*$""")
    private val SHA256_HEX = Regex("""[0-9a-f]{64}""")

    /** Releases confirmed to build for the ABIs this app ships; callers pick from this list. */
    val releases = listOf(
        RootfsRelease("debian", "trixie", "Debian 13"),
        RootfsRelease("ubuntu", "resolute", "Ubuntu 26.04"),
        RootfsRelease("alpine", "3.25", "Alpine 3.25"),
    )

    /** Android ABI to the site's architecture directory; null when there is no such arch. */
    fun archForAbi(abi: String): String? = when (abi) {
        "arm64-v8a" -> "arm64"
        "x86_64" -> "amd64"
        else -> null
    }

    /** The .../default/ directory: its index lists the builds, each build holds the image files. */
    fun directoryUrl(distribution: String, release: String, arch: String): String =
        "$BASE_URL/$distribution/$release/$arch/default"

    /** Build directory names (like 20261206_05:24) from the index page, oldest first. */
    fun parseBuilds(html: String): List<String> =
        HREF.findAll(html)
            .map { decodePath(it.groupValues[1]) }
            .filter { it.endsWith("/") }
            .map { it.dropLast(1) }
            .filter { BUILD_NAME.matches(it) }
            .distinct()
            .sorted()
            .toList()

    /** The checksum of [file] in SHA256SUMS content; null when the file is not listed. */
    fun parseSha256Sums(text: String, file: String = ROOTFS_FILE): String? =
        text.lineSequence()
            .mapNotNull { SUMS_LINE.find(it) }
            .firstOrNull { it.groupValues[2] == file }
            ?.let { it.groupValues[1] }

    /**
     * The image for [build] of [distribution]/[release] on device [abi]; [sums] is the content of
     * that build's SHA256SUMS. Null when the ABI has no site arch or the sums lack rootfs.tar.xz.
     */
    fun imageFor(
        distribution: String,
        release: String,
        abi: String,
        build: String,
        sums: String,
    ): RootfsImage? {
        val arch = archForAbi(abi) ?: return null
        val sha256 = parseSha256Sums(sums) ?: return null
        return RootfsImage(
            distribution = distribution,
            release = release,
            arch = arch,
            build = build,
            url = "${directoryUrl(distribution, release, arch)}/$build/$ROOTFS_FILE",
            sha256 = sha256,
        )
    }

    /** SHA-256 of [file] compared to the published checksum; false on mismatch or bad input. */
    fun verify(file: File, sha256: String): Boolean {
        val expected = sha256.trim().lowercase()
        if (!SHA256_HEX.matches(expected)) return false
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 20)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        return actual == expected
    }

    /** %XX escapes in an href. Build names are ASCII, so each escaped byte maps to one char. */
    private fun decodePath(value: String): String {
        if ('%' !in value) return value
        val out = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c == '%' && i + 2 < value.length) {
                val hex = value.substring(i + 1, i + 3).toIntOrNull(16)
                if (hex != null) {
                    out.append(hex.toChar())
                    i += 3
                    continue
                }
            }
            out.append(c)
            i++
        }
        return out.toString()
    }
}
