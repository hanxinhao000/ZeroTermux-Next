package dev.zerotermux.common

import java.io.File
import java.io.RandomAccessFile
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CrashGuardTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @After
    fun leaveRepairMode() {
        // The session is process-wide; a test that leaves it on would put later tests in it.
        RepairMode.exit()
    }

    /** The value, failing the test when it is null. */
    private fun <T : Any> present(value: T?): T {
        assertTrue("expected a value", value != null)
        return value!!
    }

    private val ui = GuardMark(GuardKind.Interface, "dev.example.ui")
    private val load = GuardMark(GuardKind.Load, "dev.example.load")
    private val startup = GuardMark(GuardKind.Startup, null)

    // -- ExitRecord ---------------------------------------------------------------------

    @Test
    fun `one abnormal exit is counted without entering repair mode`() {
        val record = ExitRecord().afterStart(setOf(ui), now = 1)
        assertEquals(1, record.consecutive)
        assertEquals(listOf(setOf(ui)), record.exits)
        assertNull(record.automatic)
    }

    @Test
    fun `two abnormal exits in a row enter repair mode naming both`() {
        val record = ExitRecord().afterStart(setOf(startup, load), now = 1).afterStart(setOf(ui), now = 2)
        val automatic = present(record.automatic)
        assertEquals(listOf(setOf(startup, load), setOf(ui)), automatic.exits)
        assertEquals(2L, automatic.enteredAt)
        // The latest exit's plugin comes first; a mark without a plugin names none.
        assertEquals(listOf("dev.example.ui", "dev.example.load"), automatic.pluginIds)
    }

    @Test
    fun `an ordinary exit in between starts the count again`() {
        val record = ExitRecord()
            .afterStart(setOf(ui), now = 1)
            .afterStart(emptySet(), now = 2)
            .afterStart(setOf(ui), now = 3)
        assertEquals(1, record.consecutive)
        assertNull(record.automatic)
    }

    @Test
    fun `an automatic repair stays through ordinary starts until it is left`() {
        val entered = ExitRecord().afterStart(setOf(ui), 1).afterStart(setOf(ui), 2)
        val later = entered.afterStart(emptySet(), now = 3)
        assertEquals(0, later.consecutive)
        assertEquals(entered.automatic, later.automatic)
    }

    @Test
    fun `further abnormal exits during a session update who may be involved`() {
        val record = ExitRecord()
            .afterStart(setOf(ui), 1)
            .afterStart(setOf(ui), 2)
            .afterStart(setOf(load), 3)
        val automatic = present(record.automatic)
        assertEquals(listOf(setOf(ui), setOf(load)), automatic.exits)
        assertEquals(listOf("dev.example.load", "dev.example.ui"), automatic.pluginIds)
        assertEquals(3L, automatic.enteredAt)
    }

    @Test
    fun `exits only during startup name no plugin`() {
        val record = ExitRecord().afterStart(setOf(startup), 1).afterStart(setOf(startup), 2)
        assertEquals(emptyList<String>(), present(record.automatic).pluginIds)
    }

    // -- GuardMarkerFile ----------------------------------------------------------------

    @Test
    fun `a new marker file holds no marks`() {
        val file = File(temporaryFolder.root, "marks")
        assertEquals(emptySet<GuardMark>(), GuardMarkerFile.open(file).read())
        assertEquals(GuardMarkerFile.SIZE.toLong(), file.length())
    }

    @Test
    fun `marks written by one mapping are read by the next`() {
        val file = File(temporaryFolder.root, "marks")
        val first = GuardMarkerFile.open(file)
        first.write(listOf(startup, ui))
        // A new process maps the file afresh; the page cache is all it reads from.
        assertEquals(setOf(startup, ui), GuardMarkerFile.open(file).read())
        first.write(emptyList())
        assertEquals(emptySet<GuardMark>(), GuardMarkerFile.open(file).read())
    }

    @Test
    fun `a slot being written does not disturb the active one`() {
        val file = File(temporaryFolder.root, "marks")
        val marks = GuardMarkerFile.open(file)
        marks.write(listOf(ui))
        marks.write(listOf(load))
        // The write after this one goes to the other slot; scribble over it the way a
        // process killed mid-write would leave it, before the active slot flips.
        val active = RandomAccessFile(file, "rw").use { access ->
            access.seek(8)
            val slot = access.readInt()
            access.seek(16L + (1 - slot) * ((GuardMarkerFile.SIZE - 16) / 2))
            access.write(ByteArray(64) { 0x5A })
            slot
        }
        assertEquals(1, active)
        assertEquals(setOf(load), GuardMarkerFile.open(file).read())
    }

    @Test
    fun `a damaged active slot reads as unreadable, not as no marks`() {
        val file = File(temporaryFolder.root, "marks")
        GuardMarkerFile.open(file).write(listOf(ui))
        RandomAccessFile(file, "rw").use { access ->
            access.seek(8)
            val slot = access.readInt()
            access.seek(16L + slot * ((GuardMarkerFile.SIZE - 16) / 2) + 8)
            access.write('X'.code)
        }
        assertNull(GuardMarkerFile.open(file).read())
    }

    @Test
    fun `marks past a slot's room are left out and the rest still read`() {
        val file = File(temporaryFolder.root, "marks")
        val many = (0 until 200).map { GuardMark(GuardKind.Message, "dev.example.plugin$it") }
        val marks = GuardMarkerFile.open(file)
        marks.write(many)
        val read = present(marks.read())
        assertTrue(read.isNotEmpty())
        assertTrue(read.size < many.size)
        assertEquals(many.take(read.size).toSet(), read)
    }

    // -- ExitRecordFile -----------------------------------------------------------------

    @Test
    fun `the exit record survives a round trip`() {
        val records = ExitRecordFile(File(temporaryFolder.root, "exits.json"))
        assertEquals(ExitRecord(), records.read())
        val record = ExitRecord().afterStart(setOf(startup, load), 5).afterStart(setOf(ui), 6)
        records.write(record)
        assertEquals(record, records.read())
    }

    @Test
    fun `a damaged exit record reads as unreadable, not as a new one`() {
        val file = File(temporaryFolder.root, "exits.json")
        file.writeText("{\"consecutive\":")
        assertNull(ExitRecordFile(file).read())
        file.writeText("{\"consecutive\":1,\"exits\":[[{\"kind\":\"elsewhere\"}]]}")
        assertNull(ExitRecordFile(file).read())
    }

    // -- ProcessGuard: one object per simulated process ---------------------------------

    private val markerFile get() = File(temporaryFolder.root, GuardMarkerFile.NAME)
    private val recordFile get() = File(temporaryFolder.root, ExitRecordFile.NAME)
    private val warnings = mutableListOf<String>()

    /** A new process: maps the same files afresh, as the next start after a death would. */
    /** Settle tasks the guards scheduled, run by hand: the delay passing is the test's call. */
    private val scheduled = mutableListOf<Pair<Long, () -> Unit>>()

    private fun settleAll() {
        val due = scheduled.toList()
        scheduled.clear()
        due.forEach { (_, task) -> task() }
    }

    private fun process(): ProcessGuard = ProcessGuard(
        GuardMarkerFile.open(markerFile),
        ExitRecordFile(recordFile),
        schedule = { delayMs, task -> scheduled += delayMs to task },
    ) { message, _ -> warnings += message }

    private fun inFlight(): Set<GuardMark>? = GuardMarkerFile.open(markerFile).read()

    @Test
    fun `marks are set while work runs and cleared when it ends`() {
        val guard = process()
        assertNull(guard.start(now = 1))
        val outer = guard.begin(ui)
        val inner = guard.begin(ui)
        val other = guard.begin(load)
        assertEquals(setOf(ui, load), inFlight())
        // Work of the same kind for the same plugin shares one mark until the last ends.
        inner.end()
        assertEquals(setOf(ui, load), inFlight())
        outer.end()
        outer.end()
        assertEquals(setOf(load), inFlight())
        other.end()
        assertEquals(emptySet<GuardMark>(), inFlight())
    }

    @Test
    fun `two processes dying in guarded work start the third in repair mode`() {
        process().apply { start(now = 1) }.begin(ui)
        // The process dies with the mark set: nothing ends it.
        process().apply { assertNull(start(now = 2)) }.begin(load)
        val automatic = present(process().start(now = 3))
        assertEquals(listOf(setOf(ui), setOf(load)), automatic.exits)
        assertEquals(listOf("dev.example.load", "dev.example.ui"), automatic.pluginIds)
        // The start cleared what the dead process left.
        assertEquals(emptySet<GuardMark>(), inFlight())
        assertTrue(warnings.isEmpty())
    }

    @Test
    fun `a process ending outside guarded work breaks the run`() {
        process().apply { start(now = 1) }.begin(ui)
        process().apply { start(now = 2) }.begin(ui).end()
        process().apply { assertNull(start(now = 3)) }.begin(ui)
        assertNull(process().start(now = 4))
    }

    @Test
    fun `work that threw keeps its mark until it settles, then the exit is ordinary`() {
        val guard = process()
        guard.start(now = 1)
        val token = guard.begin(ui)
        token.failed()
        token.end()
        // The throw may still be on its way to the thread's handler.
        assertEquals(setOf(ui), inFlight())
        assertEquals(listOf(ProcessGuard.SETTLE_MS), scheduled.map { it.first })
        settleAll()
        assertEquals(emptySet<GuardMark>(), inFlight())
        assertNull(process().start(now = 2))
        assertEquals(0, present(ExitRecordFile(recordFile).read()).consecutive)
    }

    @Test
    fun `a process dying from a throw keeps the marks of the work it came out of`() {
        val guard = process()
        guard.start(now = 1)
        val startupToken = guard.begin(startup)
        guard.begin(load).failed()
        guard.processDying()
        // Settling, or work ending while the handlers run, no longer reaches the file.
        settleAll()
        startupToken.end()
        assertEquals(setOf(startup, load), inFlight())
        process().start(now = 2)
        assertEquals(listOf(setOf(startup, load)), present(ExitRecordFile(recordFile).read()).exits)
    }

    @Test
    fun `work that threw and work still running share a mark until both are done`() {
        val guard = process()
        guard.start(now = 1)
        val running = guard.begin(ui)
        guard.begin(ui).failed()
        settleAll()
        assertEquals(setOf(ui), inFlight())
        running.end()
        assertEquals(emptySet<GuardMark>(), inFlight())
    }

    @Test
    fun `leaving an automatic session starts the count afresh`() {
        process().apply { start(now = 1) }.begin(ui)
        process().apply { start(now = 2) }.begin(ui)
        val third = process()
        present(third.start(now = 3))
        // Still on: a start without new exits keeps the session the person has not left.
        present(process().start(now = 4))
        third.automaticRepairEnded()
        assertNull(process().start(now = 5))
        assertEquals(ExitRecord(), ExitRecordFile(recordFile).read())
    }

    @Test
    fun `after leaving, two new exits enter again and name the new plugins`() {
        process().apply { start(now = 1) }.begin(ui)
        process().apply { start(now = 2) }.begin(ui)
        process().apply { present(start(now = 3)) }.automaticRepairEnded()
        process().apply { assertNull(start(now = 4)) }.begin(load)
        process().apply { assertNull(start(now = 5)) }.begin(load)
        val again = present(process().start(now = 6))
        assertEquals(listOf("dev.example.load"), again.pluginIds)
    }

    @Test
    fun `an unreadable record is reported and counting starts again`() {
        recordFile.writeText("not json")
        process().apply { start(now = 1) }.begin(ui)
        assertEquals(ExitRecord(), ExitRecordFile(recordFile).read())
        process().start(now = 2)
        assertEquals(1, warnings.size)
        assertEquals(1, present(ExitRecordFile(recordFile).read()).consecutive)
    }

    // -- RepairMode ---------------------------------------------------------------------

    @Test
    fun `a manual session ends on exit`() {
        RepairMode.enterManually()
        assertTrue(RepairMode.requested)
        assertEquals(RepairSession.Manual, RepairMode.session.value)
        RepairMode.exit()
        assertFalse(RepairMode.requested)
        assertNull(RepairMode.session.value)
    }

    @Test
    fun `an automatic session keeps its reason when entered by hand and opens the repair page once`() {
        val repair = AutomaticRepair(listOf(setOf(ui), setOf(ui)), enteredAt = 1)
        RepairMode.enterAutomatically(repair)
        RepairMode.enterManually()
        assertEquals(RepairSession.Automatic(repair), RepairMode.session.value)
        assertTrue(RepairMode.takeAutomaticOpening())
        assertFalse(RepairMode.takeAutomaticOpening())
        RepairMode.followShortcut(repair = false)
        assertFalse(RepairMode.requested)
    }

    @Test
    fun `a guard that was never installed records nothing`() {
        // Code under unit test and anything before process start runs without marks.
        val token = CrashGuard.begin("dev.example.ui", GuardKind.Interface)
        assertTrue(token === GuardToken.None)
        assertEquals(7, withCrashGuard(null, GuardKind.Message) { 7 })
    }
}
