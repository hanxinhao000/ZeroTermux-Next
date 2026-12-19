package dev.zerotermux.app

import android.app.Application
import dev.zerotermux.common.CrashGuard
import java.io.File

/**
 * Every process start passes here before an activity, service or receiver runs — a launch,
 * the boot receiver, a scheduled plugin task — so the previous process's exit is judged
 * before anything can set marks of its own, and an automatic repair session is on before
 * any backend reads [dev.zerotermux.common.RepairMode].
 */
internal class ZeroTermuxApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashGuard.install(File(filesDir, CrashGuard.DIRECTORY))
    }
}
