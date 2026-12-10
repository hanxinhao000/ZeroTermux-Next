package dev.zerotermux.plugins.data

import android.content.Context
import android.util.Log
import dev.zerotermux.BuildConfig
import dev.zerotermux.R
import dev.zerotermux.environment.Distribution
import dev.zerotermux.environment.RuntimeKind
import dev.zerotermux.plugins.DEFAULT_SCROLLBACK_LINES
import dev.zerotermux.plugins.DEFAULT_TERMINAL_FONT_SIZE
import dev.zerotermux.plugins.SCROLLBACK_CHOICES
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.LocalizedText
import dev.zerotermux.plugins.Plugin
import dev.zerotermux.plugins.PluginColorSchemeEntry
import dev.zerotermux.plugins.PluginContributions
import dev.zerotermux.plugins.PluginImportResult
import dev.zerotermux.plugins.PluginInspection
import dev.zerotermux.plugins.PluginInstall
import dev.zerotermux.plugins.PluginKeyLayoutEntry
import dev.zerotermux.plugins.PluginManifest
import dev.zerotermux.plugins.PluginRejectDetail
import dev.zerotermux.plugins.PluginRejectReason
import dev.zerotermux.plugins.PluginRequires
import dev.zerotermux.plugins.PluginTerminalColors
import dev.zerotermux.plugins.TERMUX_CONFIG_LAYOUT_KEY
import dev.zerotermux.plugins.TERMINAL_FONT_SIZES
import dev.zerotermux.sync.SyncPluginEntry
import java.io.File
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

internal val PluginCatalog = listOf(
    Plugin(
        "extra-keys", R.string.plugin_extra_keys, R.string.plugin_extra_keys_summary, R.string.plugin_extra_keys_about,
        null, R.string.zerotermux_team, true, "1.2.0", "18k", "Apache-2.0",
        "https://github.com/zerotermux/plugin-extra-keys", "https://github.com/zerotermux/plugin-extra-keys/issues", null,
        listOf(R.string.plugin_extra_keys_ui), emptyList(), R.string.plugin_extra_keys_whatsnew, R.drawable.ic_keyboard,
    ),
    Plugin(
        "colors", R.string.plugin_colors, R.string.plugin_colors_summary, R.string.plugin_colors_about,
        null, R.string.zerotermux_team, true, "2.1.0", "25k", "Apache-2.0",
        "https://github.com/zerotermux/plugin-colors", "https://github.com/zerotermux/plugin-colors/issues", null,
        listOf(R.string.plugin_colors_ui), emptyList(), R.string.plugin_colors_whatsnew, R.drawable.ic_palette,
    ),
    Plugin(
        "mirror", R.string.plugin_mirror, R.string.plugin_mirror_summary, R.string.plugin_mirror_about,
        "mirror-tools", null, false, "0.9.4", "9.6k", "MIT",
        "https://github.com/mirror-tools/zt-mirror", "https://github.com/mirror-tools/zt-mirror/issues",
        listOf(Distribution.Termux, Distribution.Ubuntu, Distribution.Debian),
        emptyList(), listOf(R.string.plugin_mirror_exec1, R.string.plugin_mirror_exec2), R.string.plugin_mirror_whatsnew,
        R.drawable.ic_speed,
    ),
    Plugin(
        "qemu", R.string.plugin_qemu, R.string.plugin_qemu_summary, R.string.plugin_qemu_about,
        null, R.string.zerotermux_team, true, "3.0.2", "12k", "GPL-3.0",
        "https://github.com/zerotermux/plugin-qemu", "https://github.com/zerotermux/plugin-qemu/issues",
        listOf(Distribution.Termux),
        listOf(R.string.plugin_qemu_ui), listOf(R.string.plugin_qemu_exec1, R.string.plugin_qemu_exec2),
        R.string.plugin_qemu_whatsnew, R.drawable.ic_monitor,
    ),
    Plugin(
        "backup", R.string.plugin_backup, R.string.plugin_backup_summary, R.string.plugin_backup_about,
        "backup-kit", null, false, "1.0.1", "4.1k", "MIT",
        "https://github.com/backup-kit/zt-backup", "https://github.com/backup-kit/zt-backup/issues",
        listOf(Distribution.Ubuntu, Distribution.Debian),
        listOf(R.string.plugin_backup_ui), listOf(R.string.plugin_backup_exec1, R.string.plugin_backup_exec2),
        R.string.plugin_backup_whatsnew, R.drawable.ic_history,
        // Leaves out chroot-ng, so a listed distribution running on it is not a target.
        runtimes = setOf(RuntimeKind.PRoot, RuntimeKind.Chroot),
    ),
    Plugin(
        "prootkit", R.string.plugin_prootkit, R.string.plugin_prootkit_summary, R.string.plugin_prootkit_about,
        "prootkit-dev", null, false, "0.3.0", "1.2k", "MIT",
        "https://github.com/prootkit/zt-prootkit", "https://github.com/prootkit/zt-prootkit/issues", null,
        emptyList(), listOf(R.string.plugin_prootkit_exec1), R.string.plugin_prootkit_whatsnew,
        // No distribution list: the scope line must show the runtime alone, not "all environments".
        runtimes = setOf(RuntimeKind.PRoot),
    ),
)

