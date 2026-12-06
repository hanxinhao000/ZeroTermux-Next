package io.zerotermux.next.settings.ui

import androidx.core.net.toUri
import androidx.activity.compose.LocalActivity
import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.lifecycle.compose.LifecycleResumeEffect
import io.zerotermux.next.R
import io.zerotermux.next.app.CenteredList
import io.zerotermux.next.common.ActionTextButton
import io.zerotermux.next.common.SHORT_UI_TRANSITION_MS
import io.zerotermux.next.common.keepTogether
import io.zerotermux.next.common.plainText
import io.zerotermux.next.common.stringResource
import io.zerotermux.next.environment.ui.HomeGroupHeading
import io.zerotermux.next.environment.ui.StatusGreen

internal enum class PermissionGroup(val title: Int) {
    Background(R.string.permission_group_background),
    FilesAndInstall(R.string.permission_group_files),
}

/**
 * The permissions the original ZeroTermux asks people to grant, in the order they matter.
 * [remind]: missing it puts the reminder on the home page; the others are asked for when a feature
 * needs them. Feature permissions (camera, contacts, SMS, usage access) move to plugins and are
 * requested there. [checkable] is false where Android cannot report the state (vendor background rules).
 */
internal enum class AppPermission(
    val title: Int,
    val purpose: Int,
    val group: PermissionGroup,
    val remind: Boolean,
    val checkable: Boolean = true,
) {
    Notifications(R.string.permission_notifications, R.string.permission_notifications_purpose, PermissionGroup.Background, remind = true),
    Battery(R.string.permission_battery, R.string.permission_battery_purpose, PermissionGroup.Background, remind = true),
    Overlay(R.string.permission_overlay, R.string.permission_overlay_purpose, PermissionGroup.Background, remind = false),
    VendorBackground(
        R.string.permission_vendor, R.string.permission_vendor_purpose, PermissionGroup.Background,
        remind = false, checkable = false,
    ),
    Storage(R.string.permission_storage, R.string.permission_storage_purpose, PermissionGroup.FilesAndInstall, remind = true),
    InstallPackages(R.string.permission_install, R.string.permission_install_purpose, PermissionGroup.FilesAndInstall, remind = false),
}

internal fun AppPermission.isGranted(context: Context): Boolean = when (this) {
    AppPermission.Notifications -> NotificationManagerCompat.from(context).areNotificationsEnabled()
    AppPermission.Battery ->
        context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)
    AppPermission.Overlay -> Settings.canDrawOverlays(context)
    AppPermission.VendorBackground -> true
    AppPermission.InstallPackages -> context.packageManager.canRequestPackageInstalls()
    AppPermission.Storage -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Environment.isExternalStorageManager()
    } else {
        ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED
    }
}

/** The system screen where this permission is granted for ZeroTermux. */
private fun AppPermission.settingsIntent(context: Context): Intent {
    val packageUri = "package:${context.packageName}".toUri()
    return when (this) {
        AppPermission.Notifications -> Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        @Suppress("BatteryLife")
        AppPermission.Battery -> Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, packageUri)
        AppPermission.Overlay -> Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, packageUri)
        // Vendor autostart and background rules live on the app's own system page on most phones.
        AppPermission.VendorBackground -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri)
        AppPermission.InstallPackages -> Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, packageUri)
        AppPermission.Storage -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, packageUri)
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri)
        }
    }
}

/** Current grant state of every permission, re-read whenever the app comes back to the foreground. */
@Composable
internal fun rememberPermissionStates(): Map<AppPermission, Boolean> {
    val context = LocalContext.current
    var states by remember { mutableStateOf(AppPermission.entries.associateWith { it.isGranted(context) }) }
    LifecycleResumeEffect(Unit) {
        states = AppPermission.entries.associateWith { it.isGranted(context) }
        onPauseOrDispose { }
    }
    return states
}

/**
 * Grants a permission the most direct way: the runtime dialog for notifications on Android 13+,
 * otherwise the system screen for it. The states refresh when the app resumes.
 */
