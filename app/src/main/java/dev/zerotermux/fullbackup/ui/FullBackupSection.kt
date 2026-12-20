package dev.zerotermux.fullbackup.ui

import androidx.compose.foundation.lazy.LazyListScope
import dev.zerotermux.R
import dev.zerotermux.common.AppActionRow
import dev.zerotermux.common.RowGroup
import dev.zerotermux.common.stringResource

/**
 * The group at the end of the data and sync page. It is handed to the sync page as extra list
 * items because `sync` may not depend on this package; the app layer joins the two.
 */
internal fun LazyListScope.fullBackupItems(onExport: () -> Unit, onImport: () -> Unit) {
    item(key = "full_backup") {
        RowGroup(stringResource(R.string.full_backup_group)) {
            AppActionRow(
                label = stringResource(R.string.full_backup_export),
                supporting = stringResource(R.string.full_backup_export_hint),
                icon = R.drawable.ic_export,
                onClick = onExport,
            )
            AppActionRow(
                label = stringResource(R.string.full_backup_import),
                supporting = stringResource(R.string.full_backup_import_hint),
                icon = R.drawable.ic_file_import,
                onClick = onImport,
            )
        }
    }
}
