package dev.zerotermux.terminal

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import dev.zerotermux.plugins.PluginTerminalColors
import org.connectbot.terminal.ComposeController
import org.connectbot.terminal.InlineImages
import org.connectbot.terminal.ModifierManager
import org.connectbot.terminal.TerminalEmulator
import org.connectbot.terminal.TerminalEmulatorFactory
import org.connectbot.terminal.TerminalAccessibilityState

/**
 * One open terminal session end to end: the [TerminalTransport] byte stream feeding a termlib
 * emulator, the emulator feeding the Compose surface, and a text model so the AI can read what is
 * on screen. [TerminalWorkspace] owns one per session key so it survives the terminal page and
 * keeps collecting output while another session is on screen.
 */
internal class TerminalRuntime(
    val transport: OrderedTransport,
    private val scope: CoroutineScope,
    /**
     * Whether the assistant can read the screen right now. The text model exists only for
     * it, so while the answer is false the output bytes are not parsed a second time.
     */
    private val screenTextEnabled: () -> Boolean,
    /**
     * Whether the cursor may blink. Read per output sequence and whenever the mode is
     * re-applied, so a settings toggle takes effect without restarting the session.
     */
    private val cursorBlinkEnabled: () -> Boolean,
    /** Lines of scrollback the session keeps, from the terminal settings; fixed for its life. */
    scrollbackLines: Int,
    /** Initial terminal palette so the very first rendered frame uses the active scheme without a dark flash. */
    initialColors: PluginTerminalColors = BuiltInSchemes.Dark,
) : AutoCloseable {

    /**
     * The emulator [TerminalSurface] draws. It may be built off the main thread: its callbacks
     * are posted to the main looper it is given, never run on the creating thread.
     */
    val emulator: TerminalEmulator = TerminalEmulatorFactory.create(
        defaultForeground = terminalColor(initialColors.foreground),
        defaultBackground = terminalColor(initialColors.background),
        onKeyboardInput = { bytes -> send(bytes) },
        onBell = { onBell?.invoke() },
        onResize = { dimensions ->
            transport.resize(
                TerminalSize(
                    columns = dimensions.columns,
                    rows = dimensions.rows,
                    widthPixels = dimensions.widthPixels,
                    heightPixels = dimensions.heightPixels,
                ),
            )
            screenText.resize(dimensions.columns, dimensions.rows)
        },
        onClipboardCopy = { text -> onClipboardCopy?.invoke(text) },
        autoDetectUrls = true,
        inlineImages = InlineImages.On(),
    ).also {
        it.applyColorScheme(initialColors.ansi.toIntArray(), initialColors.foreground, initialColors.background)
        TermlibScrollback.set(it, scrollbackLines)
    }

    /**
     * A plugin color scheme's colors, or the built-in palette when [colors] is null. The emulator
     * keeps per-cell palette indices, so swapping the palette recolors the live screen.
     */
    fun applyColors(colors: PluginTerminalColors) {
        emulator.applyColorScheme(colors.ansi.toIntArray(), colors.foreground, colors.background)
    }

    /** Sticky CTRL/ALT state for the extra keys row; termlib reads it for typed input too. */
    val modifierManager = SessionModifierManager()

    /** How the surface draws this session; snapshot state so a change redraws it at once. */
    var rendering by mutableStateOf(TerminalRendering())

    /**
     * The screen reader's review of this session: frozen text, reading position and selection
     * survive switching sessions or leaving the page, as long as the session lives.
     */
    val accessibility = TerminalAccessibilityState()

    /**
     * termlib's handle for IME composition, set by [TerminalSurface]. While compose mode is on,
     * typed text buffers at the cursor until Enter instead of reaching the session at once —
     * the only way an IME can compose CJK input for the terminal. Snapshot state so the menu's
     * checkbox follows the toggle.
     */
    var composeController by mutableStateOf<ComposeController?>(null)

    private val screenText = TerminalScreenText()
    private val blinkFilter = CursorBlinkFilter(cursorBlinkEnabled)
    private var collectJob: Job? = null

    /** Set by the surface: the AI operating the session pauses what the person types. */
    var userPaused = false

    /** Set by the surface: a disconnected session keeps its screen but takes no input. */
    var connected = true

    /** Set by the visible terminal screen: haptic feedback on BEL when enabled in Appearance. */
    var onBell: (() -> Unit)? = null

    /** Set by the visible terminal screen: writes OSC 52 clipboard payloads to the system clipboard. */
    var onClipboardCopy: ((String) -> Unit)? = null

    fun start() {
        applyCursorBlink()
        collectJob = scope.launch {
            val pending = OutputCoalescer(OUTPUT_PENDING_CAPACITY)
            // The emulator only ever sees writes from this ticker: one drain per frame keeps a
            // flooding session from queueing unbounded writeInput calls on the main thread.
            val ticker = launch {
                while (isActive) {
                    delay(OUTPUT_FLUSH_MS)
                    pending.drain()?.let(::feedOutput)
                }
            }
            try {
                // Reading and merging happen off the main thread; only the merged writes cross back.
                withContext(Dispatchers.IO) {
                    transport.output.collect { chunk -> enqueueAll(pending, chunk) }
                }
            } finally {
                ticker.cancel()
                // The flow ended: whatever is still pending belongs on screen before we stop.
                while (true) {
                    val rest = pending.drain() ?: break
                    feedOutput(rest)
                }
            }
        }
    }

    /** termlib parsing runs on the main thread, once per merged chunk; the text model only while the assistant is on. */
    private fun feedOutput(bytes: ByteArray) {
        val filtered = blinkFilter.filter(bytes)
        emulator.writeInput(filtered)
        if (screenTextLive()) screenText.feed(filtered)
    }

    private var screenTextFed = false

    /**
     * Whether the text model takes this output. Output skipped while the assistant was off is
     * gone, so when it comes back on the model starts over from a full reset instead of
     * splicing new output onto a screen that no longer matches.
     */
    private fun screenTextLive(): Boolean {
        val on = screenTextEnabled()
        if (on && !screenTextFed) screenText.feed(FULL_RESET)
        screenTextFed = on
        return on
    }

    /**
     * Appends [chunk] to [pending], waiting for frame ticks when it is full — that wait is the
     * backpressure that keeps the pty reader and the child process from running ahead.
     */
    private suspend fun enqueueAll(pending: OutputCoalescer, chunk: ByteArray) {
        var offset = 0
        while (offset < chunk.size) {
            val length = minOf(chunk.size - offset, pending.capacity)
            while (!pending.append(chunk, offset, length)) {
                delay(OUTPUT_BACKPRESSURE_MS)
            }
            offset += length
        }
    }

    /** What is on screen now — scrollback plus visible rows — for the AI to read. */
    fun readScreen(): String = screenText.text()

    /** Bytes the person typed or pasted; dropped while [userPaused] or disconnected. */
    private fun send(bytes: ByteArray) {
        if (!connected || userPaused) return
        // offer() enqueues synchronously, so the queue sees keystrokes in the order they
        // were produced; a launched write would race its siblings into the queue.
        transport.offer(bytes)
    }

    /** Paging keys write their escape to the session through the same gated path as typed input. */
    fun sendPaging(bytes: ByteArray) = send(bytes)

    /**
     * RIS: a terminal-side reset, fed as output so the emulator and the text model clear
     * together. It never reaches the transport — a shell has no use for it.
     */
    fun reset() {
        emulator.writeInput(FULL_RESET)
        applyCursorBlink()
        if (screenTextLive()) screenText.feed(FULL_RESET)
    }

    /**
     * Points libvterm's mode 12 at the preference. Emulator only — the shell never sees
     * it. RIS, DECSTR and cursor restores all reset the mode to blink, so this runs after
     * each of them and whenever the setting changes.
     */
    fun applyCursorBlink() {
        emulator.writeInput(if (cursorBlinkEnabled()) CursorBlinkOnSequence else CursorBlinkOffSequence)
    }

    override fun close() {
        collectJob?.cancel()
        transport.close()
        // The emulator rejects every call once closed, and its surface can still be mid-crossfade
        // for a few hundred milliseconds; release it only after the fade has certainly ended.
        scope.launch {
            delay(EMULATOR_RELEASE_MS)
            emulator.close()
        }
    }

    /**
     * Lets go of what the workspace owned — the output collector and the emulator — while the
     * session's transport stays open: sessions are process-level and outlive the view model,
     * so a later workspace re-attaches the same transport instead of finding a closed one.
     */
    fun release() {
        collectJob?.cancel()
        collectJob = null
        // No surface is fading here; the emulator can close at once.
        emulator.close()
    }

    private companion object {
        // Longer than the session crossfade (2 × SHORT_UI_TRANSITION_MS).
        const val EMULATOR_RELEASE_MS = 500L
        // One emulator write per frame: fast enough to read as live output, slow enough that a
        // flooding child cannot keep the main thread inside writeInput.
        const val OUTPUT_FLUSH_MS = 16L
        const val OUTPUT_BACKPRESSURE_MS = 4L
        const val OUTPUT_PENDING_CAPACITY = 256 * 1024
        /** RIS, the terminal's full reset. */
        val FULL_RESET = "\u001bc".toByteArray()
    }
}

