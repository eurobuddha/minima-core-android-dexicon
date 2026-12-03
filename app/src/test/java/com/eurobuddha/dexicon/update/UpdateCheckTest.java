package com.eurobuddha.dexicon.update;

import static org.junit.Assert.*;

import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

import org.junit.Test;

/** 2.2.140 in-app update: which catalogue row a bear may offer, and when downloaded bytes count as that row's file. */
public class UpdateCheckTest {
    private static final String PKG = "com.eurobuddha.dexicon";
    private static final String SHA = "4d551786b981908c729af1c7b1bfcacccb94de0775ee6d6eab9c7df077ea299d"; // a published APK's hash
    private static final String REL = UpdateCheck.RELEASE_PREFIX + "v0.3.95/dexicon-0.3.95.apk";

    private static String row(String pkg, long code, String file, String sha) {
        return "{\"name\":\"x\",\"packageId\":\"" + pkg + "\",\"version\":\"v" + code + "\",\"versionCode\":" + code
                + ",\"file\":\"" + file + "\"" + (sha == null ? "" : ",\"sha256\":\"" + sha + "\"")
                + ",\"description\":\"d" + code + "\"}";
    }
    private static String feed(String... rows) {
        return "{\"name\":\"PandaApps\",\"version\":\"1.1\",\"apps\":[" + String.join(",", rows) + "]}";
    }

    @Test public void offersOwnPackageAboveInstalledCode() {
        UpdateCheck.Row r = UpdateCheck.pick(feed(row(PKG, 410, REL, SHA)), PKG, 409);
        assertNotNull(r);
        assertEquals(410, r.versionCode);
        assertEquals(REL, r.file);
        assertEquals(SHA, r.sha256);
        assertEquals("d410", r.description);
        assertEquals(0, r.size);
    }

    @Test public void otherPackagesAreNeverOffered() {
        assertNull(UpdateCheck.pick(feed(row("com.eurobuddha.minimacore", 999, REL, SHA),
                row("com.eurobuddha.minimablock", 999, REL, SHA)), PKG, 409));
        assertNull(UpdateCheck.pick(feed(row(PKG + "x", 999, REL, SHA)), PKG, 409));
    }

    @Test public void versionCodeMustBeHigher() {
        assertNull(UpdateCheck.pick(feed(row(PKG, 409, REL, SHA)), PKG, 409));
        assertNull(UpdateCheck.pick(feed(row(PKG, 300, REL, SHA)), PKG, 409));
        assertNull("no versionCode reads as 0", UpdateCheck.pick(feed("{\"packageId\":\"" + PKG + "\",\"file\":\"" + REL
                + "\",\"sha256\":\"" + SHA + "\"}"), PKG, 409));
    }

    @Test public void highestOfSeveralRowsWins() {
        UpdateCheck.Row r = UpdateCheck.pick(feed(row(PKG, 411, REL, SHA), row(PKG, 413, REL, SHA), row(PKG, 412, REL, SHA)), PKG, 409);
        assertEquals(413, r.versionCode);
    }

    @Test public void missingOrBadSha256MeansNoUpdate() {
        assertNull(UpdateCheck.pick(feed(row(PKG, 410, REL, null)), PKG, 409));
        assertNull(UpdateCheck.pick(feed(row(PKG, 410, REL, "")), PKG, 409));
        assertNull(UpdateCheck.pick(feed(row(PKG, 410, REL, SHA.substring(1))), PKG, 409));
        assertNull(UpdateCheck.pick(feed(row(PKG, 410, REL, SHA + "0")), PKG, 409));
        assertNull(UpdateCheck.pick(feed(row(PKG, 410, REL, SHA.substring(1) + "g")), PKG, 409));
        // and a row with a bad hash does not hide a good one
        assertEquals(410, UpdateCheck.pick(feed(row(PKG, 411, REL, "nope"), row(PKG, 410, REL, SHA)), PKG, 409).versionCode);
    }

    @Test public void upperCaseSha256IsNormalised() {
        assertEquals(SHA, UpdateCheck.pick(feed(row(PKG, 410, REL, SHA.toUpperCase())), PKG, 409).sha256);
    }

    @Test public void onlyThisRepositorysReleaseAssets() {
        String[] refused = {
            "http://github.com/eurobuddha/minima-core-android-dexicon/releases/download/v2.2.140-Pandamonium/a.apk",
            "https://github.com/eurobuddha/other-repo/releases/download/v1/a.apk",
            "https://github.com/someoneelse/minima-core-android-dexicon/releases/download/v1/a.apk",
            "https://github.com.evil.example/eurobuddha/minima-core-android-dexicon/releases/download/v1/a.apk",
            "https://raw.githubusercontent.com/eurobuddha/minima-core-apks/main/a.apk",
            "https://eurobuddha.com/a.apk",
            UpdateCheck.RELEASE_PREFIX + "../../../../other/repo/releases/download/v1/a.apk",
            UpdateCheck.RELEASE_PREFIX + "%2E%2E/x/a.apk",
            UpdateCheck.RELEASE_PREFIX + "v1/a.apk?x=1",
            UpdateCheck.RELEASE_PREFIX + "v1/a.apk#frag",
            UpdateCheck.RELEASE_PREFIX + "v1/a.zip",
            "not a url",
        };
        for (String file : refused) assertNull(file, UpdateCheck.pick(feed(row(PKG, 410, file, SHA)), PKG, 409));
    }

