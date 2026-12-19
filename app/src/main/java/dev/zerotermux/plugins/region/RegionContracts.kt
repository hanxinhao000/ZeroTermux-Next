package dev.zerotermux.plugins.region

import dev.zerotermux.plugins.region.RegionBehavior.Cancel
import dev.zerotermux.plugins.region.RegionBehavior.ModifyArgs
import dev.zerotermux.plugins.region.RegionBehavior.ModifyResult
import dev.zerotermux.plugins.region.RegionBehavior.Observe
import dev.zerotermux.plugins.region.RegionBehavior.Replace
import dev.zerotermux.plugins.region.RegionFieldAccess.AppendOnly
import dev.zerotermux.plugins.region.RegionFieldAccess.Modifiable
import dev.zerotermux.plugins.region.RegionSensitivity.HighRisk
import dev.zerotermux.plugins.region.RegionSensitivity.Normal
import dev.zerotermux.plugins.region.RegionSensitivity.Sensitive
import dev.zerotermux.plugins.region.RegionType.Bytes
import dev.zerotermux.plugins.region.RegionType.Choice
import dev.zerotermux.plugins.region.RegionType.Document
import dev.zerotermux.plugins.region.RegionType.Flag
import dev.zerotermux.plugins.region.RegionType.Integer
import dev.zerotermux.plugins.region.RegionType.ListOf
import dev.zerotermux.plugins.region.RegionType.Localized
import dev.zerotermux.plugins.region.RegionType.Record
import dev.zerotermux.plugins.region.RegionType.Text
import dev.zerotermux.plugins.region.RegionType.TextMap

/** The contracts one app version supports, looked up by exact id. */
internal class RegionCatalog(val contracts: List<RegionContract>) {
    private val byId: Map<RegionId, RegionContract> = contracts.associateBy { it.id }

    init {
        require(byId.size == contracts.size) { "a region id appears twice in the catalog" }
    }

    fun find(id: RegionId): RegionContract? = byId[id]

    /** Whether some major version of [name] exists, to tell an old or future version from a typo. */
    fun knowsName(name: String): Boolean = contracts.any { it.id.name == name }
}

/**
 * The regions this version opens. The first batch carries the schema 2 extension points
 * over (the environment and session lifecycle, and the surfaces old contributions draw
 * on) plus the end of the settings page; the terminal regions after it are experimental
 * skeletons for opening the terminal fully, and may change before they are stable.
 */
internal object RegionContracts {

    private val RUNTIMES = Choice(listOf("termux", "proot", "chroot-ng", "chroot", "plugin"))
    private val RUN_MODES = Choice(listOf("background", "session"))

    private val OS = Record(
        listOf(
            RegionField("id", Text, "The os-release ID, lowercased; termux for a Termux environment."),
            RegionField("idLike", ListOf(Text), "The os-release ID_LIKE words, lowercased."),
            RegionField("versionId", Text, "The os-release VERSION_ID.", required = false),
        ),
    )

    /** The environment as protocol 2 requests describe it, plus the name the person sees. */
    private val ENVIRONMENT = Record(
        listOf(
            RegionField("id", Integer, "The environment's id."),
            RegionField("name", Text, "The name the person sees."),
            RegionField("os", OS, "The guest's os-release identity; empty words when it could not be read."),
            RegionField("runtime", RUNTIMES, "The runtime engine, with the protocol 2 names."),
            RegionField("root", Flag, "Whether programs in it run as uid 0."),
        ),
    )

    private val SESSION = Record(
        listOf(
            RegionField("id", Integer, "The session's id."),
            RegionField("environmentId", Integer, "The id of the environment the session runs in."),
            RegionField("title", Text, "The session's title.", required = false),
        ),
    )

    /** What a toolbar item, key, gesture or decoration does; always one of the host's own actions. */
    private val ACTION = Record(
        listOf(
            RegionField(
                "kind",
                Choice(listOf("send-text", "run-action", "open-page", "host-command")),
                "Which kind of action.",
            ),
            RegionField("text", Text, "The text sent, for send-text.", required = false),
            RegionField(
                "target",
                Text,
                "An action, page or panel id of the same plugin, for run-action and open-page.",
                required = false,
            ),
            RegionField(
                "command",
                Choice(
                    listOf(
                        "paste", "new-session", "switch-session", "toggle-keyboard",
                        "font-larger", "font-smaller",
                    ),
                ),
                "The host command, for host-command.",
                required = false,
            ),
        ),
    )

