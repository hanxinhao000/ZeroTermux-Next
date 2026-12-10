package dev.zerotermux.app

import dev.zerotermux.common.PAGE_TRANSITION_MS
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.EnterTransition
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import dev.zerotermux.environment.Distribution
import dev.zerotermux.settings.Destination

/** Every screen above the three top-level destinations. */
internal enum class Page {
    Settings, Debug, HomeDisplay, StartPage, Language, Permissions, Repair, Sync, SshKeys, SshKeyDetail,
    About, Licenses, LicenseDetail, Ai, Details, Terminal, SshTerminal, Creation, PluginDetail, PluginImport,
    RuntimeProfiles, TerminalSettings, ProblemReport, Community,
}

/** Identifies one screen; a change of key is a page transition, anything else updates in place. */
internal data class ScreenKey(
    val page: Page?,
    val environmentId: Long?,
    val itemId: String?,
    val sshHostId: String?,
    val depth: Int,
)

/**
 * Where the app is: the top-level destination, the page above it and what that page shows. Saved
 * with the activity, so returning from the background restores the exact page. Back goes to the
 * page's parent, and the parent chain also gives the depth that decides the slide direction.
 */
@Stable
internal class AppNavigation(startPage: Destination) {
    var destination by mutableStateOf(startPage)
    var page by mutableStateOf<Page?>(null)
    var environmentId by mutableStateOf<Long?>(null)
    var terminalSessionId by mutableStateOf<Long?>(null)
    var sshSessionId by mutableStateOf<String?>(null)
    var pluginId by mutableStateOf<String?>(null)
    var sshKeyId by mutableStateOf<String?>(null)
    var licenseId by mutableStateOf<String?>(null)
    var createFor by mutableStateOf<Distribution?>(null)
    /** Permissions opened from settings go back to settings; opened from the home reminder, back to home. */
    var permissionsFromSettings by mutableStateOf(false)
    /** A terminal opened from environment details goes back to the details. */
    var terminalFromDetails by mutableStateOf(false)
    /** A plugin opened from environment details goes back to the details. */
    var pluginFromDetails by mutableStateOf(false)
    /** The page a problem report was opened from; back returns there. */
    var reportOrigin by mutableStateOf<Page?>(null)
    /** Community groups opened from a problem report go back to the report; from About, back to About. */
    var communityFromReport by mutableStateOf(false)

    private fun Page.parent(): Page? = when (this) {
        Page.SshKeyDetail -> Page.SshKeys
        Page.LicenseDetail -> Page.Licenses
        Page.Licenses -> Page.About
        Page.Community -> if (communityFromReport) Page.ProblemReport else Page.About
        Page.Debug, Page.StartPage, Page.Language, Page.Sync, Page.SshKeys, Page.About, Page.HomeDisplay, Page.Ai,
        Page.RuntimeProfiles, Page.TerminalSettings -> Page.Settings
        Page.Permissions -> Page.Settings.takeIf { permissionsFromSettings }
        Page.Terminal -> Page.Details.takeIf { terminalFromDetails }
        Page.PluginDetail -> Page.Details.takeIf { pluginFromDetails }
        Page.ProblemReport -> reportOrigin?.takeIf { it != Page.ProblemReport }
        else -> null
    }

    private fun Page?.depth(): Int = if (this == null) 0 else 1 + parent().depth()

    val depth: Int get() = page.depth()

    fun open(target: Page) {
        page = target
    }

    /**
     * The page [back] would land on, without going there: the predictive back gesture previews
     * it while the finger is still down. Null is the top level.
     */
    fun backPage(environmentExists: Boolean): Page? {
        val current = page ?: return null
        val parent = current.parent()
        return parent?.takeIf { current != Page.Terminal || environmentExists }
    }

    fun depthOf(target: Page?): Int = target.depth()

