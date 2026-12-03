package com.eurobuddha.dexicon.update;

import static com.eurobuddha.dexicon.R.string.*;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Handler;
import android.os.Looper;


import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/** Checks the store while Dexicon is open. Downloads and installation each require a user action. */
public final class Updater {
    private Updater() {}

    public interface Listener { void onUpdateChanged(); }

    /** Every app we publish is signed with this certificate (same constant as apks/pandaapps PackageUtil). */
    static final String FAMILY_CERT_SHA256 = "eca1383c9d27683a281fbe6355356267877dc2dd14d963d7cc289ca0700e517f";
    private static final String PREFS = "app_update";
    /** With no size from the row or the server, a download larger than this is not a Dexicon update. */
    private static final long UNKNOWN_SIZE_CAP = 512L * 1024 * 1024;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final CopyOnWriteArrayList<Listener> LISTENERS = new CopyOnWriteArrayList<>();

    private static final UpdateState state = new UpdateState();
    private static boolean checking;
    private static final List<Consumer<Boolean>> checkWaiters = new ArrayList<>();
    private static volatile boolean cancelled;
    private static int percent = -1;
    private static CharSequence error;         // last download/install failure, shown once

    public static void addListener(Listener l) { LISTENERS.addIfAbsent(l); }
    public static void removeListener(Listener l) { LISTENERS.remove(l); }
    private static void changed() { MAIN.post(() -> { for (Listener l : LISTENERS) l.onUpdateChanged(); }); }

    private static SharedPreferences prefs(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }
    private static File dir(Context c) { return new File(c.getCacheDir(), "update"); }

    public static long installedCode(Context c) {
        try {
            PackageInfo pi = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            return pi.getLongVersionCode();
        } catch (PackageManager.NameNotFoundException impossible) { return Long.MAX_VALUE; }   // never offer blind
    }

    public static String installedName(Context c) {
        try { return c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName; }
        catch (PackageManager.NameNotFoundException impossible) { return ""; }
    }

    /** The remembered offer, or null - re-checked against what is installed NOW, so an installed update stops showing. */
    public static synchronized UpdateCheck.Row offer(Context c) {
        SharedPreferences p = prefs(c);
        long code = p.getLong("versionCode", 0);
        if (code <= installedCode(c)) return null;
        String feed = p.getString("row", null);
        UpdateCheck.Row row = feed == null ? null : UpdateCheck.pick(feed, c.getPackageName(), installedCode(c));
        return row != null && row.versionCode == code ? row : null;
    }

    public static synchronized boolean downloading() { return state.downloading; }
    public static synchronized int percent() { return percent; }
    /** Writing the Android install session: the UI shows that it is happening. */
    public static synchronized boolean preparing() { return state.preparing; }
    public static synchronized boolean installing() { return state.preparing || state.sessionId >= 0; }
    /** The verified APK's row, when its restart confirm is due (never while an install is being prepared or is with Android). */
    public static synchronized UpdateCheck.Row readyRow() {
        if (state.ready != null && !state.ready.isFile()) state.discard();
        return state.readyRow();
    }
    /** A verified APK is kept (after a failure): the failure dialog can offer "Try again". */
    public static synchronized boolean canRetry() { return state.hasReady() && state.ready.isFile(); }
    public static synchronized void confirmShown() { state.confirmShown(); }
    public static void retry() {
        synchronized (Updater.class) { if (!state.retry(state.readyFor)) return; }
        changed();
    }
    /** The last failure, once (the UI shows it and it is gone). */
    public static synchronized CharSequence takeError() { CharSequence e = error; error = null; return e; }

    /** The automatic check: at most every 6 hours (a clock moved backwards counts as due), silent on failure. Also drops
     *  update files nothing refers to any more (a download from before the process ended). */
    public static void checkIfDue(Context c) {
        synchronized (Updater.class) {
            File[] files = dir(c).listFiles();
            if (files != null) for (File f : files) if (!state.inUse(f)) f.delete();
        }
        long last = prefs(c).getLong("checkedAt", 0), now = System.currentTimeMillis();
        if (now - last >= UpdateCheck.CHECK_EVERY_MS || last > now) check(c, null);
    }

