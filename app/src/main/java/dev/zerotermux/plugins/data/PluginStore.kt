package dev.zerotermux.plugins.data

import android.content.Context
import android.util.Log
import androidx.compose.ui.graphics.vector.ImageVector
import dev.zerotermux.BuildConfig
import dev.zerotermux.common.PathIcon
import dev.zerotermux.common.PathIconResult
import dev.zerotermux.common.GuardKind
import dev.zerotermux.common.RepairMode
import dev.zerotermux.common.withCrashGuard
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.plugins.DEFAULT_SCROLLBACK_LINES
import dev.zerotermux.plugins.DEFAULT_TERMINAL_FONT_SIZE
import dev.zerotermux.plugins.SCROLLBACK_CHOICES
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.PluginColorSchemeEntry
import dev.zerotermux.plugins.PluginContributions
import dev.zerotermux.plugins.PluginImportResult
import dev.zerotermux.plugins.PluginInspection
import dev.zerotermux.plugins.PluginInstall
import dev.zerotermux.plugins.PluginKeyLayoutEntry
import dev.zerotermux.plugins.PluginManifest
import dev.zerotermux.plugins.PluginRejectDetail
import dev.zerotermux.plugins.PluginRejectReason
import dev.zerotermux.plugins.deps.InstalledDepNode
import dev.zerotermux.plugins.deps.PluginDepNode
import dev.zerotermux.plugins.deps.PluginDependencyImpact
import dev.zerotermux.plugins.deps.evaluatePluginDependencies
import dev.zerotermux.plugins.deps.pluginsAffectedByDisable
import dev.zerotermux.plugins.deps.pluginsAffectedByUninstall
import dev.zerotermux.plugins.deps.resolvePluginDependencies
import dev.zerotermux.plugins.PluginRequires
import dev.zerotermux.plugins.PluginTerminalColors
import dev.zerotermux.plugins.RepairPlugin
import dev.zerotermux.plugins.TERMUX_CONFIG_LAYOUT_KEY
import dev.zerotermux.plugins.TERMINAL_FONT_SIZES
import dev.zerotermux.plugins.layout.PluginTerminalLayoutEntry
import dev.zerotermux.plugins.layout.TerminalLayoutCheck
import dev.zerotermux.plugins.layout.TerminalLayoutKey
import dev.zerotermux.plugins.layout.TerminalLayoutProblem
import dev.zerotermux.plugins.layout.TerminalLayoutTargets
import dev.zerotermux.sync.SyncPluginEntry
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException


/**
 * The plugin store: plugins installed from `.ztplugin` files under the plugins root.
 * Disk state is rescanned after every change; user choices (enabled, environment scope,
 * style selections) live in [PluginStateStore].
 */
