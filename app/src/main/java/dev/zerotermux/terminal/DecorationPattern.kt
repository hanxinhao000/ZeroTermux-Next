package dev.zerotermux.terminal

import java.util.regex.PatternSyntaxException
import org.connectbot.terminal.TerminalTextMatcher

/**
 * A regular expression for terminal decoration rules, matched in time linear in the text.
 *
 * Rules run while the terminal draws. java.util.regex backtracks (on Android it is ICU's
 * matcher, which copies the input to native code and cannot be interrupted), so a pattern like
 * (a+)+b takes exponential time on one unlucky line and freezes the screen. This engine follows
 * every alternative at once (a Pike VM): a line costs at most its length times the program size,
 * and the program size is capped. For the syntax it accepts it finds the same leftmost match
 * java.util.regex finds:
 *
 * - literals, escaped metacharacters, `\t \n \r \f \a \e`, `\xhh`, `\x{h..}`, `\uhhhh`, `\Q..\E`
 * - `.` (any character but a line terminator), `[..]` and `[^..]` with ranges, `\d \w \s \D \W \S`
 *   (ASCII, as in java.util.regex without flags)
 * - `^ $ \A \z \Z` at the ends of the line, `\b \B`
 * - groups `(..)`, `(?:..)`, `(?<name>..)` and alternation `|`
 * - `* + ? {n} {n,} {n,m}` and their lazy forms
 * - a leading `(?i)` for ASCII case-insensitive matching
 *
 * Backreferences, lookaround, possessive quantifiers, other inline flags, Unicode properties and
 * nested classes are rejected with a [PatternSyntaxException], so a pattern never silently means
 * something else. One instance is used from one thread at a time (the main thread, while drawing).
 */
