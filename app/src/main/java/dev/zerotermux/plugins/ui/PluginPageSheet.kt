package dev.zerotermux.plugins.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.expandVertically
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import dev.zerotermux.R
import dev.zerotermux.common.ActionIconButton
import dev.zerotermux.common.ActionTextButton
import dev.zerotermux.common.AppActionRow
import dev.zerotermux.common.AppIcon
import dev.zerotermux.common.ChoiceRow
import dev.zerotermux.common.CrashGuarded
import dev.zerotermux.common.GuardKind
import dev.zerotermux.common.SHORT_UI_TRANSITION_MS
import dev.zerotermux.common.SectionHeading
import dev.zerotermux.common.SwitchRow
import dev.zerotermux.common.actionCheckbox
import dev.zerotermux.common.stringResource
import dev.zerotermux.common.TRAILING_ICON_SIZE
import dev.zerotermux.common.INLINE_ICON_SIZE
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PanelItem
import dev.zerotermux.plugins.PanelOption
import dev.zerotermux.plugins.PluginActionRow
import dev.zerotermux.plugins.PluginButtons
import dev.zerotermux.plugins.PluginCallResult
import dev.zerotermux.plugins.PluginComponent
import dev.zerotermux.plugins.PluginEmpty
import dev.zerotermux.plugins.PluginEnvironmentChange
import dev.zerotermux.plugins.PluginHeading
import dev.zerotermux.plugins.PluginInfo
import dev.zerotermux.plugins.PluginList
import dev.zerotermux.plugins.PluginMultiSelect
import dev.zerotermux.plugins.PluginNumberField
import dev.zerotermux.plugins.PluginNumberProblem
import dev.zerotermux.plugins.PluginPage
import dev.zerotermux.plugins.PluginPageAction
import dev.zerotermux.plugins.PluginPageConnection
import dev.zerotermux.plugins.PluginPageOpen
import dev.zerotermux.plugins.PluginProgress
import dev.zerotermux.plugins.PluginRadio
import dev.zerotermux.plugins.PluginScriptEvent
import dev.zerotermux.plugins.PluginSlider
import dev.zerotermux.plugins.PluginTerminalApply
import dev.zerotermux.plugins.PluginTextField
import dev.zerotermux.plugins.PluginToggle
import dev.zerotermux.plugins.PluginUiTarget
import dev.zerotermux.plugins.PluginUiUpdate
import dev.zerotermux.plugins.ScriptFailureKind
import dev.zerotermux.plugins.failureId
import dev.zerotermux.plugins.initialPluginPageValues
import dev.zerotermux.plugins.mergePluginPageValues
import dev.zerotermux.plugins.numberText
import dev.zerotermux.plugins.opensPage
import dev.zerotermux.plugins.pluginNumberProblem
import dev.zerotermux.plugins.pluginPageRowsAndOptions
import dev.zerotermux.plugins.submittedPluginPageValues
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import dev.zerotermux.common.appBottomSheetInsets
import dev.zerotermux.common.fieldError

