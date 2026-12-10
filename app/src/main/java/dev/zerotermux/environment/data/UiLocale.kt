package dev.zerotermux.environment.data

import android.content.Context
import dev.zerotermux.settings.data.AppLanguages

/**
 * The BCP 47 tag of the language the interface shows right now. Plugin script requests carry
 * it as `locale` so scripts and plugins see the same language the user picked; data-layer
 * callers use this instead of reading configuration themselves.
 */
internal fun uiLocaleTag(context: Context): String = AppLanguages.uiLocaleTag(context)
