package dev.zerotermux.common

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.util.zip.CRC32
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Why a process started in repair mode by itself: the marks each of the abnormal exits
 * before it left, oldest first, and when the session began.
 */
internal data class AutomaticRepair(val exits: List<Set<GuardMark>>, val enteredAt: Long) {
    /**
     * The plugins named in those exits, latest exit first, each once: the ones that may be
     * involved. Empty when no exit was attributed to a plugin, which means the app quit
     * while starting.
     */
    val pluginIds: List<String>
        get() = exits.asReversed().flatMap { marks -> marks.mapNotNull { it.pluginId } }.distinct()
}

/**
 * The exits before this process: how many in a row were abnormal, the marks of the last
 * [AUTOMATIC_REPAIR_EXITS] of them, and the automatic repair they earned, which stays until
 * the person leaves repair mode.
 */
internal data class ExitRecord(
    val consecutive: Int = 0,
    val exits: List<Set<GuardMark>> = emptyList(),
    val automatic: AutomaticRepair? = null,
) {
    /**
     * The record once a process starts and finds [leftover] — the marks the previous process
     * died with, empty when it ended outside guarded work. A clean exit breaks the run of
     * abnormal ones; an automatic repair already earned stays until it is left. Reaching
     * [AUTOMATIC_REPAIR_EXITS] in a row, again or for the first time, makes the automatic
     * repair name the latest exits.
     */
    fun afterStart(leftover: Set<GuardMark>, now: Long): ExitRecord {
        if (leftover.isEmpty()) return copy(consecutive = 0, exits = emptyList())
        val count = consecutive + 1
        val recent = (exits + listOf(leftover)).takeLast(AUTOMATIC_REPAIR_EXITS)
        return ExitRecord(
            consecutive = count,
            exits = recent,
            automatic = if (count >= AUTOMATIC_REPAIR_EXITS) AutomaticRepair(recent, now) else automatic,
        )
    }

    companion object {
        /** Abnormal exits in a row that open repair mode at the next start. */
        const val AUTOMATIC_REPAIR_EXITS = 2
    }
}

/**
 * The marks in flight, in a fixed-size memory-mapped file. Two slots alternate: a write
 * fills the slot not in use and then flips the one aligned integer that names the active
 * slot, so a process killed mid-write leaves the previous set readable, never a torn one.
 * Nothing is forced to disk: the page cache survives the process, and only a kernel crash
 * or power loss could lose a write, after which there is no app exit to judge.
 *
 * Layout: magic, format version, active slot, reserved (four ints), then two slots of
 * [SLOT] bytes, each a payload length, a CRC-32 of the payload and the payload itself: one
 * `kind<TAB>pluginId` line per mark, the plugin id empty for none. Plugin ids never carry
 * tabs or line breaks (the manifest id pattern). Marks past a slot's room are left out;
 * the ones written still say that work was in flight.
 */
internal class GuardMarkerFile private constructor(private val buffer: MappedByteBuffer) {

    /** The marks the file holds: empty for a new file or one in a format this build does not know, null when damaged. */
    fun read(): Set<GuardMark>? = synchronized(buffer) {
        if (buffer.getInt(MAGIC_AT) != MAGIC || buffer.getInt(VERSION_AT) != VERSION) return emptySet()
        val slot = buffer.getInt(ACTIVE_AT)
        if (slot != 0 && slot != 1) return null
        val base = HEADER + slot * SLOT
        val length = buffer.getInt(base)
        if (length < 0 || length > PAYLOAD) return null
        val bytes = ByteArray(length) { buffer.get(base + SLOT_HEADER + it) }
        if (crcOf(bytes) != buffer.getInt(base + CRC_AT)) return null
        decode(String(bytes, Charsets.UTF_8))
    }

    fun write(marks: Collection<GuardMark>) = synchronized(buffer) {
        val bytes = encode(marks)
        val fresh = buffer.getInt(MAGIC_AT) != MAGIC || buffer.getInt(VERSION_AT) != VERSION
        val target = if (fresh) 0 else 1 - buffer.getInt(ACTIVE_AT).coerceIn(0, 1)
        val base = HEADER + target * SLOT
        bytes.forEachIndexed { index, byte -> buffer.put(base + SLOT_HEADER + index, byte) }
        buffer.putInt(base + CRC_AT, crcOf(bytes))
        buffer.putInt(base, bytes.size)
        buffer.putInt(ACTIVE_AT, target)
        if (fresh) {
            // The magic goes last: until it is there the file reads as new, not as damaged.
            buffer.putInt(VERSION_AT, VERSION)
            buffer.putInt(MAGIC_AT, MAGIC)
        }
    }

