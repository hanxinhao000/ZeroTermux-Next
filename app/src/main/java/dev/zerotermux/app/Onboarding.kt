package dev.zerotermux.app

import dev.zerotermux.common.pageForward
import dev.zerotermux.common.LineMark
import dev.zerotermux.common.pageBackward
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.PaddingValues
import dev.zerotermux.common.AppIcon
import dev.zerotermux.common.LEADING_ICON_SIZE
import dev.zerotermux.common.ActionIconButton
import androidx.compose.runtime.mutableStateOf
import androidx.compose.foundation.layout.height
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.width
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.heading
import dev.zerotermux.common.keepWordsTogether
import dev.zerotermux.R
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.SHORT_UI_TRANSITION_MS
import dev.zerotermux.common.StateSwap
import dev.zerotermux.common.SectionHeading
import dev.zerotermux.common.stringResource
import dev.zerotermux.settings.AppearanceSettings
import dev.zerotermux.settings.HomeDisplaySettings
import dev.zerotermux.settings.ui.AppearanceColors
import dev.zerotermux.settings.ui.AppearanceModes
import dev.zerotermux.settings.ui.HomeDisplayOrder
import dev.zerotermux.settings.ui.HomeDisplaySwitches
import dev.zerotermux.settings.ui.PermissionsPage
import dev.zerotermux.settings.ui.rememberPermissionRequester
import dev.zerotermux.settings.ui.rememberPermissionStates
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.windowInsetsPadding
import dev.zerotermux.common.appSafeDrawing

/** The screens of the first run, in order. Personalizing and permissions can be skipped. */
private enum class OnboardingStep { Welcome, Statement, Personalize, Permissions }

/**
 * The first run: a welcome, the statement people must accept to go on, then the two optional
 * steps (appearance and permissions). Leaving at the statement closes the app without
 * finishing, so the statement comes back on the next launch; [onFinish] records that the
 * first run is done.
 */
@Composable
internal fun Onboarding(
    appearance: AppearanceSettings,
    dark: Boolean,
    onAppearance: (AppearanceSettings) -> Unit,
    /** What the Environments page lists, asked here so the first steps there fit how the app is used. */
    home: HomeDisplaySettings,
    onHome: (HomeDisplaySettings) -> Unit,
    onFinish: () -> Unit,
) {
    var index by rememberSaveable { mutableIntStateOf(0) }
    var reading by rememberSaveable { mutableStateOf(false) }
    val step = OnboardingStep.entries[index]
    // The first run is always hosted by the main activity.
    val activity = checkNotNull(LocalActivity.current)
    // Back walks back through the steps; on the first one it leaves the app as back always does.
    BackHandler(enabled = index > 0) { index -= 1 }
    // The Surface gives every text the theme's content color; without it they fell back to
    // black and vanished in dark mode.
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
    AnimatedContent(
        targetState = reading,
        transitionSpec = { if (targetState) pageForward() else pageBackward() },
        label = "disclaimer",
    ) { open ->
    if (open) {
        DisclaimerReader(onClose = { reading = false })
        return@AnimatedContent
    }
    AnimatedContent(
        targetState = step,
        modifier = Modifier.fillMaxSize(),
        transitionSpec = { if (targetState > initialState) pageForward() else pageBackward() },
        label = "onboarding",
    ) { shown ->
        Column(
            Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).windowInsetsPadding(WindowInsets.appSafeDrawing),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(Modifier.weight(1f).widthIn(max = 640.dp).fillMaxWidth()) {
                when (shown) {
                    OnboardingStep.Welcome -> Welcome()
                    OnboardingStep.Statement -> Statement(onRead = { reading = true })
                    OnboardingStep.Personalize -> Personalize(appearance, dark, onAppearance, home, onHome)
                    OnboardingStep.Permissions -> Permissions()
                }
            }
            StepDots(index)
            Row(
                Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(horizontal = 24.dp, vertical = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                when (shown) {
                    OnboardingStep.Welcome -> Button(onClick = { index += 1 }, elevation = null) {
                        Text(stringResource(R.string.onboarding_next))
                    }
                    OnboardingStep.Statement -> {
                        ActionTextButton(onClick = { activity.finish() }) {
                            Text(stringResource(R.string.onboarding_exit))
                        }
                        Button(onClick = { index += 1 }, elevation = null) {
                            Text(stringResource(R.string.onboarding_accept))
                        }
                    }
                    OnboardingStep.Personalize -> {
                        // Skipping keeps the defaults and goes straight into the app.
                        ActionTextButton(onClick = onFinish) { Text(stringResource(R.string.onboarding_skip)) }
                        Button(onClick = { index += 1 }, elevation = null) {
                            Text(stringResource(R.string.onboarding_next))
                        }
                    }
                    // Finishing without granting anything is how this step is skipped.
                    OnboardingStep.Permissions -> Button(onClick = onFinish, elevation = null) {
                        Text(stringResource(R.string.onboarding_done))
                    }
                }
            }
        }
    }
    }
    }
}

