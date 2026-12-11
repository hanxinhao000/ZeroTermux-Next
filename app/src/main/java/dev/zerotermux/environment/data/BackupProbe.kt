package dev.zerotermux.environment.data

import com.github.luben.zstd.ZstdInputStream
import dev.zerotermux.environment.BackupInspection
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.distributionOfId
import dev.zerotermux.runtime.ElfArchitecture
import dev.zerotermux.runtime.data.MANIFEST_FILE_NAME
import dev.zerotermux.runtime.data.TERMUX_HOME_ENTRY
import dev.zerotermux.runtime.data.TERMUX_INFO_JSON_ENTRY
import dev.zerotermux.runtime.data.TERMUX_USR_ENTRY
import dev.zerotermux.runtime.data.inspectBackup
import java.io.File
import java.io.FileInputStream
import java.io.BufferedInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.json.JSONObject
import org.tukaani.xz.XZInputStream
import java.util.zip.GZIPInputStream

/**
 * Identifies a picked backup file before anything is unpacked (doc/runtime.md, "备份的导入与导出"):
 * this app's own exports carry zerotermux-next.json at the package root; original ZeroTermux
 * backups keep the Termux usr/home tree under data/data/com.termux/files; anything else with a
 * root-level etc/usr tree is a plain rootfs pack. One streaming pass collects member names and
 * the small payloads the format checks need, then the pieces decide what the file is.
 */
internal object BackupProbe {

    private const val MAX_MANIFEST_BYTES = 128 * 1024
    private const val MAX_INFO_BYTES = 64 * 1024
    private const val MAX_OS_RELEASE_BYTES = 64 * 1024
    private const val MAX_SCRIPT_BYTES = 256 * 1024
    private const val MAX_SCRIPTS = 64
    private const val MAX_ELF_SAMPLES = 8000
    private const val ELF_SAMPLE_BYTES = 64

    /**
     * The compression the file's magic bytes say it is: zstd, xz, gz, bz2 or none for a bare
     * tar. Names lie — a renamed .tar.xz must still unpack — so the content decides, and
     * anything unrecognized reads as an uncompressed tar for the reader to reject.
     */
    fun detectCompression(file: File): String {
        val head = ByteArray(262)
        val read = FileInputStream(file).use { it.read(head) }
        // Zstandard frames open with the little-endian magic 0xFD2FB528.
        if (read >= 4 && head[0] == 0x28.toByte() && head[1] == 0xB5.toByte() &&
            head[2] == 0x2F.toByte() && head[3] == 0xFD.toByte()
        ) {
            return "zst"
        }
        if (read >= 6 && head[0] == 0xFD.toByte() && head[1] == 0x37.toByte() &&
            head[2] == 0x7A.toByte() && head[3] == 0x58.toByte() && head[4] == 0x5A.toByte() &&
            head[5] == 0x00.toByte()
        ) {
            return "xz"
        }
        if (read >= 2 && head[0] == 0x1F.toByte() && head[1] == 0x8B.toByte()) return "gz"
        if (read >= 3 && head[0] == 'B'.code.toByte() && head[1] == 'Z'.code.toByte() &&
            head[2] == 'h'.code.toByte()
        ) {
            return "bz2"
        }
        return "none"
    }

    /** Opens [file] as the tar [compression] says it is; null when it cannot even start. */
    private fun tarStream(file: File, compression: String): TarArchiveInputStream? {
        val raw = FileInputStream(file).buffered()
        val inflated = try {
            when (compression) {
                "none" -> raw
                "gz", "gzip" -> GZIPInputStream(raw)
                "xz" -> XZInputStream(raw)
                "zst", "zstd" -> ZstdInputStream(raw)
                "bz2", "bzip2" -> BZip2CompressorInputStream(raw)
                else -> {
                    raw.close()
                    return null
                }
            }
        } catch (e: Exception) {
            runCatching { raw.close() }
            return null
        }
        return TarArchiveInputStream(BufferedInputStream(inflated), Charsets.UTF_8.name())
    }

