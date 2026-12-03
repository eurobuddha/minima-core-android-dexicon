package com.eurobuddha.dexicon.update;

import java.io.File;

/**
 * The update's lifecycle, free of Android so the JVM tests can hold it down (2.2.141). {@link Updater} owns the only
 * instance and calls every method under its own lock.
 *
 * The verified APK is KEPT until the update succeeds or the user says "Not now": a cancelled Android prompt, a failed
 * install or a timeout never costs a ~140 MB re-download. While an install is being prepared or is with Android, the file
 * is "held" - out of {@link #ready} - so nothing can offer it a second time over an install already committing (2.2.140
 * showed a second restart confirm whose "Not now" cancelled nothing).
 */
final class UpdateState {
    File ready;                   // verified APK on offer
    UpdateCheck.Row readyFor;
    boolean askRestart;           // the restart confirm should be shown for `ready`
    File held;                    // the APK an install is using
    UpdateCheck.Row heldFor;
    boolean downloading, preparing;   // preparing: writing the session
    int sessionId = -1;

    /** The row whose restart confirm is due, or null. Never while an install is being prepared or is with Android. */
    UpdateCheck.Row readyRow() {
        return ready != null && askRestart && !preparing && sessionId < 0 && !downloading ? readyFor : null;
    }

    boolean hasReady() { return ready != null; }

    /** A verified download landed (or an existing one for the same row was found): ask about the restart. */
    void verified(File apk, UpdateCheck.Row row) { ready = apk; readyFor = row; askRestart = true; }

    /** The confirm is on screen: don't raise it again from a later state change. */
    void confirmShown() { askRestart = false; }

    /** "Try again" after a failure, or "Download & install" for a row already verified. */
    boolean retry(UpdateCheck.Row row) {
        if (ready == null || readyFor == null || row == null || readyFor.versionCode != row.versionCode || !readyFor.sha256.equals(row.sha256) || !ready.isFile()) return false;
        askRestart = true;
        return true;
    }

    /** "Install and restart": take the file out of the offer. Null when there is nothing to install or one is under way. */
    File beginInstall() {
        if (ready == null || preparing || sessionId >= 0 || downloading) return null;
        held = ready; heldFor = readyFor;
        ready = null; readyFor = null; askRestart = false;
        preparing = true;
        return held;
    }

    /** The session exists and is about to be committed; results for {@code id} are now expected. */
    void sessionOpened(int id) { sessionId = id; }

    /** Return a verified download to the offer after a failed or declined install. */
    void failed() {
        if (held != null && held.isFile()) { ready = held; readyFor = heldFor; }
        held = null; heldFor = null;
        preparing = false; sessionId = -1; askRestart = false;
    }

    boolean finished(int id, boolean success) {
        if (id < 0 || id != sessionId) return false;
        if (success) {
            sessionId = -1; preparing = false; held = null; heldFor = null;
        } else failed();
        return true;
    }

    /** The verified file is dropped ("Not now"). Returns it for deletion. */
    File discard() {
        File f = ready;
        ready = null; readyFor = null; askRestart = false;
        return f;
    }

    /** Files in the update cache directory that nothing refers to (a download from before a process death). */
    boolean inUse(File f) { return f.equals(ready) || f.equals(held) || downloading; }
}
