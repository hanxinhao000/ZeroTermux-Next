package dev.zerotermux.terminal.data

import dev.zerotermux.environment.data.TermuxFileBroker
import dev.zerotermux.termux.TermuxPackageMapping
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TermuxAmCommandTest {

    private fun ok(args: List<String>): AmCommand {
        val parsed = parseAmCommand(args)
        assertTrue("expected a command, got $parsed", parsed is AmParse.Ok)
        return (parsed as AmParse.Ok).command
    }

    private fun refused(args: List<String>): String {
        val parsed = parseAmCommand(args)
        assertTrue("expected a refusal, got $parsed", parsed is AmParse.Refused)
        return (parsed as AmParse.Refused).message
    }

    @Test
    fun tokenizerSplitsOnWhitespaceAndKeepsQuotedText() {
        assertEquals(
            listOf("start", "-a", "android.intent.action.VIEW", "-d", "https://example.com"),
            tokenizeAmCommand("start   -a android.intent.action.VIEW -d https://example.com "),
        )
        assertEquals(listOf("a b", "c"), tokenizeAmCommand("\"a b\" c"))
        assertEquals(listOf("a b", "c"), tokenizeAmCommand("'a b' c"))
        assertEquals(listOf("x y"), tokenizeAmCommand("x\\ y"))
    }

    @Test
    fun tokenizerHonorsEscapesInsideDoubleQuotes() {
        assertEquals(listOf("say \"hi\" \\ \$x"), tokenizeAmCommand("\"say \\\"hi\\\" \\\\ \\\$x\""))
        // A backslash before an ordinary character stays, as a shell keeps it inside quotes.
        assertEquals(listOf("a\\b"), tokenizeAmCommand("\"a\\b\""))
    }

    @Test
    fun tokenizerRefusesAnUnterminatedQuote() {
        assertNull(tokenizeAmCommand("start -a \"android.intent"))
        assertNull(tokenizeAmCommand("start 'x"))
    }

    @Test
    fun emptyCommandGetsTheUsage() {
        assertEquals(AM_USAGE, refused(emptyList()))
    }

    @Test
    fun unknownVerbIsRefusedByName() {
        assertEquals("Error: Unknown command: frobnicate", refused(listOf("frobnicate")))
    }

    @Test
    fun startReadsTheIntentOptions() {
        val command = ok(
            listOf(
                "start", "-a", "android.intent.action.VIEW", "-d", "https://example.com",
                "-t", "text/plain", "-c", "android.intent.category.DEFAULT", "-c", "android.intent.category.BROWSABLE",
                "-n", "dev.zerotermux/.MainActivity", "-p", "dev.zerotermux", "-f", "0x10000000",
            ),
        )
        assertEquals(AmVerb.START, command.verb)
        assertEquals("android.intent.action.VIEW", command.action)
        assertEquals("https://example.com", command.data)
        assertEquals("text/plain", command.mimeType)
        assertEquals(listOf("android.intent.category.DEFAULT", "android.intent.category.BROWSABLE"), command.categories)
        assertEquals("dev.zerotermux/.MainActivity", command.component)
        assertEquals("dev.zerotermux", command.packageName)
        assertEquals(0x10000000, command.flags)
    }

    @Test
    fun extrasKeepTheirTypes() {
        val command = ok(
            listOf(
                "broadcast", "--es", "name", "x y", "--ez", "on", "true", "--ei", "count", "-4",
                "--el", "big", "9000000000", "--ef", "ratio", "0.5", "--eu", "uri", "content://a/b",
                "--ecn", "where", "dev.zerotermux/.Receiver",
            ),
        )
        assertEquals(AmVerb.BROADCAST, command.verb)
        assertEquals(
            listOf(
                AmExtra("name", AmExtraType.STRING, "x y"),
                AmExtra("on", AmExtraType.BOOLEAN, "true"),
                AmExtra("count", AmExtraType.INT, "-4"),
                AmExtra("big", AmExtraType.LONG, "9000000000"),
                AmExtra("ratio", AmExtraType.FLOAT, "0.5"),
                AmExtra("uri", AmExtraType.URI, "content://a/b"),
                AmExtra("where", AmExtraType.COMPONENT, "dev.zerotermux/.Receiver"),
            ),
            command.extras,
        )
    }

    @Test
    fun serviceVerbsAreRecognised() {
        assertEquals(AmVerb.START_SERVICE, ok(listOf("startservice", "-n", "a/.B")).verb)
        assertEquals(AmVerb.START_SERVICE, ok(listOf("start-service", "-n", "a/.B")).verb)
        assertEquals(AmVerb.START_FOREGROUND_SERVICE, ok(listOf("start-foreground-service", "-n", "a/.B")).verb)
    }

    @Test
    fun optionWithoutItsValueIsRefused() {
        assertEquals("Error: Option -a requires a value", refused(listOf("start", "-a")))
        assertEquals("Error: Option --es requires a key and a value", refused(listOf("start", "--es", "k")))
    }

    @Test
    fun unknownOptionIsRefusedNotIgnored() {
        assertEquals("Error: Unknown option: --bogus", refused(listOf("start", "--bogus")))
    }

    @Test
    fun userOptionTakesItsValueAndChangesNothing() {
        val command = ok(listOf("start", "--user", "0", "-a", "x"))
        assertEquals("x", command.action)
    }

    @Test
    fun flagsParseDecimalAndHexadecimal() {
        assertEquals(268435456, parseAmFlags("0x10000000"))
        assertEquals(12, parseAmFlags("12"))
        assertEquals(-1, parseAmFlags("-1"))
        assertNull(parseAmFlags("0xZZ"))
        assertNull(parseAmFlags("x"))
    }

    @Test
    fun componentGivenAsTheLastArgumentIsTheComponent() {
        val command = ok(listOf("startservice", "--user", "0", "-a", "x.wake", "dev.zerotermux/dev.zerotermux.app.TermuxService"))
        assertEquals("dev.zerotermux/dev.zerotermux.app.TermuxService", command.component)
        assertEquals("x.wake", command.action)
    }

    @Test
    fun aBareLastArgumentWithoutASlashIsThePackage() {
        val command = ok(listOf("broadcast", "-a", "x.reload", "dev.zerotermux"))
        assertEquals("dev.zerotermux", command.packageName)
        assertNull(command.component)
        assertEquals("x.reload", command.action)
    }

    @Test
    fun aCommandWithoutALastArgumentNamesNoPackageOrComponent() {
        val command = ok(listOf("broadcast", "-a", "x.reload"))
        assertNull(command.packageName)
        assertNull(command.component)
    }

    @Test
    fun aComponentAsTheLastArgumentIsNotAlsoThePackage() {
        val command = ok(listOf("broadcast", "dev.zerotermux/.Receiver"))
        assertEquals("dev.zerotermux/.Receiver", command.component)
        assertNull(command.packageName)
    }

    @Test
    fun aSecondBareLastArgumentIsRefusedNotOverwritingThePackage() {
        assertEquals("Error: Unknown option: other", refused(listOf("start", "-p", "dev.zerotermux", "other")))
    }

    @Test
    fun aDataUriLastArgumentIsStillRefused() {
        assertEquals("Error: Unknown option: https://example.com", refused(listOf("start", "https://example.com")))
    }

    @Test
    fun theOfficialPackageIsMappedBeforeTheCommandIsRead() {
        // The socket maps the arguments before parsing: a trailing com.termux must arrive as the app's own name.
        val run = planAmLine("broadcast -a foo.bar com.termux", TermuxPackageMapping::amArguments) {
            TermuxFileBroker.Forwarded.Ready(it)
        } as AmLinePlan.Run
        assertEquals("dev.zerotermux", run.command.packageName)
        assertEquals("foo.bar", run.command.action)
    }

    @Test
    fun aTrailingOfficialComponentIsMappedBeforeTheCommandIsRead() {
        val run = planAmLine("startservice com.termux.api/.KeepAliveService", TermuxPackageMapping::amArguments) {
            TermuxFileBroker.Forwarded.Ready(it)
        } as AmLinePlan.Run
        assertEquals("dev.zerotermux.api/com.termux.api.KeepAliveService", run.command.component)
        assertNull(run.command.packageName)
    }

    @Test
    fun withoutTheMappingTheOfficialPackageIsReadAsItIs() {
        val run = planAmLine("broadcast -a foo.bar com.termux", { it }) {
            TermuxFileBroker.Forwarded.Ready(it)
        } as AmLinePlan.Run
        assertEquals("com.termux", run.command.packageName)
    }
}
