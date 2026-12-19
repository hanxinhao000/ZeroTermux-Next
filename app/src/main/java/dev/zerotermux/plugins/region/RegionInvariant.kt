package dev.zerotermux.plugins.region

/**
 * A rule a region keeps whatever its links do. Contracts list the ones that apply to them;
 * executors enforce them and the published contract documents carry [text]. Typed rather
 * than free text so code can check that, say, every terminal input region keeps
 * [AgentInputUntouched].
 */
internal enum class RegionInvariant(val text: String) {
    CreateValidatedLikeForm(
        "A changed name or configuration profile passes the same checks the create form applies.",
    ),
    CreateRecordFromHost(
        "The environment record is the one the host creates; no link can forge or alter it.",
    ),
    CreateCompletionNotified(
        "Creation finishes long after the request, once the download and install are done. " +
            "Observers are told about completion asynchronously, outside the chain, with the " +
            "finished record, and cannot hold it up.",
    ),
    RunningMeansLiveProcess(
        "An environment reads running only while the host's own check says so: its process is " +
            "alive, or its runtime's status script reports it running.",
    ),
    OwnDirectoryBindsOnly(
        "Added bind mounts may only expose the plugin's own package and data directories.",
    ),
    ReplaceOwnRuntimeOnly(
        "Replacement applies only to environments run by the replacing plugin's own runtime, " +
            "as a schema 2 runtimes contribution does.",
    ),
    StopAlwaysHappens(
        "The person's stop always takes place. Links may observe it, and a runtime plugin may " +
            "carry it out for its own environments, but none can block or alter it.",
    ),
    PersonOpenedSessionsOnly(
        "Links see only the sessions the person opens. Sessions the AI assistant, an MCP client " +
            "or a plugin's session run opens never enter the chain. The translated schema 2 " +
            "session.opened hook keeps its present reach: every local session process that starts.",
    ),
    SessionReplaceSuppliesCommand(
        "A replacement supplies the session's start command outright, as a runtime's " +
            "runtime.start answer does; the host still opens the session and makes its record.",
    ),
    LocalSessionsOnly(
        "Only local sessions take part; SSH sessions never do.",
    ),
    CloseAlwaysHappens(
        "Closing a session always succeeds; links are told afterwards and cannot hold it up.",
    ),
    SlowObserverDetached(
        "An observer that falls behind is detached on its own; the session and the other " +
            "observers carry on.",
    ),
    AgentInputUntouched(
        "Input the AI assistant, an MCP client or a plugin's session run sends never enters " +
            "the chain, so nothing after their confirmation can change what runs. Input typed " +
            "on the remote web page is the person's own and passes through the chain.",
    ),
    RealOutputForAgents(
        "When a link rewrites output, the person's screen and the screen reader show the " +
            "rewritten text, while AI screen reading, MCP and the remote web page receive the " +
            "real output, so no plugin can feed text to the AI.",
    ),
    AgentConfirmationProtected(
        "The AI and MCP command confirmations stay out of plugin reach: the confirmation " +
            "dialog, the AI and MCP command marks and the read-only check.",
    ),
    HostDraws(
        "The app draws everything with its own components; plugins supply data only.",
    ),
    AppliesWherePluginApplies(
        "Entries show only in environments the plugin applies to.",
    ),
    MenuItemsGrouped(
        "Plugin items are grouped by plugin, below the app's own items and above Close session.",
    ),
    UserSelectsOne(
        "A whole option, such as a layout or a color scheme, takes effect only once the person " +
            "selects it in settings; installing a plugin never switches it, and one option is " +
            "in effect at a time.",
    ),
    KeysAfterLayout(
        "Added keys follow the selected layout's own rows; a layout has at most 5 rows of " +
            "14 keys.",
    ),
    StatusEndsWithSession(
        "A status line lasts while its session is open and disappears when it closes.",
    ),
    InfoRowMergesAction(
        "An info row and an action that opens the same interface show as one row.",
    ),
    OwnDetailPageOnly(
        "Only the plugin's own detail page shows the entry, and it opens one of the plugin's " +
            "own pages or panels.",
    ),
    PersonAddsHomeEntries(
        "Entries appear on the home page only after the person adds them, in the person's order.",
    ),
    SettingsLastGroup(
        "Rows sit in the last group of the settings page, grouped by plugin. A schema 2 " +
            "plugin's settings entry appears there without any new manifest key.",
    ),
    LayoutRenderableOnly(
        "A layout is checked only for whether it can be drawn, with exactly one terminal view " +
            "of the current session; no button is required.",
    ),
    LayoutFallsBack(
        "A layout that fails its check or cannot be drawn brings back the default layout. When a " +
            "plugin program exits, its last valid layout stays. A circuit breaker or the person's " +
            "pause hides that plugin's layout. Repair mode always uses the default.",
    ),
    RestoreOutsideTerminal(
        "Restoring the default terminal stays reachable outside the terminal, whatever a " +
            "plugin removes from it.",
    ),
    SessionViewKept(
        "Layout changes never recreate a session's terminal emulator or its screen reader node.",
    ),
    RemoteWebDefaultLayout(
        "The remote web page always uses the default layout and shows the real output.",
    ),
    HostActionsOnly(
        "Actions come from the host's fixed set: send text, run a plugin action, open a plugin " +
            "page, or a host command. Plugins cannot define new host commands.",
    ),
    DecorationsDisplayOnly(
        "Decorations change only how output looks. The byte stream and the screen content stay " +
            "as they are, so the AI, MCP, the remote web page and the screen reader read the " +
            "real output.",
    ),
    HostRenderOptionsOnly(
        "Renderer settings choose among the host's own drawing options: font size, cursor " +
            "shape, padding and the scroll bar. They change only how the terminal is drawn, " +
            "never the byte stream or the screen content.",
    ),
}
