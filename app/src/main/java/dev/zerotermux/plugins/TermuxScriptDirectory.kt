package dev.zerotermux.plugins

/**
 * The directories of the default Termux environment that the official Termux plugins read.
 * [key] names the directory in a provider URI (`content://<authority>/<key>`); [homeRelative]
 * is its place under the environment's home.
 */
internal enum class TermuxScriptDirectory(val key: String, val homeRelative: String) {
    /** Home-screen shortcuts that run in the foreground session (Termux:Widget). */
    Shortcuts("shortcuts", ".shortcuts"),

    /** The pictures shortcuts use as icons, one `<script name>.png` each (Termux:Widget). */
    ShortcutIcons("shortcut-icons", ".shortcuts/icons"),

    /** Shortcuts that run in the background (Termux:Widget). */
    ShortcutTasks("shortcut-tasks", ".shortcuts/tasks"),

    /** Scripts Tasker runs without `allow-external-apps` (Termux:Tasker). */
    Tasker("tasker", ".termux/tasker"),

    /** Scripts run once after the device boots (Termux:Boot). */
    Boot("boot", ".termux/boot"),
    ;

    companion object {
        fun byKey(key: String?): TermuxScriptDirectory? = entries.firstOrNull { it.key == key }
    }
}
