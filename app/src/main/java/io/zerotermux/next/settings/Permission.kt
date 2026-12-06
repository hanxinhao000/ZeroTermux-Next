package io.zerotermux.next.settings

import io.zerotermux.next.R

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
