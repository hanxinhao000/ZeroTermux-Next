package dev.zerotermux.plugins.data.rpc

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RpcCodecTest {
    private fun message(line: String) = (RpcCodec.decode(line) as RpcDecoded.Message).message
    private fun invalid(line: String) = RpcCodec.decode(line) as RpcDecoded.Invalid

    @Test
    fun `requests are written with the envelope members in fixed order`() {
        val line = RpcCodec.encode(RpcMessage.Request(7L, "action/run", JSONObject().put("k", 1)))
        assertEquals("""{"jsonrpc":"2.0","id":7,"method":"action/run","params":{"k":1}}""", line)
        assertEquals(
            """{"jsonrpc":"2.0","method":"exit","params":{}}""",
            RpcCodec.encode(RpcMessage.Notification("exit", JSONObject())),
        )
        assertEquals(
            """{"jsonrpc":"2.0","id":"a","result":null}""",
            RpcCodec.encode(RpcMessage.Success("a", null)),
        )
    }

    @Test
    fun `decodes the four message kinds`() {
        assertTrue(message("""{"jsonrpc":"2.0","id":1,"method":"m"}""") is RpcMessage.Request)
        assertTrue(message("""{"jsonrpc":"2.0","method":"m","params":{}}""") is RpcMessage.Notification)
        assertEquals(RpcMessage.Success(2L, "x"), message("""{"jsonrpc":"2.0","id":2,"result":"x"}"""))
        val failure = message("""{"jsonrpc":"2.0","id":3,"error":{"code":-32050,"message":"no"}}""") as RpcMessage.Failure
        assertEquals(-32050, failure.error.code)
    }

    @Test
    fun `batches garbage and wrong versions are rejected with the right code`() {
        assertEquals(RpcCodes.INVALID_REQUEST, invalid("[]").code)
        assertEquals(RpcCodes.PARSE_ERROR, invalid("not json").code)
        assertEquals(RpcCodes.INVALID_REQUEST, invalid("""{"id":1,"method":"m"}""").code)
        assertEquals(RpcCodes.INVALID_REQUEST, invalid("""{"jsonrpc":"2.0","id":1.5,"method":"m"}""").code)
        assertEquals(RpcCodes.INVALID_REQUEST, invalid("""{"jsonrpc":"2.0","id":null,"method":"m"}""").code)
        val badParams = invalid("""{"jsonrpc":"2.0","id":4,"method":"m","params":[1]}""")
        assertEquals(RpcCodes.INVALID_PARAMS, badParams.code)
        assertEquals(4L, badParams.id)
    }

    @Test
    fun `nesting past the limit is a parse error not a crash`() {
        val deep = "[".repeat(200) + "]".repeat(200)
        assertEquals(RpcCodes.PARSE_ERROR, invalid(deep).code)
    }
}
