package dev.zerotermux.common

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.composed
import androidx.compose.ui.focus.onFocusEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.launch

/** The dim behind a dialog, as strong as the system gives other dialogs; a window that does not float gets none. */
private val DIALOG_SCRIM = Color.Black.copy(alpha = 0.6f)

/** Space kept above and below a dialog panel. */
internal val DIALOG_VERTICAL_MARGIN = 16.dp

/**
 * The tallest a dialog panel may be: the height left inside the keyboard, system bars and cutouts,
 * less the margin above and below. The insets are already taken off [available], so only the
 * margin is.
 */
internal fun dialogPanelMaxHeight(available: Dp, margin: Dp = DIALOG_VERTICAL_MARGIN): Dp =
    (available - margin * 2).coerceAtLeast(0.dp)

/**
 * Brings the field into view in the scrolling panel whenever it gains focus, so a field is not
 * left under the keyboard.
 */
internal fun Modifier.bringIntoViewOnFocus(): Modifier = composed {
    val requester = remember { BringIntoViewRequester() }
    val scope = rememberCoroutineScope()
    // The label floats above the top border; the room above keeps it inside the area brought into view.
    this.padding(top = 8.dp).bringIntoViewRequester(requester).onFocusEvent { focus ->
        if (focus.isFocused) scope.launch { requester.bringIntoView() }
    }
}

/**
 * The app's dialog for anything with a text field, and the same look as Material's AlertDialog.
 * AlertDialog pins its buttons under the body, so with the keyboard up in landscape or at a
 * large font a field and its buttons could be out of reach. Here the icon, title, body and
 * buttons scroll as one panel. The window is full screen and the panel is held inside the safe
 * drawing area, which includes the keyboard, so the panel never reaches under it.
 *
 * Because the whole panel scrolls, nothing inside may scroll vertically on its own or take
 * the remaining height; such content has no bounded height to lay out in.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AppDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: (@Composable () -> Unit)? = null,
    icon: (@Composable () -> Unit)? = null,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null,
    dismissOnBackPress: Boolean = true,
    dismissOnClickOutside: Boolean = true,
) {
    Dialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(
            dismissOnBackPress = dismissOnBackPress,
            dismissOnClickOutside = dismissOnClickOutside,
            // The platform's own width is a fraction of the screen that shrinks to a third in landscape.
            usePlatformDefaultWidth = false,
            // The window stays full screen and the keyboard and system bars arrive as insets, the same on
            // every version. A window that the system shrinks for the keyboard was measured against its
            // old size on some versions, so the panel ended up taller than the room above the keyboard.
            decorFitsSystemWindows = false,
        ),
    ) {
        // The scrim area taking the place of the window's own outside tap is what dismisses it.
        BoxWithConstraints(
            Modifier.fillMaxSize()
                .background(DIALOG_SCRIM)
                .pointerInput(dismissOnClickOutside) {
                    if (dismissOnClickOutside) detectTapGestures { onDismissRequest() }
                }
                .windowInsetsPadding(WindowInsets.safeDrawing),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                modifier = modifier
                    .pointerInput(Unit) { detectTapGestures { } }
                    .padding(horizontal = 24.dp)
                    .widthIn(min = 280.dp, max = 560.dp)
                    .fillMaxWidth()
                    .heightIn(max = dialogPanelMaxHeight(maxHeight)),
                shape = AlertDialogDefaults.shape,
                color = AlertDialogDefaults.containerColor,
                tonalElevation = AlertDialogDefaults.TonalElevation,
            ) {
                Column(
                    Modifier.verticalScroll(rememberScrollState()).padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    icon?.let {
                        CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.secondary) {
                            Box(Modifier.align(Alignment.CenterHorizontally)) { it() }
                        }
                    }
                    title?.let {
                        CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
                            ProvideTextStyle(MaterialTheme.typography.headlineSmall) {
                                Box(Modifier.semantics { heading() }) { it() }
                            }
                        }
                    }
                    text?.let {
                        CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurfaceVariant) {
                            ProvideTextStyle(MaterialTheme.typography.bodyMedium) { Box { it() } }
                        }
                    }
                    FlowRow(
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    ) {
                        dismissButton?.invoke()
                        confirmButton()
                    }
                }
            }
        }
    }
}
