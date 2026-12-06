package io.zerotermux.next.ai

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadOnlyCommandsTest {

    @Test
    fun plainReadOnlyCommandsRunWithoutConfirmation() {
        val allowed = listOf(
            "ls -la",
            "df -h /",
            "git status",
            "git log --oneline",
            "git diff",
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
    fun gitOutputOptionIsNotReadOnly() {
        assertFalse(isReadOnlyCommand("git log --output=changes.txt"))
        assertFalse(isReadOnlyCommand("git diff --output changes.txt"))
        assertFalse(isReadOnlyCommand("git show --output=show.txt"))
        assertTrue(isReadOnlyCommand("git show HEAD~1"))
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