    /**
     * Scans [file] once and classifies it. [deviceArch] is this device's CPU for the
     * architecture check; the result tells the review page what can be imported and how.
     */
    fun probe(file: File, compression: String, deviceArch: ElfArchitecture): BackupInspection {
        val scan = try {
            scan(file, compression)
        } catch (e: Exception) {
            return BackupInspection.Unsupported
        } ?: return BackupInspection.Unsupported
        return classify(scan, compression, file.length(), deviceArch)
    }

    /** The first embedded distro subtree of a zerotermux-backup archive, for catalog installs. */
    fun embeddedRootfsPrefix(archive: File, compression: String): String? {
        val scan = try {
            scan(archive, compression)
        } catch (e: Exception) {
            return null
        } ?: return null
        val inspection = inspectBackup(
            scan.names,
            { scan.texts[it] },
            { scan.bytes[it] },
        ) ?: return null
        return inspection.embeddedRootfs.firstOrNull()?.pathInArchive
    }

    // ---- the single-pass scan -------------------------------------------------

    private class Scan {
        val names = mutableListOf<String>()
        val texts = mutableMapOf<String, String>()
        val bytes = mutableMapOf<String, ByteArray>()
        var hasRootfsPrefix = false
        var hasUsr = false
        var hasHome = false
        var hasPlainRootfs = false
        var manifestText: String? = null
        var totalBytes = 0L
        /** unpacked bytes per candidate subtree, for the space check. */
        val subtreeBytes = mutableMapOf<String, Long>()
    }

    private fun normalize(name: String): String {
        var n = name
        while (n.startsWith("./")) n = n.substring(2)
        return n.trimEnd('/')
    }

    private fun isOsRelease(path: String): Boolean =
        path.endsWith("/etc/os-release") || path.endsWith("/usr/lib/os-release") ||
            path == "etc/os-release" || path == "usr/lib/os-release"

    private fun isLauncherScript(path: String): Boolean {
        if (!path.startsWith("$TERMUX_HOME_ENTRY/")) return false
        val rel = path.removePrefix("$TERMUX_HOME_ENTRY/")
        if (!rel.endsWith(".sh")) return false
        val slash = rel.lastIndexOf('/')
        return slash < 0 || rel.substring(slash + 1).startsWith("start")
    }

    private fun isElfCandidate(path: String): Boolean {
        val slash = path.lastIndexOf('/')
        if (slash < 0) return false
        val parent = path.substring(0, slash)
        return parent.endsWith("/bin") || parent.endsWith("/sbin") ||
            parent.endsWith("/usr/bin") || parent.endsWith("/usr/sbin") ||
            parent == "bin" || parent == "sbin" || parent == "usr/bin" || parent == "usr/sbin"
    }

    private fun readText(tar: TarArchiveInputStream, entry: TarArchiveEntry, cap: Int): String? {
        if (entry.size <= 0 || entry.size > cap) {
            tar.skip(entry.size)
            return null
        }
        val bytes = ByteArray(entry.size.toInt())
        var off = 0
        while (off < bytes.size) {
            val n = tar.read(bytes, off, bytes.size - off)
            if (n < 0) return null
            off += n
        }
        return String(bytes, Charsets.UTF_8)
    }