/**
 * A plugin's interface as one bottom sheet (doc/plugins.md, "插件界面"): component-model pages
 * and panels, which reach it already mapped to components, drawn by the same code. Opening a
 * page or panel pushes it; `back` pops it and leaving the last one closes the sheet. Each entry
 * keeps its script connection and the person's input until it leaves the stack, so going back
 * finds it as it was. The app layer binds the data layer: [open] reads the target and runs its
 * load call, [send] runs a submit — a page's `ui.event` or a panel's `panel.submit`.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PluginPageSheet(
    /** The plugin whose interface this is; drawing it is guarded work for that plugin. */
    pluginId: String,
    start: PluginUiTarget,
    /** Another page or panel of the same plugin by id; null when the plugin declares none. */
    resolve: (String) -> PluginUiTarget?,
    /** Loads [PluginUiTarget]; the script's status and progress lines reach the callback meanwhile. */
    open: suspend (PluginUiTarget, (PluginScriptEvent) -> Unit) -> PluginPageOpen,
    /**
     * A submit from [component] with the inputs' current values and, for a list row, the row;
     * the run's status and progress lines reach the callback while it works.
     */
    send: suspend (
        target: PluginUiTarget,
        component: String,
        values: Map<String, Any?>,
        row: PanelItem?,
        onEvent: (PluginScriptEvent) -> Unit,
    ) -> PluginCallResult,
    /** A terminal-settings change a response asked for; the app confirms it with the person. */
    onApply: (PluginTerminalApply) -> Unit,
    /**
     * An environment change a response asked for; the app checks and confirms it. False when
     * the response is invalid as a whole, which the page reports like a failed call.
     */
    onEnvironment: suspend (PluginEnvironmentChange) -> Boolean,
    onDismiss: () -> Unit,
    /** Opens a problem report for a runtime-side failure id; null hides the entry. */
    onReport: ((String) -> Unit)? = null,
    /**
     * Draws the interface in place, filling the space it is given, instead of in a sheet: the
     * plugin's own page shows its interface this way. Back then only steps within the stack,
     * and [onDismiss] means the first entry asked to close, which the caller answers by
     * opening it again.
     */
    embedded: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val stack = remember { mutableStateListOf(PageEntry(start)) }

    fun leave(entry: PageEntry) {
        entry.loading?.cancel()
        entry.updates?.cancel()
        entry.connection?.close()
    }

    fun askEnvironment(entry: PageEntry, change: PluginEnvironmentChange) {
        scope.launch {
            if (!onEnvironment(change)) {
                entry.message = PageMessage.Result(PluginCallResult.Failed(ScriptFailureKind.InvalidJson, null))
            }
        }
    }

    fun load(entry: PageEntry) {
        entry.loading = scope.launch {
            entry.work = PageWork()
            val result = open(entry.target) { event -> entry.work = entry.work?.after(event) }
            entry.work = null
            when (result) {
                is PluginPageOpen.Ready -> {
                    // The page may have left while its script was starting.
                    if (entry !in stack) {
                        result.connection.close()
                        return@launch
                    }
                    entry.connection = result.connection
                    entry.state = PageState.Ready(
                        page = result.page,
                        options = result.options,
                        items = result.items,
                    )
                    entry.values = initialPluginPageValues(result.page, result.values)
                    entry.message = result.message?.let(PageMessage::Update)
                    entry.updates = scope.launch {
                        result.connection.updates.collect { update ->
                            applyUpdate(entry, update, stack, ::leave, ::load, resolve, onApply, ::askEnvironment, onDismiss)
                            update.message?.let { entry.message = PageMessage.Update(it) }
                        }
                    }
                }
                PluginPageOpen.Unsupported -> entry.state = PageState.Unsupported
                is PluginPageOpen.Failed -> entry.state = PageState.Failed(result.message, result.failure, result.kind)
            }
        }
    }

    fun push(target: PluginUiTarget) {
        val entry = PageEntry(target)
        stack.add(entry)
        load(entry)
    }

    LaunchedEffect(Unit) { load(stack.first()) }
    DisposableEffect(Unit) {
        onDispose { stack.forEach(::leave) }
    }

    fun back() {
        val top = stack.removeLastOrNull() ?: return
        leave(top)
        if (stack.isEmpty()) onDismiss()
    }

    fun perform(entry: PageEntry, action: PluginPageAction, component: String, row: PanelItem?) {
        when (action) {
            PluginPageAction.Back -> back()
            is PluginPageAction.OpenPage -> when (val target = resolve(action.page)) {
                null -> entry.message = PageMessage.MissingTarget
                else -> push(target)
            }
            is PluginPageAction.Confirm -> entry.confirm = PendingConfirm(action, component, row)
            PluginPageAction.Submit -> {
                val ready = entry.state as? PageState.Ready ?: return
                if (entry.submitting) return
                entry.submitting = true
                entry.message = null
                entry.work = PageWork()
                scope.launch {
                    val result = send(entry.target, component, submittedPluginPageValues(ready.page, entry.values), row) { event ->
                        entry.work = entry.work?.after(event)
                    }
                    entry.submitting = false
                    entry.work = null
                    if (entry !in stack) return@launch
                    val response = (result as? PluginCallResult.Responded)?.response
                    if (response != null && response.ok) {
                        val update = PluginUiUpdate(
                            values = response.values, items = response.items, options = response.options,
                            page = response.page, close = response.close,
                            apply = response.apply, environment = response.environment,
                        )
                        applyUpdate(entry, update, stack, ::leave, ::load, resolve, onApply, ::askEnvironment, onDismiss)
                        // A panel list submit sets the tapped row's value: it is the current one now.
                        if (row != null && entry.target is PluginUiTarget.Panel && update.items == null) {
                            (entry.state as? PageState.Ready)?.let { now ->
                                entry.state = now.copy(items = now.items.map { it.copy(selected = it.id == row.id) })
                            }
                        }
                        // A submit that changed nothing on screen still says it went through.
                        val visible = update.values != null || update.items != null ||
                            update.options != null || update.page != null || update.apply != null || update.environment != null
                        if (response.message != null || !visible) entry.message = PageMessage.Result(result)
                    } else {
                        entry.message = PageMessage.Result(result)
                    }
                }
            }
        }
    }

    val content: @Composable () -> Unit = content@{
        val top = stack.lastOrNull() ?: return@content
        AnimatedContent(
            targetState = top,
            transitionSpec = {
                fadeIn(tween(SHORT_UI_TRANSITION_MS)) togetherWith fadeOut(tween(SHORT_UI_TRANSITION_MS))
            },
            label = "plugin page",
        ) { entry ->
            val focus = LocalFocusManager.current
            PageBody(
                pluginId = pluginId,
                entry = entry,
                // An action leaves the field being edited, so the keyboard no longer hides its result.
                onAction = { action, component, row ->
                    focus.clearFocus()
                    perform(entry, action, component, row)
                },
                onDismiss = onDismiss,
                onReport = onReport,
            )
        }
        top.confirm?.let { pending ->
            AlertDialog(
                onDismissRequest = { top.confirm = null },
                text = {
                    val text = pending.action.text.resolve()
                    Text(pending.row?.let { text.replace("{title}", it.title) } ?: text)
                },
                confirmButton = {
                    ActionTextButton(onClick = {
                        top.confirm = null
                        perform(top, pending.action.action, pending.component, pending.row)
                    }) { Text(stringResource(R.string.plugin_page_confirm)) }
                },
                dismissButton = {
                    ActionTextButton(onClick = { top.confirm = null }) { Text(stringResource(R.string.cancel)) }
                },
            )
        }
    }
    if (embedded) {
        // In place the page's own back arrow leaves the page; system back steps within the
        // interface only while there is an entry to go back to.
        BackHandler(enabled = stack.size > 1) { back() }
        Column(modifier.fillMaxWidth()) { content() }
    } else {
        val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = onDismiss,
            sheetState = state,
            contentWindowInsets = appBottomSheetInsets,
            // Back steps through the stack like any page stack; leaving the last entry closes the sheet.
            properties = ModalBottomSheetProperties(shouldDismissOnBackPress = false),
        ) {
            BackHandler { back() }
            content()
        }
    }
}