internal class DecorationPattern private constructor(
    val pattern: String,
    private val ops: IntArray,
    private val args: IntArray,
    private val alts: IntArray,
    private val classes: Array<CharClass>,
    /** For each ASCII character, whether a match can start with it; null when any position can start one. */
    private val startAscii: BooleanArray?,
    /** Classes a match can start with, for characters beyond ASCII. */
    private val startClasses: Array<CharClass>,
) : TerminalTextMatcher {

    private val current = Threads(ops.size)
    private val next = Threads(ops.size)
    private val visited = IntArray(ops.size)
    private var generation = 0

    val programSize: Int get() = ops.size

    override fun find(text: String, from: Int): IntRange? {
        var list = current
        var upcoming = next
        list.size = 0
        var listGeneration = nextGeneration()
        var matchStart = -1
        var matchEnd = -1
        var pos = from
        while (pos <= text.length) {
            if (matchStart < 0) {
                if (list.size == 0) {
                    // Nothing is running: skip straight to the next place a match can start.
                    pos = nextStart(text, pos)
                    if (pos < 0) break
                }
                if (canStartAt(text, pos)) add(list, 0, pos, pos, text, listGeneration)
                if (list.size == 0) {
                    // The start died at once, say on a failed \b: try the next position.
                    pos++
                    listGeneration = nextGeneration()
                    continue
                }
            }
            if (list.size == 0) break
            val nextGeneration = nextGeneration()
            upcoming.size = 0
            val c = if (pos < text.length) text[pos].code else -1
            for (i in 0 until list.size) {
                val pc = list.pcs[i]
                when (ops[pc]) {
                    OP_MATCH -> {
                        // Threads after this one have lower priority: leftmost-first stops them.
                        matchStart = list.starts[i]
                        matchEnd = pos
                        break
                    }
                    OP_CLASS -> if (c >= 0 && classes[args[pc]].matches(c)) {
                        add(upcoming, pc + 1, list.starts[i], pos + 1, text, nextGeneration)
                    }
                    OP_ANY -> if (c >= 0 && !isLineTerminator(c)) {
                        add(upcoming, pc + 1, list.starts[i], pos + 1, text, nextGeneration)
                    }
                }
            }
            val swap = list
            list = upcoming
            upcoming = swap
            listGeneration = nextGeneration
            pos++
        }
        return if (matchStart >= 0) matchStart until matchEnd else null
    }

    private fun nextGeneration(): Int {
        if (generation == Int.MAX_VALUE) {
            visited.fill(0)
            generation = 0
        }
        return ++generation
    }

    /** Follows jumps, splits and assertions from [pc] in priority order, keeping each pc once per step. */
    private fun add(list: Threads, pc: Int, start: Int, pos: Int, text: String, stamp: Int) {
        if (visited[pc] == stamp) return
        visited[pc] = stamp
        when (ops[pc]) {
            OP_JMP -> add(list, args[pc], start, pos, text, stamp)
            OP_SPLIT -> {
                add(list, args[pc], start, pos, text, stamp)
                add(list, alts[pc], start, pos, text, stamp)
            }
            OP_ASSERT -> if (holds(args[pc], text, pos)) add(list, pc + 1, start, pos, text, stamp)
            else -> {
                list.pcs[list.size] = pc
                list.starts[list.size] = start
                list.size++
            }
        }
    }

    private fun nextStart(text: String, pos: Int): Int {
        if (startAscii == null) return pos
        for (i in pos until text.length) if (canStart(text[i].code)) return i
        return -1
    }

    private fun canStartAt(text: String, pos: Int): Boolean = startAscii == null || (pos < text.length && canStart(text[pos].code))

    private fun canStart(c: Int): Boolean {
        val ascii = checkNotNull(startAscii)
        return if (c < 128) ascii[c] else startClasses.any { it.matches(c) }
    }

    private class Threads(capacity: Int) {
        val pcs = IntArray(capacity)
        val starts = IntArray(capacity)
        var size = 0
    }

    companion object {
        /** Characters of a pattern at most. */
        const val MAX_PATTERN_LENGTH = 256

        /** Instructions of a compiled pattern at most: a line costs at most its length times this. */
        const val MAX_PROGRAM_SIZE = 256

        /** The largest count in a counted repetition such as {n,m}. */
        const val MAX_REPEAT = 100

        /** @throws PatternSyntaxException for a pattern outside the supported syntax or the limits */
        fun compile(pattern: String): DecorationPattern {
            if (pattern.length > MAX_PATTERN_LENGTH) {
                throw PatternSyntaxException("longer than $MAX_PATTERN_LENGTH characters", pattern, MAX_PATTERN_LENGTH)
            }
            if (pattern.isEmpty()) throw PatternSyntaxException("empty pattern", pattern, 0)
            val parser = Parser(pattern)
            val tree = parser.parse()
            val program = Compiler(pattern)
            program.emit(tree)
            program.op(OP_MATCH)
            val classes = program.classes.toTypedArray()
            val ops = program.ops.toIntArray()
            val args = program.args.toIntArray()
            val alts = program.alts.toIntArray()
            val (ascii, others) = startSet(ops, args, alts, classes)
            return DecorationPattern(pattern, ops, args, alts, classes, ascii, others)
        }

        /** Which characters a match can begin with, or null when a match may start anywhere (or be empty). */
        private fun startSet(ops: IntArray, args: IntArray, alts: IntArray, classes: Array<CharClass>): Pair<BooleanArray?, Array<CharClass>> {
            val seen = BooleanArray(ops.size)
            val found = ArrayList<CharClass>()
            val stack = ArrayDeque<Int>().apply { add(0) }
            while (stack.isNotEmpty()) {
                val pc = stack.removeLast()
                if (seen[pc]) continue
                seen[pc] = true
                when (ops[pc]) {
                    OP_JMP -> stack.add(args[pc])
                    OP_SPLIT -> {
                        stack.add(args[pc])
                        stack.add(alts[pc])
                    }
                    // An assertion consumes nothing; the characters after it still start the match.
                    OP_ASSERT -> stack.add(pc + 1)
                    OP_CLASS -> found += classes[args[pc]]
                    else -> return null to emptyArray()
                }
            }
            val ascii = BooleanArray(128) { c -> found.any { it.matches(c) } }
            return ascii to found.toTypedArray()
        }

        private fun isWord(c: Int): Boolean = c in 'a'.code..'z'.code || c in 'A'.code..'Z'.code || c in '0'.code..'9'.code || c == '_'.code

        private fun isLineTerminator(c: Int): Boolean = c == 0x0A || c == 0x0D || c == 0x85 || c == 0x2028 || c == 0x2029

        private fun holds(kind: Int, text: String, pos: Int): Boolean = when (kind) {
            ASSERT_START -> pos == 0
            ASSERT_END -> pos == text.length
            else -> {
                val before = pos > 0 && isWord(text[pos - 1].code)
                val after = pos < text.length && isWord(text[pos].code)
                (before != after) == (kind == ASSERT_WORD)
            }
        }
    }
}

