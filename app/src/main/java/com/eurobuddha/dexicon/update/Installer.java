package com.eurobuddha.dexicon.update;

import static com.eurobuddha.dexicon.R.string.*;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;


import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;

/** Android install sessions require explicit user confirmation and report cancellation and failures. */
final class Installer {

    /** Includes time spent reading Android’s confirmation dialog. */
    static final long TIMEOUT_MS = 5 * 60_000L;

    private Installer() {}

    /** Android 8+ requires a per-app "install unknown apps" grant before we can install at all (minSdk is 28). */
    static boolean canInstall(Context ctx) {
        return ctx.getPackageManager().canRequestPackageInstalls();
    }

    /** Send the user to this app's "install unknown apps" toggle. */
    static void requestPermission(Activity act) {
        try {
            act.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + act.getPackageName())));
        } catch (Exception e) {
            try { act.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)); }
            catch (Exception ignored) { /* no such settings screen: the next tap explains again */ }
        }
    }

    /**
     * Stream the APK into a session we own, NOT yet committed. Returns the
     * session id, or -1 if it could not be created or written - nothing is left behind.
     */
    static int write(Context ctx, File apk) {
        PackageInstaller pi = ctx.getPackageManager().getPackageInstaller();
        int sessionId = -1;
        PackageInstaller.Session session = null;
        try {
            PackageInstaller.SessionParams params =
                    new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
            params.setAppPackageName(ctx.getPackageName());
            params.setSize(apk.length());
            // An app updating itself may be allowed to skip the confirmation on 12+. Never here: the user sees Android's own.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED);
            sessionId = pi.createSession(params);
            session = pi.openSession(sessionId);
            try (InputStream in = new FileInputStream(apk);
                 OutputStream out = session.openWrite("apk", 0, apk.length())) {
                byte[] buf = new byte[65536];
                for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
                session.fsync(out);
            }
            return sessionId;
        } catch (Exception e) {
            // Never leave a half-written session behind - it occupies space and confuses a later retry.
            abandon(ctx, sessionId);
            return -1;
        } finally {
            if (session != null) try { session.close(); } catch (Exception ignored) { /* already closed */ }
        }
    }

    /** Commit a written session; the outcome arrives at {@link InstallReceiver}. False (and abandoned) if it cannot. */
    static boolean commit(Context ctx, int sessionId) {
        try (PackageInstaller.Session session = ctx.getPackageManager().getPackageInstaller().openSession(sessionId)) {
            Intent callback = new Intent(ctx, InstallReceiver.class)
                    .setAction(InstallReceiver.ACTION_RESULT)
                    .setPackage(ctx.getPackageName())
                    .putExtra(InstallReceiver.EXTRA_SESSION, sessionId);
            // FLAG_MUTABLE is required: the installer fills EXTRA_STATUS and friends into this intent.
            int flags = PendingIntent.FLAG_UPDATE_CURRENT
                    | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ? PendingIntent.FLAG_MUTABLE : 0);
            session.commit(PendingIntent.getBroadcast(ctx, sessionId, callback, flags).getIntentSender());
            return true;
        } catch (Exception e) {
            abandon(ctx, sessionId);
            return false;
        }
    }

    /** True while Android is doing work on the session (installing it after the user confirmed). */
    static boolean active(Context ctx, int sessionId) {
        try {
            PackageInstaller.SessionInfo info = ctx.getPackageManager().getPackageInstaller().getSessionInfo(sessionId);
            return info != null && info.isActive();
        } catch (RuntimeException gone) { return false; }
    }

    /** Abandon a session we own. Safe with -1 or an already-finished id. */
    static void abandon(Context ctx, int sessionId) {
        if (sessionId < 0) return;
        try { ctx.getPackageManager().getPackageInstaller().abandonSession(sessionId); }
        catch (Exception ignored) { /* already finished */ }
    }

    /** A human sentence for a {@link PackageInstaller} status. */
    static CharSequence describe(Context ctx, int status, String message) {
        switch (status) {
            case PackageInstaller.STATUS_FAILURE_ABORTED:      return ctx.getString(l10n_update_install_cancelled);
            case PackageInstaller.STATUS_FAILURE_BLOCKED:      return ctx.getString(l10n_update_install_blocked);
            case PackageInstaller.STATUS_FAILURE_CONFLICT:     return ctx.getString(l10n_update_install_conflict);
            case PackageInstaller.STATUS_FAILURE_INCOMPATIBLE: return ctx.getString(l10n_update_install_incompatible);
            case PackageInstaller.STATUS_FAILURE_INVALID:      return ctx.getString(l10n_update_install_invalid);
            case PackageInstaller.STATUS_FAILURE_STORAGE:      return ctx.getString(l10n_update_install_storage);
            default:
                return message == null || message.isEmpty() ? ctx.getString(l10n_update_install_failed)
                        : ctx.getString(l10n_update_install_failed_because, message);
        }
    }
}