    private fun scan(file: File, compression: String): Scan? {
        val tar = tarStream(file, compression) ?: return null
        return try {
            val scan = Scan()
            // home/<dir>/ prefixes discovered so far, for the subtree byte totals.
            val homeDirs = mutableSetOf<String>()
            fun addSubtree(name: String, size: Long) {
                for (prefix in homeDirs) {
                    if (name.startsWith(prefix)) {
                        scan.subtreeBytes[prefix] = (scan.subtreeBytes[prefix] ?: 0) + size
                    }
                }
                if (name.startsWith("rootfs/")) {
                    scan.subtreeBytes["rootfs/"] = (scan.subtreeBytes["rootfs/"] ?: 0) + size
                }
                scan.totalBytes += size
            }
            var entry = tar.nextEntry
            while (entry != null) {
                val raw = entry.name ?: ""
                val name = normalize(raw)
                if (name.isNotEmpty()) {
                    scan.names += name
                    if (name.startsWith("rootfs/")) scan.hasRootfsPrefix = true
                    if (name == TERMUX_USR_ENTRY || name.startsWith("$TERMUX_USR_ENTRY/")) {
                        scan.hasUsr = true
                    }
                    if (name == TERMUX_HOME_ENTRY || name.startsWith("$TERMUX_HOME_ENTRY/")) {
                        scan.hasHome = true
                    }
                    if (name == "etc" || name.startsWith("etc/") ||
                        name == "usr" || name.startsWith("usr/") ||
                        name == "bin" || name.startsWith("bin/")
                    ) {
                        scan.hasPlainRootfs = true
                    }
                    if (name.startsWith("$TERMUX_HOME_ENTRY/")) {
                        val rest = name.removePrefix("$TERMUX_HOME_ENTRY/")
                        val dir = rest.substringBefore('/')
                        if (dir.isNotEmpty() && dir != rest) {
                            homeDirs += "$TERMUX_HOME_ENTRY/$dir/"
                        }
                    }
                    if (entry.isDirectory) {
                        // directories carry no payload
                    } else if (!entry.isSymbolicLink && !entry.isLink) {
                        val size = entry.size.coerceAtLeast(0)
                        when {
                            name == MANIFEST_FILE_NAME && scan.manifestText == null ->
                                scan.manifestText = readText(tar, entry, MAX_MANIFEST_BYTES)
                            name == TERMUX_INFO_JSON_ENTRY ->
                                scan.texts[name] = readText(tar, entry, MAX_INFO_BYTES) ?: ""
                            isOsRelease(name) &&
                                (name.startsWith("$TERMUX_HOME_ENTRY/") ||
                                    name.startsWith("rootfs/") ||
                                    name == "etc/os-release" || name == "usr/lib/os-release") ->
                                scan.texts[name] = readText(tar, entry, MAX_OS_RELEASE_BYTES) ?: ""
                            isLauncherScript(name) && scan.texts.size < MAX_SCRIPTS ->
                                scan.texts[name] = readText(tar, entry, MAX_SCRIPT_BYTES) ?: ""
                            isElfCandidate(name) && scan.bytes.size < MAX_ELF_SAMPLES -> {
                                val sample = ByteArray(minOf(ELF_SAMPLE_BYTES.toLong(), size).toInt())
                                var off = 0
                                while (off < sample.size) {
                                    val n = tar.read(sample, off, sample.size - off)
                                    if (n < 0) break
                                    off += n
                                }
                                scan.bytes[name] = sample.copyOf(off)
                                tar.skip(size - off)
                            }
                            else -> tar.skip(size)
                        }
                        addSubtree(name, size)
                    } else {
                        tar.skip(entry.size)
                    }
                } else {
                    tar.skip(entry.size)
                }
                entry = tar.nextEntry
            }
            scan
        } catch (e: Exception) {
            null
        } finally {
            runCatching { tar.close() }
        }
    }

    // ---- classification --------------------------------------------------------