    /** An appended key, as schema 2 extraKeyAdditions write them. */
    private val KEY = Record(
        listOf(
            RegionField("kind", Choice(listOf("text", "action", "page")), "What the key does."),
            RegionField("text", Text, "The text a text key sends, which is also its label.", required = false),
            RegionField("label", Localized, "The label of an action or page key.", required = false),
            RegionField("icon", Text, "One of the app's icon names.", required = false),
            RegionField(
                "target",
                Text,
                "The action, page or panel id of the same plugin the key runs or opens.",
                required = false,
            ),
            RegionField("run", RUN_MODES, "How an action key's work runs.", required = false),
        ),
    )

    private val ENVIRONMENT_ARG = RegionField("environment", ENVIRONMENT, "The environment concerned.")
    private val SESSION_ARG = RegionField("session", SESSION, "The session concerned.")

    val EnvironmentCreate = RegionContract(
        id = RegionId("environment.create", 1),
        category = RegionCategory.Blocking,
        experimental = false,
        behaviors = mapOf(
            Observe to RegionBehaviorTerms(Normal),
            ModifyArgs to RegionBehaviorTerms(Sensitive),
            Cancel to RegionBehaviorTerms(Normal),
        ),
        args = listOf(
            RegionField("name", Text, "The name the person entered.", access = Modifiable),
            RegionField(
                "distribution",
                Text,
                "The distribution being installed, lowercased, such as debian; termux for a Termux environment.",
            ),
            RegionField("runtime", RUNTIMES, "The runtime engine the environment will use."),
            RegionField(
                "pluginRuntime",
                Record(
                    listOf(
                        RegionField("plugin", Text, "The id of the plugin that provides the runtime."),
                        RegionField("runtime", Text, "The runtime's id within that plugin."),
                    ),
                ),
                "The plugin runtime, when runtime is plugin.",
                required = false,
            ),
            RegionField(
                "profile",
                Text,
                "The id of the configuration profile the environment will use; absent for the default.",
                required = false,
                access = Modifiable,
            ),
        ),
        result = listOf(
            RegionField(
                "environment",
                ENVIRONMENT,
                "The record the host created; it reads installing until the install finishes.",
            ),
        ),
        invariants = listOf(
            RegionInvariant.CreateValidatedLikeForm,
            RegionInvariant.CreateRecordFromHost,
            RegionInvariant.CreateCompletionNotified,
        ),
    )

    val EnvironmentStart = RegionContract(
        id = RegionId("environment.start", 1),
        category = RegionCategory.Blocking,
        experimental = false,
        behaviors = mapOf(
            Observe to RegionBehaviorTerms(Normal),
            ModifyArgs to RegionBehaviorTerms(Sensitive),
            Cancel to RegionBehaviorTerms(Normal),
            Replace to RegionBehaviorTerms(Sensitive),
        ),
        args = listOf(
            ENVIRONMENT_ARG,
            RegionField(
                "variables",
                TextMap,
                "Variables added to the environment of the sessions this start brings up.",
                access = AppendOnly,
            ),
            RegionField(
                "binds",
                ListOf(
                    Record(
                        listOf(
                            RegionField("source", Text, "A directory inside the plugin's own package or data directory."),
                            RegionField("target", Text, "Where it appears inside the environment."),
                        ),
                    ),
                ),
                "Directories bound into the environment.",
                access = AppendOnly,
            ),
        ),
        result = listOf(
            RegionField("started", Flag, "Whether the environment's process came up."),
        ),
        invariants = listOf(
            RegionInvariant.RunningMeansLiveProcess,
            RegionInvariant.OwnDirectoryBindsOnly,
            RegionInvariant.ReplaceOwnRuntimeOnly,
        ),
    )

