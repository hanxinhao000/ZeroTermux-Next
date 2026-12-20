package dev.zerotermux.app

import dev.zerotermux.plugins.region.RegionCallOrigin
import android.content.Context
import dev.zerotermux.R
import dev.zerotermux.catalog.Catalog
import dev.zerotermux.catalog.CatalogOrigin
import dev.zerotermux.catalog.CatalogState
import dev.zerotermux.catalog.RootfsItem
import dev.zerotermux.catalog.data.CatalogRepositories
import dev.zerotermux.common.plainText
import dev.zerotermux.environment.BackupInspection
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.EnvironmentClone
import dev.zerotermux.environment.EnvironmentFailure
import dev.zerotermux.environment.EnvironmentStatus
import dev.zerotermux.environment.ExportJob
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.PluginRuntimeRef
import dev.zerotermux.environment.ROOTFS_RUNTIMES
import dev.zerotermux.environment.RootfsInstall
import dev.zerotermux.environment.RootfsSource
import dev.zerotermux.environment.RuntimeChecks
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.RuntimeSupport
import dev.zerotermux.environment.allows
import dev.zerotermux.environment.backupFilename
import dev.zerotermux.environment.data.BackupImportJobs
import dev.zerotermux.environment.data.BackupProbe
import dev.zerotermux.environment.data.EnvironmentBackend
import dev.zerotermux.environment.data.EnvironmentClones
import dev.zerotermux.environment.data.EnvironmentExporter
import dev.zerotermux.environment.data.EnvironmentExports
import dev.zerotermux.environment.data.EnvironmentListing
import dev.zerotermux.environment.data.PickedBackups
import dev.zerotermux.environment.data.RuntimeProbes
import dev.zerotermux.environment.data.TermuxInstalls
import dev.zerotermux.environment.defaultRuntime
import dev.zerotermux.environment.distributionOfId
import dev.zerotermux.environment.formatBytes
import dev.zerotermux.environment.label
import dev.zerotermux.environment.toSource
import dev.zerotermux.mcp.McpCatalogEntry
import dev.zerotermux.mcp.McpEnvironment
import dev.zerotermux.mcp.McpEnvironmentDetails
import dev.zerotermux.mcp.McpEnvironmentEdit
import dev.zerotermux.mcp.McpEnvironmentExport
import dev.zerotermux.mcp.McpEnvironmentSpec
import dev.zerotermux.mcp.McpFailReason
import dev.zerotermux.mcp.McpImportSource
import dev.zerotermux.mcp.McpOpResult
import dev.zerotermux.mcp.McpProgress
import dev.zerotermux.mcp.McpProgressSink
import dev.zerotermux.mcp.McpRuntime
import dev.zerotermux.mcp.McpRuntimeOption
import dev.zerotermux.mcp.McpSessionRef
import dev.zerotermux.mcp.McpToolError
import dev.zerotermux.mcp.data.McpEnvironmentOps
import dev.zerotermux.plugins.PluginRuntimeContribution
import dev.zerotermux.plugins.data.PluginHosts
import dev.zerotermux.plugins.runtimeContributions
import dev.zerotermux.runtime.ElfArchitecture
import dev.zerotermux.runtime.data.TermuxBootstrap
import dev.zerotermux.server.data.McpBackupDownloadRoute
import dev.zerotermux.server.data.McpBackupStaging
import dev.zerotermux.server.data.McpBackupUploadRoute
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The environment operations MCP exposes, read from and applied to the same
 * [EnvironmentBackend] the home page uses. Operation implementations stay thin here:
 * lifecycle rules belong to the backend so the interface and MCP cannot diverge.
 */