    private fun classify(
        scan: Scan,
        compression: String,
        archiveSize: Long,
        deviceArch: ElfArchitecture,
    ): BackupInspection {
        // The Termux tree needs both halves; the embedded-distro scan still runs on the
        // full entry list because it also feeds the optional second import.
        val termuxTree = scan.hasUsr && scan.hasHome
        val legacy = inspectBackup(scan.names, { scan.texts[it] }, { scan.bytes[it] })

        // This app's own distro export: manifest says zerotermux-rootfs and rootfs/ exists.
        val manifest = scan.manifestText?.let(::parseNextManifest)
        if (manifest?.format == "zerotermux-rootfs" && scan.hasRootfsPrefix) {
            return distroFromManifest(manifest, scan, compression, archiveSize, deviceArch, termuxTree)
        }
        // This app's Termux export: manifest says zerotermux-backup over the Termux tree.
        if (manifest?.format == "zerotermux-backup" && termuxTree) {
            return archOrRefuse(legacy?.usrBinArchitecture, deviceArch) {
                BackupInspection.TermuxEnv(manifest.name?.ifBlank { null }, manifest.createdAt)
            }
        }
        if (termuxTree && legacy != null) {
            val embedded = legacy.embeddedRootfs.firstOrNull()
            if (embedded != null) {
                // The embedded distro is the default import; the Termux tree is optional.
                val arch = elfUnder(scan, embedded.pathInArchive)
                return archOrRefuse(arch, deviceArch) {
                    BackupInspection.Distro(
                        name = embedded.prettyName ?: embedded.id
                            ?: embedded.pathInArchive.substringAfterLast('/'),
                        distribution = distributionOf(embedded.id),
                        distributionId = embedded.id.orEmpty(),
                        release = embedded.versionId.orEmpty(),
                        runtime = null,
                        format = "zerotermux-backup",
                        compression = compression,
                        entryPrefix = embedded.pathInArchive,
                        installedSize = scan.subtreeBytes["${embedded.pathInArchive}/"] ?: 0,
                        termuxOffered = true,
                        createdAt = null,
                    )
                }
            }
            return archOrRefuse(legacy.usrBinArchitecture, deviceArch) {
                BackupInspection.TermuxEnv(legacy.systemName, null)
            }
        }
        // A rootfs/ subtree without our manifest is still our layout.
        if (scan.hasRootfsPrefix) {
            val osRelease = scan.texts["rootfs/etc/os-release"] ?: scan.texts["rootfs/usr/lib/os-release"]
            val fields = osRelease?.let(::parseOsReleaseProbe)
            val arch = elfUnder(scan, "rootfs")
            return archOrRefuse(arch, deviceArch) {
                BackupInspection.Distro(
                    name = fields?.prettyName,
                    distribution = distributionOf(fields?.id),
                    distributionId = fields?.id.orEmpty(),
                    release = fields?.versionId.orEmpty(),
                    runtime = null,
                    format = "zerotermux-rootfs",
                    compression = compression,
                    entryPrefix = null,
                    installedSize = scan.subtreeBytes["rootfs/"] ?: scan.totalBytes,
                    termuxOffered = false,
                    createdAt = null,
                )
            }
        }
        if (scan.hasPlainRootfs && scan.names.any { it.startsWith("etc/") || it == "etc" }) {
            val fields = (scan.texts["etc/os-release"] ?: scan.texts["usr/lib/os-release"])
                ?.let(::parseOsReleaseProbe)
            val arch = elfUnder(scan, "")
            return archOrRefuse(arch, deviceArch) {
                BackupInspection.Distro(
                    name = fields?.prettyName,
                    distribution = distributionOf(fields?.id),
                    distributionId = fields?.id.orEmpty(),
                    release = fields?.versionId.orEmpty(),
                    runtime = null,
                    format = "rootfs-tar",
                    compression = compression,
                    entryPrefix = null,
                    installedSize = scan.totalBytes,
                    termuxOffered = false,
                    createdAt = null,
                )
            }
        }
        return BackupInspection.Unsupported
    }

    private fun distroFromManifest(
        manifest: NextManifest,
        scan: Scan,
        compression: String,
        archiveSize: Long,
        deviceArch: ElfArchitecture,
        termuxTree: Boolean,
    ): BackupInspection {
        val arch = manifest.arch ?: elfUnder(scan, "rootfs")
        return archOrRefuse(arch, deviceArch) {
            BackupInspection.Distro(
                name = manifest.name?.ifBlank { null },
                distribution = distributionOf(manifest.distribution),
                distributionId = manifest.distribution.orEmpty(),
                release = manifest.release.orEmpty(),
                runtime = manifest.runtime?.let(::runtimeOf),
                format = "zerotermux-rootfs",
                compression = compression,
                entryPrefix = null,
                installedSize = scan.subtreeBytes["rootfs/"] ?: scan.totalBytes,
                termuxOffered = termuxTree,
                createdAt = manifest.createdAt,
            )
        }
    }