    val EnvironmentStop = RegionContract(
        id = RegionId("environment.stop", 1),
        category = RegionCategory.Blocking,
        experimental = false,
        behaviors = mapOf(
            Observe to RegionBehaviorTerms(Normal),
            Replace to RegionBehaviorTerms(Sensitive),
        ),
        args = listOf(ENVIRONMENT_ARG),
        result = emptyList(),
        invariants = listOf(
            RegionInvariant.StopAlwaysHappens,
            RegionInvariant.ReplaceOwnRuntimeOnly,
        ),
    )

    val SessionOpen = RegionContract(
        id = RegionId("session.open", 1),
        category = RegionCategory.Blocking,
        experimental = false,
        behaviors = mapOf(
            Observe to RegionBehaviorTerms(Normal),
            ModifyArgs to RegionBehaviorTerms(Sensitive),
            Cancel to RegionBehaviorTerms(Normal),
            Replace to RegionBehaviorTerms(Sensitive),
        ),
        args = listOf(
            ENVIRONMENT_ARG,
            RegionField(
                "command",
                ListOf(Text),
                "The program and its arguments; the environment's login shell unless changed.",
                access = Modifiable,
            ),
            RegionField(
                "workingDirectory",
                Text,
                "The directory the program starts in; the home directory when absent.",
                required = false,
                access = Modifiable,
            ),
            RegionField("variables", TextMap, "The environment variables of the session's program.", access = Modifiable),
            RegionField("title", Text, "The session's title.", required = false, access = Modifiable),
        ),
        result = listOf(
            RegionField(
                "session",
                SESSION,
                "The session the host opened; a replacement leaves it out and the host fills it in.",
                required = false,
            ),
            RegionField(
                "command",
                ListOf(Text),
                "The program and its arguments a replacement supplies; the host opens the session with it.",
                required = false,
            ),
        ),
        invariants = listOf(
            RegionInvariant.PersonOpenedSessionsOnly,
            RegionInvariant.LocalSessionsOnly,
            RegionInvariant.SessionReplaceSuppliesCommand,
        ),
    )

    val SessionClose = RegionContract(
        id = RegionId("session.close", 1),
        category = RegionCategory.Notification,
        experimental = false,
        behaviors = mapOf(Observe to RegionBehaviorTerms(Normal)),
        args = listOf(SESSION_ARG),
        result = emptyList(),
        invariants = listOf(
            RegionInvariant.CloseAlwaysHappens,
            RegionInvariant.LocalSessionsOnly,
        ),
    )

    val SessionOutput = RegionContract(
        id = RegionId("session.output", 1),
        category = RegionCategory.Streaming,
        experimental = false,
        behaviors = mapOf(
            Observe to RegionBehaviorTerms(HighRisk),
            // Rewriting synchronously puts every output chunk through a plugin program;
            // it stays experimental until the round-trip latency is measured on devices.
            ModifyArgs to RegionBehaviorTerms(HighRisk, experimental = true),
        ),
        args = listOf(
            SESSION_ARG,
            RegionField(
                "bytes",
                Bytes,
                "The output as the session wrote it; a rewrite changes what the person's screen shows.",
                access = Modifiable,
            ),
        ),
        result = emptyList(),
        invariants = listOf(
            RegionInvariant.LocalSessionsOnly,
            RegionInvariant.SlowObserverDetached,
            RegionInvariant.RealOutputForAgents,
            RegionInvariant.AgentConfirmationProtected,
        ),
    )

    val SessionInput = RegionContract(
        id = RegionId("session.input", 1),
        category = RegionCategory.Streaming,
        experimental = true,
        behaviors = mapOf(
            Observe to RegionBehaviorTerms(HighRisk),
            ModifyArgs to RegionBehaviorTerms(HighRisk),
            // No replace: the result is empty, so taking a chunk over and dropping it would
            // come out the same and only the words shown to the person would differ.
            Cancel to RegionBehaviorTerms(HighRisk),
        ),
        args = listOf(
            SESSION_ARG,
            RegionField(
                "bytes",
                Bytes,
                "What the person typed or pasted, as it would reach the session.",
                access = Modifiable,
            ),
        ),
        result = emptyList(),
        invariants = listOf(
            RegionInvariant.LocalSessionsOnly,
            RegionInvariant.AgentInputUntouched,
        ),
    )

