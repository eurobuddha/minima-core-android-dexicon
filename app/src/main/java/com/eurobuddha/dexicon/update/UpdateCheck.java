package com.eurobuddha.dexicon.update;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URL;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** Selects a newer standalone Dexicon APK from the PandaApps catalogue and verifies its size and hash. */
public final class UpdateCheck {
    private UpdateCheck() {}

    public static final String FEED = "https://raw.githubusercontent.com/eurobuddha/minima-core-apks/main/apks.json";
    /** Every standalone Dexicon release asset lives here; a row pointing anywhere else is not ours to install. */
    public static final String RELEASE_PREFIX = "https://github.com/eurobuddha/minima-core-android-dexicon/releases/download/";
    /** The feed host, the release host, and where github.com sends a release download today (release-assets, checked
     *  2026-12-02) or used to (objects). Nothing else is ever contacted, on any hop. */
    static final Set<String> HOSTS = new HashSet<>(Arrays.asList(
            "raw.githubusercontent.com", "github.com",
            "release-assets.githubusercontent.com", "objects.githubusercontent.com"));
    public static final long CHECK_EVERY_MS = 6 * 3600_000L;
    /** The catalogue is ~110 KB; anything far beyond that is not the catalogue. */
    static final int MAX_FEED_BYTES = 4 * 1024 * 1024;

    /** One offered update: the catalogue row, as read. */
    public static final class Row {
        public final String version, file, sha256, description;
        public final long versionCode, size;
        Row(String version, long versionCode, String file, String sha256, String description, long size) {
            this.version = version; this.versionCode = versionCode; this.file = file;
            this.sha256 = sha256; this.description = description; this.size = size;
        }
    }

    /** https to an allowed host - checked on the feed, the file and EVERY redirect, so one 302 can't leave the channel. */
    public static boolean urlAllowed(URL u) {
        return u != null && "https".equals(u.getProtocol()) && u.getHost() != null
                && HOSTS.contains(u.getHost().toLowerCase(Locale.ROOT))
                && (u.getPort() == -1 || u.getPort() == 443) && u.getUserInfo() == null;
    }

    static boolean isSha256(String s) { return s != null && s.matches("[0-9a-f]{64}"); }

    /** The newest offerable row for {@code packageId} above {@code installedCode}, or null. Never throws on a bad feed. */
    public static Row pick(String feedJson, String packageId, long installedCode) {
        JSONArray apps;
        try { apps = new JSONObject(feedJson).getJSONArray("apps"); } catch (Exception bad) { return null; }
        Row best = null;
        for (int i = 0; i < apps.length(); i++) {
            JSONObject o = apps.optJSONObject(i);
            if (o == null || !packageId.equals(o.optString("packageId", ""))) continue;
            String file = o.optString("file", "");
            URL url;
            try { url = new URL(file); } catch (Exception bad) { continue; }
            // The prefix pins host and repository; ".." (or an encoded dot), a query or a fragment could walk out of it.
            if (!file.startsWith(RELEASE_PREFIX) || !urlAllowed(url) || !file.toLowerCase(Locale.ROOT).endsWith(".apk")
                    || file.contains("..") || file.toLowerCase(Locale.ROOT).contains("%2e") || file.contains("\\")
                    || url.getQuery() != null || url.getRef() != null) continue;
            String sha = o.optString("sha256", "").trim().toLowerCase(Locale.ROOT);
            if (!isSha256(sha)) continue;
            long code = o.optLong("versionCode", 0);
            if (code <= installedCode) continue;
            if (best != null && best.versionCode >= code) continue;
            best = new Row(o.optString("version", ""), code, file, sha, o.optString("description", ""),
                    Math.max(0, o.optLong("size", 0)));
        }
        return best;
    }

    /** Null when the bytes are the row's file; else why not (an error key the UI words). Size is checked against the
     *  row's own size when the row carries one, and against the server's Content-Length when it sent one. */
    public static String verify(Row row, String actualSha256, long actualBytes, long contentLength) {
        if (actualBytes <= 0) return "empty";
        if (contentLength > 0 && actualBytes != contentLength) return "size";
        if (row.size > 0 && actualBytes != row.size) return "size";
        if (!isSha256(row.sha256) || !row.sha256.equals(actualSha256)) return "sha256";
        return null;
    }

    public static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(Character.forDigit((x >> 4) & 0xF, 16)).append(Character.forDigit(x & 0xF, 16));
        return sb.toString();
    }

    /** "2.2.141-Pandamonium" -> "2.2.141" for the pill (the flavour's name is already the brand beside it). */
    public static String displayVersion(String versionName) {
        return versionName == null ? "" : versionName.replaceFirst("-[A-Za-z][A-Za-z0-9]*$", "");
    }

    /** "137.6 MB" - for the dialog only. */
    public static String megabytes(long bytes) {
        return String.format(Locale.ROOT, "%.1f MB", bytes / 1_000_000.0);
    }
}
