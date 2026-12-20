package dev.zerotermux.terminal.data

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.net.Uri
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.util.Log
import androidx.core.content.ContextCompat
import dev.zerotermux.environment.TermuxApiForeground
import dev.zerotermux.environment.TermuxApiSocketIntents
import dev.zerotermux.environment.data.TermuxApiSocketBrokers
import dev.zerotermux.environment.data.TermuxFileBroker
import dev.zerotermux.environment.data.TermuxFileBrokers
import dev.zerotermux.environment.data.termuxAppsDir
import dev.zerotermux.environment.data.termuxEnvDir
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets

/**
 * The `termux-am` socket of the official Termux app, for a Termux environment: the packaged
 * `termux-am` client connects to this socket, sends the `am` command as one line, and reads
 * back `exit\0stdout\0stderr\0` (termux-am-socket and AmSocketServer in termux-app master).
 * Only the app's own processes and root may connect; that is the socket's whole access control.
 *
 * One listener per environment, on `com.termux/termux-am/am.sock` in its files/apps directory, the
 * path the environment's guest sees under the official package name. The listener lives as
 * long as the process: a session's commands need it for as long as the session exists.
 */
internal fun amSocketFile(filesDir: File, environmentId: Long): File =
    File(termuxAppsDir(filesDir, environmentId), "com.termux/termux-am/am.sock")

/** One `am` command's outcome as the client receives it. */
internal data class AmResult(val exitCode: Int, val stdout: String, val stderr: String)

/** The wire form of a result: exit code, stdout and stderr, each ended by a NUL character. */
internal fun encodeAmResult(result: AmResult): ByteArray =
    "${result.exitCode}\u0000${result.stdout}\u0000${result.stderr}\u0000".toByteArray(StandardCharsets.UTF_8)

/** What a command line comes to before anything runs: a command to execute, or the reply already decided. */
internal sealed interface AmLinePlan {
    data class Run(val command: AmCommand) : AmLinePlan
    data class Done(val result: AmResult) : AmLinePlan
}

/**
 * Reads one command line the client sent: tokenized like a shell, its apps mapped by
 * [mapArguments], then handed to [forward], which may rewrite file arguments into grants the
 * plugins can open (the file broker). A refusal from the broker is the reply; otherwise the
 * arguments that come back are read as an `am` command.
 */
internal fun planAmLine(
    line: String,
    mapArguments: (List<String>) -> List<String>,
    forward: (List<String>) -> TermuxFileBroker.Forwarded,
): AmLinePlan {
    val tokens = tokenizeAmCommand(line)
        ?: return AmLinePlan.Done(AmResult(1, "", "Error: unterminated quote in the command\n"))
    val args = when (val forwarded = forward(mapArguments(tokens))) {
        is TermuxFileBroker.Forwarded.Refused -> {
            val output = forwarded.output
            return AmLinePlan.Done(AmResult(1, if (output.endsWith("\n")) output else output + "\n", ""))
        }
        is TermuxFileBroker.Forwarded.Ready -> forwarded.args
    }
    return when (val parsed = parseAmCommand(args)) {
        is AmParse.Refused -> AmLinePlan.Done(AmResult(1, "", parsed.message + "\n"))
        is AmParse.Ok -> AmLinePlan.Run(parsed.command)
    }
}

/**
 * Runs one command line from the environment whose directory is [environmentDir]. File arguments
 * go through the file broker first, then a termux-api call to a plugin gets its socket lease; the
 * guest's home is the working directory the broker sees, since the socket does not carry the
 * client's own.
 */
internal fun runAmLine(
    context: Context,
    line: String,
    environmentDir: File,
    mapArguments: (List<String>) -> List<String>,
): AmResult {
    val broker = TermuxFileBrokers.get(context)
    val sockets = TermuxApiSocketBrokers.get(context)
    return when (val plan = planAmLine(line, mapArguments) { args ->
        when (val files = broker.forward(args, environmentDir, "$GUEST_FILES_DIR/home")) {
            is TermuxFileBroker.Forwarded.Ready -> sockets.forward(files.args, environmentDir)
            is TermuxFileBroker.Forwarded.Refused -> files
        }
    }) {
        is AmLinePlan.Done -> plan.result
        is AmLinePlan.Run -> executeAm(context, plan.command)
    }
}

