package dev.zerotermux.plugins

/**
 * The directories of the default Termux environment that the official Termux plugins read.
 * [key] names the directory in a provider URI (`content://<authority>/<key>`); [homeRelative]
 * is its place under the environment's home. [names] limits a directory that holds other files
 * too to the ones a plugin reads; null lists every regular file.
 */
internal enum class TermuxScriptDirectory(
    val key: String,
    val homeRelative: String,
    val names: Set<String>? = null,
) {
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

    /** Scripts Termux:Widget turns into dynamic shortcuts (Termux:Widget). */
    DynamicShortcuts("dynamic-shortcuts", ".termux/widget/dynamic_shortcuts"),

    /** The settings files the plugins read: `allow-external-apps`, Float's window, colors, font. */
    Config("config", ".termux", PLUGIN_CONFIG_NAMES),

    /** The same files in the other place official Termux looks for them. */
    ConfigXdg("config-xdg", ".config/termux", PLUGIN_CONFIG_NAMES),
    ;

    /** Whether a plugin may list or open [name] in this directory. */
    fun allows(name: String): Boolean = names?.contains(name) ?: true

    companion object {
        fun byKey(key: String?): TermuxScriptDirectory? = entries.firstOrNull { it.key == key }
    }
}

private val PLUGIN_CONFIG_NAMES = setOf("termux.properties", "termux.float.properties", "colors.properties", "font.ttf")
