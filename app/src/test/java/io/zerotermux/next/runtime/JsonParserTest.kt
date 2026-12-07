package io.zerotermux.next.runtime

import io.zerotermux.next.runtime.data.Json
import io.zerotermux.next.runtime.data.JsonException
import io.zerotermux.next.runtime.data.JsonValue
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class JsonParserTest {

    @Test
    fun parsesNestedStructures() {
        val value = Json.parse(
            """{"a": [1, -2.5, true, false, null, "x"], "b": {"c": "d"}}"""
        )

        val obj = value as JsonValue.Obj
        val arr = obj["a"] as JsonValue.Arr
        assertEquals(6, arr.items.size)
        assertEquals(JsonValue.Num("1"), arr.items[0])
        assertEquals(JsonValue.Num("-2.5"), arr.items[1])
        assertEquals(JsonValue.Bool(true), arr.items[2])
        assertEquals(JsonValue.Bool(false), arr.items[3])
        assertEquals(JsonValue.Null, arr.items[4])
        assertEquals(JsonValue.Str("x"), arr.items[5])
        assertEquals(JsonValue.Str("d"), (obj["b"] as JsonValue.Obj)["c"])
    }

    @Test
    fun parsesStringEscapes() {
        val value = Json.parse(""""a\"b\\c\ndA😀"""") as JsonValue.Str

        assertEquals("a\"b\\c\ndA\uD83D\uDE00", value.value)
    }

    @Test
    fun parsesWhitespaceAndNumbers() {
        assertEquals(JsonValue.Num("1"), Json.parse("  1 \n"))
        assertEquals(JsonValue.Num("0"), Json.parse("0"))
        assertEquals(JsonValue.Num("-0.5e+10"), Json.parse("-0.5e+10"))
    }

    @Test
    fun rejectsMalformedInput() {
        listOf("", "{", "[1,", "\"abc", "tru", "{\"a\":}", "01", "1.", "1e", "{} x").forEach { text ->
            try {
                Json.parse(text)
                fail("expected JsonException for $text")
            } catch (e: JsonException) {
                // expected
            }
        }
    }
}