    /** Read the catalogue in the background. {@code done} (main thread, may be null) gets true when the catalogue was read.
     *  A check already running is joined, not refused: a manual check during the automatic one gets its real answer. */
    public static void check(Context any, Consumer<Boolean> done) {
        Context c = any.getApplicationContext();
        synchronized (Updater.class) {
            if (done != null) checkWaiters.add(done);
            if (checking) return;
            checking = true;
        }
        new Thread(() -> {
            boolean ok = false;
            try {
                String feed = new String(fetch(UpdateCheck.FEED), StandardCharsets.UTF_8);
                new org.json.JSONObject(feed).getJSONArray("apps");  // a malformed response is a failed check
                UpdateCheck.Row row = UpdateCheck.pick(feed, c.getPackageName(), installedCode(c));
                // Only the chosen row is kept (as a one-row feed, re-validated by the same rules on every read).
                String keep = row == null ? null : "{\"apps\":[" + rowJson(feed, c.getPackageName(), row) + "]}";
                prefs(c).edit().putLong("checkedAt", System.currentTimeMillis())
                        .putLong("versionCode", row == null ? 0 : row.versionCode).putString("row", keep).apply();
                ok = true;
            } catch (Exception e) {
                android.util.Log.w("DexiconUpdater", "Update check failed: " + e);
            }
            List<Consumer<Boolean>> waiting;
            synchronized (Updater.class) {
                checking = false;
                waiting = new ArrayList<>(checkWaiters);
                checkWaiters.clear();
            }
            final boolean result = ok;
            MAIN.post(() -> { for (Consumer<Boolean> w : waiting) w.accept(result); });
            changed();
        }, "update-check").start();
    }

    /** The catalogue's own JSON for the chosen row (so a restart re-reads exactly what was offered). */
    private static String rowJson(String feed, String pkg, UpdateCheck.Row row) throws org.json.JSONException {
        org.json.JSONArray apps = new org.json.JSONObject(feed).getJSONArray("apps");
        for (int i = 0; i < apps.length(); i++) {
            org.json.JSONObject o = apps.optJSONObject(i);
            if (o != null && pkg.equals(o.optString("packageId")) && row.sha256.equalsIgnoreCase(o.optString("sha256").trim())
                    && row.file.equals(o.optString("file")) && o.optLong("versionCode") == row.versionCode) return o.toString();
        }
        throw new org.json.JSONException("chosen row vanished");
    }

    // ---- "install unknown apps": the user's "download" survives the trip to Settings, and a process death ----

    public static void awaitPermission(Context c, UpdateCheck.Row row) {
        prefs(c).edit().putLong("awaitPermission", row.versionCode).apply();
    }

    /** Back on screen: if the user went to grant the install permission for an offer, start that download now. */
    public static void resumeAfterPermission(Context c) {
        long code = prefs(c).getLong("awaitPermission", 0);
        if (code == 0) return;
        prefs(c).edit().remove("awaitPermission").apply();   // once: granted or not, the next tap decides again
        UpdateCheck.Row row = offer(c);
        if (row != null && row.versionCode == code && Installer.canInstall(c)) download(c, row);
    }

    // ---- download ----

