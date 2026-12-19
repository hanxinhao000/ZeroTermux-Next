package dev.zerotermux.plugins.host.data

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import dev.zerotermux.plugins.host.HostCalls
import dev.zerotermux.plugins.host.HostCallException
import dev.zerotermux.plugins.host.HostCapability
import dev.zerotermux.plugins.host.PickedFile
import dev.zerotermux.plugins.host.PluginHostChannelConfig
import dev.zerotermux.plugins.host.PluginHostUi
import dev.zerotermux.plugins.host.PluginCallForwarder
import dev.zerotermux.plugins.host.PluginSecretProvider
import dev.zerotermux.plugins.host.HostClipboard
import dev.zerotermux.plugins.host.HostNotificationsOffException
import dev.zerotermux.plugins.host.HostNotifier
import dev.zerotermux.plugins.host.HostVibrator

/**
 * Per-capability dispatch tests: [PluginHostCalls.handle] against fake backends.
 * Each capability's success and refusal paths are covered; the channel-level
 * concerns (framing, gating over the wire, cleanup) live in PluginHostChannelTest.
 */
class PluginHostCallsTest {

    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var dataDir: File

    @Before
    fun setUp() {
        dataDir = folder.newFolder("plugin-data")
    }

    // -- fakes ---------------------------------------------------------------

    private class FakeNotifier(var failure: String? = null, var off: Boolean = false) : HostNotifier {
        val posted = mutableListOf<Triple<String, String, String>>()
        override fun notify(title: String, body: String, tag: String): String {
            if (off) throw HostNotificationsOffException()
            failure?.let { throw HostCallException(it) }
            posted += Triple(title, body, tag)
            return tag
        }
    }

    private class FakeClipboard : HostClipboard {
        var text: String? = null
        val sets = mutableListOf<String>()
        override fun get(): String? = text
        override fun set(text: String) {
            sets += text
            this.text = text
        }
    }

    private class FakeVibrator(var failure: String? = null) : HostVibrator {
        val durations = mutableListOf<Long>()
        override fun vibrate(ms: Long) {
            failure?.let { throw HostCallException(it) }
            durations += ms
        }
    }

    private class FakeUi(
        override val foreground: Boolean = true,
        var pickResult: PickedFile? = PickedFile("picked.txt", "picked.txt", "text/plain", 12),
        var saveResult: Boolean = true,
        var openResult: Boolean = true,
    ) : PluginHostUi {
        val sharedText = mutableListOf<Pair<String, String?>>()
        val sharedFiles = mutableListOf<Pair<File, String?>>()
        val savedFiles = mutableListOf<Triple<File, String?, String?>>()
        val opened = mutableListOf<String>()
        var pickCalls = 0
        override suspend fun shareText(text: String, title: String?) {
            sharedText += text to title
        }
        override suspend fun shareFile(file: File, title: String?) {
            sharedFiles += file to title
        }
        override suspend fun open(uri: String): Boolean {
            opened += uri
            return openResult
        }
        override suspend fun pickFile(destDir: File): PickedFile? {
            pickCalls++
            return pickResult
        }
        override suspend fun saveFile(file: File, suggestedName: String?, mimeType: String?): Boolean {
            savedFiles += Triple(file, suggestedName, mimeType)
            return saveResult
        }
    }

    // -- helpers ---------------------------------------------------------------

    private fun config(
        allowed: Set<HostCapability> = HostCapability.entries.toSet(),
        notify: HostNotifier? = FakeNotifier(),
        clipboard: HostClipboard? = FakeClipboard(),
        vibrator: HostVibrator? = FakeVibrator(),
        ui: PluginHostUi? = FakeUi(),
        forwarder: PluginCallForwarder? = null,
        secrets: PluginSecretProvider? = null,
        resolveGuestFile: ((String) -> File?)? = null,
    ) = PluginHostChannelConfig(
        pluginId = "test.plugin",
        allowed = allowed,
        guestDataDir = "/guest/data",
        dataDir = dataDir,
        notify = notify,
        clipboard = clipboard,
        vibrator = vibrator,
        ui = ui,
        forwarder = forwarder,
        secrets = secrets,
        resolveGuestFile = resolveGuestFile,
    )

