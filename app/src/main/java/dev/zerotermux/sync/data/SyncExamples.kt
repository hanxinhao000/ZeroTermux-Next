package dev.zerotermux.sync.data

import dev.zerotermux.R
import dev.zerotermux.sync.SyncConflict
import dev.zerotermux.sync.SyncConflictRequest
import dev.zerotermux.sync.SyncSection
import dev.zerotermux.sync.SyncSnapshot
import dev.zerotermux.sync.SyncSnapshotOrigin

/**
 * The debug tools' mock-data examples for sync states that only a real run produces: a paused
 * conflict choice and the pre-overwrite backup list. Ids carry the `example-` prefix so they
 * can never be mistaken for stored data; the dialogs and rows render exactly as with real
 * content and their answers go nowhere.
 */
internal object SyncExamples {

    fun conflictRequest(): SyncConflictRequest = SyncConflictRequest(
        conflicts = listOf(
            SyncConflict(
                key = "example-hosts",
                section = SyncSection.Hosts,
                kindLabel = R.string.sync_section_hosts,
                name = "example-server",
                localDeleted = false,
                remoteDeleted = false,
            ),
            SyncConflict(
                key = "example-appearance",
                section = SyncSection.Settings,
                kindLabel = R.string.sync_item_appearance,
                name = null,
                localDeleted = true,
                remoteDeleted = false,
            ),
            SyncConflict(
                key = "example-key",
                section = SyncSection.Keys,
                kindLabel = R.string.sync_section_keys,
                name = "example_key",
                localDeleted = false,
                remoteDeleted = true,
            ),
        ),
        sections = listOf(SyncSection.Hosts, SyncSection.Settings, SyncSection.Keys),
    )

    fun snapshots(): List<SyncSnapshot> {
        val now = System.currentTimeMillis()
        return listOf(
            SyncSnapshot(
                id = "example-remote",
                at = now - 3_600_000,
                origin = SyncSnapshotOrigin.Remote,
                sections = listOf(SyncSection.Hosts, SyncSection.Settings),
            ),
            SyncSnapshot(
                id = "example-local",
                at = now - 86_400_000,
                origin = SyncSnapshotOrigin.Local,
                sections = listOf(SyncSection.Keys),
            ),
        )
    }
}