@Composable
private fun Welcome() {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // The launcher icon's foreground, enlarged past the box so its artwork fills it.
        Box(Modifier.size(96.dp), contentAlignment = Alignment.Center) {
            Image(
                painterResource(R.drawable.ic_launcher_foreground),
                contentDescription = null,
                modifier = Modifier.requiredSize(184.dp),
            )
        }
        Spacer(Modifier.heightIn(min = 24.dp))
        SectionHeading(stringResource(R.string.onboarding_welcome), style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.heightIn(min = 12.dp))
        Text(
            stringResource(R.string.about_summary),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

/** One thing people should know before using the app: an icon, a short title and a sentence. */
private class StatementItem(val icon: Int, val title: Int, val body: Int)

private val STATEMENT_ITEMS = listOf(
    StatementItem(R.drawable.ic_terminal, R.string.statement_commands_title, R.string.statement_commands_body),
    StatementItem(R.drawable.ic_shield, R.string.statement_runtime_title, R.string.statement_runtime_body),
    StatementItem(R.drawable.ic_key, R.string.statement_access_title, R.string.statement_access_body),
    StatementItem(R.drawable.ic_plugins, R.string.statement_third_party_title, R.string.statement_third_party_body),
    StatementItem(R.drawable.ic_database, R.string.statement_backup_title, R.string.statement_backup_body),
    StatementItem(R.drawable.ic_info, R.string.statement_nature_title, R.string.statement_nature_body),
)


@Composable
private fun Statement(onRead: () -> Unit) {
    val titleStyle = MaterialTheme.typography.titleMedium
    // Each icon is centred on its title's line however many lines the sentence below takes.
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp)) {
        StepTitle(stringResource(R.string.onboarding_statement))
        Text(stringResource(R.string.statement_intro), style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.heightIn(min = 16.dp))
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            STATEMENT_ITEMS.forEach { item ->
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    LineMark(titleStyle) {
                        Icon(
                            painterResource(item.icon),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(LEADING_ICON_SIZE),
                        )
                    }
                    Column {
                        Text(stringResource(item.title), style = titleStyle)
                        Text(
                            stringResource(item.body),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
        HorizontalDivider(Modifier.padding(vertical = 16.dp))
        // No side padding, so the link's text lines up with the statement above it.
        ActionTextButton(onClick = onRead, contentPadding = PaddingValues(vertical = 12.dp)) {
            Text(stringResource(R.string.statement_view_disclaimer))
        }
        Spacer(Modifier.heightIn(min = 16.dp))
    }
}

/**
 * The full terms of use and disclaimer, opened from the statement; back returns to the
 * statement. It exists in Chinese and English only: other languages read the English text.
 */
@Composable
private fun DisclaimerReader(onClose: () -> Unit) {
    val context = LocalContext.current
    val language = LocalConfiguration.current.locales[0]?.language
    val blocks = remember(context, language) {
        context.assets.open(disclaimerAsset(language)).bufferedReader().use { parseDisclaimer(it.readText()) }
    }
    BackHandler(onBack = onClose)
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).windowInsetsPadding(WindowInsets.appSafeDrawing)) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ActionIconButton(onClick = onClose) {
                AppIcon(R.drawable.ic_back, description = stringResource(R.string.back))
            }
            Text(
                stringResource(R.string.statement_disclaimer),
                modifier = Modifier.padding(start = 8.dp),
                style = MaterialTheme.typography.titleLarge,
            )
        }
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 24.dp),
        ) {
            items(blocks) { DisclaimerBlockView(it) }
        }
    }
}