    private fun call(call: String, args: Map<String, Any?> = emptyMap(), id: Any? = "t") =
        PluginHostProtocol.HostRequest(id = id, call = call, args = args)

    private suspend fun expectError(block: suspend () -> Unit): String {
        try {
            block()
        } catch (e: HostCallException) {
            return e.message ?: ""
        }
        fail("expected HostCallException")
        return ""
    }

    // -- capability gate --------------------------------------------------------

    @Test
    fun disallowedCapabilityIsRefused() = runBlocking {
        val calls = PluginHostCalls(config(allowed = emptySet()))
        val error = expectError { calls.handle(call(HostCalls.NOTIFY, mapOf("title" to "t", "body" to "b"))) }
        assertEquals("capability not allowed", error)
    }

    @Test
    fun unknownCallIsRefused() = runBlocking {
        val calls = PluginHostCalls(config())
        val error = expectError { calls.handle(call("teleport")) }
        assertEquals("unknown call", error)
    }

    @Test
    fun forwardedCallsBypassTheCapabilitySet() = runBlocking {
        var seen: Triple<String, String, Map<String, Any?>>? = null
        val forwarder = PluginCallForwarder { plugin, operation, args ->
            seen = Triple(plugin, operation, args)
            mapOf("done" to true)
        }
        val calls = PluginHostCalls(config(allowed = emptySet(), forwarder = forwarder))
        val result = calls.handle(
            call(
                HostCalls.CALL,
                mapOf("plugin" to "other.plugin", "operation" to "op", "args" to mapOf("x" to 1)),
            ),
        )
        assertEquals(mapOf("done" to true), result)
        assertEquals(Triple("other.plugin", "op", mapOf("x" to 1)), seen)
    }

    // -- notify -----------------------------------------------------------------

    @Test
    fun notifyPostsAndReturnsItsTag() = runBlocking {
        val notifier = FakeNotifier()
        val calls = PluginHostCalls(config(notify = notifier))
        val result = calls.handle(
            call(HostCalls.NOTIFY, mapOf("title" to "Build done", "body" to "All good", "id" to "b1")),
        ) as Map<*, *>
        assertEquals("test.plugin:b1", result["id"])
        assertEquals(listOf(Triple("Build done", "All good", "test.plugin:b1")), notifier.posted)
    }

    @Test
    fun notifyWithoutIdGetsAUniqueTag() = runBlocking {
        val notifier = FakeNotifier()
        val calls = PluginHostCalls(config(notify = notifier))
        val first = calls.handle(call(HostCalls.NOTIFY, mapOf("title" to "a", "body" to "b"))) as Map<*, *>
        val second = calls.handle(call(HostCalls.NOTIFY, mapOf("title" to "a", "body" to "b"))) as Map<*, *>
        assertTrue(first["id"] != second["id"])
        assertTrue((first["id"] as String).startsWith("test.plugin:auto-"))
    }

    @Test
    fun notifyRejectsMissingFieldsAndBackendFailure() = runBlocking {
        val calls = PluginHostCalls(config())
        assertEquals("missing title", expectError {
            calls.handle(call(HostCalls.NOTIFY, mapOf("body" to "b")))
        })
        assertEquals("missing body", expectError {
            calls.handle(call(HostCalls.NOTIFY, mapOf("title" to "t")))
        })

        val failing = PluginHostCalls(config(notify = FakeNotifier("notifications are not allowed")))
        assertEquals("notifications are not allowed", expectError {
            failing.handle(call(HostCalls.NOTIFY, mapOf("title" to "t", "body" to "b")))
        })

        val none = PluginHostCalls(config(notify = null))
        assertEquals("not available", expectError {
            none.handle(call(HostCalls.NOTIFY, mapOf("title" to "t", "body" to "b")))
        })
    }

    @Test
    fun aRefusedNotificationMarksThePluginUntilOneGoesThrough() = runBlocking {
        PluginNotifyDenials.delivered("test.plugin")
        val notifier = FakeNotifier(off = true)
        val calls = PluginHostCalls(config(notify = notifier))
        val args = mapOf("title" to "t", "body" to "b")
        assertEquals("notifications are not allowed", expectError { calls.handle(call(HostCalls.NOTIFY, args)) })
        assertTrue("test.plugin" in PluginNotifyDenials.plugins.value)
        // The person turned notifications on: the next one is delivered and the mark goes.
        notifier.off = false
        calls.handle(call(HostCalls.NOTIFY, args))
        assertFalse("test.plugin" in PluginNotifyDenials.plugins.value)
    }