    val TerminalMenu = RegionContract(
        id = RegionId("terminal.menu", 1),
        category = RegionCategory.Surface,
        experimental = false,
        behaviors = mapOf(ModifyResult to RegionBehaviorTerms(Normal)),
        args = listOf(ENVIRONMENT_ARG, SESSION_ARG),
        result = listOf(
            RegionField(
                "entries",
                ListOf(
                    Record(
                        listOf(
                            RegionField("id", Text, "The entry's id within the plugin."),
                            RegionField("title", Localized, "The entry's title."),
                            RegionField("icon", Text, "One of the app's icon names.", required = false),
                            RegionField(
                                "kind",
                                Choice(listOf("action", "toggle")),
                                "An action runs once; a toggle shows the state the plugin reports.",
                            ),
                            RegionField(
                                "opens",
                                Text,
                                "A page or panel id of the same plugin; absent when the plugin handles the tap.",
                                required = false,
                            ),
                            RegionField("run", RUN_MODES, "How the entry's work runs.", required = false),
                        ),
                    ),
                ),
                "The More menu's plugin entries.",
                access = AppendOnly,
            ),
        ),
        invariants = listOf(
            RegionInvariant.HostDraws,
            RegionInvariant.AppliesWherePluginApplies,
            RegionInvariant.MenuItemsGrouped,
        ),
    )

    val TerminalKeys = RegionContract(
        id = RegionId("terminal.keys", 1),
        category = RegionCategory.Surface,
        experimental = false,
        behaviors = mapOf(ModifyResult to RegionBehaviorTerms(Normal)),
        args = listOf(ENVIRONMENT_ARG),
        result = listOf(
            RegionField(
                "layouts",
                ListOf(
                    Record(
                        listOf(
                            RegionField("id", Text, "The layout's id within the plugin."),
                            RegionField("name", Localized, "The name terminal settings list it under."),
                            RegionField(
                                "rows",
                                ListOf(ListOf(Text)),
                                "Key rows in the extraKeys data-file format.",
                            ),
                        ),
                    ),
                ),
                "Whole layouts the person can pick in terminal settings.",
                access = AppendOnly,
            ),
            RegionField(
                "additions",
                ListOf(KEY),
                "Keys appended after the selected layout's rows.",
                access = AppendOnly,
            ),
        ),
        invariants = listOf(
            RegionInvariant.HostDraws,
            RegionInvariant.AppliesWherePluginApplies,
            RegionInvariant.UserSelectsOne,
            RegionInvariant.KeysAfterLayout,
        ),
    )

    val TerminalStatus = RegionContract(
        id = RegionId("terminal.status", 1),
        category = RegionCategory.Surface,
        experimental = false,
        behaviors = mapOf(ModifyResult to RegionBehaviorTerms(Normal)),
        args = listOf(ENVIRONMENT_ARG, SESSION_ARG),
        result = listOf(
            RegionField(
                "lines",
                ListOf(
                    Record(
                        listOf(
                            RegionField("text", Text, "The status text, in the language of the request's locale."),
                            RegionField(
                                "action",
                                Text,
                                "An action id of the same plugin that a tap on the line runs.",
                                required = false,
                            ),
                        ),
                    ),
                ),
                "Status lines shown below the terminal's top bar.",
                access = AppendOnly,
            ),
        ),
        invariants = listOf(
            RegionInvariant.HostDraws,
            RegionInvariant.AppliesWherePluginApplies,
            RegionInvariant.StatusEndsWithSession,
        ),
    )

    val TerminalColorScheme = RegionContract(
        id = RegionId("terminal.colorScheme", 1),
        category = RegionCategory.Surface,
        experimental = false,
        behaviors = mapOf(ModifyResult to RegionBehaviorTerms(Normal)),
        args = listOf(ENVIRONMENT_ARG),
        result = listOf(
            RegionField(
                "schemes",
                ListOf(
                    Record(
                        listOf(
                            RegionField("id", Text, "The scheme's id within the plugin."),
                            RegionField("name", Localized, "The name settings list it under."),
                            RegionField(
                                "colors",
                                TextMap,
                                "Color keys to #RRGGBB or #AARRGGBB, in the colorSchemes data-file format.",
                            ),
                        ),
                    ),
                ),
                "Color schemes the person can pick.",
                access = AppendOnly,
            ),
        ),
        invariants = listOf(
            RegionInvariant.HostDraws,
            RegionInvariant.UserSelectsOne,
        ),
    )