/**
 * One response or pushed update: new values, a replacement page, closing, a settings change
 * to confirm. A `page` replaces the current entry rather than stacking on it. Messages are the
 * caller's: a pushed line shows as is, a submit's outcome shows with its result.
 */
private fun applyUpdate(
    entry: PageEntry,
    update: PluginUiUpdate,
    stack: MutableList<PageEntry>,
    leave: (PageEntry) -> Unit,
    load: (PageEntry) -> Unit,
    resolve: (String) -> PluginUiTarget?,
    onApply: (PluginTerminalApply) -> Unit,
    onEnvironment: (PageEntry, PluginEnvironmentChange) -> Unit,
    onDismiss: () -> Unit,
) {
    val ready = entry.state as? PageState.Ready
    update.values?.let { values -> if (ready != null) entry.values = mergePluginPageValues(ready.page, entry.values, values) }
    // Rows and options arrive whole: a script that measures as it goes re-sends the list.
    if (ready != null && (update.items != null || update.options != null)) {
        val (rows, choiceOptions) = pluginPageRowsAndOptions(ready.items, ready.options, update)
        entry.state = ready.copy(items = rows, options = choiceOptions)
    }
    update.apply?.takeUnless { it.isEmpty }?.let(onApply)
    update.environment?.let { onEnvironment(entry, it) }
    if (update.close == true) {
        stack.forEach(leave)
        stack.clear()
        onDismiss()
        return
    }
    val next = update.page ?: return
    val target = resolve(next)
    if (target == null) {
        entry.message = PageMessage.MissingTarget
        return
    }
    val index = stack.indexOf(entry)
    if (index < 0) return
    leave(entry)
    val replacement = PageEntry(target)
    stack[index] = replacement
    load(replacement)
}