/**
 * The plugin store: real plugins installed from `.ztplugin` files under the plugins root,
 * plus the catalog's example installs while example data is on. Disk state is rescanned
 * after every change; user choices (enabled, environment scope, style selections) live in
 * [PluginStateStore].
 */
internal class PluginStore(
    private val pluginsRoot: File,
    private val dataRoot: File,
    private val state: PluginStateStore,
    showExamples: Boolean,
    repairMode: Boolean = false,
) {
    constructor(context: Context, showExamples: Boolean, repairMode: Boolean = false) : this(
        File(context.filesDir, PluginDirs.ROOT),
        File(context.filesDir, PluginDirs.DATA),
        SharedPluginStateStore(context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)),
        showExamples,
        repairMode,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** One installed plugin version on disk, with its data files already parsed. */
    private data class DiskPlugin(
        val manifest: PluginManifest,
        val previousVersion: String?,
        val colorSchemes: List<PluginColorSchemeEntry>,
        val keyLayouts: List<PluginKeyLayoutEntry>,
        /** The version directory's content differs from the hash recorded at install. */
        val tampered: Boolean,
        /** plugin.json declares manifest schema 1: disabled until a schema-2 package replaces it. */
        val outdatedSchema: Boolean,
    )

    // Written on the store's IO scope, read when publishing on any thread.
    @Volatile
    private var diskPlugins: List<DiskPlugin> = emptyList()

    @Volatile
    private var savedStates: Map<String, SavedPluginState> = state.readStates()

    /** Install-time content hashes by plugin id and version directory name. */
    @Volatile
    private var integrity: Map<String, Map<String, String>> = state.readIntegrity()

    // savedStates is read on any thread but rewritten as a whole; the lock keeps the
    // read-modify-write sequences below from dropping each other's updates.
    private val statesLock = Any()

    private val mockInstalls = MutableStateFlow(if (showExamples) ExampleInstalls else emptyMap<String, PluginInstall>())

    private val _plugins = MutableStateFlow<List<InstalledPlugin>>(emptyList())
    private val _installed = MutableStateFlow<Map<String, PluginInstall>>(emptyMap())
    private val _colorSchemes = MutableStateFlow<List<PluginColorSchemeEntry>>(emptyList())
    private val _keyLayouts = MutableStateFlow<List<PluginKeyLayoutEntry>>(emptyList())

    /** Real plugins installed from `.ztplugin` files, with their manifests and saved state. */
    val plugins = _plugins.asStateFlow()

    /** Installed state by plugin id for the market and detail pages: real plugins plus example installs. */
    val installed = _installed.asStateFlow()

    /** Terminal color schemes contributed by enabled plugins. */
    val colorSchemes = _colorSchemes.asStateFlow()

    /** Selectable extra-keys layouts: enabled plugins' contributions, then the `.termux`-loaded one when present. */
    val keyLayouts = _keyLayouts.asStateFlow()

    /** The selected color scheme's key ("pluginId/contributionId"); null is the default scheme. */
    private val _colorSelection = MutableStateFlow(state.readSelection(KEY_COLOR_SCHEME))
    val colorSelection = _colorSelection.asStateFlow()

    /** The selected extra-keys layout's key; null is the built-in layout. */
    private val _keySelection = MutableStateFlow(state.readSelection(KEY_KEY_LAYOUT))
    val keySelection = _keySelection.asStateFlow()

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
     * Repair mode: nothing is scanned, committed or published — a startup crash a plugin
     * could cause cannot happen while repairing. Saved choices stay untouched, so
     * [exitRepair] brings every plugin back exactly as it was.
     */
    @Volatile
    private var repairSession = repairMode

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
     * disappears for the session without touching saved choices.
     */
    fun enterRepair() {
        if (repairSession) return
        repairSession = true
        publish()
    }

    /**
     * Leaves repair mode: the plugins root is scanned again and everything republishes. The
     * returned [Job] completes once every flow has been published.
     */
    fun exitRepair(): Job {
        if (!repairSession) return Job().apply { complete() }
        repairSession = false
        return scope.launch { rescan() }
    }

    /** Example data covers each state: installed everywhere, update available, scoped to some environments, turned off. */
    fun setExamples(show: Boolean) {
        mockInstalls.value = if (show) {
            ExampleInstalls + mockInstalls.value.filterKeys { it !in ExampleInstalls }
        } else {
            mockInstalls.value.filterKeys { it !in ExampleInstalls }
        }
        publish()
    }

    /** Installs a catalog example plugin; real plugins arrive through [importPackage]. */
    fun install(plugin: Plugin, environments: Set<Long>?) {
        val previous = mockInstalls.value[plugin.id]
        mockInstalls.value = mockInstalls.value + (
            plugin.id to PluginInstall(plugin.version, previous?.enabled ?: true, environments)
        )
        publish()
    }

    fun setEnabled(id: String, enabled: Boolean) {
        if (isRealPlugin(id)) {
            updateStates { states ->
                val current = states[id] ?: SavedPluginState(enabled = true, environments = null)
                states + (id to current.copy(enabled = enabled))
            }
        } else {
            val current = mockInstalls.value[id] ?: return
            mockInstalls.value = mockInstalls.value + (id to current.copy(enabled = enabled))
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
     * The real installed plugins as the sync file's `plugins` entries: id, manifest version and
     * enabled flag. Example and catalog plugins never leave, and environment scopes stay local —
     * environment ids differ per device, so a synced scope would point at the wrong entries.
     */
    fun exportSync(): List<SyncPluginEntry> =
        // _plugins holds only plugins installed from files; the in-memory examples never appear.
        _plugins.value.map { SyncPluginEntry(it.id, it.manifest.version, it.enabled) }

    /**
     * Applies the synced plugin list: enabled flags follow the remote while each plugin's
     * environment scope stays as this device chose it. Entries for plugins not installed here
     * are kept dormant — they take effect if the plugin is installed later. Plugins absent from
     * the list are untouched, so a partial sync never wipes local choices.
     */
    suspend fun applySynced(entries: List<SyncPluginEntry>) {
        ready.await()
        val byId = entries.associateBy { it.id }
        updateStates { states ->
            states.mapValues { (id, state) ->
                byId[id]?.let { state.copy(enabled = it.enabled) } ?: state
            } + byId.filterKeys { it !in states }
                .mapValues { (_, entry) -> SavedPluginState(entry.enabled, environments = null) }
        }
        publish()
    }

    /** Repair mode: turns every plugin off for real, including ones installed from files. */
    fun disableAll() {
        updateStates { states ->
            if (states.isEmpty()) states else states.mapValues { (_, state) -> state.copy(enabled = false) }
        }
        if (mockInstalls.value.isNotEmpty()) {
            mockInstalls.value = mockInstalls.value.mapValues { (_, install) -> install.copy(enabled = false) }
        }
        publish()
    }

    /** Removes the plugin; the returned [Job] completes once the removal and rescan finish. */
    fun uninstall(id: String): Job {
        return scope.launch {
            ready.await()
            if (isRealPlugin(id)) {
                withContext(Dispatchers.IO) {
                    // A plugin whose directory survived keeps its saved state, so it does not
                    // silently come back enabled; the next uninstall retries the removal.
                    if (PluginPackages.uninstall(pluginsRoot, id, dataRoot)) {
                        updateStates { it - id }
                        updateIntegrity { it - id }
                    }
                    rescan()
                }
            } else {
                mockInstalls.value = mockInstalls.value - id
                publish()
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
    suspend fun inspectPackage(file: File): PluginInspection = withContext(Dispatchers.IO) {
        ready.await()
        when (val inspected = PluginPackages.inspect(file, ::parseManifest)) {
            is PluginPackages.PackageResult.Success -> PluginInspection.Ready(
                manifest = inspected.manifest,
                existing = _plugins.value.firstOrNull { it.id == inspected.manifest.id },
            )
            is PluginPackages.PackageResult.NewerAppRequired ->
                PluginInspection.NeedsNewerApp(inspected.minAppVersion)
            else -> PluginInspection.Rejected(inspected.rejectReason, inspected.rejectDetail)
        }
    }

    /**
     * Checks and installs a `.ztplugin` file picked through the system file picker. An
     * update keeps the plugin's enabled and scope choices; a new plugin starts enabled
     * and applying everywhere.
     */
    suspend fun importPackage(file: File): PluginImportResult = withContext(Dispatchers.IO) {
        ready.await()
        when (val result = PluginPackages.install(file, pluginsRoot, ::parseManifest)) {
            is PluginPackages.PackageResult.Success -> {
                val pluginDir = File(pluginsRoot, result.manifest.id)
                val versionDir = File(pluginDir, result.manifest.version)
                // Installed files lose their write bits and get a content hash, so plugin
                // scripts cannot quietly rewrite the manifest and files the app trusts;
                // a later scan disables the plugin when they differ.
                val hash = runCatching {
                    PluginIntegrity.seal(versionDir)
                    PluginIntegrity.contentHash(versionDir)
                }.getOrNull()
                if (hash == null) {
                    // Sealing or hashing failed: restore the previous install, or remove
                    // a fresh one, rather than leave unrecorded writable files behind.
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

    fun selectColorScheme(key: String?) {
        _colorSelection.value = key
        state.writeSelection(KEY_COLOR_SCHEME, key)
    }

    fun selectKeyLayout(key: String?) {
        _keySelection.value = key
        state.writeSelection(KEY_KEY_LAYOUT, key)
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
        reconcileIntegrity()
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
                state.writeIntegrity(next)
            }
        }
    }

    private fun publish() {
        if (repairSession) {
            _plugins.value = emptyList()
            _installed.value = emptyMap()
            _colorSchemes.value = emptyList()
            _keyLayouts.value = emptyList()
            return
        }
        val plugins = diskPlugins.map { disk ->
            val saved = savedStates[disk.manifest.id]
            InstalledPlugin(
                manifest = disk.manifest,
                previousVersion = disk.previousVersion,
                enabled = (saved?.enabled ?: true) && !disk.tampered && !disk.outdatedSchema,
                environments = saved?.environments,
                tampered = disk.tampered,
                outdatedSchema = disk.outdatedSchema,
            )
        }
        _plugins.value = plugins
        _installed.value = plugins.associate { it.id to it.install } + mockInstalls.value
        val enabledIds = plugins.filter { it.enabled }.mapTo(HashSet()) { it.id }
        _colorSchemes.value = diskPlugins.filter { it.manifest.id in enabledIds }.flatMap { it.colorSchemes }
        // The .termux-loaded layout rides the same list after the plugin layouts, so every
        // consumer — the terminal's rows and the settings page's choices — sees it uniformly.
        _keyLayouts.value = diskPlugins.filter { it.manifest.id in enabledIds }.flatMap { it.keyLayouts } +
            listOfNotNull(fileKeyLayoutEntry())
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
                state.writeStates(next)
            }
        }
    }

    private fun isRealPlugin(id: String): Boolean =
        id in savedStates || diskPlugins.any { it.manifest.id == id } || _plugins.value.any { it.id == id }

    private fun scanPlugins(): List<DiskPlugin> {
        val dirs = pluginsRoot.listFiles { file -> file.isDirectory } ?: return emptyList()
        return dirs.mapNotNull { dir ->
            // A corrupt install must not take the whole scan down with it.
            runCatching { scanPluginDir(dir) }.getOrNull()
        }.sortedBy { it.manifest.id }
    }

    private fun scanPluginDir(dir: File): DiskPlugin? {
        val id = dir.name
        if (!SAFE_ID.matches(id)) return null
        val versionDir = currentVersionDir(dir) ?: return null
        val json = File(versionDir, MANIFEST_FILE).takeIf { it.isFile }
            ?.let { runCatching { it.readText() }.getOrNull() }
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
            // integrity records were never installed through the app.
            if (recorded.isNullOrEmpty()) return null
            val outdated = json != null && isSchemaOneManifest(json)
            runCatching {
                Log.w(
                    TAG,
                    "plugin $id ${versionDir.name} manifest unreadable" +
                        if (outdated) " (schema 1); keeping it disabled" else "; keeping it disabled",
                )
            }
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
            // Logcat is best-effort: the android.jar stubs unit tests run against throw here.
            runCatching {
                Log.w(TAG, "plugin $id ${versionDir.name} changed after install; keeping it disabled")
            }
        }
        return DiskPlugin(
            manifest = manifest,
            previousVersion = previous,
            colorSchemes = colorEntries(versionDir, manifest),
            keyLayouts = keyEntries(versionDir, manifest),
            tampered = tampered,
            outdatedSchema = false,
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

    private fun colorEntries(versionDir: File, manifest: PluginManifest): List<PluginColorSchemeEntry> =
        manifest.contributions.colorSchemes.mapNotNull { contribution ->
            val colors = readDataFile(versionDir, contribution.file)
                ?.let(PluginDataFiles::parseColorScheme)
                ?: return@mapNotNull null
            PluginColorSchemeEntry(manifest.id, contribution.id, contribution.name, colors)
        }

    private fun keyEntries(versionDir: File, manifest: PluginManifest): List<PluginKeyLayoutEntry> =
        manifest.contributions.extraKeys.mapNotNull { contribution ->
            val rows = readDataFile(versionDir, contribution.file)
                ?.let(PluginDataFiles::parseKeyLayout)
                ?: return@mapNotNull null
            PluginKeyLayoutEntry(manifest.id, contribution.id, contribution.name, rows)
        }

    private fun readDataFile(versionDir: File, path: String): String? {
        // The manifest parser already rejects escaping paths; the check repeats here because
        // this is the step that reads files.
        val file = File(versionDir, path)
        if (!file.toPath().normalize().startsWith(versionDir.toPath())) return null
        return runCatching { file.takeIf { it.isFile }?.readText() }.getOrNull()
    }

    /** Updates confirmed by surviving a restart lose their rollback copy here. */
    private fun commitPendingUpdates() {
        pluginsRoot.listFiles { file -> file.isDirectory }?.forEach { dir ->
            if (File(dir, PREVIOUS_FILE).isFile) PluginPackages.commit(pluginsRoot, dir.name)
        }
    }

    private fun parseManifest(json: String): ManifestResult =
        parsePluginManifest(json, BuildConfig.VERSION_CODE).also { result ->
            // The interface shows one rejection reason; every problem the parser found
            // still lands in the log so a plugin author can see all of them at once.
            // Logcat is best-effort: the android.jar stubs unit tests run against throw here.
            if (result is ManifestResult.Failure) {
                runCatching {
                    result.problems.forEach { problem ->
                        Log.w(TAG, "plugin manifest ${problem.kind} at '${problem.path}'")
                    }
                }
            }
        }

    /** The version directory the `current` pointer names, when the name is safe and it exists. */
    private fun currentVersionDir(dir: File): File? = runCatching {
        File(dir, CURRENT_FILE).takeIf { it.isFile }
            ?.readText()?.trim()?.takeIf(::isSafeVersionDir)?.let { File(dir, it) }
            ?.takeIf { it.isDirectory }
    }.getOrNull()

    /**
     * Whether [dir]'s current version still has a manifest that parses for plugin [id];
     * used to keep hand-arranged or corrupt directories from gaining integrity records.
     */
    private fun hasValidManifest(dir: File, id: String): Boolean {
        val versionDir = currentVersionDir(dir) ?: return false
        val json = runCatching {
            File(versionDir, MANIFEST_FILE).takeIf { it.isFile }?.readText()
        }.getOrNull() ?: return false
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
            is PluginPackages.PackageResult.IoError -> PluginRejectReason.IoError
            is PluginPackages.PackageResult.NewerAppRequired -> PluginRejectReason.InvalidManifest
            is PluginPackages.PackageResult.Success -> PluginRejectReason.IoError
        }

    /** The file-level detail a rejection carries, when the package check produced one. */
    private val PluginPackages.PackageResult.rejectDetail: PluginRejectDetail?
        get() = (this as? PluginPackages.PackageResult.InvalidDataFile)?.let {
            PluginRejectDetail.InvalidDataFile(it.path, it.kind)
        }

    private companion object {
        const val TAG = "PluginStore"
        const val PREFERENCES = "plugins"
        const val MANIFEST_FILE = "plugin.json"
        const val CURRENT_FILE = "current"
        const val PREVIOUS_FILE = "previous"
        const val KEY_COLOR_SCHEME = "terminal_color_scheme"
        const val KEY_KEY_LAYOUT = "extra_keys_layout"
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

/** Installed plugins for the prototype's example data; kept in memory, never on disk. */
private val ExampleInstalls = mapOf(
    "extra-keys" to PluginInstall("1.2.0", enabled = true),
    "colors" to PluginInstall("2.0.1", enabled = true),
    "mirror" to PluginInstall("0.9.4", enabled = true, environments = setOf(1L, 2L)),
    "backup" to PluginInstall("1.0.1", enabled = false, environments = setOf(1L)),
    "prootkit" to PluginInstall("0.3.0", enabled = true),
)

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
