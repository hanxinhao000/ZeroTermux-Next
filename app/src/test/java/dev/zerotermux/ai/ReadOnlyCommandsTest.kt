package dev.zerotermux.ai

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadOnlyCommandsTest {

    @Test
    fun plainReadOnlyCommandsRunWithoutConfirmation() {
        val allowed = listOf(
            "ls -la",
            "df -h /",
            "ps aux",
            "ps ax",
            "ps -ef",
            "ps --no-headers aux",
            "ps --version",
            "command -v git",
            "git --version",
            "node --version",
            "python3 --help",
            "free -h",
            "cat README.md",
            "find . -name app",
            "du -h -d 1 .",
            "date",
            "hostname",
            "tail -n 5 app.log",
            "grep token README.md",
            "ls",
            "pwd",
        )
        allowed.forEach { assertTrue("$it should be read-only", isReadOnlyCommand(it)) }
    }

    @Test
    fun invisibleAndFormatCharactersAreNotReadOnly() {
        // Characters a person cannot see cannot be judged read-only: they can hide a change
        // inside what looks like a plain command. Zero-width space, bidi isolate, C1 NEL,
        // paragraph separator, private use and an unassigned code point.
        val commands = listOf(
            "ls -la\u200B",
            "echo done\u202E",
            "cat README.md\u2066",
            "echo ok\u0085",
            "tail -n 5 app.log\u2029",
            "echo a\uE000",
            "echo a\u0378",
        )
        commands.forEach { assertFalse("$it should not be read-only", isReadOnlyCommand(it)) }
        // Text a person can read, in any script, still is read-only.
        assertTrue(isReadOnlyCommand("echo 你好"))
        assertTrue(isReadOnlyCommand("echo \uD83D\uDE04"))
    }

    @Test
    fun versionAndHelpQueriesNeedAKnownTool() {
        assertFalse(isReadOnlyCommand("go --version"))
        assertFalse(isReadOnlyCommand("htop --version"))
        assertFalse(isReadOnlyCommand("/usr/bin/git --version"))
        assertFalse(isReadOnlyCommand("./tools/check --help"))
        assertFalse(isReadOnlyCommand("git --version --help"))
        assertFalse(isReadOnlyCommand("python -V"))
    }

    @Test
    fun dateAndHostnameTakeNoArguments() {
        assertFalse(isReadOnlyCommand("date -s 010100002026"))
        assertFalse(isReadOnlyCommand("date 010100002026"))
        assertFalse(isReadOnlyCommand("hostname myhost"))
    }

    @Test
    fun fileCompileFlagIsNotReadOnly() {
        assertFalse(isReadOnlyCommand("file -C"))
        assertFalse(isReadOnlyCommand("file -bC -m magic.mgc"))
        assertFalse(isReadOnlyCommand("file --compile -m magic.mgc"))
        assertTrue(isReadOnlyCommand("file README.md"))
    }

    @Test
    fun gitCommandsAreNeverReadOnly() {
        // Git runs repository-configured hooks, filters and pagers even for status/log/diff/show,
        // and the check cannot see a repository's config, so every subcommand asks first. Only the
        // known-tool --version/--help query above still passes.
        val commands = listOf(
            "git status",
            "git log --oneline",
            "git diff",
            "git show HEAD~1",
            "git log --output=changes.txt",
            "git diff --output changes.txt",
            "git diff --ext-diff",
        )
        commands.forEach { assertFalse("$it should need confirmation", isReadOnlyCommand(it)) }
    }

    @Test
    fun psOnlyRunsItsWhitelistedArguments() {
        listOf("ps e", "ps -eo pid,comm", "ps auxww", "ps -u root", "ps --sort=-pcpu", "ps -C bash")
            .forEach { assertFalse("$it should need confirmation", isReadOnlyCommand(it)) }
    }

    @Test
    fun controlCharactersHistoryAndEscapesAreNotReadOnly() {
        val commands = listOf(
            "ls\r",          // CR submits the line early
            "cat a\nb",      // LF chains a second command
            "ls\t-la",       // TAB is still a control character
            "echo ok" + Char(7),   // BEL and every other C0 control
            "ls" + Char(0x7F),     // DEL
            "!!",            // history expansion replays an earlier command
            "cat .e\\nv",    // the shell unescapes this to .env
        )
        commands.forEach { assertFalse("$it should need confirmation", isReadOnlyCommand(it)) }
    }

    @Test
    fun findActionsThatWriteOrRunAreNotReadOnly() {
        assertFalse(isReadOnlyCommand("find . -type f -delete"))
        assertFalse(isReadOnlyCommand("find . -fprint0 out.txt"))
        assertFalse(isReadOnlyCommand("find . -exec rm {} +"))
    }

    @Test
    fun tailFollowIsNotReadOnly() {
        assertFalse(isReadOnlyCommand("tail -f app.log"))
        assertFalse(isReadOnlyCommand("tail -F app.log"))
        assertFalse(isReadOnlyCommand("tail --follow=name app.log"))
        assertFalse(isReadOnlyCommand("tail -fn5 app.log"))
    }

    @Test
    fun environmentReadsAreNotReadOnly() {
        assertFalse(isReadOnlyCommand("printenv"))
        assertFalse(isReadOnlyCommand("printenv PATH"))
    }

    @Test
    fun sensitiveNamesAreNotReadOnly() {
        val commands = listOf(
            "cat .ssh/config",
            "cat .gnupg/secring.gpg",
            "cat .env",
            "cat .env.local",
            "cat .netrc",
            "cat .npmrc",
            "cat .pypirc",
            "cat .git-credentials",
            "cat .aws/credentials",
            "cat .kube/config",
            "ls .docker",
            "cat /etc/shadow",
            "cat id_rsa",
            "cat id_ed25519",
            "cat server.pem",
            "cat private.key",
            "cat cert.p12",
            "cat cert.pfx",
        )
        commands.forEach { assertFalse("$it should need confirmation", isReadOnlyCommand(it)) }
    }

    @Test
    fun absoluteHomeAndParentPathsAreNotReadOnly() {
        assertFalse(isReadOnlyCommand("cat /etc/passwd"))
        assertFalse(isReadOnlyCommand("ls /var/log"))
        assertFalse(isReadOnlyCommand("cat ~/notes.txt"))
        assertFalse(isReadOnlyCommand("cat ../secret.txt"))
        assertFalse(isReadOnlyCommand("head sub/../../etc/passwd"))
        assertTrue(isReadOnlyCommand("cat ./notes.txt"))
        assertTrue(isReadOnlyCommand("cat dir/file.txt"))
    }

    @Test
    fun recursiveReadsAreNotReadOnly() {
        assertFalse(isReadOnlyCommand("grep -r token ."))
        assertFalse(isReadOnlyCommand("grep -R token ."))
        assertFalse(isReadOnlyCommand("grep -rn token ."))
        assertFalse(isReadOnlyCommand("grep --recursive token ."))
        assertFalse(isReadOnlyCommand("grep --directories=recurse token ."))
        assertFalse(isReadOnlyCommand("grep --directories recurse token ."))
        assertFalse(isReadOnlyCommand("grep -d recurse token ."))
        assertFalse(isReadOnlyCommand("ls -R"))
        assertFalse(isReadOnlyCommand("ls -laR"))
        assertTrue(isReadOnlyCommand("ls -r"))
        assertTrue(isReadOnlyCommand("ls -la"))
    }

    @Test
    fun wildcardsAreNotReadOnly() {
        assertFalse(isReadOnlyCommand("cat .*"))
        assertFalse(isReadOnlyCommand("head .e*"))
        assertFalse(isReadOnlyCommand("cat *.txt"))
        assertFalse(isReadOnlyCommand("cat file?.log"))
        assertFalse(isReadOnlyCommand("find . -name '*.log'"))
    }

    @Test
    fun writesAndUnknownCommandsStillNeedConfirmation() {
        assertFalse(isReadOnlyCommand(""))
        assertFalse(isReadOnlyCommand("cat a > b"))
        assertFalse(isReadOnlyCommand("ls | grep x"))
        assertFalse(isReadOnlyCommand("sudo ls"))
        assertFalse(isReadOnlyCommand("rm -rf build"))
        assertFalse(isReadOnlyCommand("FOO=bar ls"))
        assertFalse(isReadOnlyCommand("./script.sh"))
    }
}