    /** Back: to the parent page if there is one, otherwise to the top level with the page's state cleared. */
    fun back(environmentExists: Boolean) {
        val current = page ?: return
        val parent = backPage(environmentExists)
        if (parent != null) {
            if (current == Page.Terminal) terminalFromDetails = false
            if (current == Page.PluginDetail) pluginFromDetails = false
            if (current == Page.ProblemReport) reportOrigin = null
            if (current == Page.Community) communityFromReport = false
            page = parent
            return
        }
        page = null
        when (current) {
            Page.PluginDetail -> {
                pluginId = null
                pluginFromDetails = false
            }
            else -> {
                environmentId = null
                terminalSessionId = null
                sshSessionId = null
                licenseId = null
                createFor = null
                reportOrigin = null
            }
        }
    }

    fun showTerminal(environment: Long, session: Long) {
        terminalFromDetails = page == Page.Details
        environmentId = environment
        terminalSessionId = session
        page = Page.Terminal
    }

    fun openSshSession(id: String) {
        sshSessionId = id
        page = Page.SshTerminal
    }

    /** What a launcher shortcut starts from: the top level, nothing open, no dialogs. */
    fun resetToTop() {
        page = null
        environmentId = null
        terminalSessionId = null
        sshSessionId = null
        pluginId = null
        sshKeyId = null
        licenseId = null
        createFor = null
        permissionsFromSettings = false
        terminalFromDetails = false
        pluginFromDetails = false
        reportOrigin = null
        communityFromReport = false
    }

    companion object {
        val Saver: Saver<AppNavigation, Any> = listSaver(
            save = {
                listOf(
                    it.destination.name, it.page?.name, it.environmentId, it.terminalSessionId, it.sshSessionId,
                    it.pluginId, it.sshKeyId, it.licenseId, it.createFor?.name, it.permissionsFromSettings, it.terminalFromDetails,
                    it.pluginFromDetails, it.reportOrigin?.name, it.communityFromReport,
                )
            },
            restore = { saved ->
                AppNavigation(Destination.valueOf(saved[0] as String)).apply {
                    page = (saved[1] as String?)?.let(Page::valueOf)
                    environmentId = saved[2] as Long?
                    terminalSessionId = saved[3] as Long?
                    sshSessionId = saved[4] as String?
                    pluginId = saved[5] as String?
                    sshKeyId = saved[6] as String?
                    licenseId = saved[7] as String?
                    createFor = (saved[8] as String?)?.let(Distribution::valueOf)
                    permissionsFromSettings = saved[9] as Boolean
                    terminalFromDetails = saved[10] as Boolean
                    pluginFromDetails = saved[11] as Boolean
                    reportOrigin = (saved[12] as String?)?.let(Page::valueOf)
                    communityFromReport = saved[13] as Boolean
                }
            },
        )
    }
}

@Composable
internal fun rememberAppNavigation(startPage: Destination): AppNavigation =
    rememberSaveable(saver = AppNavigation.Saver) { AppNavigation(startPage) }


/** Going deeper: the new page comes in from the right while the old one drifts left and fades. */
internal fun pageForward(): ContentTransform =
    (slideInHorizontally(tween(PAGE_TRANSITION_MS, easing = FastOutSlowInEasing)) { it / 3 } +
        fadeIn(tween(PAGE_TRANSITION_MS / 2, delayMillis = PAGE_TRANSITION_MS / 6))) togetherWith
        (slideOutHorizontally(tween(PAGE_TRANSITION_MS, easing = FastOutSlowInEasing)) { -it / 6 } +
            fadeOut(tween(PAGE_TRANSITION_MS / 2)))

internal fun pageBackward(): ContentTransform =
    (slideInHorizontally(tween(PAGE_TRANSITION_MS, easing = FastOutSlowInEasing)) { -it / 6 } +
        fadeIn(tween(PAGE_TRANSITION_MS / 2, delayMillis = PAGE_TRANSITION_MS / 6))) togetherWith
        (slideOutHorizontally(tween(PAGE_TRANSITION_MS, easing = FastOutSlowInEasing)) { it / 3 } +
            fadeOut(tween(PAGE_TRANSITION_MS / 2)))