    private inline fun archOrRefuse(
        packageArch: ElfArchitecture?,
        deviceArch: ElfArchitecture,
        build: () -> BackupInspection,
    ): BackupInspection {
        val arch = packageArch ?: ElfArchitecture.Unknown
        if (arch != ElfArchitecture.Unknown && deviceArch != ElfArchitecture.Unknown && arch != deviceArch) {
            return BackupInspection.ArchMismatch(arch, deviceArch)
        }
        return build()
    }

    /** First recognizable ELF architecture under [prefix]'s bin/sbin directories. */
    private fun elfUnder(scan: Scan, prefix: String): ElfArchitecture {
        val base = if (prefix.isEmpty()) "" else "$prefix/"
        for ((path, header) in scan.bytes) {
            if (!path.startsWith(base)) continue
            val rest = path.removePrefix(base)
            val slash = rest.lastIndexOf('/')
            if (slash < 0) continue
            val parent = rest.substring(0, slash)
            if (parent != "bin" && parent != "sbin" && parent != "usr/bin" && parent != "usr/sbin") continue
            val arch = dev.zerotermux.runtime.data.elfArchitecture(header)
            if (arch != ElfArchitecture.Unknown) return arch
        }
        return ElfArchitecture.Unknown
    }

    private fun distributionOf(id: String?): Distribution = distributionOfId(id) ?: Distribution.Other

    private fun runtimeOf(name: String?): RuntimeKind? = when (name?.lowercase()) {
        "proot" -> RuntimeKind.PRoot
        "chroot-ng", "chrootng" -> RuntimeKind.ChrootNg
        "chroot" -> RuntimeKind.Chroot
        "termux" -> RuntimeKind.Termux
        else -> null
    }

    // ---- manifest ---------------------------------------------------------------

    private class NextManifest(
        val format: String?,
        val name: String?,
        val distribution: String?,
        val release: String?,
        val arch: ElfArchitecture?,
        val runtime: String?,
        val createdAt: Long?,
    )

    private fun archOf(name: String?): ElfArchitecture? = when (name?.lowercase()) {
        "arm64", "aarch64" -> ElfArchitecture.Arm64
        "arm" -> ElfArchitecture.Arm
        "x86_64", "amd64" -> ElfArchitecture.X86_64
        "x86", "i386", "i686" -> ElfArchitecture.X86
        else -> null
    }

    /** zerotermux-next.json is a flat object; unparseable content yields null fields. */
    private fun parseNextManifest(json: String): NextManifest? {
        val obj = try {
            JSONObject(json)
        } catch (e: Exception) {
            return null
        }
        return NextManifest(
            format = obj.optString("format").ifEmpty { null },
            name = obj.optString("name").ifEmpty { null },
            distribution = obj.optString("distribution").ifEmpty { null },
            release = obj.optString("release").ifEmpty { null },
            arch = archOf(obj.optString("arch").ifEmpty { null }),
            runtime = obj.optString("runtime").ifEmpty { null },
            createdAt = if (obj.has("createdAt") && !obj.isNull("createdAt")) {
                obj.optLong("createdAt").takeIf { it > 0 }
            } else {
                null
            },
        )
    }

    /** os-release fields for import prefill; mirrors the embedded-rootfs reader's keys. */
    private fun parseOsReleaseProbe(text: String): OsReleaseProbe? {
        var id: String? = null
        var versionId: String? = null
        var prettyName: String? = null
        text.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) return@forEach
            val sep = trimmed.indexOf('=')
            if (sep <= 0) return@forEach
            val key = trimmed.substring(0, sep).trim()
            var value = trimmed.substring(sep + 1).trim()
            if (value.length >= 2 && value.first() == '"' && value.last() == '"') {
                value = value.substring(1, value.length - 1)
            }
            if (value.isEmpty()) return@forEach
            when (key) {
                "ID" -> id = value
                "VERSION_ID" -> versionId = value
                "PRETTY_NAME" -> prettyName = value
            }
        }
        return if (id == null && versionId == null && prettyName == null) {
            null
        } else {
            OsReleaseProbe(id, versionId, prettyName)
        }
    }

    private class OsReleaseProbe(val id: String?, val versionId: String?, val prettyName: String?)
}