    @Test public void badFeedsOfferNothing() {
        assertNull(UpdateCheck.pick("", PKG, 0));
        assertNull(UpdateCheck.pick("<html>rate limited</html>", PKG, 0));
        assertNull(UpdateCheck.pick("{\"apps\":{}}", PKG, 0));
        assertNull(UpdateCheck.pick("{\"apps\":[1,\"x\",null]}", PKG, 0));
    }

    @Test public void onlyHttpsToKnownHostsOnEveryHop() throws Exception {
        assertTrue(UpdateCheck.urlAllowed(new URL(UpdateCheck.FEED)));
        assertTrue(UpdateCheck.urlAllowed(new URL(REL)));
        assertTrue(UpdateCheck.urlAllowed(new URL("https://release-assets.githubusercontent.com/github-production-release-asset/1/2?sig=x")));
        assertTrue(UpdateCheck.urlAllowed(new URL("https://objects.githubusercontent.com/github-production-release-asset-2e65be/1")));
        assertTrue(UpdateCheck.urlAllowed(new URL("https://GitHub.com/x")));
        assertFalse(UpdateCheck.urlAllowed(new URL("http://release-assets.githubusercontent.com/x")));
        assertFalse(UpdateCheck.urlAllowed(new URL("http://github.com/x")));
        assertFalse(UpdateCheck.urlAllowed(new URL("https://evil.example/x")));
        assertFalse(UpdateCheck.urlAllowed(new URL("https://githubusercontent.com.evil.example/x")));
        assertFalse(UpdateCheck.urlAllowed(new URL("https://github.com:8443/x")));
        assertFalse(UpdateCheck.urlAllowed(new URL("https://user@github.com/x")));
        assertFalse(UpdateCheck.urlAllowed(new URL("ftp://github.com/x")));
        assertFalse(UpdateCheck.urlAllowed(null));
    }

    @Test public void sizeFromTheRowWhenPresent() {
        String r = "{\"packageId\":\"" + PKG + "\",\"versionCode\":410,\"file\":\"" + REL + "\",\"sha256\":\"" + SHA + "\",\"size\":137641179}";
        assertEquals(137641179L, UpdateCheck.pick(feed(r), PKG, 409).size);
    }

    @Test public void pillShowsTheVersionWithoutTheFlavour() {
        assertEquals("2.2.141", UpdateCheck.displayVersion("2.2.141-Pandamonium"));
        assertEquals("2.2.141", UpdateCheck.displayVersion("2.2.141-BlackBear"));
        assertEquals("2.2.141", UpdateCheck.displayVersion("2.2.141-PandaBear"));
        assertEquals("2.2.141", UpdateCheck.displayVersion("2.2.141"));
        assertEquals("", UpdateCheck.displayVersion(null));
    }

    // ---- verification of the downloaded bytes ----

    private static UpdateCheck.Row rowFor(byte[] bytes, long size) throws Exception {
        String sha = UpdateCheck.hex(MessageDigest.getInstance("SHA-256").digest(bytes));
        String r = "{\"packageId\":\"" + PKG + "\",\"versionCode\":410,\"file\":\"" + REL + "\",\"sha256\":\"" + sha + "\""
                + (size > 0 ? ",\"size\":" + size : "") + "}";
        return UpdateCheck.pick(feed(r), PKG, 409);
    }

    @Test public void hexIsLowercaseSha256() throws Exception {
        // FIPS 180-2 test vector for "abc"
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                UpdateCheck.hex(MessageDigest.getInstance("SHA-256").digest("abc".getBytes(StandardCharsets.US_ASCII))));
    }

    @Test public void matchingBytesVerify() throws Exception {
        byte[] apk = "pretend apk bytes".getBytes(StandardCharsets.UTF_8);
        String got = UpdateCheck.hex(MessageDigest.getInstance("SHA-256").digest(apk));
        assertNull(UpdateCheck.verify(rowFor(apk, 0), got, apk.length, apk.length));
        assertNull(UpdateCheck.verify(rowFor(apk, apk.length), got, apk.length, -1));   // no Content-Length
    }

    @Test public void hashMismatchIsRefused() throws Exception {
        byte[] apk = "pretend apk bytes".getBytes(StandardCharsets.UTF_8);
        byte[] other = "pretend apk bytez".getBytes(StandardCharsets.UTF_8);
        String got = UpdateCheck.hex(MessageDigest.getInstance("SHA-256").digest(other));
        assertEquals("sha256", UpdateCheck.verify(rowFor(apk, 0), got, other.length, other.length));
    }

    @Test public void sizeMismatchIsRefused() throws Exception {
        byte[] apk = "pretend apk bytes".getBytes(StandardCharsets.UTF_8);
        String got = UpdateCheck.hex(MessageDigest.getInstance("SHA-256").digest(apk));
        assertEquals("size", UpdateCheck.verify(rowFor(apk, apk.length + 1), got, apk.length, -1));      // row's size
        assertEquals("size", UpdateCheck.verify(rowFor(apk, 0), got, apk.length, apk.length + 5));       // truncated transfer
        assertEquals("empty", UpdateCheck.verify(rowFor(apk, 0), got, 0, -1));
    }
}
