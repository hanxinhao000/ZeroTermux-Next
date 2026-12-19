package dev.zerotermux.common

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update

/** How the running repair session began. */
internal sealed interface RepairSession {
    /** The person asked for it: the launcher shortcut, or a warm start entering it. */
    data object Manual : RepairSession

    /** The app quit abnormally in guarded work twice in a row; [repair] says where. */
    data class Automatic(val repair: AutomaticRepair) : RepairSession
}

/**
 * Whether the process runs in repair mode, and why. It is set before the view model builds
 * the backends — from the launch intent for a manual session, from [CrashGuard.install] at
 * process start for an automatic one — so [dev.zerotermux.plugins.data.PluginStore] skips
 * its disk scan and the environment backend leaves installs alone: a startup crash a plugin
 * could cause never happens while repairing. Process-wide because the backends are
 * singletons; entering repair mode on a warm start toggles the plugin store at runtime
 * instead. Gates read [requested]; work that must resume when the session ends collects
 * [session].
 */
internal object RepairMode {
    private val state = MutableStateFlow<RepairSession?>(null)
    private val automaticOpened = AtomicBoolean(false)

    /** The running session; null outside repair mode. */
    val session: StateFlow<RepairSession?> = state.asStateFlow()

    val requested: Boolean get() = state.value != null

    /**
     * An automatic session already running stays automatic: its reason still applies, and
     * the repair page is where the person would have gone anyway.
     */
    fun enterManually() {
        state.update { it ?: RepairSession.Manual }
    }

    fun enterAutomatically(repair: AutomaticRepair) {
        state.value = RepairSession.Automatic(repair)
    }

    /**
     * Ends the session however it began. Ending an automatic one also clears the record of
     * the exits that caused it, so the next two abnormal exits start a new count and the
     * next automatic session names the plugins involved then.
     */
    fun exit() {
        if (state.getAndUpdate { null } is RepairSession.Automatic) CrashGuard.automaticRepairEnded()
    }

    /** A launcher shortcut decides the session: repair enters it, any other leaves it. */
    fun followShortcut(repair: Boolean) {
        if (repair) enterManually() else exit()
    }

    /**
     * True once per process while an automatic session runs: the first activity opens the
     * repair page for it, whatever page saved state would restore. A later activity (a
     * rotation, say) finds the page already there.
     */
    fun takeAutomaticOpening(): Boolean =
        state.value is RepairSession.Automatic && automaticOpened.compareAndSet(false, true)
}