internal class PluginStore(
    private val pluginsRoot: File,
    private val dataRoot: File,
    private val state: PluginStateStore,
    repairMode: Boolean = false,
) {
    constructor(context: Context, repairMode: Boolean = false) : this(
        File(context.filesDir, PluginDirs.ROOT),
        File(context.filesDir, PluginDirs.DATA),
        SharedPluginStateStore(context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)),
        repairMode,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** One installed plugin version on disk, with its data files already parsed. */
    private data class DiskPlugin(
        val manifest: PluginManifest,
        val previousVersion: String?,
        val colorSchemes: List<PluginColorSchemeEntry>,
        val keyLayouts: List<PluginKeyLayoutEntry>,
        val terminalLayouts: List<PluginTerminalLayoutEntry> = emptyList(),
        /** The version directory's content differs from the hash recorded at install. */
        val tampered: Boolean,
        /** plugin.json declares manifest schema 1: disabled until a schema-2 package replaces it. */
        val outdatedSchema: Boolean,
        val icon: ImageVector? = null,
    )

    // Written on the store's IO scope, read when publishing on any thread.
    @Volatile
    private var diskPlugins: List<DiskPlugin> = emptyList()

    private val statesResult = state.readStates()
    private val integrityResult = state.readIntegrity()

    @Volatile
    private var savedStates: Map<String, SavedPluginState> =
        (statesResult as? PluginStates.Loaded)?.states.orEmpty()

    /** Install-time content hashes by plugin id and version directory name. */
    @Volatile
    private var integrity: Map<String, Map<String, String>> =
        (integrityResult as? PluginIntegrityRecords.Loaded)?.records.orEmpty()

    /**
     * Stored plugin data that could not be decoded at startup. While a kind is listed
     * here its writes stay frozen — persisting the in-memory map would overwrite bytes
     * this session could not read — and the interface reports the failure instead of
     * showing defaults as if nothing were wrong.
     */
    private val _storeFailures = MutableStateFlow(
        setOfNotNull(
            PluginStoreFailure.StatesUnreadable.takeIf { statesResult is PluginStates.Unreadable },
            PluginStoreFailure.IntegrityUnreadable.takeIf { integrityResult is PluginIntegrityRecords.Unreadable },
        ),
    )
    val storeFailures = _storeFailures.asStateFlow()

    // savedStates is read on any thread but rewritten as a whole; the lock keeps the
    // read-modify-write sequences below from dropping each other's updates.
    private val statesLock = Any()

    private val _plugins = MutableStateFlow<List<InstalledPlugin>>(emptyList())
    private val _installed = MutableStateFlow<Map<String, PluginInstall>>(emptyMap())
    private val _colorSchemes = MutableStateFlow<List<PluginColorSchemeEntry>>(emptyList())
    private val _keyLayouts = MutableStateFlow<List<PluginKeyLayoutEntry>>(emptyList())

    /** Real plugins installed from `.ztplugin` files, with their manifests and saved state. */
    val plugins = _plugins.asStateFlow()

    /** Installed state by plugin id for the market and detail pages. */
    val installed = _installed.asStateFlow()

    /** Terminal color schemes contributed by enabled plugins. */
    val colorSchemes = _colorSchemes.asStateFlow()

    /** Selectable extra-keys layouts: enabled plugins' contributions, then the `.termux`-loaded one when present. */
    val keyLayouts = _keyLayouts.asStateFlow()

    private val _terminalLayouts = MutableStateFlow<List<PluginTerminalLayoutEntry>>(emptyList())

    /** The enabled plugins' terminal layouts, each with the check its file got (spec 6.2). */
    val terminalLayouts = _terminalLayouts.asStateFlow()

    /** The selected color scheme's key ("pluginId/contributionId"); null is the default scheme. */
    private val _colorSelection = MutableStateFlow(state.readSelection(KEY_COLOR_SCHEME))
    val colorSelection = _colorSelection.asStateFlow()

    /** The selected extra-keys layout's key; null is the built-in layout. */
    private val _keySelection = MutableStateFlow(state.readSelection(KEY_KEY_LAYOUT))
    val keySelection = _keySelection.asStateFlow()

    // The picked terminal layout, "<plugin id>/<layout id>"; null is the default terminal.
    private val _layoutSelection = MutableStateFlow(state.readSelection(KEY_TERMINAL_LAYOUT))
    val layoutSelection = _layoutSelection.asStateFlow()

    /** Whether the terminal cursor blinks; on unless the user turned it off. */
    private val _cursorBlink = MutableStateFlow(state.readToggle(KEY_CURSOR_BLINK) ?: true)
    val cursorBlink = _cursorBlink.asStateFlow()

    /** Whether the terminal page's bars stay dark whatever the app's mode; off, they follow the app. */
    private val _barDark = MutableStateFlow(state.readToggle(KEY_BAR_DARK) ?: false)
    val barDark = _barDark.asStateFlow()

    /** The person's own terminal colors; null until they first choose custom colors. */
    private val _customColors = MutableStateFlow(state.readSelection(KEY_CUSTOM_COLORS)?.let(::decodeTerminalColors))
    val customColors = _customColors.asStateFlow()

    /** The extra-keys layout last loaded from an environment's `.termux` config; null until one is applied. */
    private val _fileKeyLayout = MutableStateFlow(state.readSelection(KEY_FILE_KEY_LAYOUT)?.let(::decodeKeyLayout))

    /** The terminal font size in sp; kept on this device, since it depends on the screen. */
    private val _fontSize = MutableStateFlow(
        state.readSelection(KEY_FONT_SIZE)?.toIntOrNull()?.takeIf { it in TERMINAL_FONT_SIZES }
            ?: DEFAULT_TERMINAL_FONT_SIZE,
    )
    val fontSize = _fontSize.asStateFlow()

    /** Lines of scrollback new sessions keep; kept on this device, since memory differs per device. */
    private val _scrollbackLines = MutableStateFlow(
        state.readSelection(KEY_SCROLLBACK)?.toIntOrNull()?.takeIf { it in SCROLLBACK_CHOICES }
            ?: DEFAULT_SCROLLBACK_LINES,
    )
    val scrollbackLines = _scrollbackLines.asStateFlow()

    fun setScrollbackLines(lines: Int) {
        _scrollbackLines.value = lines
        state.writeSelection(KEY_SCROLLBACK, lines.toString())
    }

    /** Completed once the first disk scan finished; mutations wait for it so they never race it. */
    private val ready = CompletableDeferred<Unit>()

    /**
     * Returns once the first disk scan has published [plugins], or at once in repair mode,
     * which scans nothing. Before that the list is empty because nothing has been read yet,
     * not because nothing is installed, so code that acts on a plugin's absence (cancelling
     * its jobs, skipping its run) waits here first.
     */
    suspend fun awaitLoaded() {
        ready.await()
    }

    /**
     * Repair mode: nothing is scanned, committed or published — a startup crash a plugin
     * could cause cannot happen while repairing. Saved choices stay untouched, so
     * [exitRepair] brings every plugin back exactly as it was.
     */
    @Volatile
    private var repairSession = repairMode

    /** App-wired secret storage; a plugin's secrets drop when it is uninstalled. */
    @Volatile
    var secrets: PluginSecrets? = null

    /** App-wired run records; a plugin's records clear when it is uninstalled. */
    @Volatile
    var runRecords: PluginRunRecords? = null

    /** App-wired entry-point cleanup; a plugin's pins, boot toggles and home rows drop on uninstall. */
    @Volatile
    var entryCleanup: (String) -> Unit = {}

    /** App-wired program host cleanup: ends the plugin's programs and deletes its stored state on uninstall. */
    @Volatile
    var programCleanup: suspend (String) -> Unit = {}

    /** App-wired environment cleanup: removes the plugin's mountpoints from the environments on uninstall. */
    @Volatile
    var mountPointCleanup: (String) -> Unit = {}

    /** Whether plugins are dormant for repair mode; the app layer's exit path checks it
     *  before running the work repair deferred, which a plain [exitRepair] cannot see. */
    val inRepair: Boolean get() = repairSession

    /** True while the store is dormant for a repair session; file imports wait for [exitRepair]. */
    private val _repairing = MutableStateFlow(repairSession)
    val repairing = _repairing.asStateFlow()

    init {
        scope.launch {
            if (!repairSession) {
                // An update that survived until the next start counts as confirmed; the version it
                // replaced is no longer needed for rollback and its directory is reclaimed. Prune
                // then removes staging/replaced leftovers and versions no pointer references.
                commitPendingUpdates()
                PluginPackages.prune(pluginsRoot, dataRoot)
                rescan()
            }
            ready.complete(Unit)
        }
    }

    /**
     * Repair mode entered on a warm start, where the store was built normally: every plugin
     * disappears for the session without touching saved choices. The process-wide
     * [RepairMode] session moves here too — enter and exit are the single place both
     * flags change, so the backends gating on it cannot disagree with the store.
     */
    fun enterRepair() {
        RepairMode.enterManually()
        if (repairSession) return
        repairSession = true
        _repairing.value = true
        publish()
    }

    /**
     * Leaves repair mode: the plugins root is scanned again and everything republishes. The
     * returned [Job] completes once every flow has been published. Ending the
     * [RepairMode] session here, manual or automatic, is what lets the environment backend
     * resume the installs and plugin work repair deferred.
     */
    fun exitRepair(): Job {
        RepairMode.exit()
        if (!repairSession) return Job().apply { complete() }
        repairSession = false
        _repairing.value = false
        return scope.launch { rescan() }
    }

    fun setEnabled(id: String, enabled: Boolean) {
        if (!isRealPlugin(id)) return
        updateStates { states ->
            val current = states[id] ?: SavedPluginState(enabled = true, environments = null)
            states + (id to current.copy(enabled = enabled))
        }
        publish()
    }

    /** The environment scope of a real plugin; null applies it everywhere it supports. */
    fun setScope(id: String, environments: Set<Long>?) {
        if (!isRealPlugin(id)) return
        updateStates { states ->
            val current = states[id] ?: SavedPluginState(enabled = true, environments = null)
            states + (id to current.copy(environments = environments?.takeIf { it.isNotEmpty() }))
        }
        publish()
    }

    /**
     * The installed plugins as the sync file's `plugins` entries: id, manifest version and
     * enabled flag. Environment scopes stay local — environment ids differ per device, so a
     * synced scope would point at the wrong entries.
     */
    fun exportSync(): List<SyncPluginEntry> =
        _plugins.value.map { SyncPluginEntry(it.id, it.manifest.version, it.enabled) }

    /**
     * Applies the synced plugin list: enabled flags follow the remote while each plugin's
     * environment scope stays as this device chose it. Only plugins installed here take the
     * flag — an entry for a plugin this device lacks is dropped rather than stored dormant,
     * so installing it later starts from the local default, not a remote choice made for a
     * plugin the user never picked. Plugins absent from the list are untouched, so a
     * partial sync never wipes local choices. Repair mode applies nothing: the disable-all
     * a repair session relies on must survive the next sync.
     */
    suspend fun applySynced(entries: List<SyncPluginEntry>) {
        ready.await()
        if (repairSession) return
        val installed = diskPlugins.mapTo(HashSet()) { it.manifest.id }
        val byId = entries.filter { it.id in installed }.associateBy { it.id }
        updateStates { states ->
            states.mapValues { (id, state) ->
                byId[id]?.let { state.copy(enabled = it.enabled) } ?: state
            }
        }
        publish()
    }

    /** Repair mode: turns every plugin off for real, including ones installed from files. */
    fun disableAll() {
        updateStates { states ->
            if (states.isEmpty()) states else states.mapValues { (_, state) -> state.copy(enabled = false) }
        }
        publish()
    }

    /**
     * The installed plugins the repair page names — [ids] in that order, or every one when
     * null — read straight from disk, because repair mode keeps the published list empty.
     * Reading a manifest is host code working on plugin files, so it is guarded like a scan.
     */
    suspend fun repairPlugins(ids: List<String>?): List<RepairPlugin> = withContext(Dispatchers.IO) {
        ready.await()
        val names = ids ?: pluginsRoot.listFiles { file -> file.isDirectory }?.map { it.name }?.sorted().orEmpty()
        names.mapNotNull { id ->
            val dir = File(pluginsRoot, id)
            if (!SAFE_ID.matches(id) || !dir.isDirectory) return@mapNotNull null
            val disk = try {
                withCrashGuard(id, GuardKind.Load) { scanPluginDir(dir) }
            } catch (e: Exception) {
                Log.w(TAG, "plugin $id could not be read for repair", e)
                null
            } ?: return@mapNotNull null
            RepairPlugin(
                id = id,
                name = disk.manifest.name,
                version = disk.manifest.version,
                previousVersion = disk.previousVersion,
                enabled = (savedStates[id]?.enabled ?: true) && !disk.tampered && !disk.outdatedSchema,
            )
        }
    }

    /**
     * Repair mode: puts every terminal choice back to what a fresh install has — colors,
     * extra keys, cursor, bars, font size and scrollback. The review controls stay as they
     * are, since someone may depend on them to use the screen at all.
     */
    fun resetTerminalSettings() {
        _colorSelection.value = null
        state.writeSelection(KEY_COLOR_SCHEME, null)
        _customColors.value = null
        state.writeSelection(KEY_CUSTOM_COLORS, null)
        _keySelection.value = null
        state.writeSelection(KEY_KEY_LAYOUT, null)
        _layoutSelection.value = null
        state.writeSelection(KEY_TERMINAL_LAYOUT, null)
        _cursorBlink.value = true
        state.writeToggle(KEY_CURSOR_BLINK, null)
        _barDark.value = false
        state.writeToggle(KEY_BAR_DARK, null)
        _fontSize.value = DEFAULT_TERMINAL_FONT_SIZE
        state.writeSelection(KEY_FONT_SIZE, null)
        _scrollbackLines.value = DEFAULT_SCROLLBACK_LINES
        state.writeSelection(KEY_SCROLLBACK, null)
    }

    /** Removes the plugin; the returned [Job] completes once the removal and rescan finish. */
    fun uninstall(id: String): Job {
        return scope.launch {
            ready.await()
            if (!isRealPlugin(id)) return@launch
            withContext(Dispatchers.IO) {
                // A plugin whose directory survived keeps its saved state, so it does not
                // silently come back enabled; the next uninstall retries the removal.
                if (PluginPackages.uninstall(pluginsRoot, id, dataRoot)) {
                    updateStates { it - id }
                    updateIntegrity { it - id }
                    secrets?.deletePlugin(id)
                    runRecords?.clear(id)
                    entryCleanup(id)
                    mountPointCleanup(id)
                    programCleanup(id)
                }
                rescan()
            }
        }
    }

    /** Points the plugin's `current` back at the version `previous` names. */
    suspend fun rollback(id: String): Boolean = withContext(Dispatchers.IO) {
        ready.await()
        val ok = PluginPackages.rollback(pluginsRoot, id)
        if (ok) rescan()
        ok
    }

    /**
     * Checks a `.ztplugin` file without installing it; the confirm page shows the manifest
     * and what the update would change before [importPackage] runs.
     */
    suspend fun inspectPackage(
        file: File,
        catalog: List<PluginDepNode> = emptyList(),
    ): PluginInspection = withContext(Dispatchers.IO) {
        ready.await()
        when (val inspected = PluginPackages.inspect(file, ::parseManifest)) {
            is PluginPackages.PackageResult.Success -> {
                val installedNodes = _plugins.value.map {
                    PluginDepNode(it.id, it.manifest.version, it.manifest.dependencies)
                }
                val resolution = resolvePluginDependencies(
                    target = PluginDepNode(
                        inspected.manifest.id,
                        inspected.manifest.version,
                        inspected.manifest.dependencies,
                    ),
                    installed = installedNodes,
                    catalog = catalog,
                )
                PluginInspection.Ready(
                    manifest = inspected.manifest,
                    existing = _plugins.value.firstOrNull { it.id == inspected.manifest.id },
                    dependencyResolution = resolution,
                )
            }
            is PluginPackages.PackageResult.NewerAppRequired ->
                PluginInspection.NeedsNewerApp(inspected.minAppVersion)
            else -> PluginInspection.Rejected(inspected.rejectReason, inspected.rejectDetail)
        }
    }

    /** Currently active plugins that depend on [id] and would become inactive if it were uninstalled. */
    fun affectedByUninstall(id: String): List<PluginDependencyImpact> =
        pluginsAffectedByUninstall(installedDepNodes(), id)

    /** Currently active plugins that depend on [id] and would become inactive if it were disabled. */
    fun affectedByDisable(id: String): List<PluginDependencyImpact> =
        pluginsAffectedByDisable(installedDepNodes(), id)

    private fun installedDepNodes(): List<InstalledDepNode> = diskPlugins.map { disk ->
        val saved = savedStates[disk.manifest.id]
        InstalledDepNode(
            id = disk.manifest.id,
            version = disk.manifest.version,
            dependencies = disk.manifest.dependencies,
            runnable = (saved?.enabled ?: true) && !disk.tampered && !disk.outdatedSchema,
        )
    }

    /**
     * Checks and installs a `.ztplugin` file picked through the system file picker. An
     * update keeps the plugin's enabled and scope choices; a new plugin starts enabled
     * and applying everywhere.
     *
     * [catalog] is the download manifest's dependency nodes, the same input
     * [inspectPackage] takes: dependencies are re-resolved before anything touches disk
     * and an unsatisfiable package is rejected with
     * [PluginImportResult.DependenciesUnmet]. Satisfied dependencies are this method's
     * caller's job — the confirm flow installs them first — so a package whose catalog
     * can supply its dependencies still installs with them absent.
     */
    suspend fun importPackage(
        file: File,
        catalog: List<PluginDepNode> = emptyList(),
    ): PluginImportResult = withContext(Dispatchers.IO) {
        ready.await()
        val inspected = PluginPackages.inspect(file, ::parseManifest)
        if (inspected is PluginPackages.PackageResult.Success) {
            val resolution = resolvePluginDependencies(
                target = PluginDepNode(
                    inspected.manifest.id,
                    inspected.manifest.version,
                    inspected.manifest.dependencies,
                ),
                installed = _plugins.value.map {
                    PluginDepNode(it.id, it.manifest.version, it.manifest.dependencies)
                },
                catalog = catalog,
            )
            if (!resolution.satisfied) {
                return@withContext PluginImportResult.DependenciesUnmet(resolution.unmet)
            }
        }
        when (val result = PluginPackages.install(file, pluginsRoot, ::parseManifest)) {
            is PluginPackages.PackageResult.Success -> {
                val pluginDir = File(pluginsRoot, result.manifest.id)
                val versionDir = File(pluginDir, result.manifest.version)
                // Installed files lose their write bits and get a content hash, so plugin
                // scripts cannot quietly rewrite the manifest and files the app trusts;
                // a later scan disables the plugin when they differ.
                var sealFailure: Exception? = null
                val hash = try {
                    PluginIntegrity.seal(versionDir)
                    PluginIntegrity.contentHash(versionDir)
                } catch (e: Exception) {
                    sealFailure = e
                    null
                }
                if (hash == null) {
                    // Sealing or hashing failed — seal throws, contentHash answers null
                    // for a tree it cannot read completely. Either way the install is
                    // rolled back rather than left unrecorded and writable; the log says
                    // which step failed because Rejected(IoError) cannot.
                    Log.w(
                        TAG,
                        "plugin ${result.manifest.id} ${result.manifest.version} could not be sealed for install",
                        sealFailure,
                    )
                    if (!PluginPackages.rollback(pluginsRoot, result.manifest.id)) {
                        PluginPackages.uninstall(pluginsRoot, result.manifest.id, dataRoot)
                    }
                    rescan()
                    return@withContext PluginImportResult.Rejected(PluginRejectReason.IoError)
                }
                updateIntegrity { recorded ->
                    recorded + (result.manifest.id to
                        (recorded[result.manifest.id] ?: emptyMap()) +
                        (result.manifest.version to hash))
                }
                updateStates { states ->
                    if (result.manifest.id in states) {
                        states
                    } else {
                        states + (result.manifest.id to SavedPluginState(enabled = true, environments = null))
                    }
                }
                rescan()
                PluginImportResult.Installed(result.manifest.id)
            }
            is PluginPackages.PackageResult.NewerAppRequired ->
                PluginImportResult.NeedsNewerApp(result.minAppVersion)
            else -> PluginImportResult.Rejected(result.rejectReason, result.rejectDetail)
        }
    }

    /**
     * Debug builds only: installs the plugin folder [dir] without packaging it by hand. The
     * folder is zipped into [scratch] and then goes through [importPackage], so it meets the
     * same checks as a picked `.ztplugin`. Release builds never reach this; the check keeps a
     * wiring mistake from shipping the path.
     */
    suspend fun importDirectory(
        dir: File,
        scratch: File,
        catalog: List<PluginDepNode> = emptyList(),
    ): PluginImportResult = withContext(Dispatchers.IO) {
        check(BuildConfig.DEBUG) { "importing a plugin folder is available in debug builds only" }
        val zip = File(scratch, DIRECTORY_IMPORT_FILE)
        try {
            PluginPackages.packDirectory(dir, zip)?.let { failure ->
                return@withContext PluginImportResult.Rejected(failure.rejectReason, failure.rejectDetail)
            }
            importPackage(zip, catalog)
        } finally {
            zip.delete()
        }
    }

    fun selectColorScheme(key: String?) {
        _colorSelection.value = key
        state.writeSelection(KEY_COLOR_SCHEME, key)
    }

    fun selectKeyLayout(key: String?) {
        _keySelection.value = key
        state.writeSelection(KEY_KEY_LAYOUT, key)
    }

    fun selectTerminalLayout(key: String?) {
        _layoutSelection.value = key
        state.writeSelection(KEY_TERMINAL_LAYOUT, key)
    }

    /** termlib's review and input controls under the terminal; off by default, as in ConnectBot. */
    private val _accessibilityControls = MutableStateFlow(state.readToggle(KEY_A11Y_CONTROLS) ?: false)
    val accessibilityControls = _accessibilityControls.asStateFlow()

    fun setAccessibilityControls(enabled: Boolean) {
        _accessibilityControls.value = enabled
        state.writeToggle(KEY_A11Y_CONTROLS, enabled)
    }

    fun setCursorBlink(enabled: Boolean) {
        _cursorBlink.value = enabled
        state.writeToggle(KEY_CURSOR_BLINK, enabled)
    }

    fun setBarDark(dark: Boolean) {
        _barDark.value = dark
        state.writeToggle(KEY_BAR_DARK, dark)
    }

    fun setCustomColors(colors: PluginTerminalColors) {
        _customColors.value = colors
        state.writeSelection(KEY_CUSTOM_COLORS, encodeTerminalColors(colors))
    }

    /**
     * Stores a key layout read from an environment's `.termux` config and selects it.
     * Like [setCustomColors] it stays on this device; the selection key uses the
     * `builtin/` prefix like the built-in color schemes' keys.
     */
    fun applyFileKeyLayout(rows: List<List<String>>) {
        _fileKeyLayout.value = rows
        state.writeSelection(KEY_FILE_KEY_LAYOUT, encodeKeyLayout(rows))
        selectKeyLayout(TERMUX_CONFIG_LAYOUT_KEY)
        publish()
    }

    fun setFontSize(size: Int) {
        val value = size.coerceIn(TERMINAL_FONT_SIZES)
        _fontSize.value = value
        state.writeSelection(KEY_FONT_SIZE, value.toString())
    }

    /** Re-reads the plugins root; tests call it directly after arranging files on disk. */
    internal suspend fun refresh() {
        ready.await()
        withContext(Dispatchers.IO) { rescan() }
    }

    private fun rescan() {
        // Repair mode scans nothing: leaving it rescans, and until then a plugin that
        // was just rolled back or removed must not be read by a scan that could crash on it.
        if (repairSession) return
        // While the integrity records are unreadable there is no trusted baseline to
        // reconcile against; baselining now would bless whatever happens to be on disk.
        if (PluginStoreFailure.IntegrityUnreadable !in _storeFailures.value) {
            reconcileIntegrity()
        }
        diskPlugins = scanPlugins()
        publish()
    }

    /**
     * Drops hash records whose version directory is gone and records a baseline for
     * plugins that predate integrity records, so later edits are still caught. A plugin
     * that already has records is never re-baselined: a version directory appearing
     * without one was planted after install and must not gain a trusted hash here.
     * Directories installed through [importPackage] already carry a record.
     */
    private fun reconcileIntegrity() {
        val onDisk = mutableMapOf<String, MutableSet<String>>()
        pluginsRoot.listFiles { file -> file.isDirectory }?.forEach { pluginDir ->
            pluginDir.listFiles { file -> file.isDirectory }?.forEach { versionDir ->
                if (!versionDir.name.startsWith(".")) {
                    onDisk.getOrPut(pluginDir.name) { mutableSetOf() }.add(versionDir.name)
                }
            }
        }
        updateIntegrity { recorded ->
            val next = LinkedHashMap<String, Map<String, String>>()
            recorded.forEach { (id, versions) ->
                versions.filterKeys { it in onDisk[id].orEmpty() }
                    .takeIf { it.isNotEmpty() }
                    ?.let { next[id] = it }
            }
            onDisk.forEach { (id, versions) ->
                val known = next[id].orEmpty()
                if (known.isNotEmpty()) return@forEach
                // Only a directory that still carries a parseable manifest may gain a
                // baseline: anything else was never a working install, and giving it a
                // record would surface it as a tampered plugin it never was.
                if (!hasValidManifest(File(pluginsRoot, id), id)) return@forEach
                val added = versions.mapNotNull { version ->
                    PluginIntegrity.contentHash(File(File(pluginsRoot, id), version))
                        ?.let { version to it }
                }.toMap()
                if (added.isNotEmpty()) next[id] = added
            }
            next
        }
    }

    /** Applies [transform] to the integrity records and persists the result, atomically. */
    private fun updateIntegrity(
        transform: (Map<String, Map<String, String>>) -> Map<String, Map<String, String>>,
    ) {
        synchronized(statesLock) {
            val next = transform(integrity)
            if (next != integrity) {
                integrity = next
                if (PluginStoreFailure.IntegrityUnreadable !in _storeFailures.value) {
                    state.writeIntegrity(next)
                }
            }
        }
    }

    private fun publish() {
        if (repairSession) {
            _plugins.value = emptyList()
            _installed.value = emptyMap()
            _colorSchemes.value = emptyList()
            _keyLayouts.value = emptyList()
            _terminalLayouts.value = emptyList()
            return
        }
        val depEvaluation = evaluatePluginDependencies(installedDepNodes())
        val plugins = diskPlugins.map { disk ->
            val saved = savedStates[disk.manifest.id]
            val issues = depEvaluation.issues[disk.manifest.id].orEmpty()
            val depActive = disk.manifest.id in depEvaluation.active
            InstalledPlugin(
                manifest = disk.manifest,
                previousVersion = disk.previousVersion,
                enabled = (saved?.enabled ?: true) && !disk.tampered && !disk.outdatedSchema && depActive,
                environments = saved?.environments,
                tampered = disk.tampered,
                outdatedSchema = disk.outdatedSchema,
                dependencyIssues = issues,
                icon = disk.icon,
            )
        }
        _plugins.value = plugins
        _installed.value = plugins.associate { it.id to it.install }
        val enabledIds = plugins.filter { it.enabled }.mapTo(HashSet()) { it.id }
        _colorSchemes.value = diskPlugins.filter { it.manifest.id in enabledIds }.flatMap { it.colorSchemes }
        // The .termux-loaded layout rides the same list after the plugin layouts, so every
        // consumer — the terminal's rows and the settings page's choices — sees it uniformly.
        _keyLayouts.value = diskPlugins.filter { it.manifest.id in enabledIds }.flatMap { it.keyLayouts } +
            listOfNotNull(fileKeyLayoutEntry())
        _terminalLayouts.value = diskPlugins.filter { it.manifest.id in enabledIds }.flatMap { it.terminalLayouts }
    }

    /**
     * The stored `.termux` layout as a selectable entry; its key is
     * [TERMUX_CONFIG_LAYOUT_KEY], derived from the same halves so they cannot drift.
     */
    private fun fileKeyLayoutEntry(): PluginKeyLayoutEntry? = _fileKeyLayout.value?.let { rows ->
        PluginKeyLayoutEntry(
            pluginId = TERMUX_CONFIG_LAYOUT_KEY.substringBefore('/'),
            contributionId = TERMUX_CONFIG_LAYOUT_KEY.substringAfter('/'),
            name = LocalizedText(mapOf("en" to "termux.properties")),
            rows = rows,
        )
    }

    /** Applies [transform] to the saved states and persists the result, atomically. */
    private fun updateStates(transform: (Map<String, SavedPluginState>) -> Map<String, SavedPluginState>) {
        synchronized(statesLock) {
            val next = transform(savedStates)
            if (next != savedStates) {
                savedStates = next
                if (PluginStoreFailure.StatesUnreadable !in _storeFailures.value) {
                    state.writeStates(next)
                }
            }
        }
    }

    private fun isRealPlugin(id: String): Boolean =
        id in savedStates || diskPlugins.any { it.manifest.id == id } || _plugins.value.any { it.id == id } ||
            // Repair mode keeps the plugin list empty, yet the repair page acts on installed plugins.
            (repairSession && SAFE_ID.matches(id) && File(pluginsRoot, id).isDirectory)

    private fun scanPlugins(): List<DiskPlugin> {
        val dirs = pluginsRoot.listFiles { file -> file.isDirectory } ?: return emptyList()
        return dirs.mapNotNull { dir ->
            // A corrupt install must not take the whole scan down with it, but the
            // failure is logged: a plugin dropping out of the list unexplained is the
            // same silence the scan guard used to produce.
            try {
                // The host parses what the plugin put on disk here: a death in it names the plugin.
                withCrashGuard(dir.name, GuardKind.Load) { scanPluginDir(dir) }
            } catch (e: Exception) {
                Log.w(TAG, "plugin ${dir.name} could not be scanned", e)
                null
            }
        }.sortedBy { it.manifest.id }
    }

    private fun scanPluginDir(dir: File): DiskPlugin? {
        val id = dir.name
        if (!SAFE_ID.matches(id)) return null
        val versionDir = currentVersionDir(dir) ?: return null
        val json = File(versionDir, MANIFEST_FILE).takeIf { it.isFile }?.let { file ->
            try {
                file.readText()
            } catch (e: IOException) {
                Log.w(TAG, "plugin $id ${versionDir.name} manifest could not be read", e)
                null
            }
        }
        val manifest = json
            ?.let(::parseManifest)
            ?.let { (it as? ManifestResult.Success)?.manifest }
            ?.takeIf { it.id == id }
        val previous = File(dir, PREVIOUS_FILE).takeIf { it.isFile }
            ?.readText()?.trim()?.takeIf(::isSafeVersionDir)
            ?.takeIf { File(dir, it).isDirectory }
        val recorded = integrity[id]
        if (manifest == null) {
            // A plugin that was installed but whose manifest no longer parses is
            // surfaced so the detail page can say why and offer uninstall, instead of
            // the plugin silently disappearing. A schema-1 manifest is not damage: it is
            // simply a version this app no longer runs, so it reports outdatedSchema and
            // stays disabled until a schema-2 package replaces it. Plugins without
            // integrity records were never installed through the app — unless the
            // records themselves are unreadable, in which case "no record" proves
            // nothing and the plugin is surfaced as unverified instead of dropped.
            if (recorded.isNullOrEmpty() &&
                PluginStoreFailure.IntegrityUnreadable !in _storeFailures.value
            ) {
                return null
            }
            val outdated = json != null && isSchemaOneManifest(json)
            Log.w(
                TAG,
                "plugin $id ${versionDir.name} manifest unreadable" +
                    if (outdated) " (schema 1); keeping it disabled" else "; keeping it disabled",
            )
            return DiskPlugin(
                manifest = unreadableManifest(id, versionDir.name),
                previousVersion = previous,
                colorSchemes = emptyList(),
                keyLayouts = emptyList(),
                tampered = !outdated,
                outdatedSchema = outdated,
            )
        }
        // A version directory without a recorded hash predates integrity records and is
        // trusted only while the plugin has no records at all; reconcileIntegrity baselines
        // it on this same rescan. Once the plugin has records, an unrecorded directory was
        // never installed through the app and counts as changed.
        val expected = recorded?.get(versionDir.name)
        val tampered = when {
            expected != null -> expected != PluginIntegrity.contentHash(versionDir)
            !recorded.isNullOrEmpty() -> true
            else -> false
        }
        if (tampered) {
            Log.w(TAG, "plugin $id ${versionDir.name} changed after install; keeping it disabled")
        }
        return DiskPlugin(
            manifest = manifest,
            previousVersion = previous,
            colorSchemes = colorEntries(versionDir, manifest),
            keyLayouts = keyEntries(versionDir, manifest),
            terminalLayouts = layoutEntries(versionDir, manifest),
            tampered = tampered,
            outdatedSchema = false,
            icon = manifest.icon?.let { readIcon(versionDir, manifest.id, it) },
        )
    }

    /**
     * Stand-in for a plugin whose manifest no longer parses: enough identity for
     * the list row and detail page, which explain the tampering themselves.
     */
    private fun unreadableManifest(id: String, version: String) = PluginManifest(
        id = id,
        version = version,
        minAppVersion = 0,
        name = LocalizedText(mapOf("en" to id)),
        summary = LocalizedText(emptyMap()),
        description = LocalizedText(emptyMap()),
        developer = "",
        license = "",
        sourceUrl = "",
        environments = emptySet(),
        capabilities = emptySet(),
        requires = PluginRequires(),
        contributions = PluginContributions(),
    )

    // Script-sourced schemes and key layouts produce their data per environment, so they
    // have no static file to preload here; the runtime resolves them when it runs.
    private fun colorEntries(versionDir: File, manifest: PluginManifest): List<PluginColorSchemeEntry> =
        manifest.contributions.colorSchemes.mapNotNull { contribution ->
            val file = contribution.file ?: return@mapNotNull null
            val colors = readDataFile(versionDir, file)
                ?.let(PluginDataFiles::parseColorScheme)
                ?: return@mapNotNull null
            PluginColorSchemeEntry(manifest.id, contribution.id, contribution.name, colors)
        }

    private fun keyEntries(versionDir: File, manifest: PluginManifest): List<PluginKeyLayoutEntry> =
        manifest.contributions.extraKeys.mapNotNull { contribution ->
            val file = contribution.file ?: return@mapNotNull null
            val rows = readDataFile(versionDir, file)
                ?.let(PluginDataFiles::parseKeyLayout)
                ?: return@mapNotNull null
            PluginKeyLayoutEntry(manifest.id, contribution.id, contribution.name, rows)
        }

    /**
     * Installs refuse layouts that cannot be drawn, so these check clean; the check runs again
     * because a later app may read the format more strictly, and then the option says why.
     */
    private fun layoutEntries(versionDir: File, manifest: PluginManifest): List<PluginTerminalLayoutEntry> {
        val layouts = manifest.contributions.terminalLayouts
        if (layouts.isEmpty()) return emptyList()
        val targets = TerminalLayoutTargets(
            (manifest.contributions.pages.map { it.id } + manifest.contributions.panels.map { it.id }).toSet(),
        )
        return layouts.map { contribution ->
            val text = readDataFile(versionDir, contribution.file)
            val check = if (text == null) {
                TerminalLayoutCheck.Invalid(listOf(TerminalLayoutProblem(TerminalLayoutProblem.Kind.InvalidJson, "")))
            } else {
                TerminalLayouts.check(text, targets)
            }
            PluginTerminalLayoutEntry(TerminalLayoutKey(manifest.id, contribution.id), contribution.name, check)
        }
    }

    private fun readIcon(versionDir: File, pluginId: String, path: String): ImageVector? {
        val svg = readDataFile(versionDir, path) ?: return null
        return when (val parsed = PathIcon.parse(svg)) {
            is PathIconResult.Success -> parsed.vector
            is PathIconResult.Invalid -> {
                try {
                    Log.w(TAG, "plugin $pluginId icon '$path' is invalid: ${parsed.reason}")
                } catch (_: RuntimeException) {
                    // Unit tests run against android.jar stubs where Log.w throws.
                }
                null
            }
        }
    }

    /**
     * The bytes of [path] in [pluginId]'s installed [version], or null when that version or
     * file is not there: the app's JS engine runs scripts it reads here, never from an
     * environment.
     */
    fun readPackageFile(pluginId: String, version: String, path: String): ByteArray? {
        if (!SAFE_ID.matches(pluginId) || !isSafeVersionDir(version)) return null
        val versionDir = File(File(pluginsRoot, pluginId), version)
        val file = File(versionDir, path)
        if (!file.toPath().normalize().startsWith(versionDir.toPath())) return null
        return try {
            file.takeIf { it.isFile }?.readBytes()
        } catch (e: IOException) {
            Log.w(TAG, "plugin file '$path' of $pluginId $version could not be read", e)
            null
        }
    }

    private fun readDataFile(versionDir: File, path: String): String? {
        // The manifest parser already rejects escaping paths; the check repeats here because
        // this is the step that reads files.
        val file = File(versionDir, path)
        if (!file.toPath().normalize().startsWith(versionDir.toPath())) return null
        return try {
            file.takeIf { it.isFile }?.readText()
        } catch (e: IOException) {
            // A missing file and an unreadable one both drop the contribution, but only
            // the second is a failure worth a log line.
            Log.w(TAG, "plugin data file '$path' could not be read", e)
            null
        }
    }

    /** Updates confirmed by surviving a restart lose their rollback copy here. */
    private fun commitPendingUpdates() {
        pluginsRoot.listFiles { file -> file.isDirectory }?.forEach { dir ->
            if (File(dir, PREVIOUS_FILE).isFile) PluginPackages.commit(pluginsRoot, dir.name)
        }
    }

    private fun parseManifest(json: String): ManifestResult =
        readPluginManifest(json, BuildConfig.VERSION_CODE).also { result ->
            // The interface shows one rejection reason; every problem the parser found
            // still lands in the log so a plugin author can see all of them at once.
            // Logcat is best-effort: the android.jar stubs unit tests run against throw here.
            if (result is ManifestResult.Failure) {
                result.problems.forEach { problem ->
                    Log.w(TAG, "plugin manifest ${problem.kind} at '${problem.path}'")
                }
            }
        }

    /** The version directory the `current` pointer names, when the name is safe and it exists. */
    private fun currentVersionDir(dir: File): File? = try {
        File(dir, CURRENT_FILE).takeIf { it.isFile }
            ?.readText()?.trim()?.takeIf(::isSafeVersionDir)?.let { File(dir, it) }
            ?.takeIf { it.isDirectory }
    } catch (e: IOException) {
        Log.w(TAG, "plugin ${dir.name} current pointer could not be read", e)
        null
    }

    /**
     * Whether [dir]'s current version still has a manifest that parses for plugin [id];
     * used to keep hand-arranged or corrupt directories from gaining integrity records.
     */
    private fun hasValidManifest(dir: File, id: String): Boolean {
        val versionDir = currentVersionDir(dir) ?: return false
        val json = try {
            File(versionDir, MANIFEST_FILE).takeIf { it.isFile }?.readText()
        } catch (e: IOException) {
            Log.w(TAG, "plugin $id ${versionDir.name} manifest could not be read", e)
            null
        } ?: return false
        val manifest = (parseManifest(json) as? ManifestResult.Success)?.manifest ?: return false
        return manifest.id == id
    }

    /** Version directory names come from the `current`/`previous` pointer files. */
    private fun isSafeVersionDir(name: String): Boolean =
        name.isNotEmpty() && name.first().isLetterOrDigit() && SAFE_ID.matches(name)

    /** Package-check failures become the reason enum the interface shows. */
    private val PluginPackages.PackageResult.rejectReason: PluginRejectReason
        get() = when (this) {
            is PluginPackages.PackageResult.NotAZip -> PluginRejectReason.NotAZip
            is PluginPackages.PackageResult.MissingManifest -> PluginRejectReason.MissingManifest
            is PluginPackages.PackageResult.InvalidManifest -> PluginRejectReason.InvalidManifest
            is PluginPackages.PackageResult.UnsafePath -> PluginRejectReason.UnsafePath
            is PluginPackages.PackageResult.SymbolicLink -> PluginRejectReason.SymbolicLink
            is PluginPackages.PackageResult.TooManyEntries -> PluginRejectReason.TooManyEntries
            is PluginPackages.PackageResult.FileTooLarge -> PluginRejectReason.FileTooLarge
            is PluginPackages.PackageResult.PackageTooLarge -> PluginRejectReason.PackageTooLarge
            is PluginPackages.PackageResult.MissingFile -> PluginRejectReason.MissingFile
            is PluginPackages.PackageResult.InvalidDataFile -> PluginRejectReason.InvalidManifest
            is PluginPackages.PackageResult.InvalidPageFile -> PluginRejectReason.InvalidManifest
            is PluginPackages.PackageResult.InvalidLayoutFile -> PluginRejectReason.InvalidManifest
            is PluginPackages.PackageResult.IoError -> PluginRejectReason.IoError
            is PluginPackages.PackageResult.NewerAppRequired -> PluginRejectReason.InvalidManifest
            is PluginPackages.PackageResult.Success -> PluginRejectReason.IoError
        }

    /** The file-level detail a rejection carries, when the package check produced one. */
    private val PluginPackages.PackageResult.rejectDetail: PluginRejectDetail?
        get() = when (this) {
            is PluginPackages.PackageResult.InvalidDataFile ->
                PluginRejectDetail.InvalidDataFile(path, kind)
            is PluginPackages.PackageResult.InvalidPageFile ->
                PluginRejectDetail.InvalidPageFile(path, problems)
            is PluginPackages.PackageResult.InvalidLayoutFile ->
                PluginRejectDetail.InvalidLayoutFile(path, problems)
            else -> null
        }

    private companion object {
        const val TAG = "PluginStore"
        const val PREFERENCES = "plugins"
        const val DIRECTORY_IMPORT_FILE = "debug-folder-import.ztplugin"
        const val MANIFEST_FILE = "plugin.json"
        const val CURRENT_FILE = "current"
        const val PREVIOUS_FILE = "previous"
        const val KEY_COLOR_SCHEME = "terminal_color_scheme"
        const val KEY_KEY_LAYOUT = "extra_keys_layout"
        const val KEY_TERMINAL_LAYOUT = "terminal_layout"
        const val KEY_CURSOR_BLINK = "cursor_blink"
        const val KEY_A11Y_CONTROLS = "terminal_accessibility_controls"
        const val KEY_BAR_DARK = "terminal_bar_dark"
        const val KEY_CUSTOM_COLORS = "terminal_custom_colors"
        const val KEY_FILE_KEY_LAYOUT = "terminal_config_key_layout"
        const val KEY_FONT_SIZE = "terminal_font_size"
        const val KEY_SCROLLBACK = "terminal_scrollback"
        val SAFE_ID = Regex("[A-Za-z0-9._+-]+")
    }
}

