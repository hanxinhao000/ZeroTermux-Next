package dev.zerotermux.environment.ui

import dev.zerotermux.common.pageBackward
import dev.zerotermux.common.FormActions
import dev.zerotermux.common.rowBleed
import dev.zerotermux.common.pageForward
import androidx.compose.foundation.background
import android.net.Uri
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.FilterChip
import androidx.compose.runtime.key
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.zerotermux.environment.BackupInspection
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import dev.zerotermux.environment.EnvironmentCreation
import dev.zerotermux.environment.ProbedBackup
import dev.zerotermux.environment.toSource
import kotlinx.coroutines.launch
import dev.zerotermux.R
import dev.zerotermux.common.CenteredList
import dev.zerotermux.common.EmptyState
import dev.zerotermux.common.FieldLabel
import dev.zerotermux.common.ActionIconButton
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.AppActionRow
import dev.zerotermux.common.AppIcon
import dev.zerotermux.common.AppTopBar
import dev.zerotermux.common.Reveal
import dev.zerotermux.common.SHORT_UI_TRANSITION_MS
import dev.zerotermux.common.StateSwap
import dev.zerotermux.common.SearchField
import dev.zerotermux.common.SectionHeading
import dev.zerotermux.common.CheckRow
import dev.zerotermux.common.facts
import dev.zerotermux.common.keepTogether
import dev.zerotermux.common.plainText
import dev.zerotermux.common.stringResource
import dev.zerotermux.catalog.CatalogState
import dev.zerotermux.environment.CatalogRootfs
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.PackageOrigin
import dev.zerotermux.environment.PluginRuntimeRef
import dev.zerotermux.environment.RootfsInstall
import dev.zerotermux.environment.RootfsSource
import dev.zerotermux.environment.ROOTFS_RUNTIMES
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.RuntimeProfileActions
import dev.zerotermux.environment.allows
import dev.zerotermux.environment.defaultRuntime
import dev.zerotermux.environment.RuntimeChecks
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.environment.label
import dev.zerotermux.report.ProblemReportDraft
import dev.zerotermux.report.installReportDraft
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.flow.StateFlow
import androidx.compose.foundation.layout.WindowInsets
import dev.zerotermux.common.appSystemBars

