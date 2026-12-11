package dev.zerotermux.app

import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Debug-tool switches that put failure surfaces with a "Send report" entry on screen while
 * example data is on, so each one can be checked without making the real thing fail.
 */
internal object ReportExamples {
    /** The sync page shows its last run as failed with a service error. */
    val syncServiceError = MutableStateFlow(false)

    /** The environment list shows the unreadable-records notice. */
    val recordsUnreadable = MutableStateFlow(false)
}