internal class AppMcpEnvironmentOps(
    private val backend: EnvironmentBackend,
    private val distributionName: (Distribution) -> String,
    private val catalogState: () -> CatalogState,
    private val localeTag: String,
    private val runtimeChecks: suspend () -> RuntimeChecks,
    private val pluginRuntimeContributions: () -> List<PluginRuntimeContribution>,
    private val cloneEnvironment: suspend (LinuxEnvironment, String?) -> EnvironmentClone,
    private val filesDir: File,
    private val exporter: EnvironmentExporter,
    private val deviceArch: () -> ElfArchitecture,
    private val pinnedBootstrap: () -> TermuxBootstrap.Release?,
    private val restoreTermuxBackup: (id: Long, archive: File, compression: String, entryPrefix: String) -> Unit,
    private val installBootstrapArchive: (id: Long, archive: File) -> Unit,
    private val exports: McpBackupStaging = McpBackupDownloadRoute.staging(filesDir),
    private val uploads: McpBackupStaging = McpBackupUploadRoute.staging(filesDir),
    private val backupPackingMessage: () -> String = { "Packing the backup" },
    private val backupPackedMessage: (String) -> String = { bytes -> "Packed $bytes" },
    private val backupCheckingMessage: () -> String = { "Checking the backup" },
) : McpEnvironmentOps {

    override suspend fun list(): McpOpResult<List<McpEnvironment>> {
        val snapshot = backend.snapshot.value
        return McpOpResult.Ok(
            snapshot.environments.map { environment ->
                environment.toMcp(sessionCount = snapshot.terminalsOf(environment.id).size)
            },
        )
    }

    override suspend fun details(id: Long): McpOpResult<McpEnvironmentDetails> {
        val snapshot = backend.snapshot.value
        val environment = snapshot.environments.firstOrNull { it.id == id }
            ?: return notFound(id)
        val sessions = snapshot.terminalsOf(id).map { session ->
            McpSessionRef(
                id = session.id.toString(),
                number = session.number,
                title = session.title,
                runningProgram = session.runningProgram,
            )
        }
        return McpOpResult.Ok(
            McpEnvironmentDetails(
                environment = environment.toMcp(sessionCount = sessions.size),
                declaredRuntimes = environment.declaredRuntimes
                    ?.sortedBy { it.ordinal }
                    ?.map { it.wireName }
                    .orEmpty(),
                osId = environment.osRelease?.id?.ifEmpty { null },
                osPrettyName = null,
                loginShell = backend.loginShell(id),
                availableShells = backend.availableShells(id),
                exportable = environment.runtime.exportable,
                sessions = sessions,
                startedAt = environment.startedAt,
            ),
        )
    }

    override suspend fun catalog(): McpOpResult<List<McpCatalogEntry>> {
        val ready = catalogState() as? CatalogState.Ready
            ?: return McpOpResult.Failed(McpToolError.Failed(McpFailReason.Unavailable))
        return McpOpResult.Ok(ready.catalog.rootfsItems().map { it.toMcp() })
    }

    override suspend fun runtimes(): McpOpResult<List<McpRuntimeOption>> {
        val checks = runtimeChecks()
        val builtIns = ROOTFS_RUNTIMES.map { runtime ->
            val support = checks.of(runtime)
            if (support == RuntimeSupport.EnvironmentUnsupported) {
                error("environment-specific runtime support cannot appear in the creation choices")
            }
            McpRuntimeOption(
                runtime = runtime.wireName,
                support = support.wireName,
                managerName = (support as? RuntimeSupport.RootManagerGrantRequired)?.managerName,
            )
        }
        val plugins = pluginRuntimeContributions().map { contribution ->
            McpRuntimeOption(
                runtime = "plugin",
                ref = contribution.ref.wireName,
                name = contribution.name.resolve(localeTag),
                pluginName = contribution.pluginName.resolve(localeTag),
            )
        }
        return McpOpResult.Ok(builtIns + plugins)
    }

    override suspend fun start(id: Long): McpOpResult<Unit> {
        environment(id) ?: return notFound(id)
        backend.start(id, RegionCallOrigin.Mcp)
        return McpOpResult.Ok(Unit)
    }

    override suspend fun stop(id: Long): McpOpResult<Unit> {
        environment(id) ?: return notFound(id)
        backend.stop(id, RegionCallOrigin.Mcp)
        return McpOpResult.Ok(Unit)
    }

    override suspend fun repair(id: Long): McpOpResult<Unit> {
        environment(id) ?: return notFound(id)
        backend.repair(id)
        return McpOpResult.Ok(Unit)
    }

    override suspend fun create(spec: McpEnvironmentSpec): McpOpResult<Long> {
        val distribution = distributionOfId(spec.distribution)
            ?: return invalid("unknown distribution")
        val pluginRef = spec.pluginRuntime?.let { ref ->
            val parts = ref.split('/', limit = 2)
            if (parts.size != 2 || parts.any { it.isBlank() }) {
                return invalid("pluginRuntime must be <plugin id>/<runtime id>")
            }
            PluginRuntimeRef(parts[0], parts[1])
        }
        if (pluginRef != null && spec.runtime != McpRuntime.Plugin) {
            return invalid("runtime must be plugin when pluginRuntime is passed")
        }
        if (spec.runtime == McpRuntime.Plugin && pluginRef == null) {
            return invalid("pluginRuntime is required for the plugin runtime")
        }
        if (pluginRef != null && pluginRuntimeContributions().none { it.ref == pluginRef }) {
            return invalid("unknown plugin runtime")
        }

        val nativeTermux = distribution == Distribution.Termux
        var declaredRuntimes: Set<RuntimeKind>? = null
        var source: RootfsSource? = null
        if (nativeTermux) {
            if (spec.rootfsItemId != null) return invalid("termux does not take a rootfsItemId")
        } else {
            val ready = catalogState() as? CatalogState.Ready
                ?: return McpOpResult.Failed(McpToolError.Failed(McpFailReason.Unavailable))
            val items = ready.catalog.rootfsItems()
            val item = if (spec.rootfsItemId != null) {
                items.firstOrNull { it.id == spec.rootfsItemId }
                    ?: return invalid("unknown rootfsItemId")
            } else {
                val forDistribution = items.filter {
                    (distributionOfId(it.distribution) ?: Distribution.Other) == distribution
                }
                forDistribution.firstOrNull { it.recommended }
                    ?: forDistribution.firstOrNull { it.origin == CatalogOrigin.Official }
                    ?: forDistribution.firstOrNull()
                    ?: return McpOpResult.Failed(McpToolError.Failed(McpFailReason.Unavailable))
            }
            declaredRuntimes = item.runtimes
            source = item.toSource()
        }

        val runtime = when {
            nativeTermux -> {
                if (spec.runtime != null && spec.runtime != McpRuntime.Termux) {
                    return invalid("termux environments only run on the termux runtime")
                }
                RuntimeKind.Termux
            }
            pluginRef != null -> RuntimeKind.Plugin
            spec.runtime != null -> when (spec.runtime) {
                McpRuntime.Avf -> return McpOpResult.Failed(McpToolError.Failed(McpFailReason.Unsupported))
                McpRuntime.PRoot -> RuntimeKind.PRoot
                McpRuntime.ChrootNg -> RuntimeKind.ChrootNg
                McpRuntime.Chroot -> RuntimeKind.Chroot
                McpRuntime.Termux -> return invalid("the termux runtime only runs termux environments")
                McpRuntime.Plugin -> RuntimeKind.Plugin
            }
            else -> defaultRuntime(runtimeChecks(), declaredRuntimes)
        }
        if (runtime.rootfs && !declaredRuntimes.allows(runtime)) {
            return invalid("the selected runtime is not declared by this rootfs")
        }
        val id = backend.createEnvironment(
            distribution = distribution,
            name = spec.name ?: distributionName(distribution),
            runtime = runtime,
            declaredRuntimes = declaredRuntimes,
            profileId = spec.profileId,
            rootfs = source,
            pluginRuntime = pluginRef,
        )
        return McpOpResult.Ok(id)
    }

    override suspend fun install(id: Long): McpOpResult<Unit> {
        environment(id) ?: return notFound(id)
        backend.install(id)
        return McpOpResult.Ok(Unit)
    }

    override suspend fun cancelInstall(id: Long): McpOpResult<Unit> {
        environment(id) ?: return notFound(id)
        backend.cancelInstall(id)
        return McpOpResult.Ok(Unit)
    }

    override suspend fun edit(id: Long, edit: McpEnvironmentEdit): McpOpResult<Unit> {
        val environment = environment(id) ?: return notFound(id)
        if (edit.name != null && edit.name.isBlank()) return invalid("name must not be blank")
        val targetRuntime = edit.runtime?.let { runtime ->
            when (runtime) {
                McpRuntime.Avf -> RuntimeKind.Avf
                McpRuntime.PRoot -> RuntimeKind.PRoot
                McpRuntime.ChrootNg -> RuntimeKind.ChrootNg
                McpRuntime.Chroot -> RuntimeKind.Chroot
                McpRuntime.Termux -> RuntimeKind.Termux
                McpRuntime.Plugin -> RuntimeKind.Plugin
            }
        }
        if (targetRuntime != null && targetRuntime != environment.runtime) {
            if (!targetRuntime.rootfs || !environment.runtime.rootfs) {
                return McpOpResult.Failed(
                    McpToolError.Failed(McpFailReason.Unsupported, "runtime cannot be changed"),
                )
            }
            if (!backend.setRuntime(id, targetRuntime)) {
                return McpOpResult.Failed(
                    McpToolError.Failed(McpFailReason.Unavailable, "runtime could not be changed"),
                )
            }
        }
        edit.name?.let { backend.rename(id, it) }
        edit.profileId?.let { profileId -> backend.setProfile(id, profileId.takeIf { it.isNotEmpty() }) }
        return McpOpResult.Ok(Unit)
    }

    override suspend fun delete(id: Long): McpOpResult<Unit> {
        environment(id) ?: return notFound(id)
        if (!backend.delete(id)) return deleteFailed()
        return McpOpResult.Ok(Unit)
    }

    override suspend fun deleteAll(ids: Set<Long>): McpOpResult<Unit> {
        if (ids.isEmpty()) return invalid("environmentIds must not be empty")
        ids.firstOrNull { environment(it) == null }?.let { return notFound(it) }
        if (!backend.deleteAll(ids)) return deleteFailed()
        return McpOpResult.Ok(Unit)
    }

    override suspend fun clone(id: Long, name: String?): McpOpResult<Long> {
        val environment = environment(id) ?: return notFound(id)
        val result = cloneEnvironment(environment, name?.trim()?.takeIf { it.isNotEmpty() })
        return when (result.outcome) {
            EnvironmentClone.Outcome.Cloned -> result.environmentId?.let { McpOpResult.Ok(it) }
                ?: McpOpResult.Failed(McpToolError.Failed(McpFailReason.Unknown, "clone finished without an environment id"))
            EnvironmentClone.Outcome.NeedsStop -> McpOpResult.Failed(
                McpToolError.Failed(McpFailReason.Busy, "stop the environment before cloning it"),
            )
            EnvironmentClone.Outcome.Unsupported -> McpOpResult.Failed(
                McpToolError.Failed(McpFailReason.Unsupported),
            )
            EnvironmentClone.Outcome.NoSpace -> McpOpResult.Failed(
                McpToolError.Failed(McpFailReason.Io, "not enough free space"),
            )
            EnvironmentClone.Outcome.IoFailed -> McpOpResult.Failed(
                McpToolError.Failed(McpFailReason.Io, "clone failed"),
            )
            EnvironmentClone.Outcome.Cancelled -> McpOpResult.Failed(
                McpToolError.Failed(McpFailReason.Unknown, "clone was cancelled"),
            )
        }
    }

    override suspend fun export(id: Long, progress: McpProgressSink?): McpOpResult<McpEnvironmentExport> {
        val environment = environment(id) ?: return notFound(id)
        // A live filesystem cannot be packed consistently; the batch export skips the
        // same states before it even creates a document.
        if (environment.status == EnvironmentStatus.Running ||
            environment.status == EnvironmentStatus.Starting
        ) {
            return McpOpResult.Failed(
                McpToolError.Failed(McpFailReason.Busy, "stop the environment before exporting it"),
            )
        }
        if (exporter.exporting(id)) {
            return McpOpResult.Failed(
                McpToolError.Failed(McpFailReason.Busy, "an export of this environment is already running"),
            )
        }
        val displayName = environment.customName ?: distributionName(environment.distribution)
        return try {
            withContext(Dispatchers.IO) { packExport(environment, displayName, progress) }
        } catch (_: IOException) {
            McpOpResult.Failed(McpToolError.Failed(McpFailReason.Io, "the backup file could not be staged"))
        }
    }

    private suspend fun packExport(
        environment: LinuxEnvironment,
        displayName: String,
        progress: McpProgressSink?,
    ): McpOpResult<McpEnvironmentExport> {
        val id = environment.id
        if (!exporter.canExport(environment, displayName)) {
            return McpOpResult.Failed(McpToolError.Failed(McpFailReason.Unsupported))
        }
        val staged = exports.createFile()
        var published = false
        try {
            progress?.report(McpProgress(null, backupPackingMessage()))
            val ok = coroutineScope {
                // packedBytes is the only figure the pack publishes and the archive's final
                // size is unknown up front, so progress reports bytes without a fraction.
                val reporter = progress?.let { sink ->
                    launch {
                        exporter.states.collect { states ->
                            (states[id] as? ExportJob.Running)?.let { running ->
                                sink.report(McpProgress(null, backupPackedMessage(formatBytes(running.packedBytes))))
                            }
                        }
                    }
                }
                try {
                    exporter.export(
                        environment = environment,
                        displayName = displayName,
                        openOutput = { FileOutputStream(staged) },
                        deleteOutput = { staged.delete() },
                    )
                } finally {
                    reporter?.cancel()
                }
            }
            if (ok) {
                val size = Files.size(staged.toPath())
                val entry = exports.publish(staged, backupFilename("$id-$displayName", environment.runtime))
                published = true
                // The wire's fileName identifies this download. The route supplies the
                // suggested display name separately in Content-Disposition.
                return McpOpResult.Ok(McpEnvironmentExport(entry.token + McpBackupDownloadRoute.TICKET_SUFFIX, size))
            }
            val failed = exporter.states.value[id] as? ExportJob.Failed
            val (reason, detail) = when (failed?.reason) {
                ExportJob.Reason.Unsupported -> McpFailReason.Unsupported to null
                ExportJob.Reason.Pack -> McpFailReason.Unknown to "the backup pack failed"
                ExportJob.Reason.Io -> McpFailReason.Io to "the backup file could not be written"
                ExportJob.Reason.Cancelled -> McpFailReason.Unknown to "the export was cancelled"
                // A refused second export leaves no Failed state of its own; the job map
                // still holding one means this call lost the race.
                null -> if (exporter.exporting(id)) {
                    McpFailReason.Busy to "an export of this environment is already running"
                } else {
                    McpFailReason.Unknown to "the export failed"
                }
            }
            return McpOpResult.Failed(McpToolError.Failed(reason, detail))
        } finally {
            if (!published) Files.deleteIfExists(staged.toPath())
        }
    }

    override suspend fun import(source: McpImportSource, progress: McpProgressSink?): McpOpResult<Long> {
        val customName = source.name?.takeIf { it.isNotBlank() }
        if (source.path.startsWith(McpBackupUploadRoute.PATH_PREFIX)) {
            return importUpload(source.path.removePrefix(McpBackupUploadRoute.PATH_PREFIX), customName, progress)
        }
        val requested = File(source.path)
        val file = try {
            (if (requested.isAbsolute) requested else File(filesDir, source.path)).canonicalFile
        } catch (_: IOException) {
            return invalid("path does not name a readable location")
        }
        val root = filesDir.canonicalFile
        if (!file.path.startsWith(root.path + File.separator)) {
            return invalid("path must name a file inside the app's storage")
        }
        // The transfer directories are private to the ticket registry, including when
        // a caller uses a symlink or a different spelling of the same path.
        if (listOf(exports.directory, uploads.directory).any { file.toPath().startsWith(it.canonicalFile.toPath()) }) {
            return invalid("use an upload ticket to import an uploaded backup")
        }
        if (!file.isFile) return invalid("the backup file does not exist")
        if (file.length() == 0L) return invalid("the backup file is empty")
        return inspectAndImport(file, customName, progress) { file }
    }

    private suspend fun importUpload(
        token: String,
        customName: String?,
        progress: McpProgressSink?,
    ): McpOpResult<Long> =
        withContext(Dispatchers.IO) {
            val entry = uploads.reserve(token)
                ?: return@withContext invalid("the upload ticket is invalid, expired or in use")
            var handedOff = false
            var handedOffFile: File? = null
            try {
                inspectAndImport(entry.file, customName, progress) {
                    // The installer owns the archive after handoff. Register the handoff
                    // under PickedBackups' sweep lock before moving so a concurrent sweep
                    // cannot delete the file before the environment record or claim lands.
                    val pickedDir = PickedBackups.dir(filesDir).canonicalFile.toPath()
                    Files.createDirectories(pickedDir)
                    val target = pickedDir.resolve("mcp-${entry.file.name}").toFile()
                    PickedBackups.beginHandoff(target)
                    handedOffFile = target
                    Files.move(entry.file.toPath(), target.toPath())
                    handedOff = true
                    target
                }
            } catch (_: IOException) {
                refused(McpFailReason.Io, "the uploaded backup could not be staged for import")
            } finally {
                handedOffFile?.let(PickedBackups::endHandoff)
                uploads.finish(entry, consumed = handedOff)
            }
        }

    private suspend fun inspectAndImport(
        file: File,
        customName: String?,
        progress: McpProgressSink?,
        handOff: () -> File,
    ): McpOpResult<Long> {
        progress?.report(McpProgress(null, backupCheckingMessage()))
        val job = coroutineContext
        val (compression, inspection) = try {
            withContext(Dispatchers.IO) {
                val compression = BackupProbe.detectCompression(file)
                val inspection = BackupProbe.probe(
                    file,
                    compression,
                    deviceArch(),
                    bootstrap = pinnedBootstrap(),
                ) {
                    if (!job.isActive) throw CancellationException()
                }
                compression to inspection
            }
        } catch (_: IOException) {
            return McpOpResult.Failed(
                McpToolError.Failed(McpFailReason.Io, "the backup file could not be read"),
            )
        }
        return when (inspection) {
            BackupInspection.Unsupported -> refused(
                McpFailReason.Unsupported, "the file is not a backup this app can import",
            )
            BackupInspection.Unreadable -> refused(
                McpFailReason.Io, "the file could not be read; it may be damaged",
            )
            BackupInspection.NoSpace -> refused(
                McpFailReason.Io, "there is not enough storage space for the file",
            )
            is BackupInspection.ArchMismatch -> refused(
                McpFailReason.Unsupported,
                "the backup's ${inspection.packageArch.name.lowercase()} binaries do not run " +
                    "on this ${inspection.deviceArch.name.lowercase()} device",
            )
            BackupInspection.BootstrapMismatch -> refused(
                McpFailReason.Unsupported,
                "the bootstrap archive is not the release this app accepts",
            )
            is BackupInspection.Distro -> importDistro(inspection, customName, handOff)
            is BackupInspection.TermuxEnv ->
                importTermuxEnv(customName ?: inspection.name, handOff(), compression, inspection.entryPrefix)
            is BackupInspection.Bootstrap -> importBootstrap(customName, handOff())
        }
    }

    /**
     * The creation screen's distro path: the record carries the archive as its file://
     * rootfs source and the backend starts the install itself.
     */
    private suspend fun importDistro(
        inspection: BackupInspection.Distro,
        customName: String?,
        handOff: () -> File,
    ): McpOpResult<Long> {
        val runtime = inspection.runtime ?: defaultRuntime(runtimeChecks(), null)
        val file = handOff()
        val id = backend.createEnvironment(
            distribution = inspection.distribution,
            name = uniqueImportName(customName ?: inspection.name ?: distributionName(inspection.distribution)),
            runtime = runtime,
            declaredRuntimes = null,
            profileId = null,
            rootfs = inspection.toSource(file),
            pluginRuntime = null,
        )
        return McpOpResult.Ok(id)
    }

    /**
     * The picker's Termux restore: a new Termux environment whose prefix the backup's
     * usr/home trees replace; the job reports on the environment's own install state.
     */
    private fun importTermuxEnv(
        name: String?,
        file: File,
        compression: String,
        entryPrefix: String,
    ): McpOpResult<Long> {
        val id = backend.createEnvironment(
            distribution = Distribution.Termux,
            name = uniqueImportName(name ?: distributionName(Distribution.Termux)),
            runtime = RuntimeKind.Termux,
            declaredRuntimes = null,
            profileId = null,
            rootfs = null,
            pluginRuntime = null,
        )
        // Claimed before the job queues, like the picker flow: the file must survive until
        // the restore claims it for itself.
        PickedBackups.claimTermux(id, file)
        restoreTermuxBackup(id, file, compression, entryPrefix)
        return McpOpResult.Ok(id)
    }

    /** A verified bootstrap archive installs a fresh Termux environment from the file. */
    private fun importBootstrap(customName: String?, file: File): McpOpResult<Long> {
        val id = backend.createEnvironment(
            distribution = Distribution.Termux,
            name = uniqueImportName(customName ?: distributionName(Distribution.Termux)),
            runtime = RuntimeKind.Termux,
            declaredRuntimes = null,
            profileId = null,
            rootfs = null,
            pluginRuntime = null,
        )
        PickedBackups.claimTermux(id, file)
        installBootstrapArchive(id, file)
        return McpOpResult.Ok(id)
    }

    /** The creation screen's rule: a taken name gets " (2)", " (3)", … appended. */
    private fun uniqueImportName(base: String): String {
        val plain = base.plainText()
        val taken = backend.snapshot.value.environments
            .map { (it.customName ?: distributionName(it.distribution)).plainText() }
            .toSet()
        if (plain !in taken) return plain
        return generateSequence(2) { it + 1 }.map { "$plain ($it)" }.first { it !in taken }
    }

    private fun <T> refused(reason: McpFailReason, detail: String): McpOpResult<T> =
        McpOpResult.Failed(McpToolError.Failed(reason, detail))

    private fun environment(id: Long): LinuxEnvironment? =
        backend.snapshot.value.environments.firstOrNull { it.id == id }

    private fun Catalog.rootfsItems(): List<RootfsItem> =
        items.filterIsInstance<RootfsItem>().filter { DEVICE_ARCH in it.arch }

    private fun RootfsItem.toMcp(): McpCatalogEntry = McpCatalogEntry(
        id = id,
        name = name.resolve(localeTag),
        summary = summary.resolve(localeTag),
        distribution = distribution,
        release = release,
        sizeBytes = size,
        installedSizeBytes = installedSize,
        recommended = recommended,
        origin = when (origin) {
            CatalogOrigin.Official -> "official"
            CatalogOrigin.Community -> "community"
        },
    )

    private fun LinuxEnvironment.toMcp(sessionCount: Int): McpEnvironment = McpEnvironment(
        id = id,
        name = customName ?: distributionName(distribution),
        distribution = rootfs?.distribution ?: distribution.wireName,
        runtime = runtime.wireName,
        status = status.wireName,
        storage = storageBytes?.let(::formatBytes),
        profileId = profileId,
        rootfsItemId = rootfs?.itemId,
        install = install?.wireName,
        failure = failure?.wireName,
        lastUsedAt = lastUsedAt,
        sessionCount = sessionCount,
    )

    private fun <T> invalid(detail: String): McpOpResult<T> =
        McpOpResult.Failed(McpToolError.Failed(McpFailReason.InvalidArgument, detail))

    private fun <T> deleteFailed(): McpOpResult<T> =
        McpOpResult.Failed(McpToolError.Failed(McpFailReason.Io, "environment could not be deleted"))

    private fun <T> notFound(id: Long): McpOpResult<T> =
        McpOpResult.Failed(McpToolError.NotFound("environment $id"))

    companion object {
        /** The process-wide implementation over the one backend the interface uses. */
        fun create(context: Context): AppMcpEnvironmentOps {
            val app = context.applicationContext
            return AppMcpEnvironmentOps(
                backend = EnvironmentListing.backend(app),
                distributionName = { distribution -> app.getString(distribution.label) },
                catalogState = { CatalogRepositories.repository(app).state.value },
                localeTag = app.resources.configuration.locales[0]?.toLanguageTag() ?: "en",
                runtimeChecks = { RuntimeProbes.probe(app).checksNow() },
                pluginRuntimeContributions = {
                    PluginHosts.store(app).plugins.value.runtimeContributions(enabledOnly = true)
                },
                cloneEnvironment = { environment, name ->
                    EnvironmentClones.cloner(app).clone(environment, name)
                },
                filesDir = app.filesDir,
                exporter = EnvironmentExports.exporter(app),
                deviceArch = { EnvironmentExports.deviceArchProbe(app) },
                pinnedBootstrap = { TermuxBootstrap.load(app.assets) },
                restoreTermuxBackup = { id, archive, compression, entryPrefix ->
                    BackupImportJobs.imports(app).importTermux(id, archive, compression, entryPrefix)
                },
                installBootstrapArchive = { id, archive ->
                    TermuxInstalls.installer(app).installFromFile(id, archive)
                },
                backupPackingMessage = { app.getString(R.string.mcp_progress_packing_backup) },
                backupPackedMessage = { bytes -> app.getString(R.string.mcp_progress_packed_bytes, bytes) },
                backupCheckingMessage = { app.getString(R.string.mcp_progress_checking_backup) },
            )
        }
    }
}

