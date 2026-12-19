package dev.zerotermux.common

import android.os.Process
import android.util.Log
import java.io.File
import java.io.IOException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess
import kotlinx.coroutines.CancellationException

/**
 * The work a guard mark covers. Each is a stretch where the app's own process handles
 * something a plugin supplied, or is starting up, and where dying means the next start
 * should be suspicious of it.
 */
internal enum class GuardKind(val word: String) {
    /** The app starting; see [CrashGuard.beginStartup] for where it ends. */
    Startup("startup"),

    /** Reading one plugin's installed files into the plugin list. */
    Load("load"),

    /** A plugin's lifecycle hook or interception link running for an app operation. */
    Interception("interception"),

    /** Applying a layout a plugin supplied. */
    Layout("layout"),

    /** Drawing an interface a plugin supplied. */
    Interface("interface"),

    /** Handling what a plugin's script or program sent. */
    Message("message"),
    ;

    companion object {
        fun ofWord(word: String): GuardKind? = entries.firstOrNull { it.word == word }
    }
}

/** One stretch of guarded work: its kind and the plugin it runs for, null for none. */
internal data class GuardMark(val kind: GuardKind, val pluginId: String?)

/** Ends a stretch of guarded work; only the first [end] or [failed] counts. */
internal class GuardToken internal constructor(private val onEnd: ((failed: Boolean) -> Unit)?) {
    private val ended = AtomicBoolean(false)

    /** The work finished, or was cancelled: the process lives on, the mark goes. */
    fun end() = finish(failed = false)

    /**
     * The work threw. Whether the process survives is not known yet: an uncaught throw
     * reaches the thread's handler only after it has unwound past here. The mark stays for
     * [ProcessGuard.SETTLE_MS] and goes then if the process is still alive.
     */
    fun failed() = finish(failed = true)

    private fun finish(failed: Boolean) {
        if (onEnd != null && ended.compareAndSet(false, true)) onEnd.invoke(failed)
    }

    companion object {
        /** The token of a process that has no guard: nothing is recorded, so nothing ends. */
        val None = GuardToken(null)
    }
}

/**
 * Runs [block] as guarded work: if the process dies before it returns, the next start
 * counts an abnormal exit in [kind] work for [pluginId]. A return, a non-local return or a
 * cancellation ends the mark; a throw ends it with [GuardToken.failed], so a throw that
 * goes on to kill the process still leaves the mark behind. Usable from suspending code:
 * the block is inlined.
 */
internal inline fun <T> withCrashGuard(pluginId: String?, kind: GuardKind, block: () -> T): T {
    val token = CrashGuard.begin(pluginId, kind)
    var threw = false
    try {
        return block()
    } catch (e: Throwable) {
        threw = e !is CancellationException
        throw e
    } finally {
        if (threw) token.failed() else token.end()
    }
}

/**
 * Tells abnormal exits apart from ordinary ones, and turns two in a row into an automatic
 * repair session.
 *
 * Before guarded work the process sets a mark naming the work and the plugin, and clears it
 * when the work ends. Marks live in a small memory-mapped file ([GuardMarkerFile]): a store
 * into the mapping lands in the kernel's page cache, which outlives the process however it
 * dies — an uncaught exception, an ANR kill, a native crash, the system's SIGKILL — while
 * costing no system call. A process that finds marks the previous one left knows that
 * process died inside guarded work; one that finds none knows it did not.
 * [ExitRecord.afterStart] keeps the count across starts, and [ExitRecord.AUTOMATIC_REPAIR_EXITS]
 * abnormal exits in a row put the process into repair mode by itself, with the marks of
 * those exits as the reason. The session lasts until the person leaves the repair page;
 * leaving it clears the record ([RepairMode.exit]).
 *
 * Guarded stretches are kept short and in the foreground where possible: an ordinary
 * system kill that happens to land inside one counts too, and two in a row would open
 * repair mode for nothing.
 */
internal object CrashGuard {
    private const val TAG = "CrashGuard"

    /** Under the app's files directory; holds [GuardMarkerFile] and [ExitRecordFile]. */
    const val DIRECTORY = "crash-guard"

    @Volatile
    private var guard: ProcessGuard? = null

    private val startupBegun = AtomicBoolean(false)

    @Volatile
    private var startup: GuardToken? = null