private fun executeAm(context: Context, command: AmCommand): AmResult {
    val intent = try {
        buildAmIntent(command)
    } catch (e: IllegalArgumentException) {
        return AmResult(1, "", "Error: ${e.message}\n")
    }
    val shown = describeAmIntent(command)
    return try {
        when (command.verb) {
            AmVerb.START -> {
                context.startActivity(intent)
                AmResult(0, "Starting: $shown\n", "")
            }
            AmVerb.START_SERVICE -> startService(context, intent, shown, foreground = false)
            AmVerb.START_FOREGROUND_SERVICE -> startService(context, intent, shown, foreground = true)
            AmVerb.BROADCAST -> {
                val relay = relayIntent(command, intent)
                if (relay != null) {
                    context.startActivity(relay)
                } else {
                    context.sendBroadcast(intent)
                }
                AmResult(0, "Broadcasting: $shown\n", "")
            }
        }
    } catch (e: ActivityNotFoundException) {
        // The official message for a component that does not exist; an implicit intent has no component to name.
        val component = intent.component
        val message = if (component != null) {
            "Error: Activity class {${component.packageName}/${component.className}} does not exist."
        } else {
            "Error: Activity not started, unable to resolve $shown"
        }
        AmResult(1, "", "$message\n")
    } catch (e: SecurityException) {
        // The system refused the caller: a permission or an unexported target.
        AmResult(1, "", "Error: ${e.message}\n")
    }
}

private fun startService(context: Context, intent: Intent, shown: String, foreground: Boolean): AmResult {
    val started = if (foreground) {
        ContextCompat.startForegroundService(context, intent)
    } else {
        context.startService(intent)
    }
    // The system answers null when no service matches the intent; that is not a started service.
    return if (started == null) {
        AmResult(1, "", "Error: Not found; no service started.\n")
    } else {
        AmResult(0, "Starting service: $shown\n", "")
    }
}

/**
 * The component of the plugin's relay activity for a termux-api call that needs the plugin to be
 * visible (see [TermuxApiForeground]), or null for any other command. Only calls that carry a
 * socket lease are relayed: those are the ones the main app brokered for its own plugin.
 */
internal fun relayComponent(command: AmCommand): String? {
    if (command.verb != AmVerb.BROADCAST) return null
    val method = command.extras.firstOrNull { it.key == "api_method" }?.value
    if (!TermuxApiForeground.needsForeground(method)) return null
    if (command.extras.none { it.key == TermuxApiSocketIntents.LEASE_EXTRA }) return null
    val plugin = (command.component?.substringBefore('/') ?: command.packageName) ?: return null
    return "$plugin/${TermuxApiForeground.RELAY_CLASS}"
}

/** The activity start that carries [intent] to the relay, or null when the call is not relayed. */
private fun relayIntent(command: AmCommand, intent: Intent): Intent? {
    val component = relayComponent(command) ?: return null
    // The whole intent travels, not only its extras: some methods take their command from the action.
    return Intent(intent)
        .setComponent(ComponentName.unflattenFromString(component))
        .setFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS,
        )
}

/** The intent [command] describes. Throws [IllegalArgumentException] for a value the system cannot take. */
internal fun buildAmIntent(command: AmCommand): Intent {
    val intent = Intent()
    command.action?.let { intent.action = it }
    val data = command.data?.let { Uri.parse(it) }
    val type = command.mimeType
    when {
        data != null && type != null -> intent.setDataAndType(data, type)
        data != null -> intent.data = data
        type != null -> intent.type = type
    }
    command.categories.forEach { intent.addCategory(it) }
    command.component?.let {
        intent.component = resolveAmComponent(
            ComponentName.unflattenFromString(it) ?: throw IllegalArgumentException("Bad component name: $it"),
        )
    }
    command.packageName?.let { intent.setPackage(it) }
    command.extras.forEach { putAmExtra(intent, it) }
    intent.addFlags(command.flags)
    // Started from a context that is not an activity, so the activity needs a task of its own.
    if (command.verb == AmVerb.START) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    return intent
}

/**
 * The classes of this app that the official Termux components name: the official service is
 * `com.termux.app.TermuxService` and the run-command service `com.termux.app.RunCommandService`,
 * which the package mapping renames to classes that do not exist here. They resolve to the
 * classes that do the same work.
 */
private val AM_COMPONENT_ALIASES = mapOf(
    "dev.zerotermux.app.TermuxService" to "dev.zerotermux.terminal.data.TerminalSessionService",
    "dev.zerotermux.app.RunCommandService" to "dev.zerotermux.terminal.data.RunCommandService",
)

internal fun resolveAmComponent(component: ComponentName): ComponentName {
    val alias = AM_COMPONENT_ALIASES[component.className] ?: return component
    return ComponentName(component.packageName, alias)
}

