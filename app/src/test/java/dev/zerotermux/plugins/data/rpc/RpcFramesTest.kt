package dev.zerotermux.plugins.data.rpc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RpcFramesTest {
    private val lines = mutableListOf<String>()
    private val violations = mutableListOf<RpcViolationKind>()

    private fun reader(max: Int = 64) = RpcLineReader(max, { lines += it }, { violations += it })

    private fun RpcLineReader.feed(text: String) = text.toByteArray().let { accept(it, 0, it.size) }

    @Test
    fun `lines split across chunks and carriage returns are removed`() {
        val r = reader()
        r.feed("{\"a\":1}\r\n{\"b\"")
        r.feed(":2}\n\n")
        assertEquals(listOf("{\"a\":1}", "{\"b\":2}"), lines)
        assertTrue(violations.isEmpty())
    }

    @Test
    fun `an overlong line is dropped up to its newline and later lines survive`() {
        val r = reader(max = 8)
        r.feed("x".repeat(40))
        r.feed("yyyy\nok\n")
        assertEquals(listOf("ok"), lines)
        assertEquals(listOf(RpcViolationKind.TooLong), violations)
    }

    @Test
    fun `a line of exactly the limit is accepted`() {
        val r = reader(max = 8)
        r.feed("12345678\r\n")
        assertEquals(listOf("12345678"), lines)
    }

    @Test
    fun `invalid utf-8 is a violation`() {
        val r = reader()
        val bad = byteArrayOf('{'.code.toByte(), 0xC3.toByte(), 0x28, '}'.code.toByte(), '\n'.code.toByte())
        r.accept(bad, 0, bad.size)
        assertTrue(lines.isEmpty())
        assertEquals(listOf(RpcViolationKind.InvalidUtf8), violations)
    }

    @Test
    fun `an unterminated last line is delivered at the end of the stream`() {
        val r = reader()
        r.feed("{\"z\":0}")
        r.finish()
        assertEquals(listOf("{\"z\":0}"), lines)
    }
}
