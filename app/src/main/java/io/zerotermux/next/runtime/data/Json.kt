package io.zerotermux.next.runtime.data

/**
 * A minimal JSON parser for the registry files under upstream/. org.json is part of
 * Android and unavailable to JVM unit tests, so the small amount of JSON this project
 * reads is parsed here instead of adding a dependency.
 */
internal sealed interface JsonValue {
    data class Obj(val fields: Map<String, JsonValue>) : JsonValue {
        operator fun get(key: String): JsonValue? = fields[key]
    }

    data class Arr(val items: List<JsonValue>) : JsonValue
    data class Str(val value: String) : JsonValue
    data class Num(val text: String) : JsonValue
    data class Bool(val value: Boolean) : JsonValue
    data object Null : JsonValue
}

internal class JsonException(message: String) : Exception(message)

internal object Json {

    fun parse(text: String): JsonValue {
        val parser = Parser(text)
        val value = parser.parseValue()
        parser.skipWhitespace()
        if (!parser.atEnd()) parser.fail("trailing characters")
        return value
    }

    private class Parser(private val text: String) {
        private var pos = 0

        fun atEnd() = pos >= text.length

        fun fail(reason: String): Nothing = throw JsonException("$reason at offset $pos")

        fun skipWhitespace() {
            while (pos < text.length && text[pos] in " \t\n\r") pos++
        }

        private fun peek() = if (atEnd()) null else text[pos]

        private fun expect(char: Char) {
            if (peek() != char) fail("expected '$char'")
            pos++
        }

        private fun literal(word: String, value: JsonValue): JsonValue {
            if (!text.startsWith(word, pos)) fail("expected '$word'")
            pos += word.length
            return value
        }

        fun parseValue(): JsonValue {
            skipWhitespace()
            return when (peek()) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> JsonValue.Str(parseString())
                't' -> literal("true", JsonValue.Bool(true))
                'f' -> literal("false", JsonValue.Bool(false))
                'n' -> literal("null", JsonValue.Null)
                '-', '0', '1', '2', '3', '4', '5', '6', '7', '8', '9' -> parseNumber()
                else -> fail("unexpected character")
            }
        }

        private fun parseObject(): JsonValue.Obj {
            expect('{')
            val fields = LinkedHashMap<String, JsonValue>()
            skipWhitespace()
            if (peek() == '}') {
                pos++
                return JsonValue.Obj(fields)
            }
            while (true) {
                skipWhitespace()
                if (peek() != '"') fail("expected object key")
                val key = parseString()
                skipWhitespace()
                expect(':')
                fields[key] = parseValue()
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return JsonValue.Obj(fields)
                    }
                    else -> fail("expected ',' or '}'")
                }
            }
        }

        private fun parseArray(): JsonValue.Arr {
            expect('[')
            val items = mutableListOf<JsonValue>()
            skipWhitespace()
            if (peek() == ']') {
                pos++
                return JsonValue.Arr(items)
            }
            while (true) {
                items += parseValue()
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return JsonValue.Arr(items)
                    }
                    else -> fail("expected ',' or ']'")
                }
            }
        }

        private fun parseString(): String {
            expect('"')
            val out = StringBuilder()
            while (true) {
                if (atEnd()) fail("unterminated string")
                val char = text[pos++]
                when (char) {
                    '"' -> return out.toString()
                    '\\' -> out.append(parseEscape())
                    else -> out.append(char)
                }
            }
        }

        private fun parseEscape(): String {
            if (atEnd()) fail("unterminated escape")
            return when (val char = text[pos++]) {
                '"' -> "\""
                '\\' -> "\\"
                '/' -> "/"
                'b' -> "\b"
                'f' -> "\u000C"
                'n' -> "\n"
                'r' -> "\r"
                't' -> "\t"
                'u' -> parseUnicodeEscape()
                else -> fail("unknown escape '\\$char'")
            }
        }

        private fun parseUnicodeEscape(): String {
            val first = readHex4()
            // A high surrogate followed by a \uXXXX low surrogate forms one code point.
            if (first in 0xD800..0xDBFF && text.startsWith("\\u", pos)) {
                val save = pos
                pos += 2
                val second = readHex4()
                if (second in 0xDC00..0xDFFF) {
                    val codePoint = 0x10000 + ((first - 0xD800) shl 10) + (second - 0xDC00)
                    return String(Character.toChars(codePoint))
                }
                pos = save
            }
            return Char(first).toString()
        }

        private fun readHex4(): Int {
            if (pos + 4 > text.length) fail("short \\u escape")
            val value = text.substring(pos, pos + 4).toIntOrNull(16)
                ?: fail("bad \\u escape")
            pos += 4
            return value
        }

        private fun parseNumber(): JsonValue.Num {
            val start = pos
            if (peek() == '-') pos++
            when {
                peek() == '0' -> pos++
                peek() in '1'..'9' -> while (peek()?.isDigit() == true) pos++
                else -> fail("bad number")
            }
            if (peek() == '.') {
                pos++
                if (peek()?.isDigit() != true) fail("bad fraction")
                while (peek()?.isDigit() == true) pos++
            }
            if (peek() == 'e' || peek() == 'E') {
                pos++
                if (peek() == '+' || peek() == '-') pos++
                if (peek()?.isDigit() != true) fail("bad exponent")
                while (peek()?.isDigit() == true) pos++
            }
            return JsonValue.Num(text.substring(start, pos))
        }
    }
}
