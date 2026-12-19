package dev.zerotermux.plugins.data

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import dev.zerotermux.R
import dev.zerotermux.environment.LinuxEnvironment
import dev.zerotermux.environment.RuntimeProfile
import dev.zerotermux.environment.data.uiLocaleTag
import dev.zerotermux.environment.label
import dev.zerotermux.environment.profileFor
import dev.zerotermux.plugins.InstalledPlugin
import dev.zerotermux.plugins.ShortcutContribution
import dev.zerotermux.plugins.entry.PluginEntryContract
import dev.zerotermux.plugins.entry.PluginEntryInvalidReason
import dev.zerotermux.plugins.entry.PluginEntryLaunch
import dev.zerotermux.plugins.entry.PluginEntryPin
import dev.zerotermux.plugins.entry.PluginEntryPlan
import dev.zerotermux.plugins.entry.PluginEntryResolution
import dev.zerotermux.plugins.entry.PluginEntryTarget
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What asking the launcher to pin a plugin entry came back with. */
internal sealed interface PluginEntryPinResult {
    /** The pin request was handed to the launcher; the record lands when it confirms. */
    data object Requested : PluginEntryPinResult

    /** This target is already pinned under [shortcutId]. */
    data class AlreadyPinned(val shortcutId: String) : PluginEntryPinResult

    /** The launcher cannot pin shortcuts, or refused the request. */
    data object Unsupported : PluginEntryPinResult

    /** Boot scripts are enabled through their own toggle, never pinned. */
    data object UnsupportedTarget : PluginEntryPinResult

    /** The target does not resolve right now; [reason] says why. */
    data class Invalid(val reason: PluginEntryInvalidReason) : PluginEntryPinResult
}

/**
 * The launcher-shortcut side of plugin entry points: pinning a resolved target through
 * [ShortcutManagerCompat.requestPinShortcut], and the reconciler that keeps pinned
 * shortcuts honest — disabling them with a reason when the plugin, the target or the
 * environment goes away, re-enabling when it comes back, and forgetting records for
 * shortcuts the user removed in the launcher.
 *
 * Pinned shortcuts are dynamic shortcuts the launcher owns; [PluginEntryPinReceiver]
 * records each confirmed pin, and [ensureStarted] (called once from MainActivity)
 * collects plugin, environment, profile and pin state so every change re-resolves every
 * pin. The intent each pinned shortcut fires names the non-exported
 * `PluginEntryActivity` trampoline — by class name, because the architecture rules keep
 * `plugins` from importing `app` — which hands the target to MainActivity through
 * [PluginEntryHandoff].
 */
internal object PluginEntryShortcuts {

    private const val TAG = "PluginEntryShortcuts"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val started = AtomicBoolean(false)

    /**
     * Supplies the user-facing text [ShortcutManagerCompat.disableShortcuts] shows as
     * the reason; the app layer installs the localized strings when the activity starts.
     */
    var disableReasonText: (PluginEntryInvalidReason) -> String? = { null }

    /** Whether the launcher on this device can pin shortcuts at all. */
    fun canPin(context: Context): Boolean =
        ShortcutManagerCompat.isRequestPinShortcutSupported(context)

    /**
     * Starts the reconciler once per process. It re-resolves every stored pin whenever
     * the plugin list, the environment signature, the profiles or the pin records
     * change — plugin disable/uninstall, target removal, environment deletion all flow
     * through those.
     */
    fun ensureStarted(context: Context) {
        if (!started.compareAndSet(false, true)) return
        val app = context.applicationContext
        PluginEntryStore.init(app)
        scope.launch {
            // Reconciling before the first scan would read no plugin and disable every pin
            // the launcher kept across the restart.
            PluginHosts.store(app).awaitLoaded()
            combine(
                PluginEntrySupport.pluginsFlow(app),
                PluginEntrySupport.environmentFlow(app),
                PluginEntrySupport.profilesFlow(app),
                PluginEntryStore.pins,
                PluginEntrySupport.repairingFlow(app),
            ) { plugins, environments, profiles, pins, repairing ->
                ReconcileInput(plugins, environments, profiles, pins, repairing)
            }.collect { input -> reconcile(app, input) }
        }
    }

