package io.zerotermux.next.environment.ui

import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.zerotermux.next.R
import io.zerotermux.next.common.CenteredList
import io.zerotermux.next.common.ActionIconButton
import io.zerotermux.next.common.ActionTextButton
import io.zerotermux.next.common.AppActionRow
import io.zerotermux.next.common.AppIcon
import io.zerotermux.next.common.AppTopBar
import io.zerotermux.next.common.DistributionIcon
import io.zerotermux.next.common.SectionHeading
import io.zerotermux.next.common.plainText
import io.zerotermux.next.common.stringResource
import io.zerotermux.next.environment.data.Distribution
import io.zerotermux.next.environment.data.PreviewManifest
import io.zerotermux.next.environment.data.readPreviewManifest

private enum class CreationStage { Sources, CloudCatalog, LocalFile, Review, Transfer, Failed, Complete }
private enum class CreationSource { Cloud, Local }

@Composable
internal fun CreateEnvironmentScreen(
    onExit: () -> Unit,
    onCreate: (Distribution, String) -> Long,
    onEnableTermux: () -> Unit,
    onStart: (Long) -> Unit,
    initialDistribution: Distribution? = null,
    existingNames: List<String> = emptyList(),
) {
    // A second copy of the same distribution gets a numbered name up front, so two rows never look identical.
    fun uniqueName(text: String): String {
        val base = text.plainText()
        val taken = existingNames.map { it.plainText() }
        if (base !in taken) return base
        return generateSequence(2) { it + 1 }.map { "$base ($it)" }.first { it !in taken }
    }
    val initialName = initialDistribution?.let { uniqueName(stringResource(it.label)) }.orEmpty()
    var stage by rememberSaveable {
        mutableStateOf(if (initialDistribution != null) CreationStage.Review else CreationStage.Sources)
    }
    var source by rememberSaveable { mutableStateOf(CreationSource.Cloud) }
    var distribution by rememberSaveable { mutableStateOf(initialDistribution ?: Distribution.Debian) }
    var name by rememberSaveable { mutableStateOf(initialName) }
    var filename by rememberSaveable { mutableStateOf("") }
    var fileError by rememberSaveable { mutableStateOf(false) }
    var reading by remember { mutableStateOf(false) }
    var progress by rememberSaveable { mutableIntStateOf(0) }
    var failureSimulated by rememberSaveable { mutableStateOf(false) }
    var createdId by rememberSaveable { mutableStateOf<Long?>(null) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    fun acceptManifest(manifest: PreviewManifest) {
        source = CreationSource.Local
        distribution = manifest.distribution
        name = uniqueName(manifest.name)
        filename = manifest.filename
        fileError = false
        stage = CreationStage.Review
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            reading = true
            fileError = false
            scope.launch {
                val manifest = withContext(Dispatchers.IO) { readPreviewManifest(context, uri) }
                reading = false
                if (stage == CreationStage.LocalFile) {
                    if (manifest == null) fileError = true else acceptManifest(manifest)
                }
            }
        }
    }

    fun goBack() {
        when (stage) {
            CreationStage.Sources, CreationStage.Complete -> onExit()
            CreationStage.CloudCatalog, CreationStage.LocalFile -> stage = CreationStage.Sources
            CreationStage.Review -> stage = if (source == CreationSource.Cloud) CreationStage.CloudCatalog
                else CreationStage.LocalFile
            CreationStage.Transfer, CreationStage.Failed -> stage = CreationStage.Review
        }
    }

    fun startTransfer() {
        progress = 0
        stage = CreationStage.Transfer
    }

    /** Retrying keeps what was already downloaded and continues from the point of failure. */
    fun resumeTransfer() {
        stage = CreationStage.Transfer
    }

    BackHandler(onBack = ::goBack)
    LaunchedEffect(stage) {
        if (stage == CreationStage.Transfer) {
            val shouldFail = source == CreationSource.Cloud && distribution == Distribution.Ubuntu && !failureSimulated
            val finalStep = if (shouldFail) DOWNLOAD_TICKS * 2 / 5 else INSTALL_TICKS
            while (progress < finalStep) {
                delay(INSTALL_TICK_MS)
                progress++
            }
            if (shouldFail) {
                failureSimulated = true
                stage = CreationStage.Failed
            } else {
                createdId = onCreate(distribution, name)
                stage = CreationStage.Complete
            }
        }
    }

    val heading = when (stage) {
        CreationStage.Sources -> R.string.create_environment_title
        CreationStage.CloudCatalog -> R.string.from_cloud
        CreationStage.LocalFile -> R.string.from_local
        CreationStage.Review -> R.string.confirm_environment
        CreationStage.Transfer -> if (source == CreationSource.Cloud) R.string.cloud_transfer else R.string.local_transfer
        CreationStage.Failed -> R.string.transfer_failed
        CreationStage.Complete -> R.string.environment_created
    }
    val selectedDistribution = stringResource(distribution.label)

    Scaffold(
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
            // Transfer and its failure are one screen; only the phase states change there.
            contentKey = { if (it == CreationStage.Failed || it == CreationStage.Complete) CreationStage.Transfer else it },
            transitionSpec = {
                val forward = targetState.ordinal >= initialState.ordinal
                (slideInHorizontally(tween(STEP_MS)) { if (forward) it / 4 else -it / 4 } + fadeIn(tween(STEP_MS))) togetherWith
                    (slideOutHorizontally(tween(STEP_MS)) { if (forward) -it / 8 else it / 8 } + fadeOut(tween(STEP_MS / 2)))
            },
            label = "creation step",
        ) { shownStage ->
        CenteredList(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
            when (shownStage) {
                CreationStage.Sources -> item {
                    AppActionRow(
                        stringResource(R.string.from_cloud),
                        onClick = {
                            source = CreationSource.Cloud
                            stage = CreationStage.CloudCatalog
                        },
                        icon = R.drawable.ic_cloud_download,
                        supporting = stringResource(R.string.from_cloud_body),
                    )
                    AppActionRow(
                        stringResource(R.string.from_local),
                        onClick = {
                            source = CreationSource.Local
                            fileError = false
                            stage = CreationStage.LocalFile
                        },
                        icon = R.drawable.ic_file_import,
                        supporting = stringResource(R.string.from_local_body),
                    )
                    AppActionRow(
                        stringResource(R.string.termux_default_environment),
                        onClick = onEnableTermux,
                        icon = R.drawable.ic_terminal,
                        supporting = stringResource(R.string.termux_default_body),
                    )
                }
                CreationStage.CloudCatalog -> item {
                    Column {
                        Text(
                            stringResource(R.string.cloud_catalog_preview),
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        listOf(Distribution.Debian, Distribution.Ubuntu, Distribution.Alpine).forEach { item ->
                            val itemName = stringResource(item.label)
                            AppActionRow(
                                itemName,
                                leading = { DistributionIcon(item, size = 32.dp) },
                                onClick = {
                                    distribution = item
                                    name = uniqueName(itemName)
                                    failureSimulated = false
                                    stage = CreationStage.Review
                                },
                            )
                        }
                    }
                }
                CreationStage.LocalFile -> item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.local_import_preview), style = MaterialTheme.typography.bodyMedium)
                        if (fileError) {
                            Text(stringResource(R.string.unsupported_import), color = MaterialTheme.colorScheme.error)
                        }
                        Button(onClick = { filePicker.launch(arrayOf("*/*")) }, enabled = !reading, elevation = null) {
                            Text(stringResource(if (reading) R.string.reading_manifest else R.string.choose_file))
                        }
                        val sampleName = stringResource(R.string.sample_backup_environment)
                        ActionTextButton(onClick = {
                            acceptManifest(PreviewManifest(Distribution.Ubuntu, sampleName, "ubuntu.ztpreview"))
                        }) {
                            Text(stringResource(R.string.use_sample_backup))
                        }
                    }
                }
                CreationStage.Review -> item {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        SectionHeading(selectedDistribution)
                        OutlinedTextField(
                            value = name,
                            onValueChange = { name = it },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text(stringResource(R.string.environment_name)) },
                            singleLine = true,
                        )
                        Text(stringResource(R.string.available_runtime, stringResource(R.string.runtime_proot_short)))
                        if (source == CreationSource.Cloud) {
                            val amount = "${downloadSizeMb(distribution)}\u00A0MB"
                            Text(stringResource(R.string.preview_download_size, amount))
                        } else {
                            Text(stringResource(R.string.selected_backup_file, filename))
                        }
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                            Button(onClick = ::startTransfer, enabled = name.isNotBlank(), elevation = null) {
                                Text(stringResource(if (source == CreationSource.Cloud) R.string.start_download
                                else R.string.start_import))
                            }
                        }
                    }
                }
                CreationStage.Transfer, CreationStage.Failed, CreationStage.Complete -> item {
                    InstallProgress(
                        name = name,
                        distribution = distribution,
                        fromCloud = source == CreationSource.Cloud,
                        totalMb = downloadSizeMb(distribution),
                        tick = progress,
                        failed = stage == CreationStage.Failed,
                        onRetry = ::resumeTransfer,
                        onCancel = ::goBack,
                        onStart = createdId?.let { id -> { onStart(id) } },
                        onDone = onExit,
                    )
                }
            }
        }
        }
    }
}

private const val STEP_MS = 260

private fun downloadSizeMb(distribution: Distribution) = when (distribution) {
    Distribution.Debian -> 216
    Distribution.Ubuntu -> 375
    Distribution.Alpine -> 8
    Distribution.Termux -> 0
}
