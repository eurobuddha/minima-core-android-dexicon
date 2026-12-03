package com.eurobuddha.dexicon.update;

import static com.eurobuddha.dexicon.R.string.*;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.os.Build;


/** Receives the result of our own install session and opens Android’s required confirmation. */
public class InstallReceiver extends BroadcastReceiver {

    static final String ACTION_RESULT = "com.eurobuddha.dexicon.UPDATE_INSTALL_RESULT";
    static final String EXTRA_SESSION = "dexicon.update.session";

    @Override public void onReceive(Context ctx, Intent intent) {
        if (intent == null) return;
        int sessionId = intent.getIntExtra(EXTRA_SESSION, -1);
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        String message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);

        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            // Android's own confirmation. Launch it; the real result comes back here afterwards. If it cannot be launched,
            // that is itself a terminal failure - said, never a wait for a dialog that never appeared.
            Intent confirm = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                    ? intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class)
                    : intent.<Intent>getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm != null) {
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try { ctx.startActivity(confirm); return; }
                catch (Exception e) { /* fall through to the failure below */ }
            }
            Installer.abandon(ctx, sessionId);
            Updater.installFinished(ctx, sessionId, ctx.getString(l10n_update_install_no_confirm));
            return;
        }

        if (status == PackageInstaller.STATUS_SUCCESS) {
            Updater.installFinished(ctx, sessionId, null);
            return;
        }

        // Any other status is terminal; abandoning a finished id is harmless and guards the paths where it is not.
        Installer.abandon(ctx, sessionId);
        Updater.installFinished(ctx, sessionId, Installer.describe(ctx, status, message));
    }
}
