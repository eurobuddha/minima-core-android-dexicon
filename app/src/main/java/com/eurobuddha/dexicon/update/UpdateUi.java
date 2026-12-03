package com.eurobuddha.dexicon.update;

import static com.eurobuddha.dexicon.R.string.*;

import android.app.Activity;
import android.app.ProgressDialog;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;


import java.util.ArrayList;
import java.util.List;

/** Standalone host for the version buttons and the verified Android install flow. */
public final class UpdateUi implements Updater.Listener {

    private final Activity act;
    private final java.util.Set<TextView> buttons = java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>());
    private boolean started;
    private AlertDialog offer, restart, failure;
    private ProgressDialog progress, preparing;

    public UpdateUi(Activity act) { this.act = act; }

    public void bind(TextView pill) {
        buttons.add(pill);
        int touch = Math.round(48 * act.getResources().getDisplayMetrics().density);
        pill.setMinHeight(touch);
        pill.setOnClickListener(v -> pillTapped());
        renderButton(pill, Updater.offer(act));
    }

    public void onStart() {
        Updater.addListener(this);
        started = true;
        Updater.resumeAfterPermission(act);   // back from "install unknown apps" (survives a process death)
        Updater.checkIfDue(act);
        onUpdateChanged();
    }

    public void onStop() { started = false; Updater.removeListener(this); }

    public void onDestroy() {
        Updater.removeListener(this);
        for (android.app.Dialog d : new android.app.Dialog[]{offer, restart, failure, progress, preparing}) if (d != null) d.dismiss();
        if (restart != null && Updater.canRetry()) Updater.retry();
        restart = null;
    }

    /** The overflow menu's "Check for updates": always reports the outcome (the automatic check never does). */
    public void checkNow() {
        Toast.makeText(act, act.getString(l10n_update_checking), Toast.LENGTH_SHORT).show();
        Updater.check(act, ok -> {
            if (!started || act.isFinishing() || act.isDestroyed()) return;
            UpdateCheck.Row row = Updater.offer(act);
            if (row != null) showOffer(row);
            else Toast.makeText(act, ok ? act.getString(l10n_update_up_to_date, UpdateCheck.displayVersion(Updater.installedName(act)))
                    : act.getString(l10n_update_check_failed), Toast.LENGTH_LONG).show();
        });
    }

    private void pillTapped() {
        if (Updater.downloading() || Updater.installing()) return;   // its own dialog is showing / Android has it
        UpdateCheck.Row row = Updater.offer(act);
        if (row != null) showOffer(row);
        else checkNow();
    }

    private void render() {
        UpdateCheck.Row row = Updater.offer(act);
        for (TextView button : buttons) renderButton(button, row);
    }

    private void renderButton(TextView pill, UpdateCheck.Row row) {
        if (Updater.downloading()) pill.setText(act.getString(l10n_update_pill_downloading, String.valueOf(Math.max(0, Updater.percent()))));
        else if (row != null) pill.setText(act.getString(l10n_update_pill, row.version));
        else pill.setText("v" + Updater.installedName(act));
        pill.setContentDescription(act.getString(l10n_update_check_action) + " · " + pill.getText());
    }

    @Override public void onUpdateChanged() {
        if (!started || act.isFinishing() || act.isDestroyed()) return;
        render();
        if (Updater.downloading()) showProgress();
        else if (progress != null) { progress.dismiss(); progress = null; }
        showPreparing(Updater.preparing());
        CharSequence error = Updater.takeError();
        if (error != null) showFailure(error);
        UpdateCheck.Row ready = Updater.readyRow();
        if (ready != null && restart == null) confirmRestart(ready);
    }

    /** A failure. With the verified file still kept, "Try again" goes straight back to the restart confirm. */
    private void showFailure(CharSequence error) {
        if (failure != null) failure.dismiss();
        AlertDialog.Builder b = new AlertDialog.Builder(act)
                .setTitle(act.getString(l10n_update_failed_title))
                .setMessage(error);
        if (Updater.canRetry()) {
            b.setPositiveButton(act.getString(l10n_update_try_again), (d, w) -> Updater.retry())
             .setNegativeButton(act.getString(l10n_update_not_now), (d, w) -> { Updater.discardReady(); render(); });
        } else b.setPositiveButton(android.R.string.ok, null);
        failure = b.show();
    }

    private void showOffer(UpdateCheck.Row row) {
        if (offer != null && offer.isShowing()) return;
        offer = new AlertDialog.Builder(act)
                .setTitle(act.getString(l10n_update_title))
                .setMessage(offerText(row, row.size > 0 ? UpdateCheck.megabytes(row.size) : act.getString(l10n_update_size_checking)))
                .setPositiveButton(act.getString(l10n_update_download), (d, w) -> startDownload(row))
                .setNegativeButton(act.getString(l10n_update_later), null)
                .show();
        selectable(offer);
        if (row.size <= 0) {   // the catalogue carries no size today: ask the server, show it when known
            AlertDialog shown = offer;
            new Thread(() -> {
                long size = Updater.remoteSize(row.file);
                act.runOnUiThread(() -> {
                    if (shown.isShowing()) shown.setMessage(offerText(row, size > 0 ? UpdateCheck.megabytes(size)
                            : act.getString(l10n_update_size_unknown)));
                });
            }, "update-size").start();
        }
    }

    private CharSequence offerText(UpdateCheck.Row row, String size) {
        return act.getString(l10n_update_offer_body, row.version, Updater.installedName(act), size, row.sha256,
                row.description.isEmpty() ? "-" : row.description);
    }

    private void startDownload(UpdateCheck.Row row) {
        if (!Installer.canInstall(act)) {
            new AlertDialog.Builder(act)
                    .setTitle(act.getString(l10n_update_permission_title))
                    .setMessage(act.getString(l10n_update_permission_body))
                    .setPositiveButton(act.getString(l10n_update_open_settings), (d, w) -> {
                        Updater.awaitPermission(act, row);
                        Installer.requestPermission(act);
                    })
                    .setNegativeButton(act.getString(android.R.string.cancel), null)
                    .show();
            return;
        }
        Updater.download(act, row);
    }

    @SuppressWarnings("deprecation")   // ProgressDialog, as MainActivity's own shutdown dialog
    private void showProgress() {
        if (progress == null) {
            progress = new ProgressDialog(act);
            progress.setProgressStyle(ProgressDialog.STYLE_HORIZONTAL);
            progress.setTitle(act.getString(l10n_update_downloading_title));
            progress.setMessage(act.getString(l10n_update_downloading_body));
            progress.setMax(100);
            progress.setCancelable(false);
            progress.setButton(ProgressDialog.BUTTON_NEGATIVE, act.getString(android.R.string.cancel), (d, w) -> Updater.cancelDownload());
            progress.show();
        }
        int pct = Updater.percent();
        progress.setIndeterminate(pct < 0);
        if (pct >= 0) progress.setProgress(pct);
    }

    /** "Install and restart" was tapped: the install session is being prepared. */
    @SuppressWarnings("deprecation")
    private void showPreparing(boolean on) {
        if (on && preparing == null) {
            preparing = new ProgressDialog(act);
            preparing.setProgressStyle(ProgressDialog.STYLE_SPINNER);
            preparing.setIndeterminate(true);
            preparing.setMessage(act.getString(l10n_update_preparing));
            preparing.setCancelable(false);
            preparing.show();
        } else if (!on && preparing != null) { preparing.dismiss(); preparing = null; }
    }

    /** Show any open Dexicon work before the Android install prompt. */
    private void confirmRestart(UpdateCheck.Row row) {
        Updater.confirmShown();   // asked once; a later state change must not raise it again
        // Read the trading databases away from the UI thread;
        // "Not now" works throughout.
        restart = new AlertDialog.Builder(act)
                .setTitle(act.getString(l10n_update_restart_title))
                .setMessage(act.getString(l10n_update_inflight_reading))
                .setCancelable(false)
                .setNegativeButton(act.getString(l10n_update_not_now), (d, w) -> { restart = null; Updater.discardReady(); render(); })
                .show();
        final AlertDialog reading = restart;
        new Thread(() -> {
            List<CharSequence> lines = inFlight();
            act.runOnUiThread(() -> {
                if (restart != reading) return;   // declined meanwhile, or the screen went away
                reading.dismiss();
                if (act.isFinishing() || act.isDestroyed()) { restart = null; return; }
                StringBuilder text = new StringBuilder(act.getString(l10n_update_restart_body, row.version));
                if (!lines.isEmpty()) {
                    text.append("\n\n").append(act.getString(l10n_update_inflight_header));
                    for (CharSequence line : lines) text.append("\n• ").append(line);
                    text.append("\n\n").append(act.getString(l10n_update_inflight_advice));
                }
                restart = new AlertDialog.Builder(act)
                        .setTitle(act.getString(l10n_update_restart_title))
                        .setMessage(text)
                        .setCancelable(false)
                        .setPositiveButton(act.getString(l10n_update_install_now), (d, w) -> { restart = null; Updater.install(act); })
                        .setNegativeButton(act.getString(l10n_update_not_now), (d, w) -> { restart = null; Updater.discardReady(); render(); })
                        .show();
            });
        }, "update-inflight").start();
    }

    private List<CharSequence> inFlight() {
        List<CharSequence> lines = new ArrayList<>();
        try {
            String positions = com.eurobuddha.dexicon.account.LegacyPositions.describeAny(act);
            if (positions != null) lines.add(positions);
            android.content.SharedPreferences doors = act.getSharedPreferences("dexicon_doors", Activity.MODE_PRIVATE);
            if (doors.getBoolean("auto_publish", false) || doors.getBoolean("otc_auto", false))
                lines.add(act.getString(l10n_update_inflight_dexicon_offers));
        } catch (RuntimeException unreadable) {
            lines.add(act.getString(l10n_update_inflight_apps_unknown));
        }
        return lines;
    }

    /** The sha256 (and everything else) can be selected and copied whole from the dialog. */
    private static void selectable(AlertDialog d) {
        TextView message = d.findViewById(android.R.id.message);
        if (message != null) message.setTextIsSelectable(true);
    }
}
