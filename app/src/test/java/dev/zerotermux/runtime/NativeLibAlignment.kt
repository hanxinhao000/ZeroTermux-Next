package dev.zerotermux.runtime

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile
import kotlin.system.exitProcess

/**
 * 16 KB page-alignment gate for the native libraries packaged into the APK
 * (doc/runtime.md). Android 15 devices with 16 KB pages and the store listing
 * rules both require every PT_LOAD segment's p_align to be at least 16 KB.
 * The checkNativeAlignment Gradle task runs [main] over the built APK, so every
 * .so that ships in the package is covered, including the ones dependencies bring
 * in (termlib's libvterm) that never touch jniLibs or .cxx. The file lives in the
 * unit-test source set so it stays out of the APK, and the ELF parsing is pure
 * Kotlin so the unit tests can feed it minimal headers.
 */

// ELF64 little-endian header layout, byte offsets from the start of the file.
private const val ELF_HEADER_SIZE = 64
private const val ELF_CLASS_64 = 2
private const val ELF_DATA_LSB = 1
private const val E_PHOFF = 32
private const val E_SHOFF = 40
private const val E_PHENTSIZE = 54
private const val E_PHNUM = 56
private const val PN_XNUM = 0xFFFF
private const val SECTION_HEADER_SIZE = 64
private const val SH_INFO_OFFSET = 44
private const val PROGRAM_HEADER_SIZE = 56
private const val P_TYPE_OFFSET = 0
private const val P_ALIGN_OFFSET = 48
private const val PT_LOAD = 1

/** The p_align every PT_LOAD segment must reach: 16 KB. */
internal const val REQUIRED_LOAD_ALIGN = 16384L

internal data class LoadSegment(val headerIndex: Int, val align: Long)

internal sealed interface ProgramHeaders {
    data class Parsed(val loads: List<LoadSegment>) : ProgramHeaders
    data class Rejected(val reason: String) : ProgramHeaders
}

internal fun programHeaders(data: ByteArray): ProgramHeaders {
    val isElf64Le = data.size >= ELF_HEADER_SIZE &&
        data[0] == 0x7F.toByte() && data[1] == 'E'.code.toByte() &&
        data[2] == 'L'.code.toByte() && data[3] == 'F'.code.toByte() &&
        data[4] == ELF_CLASS_64.toByte() && data[5] == ELF_DATA_LSB.toByte()
    if (!isElf64Le) return ProgramHeaders.Rejected("not a little-endian ELF64 file")
    val header = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    val phoff = header.getLong(E_PHOFF)
    val phentsize = header.getShort(E_PHENTSIZE).toInt() and 0xFFFF
    var phnum = header.getShort(E_PHNUM).toInt() and 0xFFFF
    if (phentsize < PROGRAM_HEADER_SIZE || phoff < 0) {
        return ProgramHeaders.Rejected("unexpected program header entry size")
    }
    if (phnum == PN_XNUM) {
        // The real count lives in section header 0's sh_info when e_phnum is maxed out.
        val shoff = header.getLong(E_SHOFF)
        if (shoff < 0 || shoff + SECTION_HEADER_SIZE > data.size) {
            return ProgramHeaders.Rejected("program header count overflows and the section header table is incomplete")
        }
        phnum = header.getInt(shoff.toInt() + SH_INFO_OFFSET)
    }
    if (phnum < 0 || phoff + phnum.toLong() * phentsize > data.size) {
        return ProgramHeaders.Rejected("incomplete program header table")
    }
    val loads = mutableListOf<LoadSegment>()
    for (index in 0 until phnum) {
        val entry = phoff.toInt() + index * phentsize
        if (header.getInt(entry + P_TYPE_OFFSET) == PT_LOAD) {
            loads += LoadSegment(index, header.getLong(entry + P_ALIGN_OFFSET))
        }
    }
    return ProgramHeaders.Parsed(loads)
}

internal fun belowRequiredAlign(loads: List<LoadSegment>): List<LoadSegment> =
    loads.filter { it.align < REQUIRED_LOAD_ALIGN }

internal fun librariesUnder(roots: List<File>): List<File> =
    roots.filter { it.isDirectory }
        .flatMap { it.walkTopDown().filter { entry -> entry.isFile && entry.extension == "so" } }
        .sortedBy { it.path }

/** The .so entries an APK or AAR archive carries, as (entry name, bytes) pairs. */
internal fun librariesInArchive(archive: File): List<Pair<String, ByteArray>> =
    ZipFile(archive).use { zip ->
        zip.entries().asSequence()
            .filter { !it.isDirectory && it.name.startsWith("lib/") && it.name.endsWith(".so") }
            .map { entry -> entry.name to zip.getInputStream(entry).readBytes() }
            .sortedBy { it.first }
            .toList()
    }

internal fun libraryProblems(name: String, data: ByteArray): List<String> =
    when (val headers = programHeaders(data)) {
        is ProgramHeaders.Rejected ->
            listOf("$name: not a valid ELF64 file (${headers.reason})")
        is ProgramHeaders.Parsed -> belowRequiredAlign(headers.loads).map {
            "$name: LOAD segment #${it.headerIndex} has p_align=${it.align}, below $REQUIRED_LOAD_ALIGN"
        }
    }

internal fun libraryProblems(file: File): List<String> =
    libraryProblems(file.path, file.readBytes())

fun main(args: Array<String>) {
    if (args.isEmpty()) {
        System.err.println("checkNativeAlignment: nothing to check")
        exitProcess(2)
    }
    // Directories and loose .so files keep working for ad-hoc runs; APKs and other
    // archives are scanned entry by entry so packaged libraries are all covered.
    val libraries = args.flatMap { arg ->
        val file = File(arg)
        when {
            file.isDirectory -> librariesUnder(listOf(file)).map { it.path to it.readBytes() }
            file.extension == "apk" || file.extension == "zip" || file.extension == "aar" ->
                librariesInArchive(file)
            file.extension == "so" -> listOf(file.path to file.readBytes())
            else -> emptyList()
        }
    }.sortedBy { it.first }
    if (libraries.isEmpty()) {
        System.err.println("checkNativeAlignment: no .so files under ${args.joinToString()}")
        exitProcess(1)
    }
    val problems = libraries.flatMap { (name, data) -> libraryProblems(name, data) }
    if (problems.isEmpty()) {
        println("checkNativeAlignment: all ${libraries.size} native libraries align their LOAD segments to at least $REQUIRED_LOAD_ALIGN")
        return
    }
    problems.forEach(::println)
    println("checkNativeAlignment: ${problems.size} LOAD segments are aligned below $REQUIRED_LOAD_ALIGN")
    println("Fix: link source-built upstreams with -Wl,-z,max-page-size=16384; prebuilt binaries cannot be patched, so they need an aligned build from upstream or a build from source")
    exitProcess(1)
}