    val EnvironmentDetails = RegionContract(
        id = RegionId("environment.details", 1),
        category = RegionCategory.Surface,
        experimental = false,
        behaviors = mapOf(ModifyResult to RegionBehaviorTerms(Normal)),
        args = listOf(ENVIRONMENT_ARG),
        result = listOf(
            RegionField(
                "rows",
                ListOf(
                    Record(
                        listOf(
                            RegionField("id", Text, "The row's id within the plugin."),
                            RegionField("title", Localized, "The row's label."),
                            RegionField("text", Text, "The latest line an info row reported.", required = false),
                            RegionField(
                                "opens",
                                Text,
                                "A page or panel id of the same plugin; absent when the plugin handles the tap.",
                                required = false,
                            ),
                            RegionField("run", RUN_MODES, "How the row's work runs.", required = false),
                        ),
                    ),
                ),
                "Rows of the plugin group on the environment details page.",
                access = AppendOnly,
            ),
        ),
        invariants = listOf(
            RegionInvariant.HostDraws,
            RegionInvariant.AppliesWherePluginApplies,
            RegionInvariant.InfoRowMergesAction,
        ),
    )

    val PluginSettings = RegionContract(
        id = RegionId("plugin.settings", 1),
        category = RegionCategory.Surface,
        experimental = false,
        behaviors = mapOf(ModifyResult to RegionBehaviorTerms(Normal)),
        args = listOf(
            RegionField("plugin", Text, "The id of the plugin whose detail page is drawn."),
        ),
        result = listOf(
            RegionField(
                "opens",
                Text,
                "The page or panel id the detail page opens as the plugin's settings.",
                required = false,
                access = Modifiable,
            ),
        ),
        invariants = listOf(
            RegionInvariant.HostDraws,
            RegionInvariant.OwnDetailPageOnly,
        ),
    )

    val HomeEntries = RegionContract(
        id = RegionId("home.entries", 1),
        category = RegionCategory.Surface,
        experimental = false,
        behaviors = mapOf(ModifyResult to RegionBehaviorTerms(Normal)),
        args = emptyList(),
        result = listOf(
            RegionField(
                "entries",
                ListOf(
                    Record(
                        listOf(
                            RegionField("id", Text, "The entry's id within the plugin."),
                            RegionField("title", Localized, "The entry's title."),
                            RegionField("icon", Text, "One of the app's icon names.", required = false),
                            RegionField(
                                "target",
                                Text,
                                "The action, page or panel id of the same plugin the entry runs or opens.",
                            ),
                        ),
                    ),
                ),
                "Entries the person may add to the home page's plugin group.",
                access = AppendOnly,
            ),
        ),
        invariants = listOf(
            RegionInvariant.HostDraws,
            RegionInvariant.PersonAddsHomeEntries,
        ),
    )

    val SettingsEntries = RegionContract(
        id = RegionId("settings.entries", 1),
        category = RegionCategory.Surface,
        experimental = false,
        behaviors = mapOf(ModifyResult to RegionBehaviorTerms(Normal)),
        args = emptyList(),
        result = listOf(
            RegionField(
                "rows",
                ListOf(
                    Record(
                        listOf(
                            RegionField("id", Text, "The row's id within the plugin."),
                            RegionField("title", Localized, "The row's label."),
                            RegionField(
                                "kind",
                                Choice(listOf("page", "toggle", "action")),
                                "Opens a page or panel, flips a switch, or runs an action.",
                            ),
                            RegionField(
                                "opens",
                                Text,
                                "The page or panel id of the same plugin, for page rows.",
                                required = false,
                            ),
                            RegionField("state", Flag, "A toggle's current state.", required = false),
                        ),
                    ),
                ),
                "Rows in the last group of the settings page.",
                access = AppendOnly,
            ),
        ),
        invariants = listOf(
            RegionInvariant.HostDraws,
            RegionInvariant.SettingsLastGroup,
        ),
    )