    /** Download and verify the offered update. Only ever started by the user's tap; a file already verified for this row
     *  is used again (no second download after a declined prompt). */
    public static void download(Context any, UpdateCheck.Row row) {
        Context c = any.getApplicationContext();
        File stale;
        synchronized (Updater.class) {
            if (state.retry(row)) { changed(); return; }
            if (state.downloading || state.preparing || state.sessionId >= 0) return;
            stale = state.discard();
            state.downloading = true; cancelled = false; percent = 0; error = null;
        }
        if (stale != null) stale.delete();
        changed();
        new Thread(() -> {
            File dir = dir(c);
            File part = new File(dir, c.getPackageName() + "-" + row.versionCode + ".apk.part");
            File done = new File(dir, c.getPackageName() + "-" + row.versionCode + ".apk");
            CharSequence failure = null;
            try {
                deleteAll(dir);
                if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("cache unavailable");
                HttpURLConnection con = open(row.file, "GET", 30_000);
                long total = con.getContentLengthLong(), got = 0;
                long expected = row.size > 0 ? row.size : total;
                long cap = expected > 0 ? Math.min(expected, UNKNOWN_SIZE_CAP) : UNKNOWN_SIZE_CAP;
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                try (InputStream in = con.getInputStream(); FileOutputStream out = new FileOutputStream(part)) {
                    byte[] buf = new byte[65536];
                    int lastPct = -2;
                    for (int n; (n = in.read(buf)) != -1; ) {
                        if (cancelled) throw new InterruptedException();
                        got += n;
                        if (got > cap) break;   // larger than the row / server said: stop now, refused as "size" below
                        out.write(buf, 0, n); md.update(buf, 0, n);
                        int pct = total > 0 ? (int) (got * 100 / total) : -1;
                        if (pct != lastPct) { lastPct = pct; synchronized (Updater.class) { percent = pct; } changed(); }
                    }
                    out.getFD().sync();
                } finally { con.disconnect(); }
                String why = got > cap ? "size" : UpdateCheck.verify(row, UpdateCheck.hex(md.digest()), got, total);
                if (why != null) failure = c.getString("sha256".equals(why) ? l10n_update_error_hash : l10n_update_error_size);
                else if ((failure = archiveProblem(c, part, row)) == null && !part.renameTo(done))
                    failure = c.getString(l10n_update_error_download, "rename");
            } catch (InterruptedException stop) {
                failure = c.getString(l10n_update_download_cancelled);
            } catch (Exception e) {
                failure = c.getString(l10n_update_error_download, e.getMessage() == null ? e.toString() : e.getMessage());
            }
            if (failure != null) { deleteAll(dir); android.util.Log.w("DexiconUpdater", "Update download failed: " + failure); }
            synchronized (Updater.class) {
                state.downloading = false; percent = -1;
                if (failure == null) state.verified(done, row); else error = failure;
            }
            changed();
        }, "update-download").start();
    }

    public static void cancelDownload() { cancelled = true; }

    /** "Not now": the verified file is dropped (it is ~140 MB of cache). */
    public static void discardReady() {
        File f;
        synchronized (Updater.class) { f = state.discard(); }
        if (f != null) f.delete();
        changed();
    }

    /** Submit the verified APK to Android. The connected node runs in its own app. */
    public static void install(Context any) {
        Context c = any.getApplicationContext();
        File apk;
        synchronized (Updater.class) {
            if (state.ready != null && !state.ready.isFile()) {
                state.discard();
                error = c.getString(l10n_update_error_file_gone);
                apk = null;
            } else apk = state.beginInstall();
        }
        changed();
        if (apk == null) return;
        new Thread(() -> {
            int id = Installer.write(c, apk);
            if (id >= 0) {
                synchronized (Updater.class) { state.sessionOpened(id); }
            }
            if (id < 0 || !Installer.commit(c, id)) {
                synchronized (Updater.class) {
                    state.failed();
                    error = c.getString(l10n_update_install_failed);
                }
            } else {
                synchronized (Updater.class) { state.preparing = false; }
                armTimeout(c, id);
            }
            changed();
        }, "dexicon-update-install").start();
    }

    private static void armTimeout(Context c, int id) { armTimeout(c, id, 2); }

    private static void armTimeout(Context c, int id, int extensions) {
        MAIN.postDelayed(() -> {
            boolean stillWaiting;
            synchronized (Updater.class) { stillWaiting = state.sessionId == id; }
            if (!stillWaiting) return;
            // Give an active Android install two more periods to finish before treating it as stalled.
            if (extensions > 0 && Installer.active(c, id)) { armTimeout(c, id, extensions - 1); return; }
            Installer.abandon(c, id);
            installFinished(c, id, c.getString(l10n_update_install_timeout));
        }, Installer.TIMEOUT_MS);
    }

    static void installFinished(Context c, int id, CharSequence failure) {
        synchronized (Updater.class) {
            if (!state.finished(id, failure == null)) return;
            error = failure;
        }
        changed();
    }