private fun putAmExtra(intent: Intent, extra: AmExtra) {
    when (extra.type) {
        AmExtraType.STRING -> intent.putExtra(extra.key, extra.value)
        AmExtraType.BOOLEAN -> intent.putExtra(
            extra.key,
            extra.value.toBooleanStrictOrNull() ?: throw IllegalArgumentException("Invalid boolean value: ${extra.value}"),
        )
        AmExtraType.INT -> intent.putExtra(
            extra.key,
            extra.value.toIntOrNull() ?: throw IllegalArgumentException("Invalid integer value: ${extra.value}"),
        )
        AmExtraType.LONG -> intent.putExtra(
            extra.key,
            extra.value.toLongOrNull() ?: throw IllegalArgumentException("Invalid long value: ${extra.value}"),
        )
        AmExtraType.FLOAT -> intent.putExtra(
            extra.key,
            extra.value.toFloatOrNull() ?: throw IllegalArgumentException("Invalid float value: ${extra.value}"),
        )
        AmExtraType.URI -> intent.putExtra(extra.key, Uri.parse(extra.value))
        AmExtraType.COMPONENT -> intent.putExtra(
            extra.key,
            ComponentName.unflattenFromString(extra.value)
                ?: throw IllegalArgumentException("Bad component name: ${extra.value}"),
        )
    }
}

/** The intent in the form `am` prints it: `Intent { act=… dat=… cmp=… }`. */
internal fun describeAmIntent(command: AmCommand): String = buildString {
    append("Intent {")
    command.action?.let { append(" act=").append(it) }
    command.data?.let { append(" dat=").append(it) }
    command.mimeType?.let { append(" typ=").append(it) }
    if (command.categories.isNotEmpty()) append(" cat=[").append(command.categories.joinToString(",")).append("]")
    command.component?.let { append(" cmp=").append(it) }
    command.packageName?.let { append(" pkg=").append(it) }
    if (command.flags != 0) append(" flg=0x").append(Integer.toHexString(command.flags))
    append(" }")
}

/**
 * The listeners of the environments, one per environment, started on first use. The socket is
 * filesystem-bound so the guest can reach it through the environment's directory.
 */
internal object TermuxAmSockets {
    private val listening = mutableSetOf<Long>()

    /**
     * The sockets the listeners were bound with. A local socket that is collected closes its file
     * descriptor, and the listener behind it would stop accepting; keeping them here keeps the
     * listeners alive for the life of the process.
     */
    private val bound = mutableListOf<LocalSocket>()

    /**
     * Starts the listener of [environmentId] once. [mapArguments] names the apps of the commands;
     * it comes from the app layer, because the terminal package cannot depend on the Termux
     * package mapping.
     */
    @Synchronized
    fun ensure(context: Context, filesDir: File, environmentId: Long, mapArguments: (List<String>) -> List<String>) {
        if (environmentId in listening) return
        val environmentDir = termuxEnvDir(filesDir, environmentId)
        val file = amSocketFile(filesDir, environmentId)
        try {
            file.parentFile?.mkdirs()
            // A socket file left by an earlier process would make the bind fail.
            file.delete()
            val server = bind(file)
            listening += environmentId
            Thread({ acceptLoop(server, context, environmentDir, mapArguments) }, "termux-am-$environmentId").apply {
                isDaemon = true
                start()
            }
        } catch (e: IOException) {
            Log.w(TAG, "the am socket of environment $environmentId could not be bound", e)
        } catch (e: ErrnoException) {
            Log.w(TAG, "the am socket of environment $environmentId could not listen", e)
        }
    }

    private fun bind(file: File): LocalServerSocket {
        val socket = LocalSocket()
        socket.bind(LocalSocketAddress(file.path, LocalSocketAddress.Namespace.FILESYSTEM))
        Os.listen(socket.fileDescriptor, LISTEN_BACKLOG)
        bound += socket
        return LocalServerSocket(socket.fileDescriptor)
    }

    private fun acceptLoop(
        server: LocalServerSocket,
        context: Context,
        environmentDir: File,
        mapArguments: (List<String>) -> List<String>,
    ) {
        while (true) {
            val client = try {
                server.accept()
            } catch (e: IOException) {
                Log.w(TAG, "the am socket stopped accepting", e)
                return
            }
            Thread({ serve(client, context, environmentDir, mapArguments) }, "termux-am-client").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun serve(
        client: LocalSocket,
        context: Context,
        environmentDir: File,
        mapArguments: (List<String>) -> List<String>,
    ) {
        client.use { socket ->
            val result = try {
                val uid = socket.peerCredentials.uid
                // The app's own processes (every Termux process runs as this uid) and root only.
                if (uid != Process.myUid() && uid != ROOT_UID) {
                    AmResult(1, "", "Error: the caller is not allowed to run am commands here\n")
                } else {
                    // The client shuts its write side after the command; reading to the end
                    // is how the command ends.
                    runAmLine(context, socket.inputStream.readBytes().toString(StandardCharsets.UTF_8), environmentDir, mapArguments)
                }
            } catch (e: IOException) {
                Log.w(TAG, "an am client disconnected before the result", e)
                return
            }
            socket.outputStream.write(encodeAmResult(result))
            socket.outputStream.flush()
        }
    }

    private const val TAG = "TermuxAmSockets"
    private const val LISTEN_BACKLOG = 8
    private const val ROOT_UID = 0
}
