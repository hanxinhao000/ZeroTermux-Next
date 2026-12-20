package com.termux.shared.zerotermux;

import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.FileNotFoundException;
import java.util.ArrayList;
import java.util.List;

/**
 * The plugin side of the file hand-over between an environment and the official Termux plugins
 * (doc/runtime.md, "Termux 文件转交"). Plugins are signed with the main app's key and run apart
 * from the environment, so they never open an environment path themselves: the main app turns
 * each path extra into a content URI it grants to this plugin for that file, and this class
 * opens the URI.
 *
 * Copied into the plugins' sources by the patch step (TP-PIPE). Needs
 * {@code <uses-permission android:name="dev.zerotermux.permission.PLUGIN_FILES" />} in the
 * plugin's manifest; the main app refuses the release report and the directory listing without
 * it.
 */
public final class ZeroTermuxFiles {

    /** The main app's package. */
    public static final String MAIN_PACKAGE = "dev.zerotermux";

    /** The provider authority is {@link #MAIN_PACKAGE} followed by this suffix. */
    public static final String PROVIDER_SUFFIX = ".pluginfiles";

    /** The signature permission every hand-over goes through. */
    public static final String PERMISSION = "dev.zerotermux.permission.PLUGIN_FILES";

    /** Sent explicitly to the main app once a granted file is open. */
    public static final String RELEASE_ACTION = "dev.zerotermux.action.FILE_RELEASE";

    /** The lease token every brokered command carries; the release report returns it. */
    public static final String LEASE_EXTRA = "dev.zerotermux.FILE_LEASE";

    /** Sent explicitly to the main app after the device boots; it runs the boot scripts. */
    public static final String BOOT_SCRIPTS_ACTION = "dev.zerotermux.action.BOOT_SCRIPTS";

    private ZeroTermuxFiles() {
    }

    /** Opens, for reading, the file the main app granted in {@code extra} of {@code intent}. */
    public static ParcelFileDescriptor openForRead(Context context, Intent intent, String extra)
            throws FileNotFoundException {
        return open(context, intent, extra, "r");
    }

    /** Opens, for writing (created or truncated), the file the main app granted in {@code extra}. */
    public static ParcelFileDescriptor openForWrite(Context context, Intent intent, String extra)
            throws FileNotFoundException {
        return open(context, intent, extra, "w");
    }

    /**
     * The names of the regular files in one of the default environment's script directories:
     * {@code shortcuts}, {@code shortcut-tasks}, {@code tasker} or {@code boot}. Sorted by name;
     * empty when the main app has no default Termux environment.
     */
    public static List<String> listDirectory(Context context, String which) {
        Uri uri = Uri.parse("content://" + MAIN_PACKAGE + PROVIDER_SUFFIX + "/" + which);
        List<String> names = new ArrayList<>();
        try (Cursor cursor = context.getContentResolver().query(
                uri, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor == null) return names;
            int column = cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME);
            while (cursor.moveToNext()) {
                names.add(cursor.getString(column));
            }
        }
        return names;
    }

    private static ParcelFileDescriptor open(Context context, Intent intent, String extra, String mode)
            throws FileNotFoundException {
        String value = intent.getStringExtra(extra);
        if (value == null) {
            throw new FileNotFoundException("No file was passed in " + extra);
        }
        Uri uri = Uri.parse(value);
        if (!"content".equals(uri.getScheme())) {
            // The main app rewrites every path extra it brokers; a plain path here means the
            // command did not come through it, and opening it would bypass the grant.
            throw new IllegalArgumentException("Extra " + extra + " was not granted by the main app");
        }
        ParcelFileDescriptor descriptor = context.getContentResolver().openFileDescriptor(uri, mode);
        if (descriptor == null) {
            throw new FileNotFoundException(value);
        }
        // The descriptor keeps the file open after the grant is revoked, so the main app can
        // drop the grant now rather than when the lease times out.
        release(context, intent);
        return descriptor;
    }

    private static void release(Context context, Intent intent) {
        String lease = intent.getStringExtra(LEASE_EXTRA);
        if (lease == null) return;
        context.sendBroadcast(new Intent(RELEASE_ACTION)
                .setPackage(MAIN_PACKAGE)
                .putExtra(LEASE_EXTRA, lease));
    }
}