    /**
     * Asks the launcher to pin [target]. The target must resolve now — a pin that
     * cannot run would be disabled on the next reconcile anyway — and must not be a
     * boot script. [shortcut] is the `contributes.shortcuts` declaration the offer
     * came from: its title and icon label the pinned shortcut when present. The pin
     * record itself is written by [PluginEntryPinReceiver] when the launcher confirms;
     * until then [PluginEntryStore.pinForTarget] sees nothing.
     */
    suspend fun pin(
        context: Context,
        target: PluginEntryTarget,
        shortcut: ShortcutContribution? = null,
    ): PluginEntryPinResult {
        val app = context.applicationContext
        PluginEntryStore.init(app)
        if (target is PluginEntryTarget.Boot) return PluginEntryPinResult.UnsupportedTarget
        if (!canPin(app)) return PluginEntryPinResult.Unsupported
        // Resolution touches the plugin store and the filesystem; keep it off the caller.
        val resolution = withContext(Dispatchers.IO) { PluginEntrySupport.resolve(app, target) }
        val launch = (resolution as? PluginEntryResolution.Ready)?.launch
            ?: return PluginEntryPinResult.Invalid(
                (resolution as PluginEntryResolution.Invalid).reason)
        PluginEntryStore.pinForTarget(app, target.key)?.let {
            return PluginEntryPinResult.AlreadyPinned(it.shortcutId)
        }
        val shortcutId = "plugin-entry-${UUID.randomUUID()}"
        val info = shortcutInfo(app, shortcutId, launch, target, shortcut)
        val callback = PendingIntent.getBroadcast(
            app,
            shortcutId.hashCode(),
            Intent(app, PluginEntryPinReceiver::class.java)
                .putExtra(PluginEntryContract.EXTRA_PIN_SHORTCUT_ID, shortcutId)
                .putExtra(PluginEntryContract.EXTRA_PIN_TARGET, target.key),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return if (ShortcutManagerCompat.requestPinShortcut(app, info, callback.intentSender)) {
            PluginEntryPinResult.Requested
        } else {
            PluginEntryPinResult.Unsupported
        }
    }

    // -- internals ------------------------------------------------------------

    private data class ReconcileInput(
        val plugins: List<InstalledPlugin>,
        val environments: List<LinuxEnvironment>,
        val profiles: List<RuntimeProfile>,
        val pins: Map<String, PluginEntryPin>,
        val repairMode: Boolean,
    )

    private fun reconcile(context: Context, input: ReconcileInput) {
        val pinned = try {
            ShortcutManagerCompat.getShortcuts(context, ShortcutManagerCompat.FLAG_MATCH_PINNED)
        } catch (e: Exception) {
            // The launcher service can be gone mid-call; the next state change retries.
            Log.w(TAG, "cannot list pinned shortcuts", e)
            return
        }
        val pinnedIds = pinned.map { it.id }.toSet()
        // A shortcut the user removed in the launcher leaves no pin behind.
        input.pins.keys.filter { it !in pinnedIds }.forEach {
            PluginEntryStore.removePin(context, it)
        }
        // disableShortcuts takes one message per call, so group pins by their reason.
        val enable = mutableListOf<ShortcutInfoCompat>()
        val disable = mutableMapOf<String?, MutableList<String>>()
        input.pins.values.forEach { pin ->
            if (pin.shortcutId !in pinnedIds) return@forEach
            when (
                val resolution = PluginEntryPlan.stored(
                    pin.target, input.plugins, input.environments, input.repairMode,
                    canHostScripts = { PluginEntrySupport.canHostScripts(context, it) },
                    profileFor = { input.profiles.profileFor(it) },
                )
            ) {
                is PluginEntryResolution.Ready ->
                    pinned.firstOrNull { it.id == pin.shortcutId }?.let(enable::add)
                is PluginEntryResolution.Invalid ->
                    disable.getOrPut(disableReasonText(resolution.reason)) { mutableListOf() }
                        .add(pin.shortcutId)
            }
        }
        if (enable.isNotEmpty()) {
            try {
                ShortcutManagerCompat.enableShortcuts(context, enable)
            } catch (e: Exception) {
                Log.w(TAG, "enableShortcuts failed", e)
            }
        }
        disable.forEach { (message, ids) ->
            try {
                ShortcutManagerCompat.disableShortcuts(context, ids, message)
            } catch (e: Exception) {
                Log.w(TAG, "disableShortcuts failed", e)
            }
        }
    }

    private fun shortcutInfo(
        context: Context,
        shortcutId: String,
        launch: PluginEntryLaunch,
        target: PluginEntryTarget,
        shortcut: ShortcutContribution?,
    ): ShortcutInfoCompat {
        // The shortcut contribution's own title and icon win; the resolved
        // contribution's text is the fallback for pins made without one.
        val title = (shortcut?.title ?: launch.title).resolve(uiLocaleTag(context))
        val environmentName = launch.environment.customName
            ?: context.getString(launch.environment.distribution.label)
        val iconRes = shortcut?.icon?.drawableRes ?: when (launch) {
            is PluginEntryLaunch.Panel, is PluginEntryLaunch.Page -> R.drawable.shortcut_plugins
            else -> R.drawable.shortcut_terminal
        }
        return ShortcutInfoCompat.Builder(context, shortcutId)
            .setShortLabel(title)
            .setLongLabel("$title · $environmentName")
            .setIcon(IconCompat.createWithResource(context, iconRes))
            .setIntent(
                Intent().setClassName(context.packageName, PluginEntryContract.TRAMPOLINE_CLASS)
                    .setAction(PluginEntryContract.ACTION)
                    .putExtra(PluginEntryContract.EXTRA_TARGET, target.key),
            )
            .build()
    }
}