private const val OP_CLASS = 0
private const val OP_ANY = 1
private const val OP_SPLIT = 2
private const val OP_JMP = 3
private const val OP_ASSERT = 4
private const val OP_MATCH = 5

private const val ASSERT_START = 0
private const val ASSERT_END = 1
private const val ASSERT_WORD = 2
private const val ASSERT_NOT_WORD = 3

/** A set of UTF-16 code units as sorted, merged ranges. */
internal class CharClass(ranges: List<IntRange>, private val negated: Boolean, private val ignoreCase: Boolean) {
    private val lows: IntArray
    private val highs: IntArray
    private val ascii: BooleanArray

    init {
        val merged = merge(ranges)
        lows = IntArray(merged.size) { merged[it].first }
        highs = IntArray(merged.size) { merged[it].last }
        ascii = BooleanArray(128) { compute(it) }
    }

    fun matches(c: Int): Boolean = if (c < 128) ascii[c] else compute(c)

    private fun contains(c: Int): Boolean {
        var lo = 0
        var hi = lows.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            when {
                c < lows[mid] -> hi = mid - 1
                c > highs[mid] -> lo = mid + 1
                else -> return true
            }
        }
        return false
    }

    private fun compute(c: Int): Boolean {
        val folded = when {
            !ignoreCase -> false
            c in 'a'.code..'z'.code -> contains(c - 32)
            c in 'A'.code..'Z'.code -> contains(c + 32)
            else -> false
        }
        return (contains(c) || folded) != negated
    }

    companion object {
        fun merge(ranges: List<IntRange>): List<IntRange> {
            val sorted = ranges.filter { !it.isEmpty() }.sortedBy { it.first }
            val out = ArrayList<IntRange>()
            for (range in sorted) {
                val last = out.lastOrNull()
                if (last != null && range.first <= last.last + 1) {
                    out[out.size - 1] = last.first..maxOf(last.last, range.last)
                } else {
                    out += range
                }
            }
            return out
        }

        fun complement(ranges: List<IntRange>): List<IntRange> {
            val out = ArrayList<IntRange>()
            var next = 0
            for (range in merge(ranges)) {
                if (range.first > next) out += next until range.first
                next = range.last + 1
            }
            if (next <= 0xFFFF) out += next..0xFFFF
            return out
        }

        val DIGIT = listOf('0'.code..'9'.code)
        val WORD = listOf('a'.code..'z'.code, 'A'.code..'Z'.code, '0'.code..'9'.code, '_'.code..'_'.code)
        val SPACE = listOf(' '.code..' '.code, 0x09..0x0D)
    }
}

private sealed class Node {
    class Chars(val ranges: List<IntRange>, val negated: Boolean) : Node()
    object Any : Node()
    class Assert(val kind: Int) : Node()
    class Concat(val items: List<Node>) : Node()
    class Alternation(val items: List<Node>) : Node()
    class Repeat(val item: Node, val min: Int, val max: Int, val greedy: Boolean) : Node()
}

