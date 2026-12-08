package dev.zerotermux.report.data

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * The crash report waiting for the person's decision on next launch: one JSON file under the
 * app's files directory. It is written by the crash handler and removed when the report is
 * sent or the person declines; a corrupt file reads as absent.
 */
internal class ProblemReportStore(private val dir: File) {
    private val pendingFile get() = File(dir, "pending.json")

    fun pending(): String? = pendingFile
        .takeIf { it.isFile }
        ?.readText()
        ?.takeIf { it.isNotBlank() }

    fun save(json: String) {
        dir.mkdirs()
        // The crash handler and the app can both save; a unique temporary file and an atomic
        // rename keep each save whole.
        val tmp = File.createTempFile("pending.", ".tmp", dir)
        try {
            tmp.writeText(json)
            Files.move(tmp.toPath(), pendingFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    fun clear() {
        pendingFile.delete()
    }
}