    // ---- network: https only, known hosts only, on every hop ----

    /** HEAD the file for its size (the catalogue rows carry no size today). -1 when unknown. Background thread only. */
    public static long remoteSize(String url) {
        try {
            HttpURLConnection con = open(url, "HEAD", 15_000);
            try { return con.getContentLengthLong(); } finally { con.disconnect(); }
        } catch (Exception e) { return -1; }
    }

    private static byte[] fetch(String url) throws IOException {
        HttpURLConnection con = open(url, "GET", 20_000);
        try (InputStream in = con.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            for (int n; (n = in.read(buf)) != -1; ) {
                out.write(buf, 0, n);
                if (out.size() > UpdateCheck.MAX_FEED_BYTES) throw new IOException("feed too large");
            }
            return out.toByteArray();
        } finally { con.disconnect(); }
    }

    /** Follows redirects BY HAND so every hop is checked (Java follows none across protocols anyway; this makes it explicit). */
    private static HttpURLConnection open(String start, String method, int readTimeoutMs) throws IOException {
        URL url = new URL(start);
        for (int hop = 0; hop <= 5; hop++) {
            if (!UpdateCheck.urlAllowed(url)) throw new IOException("refused " + url.getProtocol() + "://" + url.getHost());
            HttpURLConnection con = (HttpURLConnection) url.openConnection();
            con.setInstanceFollowRedirects(false);
            con.setRequestMethod(method);
            con.setConnectTimeout(15_000);
            con.setReadTimeout(readTimeoutMs);
            con.setRequestProperty("User-Agent", "Dexicon-Android-updater");
            int code = con.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = con.getHeaderField("Location");
                con.disconnect();
                if (loc == null) throw new IOException("redirect without a location");
                url = new URL(url, loc);
                continue;
            }
            if (code != 200) { con.disconnect(); throw new IOException("HTTP " + code); }
            return con;
        }
        throw new IOException("too many redirects");
    }

    // ---- the archive itself ----

    /** Null when the file is THIS app, at the offered versionCode, signed only by the Minima Family key (adapted from
     *  apks/pandaapps PackageUtil.archiveSignerProblem). Checked before Android is asked to install the file. */
    static CharSequence archiveProblem(Context c, File apk, UpdateCheck.Row row) {
        PackageManager pm = c.getPackageManager();
        PackageInfo pi = null;
        try { pi = pm.getPackageArchiveInfo(apk.getPath(), PackageManager.GET_SIGNING_CERTIFICATES); } catch (Exception ignored) { }
        Signature[] sigs = pi != null && pi.signingInfo != null ? pi.signingInfo.getApkContentsSigners() : null;
        if (sigs == null || sigs.length == 0) {   // some releases leave signingInfo empty for archives
            try {
                @SuppressWarnings("deprecation") PackageInfo old = pm.getPackageArchiveInfo(apk.getPath(), PackageManager.GET_SIGNATURES);
                if (old != null) { if (pi == null) pi = old; sigs = old.signatures; }
            } catch (Exception ignored) { }
        }
        if (pi == null) return c.getString(l10n_update_error_not_app);
        if (!c.getPackageName().equals(pi.packageName)) return c.getString(l10n_update_error_package, pi.packageName);
        if (pi.getLongVersionCode() != row.versionCode)
            return c.getString(l10n_update_error_version, String.valueOf(pi.getLongVersionCode()), String.valueOf(row.versionCode));
        if (sigs == null || sigs.length != 1) return c.getString(l10n_update_error_signer, "-");
        try {
            String cert = UpdateCheck.hex(MessageDigest.getInstance("SHA-256").digest(sigs[0].toByteArray()));
            return FAMILY_CERT_SHA256.equals(cert) ? null : c.getString(l10n_update_error_signer, cert);
        } catch (Exception e) { return c.getString(l10n_update_error_signer, "-"); }
    }

    private static void deleteAll(File dir) {
        File[] files = dir.listFiles();
        if (files != null) for (File f : files) f.delete();
    }
}