/** One page or panel on the stack: its script connection, its state, and what the person entered. */
private class PageEntry(val target: PluginUiTarget) {
    val title: LocalizedText = when (target) {
        is PluginUiTarget.Page -> target.contribution.title
        is PluginUiTarget.Panel -> target.contribution.title
    }
    val info: LocalizedText? = when (target) {
        is PluginUiTarget.Page -> target.contribution.info
        is PluginUiTarget.Panel -> target.contribution.info
    }

    var state by mutableStateOf<PageState>(PageState.Loading)
    var values by mutableStateOf<Map<String, Any?>>(emptyMap())
    var submitting by mutableStateOf(false)
    var message by mutableStateOf<PageMessage?>(null)
    var confirm by mutableStateOf<PendingConfirm?>(null)
    /** The load or submit in progress, with the script's latest status and progress; null when idle. */
    var work by mutableStateOf<PageWork?>(null)
    var connection: PluginPageConnection? = null
    var loading: Job? = null
    var updates: Job? = null
}

private sealed interface PageState {
    data object Loading : PageState
    data object Unsupported : PageState
    data class Failed(val message: String?, val failure: String?, val kind: ScriptFailureKind?) : PageState
    data class Ready(
        val page: PluginPage,
        val options: Map<String, List<PanelOption>>,
        val items: List<PanelItem>,
    ) : PageState
}

/** The line under a page's components: the script's own words, or how a submit ended. */
private sealed interface PageMessage {
    data class Update(val text: String) : PageMessage
    data class Result(val call: PluginCallResult) : PageMessage
    /**
     * A `page` reference the installed manifest no longer resolves: the install check
     * guarantees every reference, so only a changed installed copy gets here.
     */
    data object MissingTarget : PageMessage
}

/** A script at work for the page: its last status line and progress (null fraction: unknown). */
private data class PageWork(val status: String? = null, val fraction: Double? = null) {
    fun after(event: PluginScriptEvent): PageWork = when (event) {
        is PluginScriptEvent.Status -> copy(status = event.text)
        is PluginScriptEvent.Progress -> copy(fraction = event.value?.coerceIn(0.0, 1.0))
        is PluginScriptEvent.Open -> this
    }
}

private data class PendingConfirm(
    val action: PluginPageAction.Confirm,
    val component: String,
    val row: PanelItem?,
)

@Composable
private fun PageBody(
    pluginId: String,
    entry: PageEntry,
    onAction: (PluginPageAction, String, PanelItem?) -> Unit,
    onDismiss: () -> Unit,
    onReport: ((String) -> Unit)?,
) {
    Column(Modifier.fillMaxWidth()) {
        // The title and the line under it stay put while the components scroll: a submit from
        // a row far down a long list still shows its progress and outcome where the eye goes.
        Column(
            Modifier.fillMaxWidth().padding(bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PageTitle(entry)
            PageStatus(entry, onReport)
        }
        // Rows (info, switches, choices, list rows) bring the list item's own inset; everything
        // else takes the same inset here, so every label starts on one line.
        Column(
            Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when (val state = entry.state) {
                PageState.Loading -> Unit
                PageState.Unsupported -> PageNote(stringResource(R.string.plugin_script_unsupported))
                is PageState.Failed -> {
                    PageNote(
                        state.message ?: state.kind?.let { scriptFailureText(it) } ?: stringResource(R.string.plugin_page_failed),
                        error = true,
                    )
                    Row(Inset, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ActionTextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) }
                        val failure = state.failure
                        if (failure != null && onReport != null) {
                            ActionTextButton(onClick = { onReport(failure) }) {
                                Text(stringResource(R.string.problem_report_entry))
                            }
                        }
                    }
                }
                // The components, rows and values are what the plugin supplied. The person's own
                // typing changes the values too; a keystroke then sets and clears one mark, a
                // few memory writes.
                is PageState.Ready -> CrashGuarded(pluginId, GuardKind.Interface, state, entry.values) {
                    PageComponents(entry, state, onAction)
                }
            }
        }
    }
}

/** Under the title: the script at work (status and progress), else the latest message. */
/**
 * The page's title; a page that declares `info` gets an info button right after it, and the
 * note opens in a dialog, so a fact about the whole page does not take a row in it.
 */