private val RuntimeKind.wireName: String
    get() = when (this) {
        RuntimeKind.Avf -> "avf"
        RuntimeKind.PRoot -> "proot"
        RuntimeKind.ChrootNg -> "chroot-ng"
        RuntimeKind.Chroot -> "chroot"
        RuntimeKind.Termux -> "termux"
        RuntimeKind.Plugin -> "plugin"
    }

private val Distribution.wireName: String
    get() = when (this) {
        Distribution.OpenSuse -> "opensuse"
        Distribution.OpenEuler -> "openeuler"
        else -> name.lowercase()
    }

private val EnvironmentStatus.wireName: String get() = name.lowercase()

private val RootfsInstall.wireName: String?
    get() = when (this) {
        RootfsInstall.Idle, RootfsInstall.Installed -> null
        is RootfsInstall.Installing -> "installing"
        is RootfsInstall.Interrupted -> "interrupted"
        is RootfsInstall.Failed -> "failed"
    }

private val PluginRuntimeRef.wireName: String get() = "$pluginId/$runtimeId"

private val RuntimeSupport.wireName: String
    get() = when (this) {
        RuntimeSupport.Supported -> "supported"
        RuntimeSupport.Checking -> "checking"
        RuntimeSupport.Unasked -> "unasked"
        RuntimeSupport.RootRefused -> "root_refused"
        RuntimeSupport.RootFailed -> "root_failed"
        is RuntimeSupport.RootManagerGrantRequired -> "grant_required"
        RuntimeSupport.NotRooted -> "not_rooted"
        RuntimeSupport.DeviceUnsupported -> "device_unsupported"
        RuntimeSupport.EnvironmentUnsupported ->
            error("environment-specific runtime support cannot appear in the creation choices")
    }

private val EnvironmentFailure.wireName: String
    get() = when (this) {
        is EnvironmentFailure.RuntimeCheck -> "runtime_check"
        EnvironmentFailure.Install.NoNetwork -> "install_no_network"
        EnvironmentFailure.Install.Download -> "install_download"
        EnvironmentFailure.Install.Verify -> "install_verify"
        EnvironmentFailure.Install.Space -> "install_space"
        EnvironmentFailure.Install.Files -> "install_files"
        EnvironmentFailure.Install.AppUpdateRequired -> "install_app_update_required"
        EnvironmentFailure.PluginUnavailable -> "plugin_unavailable"
        is EnvironmentFailure.PluginScript -> "plugin_script"
        is EnvironmentFailure.BlockedByPlugin -> "blocked_by_plugin"
        EnvironmentFailure.Storage -> "storage"
        EnvironmentFailure.Delete.Sessions -> "delete_sessions"
        EnvironmentFailure.Delete.Mounts -> "delete_mounts"
        EnvironmentFailure.Delete.Files -> "delete_files"
    }