private enum class CreationStage { Sources, CloudCatalog, LocalFile, Review, Transfer }
private enum class CreationSource { Cloud, Local }
private enum class CatalogFilter(val label: Int) {
    All(R.string.filter_all), Official(R.string.origin_official), Community(R.string.origin_community),
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CreateEnvironmentScreen(
    onExit: () -> Unit,
    /** Whether debug tools let chroot environments move back; passed to the runtime choice. */
    chrootCanLeave: Boolean,
    /** Distribution, name, runtime, the runtimes the package declared (null for all), the profile,
     *  the catalog entry or inspected backup to install — null only for Termux environments —
     *  and the plugin runtime when [RuntimeKind.Plugin] was picked. It answers once the plugins'
     *  `environment.create` links had their say: the new id, or the plugin that stopped it. */
    onCreate: suspend (Distribution, String, RuntimeKind, Set<RuntimeKind>?, String?, RootfsSource?, PluginRuntimeRef?) -> EnvironmentCreation,
    onAddTermux: () -> Unit,
    onStart: (Long) -> Unit,
    /** Resumes a catalog install that failed; the environment card's Start does the same. */
    onResumeInstall: (Long) -> Unit,
    /** Stops a catalog install; the environment and its partial download stay for a retry. */
    onCancelInstall: (Long) -> Unit,
    /** Copies the picked backup into the app's storage and classifies it; null when unreadable. */
    probeBackup: suspend (Uri) -> ProbedBackup,
    /** Restores a Termux backup into a new environment with the given name. */
    onImportTermux: (ProbedBackup, String) -> Unit = { _, _ -> },
    /** Installs a new Termux environment from a picked bootstrap archive. */
    onInstallBootstrap: (ProbedBackup, String) -> Unit = { _, _ -> },
    checks: RuntimeChecks,
    /** Asks for root when the chroot option is picked while unasked or refused. */
    onRequestRoot: () -> Unit = {},
    profiles: List<RuntimeProfile>,
    profileUsage: Map<String, Int>,
    /** Null while the saved profiles cannot be read: the picker then only chooses. */
    profileActions: RuntimeProfileActions?,
    /** Packages offered for download, already limited to ones this device can run. */
    catalog: List<CatalogRootfs>,
    /** Where the download-site catalog stands; [CatalogState.Unconfigured] hides the entry. */
    catalogState: CatalogState,
    /** False when the build has no download sites: the cloud source is not offered at all. */
    catalogConfigured: Boolean,
    onRefreshCatalog: () -> Unit,
    /** Install progress per environment id, for packages that really download. */
    installStates: StateFlow<Map<Long, RootfsInstall>>,
    /** Plugin-provided runtimes offered next to the built-in ones; only real packages can use them. */
    pluginRuntimes: List<PluginRuntimeOption> = emptyList(),
    /** Receives the failure's report draft when a transfer fails; null hides the report entry. */
    onSendReport: ((ProblemReportDraft) -> Unit)? = null,
    initialDistribution: Distribution? = null,
    existingNames: List<String> = emptyList(),
    createdProfileId: String? = null,
    onConsumedCreatedProfile: () -> Unit = {},
    onEditProfile: ((id: String, runtime: RuntimeKind?) -> Unit)? = null,
) {
    // A second copy of the same distribution gets a numbered name up front, so two rows never look identical.
    fun uniqueName(text: String): String {
        val base = text.plainText()
        val taken = existingNames.map { it.plainText() }
        if (base !in taken) return base
        return generateSequence(2) { it + 1 }.map { "$base ($it)" }.first { it !in taken }
    }
    // A distribution chosen elsewhere starts from its recommended package, else its official one.
    val initialPackage = initialDistribution?.let { wanted ->
        catalog.firstOrNull { it.recommended && it.distribution == wanted }
            ?: catalog.firstOrNull { it.origin == PackageOrigin.Official && it.distribution == wanted }
    }
    val initialName = initialPackage?.let { uniqueName(it.name) }.orEmpty()
    var stage by rememberSaveable {
        mutableStateOf(if (initialPackage != null) CreationStage.Review else CreationStage.Sources)
    }
    var packageId by rememberSaveable { mutableStateOf(initialPackage?.id) }
    val chosenPackage = catalog.firstOrNull { it.id == packageId }
    var query by rememberSaveable { mutableStateOf("") }
    var catalogFilter by rememberSaveable { mutableStateOf(CatalogFilter.All) }
    var source by rememberSaveable { mutableStateOf(CreationSource.Cloud) }
    // An imported backup carries no declaration yet, so every runtime stays open for it.
    val declaredRuntimes = chosenPackage?.takeIf { source == CreationSource.Cloud }?.runtimes
    var distribution by rememberSaveable { mutableStateOf(initialPackage?.distribution ?: Distribution.Debian) }
    var name by rememberSaveable { mutableStateOf(initialName) }
    var profileId by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(createdProfileId) {
        if (createdProfileId != null) {
            profileId = createdProfileId
            onConsumedCreatedProfile()
        }
    }
    // A runtime picked for a package exported under chroot, waiting for the warning to be confirmed.
    var leavingChrootFor by rememberSaveable { mutableStateOf<RuntimeKind?>(null) }
    // The first runtime the package allows that this device can run.
    var runtime by rememberSaveable {
        mutableStateOf(defaultRuntime(checks, initialPackage?.runtimes))
    }
    // The picked plugin runtime as "pluginId/runtimeId" — saveable, since the ref itself is not.
    var pluginRuntimeKey by rememberSaveable { mutableStateOf<String?>(null) }
    val pickedPluginRuntime = pluginRuntimeKey?.let {
        val parts = it.split('/', limit = 2)
        if (parts.size == 2) PluginRuntimeRef(pluginId = parts[0], runtimeId = parts[1]) else null
    }
    var filename by rememberSaveable { mutableStateOf("") }
    // Why the picked file cannot be used, said in the terms of its remedy: another file, a
    // good copy of the same one, or free space.
    var fileProblem by rememberSaveable { mutableStateOf<PickedFileProblem?>(null) }
    // An arch mismatch is its own refusal: the package's binaries cannot run here.
    var archMismatch by remember { mutableStateOf<Pair<String, String>?>(null) }
    // The probed distro import: its RootfsSource is built at startTransfer from the staged copy.
    var probedDistro by remember { mutableStateOf<ProbedBackup?>(null) }
    // The probed Termux backup; startTransfer hands it to the restore and leaves.
    var probedTermux by remember { mutableStateOf<ProbedBackup?>(null) }
    // The probed bootstrap archive; startTransfer hands it to the file install and leaves.
    var probedBootstrap by remember { mutableStateOf<ProbedBackup?>(null) }
    // A legacy backup carrying both a distro and a Termux tree offers the Termux half as a
    // second, optional restore; unchecked by default because the distro is the point.
    var alsoTermux by rememberSaveable { mutableStateOf(false) }
    var reading by remember { mutableStateOf(false) }
    var probeJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var createdId by rememberSaveable { mutableStateOf<Long?>(null) }
    // A plugin stopped the creation; the review says which and why, and the person may change the name or retry.
    var blocked by remember { mutableStateOf<EnvironmentCreation.Blocked?>(null) }
    var creating by remember { mutableStateOf(false) }
    // Sizes are remembered for the same reason: chosenPackage can be null while the catalog
    // reloads after a restore.
    var packageSizeMb by rememberSaveable { mutableIntStateOf(initialPackage?.let { sizeMb(it.sizeBytes) } ?: 0) }
    var installedSizeMb by rememberSaveable { mutableIntStateOf(initialPackage?.let { sizeMb(it.installedSizeBytes) } ?: 0) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    // acceptProbed resolves fallback names outside composition; a plain LocalContext misses
    // configuration changes, so resource reads go through a context that tracks them.
    val configuration = LocalConfiguration.current
    val localizedContext = remember(context, configuration) {
        context.createConfigurationContext(configuration)
    }
    val selectedName = chosenPackage?.takeIf { source == CreationSource.Cloud }?.name
        ?: stringResource(distribution.label)
    /** The distribution id a report carries: the catalog's when there is one. */
    val reportDistribution = chosenPackage?.source?.distribution ?: distribution.name.lowercase()

    fun acceptProbed(probed: ProbedBackup) {
        fileProblem = null
        archMismatch = null
        probedDistro = null
        probedTermux = null
        probedBootstrap = null
        alsoTermux = false
        when (val inspection = probed.inspection) {
            is BackupInspection.Distro -> {
                source = CreationSource.Local
                distribution = inspection.distribution
                name = uniqueName(inspection.name ?: localizedContext.getString(inspection.distribution.label))
                filename = probed.displayName
                installedSizeMb = sizeMb(inspection.installedSize)
                runtime = inspection.runtime ?: defaultRuntime(checks, declaredRuntimes)
                probedDistro = probed
                stage = CreationStage.Review
            }
            is BackupInspection.TermuxEnv -> {
                // A Termux backup restores into the single Termux environment; the review
                // page's confirm kicks the import and leaves for the environment list.
                source = CreationSource.Local
                distribution = Distribution.Termux
                name = uniqueName(inspection.name ?: localizedContext.getString(Distribution.Termux.label))
                filename = probed.displayName
                probedTermux = probed
                stage = CreationStage.Review
            }
            is BackupInspection.Bootstrap -> {
                // The pinned bootstrap archive installs a fresh native Termux environment
                // from this file; like a Termux backup there is nothing else to configure.
                source = CreationSource.Local
                distribution = Distribution.Termux
                name = uniqueName(localizedContext.getString(Distribution.Termux.label))
                filename = probed.displayName
                probedBootstrap = probed
                stage = CreationStage.Review
            }
            BackupInspection.BootstrapMismatch -> fileProblem = PickedFileProblem.BootstrapMismatch
            is BackupInspection.ArchMismatch -> {
                archMismatch = inspection.packageArch.name.lowercase() to
                    inspection.deviceArch.name.lowercase()
            }
            BackupInspection.Unsupported -> fileProblem = PickedFileProblem.Unsupported
            BackupInspection.Unreadable -> fileProblem = PickedFileProblem.Unreadable
            BackupInspection.NoSpace -> fileProblem = PickedFileProblem.NoSpace
        }
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            probeJob?.cancel()
            reading = true
            fileProblem = null
            archMismatch = null
            probeJob = scope.launch {
                try {
                    val probed = probeBackup(uri)
                    if (stage == CreationStage.LocalFile) acceptProbed(probed)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } finally {
                    reading = false
                    probeJob = null
                }
            }
        }
    }

    fun goBack() {
        when (stage) {
            CreationStage.Sources, CreationStage.Transfer -> onExit()
            CreationStage.CloudCatalog, CreationStage.LocalFile -> stage = CreationStage.Sources
            CreationStage.Review -> stage = if (source == CreationSource.Cloud) CreationStage.CloudCatalog
                else CreationStage.LocalFile
        }
    }

    fun cancelTransfer() {
        createdId?.let(onCancelInstall)
        goBack()
    }

    fun startTransfer() {
        // A Termux backup goes straight to its restore; there is no environment to create.
        probedTermux?.let {
            onImportTermux(it, name)
            onExit()
            return
        }
        // A bootstrap archive likewise goes straight to its file install.
        probedBootstrap?.let {
            onInstallBootstrap(it, name)
            onExit()
            return
        }
        // The picked package can vanish while the catalog reloads; send the user back to
        // pick again rather than creating an environment with nothing to install.
        if (source == CreationSource.Cloud && chosenPackage == null) {
            stage = CreationStage.CloudCatalog
            return
        }
        val inspection = (probedDistro?.inspection as? BackupInspection.Distro)
        val packageSource = chosenPackage?.takeIf { source == CreationSource.Cloud }?.source
            ?: inspection?.toSource(probedDistro!!.file)
        if (packageSource == null) {
            stage = CreationStage.Review
            return
        }
        // Plugin runtimes only exist where real files land: a catalog download or an imported package.
        val pluginRuntime = pickedPluginRuntime
        val effectiveRuntime = if (pluginRuntime != null) RuntimeKind.Plugin else runtime
        // The environment exists before its install does; the progress below is the install's.
        if (creating) return
        creating = true
        blocked = null
        scope.launch {
            try {
                when (val made = onCreate(
                    distribution, name, effectiveRuntime, declaredRuntimes, profileId, packageSource, pluginRuntime,
                )) {
                    is EnvironmentCreation.Blocked -> blocked = made
                    is EnvironmentCreation.Created -> {
                        createdId = made.id
                        // The same archive still holds the Termux tree; its restore runs alongside the
                        // distro install and reports on the Termux environment's own card.
                        // That Termux environment has no name field of its own, so it takes the default.
                        if (alsoTermux) probedDistro?.let {
                            onImportTermux(it, uniqueName(localizedContext.getString(Distribution.Termux.label)))
                        }
                        stage = CreationStage.Transfer
                    }
                }
            } finally {
                creating = false
            }
        }
    }

    BackHandler(onBack = ::goBack)
    // The probed file does not survive process death; a restored Review would otherwise
    // fall through with no files behind it.
    LaunchedEffect(stage, source, probedDistro, probedTermux, probedBootstrap) {
        if (stage == CreationStage.Review && source == CreationSource.Local &&
            probedDistro == null && probedTermux == null && probedBootstrap == null
        ) {
            stage = CreationStage.LocalFile
        }
    }

    val installs by installStates.collectAsStateWithLifecycle()
    val install = createdId?.let { installs[it] } ?: RootfsInstall.Idle
    val heading = when (stage) {
        CreationStage.Sources -> R.string.create_environment_title
        CreationStage.CloudCatalog -> R.string.from_cloud
        CreationStage.LocalFile -> R.string.from_local
        CreationStage.Review -> R.string.confirm_environment
        CreationStage.Transfer -> when (install) {
            RootfsInstall.Installed -> R.string.environment_created
            is RootfsInstall.Failed -> R.string.install_failed_title
            else -> R.string.install_environment
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets.appSystemBars,
        topBar = {
            AppTopBar(
                title = stringResource(heading),
                navigationIcon = {
                    ActionIconButton(onClick = ::goBack) {
                        AppIcon(R.drawable.ic_back, description = stringResource(R.string.back))
                    }
                },
            )
        },
    ) { padding ->
        AnimatedContent(
            targetState = stage,
            // Steps move like pages: each one is a level deeper than the last.
            transitionSpec = { if (targetState.ordinal >= initialState.ordinal) pageForward() else pageBackward() },
            label = "creation step",
        ) { shownStage ->
        CenteredList(
            Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
                .padding(padding).consumeWindowInsets(padding),
        ) {
            when (shownStage) {
                CreationStage.Sources -> item(key = "sources") {
                    Column(Modifier.animateItem()) {
                        if (catalogConfigured) {
                            AppActionRow(
                                stringResource(R.string.from_cloud),
                                onClick = {
                                    source = CreationSource.Cloud
                                    stage = CreationStage.CloudCatalog
                                },
                                icon = R.drawable.ic_cloud_download,
                                supporting = stringResource(R.string.from_cloud_body),
                            )
                        }
                        AppActionRow(
                            stringResource(R.string.from_local),
                            onClick = {
                                source = CreationSource.Local
                                fileProblem = null
                                stage = CreationStage.LocalFile
                            },
                            icon = R.drawable.ic_file_import,
                            supporting = stringResource(R.string.from_local_body),
                        )
                        // Adding it downloads the bootstrap, which needs the download catalog; without
                        // one a bootstrap file is still importable above.
                        if (catalogConfigured) {
                            AppActionRow(
                                stringResource(R.string.termux_default_environment),
                                onClick = onAddTermux,
                                icon = R.drawable.ic_terminal,
                                supporting = stringResource(R.string.termux_default_body),
                            )
                        }
                    }
                }
                CreationStage.CloudCatalog -> {
                    item(key = "catalog-state") {
                        StateSwap(
                            targetState = catalogState,
                            contentKey = { it::class },
                            label = "catalog state",
                        ) { shownCatalog ->
                            when (shownCatalog) {
                                CatalogState.Loading -> {
                                    LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 8.dp))
                                }
                                CatalogState.Unreachable -> {
                                    // Plain text takes the rows' 16 dp inset, on the line of the catalog rows' text.
                                    Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Text(
                                            stringResource(R.string.catalog_unreachable),
                                            color = MaterialTheme.colorScheme.error,
                                        )
                                        ActionTextButton(onClick = onRefreshCatalog) {
                                            Text(stringResource(R.string.retry))
                                        }
                                    }
                                }
                                is CatalogState.Ready -> {
                                    shownCatalog.cachedAt?.let { writtenAt ->
                                        Text(
                                            stringResource(
                                                R.string.catalog_cached,
                                                DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
                                                    .format(Date(writtenAt)),
                                            ),
                                            modifier = Modifier.padding(horizontal = 16.dp),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                                CatalogState.Unconfigured -> Unit
                            }
                        }
                    }
                    item(key = "catalog-search") {
                        SearchField(
                            query = query,
                            onQueryChange = { query = it },
                            placeholder = stringResource(R.string.distribution_search),
                            modifier = Modifier.animateItem(),
                        )
                    }
                    item(key = "catalog-filters") {
                        FlowRow(
                            Modifier.animateItem().padding(vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            CatalogFilter.entries.forEach { option ->
                                FilterChip(
                                    selected = catalogFilter == option,
                                    onClick = { catalogFilter = option },
                                    label = { Text(stringResource(option.label)) },
                                )
                            }
                        }
                    }
                    if (catalog.isEmpty() && catalogState is CatalogState.Ready) {
                        item(key = "catalog-empty") {
                            Box(Modifier.animateItem().padding(vertical = 24.dp, horizontal = 16.dp)) {
                                EmptyState(
                                    icon = R.drawable.ic_cloud_download,
                                    title = stringResource(R.string.catalog_empty_title),
                                    body = stringResource(R.string.catalog_empty),
                                )
                            }
                        }
                    } else {
                        catalogRows(
                            catalog = catalog,
                            query = query,
                            filter = catalogFilter,
                        onPick = { pkg ->
                            packageId = pkg.id
                            packageSizeMb = sizeMb(pkg.sizeBytes)
                            installedSizeMb = sizeMb(pkg.installedSizeBytes)
                            runtime = defaultRuntime(checks, pkg.runtimes)
                            pluginRuntimeKey = null
                            profileId = null
                            distribution = pkg.distribution
                            name = uniqueName(pkg.name)
                            stage = CreationStage.Review
                        },
                        )
                    }
                }
                CreationStage.LocalFile -> item(key = "local-file") {
                    Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.local_import_preview), style = MaterialTheme.typography.bodyMedium)
                        archMismatch?.let { (pkg, dev) ->
                            Text(
                                stringResource(R.string.import_arch_mismatch, pkg, dev),
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        StateSwap(
                            targetState = fileProblem,
                            label = "picked-file-problem",
                        ) { problem ->
                            if (problem != null) {
                                Text(stringResource(problem.message), color = MaterialTheme.colorScheme.error)
                            }
                        }
                        FormActions {
                            if (reading) {
                                ActionTextButton(onClick = { probeJob?.cancel() }) {
                                    Text(stringResource(R.string.cancel))
                                }
                            }
                            Button(onClick = { filePicker.launch(arrayOf("*/*")) }, enabled = !reading, elevation = null) {
                                Text(stringResource(if (reading) R.string.reading_manifest else R.string.choose_file))
                            }
                        }
                    }
                }
                CreationStage.Review -> item(key = "review") {
                    // The same 16 dp inset as the source rows before it; the choice rows inside
                    // reach back out with rowBleed(), so the whole flow keeps one left edge.
                    Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        SectionHeading(selectedName)
                        chosenPackage?.sharedBy?.takeIf { source == CreationSource.Cloud }?.let { sharer ->
                            Text(
                                stringResource(R.string.package_shared_by, sharer),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        OutlinedTextField(
                            value = name,
                            onValueChange = {
                                name = it
                                blocked = null
                            },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text(stringResource(R.string.environment_name)) },
                            singleLine = true,
                        )
                        Reveal(visible = blocked != null, label = "creation blocked") {
                            blocked?.let { by ->
                                Text(
                                    by.reason?.let { stringResource(R.string.failure_blocked_by_plugin_reason, keepTogether(by.pluginName), it) }
                                        ?: stringResource(R.string.failure_blocked_by_plugin, keepTogether(by.pluginName)),
                                    color = MaterialTheme.colorScheme.error,
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                )
                            }
                        }
                        // A Termux backup or bootstrap always installs as Native Termux:
                        // runtime and configuration choices would change nothing.
                        if (probedTermux == null && probedBootstrap == null) {
                            Column {
                                FieldLabel(stringResource(R.string.runtime_method))
                                // Plugin runtimes need the environment's real files, so they only
                                // appear for a catalog package that really downloads.
                                val pluginOptions = pluginRuntimes.takeIf {
                                    source == CreationSource.Cloud && chosenPackage != null
                                }.orEmpty()
                                val selectedPlugin = pickedPluginRuntime
                                    ?.takeIf { ref -> pluginOptions.any { it.ref == ref } }
                                // A package exported under chroot was packed by root with real owners;
                                // under PRoot or chroot-ng some programs may not run, so picking one of
                                // them asks first, as the owner decided. The pick waits in
                                // leavingChrootFor until confirmed.
                                val packedUnderChroot =
                                    (probedDistro?.inspection as? BackupInspection.Distro)?.runtime == RuntimeKind.Chroot
                                RuntimeChoice(
                                    selected = if (selectedPlugin != null) RuntimeKind.Plugin else runtime,
                                    onSelect = {
                                        if (packedUnderChroot && it != RuntimeKind.Chroot && it != runtime) {
                                            leavingChrootFor = it
                                        } else {
                                            runtime = it
                                            // A profile belongs to one runtime; a new runtime starts from its default.
                                            profileId = null
                                        }
                                    },
                                    chrootCanLeave = chrootCanLeave,
                                    checks = checks,
                                    declared = declaredRuntimes,
                                    onRequestRoot = onRequestRoot,
                                    pluginRuntimes = pluginOptions,
                                    selectedPlugin = selectedPlugin,
                                    onSelectPlugin = { ref ->
                                        pluginRuntimeKey = ref?.let { "${it.pluginId}/${it.runtimeId}" }
                                        if (ref != null) {
                                            runtime = RuntimeKind.Plugin
                                            profileId = null
                                        }
                                    },
                                )
                                leavingChrootFor?.let { picked ->
                                    AlertDialog(
                                        onDismissRequest = { leavingChrootFor = null },
                                        title = {
                                            Text(stringResource(R.string.runtime_switch_title, stringResource(picked.shortLabel)))
                                        },
                                        text = { Text(stringResource(R.string.import_from_chroot_body)) },
                                        dismissButton = {
                                            ActionTextButton(onClick = { leavingChrootFor = null }) {
                                                Text(stringResource(R.string.cancel))
                                            }
                                        },
                                        confirmButton = {
                                            ActionTextButton(
                                                onClick = {
                                                    runtime = picked
                                                    profileId = null
                                                    leavingChrootFor = null
                                                },
                                            ) { Text(stringResource(R.string.runtime_switch_confirm)) }
                                        },
                                    )
                                }
                            }
                            RuntimeProfileField(
                                runtime = if (pickedPluginRuntime != null) RuntimeKind.Plugin else runtime,
                                selectedId = profileId,
                                profiles = profiles,
                                usage = profileUsage,
                                actions = profileActions,
                                onSelect = { profileId = it },
                                modifier = Modifier.rowBleed(),
                                onEditProfile = onEditProfile,
                            )
                        }
                        if (source == CreationSource.Cloud) {
                            val amount = "$packageSizeMb\u00A0MB"
                            Text(stringResource(R.string.preview_download_size, amount))
                        } else {
                            Text(stringResource(R.string.selected_backup_file, filename))
                            if ((probedDistro?.inspection as? BackupInspection.Distro)?.termuxOffered == true) {
                                CheckRow(
                                    label = stringResource(R.string.import_termux_along),
                                    checked = alsoTermux,
                                    modifier = Modifier.rowBleed(),
                                    onChecked = { alsoTermux = it },
                                )
                            }
                        }
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                            Button(onClick = ::startTransfer, enabled = name.isNotBlank() && !creating, elevation = null) {
                                Text(stringResource(if (source == CreationSource.Cloud) R.string.start_download
                                else R.string.start_import))
                            }
                        }
                    }
                }
                CreationStage.Transfer -> item(key = "transfer") {
                    val failure = install as? RootfsInstall.Failed
                    InstallProgress(
                        name = name,
                        distribution = distribution,
                        sizeText = installSizeText(installedSizeMb),
                        phases = rootfsInstallPhases(install, fromCloud = source == CreationSource.Cloud),
                        finished = install == RootfsInstall.Installed,
                        failureText = failure?.let { stringResource(it.reason.failureLabel) },
                        // Only a download can continue where it stopped; a later step starts over.
                        retryLabel = if (failure?.phase == RootfsInstall.Phase.Download) R.string.install_resume
                        else R.string.retry,
                        onRetry = { createdId?.let(onResumeInstall) },
                        onCancel = ::cancelTransfer,
                        onStart = createdId?.let { id -> { onStart(id) } },
                        onDone = onExit,
                        onReport = onSendReport?.let { send ->
                            failure?.let { f -> { send(installReportDraft(f.reason, f.phase, runtime, reportDistribution)) } }
                        },
                    )
                }
            }
        }
        }
    }
}


/**
 * The catalog list below the search box and filters. Search matches the name, the description and
 * the sharer, so a community package can be found by who shared it.
 */
private fun LazyListScope.catalogRows(
    catalog: List<CatalogRootfs>,
    query: String,
    filter: CatalogFilter,
    onPick: (CatalogRootfs) -> Unit,
) {
    item(key = "catalog-list") {
        val needle = query.trim()
        val shown = catalog.filter { pkg ->
            val matchesFilter = when (filter) {
                CatalogFilter.All -> true
                CatalogFilter.Official -> pkg.origin == PackageOrigin.Official
                CatalogFilter.Community -> pkg.origin == PackageOrigin.Community
            }
            matchesFilter && (needle.isEmpty() ||
                listOfNotNull(pkg.name, pkg.summary, pkg.sharedBy)
                    .any { it.contains(needle, ignoreCase = true) })
        }
        // Every row stays composed and folds in or out, so filtering animates like any list change.
        Column(Modifier.animateItem()) {
            catalog.forEach { pkg ->
                key(pkg.id) {
                    Reveal(visible = pkg in shown) {
                        AppActionRow(
                            pkg.name,
                            leading = { DistributionIcon(pkg.distribution, size = 32.dp) },
                            tag = stringResource(
                                if (pkg.origin == PackageOrigin.Official) R.string.origin_official
                                else R.string.origin_community,
                            ),
                            supporting = pkg.summary + "\n" + facts(
                                keepTogether("${sizeMb(pkg.sizeBytes)}\u00A0MB"),
                                pkg.sharedBy?.let { stringResource(R.string.package_shared_by, keepTogether(it)) },
                            ),
                            onClick = { onPick(pkg) },
                        )
                    }
                }
            }
            AnimatedVisibility(
                visible = shown.isEmpty(),
                enter = fadeIn(tween(SHORT_UI_TRANSITION_MS)),
                exit = fadeOut(tween(SHORT_UI_TRANSITION_MS)),
            ) {
                Text(
                    stringResource(R.string.distribution_no_results),
                    modifier = Modifier.padding(16.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** Bytes shown as whole MB, rounded to nearest; catalog sizes are approximate anyway. */
private fun sizeMb(bytes: Long): Int =
    ((bytes + 512 * 1024) / (1024 * 1024)).toInt().coerceAtLeast(1)

/** Why a picked file cannot go on to the review page; each names its own remedy. */
private enum class PickedFileProblem(val message: Int) {
    Unsupported(R.string.unsupported_import),
    Unreadable(R.string.import_unreadable),
    NoSpace(R.string.import_no_space),
    BootstrapMismatch(R.string.bootstrap_mismatch),
}