/**
 * Custom terminal colors as stored: text, background, then the 16 ANSI colors, each as six hex
 * digits. The cursor is not stored: the terminal draws it in the text color.
 */
internal fun encodeTerminalColors(colors: PluginTerminalColors): String =
    (listOf(colors.foreground, colors.background) + colors.ansi)
        .joinToString(",") { "%06X".format(it and 0xFFFFFF) }

internal fun decodeTerminalColors(stored: String): PluginTerminalColors? {
    val values = stored.split(",").map { it.toIntOrNull(16) ?: return null }
    if (values.size != 18) return null
    return PluginTerminalColors(
        foreground = values[0] or OPAQUE,
        background = values[1] or OPAQUE,
        cursor = null,
        ansi = values.drop(2).map { it or OPAQUE },
    )
}

private const val OPAQUE = 0xFF000000.toInt()

/**
 * A key layout loaded from an environment's `.termux` config is stored like custom
 * colors: the rows as a JSON array of arrays of key labels, local to this device.
 */
internal fun encodeKeyLayout(rows: List<List<String>>): String =
    JSONArray(rows.map { JSONArray(it) }).toString()

internal fun decodeKeyLayout(stored: String): List<List<String>>? = try {
    val array = JSONArray(stored)
    (0 until array.length()).map { i ->
        val row = array.getJSONArray(i)
        (0 until row.length()).map { row.getString(it) }
    }
} catch (e: JSONException) {
    // Only encodeKeyLayout writes this value; anything else reads as no layout loaded.
    Log.w("PluginStore", "stored key layout is not readable", e)
    null
}