    val TerminalLayout = RegionContract(
        id = RegionId("terminal.layout", 1),
        category = RegionCategory.Surface,
        experimental = true,
        behaviors = mapOf(ModifyResult to RegionBehaviorTerms(Normal)),
        args = listOf(ENVIRONMENT_ARG, SESSION_ARG),
        result = listOf(
            RegionField(
                "layouts",
                ListOf(
                    Record(
                        listOf(
                            RegionField("id", Text, "The layout's id within the plugin."),
                            RegionField("name", Localized, "The name terminal settings list it under."),
                            RegionField(
                                "tree",
                                Document("terminal-layout@1"),
                                "The layout tree: host containers and leaves the app draws.",
                            ),
                        ),
                    ),
                ),
                "Whole terminal layouts the person can pick in terminal settings.",
                access = AppendOnly,
            ),
        ),
        invariants = listOf(
            RegionInvariant.HostDraws,
            RegionInvariant.UserSelectsOne,
            RegionInvariant.LayoutRenderableOnly,
            RegionInvariant.LayoutFallsBack,
            RegionInvariant.RestoreOutsideTerminal,
            RegionInvariant.SessionViewKept,
            RegionInvariant.RemoteWebDefaultLayout,
            RegionInvariant.AgentConfirmationProtected,
        ),
    )

    val TerminalGesture = RegionContract(
        id = RegionId("terminal.gesture", 1),
        category = RegionCategory.Surface,
        experimental = true,
        behaviors = mapOf(ModifyResult to RegionBehaviorTerms(Normal)),
        args = listOf(ENVIRONMENT_ARG, SESSION_ARG),
        result = listOf(
            RegionField(
                "bindings",
                ListOf(
                    Record(
                        listOf(
                            RegionField(
                                "gesture",
                                Choice(
                                    listOf(
                                        "tap", "double-tap", "long-press", "swipe-left", "swipe-right",
                                        "swipe-up", "swipe-down", "pinch",
                                    ),
                                ),
                                "The gesture on the terminal view.",
                            ),
                            RegionField("action", ACTION, "What the gesture does."),
                        ),
                    ),
                ),
                "What each gesture does, the app's own bindings included.",
                access = Modifiable,
            ),
            RegionField(
                "selection",
                Record(
                    listOf(
                        RegionField(
                            "wordCharacters",
                            Text,
                            "Characters besides letters and digits that word selection keeps together.",
                            required = false,
                        ),
                    ),
                ),
                "Text selection rules.",
                required = false,
                access = Modifiable,
            ),
        ),
        invariants = listOf(
            RegionInvariant.HostDraws,
            RegionInvariant.HostActionsOnly,
        ),
    )

    val TerminalKeyboard = RegionContract(
        id = RegionId("terminal.keyboard", 1),
        category = RegionCategory.Surface,
        experimental = true,
        behaviors = mapOf(ModifyResult to RegionBehaviorTerms(Normal)),
        args = listOf(ENVIRONMENT_ARG, SESSION_ARG),
        result = listOf(
            RegionField(
                "showOnOpen",
                Flag,
                "Whether the soft keyboard shows when the terminal opens.",
                required = false,
                access = Modifiable,
            ),
            RegionField(
                "suggestions",
                Flag,
                "Whether the soft keyboard may offer suggestions and compose text.",
                required = false,
                access = Modifiable,
            ),
            RegionField(
                "keys",
                ListOf(
                    Record(
                        listOf(
                            RegionField("key", Text, "A key or key combination, such as ctrl+c or volume-down."),
                            RegionField("action", ACTION, "What the key does instead of its default."),
                        ),
                    ),
                ),
                "Key handling: what key presses do.",
                access = Modifiable,
            ),
        ),
        invariants = listOf(
            RegionInvariant.HostDraws,
            RegionInvariant.HostActionsOnly,
        ),
    )

    val TerminalToolbar = RegionContract(
        id = RegionId("terminal.toolbar", 1),
        category = RegionCategory.Surface,
        experimental = true,
        behaviors = mapOf(ModifyResult to RegionBehaviorTerms(Normal)),
        args = listOf(ENVIRONMENT_ARG, SESSION_ARG),
        result = listOf(
            RegionField(
                "items",
                ListOf(
                    Record(
                        listOf(
                            RegionField("id", Text, "The item's id; the app's own items keep theirs."),
                            RegionField("label", Localized, "The item's label, read by the screen reader."),
                            RegionField("icon", Text, "One of the app's icon names.", required = false),
                            RegionField("action", ACTION, "What the item does."),
                        ),
                    ),
                ),
                "The toolbar's items, the app's own included.",
                access = Modifiable,
            ),
        ),
        invariants = listOf(
            RegionInvariant.HostDraws,
            RegionInvariant.HostActionsOnly,
            RegionInvariant.RestoreOutsideTerminal,
        ),
    )

