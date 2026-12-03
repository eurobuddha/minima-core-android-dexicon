package com.eurobuddha.dexicon.update;

import static org.junit.Assert.*;

import java.io.File;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** 2.2.141: the update lifecycle - no second restart confirm over a committing install, and the verified APK is kept
 *  until success or "Not now". */
public class UpdateStateTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    private static final String REL = UpdateCheck.RELEASE_PREFIX + "v0.3.95/dexicon-0.3.95.apk";
    private static final String SHA = "4d551786b981908c729af1c7b1bfcacccb94de0775ee6d6eab9c7df077ea299d";
    private UpdateCheck.Row row;
    private File apk;
    private UpdateState s;

    @Before public void setUp() throws Exception {
        row = UpdateCheck.pick("{\"apps\":[{\"packageId\":\"p\",\"versionCode\":411,\"file\":\"" + REL + "\",\"sha256\":\"" + SHA + "\"}]}", "p", 410);
        apk = tmp.newFile("p-411.apk");
        s = new UpdateState();
        s.verified(apk, row);
    }

    @Test public void verifiedDownloadAsksOnce() {
        assertSame(row, s.readyRow());
        s.confirmShown();
        assertNull("a later state change must not raise the confirm again", s.readyRow());
    }

    @Test public void noSecondConfirmWhileInstalling() {
        assertSame(apk, s.beginInstall());
        assertNull("the file is out of the offer while the install uses it", s.ready);
        assertNull(s.readyRow());
        assertNull("one install at a time", s.beginInstall());
        assertFalse(s.retry(row));
        s.sessionOpened(7);
        assertNull(s.readyRow());
        s.verified(apk, row);   // even a racing re-verification cannot raise it while the session is with Android
        assertNull(s.readyRow());
    }

    @Test public void failureKeepsTheVerifiedFileForRetry() {
        s.beginInstall();
        s.sessionOpened(7);
        assertFalse("a stale session's result is ignored", s.finished(6, false));
        assertTrue(s.finished(7, false));
        assertSame("kept: no re-download", apk, s.ready);
        assertTrue(apk.isFile());
        assertNull("not re-asked by itself: the failure dialog offers Try again", s.readyRow());
        assertTrue(s.retry(row));
        assertSame(row, s.readyRow());
        assertFalse("a second result for the same session is stale", s.finished(7, false));
    }

    @Test public void preparationFailureKeepsTheVerifiedFile() {
        s.beginInstall();
        s.failed();
        assertSame(apk, s.ready);
    }

    @Test public void successClearsEverything() {
        s.beginInstall();
        s.sessionOpened(3);
        assertTrue(s.finished(3, true));
        assertNull(s.ready);
        assertNull(s.held);
        assertEquals(-1, s.sessionId);
    }

    @Test public void notNowDropsTheFile() {
        assertSame(apk, s.discard());
        assertNull(s.readyRow());
        assertFalse(s.retry(row));
        assertNull(s.beginInstall());
    }

    @Test public void retryOnlyForTheSameRowAndAnExistingFile() {
        s.confirmShown();
        UpdateCheck.Row other = UpdateCheck.pick("{\"apps\":[{\"packageId\":\"p\",\"versionCode\":412,\"file\":\"" + REL
                + "\",\"sha256\":\"" + SHA + "\"}]}", "p", 410);
        assertFalse(s.retry(other));
        UpdateCheck.Row changedBytes = new UpdateCheck.Row(row.version, row.versionCode, row.file,
                "0" + row.sha256.substring(1), row.description, row.size);
        assertFalse("a changed catalogue hash needs a fresh download", s.retry(changedBytes));
        assertTrue(apk.delete());
        assertFalse(s.retry(row));
    }

    @Test public void orphansAreFilesNothingRefersTo() throws Exception {
        File orphan = tmp.newFile("p-409.apk");
        assertFalse(s.inUse(orphan));
        assertTrue(s.inUse(apk));
        s.beginInstall();
        assertTrue("held by the install", s.inUse(apk));
    }
}
