package dev.zerotermux.environment.data

import android.util.Log
import com.github.luben.zstd.ZstdInputStream
import dev.zerotermux.environment.BackupInspection
import dev.zerotermux.environment.TERMUX_FILES_ENTRY_PREFIX
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.distributionOfId
import dev.zerotermux.runtime.ElfArchitecture
import dev.zerotermux.runtime.data.MANIFEST_FILE_NAME
import dev.zerotermux.runtime.data.TERMUX_HOME_ENTRY
import dev.zerotermux.runtime.data.TERMUX_INFO_JSON_ENTRY
import dev.zerotermux.runtime.data.TERMUX_USR_ENTRY
import dev.zerotermux.runtime.data.TermuxBootstrap
import dev.zerotermux.runtime.data.agreedElfArchitecture
import dev.zerotermux.runtime.data.inspectBackup
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.json.JSONObject
import org.tukaani.xz.XZInputStream
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.CancellationException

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
    private const val MAX_ELF_SAMPLES = 8000
    private const val ELF_SAMPLE_BYTES = 64
    private const val ROOT_INFO_JSON_NAME = "xinhao_system.infoJson"

    /**
     * Scan budgets: a hostile or corrupt archive cannot make the probe collect without
     * bound. Hitting one fails the file as unrecognizable rather than silently degrading
     * the inspection — a Termux tree missing half its launcher scripts would still look
     * importable while its review page lies. Tests shrink them to exercise the paths.
     */
    internal class ProbeLimits(
        val maxEntries: Int = 262_144,
        val maxTexts: Int = 128,
        val maxOsReleases: Int = 32,
        val maxScripts: Int = 64,
    )

    /** A scan budget was exceeded; the file reads as unrecognizable, like any bad tar. */
    private class ProbeLimitExceeded : Exception("probe scan budget exceeded")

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

    /**
     * Opens [file] as the tar [compression] says it is. A damaged compressed stream throws —
     * the caller logs it and reads the file as unidentifiable; null only marks a compression
     * name this probe does not read.
     */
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
            try {
                raw.close()
            } catch (closeError: IOException) {
                e.addSuppressed(closeError)
            }
            throw e
        }
        return TarArchiveInputStream(BufferedInputStream(inflated), Charsets.UTF_8.name())
    }

    /**
     * Scans [file] once and classifies it. [deviceArch] is this device's CPU for the
     * architecture check; the result tells the review page what can be imported and how.
     * [checkActive] runs once per archive member so a cancelled pick stops decompressing;
     * a thrown [CancellationException] propagates instead of reading as "unsupported".
     * [bootstrap] is the pinned Termux release the app accepts: a zip shaped like the
     * bootstrap is checked against it before the tar scan ever runs.
     */
    fun probe(
        file: File,
        compression: String,
        deviceArch: ElfArchitecture,
        limits: ProbeLimits = ProbeLimits(),
        bootstrap: TermuxBootstrap.Release? = null,
        checkActive: () -> Unit = {},
    ): BackupInspection {
        if (bootstrap != null && TermuxBootstrap.isBootstrapArchive(file)) {
            return when (TermuxBootstrap.verify(file, bootstrap.archive)) {
                TermuxBootstrap.Result.Success -> BackupInspection.Bootstrap(bootstrap.version)
                else -> BackupInspection.BootstrapMismatch
            }
        }
        val scan = try {
            scan(file, compression, checkActive, limits)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ProbeLimitExceeded) {
            // Read through fine but shaped like nothing this app makes: a flood of entries
            // is a different file, not a damaged copy.
            return BackupInspection.Unsupported
        } catch (e: Exception) {
            // A file that cannot be opened or read mid-scan is damaged, not "not a backup".
            Log.w(TAG, "backup probe could not scan the archive", e)
            return BackupInspection.Unreadable
        } ?: return BackupInspection.Unsupported
        return classify(scan, compression, file.length(), deviceArch)
    }

    /** The first embedded distro subtree of a zerotermux-backup archive, for catalog installs. */
    fun embeddedRootfsPrefix(
        archive: File,
        compression: String,
        limits: ProbeLimits = ProbeLimits(),
        checkActive: () -> Unit = {},
    ): String? {
        val scan = try {
            scan(archive, compression, checkActive, limits)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "backup probe could not scan the archive for an embedded rootfs", e)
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
        /** usr/ sits under "files/" instead of the absolute path (a tar taken from the parent). */
        var usrUnderFiles = false
        var usrCanonical = false
        /** usr/ sits at the archive root: the `termux-backup` layout. */
        var usrAtRoot = false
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

    /**
     * Spells a tar of the files tree taken from its parent ("files/usr", "files/home") the way
     * the original app archives it, so the one set of Termux checks reads every such package.
     */
    private fun underAbsoluteFiles(name: String): String =
        if (name == "files/usr" || name.startsWith("files/usr/") ||
            name == "files/home" || name.startsWith("files/home/") ||
            name == "files/xinhao_system.infoJson"
        ) {
            "data/data/com.termux/$name"
        } else {
            name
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

    private fun scan(
        file: File,
        compression: String,
        checkActive: () -> Unit,
        limits: ProbeLimits,
    ): Scan? {
        val tar = tarStream(file, compression) ?: return null
        return try {
            val scan = Scan()
            // home/<dir>/ prefixes discovered so far, for the subtree byte totals.
            val homeDirs = mutableSetOf<String>()
            var entries = 0
            var osReleases = 0
            var scripts = 0
            var manifestChecked = false
            var exitEarly = false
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
            fun putText(key: String, value: String?) {
                if (key !in scan.texts && scan.texts.size >= limits.maxTexts) {
                    throw ProbeLimitExceeded()
                }
                scan.texts[key] = value ?: ""
            }
            var entry = tar.nextEntry
            while (entry != null) {
                checkActive()
                val raw = entry.name ?: ""
                val plain = normalize(raw)
                val name = underAbsoluteFiles(plain)
                if (name.isNotEmpty()) {
                    scan.names += name
                    if (name != plain && plain.startsWith("files/usr")) scan.usrUnderFiles = true
                    if (plain == TERMUX_USR_ENTRY || plain.startsWith("$TERMUX_USR_ENTRY/")) scan.usrCanonical = true
                    if (plain == "usr" || plain.startsWith("usr/")) scan.usrAtRoot = true
                    if (++entries > limits.maxEntries) throw ProbeLimitExceeded()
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
                            name == TERMUX_INFO_JSON_ENTRY || name == ROOT_INFO_JSON_NAME ->
                                putText(TERMUX_INFO_JSON_ENTRY, readText(tar, entry, MAX_INFO_BYTES))
                            isOsRelease(name) &&
                                (name.startsWith("$TERMUX_HOME_ENTRY/") ||
                                    name.startsWith("rootfs/") ||
                                    name == "etc/os-release" || name == "usr/lib/os-release") -> {
                                if (++osReleases > limits.maxOsReleases) throw ProbeLimitExceeded()
                                putText(name, readText(tar, entry, MAX_OS_RELEASE_BYTES))
                            }
                            isLauncherScript(name) -> {
                                if (++scripts > limits.maxScripts) throw ProbeLimitExceeded()
                                putText(name, readText(tar, entry, MAX_SCRIPT_BYTES))
                            }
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
                // This app's own rootfs export carries every field the review page needs
                // in the manifest, and its arch is part of that manifest — once the
                // rootfs/ subtree shows up the rest of the archive cannot change the
                // verdict, so the scan stops decompressing it. Without a manifest arch
                // the ELF samples still have to be collected, so it keeps reading.
                if (!manifestChecked && scan.manifestText != null) {
                    manifestChecked = true
                    val manifest = parseNextManifest(scan.manifestText!!)
                    exitEarly = manifest?.format == "zerotermux-rootfs" && manifest.arch != null
                }
                if (exitEarly && scan.hasRootfsPrefix) break
                entry = tar.nextEntry
            }
            scan
        } catch (e: CancellationException) {
            throw e
        } finally {
            try {
                tar.close()
            } catch (e: IOException) {
                Log.w(TAG, "Failed to close backup probe stream", e)
            }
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
        val bare = scan.takeIf { isBareTermuxPrefix(it) }
        val view = bare?.let(::underTermuxFiles) ?: scan
        // The prefix alone is a Termux tree: `termux-backup` archives usr/ and nothing else.
        val termuxTree = view.hasUsr
        val entryPrefix = when {
            bare != null -> ""
            scan.usrUnderFiles && !scan.usrCanonical -> "files/"
            else -> TERMUX_FILES_ENTRY_PREFIX
        }
        val legacy = inspectBackup(view.names, { view.texts[it] }, { view.bytes[it] })

        // This app's own distro export: manifest says zerotermux-rootfs and rootfs/ exists.
        val manifest = scan.manifestText?.let(::parseNextManifest)
        if (manifest?.format == "zerotermux-rootfs" && scan.hasRootfsPrefix) {
            return distroFromManifest(manifest, scan, compression, archiveSize, deviceArch, termuxTree)
        }
        // This app's Termux export: manifest says zerotermux-backup over the Termux tree.
        if (manifest?.format == "zerotermux-backup" && termuxTree) {
            return archOrRefuse(legacy?.usrBinArchitecture, deviceArch) {
                BackupInspection.TermuxEnv(manifest.name?.ifBlank { null }, manifest.createdAt, entryPrefix)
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
                BackupInspection.TermuxEnv(legacy.systemName, null, entryPrefix)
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

    /**
     * Whether the archive is a `termux-backup` tar: usr/ at the root with a bin/ below it and
     * none of the root directories a distribution rootfs has. A rootfs also keeps a usr/, so
     * the missing etc/ and bin/ at the root are what tell the two apart.
     */
    private fun isBareTermuxPrefix(scan: Scan): Boolean =
        !scan.hasUsr && scan.usrAtRoot && !scan.hasRootfsPrefix &&
            scan.names.none {
                it == "etc" || it.startsWith("etc/") || it == "bin" || it.startsWith("bin/")
            } && scan.names.any { it.startsWith("usr/bin/") }

    /** The same scan with the root-level Termux members spelled under the files tree. */
    private fun underTermuxFiles(scan: Scan): Scan {
        fun lift(name: String): String? =
            if (name == "usr" || name.startsWith("usr/") || name == "home" || name.startsWith("home/")) {
                "data/data/com.termux/files/$name"
            } else {
                null
            }
        val lifted = Scan()
        scan.names.mapNotNullTo(lifted.names, ::lift)
        scan.bytes.forEach { (name, sample) -> lift(name)?.let { lifted.bytes[it] = sample } }
        lifted.texts.putAll(scan.texts)
        lifted.hasUsr = true
        lifted.hasHome = lifted.names.any { it.startsWith("$TERMUX_HOME_ENTRY/") || it == TERMUX_HOME_ENTRY }
        return lifted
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
                // The scan may stop at the first rootfs/ member, so the subtree total is
                // only a lower bound; the compressed archive size is one too, and the
                // larger of the two is the honest floor for the space check.
                installedSize = maxOf(scan.subtreeBytes["rootfs/"] ?: scan.totalBytes, archiveSize),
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

    /**
     * The architecture the sampled ELFs under [prefix]'s bin/sbin directories agree on;
     * samples that disagree report Unknown, so archive order never decides the verdict.
     */
    private fun elfUnder(scan: Scan, prefix: String): ElfArchitecture {
        val base = if (prefix.isEmpty()) "" else "$prefix/"
        return agreedElfArchitecture(
            scan.bytes.asSequence()
                .filter { (path, _) -> path.startsWith(base) }
                .mapNotNull { (path, header) ->
                    val rest = path.removePrefix(base)
                    val slash = rest.lastIndexOf('/')
                    if (slash < 0) return@mapNotNull null
                    val parent = rest.substring(0, slash)
                    if (parent != "bin" && parent != "sbin" &&
                        parent != "usr/bin" && parent != "usr/sbin"
                    ) {
                        return@mapNotNull null
                    }
                    dev.zerotermux.runtime.data.elfArchitecture(header)
                },
        )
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

private const val TAG = "BackupProbe"