    @Test
    fun aRefusedNotificationIsRecordedOnlyOnItsOwnRun() = runBlocking {
        val refused = PluginHostCalls(config(notify = FakeNotifier(off = true)))
        assertFalse(refused.notifyRefused)
        expectError { refused.handle(call(HostCalls.NOTIFY, mapOf("title" to "t", "body" to "b"))) }
        assertTrue(refused.notifyRefused)

        // A run that never asks for a notification, while notifications are off, is not marked.
        val quiet = PluginHostCalls(config(notify = FakeNotifier(off = true)))
        quiet.handle(call(HostCalls.CLIPBOARD_GET))
        assertFalse(quiet.notifyRefused)

        val delivered = PluginHostCalls(config(notify = FakeNotifier()))
        delivered.handle(call(HostCalls.NOTIFY, mapOf("title" to "t", "body" to "b")))
        assertFalse(delivered.notifyRefused)
    }

    // -- clipboard ---------------------------------------------------------------

    @Test
    fun clipboardGetReturnsTextOrEmpty() = runBlocking {
        val clipboard = FakeClipboard()
        val calls = PluginHostCalls(config(clipboard = clipboard))
        assertEquals(mapOf("text" to ""), calls.handle(call(HostCalls.CLIPBOARD_GET)))
        clipboard.text = "clip"
        assertEquals(mapOf("text" to "clip"), calls.handle(call(HostCalls.CLIPBOARD_GET)))
    }

    @Test
    fun clipboardSetStoresText() = runBlocking {
        val clipboard = FakeClipboard()
        val calls = PluginHostCalls(config(clipboard = clipboard))
        val result = calls.handle(call(HostCalls.CLIPBOARD_SET, mapOf("text" to "new")))
        assertNull(result)
        assertEquals(listOf("new"), clipboard.sets)
        assertEquals("missing text", expectError {
            calls.handle(call(HostCalls.CLIPBOARD_SET, emptyMap()))
        })
        assertEquals("not available", expectError {
            PluginHostCalls(config(clipboard = null)).handle(call(HostCalls.CLIPBOARD_SET, mapOf("text" to "x")))
        })
    }

    // -- share -------------------------------------------------------------------

    @Test
    fun shareTextHandsTextToUi() = runBlocking {
        val ui = FakeUi()
        val calls = PluginHostCalls(config(ui = ui))
        val result = calls.handle(
            call(HostCalls.SHARE, mapOf("text" to "hello", "title" to "Greeting")),
        )
        assertNull(result)
        assertEquals(listOf("hello" to "Greeting"), ui.sharedText)
    }

    @Test
    fun sharePathResolvesInsideGuestDataDir() = runBlocking {
        val ui = FakeUi()
        File(dataDir, "out/report.txt").apply { parentFile!!.mkdirs(); writeText("x") }
        val calls = PluginHostCalls(config(ui = ui))
        calls.handle(call(HostCalls.SHARE, mapOf("path" to "/guest/data/out/report.txt")))
        assertEquals(1, ui.sharedFiles.size)
        assertEquals(File(dataDir, "out/report.txt").canonicalFile, ui.sharedFiles[0].first.canonicalFile)
    }

    @Test
    fun shareRejectsBadPathsAndMissingUi() = runBlocking {
        val ui = FakeUi()
        val calls = PluginHostCalls(config(ui = ui))
        for (path in listOf(
            "/etc/passwd", "/guest/data/../escape", "/guest/data", "/guest/other/f",
        )) {
            assertEquals("path=$path", "file not found", expectError {
                calls.handle(call(HostCalls.SHARE, mapOf("path" to path)))
            })
        }
        assertEquals("file not found", expectError {
            calls.handle(call(HostCalls.SHARE, mapOf("path" to "/guest/data/missing.txt")))
        })
        assertEquals("give text or path, not both", expectError {
            calls.handle(call(HostCalls.SHARE, mapOf("text" to "t", "path" to "/guest/data/x")))
        })
        assertEquals("missing text or path", expectError {
            calls.handle(call(HostCalls.SHARE, emptyMap()))
        })
        assertEquals("not available", expectError {
            PluginHostCalls(config(ui = null)).handle(call(HostCalls.SHARE, mapOf("text" to "t")))
        })
    }

