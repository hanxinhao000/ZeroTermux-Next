package dev.zerotermux.files.data

import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import android.webkit.MimeTypeMap
import dev.zerotermux.files.SEND_ACTION
import dev.zerotermux.files.TermuxOpenOutcome
import dev.zerotermux.files.TermuxOpenPlan
import dev.zerotermux.files.TermuxOpenRejection
import dev.zerotermux.files.planTermuxOpen

private const val TAG = "TermuxOpenReceiver"

/** The broadcast `termux-open` and `xdg-open` send: open a link, or share a file of the Termux environment. */
internal class TermuxOpenReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val data = intent.data
        val access = TermuxFileAccess.default(context)
        val outcome = planTermuxOpen(
            action = intent.action,
            data = data?.toString(),
            scheme = data?.scheme,
            path = data?.let(::pathWithFragment),
            contentType = intent.getStringExtra("content-type"),
            chooser = intent.getBooleanExtra("chooser", false),
            mimeForExtension = { MimeTypeMap.getSingleton().getMimeTypeFromExtension(it) },
            isReadableFile = { path -> access?.hostFile(path)?.let { it.isFile && it.canRead() } == true },
        )
        when (outcome) {
            is TermuxOpenOutcome.Rejected -> Log.e(TAG, rejectionText(outcome.reason, data))
            is TermuxOpenOutcome.Launch -> start(context, outcome.plan)
        }
    }

    private fun start(context: Context, plan: TermuxOpenPlan) {
        var open = Intent(plan.action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val file = plan.filePath
        if (file != null) {
            val uri = Uri.Builder().scheme("content").authority("${context.packageName}.files").path(file).build()
            open.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (plan.action == SEND_ACTION) {
                open.putExtra(Intent.EXTRA_STREAM, uri).setType(plan.type)
            } else {
                open.setDataAndType(uri, plan.type)
            }
            if (plan.chooser) {
                open = Intent.createChooser(open, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        } else if (plan.action == SEND_ACTION) {
            open.putExtra(Intent.EXTRA_TEXT, plan.text)
        } else {
            open.setDataAndType(Uri.parse(plan.data), plan.type)
        }
        try {
            context.startActivity(open)
        } catch (_: ActivityNotFoundException) {
            Log.e(TAG, "No app handles the url ${plan.data ?: plan.filePath}")
        }
    }

    /** `#` is legal in a file name, so the part after it belongs to the path. */
    private fun pathWithFragment(uri: Uri): String? =
        uri.path?.let { path -> uri.fragment?.let { "$path#$it" } ?: path }

    private fun rejectionText(reason: TermuxOpenRejection, data: Uri?): String = when (reason) {
        TermuxOpenRejection.NoData -> "Called without intent data"
        TermuxOpenRejection.NoPath -> "filePath is null or empty"
        TermuxOpenRejection.NotReadableFile -> "Not a readable file: '${data?.path}'"
    }
}