private class Parser(private val pattern: String) {
    private var i = 0

    private fun fail(description: String, at: Int = i): Nothing = throw PatternSyntaxException(description, pattern, at)

    fun parse(): Node {
        // The flag is read by the compiler; here it only has to be skipped.
        if (pattern.startsWith("(?i)")) i = 4
        val tree = alternation()
        if (i < pattern.length) fail("unmatched closing ')'")
        return tree
    }

    private fun alternation(): Node {
        val items = arrayListOf(concat())
        while (i < pattern.length && pattern[i] == '|') {
            i++
            items += concat()
        }
        return if (items.size == 1) items[0] else Node.Alternation(items)
    }

    private fun concat(): Node {
        val items = ArrayList<Node>()
        while (i < pattern.length && pattern[i] != '|' && pattern[i] != ')') {
            if (pattern.startsWith("\\Q", i)) {
                quoted(items)
                continue
            }
            items += repeat(atom())
        }
        return if (items.size == 1) items[0] else Node.Concat(items)
    }

    private fun quoted(items: MutableList<Node>) {
        i += 2
        val end = pattern.indexOf("\\E", i).let { if (it < 0) pattern.length else it }
        for (index in i until end) items += literal(pattern[index].code)
        i = if (end == pattern.length) end else end + 2
    }

    private fun repeat(item: Node): Node {
        if (i >= pattern.length) return item
        val start = i
        val (min, max) = when (pattern[i]) {
            '*' -> { i++; 0 to -1 }
            '+' -> { i++; 1 to -1 }
            '?' -> { i++; 0 to 1 }
            '{' -> counted()
            else -> return item
        }
        if (item is Node.Assert) fail("a quantifier cannot follow an anchor or word boundary", start)
        var greedy = true
        if (i < pattern.length && pattern[i] == '?') {
            greedy = false
            i++
        } else if (i < pattern.length && pattern[i] == '+') {
            fail("possessive quantifiers are not supported")
        }
        if (i < pattern.length && pattern[i] in "*+?{") fail("a quantifier cannot follow another quantifier")
        return Node.Repeat(item, min, max, greedy)
    }

    private fun counted(): Pair<Int, Int> {
        val open = i
        i++
        val min = number() ?: fail("illegal repetition", open)
        var max = min
        if (i < pattern.length && pattern[i] == ',') {
            i++
            max = number() ?: -1
        }
        if (i >= pattern.length || pattern[i] != '}') fail("illegal repetition", open)
        i++
        if (min > DecorationPattern.MAX_REPEAT || max > DecorationPattern.MAX_REPEAT) {
            fail("repetition counts are at most ${DecorationPattern.MAX_REPEAT}", open)
        }
        if (max in 0 until min) fail("illegal repetition range", open)
        return min to max
    }

    private fun number(): Int? {
        val start = i
        while (i < pattern.length && pattern[i].isAsciiDigit()) i++
        if (i == start || i - start > 4) return null
        return pattern.substring(start, i).toInt()
    }

    private fun atom(): Node {
        val c = pattern[i]
        return when (c) {
            '(' -> group()
            '[' -> charClass()
            '.' -> { i++; Node.Any }
            '^' -> { i++; Node.Assert(ASSERT_START) }
            '$' -> { i++; Node.Assert(ASSERT_END) }
            '\\' -> escape()
            '*', '+', '?', '{' -> fail("dangling meta character '$c'")
            else -> { i++; literal(c.code) }
        }
    }

    private fun group(): Node {
        val open = i
        i++
        if (pattern.startsWith("?:", i)) {
            i += 2
        } else if (pattern.startsWith("?<", i) && i + 2 < pattern.length && pattern[i + 2].isAsciiLetter()) {
            val close = pattern.indexOf('>', i)
            if (close < 0 || !pattern.substring(i + 2, close).all { it.isAsciiLetter() || it.isAsciiDigit() }) {
                fail("bad group name", open)
            }
            i = close + 1
        } else if (i < pattern.length && pattern[i] == '?') {
            fail("only (?:..), (?<name>..) and a leading (?i) are supported", open)
        }
        val inner = alternation()
        if (i >= pattern.length || pattern[i] != ')') fail("unclosed group", open)
        i++
        return inner
    }

