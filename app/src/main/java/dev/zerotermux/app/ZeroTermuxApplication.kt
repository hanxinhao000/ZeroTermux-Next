package dev.zerotermux.app

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Process
import dev.zerotermux.common.CrashGuard
import java.io.File

/**
 * Every process start passes here before an activity, service or receiver runs — a launch,
 * the boot receiver, a scheduled plugin task — so the previous process's exit is judged
 * before anything can set marks of its own, and an automatic repair session is on before
 * any backend reads [dev.zerotermux.common.RepairMode].
 */
internal class ZeroTermuxApplication : Application() {
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        // A verified full data package waits to be switched in; nothing may open the data first.
        if (!isolatedProcess()) FullBackupStartup.switchData(base)
    }

    override fun onCreate() {
        super.onCreate()
        // The plugin JS engine's isolated process can read none of the app's files and runs
        // nothing the crash guard watches; its exits are not the app's.
        if (isolatedProcess()) return
        FullBackupStartup.finish(this)
        CrashGuard.install(File(filesDir, CrashGuard.DIRECTORY))
        // A Termux environment's am socket has to come up whatever started the process: a
        // RUN_COMMAND, a boot script or a widget task runs commands that talk to it (termux-api's
        // clients, termux-open) without any activity ever having been created.
        AppTermuxAm.ensureStarted(this)
    }

    private fun isolatedProcess(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Process.isIsolated()
        } else {
            // Process.isIsolated() arrived in API 28; isolated processes get uids from this range.
            Process.myUid() % PER_USER_UID_RANGE in FIRST_ISOLATED_UID..LAST_ISOLATED_UID
        }

    private companion object {
        const val PER_USER_UID_RANGE = 100_000
        const val FIRST_ISOLATED_UID = 99_000
        const val LAST_ISOLATED_UID = 99_999
    }
}
