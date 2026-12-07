package io.zerotermux.next.runtime

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeLibAlignmentTest {

    private data class Phdr(val type: Int, val align: Long)

    private fun phdr(type: Int, align: Long) = Phdr(type, align)

    /** Minimal ELF64 little-endian image: header plus the given program headers. */
    private fun elf(vararg phdrs: Phdr): ByteArray {
        val buffer = ByteBuffer.allocate(64 + phdrs.size * 56).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put(
            byteArrayOf(
                0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(),
                2, 1, // ELFCLASS64, ELFDATA2LSB
            ) + ByteArray(10)
        )
        buffer.putShort(3) // e_type ET_DYN
        buffer.putShort(183) // e_machine EM_AARCH64
        buffer.putInt(1) // e_version
        buffer.putLong(0) // e_entry
        buffer.putLong(64) // e_phoff
        buffer.putLong(0) // e_shoff
        buffer.putInt(0) // e_flags
        buffer.putShort(64) // e_ehsize
        buffer.putShort(56) // e_phentsize
        buffer.putShort(phdrs.size.toShort()) // e_phnum
        buffer.putShort(64) // e_shentsize
        buffer.putShort(0) // e_shnum
        buffer.putShort(0) // e_shstrndx
        phdrs.forEach { ph ->
            buffer.putInt(ph.type)
            buffer.putInt(5) // p_flags R+X
            buffer.putLong(0) // p_offset
            buffer.putLong(0) // p_vaddr
            buffer.putLong(0) // p_paddr
            buffer.putLong(0x1000) // p_filesz
            buffer.putLong(0x1000) // p_memsz
            buffer.putLong(ph.align)
        }
        return buffer.array()
    }

    @Test
    fun readsTheAlignmentOfEveryLoadSegment() {
        val data = elf(
            phdr(PT_LOAD, 4096),
            phdr(PT_NOTE, 4),
            phdr(PT_LOAD, 16384),
        )
        val parsed = programHeaders(data)
        assertTrue(parsed is ProgramHeaders.Parsed)
        assertEquals(
            listOf(LoadSegment(0, 4096), LoadSegment(2, 16384)),
            (parsed as ProgramHeaders.Parsed).loads,
        )
    }

    @Test
    fun readsTheRealProgramHeaderCountWhenPhnumIsMaxedOut() {
        // e_phnum = PN_XNUM moves the count into section header 0's sh_info.
        val loads = listOf(phdr(PT_LOAD, 4096), phdr(PT_LOAD, 16384))
        val data = elf(*loads.toTypedArray())
        val extended = data + ByteArray(64)
        val view = ByteBuffer.wrap(extended).order(ByteOrder.LITTLE_ENDIAN)
        view.putShort(56, 0xFFFF.toShort()) // e_phnum
        view.putLong(40, data.size.toLong()) // e_shoff -> the trailing section header
        view.putInt(data.size + 44, loads.size) // sh_info of section header 0
        val parsed = programHeaders(extended)
        assertTrue(parsed is ProgramHeaders.Parsed)
        assertEquals(2, (parsed as ProgramHeaders.Parsed).loads.size)
    }

    @Test
    fun rejectsFilesThatAreNotElf64LittleEndian() {
        assertTrue(programHeaders(ByteArray(128)) is ProgramHeaders.Rejected)
        val elf32 = elf(phdr(PT_LOAD, 16384)).also { it[4] = 1 }
        assertTrue(programHeaders(elf32) is ProgramHeaders.Rejected)
        val bigEndian = elf(phdr(PT_LOAD, 16384)).also { it[5] = 2 }
        assertTrue(programHeaders(bigEndian) is ProgramHeaders.Rejected)
    }

    @Test
    fun rejectsTruncatedProgramHeaders() {
        val data = elf(phdr(PT_LOAD, 16384), phdr(PT_LOAD, 4096))
        assertTrue(programHeaders(data.copyOf(data.size - 10)) is ProgramHeaders.Rejected)
    }

    @Test
    fun flagsOnlySegmentsBelow16K() {
        val loads = listOf(
            LoadSegment(0, 4096),
            LoadSegment(1, 16384),
            LoadSegment(2, 65536),
            LoadSegment(3, 8192),
        )
        assertEquals(listOf(0, 3), belowRequiredAlign(loads).map { it.headerIndex })
    }

    @Test
    fun reportsMisalignedLibrariesAndPassesAlignedOnes() {
        val dir = Files.createTempDirectory("native-align").toFile()
        try {
            val bad = File(dir, "libbad.so").apply { writeBytes(elf(phdr(PT_LOAD, 4096))) }
            val good = File(dir, "libgood.so").apply { writeBytes(elf(phdr(PT_LOAD, 16384))) }
            val problems = librariesUnder(listOf(dir)).flatMap(::libraryProblems)
            assertEquals(1, problems.size)
            assertTrue(problems.single().contains("libbad.so"))
            assertTrue(problems.single().contains("p_align=4096"))
            assertEquals(emptyList<String>(), libraryProblems(good))
            assertEquals(listOf(bad, good).sortedBy { it.path }, librariesUnder(listOf(dir)))
        } finally {
            dir.deleteRecursively()
        }
    }

    private companion object {
        const val PT_LOAD = 1
        const val PT_NOTE = 4
    }
}