    private fun escape(): Node {
        val start = i
        i++
        if (i >= pattern.length) fail("unexpected end after '\\'", start)
        val c = pattern[i]
        i++
        return when (c) {
            'd' -> Node.Chars(CharClass.DIGIT, false)
            'D' -> Node.Chars(CharClass.DIGIT, true)
            'w' -> Node.Chars(CharClass.WORD, false)
            'W' -> Node.Chars(CharClass.WORD, true)
            's' -> Node.Chars(CharClass.SPACE, false)
            'S' -> Node.Chars(CharClass.SPACE, true)
            'b' -> Node.Assert(ASSERT_WORD)
            'B' -> Node.Assert(ASSERT_NOT_WORD)
            'A' -> Node.Assert(ASSERT_START)
            'z', 'Z' -> Node.Assert(ASSERT_END)
            else -> {
                i--
                literal(escapedChar(start))
            }
        }
    }

    /** One escaped character at [i] (just after the backslash); [start] is the backslash, for errors. */
    private fun escapedChar(start: Int): Int {
        val c = pattern[i]
        i++
        return when (c) {
            't' -> 0x09
            'n' -> 0x0A
            'r' -> 0x0D
            'f' -> 0x0C
            'a' -> 0x07
            'e' -> 0x1B
            'x' -> hex(start)
            'u' -> fixedHex(4, start)
            in '1'..'9', 'k' -> fail("backreferences are not supported", start)
            else -> if (c.isAsciiLetter() || c.isAsciiDigit()) fail("unsupported escape \\$c", start) else c.code
        }
    }

    private fun hex(start: Int): Int {
        if (i < pattern.length && pattern[i] == '{') {
            val close = pattern.indexOf('}', i)
            if (close < 0 || close == i + 1 || close - i > 5) fail("bad \\x{..} escape", start)
            val value = pattern.substring(i + 1, close).toIntOrNull(16) ?: fail("bad \\x{..} escape", start)
            if (value > 0xFFFF) fail("characters beyond U+FFFF are not supported", start)
            i = close + 1
            return value
        }
        return fixedHex(2, start)
    }

    private fun fixedHex(digits: Int, start: Int): Int {
        if (i + digits > pattern.length) fail("bad hexadecimal escape", start)
        val value = pattern.substring(i, i + digits).toIntOrNull(16) ?: fail("bad hexadecimal escape", start)
        i += digits
        return value
    }

    private fun literal(c: Int): Node = Node.Chars(listOf(c..c), false)

    private fun charClass(): Node {
        val open = i
        i++
        var negated = false
        if (i < pattern.length && pattern[i] == '^') {
            negated = true
            i++
        }
        val ranges = ArrayList<IntRange>()
        var first = true
        while (true) {
            if (i >= pattern.length) fail("unclosed character class", open)
            val c = pattern[i]
            if (c == ']' && !first) {
                i++
                break
            }
            if (c == ']') fail("empty character class", open)
            if (c == '[') fail("nested character classes are not supported")
            if (pattern.startsWith("&&", i)) fail("class intersections are not supported")
            first = false
            val low = classMember(ranges) ?: continue
            if (i + 1 < pattern.length && pattern[i] == '-' && pattern[i + 1] != ']') {
                i++
                val high = classMember(ranges) ?: fail("a range cannot end in a class shorthand")
                if (high < low) fail("illegal character range")
                ranges += low..high
            } else {
                ranges += low..low
            }
        }
        return Node.Chars(ranges, negated)
    }

