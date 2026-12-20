package dev.zerotermux.terminal

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import android.os.Handler
import android.os.Looper
import dev.zerotermux.plugins.region.RegionCallOrigin
import dev.zerotermux.plugins.region.SessionStreamDirection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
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
    /** The session's plugin stream links; null for sessions no plugin may join (SSH). */
    private val streams: SessionStreams? = null,
    /** What the Termux environment's files say about this view; null for every other environment. */
    private val termuxView: TermuxSessionView? = null,
) : AutoCloseable {

    /**
     * Whether the session is one of a Termux environment: its terminal then answers and takes
     * modes like the official Termux emulator (decision D6 in termux-parity.md), so programs
     * that choose by what the terminal reports behave as they do there. Fixed for its life.
     */
    private val termux: Boolean = termuxView != null

    /** Which output the display emulator is parsing right now; see [writeDisplay]. Main thread only. */
    private enum class Feed {
        /** Output as the session wrote it, also fed to the text model. */
        Real,

        /** Output a `session.output@1` link rewrote: it shows, but answers and side effects come from [realEmulator]. */
        Rewritten,
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var feeding: Feed? = null
    private val scrollback = scrollbackLines

    /**
     * The emulator [TerminalSurface] draws. It may be built off the main thread: its callbacks
     * are posted to the main looper it is given, never run on the creating thread.
     */
    val emulator: TerminalEmulator = TerminalEmulatorFactory.create(
        defaultForeground = terminalColor(initialColors.foreground),
        defaultBackground = terminalColor(initialColors.background),
        onKeyboardInput = { bytes ->
            when (feeding) {
                null -> send(bytes)
                // The terminal answering a query in the output: not typing, so no input link sees it.
                Feed.Real -> answer(bytes)
                // An answer to output a plugin made up: the session never asked for it.
                Feed.Rewritten -> Unit
            }
        },
        onBell = { if (feeding != Feed.Rewritten) onBell?.invoke() },
        onResize = { dimensions ->
            size = dimensions.rows to dimensions.columns
            realEmulatorOrNull?.resize(dimensions.rows, dimensions.columns)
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
        onClipboardCopy = { text -> if (feeding != Feed.Rewritten) onClipboardCopy?.invoke(text) },
        autoDetectUrls = true,
        inlineImages = InlineImages.On(),
        termux = termux,
    ).also {
        it.applyColorScheme(
            TermuxViewColors.palette(initialColors.ansi, termuxView?.style), initialColors.foreground, initialColors.background,
        )
        TermlibScrollback.set(it, scrollbackLines)
    }

    /**
     * A plugin color scheme's colors, or the built-in palette when [colors] is null. The emulator
     * keeps per-cell palette indices, so swapping the palette recolors the live screen.
     */
    fun applyColors(colors: PluginTerminalColors) {
        appliedColors = colors
        val palette = TermuxViewColors.palette(colors.ansi, this.termuxView?.style)
        emulator.applyColorScheme(palette, colors.foreground, colors.background)
        realEmulatorOrNull?.applyColorScheme(palette, colors.foreground, colors.background)
    }

    /**
     * What the environment's files say about this view, snapshot state so the surface follows a
     * reload. Set by the workspace; a reload re-applies the palette and the cursor, while the
     * scrollback length is fixed when the session starts, as in Termux.
     */
    var termuxView by mutableStateOf(termuxView)
        private set

    /** Takes a re-read of the environment's files: palette, cursor style and blinking follow at once. */
    fun applyTermuxView(view: TermuxSessionView?) {
        if (view == termuxView) return
        termuxView = view
        appliedColors?.let(::applyColors)
        applyCursorBlink()
    }

    /** The scheme the last [applyColors] set, which the original-output emulator gets when it is made. */
    private var appliedColors: PluginTerminalColors? = null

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
    /** The blink preference: the environment's `terminal-cursor-blink-rate` when it writes one, else the app's. */
    private val blinkEnabled = { TermuxViewRules.blinks(this.termuxView?.properties, cursorBlinkEnabled()) }
    private val blinkFilter = CursorBlinkFilter(blinkEnabled)
    /** The real output's own cursor-blink state while the screen shows rewritten output. */
    private val realBlinkFilter = CursorBlinkFilter(blinkEnabled)
    private var collectJob: Job? = null
    private var outputPipe: OutputRewritePipe? = null

    /** The display's rows and columns as last reported, for sizing [realEmulator]. */
    private var size: Pair<Int, Int>? = null

    private var realEmulatorOrNull: TerminalEmulator? = null

    /**
     * The session's real output, parsed apart from the screen once a `session.output@1` link
     * rewrites it (protocol 3, 6.9; plan E5): the terminal's answers to queries, the bell and
     * OSC 52 copies come from here, never from rewritten bytes, so a plugin cannot inject an
     * answer into the session or reach the clipboard through its rewrite. Null until a link
     * first rewrites this session's output. Main thread only.
     */
    val realEmulator: TerminalEmulator? get() = realEmulatorOrNull

    /**
     * Whether the screen shows the session's original output instead of what plugins made of
     * it (plan E7): the real emulator's screen, read-only. Ends by itself when no link rewrites
     * output any more, because the original screen then stops moving.
     */
    var showingOriginal by mutableStateOf(false)

    /** The emulator the surface draws: the original output while [showingOriginal] and one exists. */
    val shownEmulator: TerminalEmulator get() = if (showingOriginal) realEmulatorOrNull ?: emulator else emulator

    private fun realEmulator(): TerminalEmulator = realEmulatorOrNull ?: TerminalEmulatorFactory.create(
        initialRows = size?.first ?: DEFAULT_ROWS,
        initialCols = size?.second ?: DEFAULT_COLUMNS,
        onKeyboardInput = { bytes -> answer(bytes) },
        onBell = { onBell?.invoke() },
        onClipboardCopy = { text -> onClipboardCopy?.invoke(text) },
        termux = termux,
    ).also {
        TermlibScrollback.set(it, scrollback)
        appliedColors?.let { colors ->
            it.applyColorScheme(TermuxViewColors.palette(colors.ansi, termuxView?.style), colors.foreground, colors.background)
        }
        realEmulatorOrNull = it
    }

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
            // Output as written, for the screen and the text model alike.
            val pending = OutputCoalescer(OUTPUT_PENDING_CAPACITY)
            // While a link rewrites output: the real bytes for the text model and the real
            // emulator, and the rewritten ones for the screen alone (plan E5).
            val real = OutputCoalescer(OUTPUT_PENDING_CAPACITY)
            val shown = OutputCoalescer(OUTPUT_PENDING_CAPACITY)
            // The emulator only ever sees writes from this ticker: one drain per frame keeps a
            // flooding session from queueing unbounded writeInput calls on the main thread.
            val ticker = launch {
                while (isActive) {
                    delay(OUTPUT_FLUSH_MS)
                    pending.drain()?.let(::feedOutput)
                    real.drain()?.let(::feedReal)
                    shown.drain()?.let(::feedRewritten)
                }
            }
            val links = streams?.links
            // The links run off the main thread: a frame being drawn there would otherwise hold
            // every chunk's round trip, and a late link lets its chunk through unchanged.
            val pipe = links?.let { OutputRewritePipe(it, this + Dispatchers.Default) { bytes -> enqueueAll(shown, bytes) } }
            outputPipe = pipe
            var rewriting = false
            try {
                // Reading and merging happen off the main thread; only the merged writes cross back.
                withContext(Dispatchers.IO) {
                    transport.output.collect { chunk ->
                        // One volatile read decides it while no plugin rewrites output.
                        val rewrite = pipe != null && links != null &&
                            (pipe.busy || links.linked(SessionStreamDirection.Output))
                        if (rewrite != rewriting) {
                            // What the other path still holds goes out first, so nothing overtakes it.
                            awaitDrained(if (rewrite) listOf(pending) else listOf(real, shown))
                            rewriting = rewrite
                            if (!rewrite) mainHandler.post { showingOriginal = false }
                        }
                        if (rewrite && pipe != null) {
                            enqueueAll(real, chunk)
                            pipe.offer(chunk)
                        } else {
                            enqueueAll(pending, chunk)
                        }
                    }
                }
            } finally {
                ticker.cancel()
                pipe?.close()
                // The flow ended: whatever is still pending belongs on screen before we stop.
                while (true) {
                    val rest = pending.drain() ?: break
                    feedOutput(rest)
                }
                real.drain()?.let(::feedReal)
                shown.drain()?.let(::feedRewritten)
            }
        }
    }

    private suspend fun awaitDrained(coalescers: List<OutputCoalescer>) {
        while (coalescers.any { it.pendingBytes > 0 }) delay(OUTPUT_BACKPRESSURE_MS)
    }

    /**
     * Writes [bytes] to the display emulator, bracketed by two messages on the main looper so
     * the callbacks it posts meanwhile know which output they answer: termlib posts every
     * callback, typed keys and query answers alike, so only their place in the queue tells
     * them apart. Local sessions only; the others have no links to keep answers away from.
     */
    private fun writeDisplay(bytes: ByteArray, feed: Feed) {
        if (streams == null) {
            emulator.writeInput(bytes)
            return
        }
        mainHandler.post { feeding = feed }
        emulator.writeInput(bytes)
        mainHandler.post { feeding = null }
    }

    /** Output the screen shows as rewritten; the text model already has the real bytes. */
    private fun feedRewritten(bytes: ByteArray) {
        writeDisplay(blinkFilter.filter(bytes), Feed.Rewritten)
    }

    /** The real output while the screen shows rewritten bytes: for the AI's text model and the real emulator. */
    private fun feedReal(bytes: ByteArray) {
        realEmulator().writeInput(bytes)
        if (screenTextLive()) screenText.feed(realBlinkFilter.filter(bytes))
    }

    /** termlib parsing runs on the main thread, once per merged chunk; the text model only while the assistant is on. */
    private fun feedOutput(bytes: ByteArray) {
        val filtered = blinkFilter.filter(bytes)
        writeDisplay(filtered, Feed.Real)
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

    /**
     * Bytes the person typed or pasted; dropped while [userPaused] or disconnected. While an
     * input link takes part they go through the session's input queue first (plan E2).
     */
    private fun send(bytes: ByteArray) {
        if (!connected || userPaused || showingOriginal) return
        val gate = streams
        if (gate != null && gate.interceptsInput()) {
            gate.submitInput(bytes, RegionCallOrigin.Person) { settled -> transport.offer(settled) }
            return
        }
        // offer() enqueues synchronously, so the queue sees keystrokes in the order they
        // were produced; a launched write would race its siblings into the queue.
        transport.offer(bytes)
    }

    /** The terminal's own answer to a query in the real output; gated like typing, but no input link sees it. */
    private fun answer(bytes: ByteArray) {
        if (!connected || userPaused) return
        transport.offer(bytes)
    }

    /** Paging keys write their escape to the session through the same gated path as typed input. */
    fun sendPaging(bytes: ByteArray) = send(bytes)

    /** Text a plugin's key, gesture or toolbar item types for the person, on the same gated path. */
    fun sendTyped(text: String) = send(text.toByteArray())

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
        val properties = termuxView?.properties
        val blink = blinkEnabled()
        // The cursor style of the environment's file is the terminal's default; DECSCUSR also
        // sets blinking, so it goes first and the mode follows it.
        TermuxViewRules.cursorStyle(properties)?.let { emulator.writeInput(TermuxViewRules.cursorStyleSequence(it, blink)) }
        emulator.writeInput(if (blink) CursorBlinkOnSequence else CursorBlinkOffSequence)
    }

    override fun close() {
        collectJob?.cancel()
        outputPipe?.close()
        transport.close()
        // The emulator rejects every call once closed, and its surface can still be mid-crossfade
        // for a few hundred milliseconds; release it only after the fade has certainly ended.
        scope.launch {
            delay(EMULATOR_RELEASE_MS)
            emulator.close()
            realEmulatorOrNull?.close()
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
        outputPipe?.close()
        // No surface is fading here; the emulator can close at once.
        emulator.close()
        realEmulatorOrNull?.close()
    }

    private companion object {
        // Longer than the session crossfade (2 × SHORT_UI_TRANSITION_MS).
        const val EMULATOR_RELEASE_MS = 500L
        // One emulator write per frame: fast enough to read as live output, slow enough that a
        // flooding child cannot keep the main thread inside writeInput.
        const val OUTPUT_FLUSH_MS = 16L
        const val OUTPUT_BACKPRESSURE_MS = 4L
        const val OUTPUT_PENDING_CAPACITY = 256 * 1024
        // The real emulator's size until the display reports one; the same as the session's start size.
        const val DEFAULT_ROWS = 24
        const val DEFAULT_COLUMNS = 80
        /** RIS, the terminal's full reset. */
        val FULL_RESET = "\u001bc".toByteArray()
    }
}

/**
 * The extra keys' modifiers, surfaced to termlib as a [ModifierManager]. A tap arms a modifier for
 * the next key, which consumes it, as Termux's sticky modifiers do; a long press locks it until it
 * is tapped again. CTRL and ALT reach termlib; SHIFT and FN are kept here, since termlib's own key
 * handling has no use for them.
 */
internal class SessionModifierManager : ModifierManager {
    private var oneShot by mutableStateOf(emptySet<String>())
    private var locked by mutableStateOf(emptySet<String>())

    /** Whether [name] (CTRL, ALT, SHIFT or FN) applies to the next key: armed or locked. */
    fun active(name: String): Boolean = name in oneShot || name in locked

    val ctrl: Boolean get() = active(CTRL)
    val alt: Boolean get() = active(ALT)
    val shift: Boolean get() = active(SHIFT)
    val fn: Boolean get() = active(FN)

    /** The libvterm modifier mask for dispatching extra keys ourselves. */
    val mask: Int
        get() = (if (ctrl) MODIFIER_CTRL else 0) or (if (alt) MODIFIER_ALT else 0) or (if (shift) MODIFIER_SHIFT else 0)

    /** A tap: arms [name] for the next key, or unlocks it when it is locked. */
    fun toggle(name: String) {
        if (name in locked) {
            locked = locked - name
            oneShot = oneShot - name
        } else {
            oneShot = if (name in oneShot) oneShot - name else oneShot + name
        }
    }

    /** A long press: locks [name] until it is tapped again, or turns the lock off. */
    fun lock(name: String) {
        oneShot = oneShot - name
        locked = if (name in locked) locked - name else locked + name
    }

    override fun isCtrlActive(): Boolean = ctrl

    override fun isAltActive(): Boolean = alt

    override fun isShiftActive(): Boolean = false

    /** A key consumes the armed modifiers; locked ones stay. */
    override fun clearTransients() {
        oneShot = emptySet()
    }

    internal companion object {
        const val CTRL = "CTRL"
        const val ALT = "ALT"
        const val SHIFT = "SHIFT"
        const val FN = "FN"

        // libvterm's modifier bits, the same ones KeyboardHandler builds for hardware keys.
        const val MODIFIER_SHIFT = 1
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