@Composable
private fun DisclaimerBlockView(block: DisclaimerBlock) {
    val typography = MaterialTheme.typography
    when (block) {
        is DisclaimerBlock.Chapter -> Text(
            remember(block) { keepWordsTogether(block.text) },
            Modifier.padding(top = 32.dp, bottom = 4.dp).semantics { heading() },
            style = typography.titleLarge,
        )
        is DisclaimerBlock.Article -> Text(
            remember(block) { keepWordsTogether(block.text) },
            Modifier.padding(top = 20.dp, bottom = 4.dp).semantics { heading() },
            style = typography.titleSmall,
        )
        is DisclaimerBlock.Emphasis -> Text(
            remember(block) { keepWordsTogether(block.text) },
            Modifier.padding(vertical = 2.dp),
            style = typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        is DisclaimerBlock.Paragraph -> Text(
            remember(block) { keepWordsTogether(block.text) },
            Modifier.padding(vertical = 6.dp),
            style = typography.bodyMedium,
        )
        is DisclaimerBlock.Bullet -> Row(Modifier.padding(start = 8.dp, top = 2.dp, bottom = 2.dp)) {
            Text("•", Modifier.width(16.dp).clearAndSetSemantics {}, style = typography.bodyMedium)
            Text(remember(block) { keepWordsTogether(block.text) }, style = typography.bodyMedium)
        }
        DisclaimerBlock.Rule -> HorizontalDivider(Modifier.padding(vertical = 16.dp))
    }
}

@Composable
private fun Personalize(
    appearance: AppearanceSettings,
    dark: Boolean,
    onAppearance: (AppearanceSettings) -> Unit,
    home: HomeDisplaySettings,
    onHome: (HomeDisplaySettings) -> Unit,
) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp)) {
        StepTitle(stringResource(R.string.onboarding_personalize))
        Text(
            stringResource(R.string.onboarding_personalize_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.heightIn(min = 24.dp))
        SectionHeading(stringResource(R.string.appearance), style = MaterialTheme.typography.titleSmall)
        AppearanceModes(appearance.mode) { onAppearance(appearance.copy(mode = it)) }
        Spacer(Modifier.heightIn(min = 24.dp))
        SectionHeading(stringResource(R.string.theme_color), style = MaterialTheme.typography.titleSmall)
        AppearanceColors(appearance.color, dark) { onAppearance(appearance.copy(color = it)) }
        Spacer(Modifier.heightIn(min = 24.dp))
        SectionHeading(stringResource(R.string.home_display), style = MaterialTheme.typography.titleSmall)
        HomeDisplaySwitches(home, onHome)
        HomeDisplayOrder(home, onHome, modifier = Modifier.padding(top = 24.dp)) { title ->
            SectionHeading(title, style = MaterialTheme.typography.titleSmall)
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun Permissions() {
    Column(Modifier.fillMaxSize()) {
        Column(Modifier.padding(horizontal = 24.dp)) {
            StepTitle(stringResource(R.string.permissions))
        }
        PermissionsPage(
            states = rememberPermissionStates(),
            onGrant = rememberPermissionRequester(),
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun StepTitle(title: String) {
    SectionHeading(
        title,
        modifier = Modifier.padding(top = 32.dp, bottom = 12.dp),
        style = MaterialTheme.typography.headlineSmall,
    )
}

/** Where in the first run the person is: one dot per step, the current one filled. */
@Composable
private fun StepDots(current: Int) {
    val description = stringResource(R.string.onboarding_step, current + 1, OnboardingStep.entries.size)
    Row(
        Modifier.padding(top = 8.dp).semantics { contentDescription = description },
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OnboardingStep.entries.indices.forEach { i ->
            StateSwap(
                targetState = i == current,
                label = "step dot",
            ) { active ->
                Box(
                    Modifier.size(8.dp).background(
                        if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                        CircleShape,
                    ),
                )
            }
        }
    }
}