    @Test
    fun shareAndPickFileRequireForeground() = runBlocking {
        val background = FakeUi(foreground = false)
        val calls = PluginHostCalls(config(ui = background))
        assertEquals("the app is not in the foreground", expectError {
            calls.handle(call(HostCalls.SHARE, mapOf("text" to "t")))
        })
        assertEquals("the app is not in the foreground", expectError {
            calls.handle(call(HostCalls.PICK_FILE))
        })
        assertTrue(background.sharedText.isEmpty())
        assertEquals(0, background.pickCalls)
    }

    // -- open --------------------------------------------------------------------

    @Test
    fun openPassesAllowedUrisToUi() = runBlocking {
        val ui = FakeUi(openResult = true)
        val calls = PluginHostCalls(config(ui = ui))
        val result = calls.handle(call(HostCalls.OPEN, mapOf("uri" to "https://example.com/a?b=1")))
            as Map<*, *>
        assertEquals(true, result["opened"])
        assertEquals(listOf("https://example.com/a?b=1"), ui.opened)

        val declined = PluginHostCalls(config(ui = FakeUi(openResult = false)))
        val declinedResult = declined.handle(call(HostCalls.OPEN, mapOf("uri" to "https://x.test")))
            as Map<*, *>
        assertEquals(false, declinedResult["opened"])
    }

    @Test
    fun openRefusesLocalAndSchemelessUris() = runBlocking {
        val ui = FakeUi()
        val calls = PluginHostCalls(config(ui = ui))
        for (uri in listOf(
            "intent://scan/#Intent;scheme=zxing;end",
            "file:///sdcard/x.png",
            "content://media/external/images/1",
            "not a uri",
            "://missing-scheme",
        )) {
            assertEquals("uri=$uri", "address not allowed", expectError {
                calls.handle(call(HostCalls.OPEN, mapOf("uri" to uri)))
            })
        }
        assertTrue(ui.opened.isEmpty())
        assertEquals("missing uri", expectError {
            calls.handle(call(HostCalls.OPEN, emptyMap()))
        })
        assertEquals("not available", expectError {
            PluginHostCalls(config(ui = null)).handle(call(HostCalls.OPEN, mapOf("uri" to "https://x.test")))
        })
    }

    // -- pick-file -----------------------------------------------------------------

    @Test
    fun pickFileReturnsGuestPathAndName() = runBlocking {
        val ui = FakeUi(pickResult = PickedFile("picked.txt", "My File.txt", "text/plain", 12))
        val calls = PluginHostCalls(config(ui = ui))
        val result = calls.handle(call(HostCalls.PICK_FILE)) as Map<*, *>
        assertEquals("/guest/data/picked.txt", result["path"])
        assertEquals("My File.txt", result["name"])
        assertEquals(1, ui.pickCalls)
    }

    @Test
    fun pickFileCancelIsNotAnError() = runBlocking {
        val ui = FakeUi(pickResult = null)
        val calls = PluginHostCalls(config(ui = ui))
        val result = calls.handle(call(HostCalls.PICK_FILE)) as Map<*, *>
        assertEquals(true, result["cancelled"])
        assertFalse(result.containsKey("path"))
    }

    @Test
    fun pickFileRejectsUnsafeStoredNames() = runBlocking {
        for (bad in listOf("../x", "a/b", "a\\b", "", ".", "..")) {
            val ui = FakeUi(pickResult = PickedFile(bad, null, null, 0))
            val calls = PluginHostCalls(config(ui = ui))
            assertEquals("name=$bad", "bad file name", expectError {
                calls.handle(call(HostCalls.PICK_FILE))
            })
        }
    }

    // -- vibrate -------------------------------------------------------------------

    @Test
    fun vibrateAcceptsDurationsUpToTheCap() = runBlocking {
        val vibrator = FakeVibrator()
        val calls = PluginHostCalls(config(vibrator = vibrator))
        calls.handle(call(HostCalls.VIBRATE, mapOf("ms" to 250)))
        calls.handle(call(HostCalls.VIBRATE, mapOf("ms" to 60_000)))
        assertEquals(listOf(250L, 60_000L), vibrator.durations)
    }