    private fun encode(marks: Collection<GuardMark>): ByteArray {
        val out = StringBuilder()
        var size = 0
        for (mark in marks) {
            val line = "${mark.kind.word}\t${mark.pluginId.orEmpty()}\n"
            val bytes = line.toByteArray(Charsets.UTF_8).size
            if (size + bytes > PAYLOAD) break
            out.append(line)
            size += bytes
        }
        return out.toString().toByteArray(Charsets.UTF_8)
    }

    private fun decode(text: String): Set<GuardMark> =
        text.lineSequence().filter { it.isNotEmpty() }.mapNotNullTo(LinkedHashSet()) { line ->
            val kind = GuardKind.ofWord(line.substringBefore('\t')) ?: return@mapNotNullTo null
            GuardMark(kind, line.substringAfter('\t', "").takeIf { it.isNotEmpty() })
        }

    private fun crcOf(bytes: ByteArray): Int = CRC32().apply { update(bytes) }.value.toInt()

    companion object {
        const val NAME = "in-flight"
        const val SIZE = 8192
        private const val MAGIC = 0x5A54474D // "ZTGM"
        private const val VERSION = 1
        private const val MAGIC_AT = 0
        private const val VERSION_AT = 4
        private const val ACTIVE_AT = 8
        private const val HEADER = 16
        private const val SLOT = (SIZE - HEADER) / 2
        private const val CRC_AT = 4
        private const val SLOT_HEADER = 8
        private const val PAYLOAD = SLOT - SLOT_HEADER

        /** Maps [file], creating it at [SIZE]; the mapping stays valid after the file is closed. */
        @Throws(IOException::class)
        fun open(file: File): GuardMarkerFile {
            file.parentFile?.mkdirs()
            RandomAccessFile(file, "rw").use { access ->
                if (access.length() != SIZE.toLong()) access.setLength(SIZE.toLong())
                return GuardMarkerFile(access.channel.map(FileChannel.MapMode.READ_WRITE, 0, SIZE.toLong()))
            }
        }
    }
}

/** [ExitRecord] as a small JSON file, rewritten atomically at process start and on leaving repair mode. */
internal class ExitRecordFile(private val file: File) {

    /** The saved record; a new one when none was saved, null when the file cannot be read. */
    fun read(): ExitRecord? {
        if (!file.exists()) return ExitRecord()
        return try {
            decode(JSONObject(file.readText()))
        } catch (e: IOException) {
            null
        } catch (e: JSONException) {
            null
        }
    }

    @Throws(IOException::class)
    fun write(record: ExitRecord) {
        writeFileAtomic(file, encode(record).toString().toByteArray(Charsets.UTF_8))
    }

    private fun encode(record: ExitRecord): JSONObject = JSONObject().apply {
        put("consecutive", record.consecutive)
        put("exits", exitsJson(record.exits))
        record.automatic?.let { automatic ->
            put(
                "automatic",
                JSONObject().put("enteredAt", automatic.enteredAt).put("exits", exitsJson(automatic.exits)),
            )
        }
    }

    private fun exitsJson(exits: List<Set<GuardMark>>) = JSONArray().apply {
        exits.forEach { marks ->
            put(
                JSONArray().apply {
                    marks.forEach { mark ->
                        put(JSONObject().put("kind", mark.kind.word).apply { mark.pluginId?.let { put("plugin", it) } })
                    }
                },
            )
        }
    }

    @Throws(JSONException::class)
    private fun decode(json: JSONObject): ExitRecord = ExitRecord(
        consecutive = json.getInt("consecutive"),
        exits = exitsOf(json.getJSONArray("exits")),
        automatic = json.optJSONObject("automatic")?.let { automatic ->
            AutomaticRepair(exitsOf(automatic.getJSONArray("exits")), automatic.getLong("enteredAt"))
        },
    )

    @Throws(JSONException::class)
    private fun exitsOf(array: JSONArray): List<Set<GuardMark>> = (0 until array.length()).map { i ->
        val marks = array.getJSONArray(i)
        (0 until marks.length()).mapTo(LinkedHashSet()) { j ->
            val mark = marks.getJSONObject(j)
            val word = mark.getString("kind")
            GuardMark(
                GuardKind.ofWord(word) ?: throw JSONException("unknown guard kind: $word"),
                if (mark.has("plugin")) mark.getString("plugin") else null,
            )
        }
    }

    companion object {
        const val NAME = "exits.json"
    }
}