    /**
     * Called once at process start, before any component can set marks or build the
     * backends that read [RepairMode]: counts the previous process's exit and starts the
     * automatic repair session it earned. Without a working marker file the process runs
     * unguarded; that only loses the count, never the app.
     */
    fun install(directory: File) {
        if (guard != null) return
        val settler = ScheduledThreadPoolExecutor(1) { task -> Thread(task, TAG).apply { isDaemon = true } }
        val opened = try {
            ProcessGuard(
                GuardMarkerFile.open(File(directory, GuardMarkerFile.NAME)),
                ExitRecordFile(File(directory, ExitRecordFile.NAME)),
                schedule = { delayMs, task -> settler.schedule(task, delayMs, TimeUnit.MILLISECONDS) },
            ) { message, error -> Log.w(TAG, message, error) }
        } catch (e: IOException) {
            Log.w(TAG, "the in-flight marks cannot be mapped; this process runs unguarded", e)
            return
        }
        guard = opened
        // An uncaught throw ends the process: the marks of the work it came out of, still
        // settling, must stay in the file, whatever the handlers after this one take.
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            opened.processDying()
            if (previous != null) {
                previous.uncaughtException(thread, error)
            } else {
                Process.killProcess(Process.myPid())
                exitProcess(10)
            }
        }
        val automatic = opened.start(System.currentTimeMillis()) ?: return
        Log.w(
            TAG,
            "repair mode after ${automatic.exits.size} abnormal exits in a row: " +
                "work=${automatic.exits.flatten().map { it.kind.word }.distinct()} plugins=${automatic.pluginIds}",
        )
        RepairMode.enterAutomatically(automatic)
    }

    /** Starts guarded work; prefer [withCrashGuard] where the work is one block. */
    fun begin(pluginId: String?, kind: GuardKind): GuardToken =
        guard?.begin(GuardMark(kind, pluginId)) ?: GuardToken.None

    /**
     * The startup stretch: from the first activity creation in the process, before the view
     * model builds the backends, to [endStartup] — called once a frame has been drawn after
     * the plugin store's first load published, or when the activity stops first, since
     * nothing is drawn behind a stopped activity and a background kill afterwards is
     * ordinary. Later activity creations in the same process are not startup.
     */
    fun beginStartup() {
        if (startupBegun.compareAndSet(false, true)) startup = begin(null, GuardKind.Startup)
    }

    fun endStartup() {
        startup?.end()
    }

    /** [RepairMode.exit] ended an automatic session; the exits that earned it are settled. */
    internal fun automaticRepairEnded() {
        guard?.automaticRepairEnded()
    }
}

/**
 * One process's guard: the marks in flight, counted so nested and parallel work of the same
 * kind for the same plugin shares one mark, and the record of the exits before it. The file
 * holds the work in flight and the work that threw in the last [SETTLE_MS]; it is written
 * only when that set of distinct marks changes, and no longer once the process is dying.
 */
internal class ProcessGuard(
    private val markers: GuardMarkerFile,
    private val records: ExitRecordFile,
    /** Runs a task after a delay in milliseconds, off the caller's thread. */
    private val schedule: (Long, () -> Unit) -> Unit,
    private val warn: (String, Throwable?) -> Unit,
) {
    private val lock = Any()
    private val inFlight = LinkedHashMap<GuardMark, Int>()
    private val settling = LinkedHashMap<GuardMark, Int>()
    private var dying = false

    /**
     * Folds the previous process's marks into the exit record and clears them; returns the
     * automatic repair this process starts in, or null. The marks are cleared before the
     * record is written, so a death in between loses one count rather than counting one
     * exit twice.
     */
    fun start(now: Long): AutomaticRepair? {
        val leftover = markers.read() ?: emptySet<GuardMark>().also {
            warn("the in-flight marks are unreadable; the last exit counts as ordinary", null)
        }
        synchronized(lock) { markers.write(marks()) }
        val saved = records.read()
        if (saved == null) warn("the exit record is unreadable; counting starts again", null)
        val before = saved ?: ExitRecord()
        val after = before.afterStart(leftover, now)
        // An unreadable record is replaced at once, so it is reported once, not every start.
        if (saved == null || after != before) save(after)
        return after.automatic
    }

    fun begin(mark: GuardMark): GuardToken {
        change { inFlight.add(mark) }
        return GuardToken { failed ->
            change {
                inFlight.take(mark)
                if (failed) settling.add(mark)
            }
            if (failed) schedule(SETTLE_MS) { change { settling.take(mark) } }
        }
    }

    /**
     * The process is going down from an uncaught throw: the file keeps what it holds now,
     * the marks of the work the throw came out of included.
     */
    fun processDying() {
        synchronized(lock) { dying = true }
    }

    private fun change(update: () -> Unit) {
        synchronized(lock) {
            if (dying) return
            val before = marks()
            update()
            val after = marks()
            if (after != before) markers.write(after)
        }
    }

    private fun marks(): Set<GuardMark> = LinkedHashSet(inFlight.keys).apply { addAll(settling.keys) }

    private fun LinkedHashMap<GuardMark, Int>.add(mark: GuardMark) {
        this[mark] = (this[mark] ?: 0) + 1
    }

    private fun LinkedHashMap<GuardMark, Int>.take(mark: GuardMark) {
        val count = this[mark] ?: return
        if (count > 1) this[mark] = count - 1 else remove(mark)
    }

    fun automaticRepairEnded() {
        save(ExitRecord())
    }

    private fun save(record: ExitRecord) {
        try {
            records.write(record)
        } catch (e: IOException) {
            warn("the exit record cannot be saved", e)
        }
    }

    companion object {
        /**
         * How long the mark of work that threw stays. An uncaught throw reaches the
         * thread's handler as soon as it has unwound, long before this; a throw caught on
         * the way lets the mark go once this has passed.
         */
        const val SETTLE_MS = 2_000L
    }
}