@Composable
internal fun rememberPermissionRequester(): (AppPermission) -> Unit {
    val context = LocalContext.current
    val activity = requireNotNull(LocalActivity.current)
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) context.startActivity(AppPermission.Notifications.settingsIntent(context))
    }
    return { permission ->
        if (permission == AppPermission.Notifications && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !activity.shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            context.startActivity(permission.settingsIntent(context))
        }
    }
}

/** Home reminder choices: permissions the person chose not to be reminded about again. */
internal object PermissionReminders {
    private const val PREFERENCES = "permissions"
    private const val KEY = "dismissed"

    fun dismissed(context: Context): Set<String> =
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getStringSet(KEY, emptySet()).orEmpty()

    fun dismiss(context: Context, permissions: Collection<AppPermission>) {
        val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        preferences.edit { putStringSet(KEY, dismissed(context) + permissions.map { it.name }) }
    }
}

@Composable
internal fun PermissionsPage(
    states: Map<AppPermission, Boolean>,
    onGrant: (AppPermission) -> Unit,
    modifier: Modifier = Modifier,
) {
    CenteredList(modifier) {
        PermissionGroup.entries.forEach { group ->
        item(key = group.name) {
            Column {
            HomeGroupHeading(stringResource(group.title))
            Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Column {
                    AppPermission.entries.filter { it.group == group }.forEach { permission ->
                        val granted = permission.checkable && states[permission] == true
                        // Own row rather than ListItem: the state and the button stay vertically centred
                        // however many lines the purpose takes, and both end 16 dp from the card edge.
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 72.dp)
                                .padding(start = 16.dp, end = 4.dp, top = 12.dp, bottom = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f).padding(end = 8.dp)) {
                                Text(stringResource(permission.title), style = MaterialTheme.typography.bodyLarge)
                                Text(
                                    stringResource(permission.purpose),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            AnimatedContent(
                                targetState = granted,
                                transitionSpec = { fadeIn(tween(SHORT_UI_TRANSITION_MS)) togetherWith fadeOut(tween(SHORT_UI_TRANSITION_MS)) },
                                contentAlignment = Alignment.CenterEnd,
                                label = "permission state",
                            ) { shownGranted ->
                                if (shownGranted) {
                                    Row(
                                        Modifier.padding(end = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Box(
                                            Modifier.size(20.dp).background(StatusGreen, CircleShape),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Icon(
                                                painterResource(R.drawable.ic_check),
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.surface,
                                                modifier = Modifier.size(14.dp),
                                            )
                                        }
                                        Text(stringResource(R.string.permission_granted), style = MaterialTheme.typography.labelLarge)
                                    }
                                } else {
                                    ActionTextButton(onClick = { onGrant(permission) }) {
                                        Text(stringResource(R.string.go_to_settings))
                                    }
                                }
                            }
                        }
                    }
                }
            }
            }
        }
        }
    }
}

/** Shown above "Continue in …" while a permission is off and not dismissed. */
@Composable
internal fun PermissionReminder(missing: List<AppPermission>, onDismiss: () -> Unit, onOpen: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val names = missing.map { keepTogether(stringResource(it.title).plainText()) }
        .joinToString(stringResource(R.string.list_separator))
    Surface(
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        shape = RoundedCornerShape(20.dp),
        color = colors.tertiaryContainer,
    ) {
        Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 14.dp, bottom = 4.dp)) {
            Text(
                stringResource(R.string.permission_reminder_title, names),
                style = MaterialTheme.typography.titleSmall,
                color = colors.onTertiaryContainer,
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                ActionTextButton(onClick = onDismiss, contentColor = colors.onTertiaryContainer) {
                    Text(stringResource(R.string.do_not_remind))
                }
                ActionTextButton(onClick = onOpen, contentColor = colors.onTertiaryContainer) {
                    Text(stringResource(R.string.go_to_settings))
                }
            }
        }
    }
}
