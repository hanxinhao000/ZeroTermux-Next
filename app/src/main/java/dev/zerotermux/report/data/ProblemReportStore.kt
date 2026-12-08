package dev.zerotermux.report.data

import java.io.File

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
        val tmp = File(dir, "pending.json.tmp")
        tmp.writeText(json)
        if (!tmp.renameTo(pendingFile)) {
            pendingFile.writeText(json)
            tmp.delete()
        }
    }

    fun clear() {
        pendingFile.delete()
    }
}