/** Material fade-through for switching between top-level destinations. */
internal fun fadeThrough(): ContentTransform =
    (fadeIn(tween(210, delayMillis = 90)) + scaleIn(tween(210, delayMillis = 90), initialScale = 0.94f)) togetherWith
        fadeOut(tween(90))

/** The leaving page keeps drawing what it showed, even after its state was cleared. */
@Composable
internal fun <T : Any> latestNonNull(value: T?): T? {
    val held = remember { arrayOfNulls<Any>(1) }
    if (value != null) held[0] = value
    @Suppress("UNCHECKED_CAST")
    return held[0] as T?
}

/** How long a back swipe's transition runs end to end; the finger drives its first [PREDICTIVE_BACK_PEEK]. */
internal const val PREDICTIVE_BACK_MS = 450

/** The share of the back transition the finger drives; the rest plays after release. */
internal const val PREDICTIVE_BACK_PEEK = 0.4f

/** How dark the page beneath is when a back swipe starts; it clears as the swipe goes on. */
internal const val PREDICTIVE_BACK_SCRIM = 0.3f

/**
 * The share of the remaining distance to the finger's progress the page covers each frame
 * during a back swipe: close enough to feel attached, smooth enough that a flick is drawn.
 */
internal const val PREDICTIVE_BACK_FOLLOW = 0.25f

/** How close the page must be to the finger's progress before the release animation takes over. */
internal const val PREDICTIVE_BACK_CAUGHT_UP = 0.005f

/**
 * The back swipe's own transition: the page being left stays on top and the page back lands
 * on lies underneath, so the layers read clearly. Both pages stay composed for the whole
 * swipe; [predictiveBackLayer] draws what each one does.
 */
internal fun predictiveBack(): ContentTransform =
    // The exit only has to keep the page composed for the whole run; its alpha never moves.
    (EnterTransition.None togetherWith fadeOut(tween(PREDICTIVE_BACK_MS, easing = { if (it < 1f) 0f else 1f }))).apply {
        targetContentZIndex = -1f
    }

/**
 * One page's part in a back swipe. The page being left shrinks a little, rounds its corners
 * and steps aside while the finger moves, then slides off after release. The page beneath
 * stays full size, edge to edge, under a scrim that is darkest when the swipe starts and
 * clears as the page is uncovered, reaching nothing exactly when the swipe completes; scaling
 * it showed its square edges and the window around it. Cancelling only grows the top page
 * back. Inactive outside a swipe.
 * [progress] is the page transition's own fraction, so the layers follow the gesture however
 * long the animations inside the pages run.
 */
@Composable
internal fun AnimatedVisibilityScope.predictiveBackLayer(active: Boolean, fromRightEdge: Boolean, progress: Float): Modifier {
    // Once the transition has settled the swipe is over: its fraction falls back to zero a frame
    // before the swipe flag clears, and drawing the layers then flashed the scrim at its darkest.
    if (!active || transition.currentState == transition.targetState) return Modifier
    val leaving = transition.targetState == EnterExitState.PostExit
    val direction = if (fromRightEdge) -1f else 1f
    return Modifier
        .graphicsLayer {
            if (leaving) {
                val peek = (progress / PREDICTIVE_BACK_PEEK).coerceAtMost(1f)
                val exit = FastOutSlowInEasing.transform(
                    ((progress - PREDICTIVE_BACK_PEEK) / (1f - PREDICTIVE_BACK_PEEK)).coerceIn(0f, 1f),
                )
                val scale = 1f - 0.15f * peek
                scaleX = scale
                scaleY = scale
                translationX = direction * size.width * (0.08f * peek + 0.92f * exit)
                shape = RoundedCornerShape(32.dp * peek)
                clip = true
            }
        }
        .drawWithContent {
            drawContent()
            if (!leaving) drawRect(Color.Black, alpha = PREDICTIVE_BACK_SCRIM * (1f - progress))
        }
}