    val TerminalDecorations = RegionContract(
        id = RegionId("terminal.decorations", 1),
        category = RegionCategory.Surface,
        experimental = true,
        behaviors = mapOf(ModifyResult to RegionBehaviorTerms(Normal)),
        args = listOf(ENVIRONMENT_ARG, SESSION_ARG),
        result = listOf(
            RegionField(
                "rules",
                ListOf(
                    Record(
                        listOf(
                            RegionField("id", Text, "The rule's id within the plugin."),
                            RegionField(
                                "match",
                                Choice(listOf("pattern", "osc8-link", "prompt")),
                                "What the rule finds: a pattern, OSC 8 links, or shell prompt marks.",
                            ),
                            RegionField(
                                "pattern",
                                Text,
                                "A regular expression of at most 256 characters, for pattern, in the " +
                                    "host's linear-time syntax: no backreferences or lookaround.",
                                required = false,
                            ),
                            RegionField(
                                "style",
                                Choice(listOf("link", "highlight", "underline", "marker")),
                                "How matches are drawn.",
                            ),
                            RegionField("action", ACTION, "What a tap on a match does.", required = false),
                        ),
                    ),
                ),
                "Rules the host applies while drawing the terminal.",
                access = AppendOnly,
            ),
        ),
        invariants = listOf(
            RegionInvariant.HostDraws,
            RegionInvariant.DecorationsDisplayOnly,
            RegionInvariant.AgentConfirmationProtected,
        ),
    )

    val TerminalRender = RegionContract(
        id = RegionId("terminal.render", 1),
        category = RegionCategory.Surface,
        experimental = true,
        behaviors = mapOf(ModifyResult to RegionBehaviorTerms(Normal)),
        args = listOf(ENVIRONMENT_ARG, SESSION_ARG),
        result = listOf(
            RegionField(
                "renderers",
                ListOf(
                    Record(
                        listOf(
                            RegionField("id", Text, "The renderer setting's id within the plugin."),
                            RegionField("name", Localized, "The name terminal settings list it under."),
                            RegionField(
                                "fontSize",
                                Integer,
                                "The font size in sp, 8 to 28, set once when the person selects it; " +
                                    "pinching and the font size setting still change it.",
                                required = false,
                            ),
                            RegionField(
                                "cursorShape",
                                Choice(listOf("block", "underline", "bar")),
                                "The shape the cursor is drawn in whatever the program asks for; " +
                                    "absent follows the program.",
                                required = false,
                            ),
                            RegionField(
                                "padding",
                                Integer,
                                "Space between the cells and the edges around them, in dp, 0 to 24.",
                                required = false,
                            ),
                            RegionField(
                                "scrollbar",
                                Flag,
                                "Whether a scroll position bar shows while the view is in history.",
                                required = false,
                            ),
                        ),
                    ),
                ),
                "Renderer settings the person can pick in terminal settings.",
                access = AppendOnly,
            ),
        ),
        invariants = listOf(
            RegionInvariant.HostDraws,
            RegionInvariant.UserSelectsOne,
            RegionInvariant.HostRenderOptionsOnly,
        ),
    )

    val all: List<RegionContract> = listOf(
        EnvironmentCreate,
        EnvironmentStart,
        EnvironmentStop,
        SessionOpen,
        SessionClose,
        SessionOutput,
        TerminalMenu,
        TerminalKeys,
        TerminalStatus,
        TerminalColorScheme,
        EnvironmentDetails,
        PluginSettings,
        HomeEntries,
        SettingsEntries,
        TerminalLayout,
        TerminalGesture,
        TerminalKeyboard,
        TerminalToolbar,
        TerminalDecorations,
        TerminalRender,
        SessionInput,
    )

    val catalog: RegionCatalog = RegionCatalog(all)
}
