package dev.zerotermux.common

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns

/** The name a picked document shows in the system picker; empty when the provider gives none. */
internal fun documentDisplayName(context: Context, uri: Uri): String =
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
    } ?: uri.lastPathSegment.orEmpty()