@Composable
private fun PageTitle(entry: PageEntry) {
    val info = entry.info
    if (info == null) {
        Text(entry.title.resolve(), style = MaterialTheme.typography.titleMedium, modifier = Inset)
        return
    }
    var showInfo by rememberSaveable { mutableStateOf(false) }
    Row(Modifier.padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(entry.title.resolve(), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f, fill = false))
        ActionIconButton(onClick = { showInfo = true }) {
            AppIcon(R.drawable.ic_info, description = stringResource(R.string.plugin_page_info))
        }
    }
    if (showInfo) {
        AlertDialog(
            onDismissRequest = { showInfo = false },
            title = { Text(entry.title.resolve()) },
            text = { Text(info.resolve()) },
            confirmButton = {
                ActionTextButton(onClick = { showInfo = false }) { Text(stringResource(R.string.close)) }
            },
        )
    }
}

@Composable
private fun PageStatus(entry: PageEntry, onReport: ((String) -> Unit)?) {
    val work = entry.work
    val shown: Any? = work ?: entry.message
    AnimatedContent(
        targetState = shown,
        transitionSpec = { fadeIn(tween(SHORT_UI_TRANSITION_MS)) togetherWith fadeOut(tween(SHORT_UI_TRANSITION_MS)) },
        contentKey = { it?.javaClass },
        label = "plugin page status",
    ) { current ->
        when (current) {
            is PageWork -> PageWorkLine(current, loading = entry.state == PageState.Loading)
            is PageMessage -> PageMessageLine(current, onReport)
            else -> Unit
        }
    }
}

