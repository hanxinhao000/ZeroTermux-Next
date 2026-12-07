package io.zerotermux.next.runtime

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.system.exitProcess

/**
 * 16 KB page-alignment gate for the native libraries packaged into the APK
 * (doc/runtime.md). Android 15 devices with 16 KB pages and the store listing
 * rules both require every PT_LOAD segment's p_align to be at least 16 KB.
 * The checkNativeAlignment Gradle task runs [main] over app/src/main/jniLibs and
 * the CMake output tree (.cxx); the file lives in the unit-test source set so it
 * stays out of the APK, and the ELF parsing is pure Kotlin so the unit tests can
 * feed it minimal headers.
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
    if (!isElf64Le) return ProgramHeaders.Rejected("不是 ELF64 小端文件")
    val header = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    val phoff = header.getLong(E_PHOFF)
    val phentsize = header.getShort(E_PHENTSIZE).toInt() and 0xFFFF
    var phnum = header.getShort(E_PHNUM).toInt() and 0xFFFF
    if (phentsize < PROGRAM_HEADER_SIZE || phoff < 0) {
        return ProgramHeaders.Rejected("程序头项大小异常")
    }
    if (phnum == PN_XNUM) {
        // The real count lives in section header 0's sh_info when e_phnum is maxed out.
        val shoff = header.getLong(E_SHOFF)
        if (shoff < 0 || shoff + SECTION_HEADER_SIZE > data.size) {
            return ProgramHeaders.Rejected("程序头数量溢出且节头表不完整")
        }
        phnum = header.getInt(shoff.toInt() + SH_INFO_OFFSET)
    }
    if (phnum < 0 || phoff + phnum.toLong() * phentsize > data.size) {
        return ProgramHeaders.Rejected("程序头表不完整")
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

internal fun libraryProblems(file: File): List<String> {
    val data = file.readBytes()
    return when (val headers = programHeaders(data)) {
        is ProgramHeaders.Rejected ->
            listOf("${file.path}: 不是有效的 ELF64 文件（${headers.reason}）")
        is ProgramHeaders.Parsed -> belowRequiredAlign(headers.loads).map {
            "${file.path}: LOAD 段 #${it.headerIndex} 的 p_align=${it.align}，小于 $REQUIRED_LOAD_ALIGN"
        }
    }
}

fun main(args: Array<String>) {
    if (args.isEmpty()) {
        System.err.println("checkNativeAlignment: 缺少要检查的目录")
        exitProcess(2)
    }
    val libraries = librariesUnder(args.map(::File))
    if (libraries.isEmpty()) {
        System.err.println("checkNativeAlignment: 在 ${args.joinToString()} 下没有找到 .so 文件")
        exitProcess(1)
    }
    val problems = libraries.flatMap(::libraryProblems)
    if (problems.isEmpty()) {
        println("checkNativeAlignment: ${libraries.size} 个原生库的 LOAD 段 p_align 均不小于 $REQUIRED_LOAD_ALIGN")
        return
    }
    problems.forEach(::println)
    println("checkNativeAlignment: ${problems.size} 个 LOAD 段对齐不足 $REQUIRED_LOAD_ALIGN")
    println("改法：从源码构建的上游在链接参数加 -Wl,-z,max-page-size=16384；预编译二进制不能直接修改，需要上游提供对齐版本或改从源码自行编译")
    exitProcess(1)
}
