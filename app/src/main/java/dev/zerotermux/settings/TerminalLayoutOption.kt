package dev.zerotermux.settings

import dev.zerotermux.plugins.layout.TerminalLayoutFallback

/**
 * One terminal layout the person can pick in terminal settings. [fallback] says why the
 * default terminal stands in for it, set only for the picked layout while it is not in effect.
 */
internal data class TerminalLayoutOption(
    /** "<plugin id>/<layout id>", as the pick is stored. */
    val key: String,
    /** The layout's name, or null for a layout whose plugin is gone. */
    val name: String?,
    val fallback: TerminalLayoutFallback? = null,
)
