package dev.zerotermux.common

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Writes [bytes] to [file] atomically: the bytes land in a unique temporary file beside the
 * target and are moved over it, so a reader sees the old content or the new one, never a torn
 * write. A filesystem that cannot rename atomically fails the write rather than risk it.
 * [executable] sets the owner's execute bit before the move, so a program run by path never
 * meets the new file without it.
 */
internal fun writeFileAtomic(file: File, bytes: ByteArray, executable: Boolean = false) {
    file.parentFile?.mkdirs()
    val temporary = File.createTempFile(".${file.name}.", ".tmp", file.parentFile)
    try {
        temporary.writeBytes(bytes)
        if (executable && !temporary.setExecutable(true, true)) {
            throw IOException("cannot make $temporary executable")
        }
        Files.move(
            temporary.toPath(),
            file.toPath(),
            StandardCopyOption.ATOMIC_MOVE,
            StandardCopyOption.REPLACE_EXISTING,
        )
    } finally {
        temporary.delete()
    }
}
