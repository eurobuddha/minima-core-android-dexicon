package com.eurobuddha.dexicon.relay;

import static org.junit.Assert.*;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.shadows.ShadowLog;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;

/** 0.3.82 diagnostics (owner incident 1 Dec 2026: all three relays "Read timed out" on one phone, nothing in the log):
 *  every failed relay poll / publish is a logcat warning under "DexiconRelay" naming the relay's FULL url and the error.
 *  Behaviour is unchanged: the relay is still marked down with the same error text. */
@RunWith(RobolectricTestRunner.class)
public class RelayFailureLogTest {
    static final String R1 = "https://dexrelay-one.example.org:8443", R2 = "https://dexrelay-two.example.net";
    static final RelayClient.Transport DOWN = new RelayClient.Transport() {
        public String get(String url) throws IOException { throw new IOException("reply: Read timed out"); }
        public String post(String url, String body) throws IOException { throw new IOException("connect/TLS: timeout"); }
    };

    @Before public void clear() { ShadowLog.clear(); }

    private static String logged() {
        StringBuilder b = new StringBuilder();
        List<ShadowLog.LogItem> items = ShadowLog.getLogsForTag("DexiconRelay");
        for (ShadowLog.LogItem i : items) b.append(i.type == android.util.Log.WARN ? "W " : "? ").append(i.msg).append('\n');
        return b.toString();
    }

    @Test public void aFailedBookPollIsLoggedWithTheFullUrl() {
        RelayClient c = new RelayClient(DOWN, "MINIMA/MxUSD", () -> 1_800_000_000L);
        c.setRelays(Arrays.asList(R1));
        assertEquals(-1, c.pollBook(0));
        assertTrue(logged(), logged().contains("W " + R1 + " java.io.IOException: reply: Read timed out"));
        assertFalse(c.status().get(R1).ok);
        assertEquals("reply: Read timed out", c.status().get(R1).error);
    }

    @Test public void aFailedInboxPollIsLoggedWithTheFullUrl() {
        RelayClient c = new RelayClient(DOWN, "MINIMA/MxUSD", () -> 1_800_000_000L);
        c.setRelays(Arrays.asList(R2));
        assertTrue(c.pollInbox("0x" + "ab".repeat(64), 0).isEmpty());
        assertTrue(logged(), logged().contains("W " + R2 + " java.io.IOException: reply: Read timed out"));
    }

    @Test public void aFailedPublishIsLoggedOncePerRelay() {
        RelayClient c = new RelayClient(DOWN, "MINIMA/MxUSD", () -> 1_800_000_000L);
        c.setRelays(Arrays.asList(R1, R2));
        List<RelayClient.PublishResult> r = c.publish("{\"t\":\"order\"}");
        assertEquals(2, r.size());
        for (RelayClient.PublishResult p : r) { assertFalse(p.ok); assertEquals("connect/TLS: timeout", p.error); }
        assertTrue(logged(), logged().contains("W " + R1 + " java.io.IOException: connect/TLS: timeout"));
        assertTrue(logged(), logged().contains("W " + R2 + " java.io.IOException: connect/TLS: timeout"));
        assertFalse(c.publishTo(R1, "{\"t\":\"order\"}").ok);
    }
}
