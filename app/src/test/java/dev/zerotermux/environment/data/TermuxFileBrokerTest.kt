package dev.zerotermux.environment.data

import dev.zerotermux.environment.TermuxFileAccess
import dev.zerotermux.environment.TermuxFileIntents
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TermuxFileBrokerTest {

    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var env: File
    private lateinit var grants: FakeGrants
    private lateinit var timer: FakeTimer
    private lateinit var broker: TermuxFileBroker

    private val home = "/data/data/com.termux/files/home"
    private val plugin = "dev.zerotermux.api"

    private class FakeGrants(private val root: File) : PluginFileGrants {
        val own = mutableSetOf("dev.zerotermux.api", "dev.zerotermux.boot")
        val granted = mutableListOf<String>()
        val revoked = mutableListOf<String>()

        override fun isOwnPackage(packageName: String): Boolean = packageName in own

        override fun uriFor(file: File): String =
            "content://dev.zerotermux.hostfiles/" + file.relativeTo(root).path

        override fun grant(packageName: String, uri: String, access: TermuxFileAccess) {
            granted += "$packageName $uri $access"
        }

        override fun revoke(packageName: String, uri: String, access: TermuxFileAccess) {
            revoked += "$packageName $uri $access"
        }
    }

    /** Holds scheduled actions until a test fires or cancels them. */
    private class FakeTimer : LeaseTimer {
        val pending = mutableListOf<Pair<() -> Unit, () -> Unit>>()

        override fun schedule(delayMillis: Long, action: () -> Unit): () -> Unit {
            val entry = action to {}
            pending += entry
            return { pending.remove(entry) }
        }

        fun fireAll() {
            pending.toList().forEach { it.first() }
        }
    }

    @Before
    fun setUp() {
        env = File(temp.root, "environments/7").apply { mkdirs() }
        File(env, "files/home").mkdirs()
        File(env, "files/home/shot.jpg").writeText("old")
        File(env, "files/home/dir").mkdirs()
        File(env, "files/usr").mkdirs()
        // The URI is the path below the guest's files directory, as the provider names it.
        grants = FakeGrants(File(env, "files"))
        timer = FakeTimer()
        var token = 0
        broker = TermuxFileBroker(grants, timer, nextToken = { "lease-${++token}" })
    }

    private fun camera(file: String, plugin: String = this.plugin) = listOf(
        "broadcast", "-n", "$plugin/.TermuxApiReceiver",
        "--es", "api_method", "CameraPhoto",
        "--es", "file", file,
    )

    private fun ready(result: TermuxFileBroker.Forwarded): List<String> =
        (result as? TermuxFileBroker.Forwarded.Ready)?.args
            ?: throw AssertionError("expected Ready, got $result")

    private fun refusal(result: TermuxFileBroker.Forwarded): String =
        (result as? TermuxFileBroker.Forwarded.Refused)?.output
            ?: throw AssertionError("expected Refused, got $result")

    @Test
    fun methodsWithoutFileExtrasPassThroughUnchanged() {
        val args = listOf("broadcast", "-n", "$plugin/.TermuxApiReceiver", "--es", "api_method", "Vibrate")
        assertEquals(args, ready(broker.forward(args, env, home)))
        assertTrue(grants.granted.isEmpty())
    }

    @Test
    fun writeIntoTheEnvironmentReplacesThePathWithAGrantedUri() {
        val args = camera("/data/data/com.termux/files/home/new.jpg")
        val rewritten = ready(broker.forward(args, env, home))

        assertEquals("content://dev.zerotermux.hostfiles/home/new.jpg", rewritten[args.indexOf("file") + 1])
        assertEquals(listOf(TermuxFileIntents.LEASE_EXTRA, "lease-1"), rewritten.takeLast(2))
        assertEquals(listOf("dev.zerotermux.api content://dev.zerotermux.hostfiles/home/new.jpg Write"), grants.granted)
        assertEquals(1, broker.liveLeases())
    }

    @Test
    fun readIntoTheEnvironmentGrantsReadOnly() {
        val args = listOf(
            "broadcast", "-n", "$plugin/.TermuxApiReceiver",
            "--es", "api_method", "Share",
            "--es", "file", "$home/shot.jpg",
        )
        ready(broker.forward(args, env, home))
        assertEquals(listOf("dev.zerotermux.api content://dev.zerotermux.hostfiles/home/shot.jpg Read"), grants.granted)
    }

    @Test
    fun theNamedPathRidesAlongWithTheGrantForThePluginToPrint() {
        val args = camera("$home/new.jpg")
        val rewritten = ready(broker.forward(args, env, home))

        // The plugin prints the path the user wrote, so the rewrite keeps it next to the URI.
        val index = rewritten.indexOf(TermuxFileIntents.PATH_EXTRA_PREFIX + "file")
        assertEquals("$home/new.jpg", rewritten[index + 1])
        assertEquals("--es", rewritten[index - 1])
    }

    @Test
    fun aRelativeNameIsPrintedAsTheAbsolutePathInTheCallersDirectory() {
        val args = listOf(
            "broadcast", "-n", "$plugin/.TermuxApiReceiver",
            "--es", "api_method", "Share",
            "--es", "file", "shot.jpg",
        )
        File(env, "files/home/pics").mkdirs()
        File(env, "files/home/pics/shot.jpg").writeText("new")
        val rewritten = ready(broker.forward(args, env, "/data/data/com.termux/files/home/pics"))
        // The file is resolved in that directory too, and the plugin prints the expanded path.
        assertEquals(
            "/data/data/com.termux/files/home/pics/shot.jpg",
            rewritten[rewritten.indexOf(TermuxFileIntents.PATH_EXTRA_PREFIX + "file") + 1],
        )
    }

    @Test
    fun anAbsoluteNameIsPrintedWithDotsFolded() {
        val rewritten = ready(broker.forward(camera("$home/./new.jpg"), env, home))
        assertEquals("/data/data/com.termux/files/home/new.jpg", rewritten[rewritten.indexOf(TermuxFileIntents.PATH_EXTRA_PREFIX + "file") + 1])
    }

    @Test
    fun aRefusedCallGrantsNothing() {
        val output = refusal(broker.forward(camera("$home/missing/new.jpg"), env, home))
        assertTrue(output.startsWith("ERROR: "))
        assertTrue(grants.granted.isEmpty())
    }

    @Test
    fun relativePathResolvesAgainstTheWorkingDirectory() {
        val args = listOf(
            "broadcast", "-n", "$plugin/.TermuxApiReceiver",
            "--es", "api_method", "Share",
            "--es", "file", "shot.jpg",
        )
        ready(broker.forward(args, env, home))
        assertEquals(1, grants.granted.size)
    }

    @Test
    fun grantsGoOnlyToTheTargetPlugin() {
        ready(broker.forward(camera("$home/new.jpg"), env, home))
        assertTrue(grants.granted.all { it.startsWith("dev.zerotermux.api ") })
    }

    @Test
    fun packageTargetIsAcceptedAsWellAsComponent() {
        val args = listOf("broadcast", "-p", plugin, "--es", "api_method", "CameraPhoto", "--es", "file", "$home/a.jpg")
        ready(broker.forward(args, env, home))
        assertEquals(1, grants.granted.size)
    }

    @Test
    fun aPackageThatIsNotOwnIsRefusedWithoutGrants() {
        val output = refusal(broker.forward(camera("$home/new.jpg", "com.example.other"), env, home))
        assertEquals("ERROR: The app \"com.example.other\" is not a plugin of this app.", output)
        assertTrue(grants.granted.isEmpty())
    }

    @Test
    fun missingReadTargetIsReportedAsNotFound() {
        val args = listOf("broadcast", "-n", "$plugin/.X", "--es", "api_method", "Share", "--es", "file", "$home/none.jpg")
        assertEquals(
            "ERROR: The file not found at path \"$home/none.jpg\".",
            refusal(broker.forward(args, env, home)),
        )
        assertTrue(grants.granted.isEmpty())
    }

    @Test
    fun readOfADirectoryIsReportedAsNonRegular() {
        val args = listOf("broadcast", "-n", "$plugin/.X", "--es", "api_method", "Share", "--es", "file", "$home/dir")
        assertEquals(
            "ERROR: Non-regular file found at file path \"$home/dir\".",
            refusal(broker.forward(args, env, home)),
        )
    }

    @Test
    fun writeIntoAMissingDirectoryIsReportedAgainstTheParent() {
        val output = refusal(broker.forward(camera("$home/nodir/new.jpg"), env, home))
        assertEquals("ERROR: The file parent directory not found at path \"$home/nodir\".", output)
    }

    @Test
    fun pathOutsideTheEnvironmentIsRefusedAsNotWritable() {
        val output = refusal(broker.forward(camera("/sdcard/new.jpg"), env, home))
        assertEquals("ERROR: The file at path \"/sdcard/new.jpg\" is not writable. Permission Denied.", output)
    }

    @Test
    fun dotDotOutOfTheEnvironmentIsRefusedAsNotReadable() {
        val args = listOf(
            "broadcast", "-n", "$plugin/.X", "--es", "api_method", "Share",
            "--es", "file", "/data/data/com.termux/files/../secret",
        )
        assertEquals(
            "ERROR: The file at path \"/data/data/com.termux/files/../secret\" is not readable. Permission Denied.",
            refusal(broker.forward(args, env, home)),
        )
    }

    @Test
    fun releaseRevokesTheLeaseGrantsAndNothingElse() {
        val token = ready(broker.forward(camera("$home/new.jpg"), env, home)).last()
        assertEquals("lease-1", token)

        broker.release("lease-1")

        assertEquals(grants.granted, grants.revoked)
        assertEquals(0, broker.liveLeases())
    }

    @Test
    fun aSecondReleaseOfTheSameLeaseDoesNothing() {
        ready(broker.forward(camera("$home/new.jpg"), env, home))
        broker.release("lease-1")
        broker.release("lease-1")
        assertEquals(1, grants.revoked.size)
    }

    @Test
    fun releaseCancelsTheLeaseTimer() {
        ready(broker.forward(camera("$home/new.jpg"), env, home))
        broker.release("lease-1")
        assertTrue(timer.pending.isEmpty())
    }

    @Test
    fun aLeaseThatExpiresIsRevokedOnce() {
        ready(broker.forward(camera("$home/new.jpg"), env, home))
        timer.fireAll()
        assertEquals(grants.granted, grants.revoked)
        assertEquals(0, broker.liveLeases())
    }

    @Test
    fun eachCallGetsItsOwnLease() {
        ready(broker.forward(camera("$home/one.jpg"), env, home))
        ready(broker.forward(camera("$home/two.jpg"), env, home))
        assertEquals(2, broker.liveLeases())
        broker.release("lease-2")
        assertEquals(1, broker.liveLeases())
        assertFalse(grants.revoked.any { it.contains("one.jpg") })
    }

    @Test
    fun refusedCallLeavesNoGrantOrLease() {
        refusal(broker.forward(camera("/sdcard/x.jpg"), env, home))
        assertTrue(grants.granted.isEmpty())
        assertEquals(0, broker.liveLeases())
    }
}