@Composable
private fun PageWorkLine(work: PageWork, loading: Boolean) {
    Column(Inset, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            work.status ?: stringResource(if (loading) R.string.plugin_panel_loading else R.string.plugin_page_working),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val fraction = work.fraction
        if (fraction == null) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        } else {
            LinearProgressIndicator(progress = { fraction.toFloat() }, modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun PageMessageLine(message: PageMessage, onReport: ((String) -> Unit)?) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        when (message) {
            is PageMessage.Update -> PageNote(message.text)
            PageMessage.MissingTarget -> PageNote(stringResource(R.string.plugin_page_failed), error = true)
            is PageMessage.Result -> {
                val call = message.call
                val failed = call is PluginCallResult.Failed || call == PluginCallResult.Unsupported ||
                    (call is PluginCallResult.Responded && !call.response.ok)
                PageNote(pluginResultText(call), error = failed)
                // Only a run that broke down is reported; a plugin's own "failed" answer is not.
                val broken = call as? PluginCallResult.Failed
                if (broken != null && onReport != null) {
                    ActionTextButton(
                        onClick = { onReport(broken.kind.failureId) },
                        modifier = Inset,
                        contentPadding = PaddingValues(vertical = 12.dp),
                    ) {
                        Text(stringResource(R.string.problem_report_entry))
                    }
                }
            }
        }
    }
}

@Composable
private fun PageComponents(
    entry: PageEntry,
    state: PageState.Ready,
    onAction: (PluginPageAction, String, PanelItem?) -> Unit,
) {
    val values = entry.values
    fun set(id: String, value: Any?) {
        entry.values = values + (id to value)
    }
    val hasLists = state.page.components.any { it is PluginList }
    val listsEmpty = hasLists && state.items.isEmpty()
    // An empty list says so itself unless the page brings its own `empty` text.
    val ownEmpty = state.page.components.any { it is PluginEmpty }
    // A submit with a field that cannot be sent would only come back as the script's error,
    // and one with an unanswered choice would send nothing for it.
    val blocked = state.page.components.any { component ->
        (component is PluginNumberField && pluginNumberProblem(component, values[component.id] as? String ?: "") != null) ||
            (component is PluginRadio && values[component.id] == null)
    }
    state.page.components.forEach { component ->
        PageComponent(component, state, values, entry.submitting, blocked, listsEmpty, ownEmpty, ::set, onAction)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PageComponent(
    component: PluginComponent,
    state: PageState.Ready,
    values: Map<String, Any?>,
    submitting: Boolean,
    blocked: Boolean,
    listsEmpty: Boolean,
    ownEmpty: Boolean,
    set: (String, Any?) -> Unit,
    onAction: (PluginPageAction, String, PanelItem?) -> Unit,
) {
    // An action that reaches the script waits for the running submit and for valid fields.
    fun usable(action: PluginPageAction): Boolean = when (action) {
        PluginPageAction.Submit -> !submitting && !blocked
        is PluginPageAction.Confirm -> usable(action.action)
        else -> true
    }
    when (component) {
        is PluginHeading -> SectionHeading(
            component.text.resolve(),
            modifier = Inset.padding(top = 8.dp),
            style = MaterialTheme.typography.titleSmall,
        )
        is PluginInfo -> ListItem(
            headlineContent = { Text(component.label.resolve()) },
            supportingContent = (values[component.id] as? String ?: component.value?.resolve())?.let { value ->
                { Text(value, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        )
        is PluginActionRow -> {
            val supplied = values[component.id]
            // The script's `false` hides a conditional row; a string is its trailing text.
            // The row folds in and out rather than popping, like any list insert or removal.
            AnimatedVisibility(
                visible = supplied != false,
                enter = fadeIn(tween(SHORT_UI_TRANSITION_MS)) + expandVertically(tween(SHORT_UI_TRANSITION_MS)),
                exit = fadeOut(tween(SHORT_UI_TRANSITION_MS)) + shrinkVertically(tween(SHORT_UI_TRANSITION_MS)),
            ) {
                AppActionRow(
                    label = component.title.resolve(),
                    icon = component.icon?.drawableRes,
                    value = (supplied as? String) ?: component.value?.resolve(),
                    // A row that opens another page says so at its end, like every drill-in row.
                    trailing = if (component.action.opensPage()) {
                        {
                            Icon(
                                painterResource(R.drawable.ic_chevron),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(TRAILING_ICON_SIZE),
                            )
                        }
                    } else {
                        null
                    },
                    onClick = { if (usable(component.action)) onAction(component.action, component.id, null) },
                )
            }
        }
        is PluginTextField -> OutlinedTextField(
            value = values[component.id] as? String ?: "",
            onValueChange = { set(component.id, it) },
            label = { Text(component.label.resolve()) },
            placeholder = component.placeholder?.let { { Text(it.resolve()) } },
            singleLine = !component.multiline,
            minLines = if (component.multiline) 3 else 1,
            visualTransformation = if (component.password) PasswordVisualTransformation() else VisualTransformation.None,
            keyboardOptions = KeyboardOptions(keyboardType = if (component.password) KeyboardType.Password else KeyboardType.Text),
            modifier = Inset.fillMaxWidth(),
        )
        is PluginNumberField -> {
            val text = values[component.id] as? String ?: ""
            val problem = pluginNumberProblem(component, text)
            OutlinedTextField(
                value = text,
                onValueChange = { set(component.id, it) },
                label = { Text(component.label.resolve()) },
                singleLine = true,
                isError = problem != null,
                supportingText = problem?.let { { Text(numberProblemText(component, it)) } },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Inset.fieldError(problem?.let { numberProblemText(component, it) }).fillMaxWidth(),
            )
        }
        is PluginToggle -> SwitchRow(
            label = component.label.resolve(),
            checked = values[component.id] as? Boolean ?: false,
            onChecked = { set(component.id, it) },
        )
        is PluginRadio -> Column {
            Text(component.label.resolve(), style = MaterialTheme.typography.labelLarge, modifier = Inset)
            (state.options[component.id] ?: component.options).forEach { option ->
                ChoiceRow(
                    label = option.label.resolve(),
                    selected = values[component.id] == option.value,
                    onClick = { set(component.id, option.value) },
                )
            }
        }
        is PluginMultiSelect -> Column {
            Text(component.label.resolve(), style = MaterialTheme.typography.labelLarge, modifier = Inset)
            @Suppress("UNCHECKED_CAST")
            val selected = values[component.id] as? List<String> ?: emptyList()
            (state.options[component.id] ?: component.options).forEach { option ->
                val checked = option.value in selected
                ListItem(
                    headlineContent = { Text(option.label.resolve()) },
                    leadingContent = { Checkbox(checked = checked, onCheckedChange = null) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.actionCheckbox(checked) {
                        set(component.id, if (checked) selected - option.value else selected + option.value)
                    },
                )
            }
        }
        is PluginSlider -> Column(Inset) {
            val value = (values[component.id] as? Double ?: component.min).toFloat()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(component.label.resolve(), style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
                Text(numberText(value.toDouble()), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            val steps = if (component.step > 0) ((component.max - component.min) / component.step).toInt() - 1 else 0
            Slider(
                value = value,
                onValueChange = { set(component.id, it.toDouble()) },
                valueRange = component.min.toFloat()..component.max.toFloat(),
                steps = steps.coerceAtLeast(0),
            )
        }
        is PluginList -> if (state.items.isEmpty()) {
            if (!ownEmpty) PageNote(stringResource(R.string.plugin_panel_empty))
        } else {
            Column {
                component.title?.let { title ->
                    SectionHeading(title.resolve(), modifier = Inset, style = MaterialTheme.typography.titleSmall)
                }
                state.items.forEach { item ->
                    val action = component.action
                    // The row the script flags as the current value says so in words, for sight and speech.
                    val current = if (item.selected) stringResource(R.string.plugin_item_current) else null
                    if (action != null) {
                        AppActionRow(
                            label = item.title,
                            supporting = item.subtitle,
                            value = current,
                            valueColor = MaterialTheme.colorScheme.primary,
                            onClick = { if (usable(action)) onAction(action, component.id, item) },
                        )
                    } else {
                        ListItem(
                            headlineContent = { Text(item.title) },
                            supportingContent = item.subtitle?.let { { Text(it) } },
                            trailingContent = current?.let { { Text(it, color = MaterialTheme.colorScheme.primary) } },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        )
                    }
                }
            }
        }
        // The script's `false` hides the row, as for an action row: a button that cannot do
        // anything right now does not appear.
        is PluginButtons -> AnimatedVisibility(
            visible = values[component.id] != false,
            enter = fadeIn(tween(SHORT_UI_TRANSITION_MS)) + expandVertically(tween(SHORT_UI_TRANSITION_MS)),
            exit = fadeOut(tween(SHORT_UI_TRANSITION_MS)) + shrinkVertically(tween(SHORT_UI_TRANSITION_MS)),
        ) { FlowRow(
            modifier = Inset,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            component.buttons.forEachIndexed { index, button ->
                val label = button.label?.resolve() ?: stringResource(R.string.plugin_panel_submit)
                val content: @Composable () -> Unit = {
                    button.icon?.let {
                        Icon(painterResource(it.drawableRes), contentDescription = null, modifier = Modifier.size(INLINE_ICON_SIZE))
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(label)
                }
                val enabled = usable(button.action)
                val onClick = { onAction(button.action, component.id, null) }
                // The first button is the page's main action; the rest stay secondary.
                if (index == 0) {
                    Button(onClick = onClick, enabled = enabled, contentPadding = ButtonDefaults.ContentPadding) { content() }
                } else {
                    OutlinedButton(onClick = onClick, enabled = enabled) { content() }
                }
            }
        } }
        is PluginProgress -> Column(Inset, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            component.label?.let { Text(it.resolve(), style = MaterialTheme.typography.labelLarge) }
            val fraction = values[component.id] as? Double
            if (fraction == null) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            } else {
                LinearProgressIndicator(progress = { fraction.toFloat() }, modifier = Modifier.fillMaxWidth())
            }
        }
        is PluginEmpty -> if (listsEmpty) PageNote(component.text.resolve())
    }
}

@Composable
private fun numberProblemText(field: PluginNumberField, problem: PluginNumberProblem): String = when (problem) {
    PluginNumberProblem.NotNumber -> stringResource(R.string.plugin_page_number_invalid)
    PluginNumberProblem.OutOfRange -> stringResource(
        R.string.plugin_page_number_range, numberText(field.min ?: 0.0), numberText(field.max ?: 0.0),
    )
    PluginNumberProblem.BelowMin -> stringResource(R.string.plugin_page_number_min, numberText(field.min ?: 0.0))
    PluginNumberProblem.AboveMax -> stringResource(R.string.plugin_page_number_max, numberText(field.max ?: 0.0))
}

@Composable
private fun PageNote(text: String, error: Boolean = false) {
    Text(
        text,
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Inset.padding(vertical = 4.dp),
    )
}

/** The side inset of everything on a page that is not a list row. */
private val Inset = Modifier.padding(horizontal = 16.dp)