/**
 * The extra keys' one-shot CTRL and ALT, surfaced to termlib as a [ModifierManager]: pressing a
 * key consumes the held modifiers, exactly like Termux's sticky modifiers.
 */
internal class SessionModifierManager : ModifierManager {
    var ctrl by mutableStateOf(false)
        private set
    var alt by mutableStateOf(false)
        private set

    /** The libvterm modifier mask for dispatching extra keys ourselves. */
    val mask: Int get() = (if (ctrl) MODIFIER_CTRL else 0) or (if (alt) MODIFIER_ALT else 0)

    fun toggleCtrl() {
        ctrl = !ctrl
    }

    fun toggleAlt() {
        alt = !alt
    }

    override fun isCtrlActive(): Boolean = ctrl

    override fun isAltActive(): Boolean = alt

    override fun isShiftActive(): Boolean = false

    override fun clearTransients() {
        ctrl = false
        alt = false
    }

    internal companion object {
        // libvterm's modifier bits, the same ones KeyboardHandler builds for hardware keys.
        const val MODIFIER_ALT = 2
        const val MODIFIER_CTRL = 4
    }
}

/** The 16 ANSI colors, tuned to the dark terminal palette. */
internal val TerminalAnsiColors = intArrayOf(
    0xFF1D1F26.toInt(), // black
    0xFFCC6666.toInt(), // red
    0xFF7FD493.toInt(), // green — the prompt's user@host
    0xFFE6C07B.toInt(), // yellow
    0xFF8AB4F8.toInt(), // blue — the prompt's directory
    0xFFB4A5FF.toInt(), // magenta — the AI's mark
    0xFF56B6C2.toInt(), // cyan
    0xFFE4E4EA.toInt(), // white — default foreground
    0xFF9A9AA6.toInt(), // bright black — muted output
    0xFFF2889B.toInt(), // bright red
    0xFFA9DC76.toInt(), // bright green
    0xFFE5C07B.toInt(), // bright yellow
    0xFF7AA2F7.toInt(), // bright blue
    0xFFBB9AF7.toInt(), // bright magenta
    0xFF7DCFFF.toInt(), // bright cyan
    0xFFFFFFFF.toInt(), // bright white
)