    @Test
    fun vibrateRejectsOutOfRangeAndMissingValues() = runBlocking {
        val calls = PluginHostCalls(config())
        for (args in listOf(
            emptyMap<String, Any?>(),
            mapOf("ms" to 0),
            mapOf("ms" to -5),
            mapOf("ms" to 60_001),
            mapOf("ms" to "fast"),
        )) {
            val error = expectError { calls.handle(call(HostCalls.VIBRATE, args)) }
            assertTrue("args=$args error=$error", error.isNotEmpty())
        }
        assertEquals("not available", expectError {
            PluginHostCalls(config(vibrator = null)).handle(call(HostCalls.VIBRATE, mapOf("ms" to 10)))
        })
        assertEquals("no vibrator", expectError {
            PluginHostCalls(config(vibrator = FakeVibrator("no vibrator")))
                .handle(call(HostCalls.VIBRATE, mapOf("ms" to 10)))
        })
    }

    // -- forwarded calls -------------------------------------------------------------

    @Test
    fun secretGetReturnsTheValue() = runBlocking {
        val secrets = PluginSecretProvider { name -> if (name == "api.key") "s3cr3t" else null }
        val calls = PluginHostCalls(config(secrets = secrets))
        assertEquals("s3cr3t", calls.handle(call(HostCalls.SECRET_GET, mapOf("name" to "api.key"))))
        assertEquals("secret not found", expectError {
            calls.handle(call(HostCalls.SECRET_GET, mapOf("name" to "missing")))
        })
        assertEquals("not available", expectError {
            PluginHostCalls(config(secrets = null)).handle(call(HostCalls.SECRET_GET, mapOf("name" to "x")))
        })
        assertEquals("missing name", expectError {
            calls.handle(call(HostCalls.SECRET_GET, emptyMap()))
        })
    }

    @Test
    fun callRequiresPluginAndOperation() = runBlocking {
        val forwarder = PluginCallForwarder { _, _, _ -> null }
        val calls = PluginHostCalls(config(forwarder = forwarder))
        assertEquals("missing plugin", expectError {
            calls.handle(call(HostCalls.CALL, mapOf("operation" to "op")))
        })
        assertEquals("missing operation", expectError {
            calls.handle(call(HostCalls.CALL, mapOf("plugin" to "p")))
        })
        // args.args absent reads as an empty object.
        val result = calls.handle(call(HostCalls.CALL, mapOf("plugin" to "p", "operation" to "o")))
        assertNull(result)
    }

    @Test
    fun saveFileWritesAndHandlesCancelAndGuards() = runBlocking {
        val src = File(dataDir, "export.zip").apply { writeText("zip-bytes") }
        val ui = FakeUi(saveResult = true)
        val calls = PluginHostCalls(config(ui = ui))

        val saved = calls.handle(
            call(
                HostCalls.SAVE_FILE,
                mapOf("path" to "/guest/data/export.zip", "name" to "termux-config.zip", "mimeType" to "application/zip"),
            ),
        )
        assertEquals(mapOf("saved" to true), saved)
        assertEquals(1, ui.savedFiles.size)
        assertEquals(src.canonicalPath, ui.savedFiles[0].first.canonicalPath)
        assertEquals("termux-config.zip", ui.savedFiles[0].second)
        assertEquals("application/zip", ui.savedFiles[0].third)

        ui.saveResult = false
        val cancelled = calls.handle(call(HostCalls.SAVE_FILE, mapOf("path" to "/guest/data/export.zip")))
        assertEquals(mapOf("saved" to false, "cancelled" to true), cancelled)

        assertEquals("capability not allowed", expectError {
            PluginHostCalls(config(allowed = setOf(HostCapability.PickFile), ui = ui))
                .handle(call(HostCalls.SAVE_FILE, mapOf("path" to "/guest/data/export.zip")))
        })
        assertEquals("file not found", expectError {
            calls.handle(call(HostCalls.SAVE_FILE, mapOf("path" to "/etc/passwd")))
        })
        assertEquals("the app is not in the foreground", expectError {
            PluginHostCalls(config(ui = FakeUi(foreground = false)))
                .handle(call(HostCalls.SAVE_FILE, mapOf("path" to "/guest/data/export.zip")))
        })
    }
}