    /** One class member: a character, or null after adding a shorthand such as \d to [ranges]. */
    private fun classMember(ranges: MutableList<IntRange>): Int? {
        val c = pattern[i]
        if (c != '\\') {
            i++
            return c.code
        }
        val start = i
        i++
        if (i >= pattern.length) fail("unexpected end after '\\'", start)
        val shorthand = when (pattern[i]) {
            'd' -> CharClass.DIGIT
            'D' -> CharClass.complement(CharClass.DIGIT)
            'w' -> CharClass.WORD
            'W' -> CharClass.complement(CharClass.WORD)
            's' -> CharClass.SPACE
            'S' -> CharClass.complement(CharClass.SPACE)
            else -> null
        }
        if (shorthand != null) {
            i++
            ranges += shorthand
            return null
        }
        return escapedChar(start)
    }
}

private fun Char.isAsciiLetter() = this in 'a'..'z' || this in 'A'..'Z'

private fun Char.isAsciiDigit() = this in '0'..'9'

/** Thompson construction into a flat program; SPLIT prefers its first branch. */
private class Compiler(private val pattern: String) {
    val ops = ArrayList<Int>()
    val args = ArrayList<Int>()
    val alts = ArrayList<Int>()
    val classes = ArrayList<CharClass>()
    private var ignoreCase = false

    fun op(code: Int, arg: Int = 0, alt: Int = 0): Int {
        if (ops.size >= DecorationPattern.MAX_PROGRAM_SIZE) {
            throw PatternSyntaxException("compiles to more than ${DecorationPattern.MAX_PROGRAM_SIZE} instructions", pattern, -1)
        }
        ops += code
        args += arg
        alts += alt
        return ops.size - 1
    }

    fun emit(tree: Node) {
        ignoreCase = pattern.startsWith("(?i)")
        node(tree)
    }

    private fun node(node: Node) {
        when (node) {
            is Node.Chars -> {
                classes += CharClass(node.ranges, node.negated, ignoreCase)
                op(OP_CLASS, classes.size - 1)
            }
            Node.Any -> op(OP_ANY)
            is Node.Assert -> op(OP_ASSERT, node.kind)
            is Node.Concat -> node.items.forEach(::node)
            is Node.Alternation -> alternation(node.items)
            is Node.Repeat -> repeat(node)
        }
    }

    private fun alternation(items: List<Node>) {
        val jumps = ArrayList<Int>()
        for (index in items.indices) {
            if (index < items.size - 1) {
                val split = op(OP_SPLIT)
                args[split] = ops.size
                node(items[index])
                jumps += op(OP_JMP)
                alts[split] = ops.size
            } else {
                node(items[index])
            }
        }
        for (jump in jumps) args[jump] = ops.size
    }

    private fun repeat(node: Node.Repeat) {
        val required = if (node.max < 0 && node.min > 0) node.min - 1 else node.min
        repeat(required) { node(node.item) }
        when {
            node.max < 0 && node.min > 0 -> {
                // e+ : the last required copy loops back on itself.
                val body = ops.size
                node(node.item)
                val split = op(OP_SPLIT)
                if (node.greedy) {
                    args[split] = body
                    alts[split] = ops.size
                } else {
                    args[split] = ops.size
                    alts[split] = body
                }
            }
            node.max < 0 -> {
                // e* : split, body, jump back.
                val split = op(OP_SPLIT)
                node(node.item)
                op(OP_JMP, split)
                if (node.greedy) {
                    args[split] = split + 1
                    alts[split] = ops.size
                } else {
                    args[split] = ops.size
                    alts[split] = split + 1
                }
            }
            else -> {
                // Up to max - min optional copies, each skippable to the end: (e(e)?)?.
                val splits = ArrayList<Int>()
                repeat(node.max - node.min) {
                    splits += op(OP_SPLIT)
                    node(node.item)
                }
                for (split in splits) {
                    if (node.greedy) {
                        args[split] = split + 1
                        alts[split] = ops.size
                    } else {
                        args[split] = ops.size
                        alts[split] = split + 1
                    }
                }
            }
        }
    }
}
