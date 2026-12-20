package dev.zerotermux.files.data

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager

/** The manifest aliases that carry the share and view intent filters. */
internal const val FILE_SHARE_RECEIVER_ALIAS = "dev.zerotermux.files.TermuxFileShareReceiver"
internal const val FILE_VIEW_RECEIVER_ALIAS = "dev.zerotermux.files.TermuxFileViewReceiver"

/**
 * Switches the share and view receivers on or off from `disable-file-share-receiver` and
 * `disable-file-view-receiver`, the way the official app does: the property is read when the app
 * starts and when settings are reloaded, and a disabled receiver leaves the system's share sheet
 * and open-with list altogether, since the filters belong to the component.
 */
internal fun updateFileReceiverComponentStates(context: Context) {
    val access = TermuxFileAccess.default(context)
    setReceiverEnabled(context, FILE_SHARE_RECEIVER_ALIAS, !(access?.disabled(DISABLE_FILE_SHARE_RECEIVER) ?: false))
    setReceiverEnabled(context, FILE_VIEW_RECEIVER_ALIAS, !(access?.disabled(DISABLE_FILE_VIEW_RECEIVER) ?: false))
}

private fun setReceiverEnabled(context: Context, alias: String, enabled: Boolean) {
    val state = if (enabled) {
        PackageManager.COMPONENT_ENABLED_STATE_ENABLED
    } else {
        PackageManager.COMPONENT_ENABLED_STATE_DISABLED
    }
    val component = ComponentName(context.packageName, alias)
    if (context.packageManager.getComponentEnabledSetting(component) == state) return
    context.packageManager.setComponentEnabledSetting(component, state, PackageManager.DONT_KILL_APP)
}
