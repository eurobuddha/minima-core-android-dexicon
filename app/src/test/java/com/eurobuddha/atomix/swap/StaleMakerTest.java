// VENDORED VERBATIM from apks/atomix 0.2.74 app/src/test/java/com/eurobuddha/atomix/swap/StaleMakerTest.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
package com.eurobuddha.atomix.swap;

import com.eurobuddha.atomix.TradingContext;
import com.eurobuddha.comms.CommsIdentity;
import com.eurobuddha.comms.CommsTransport;
import com.eurobuddha.comms.Hex;
import com.eurobuddha.comms.NodeApi;
import com.goterl.lazysodium.LazySodium;
import com.goterl.lazysodium.LazySodiumJava;
import com.goterl.lazysodium.SodiumJava;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 0.2.51, the stale-maker rule (owner, 30 Nov 2026: "fix the stale maker problem"). A maker published at block 2447118
 * and left; a taker locked against it at 2447190 (72 blocks later, the old scan depth) and waited for the refund. Now a
 * maker signs its keep-alive promise {@code ka} (900 s) and a taker counts an order live only while its coin is at most
 * ceil(ka/50)+6 blocks old at the scan's tip — 24 for a new maker, 42 for ka 1800. 0.2.54: a legacy one (no ka / ka out of
 * 300..1800) gets its own grace of 24, a 60-block window: a dozing legacy maker re-publishes about every 54 blocks.
 */
public class StaleMakerTest {
    private static final long TIP = 2447190;
    private TradingContext saved;

    @Before public void save() { saved = TradingContext.active(); TradingContext.setActive(TradingContext.MXUSDT, null); }
    @After public void restore() { TradingContext.setActive(saved, null); }

    // ---- fixtures: the scan path with a mocked node (signature check stubbed true; signer = state[1]) ----

    private static Order local(long ts, int ka, boolean live) {
        Order o = new Order(); o.minimaPublicKey = "0x1234"; o.ethAddress = "0x" + "12".repeat(20);
        o.commsPublicId = "peer"; o.minimaAvail = 5; o.usdtAvail = 10; o.ts = ts; o.keepAliveSecs = ka;
        o.pairs.put("USDT", new Order.Pair(live, 2, 1, 0.1));   // $10 a side: above the make floor
        return o;
    }
    private static JSONObject coin(int signer, long ts, int ka, long created, boolean live) throws Exception {
        return coin(signer, local(ts, ka, live).toJson(), created);
    }
    private static JSONObject coin(int signer, JSONObject order, Object created) throws Exception {
        JSONObject c = new JSONObject().put("coinid", "0x" + String.format("%064x", order.optLong("ts") * 1000 + signer));
        if (created != null) c.put("created", String.valueOf(created));
        return c.put("state", new JSONObject()
                .put("99", Hex.to(order.toString().getBytes(StandardCharsets.UTF_8)))
                .put("1", "0x" + String.format("%02x", signer).repeat(32)).put("2", "0x" + "34".repeat(64)));
    }
    private static String pk(int signer) { return "0x" + String.format("%02x", signer).repeat(32); }

    /** Run SwapOrderBook.scan against a node answering coinnotify, then {@code coins}, then {@code block} = {@code tip}. */
    private static Map<String, Order> scan(long tip, JSONObject... coins) throws Exception {
        NodeApi node = mock(NodeApi.class); LazySodium sodium = mock(LazySodium.class);
        when(sodium.cryptoSignVerifyDetached(any(byte[].class), any(byte[].class), anyInt(), any(byte[].class))).thenReturn(true);
        List<String> commands = new ArrayList<>(); List<NodeApi.Cb> cbs = new ArrayList<>();
        doAnswer(i -> { commands.add(i.getArgument(0)); cbs.add(i.getArgument(1)); return null; }).when(node).cmd(anyString(), any());
        @SuppressWarnings("unchecked") Map<String, Order>[] out = new Map[1]; String[] err = new String[1];
        SwapOrderBook.scan(node, sodium, b -> out[0] = b, e -> err[0] = e);
        cbs.get(0).onResult(new JSONObject());
        cbs.get(1).onResult(new JSONObject().put("response", new JSONArray(Arrays.asList(coins))));
        assertEquals("the tip is read after the coins", "block", commands.get(2));
        cbs.get(2).onResult(new JSONObject().put("status", true).put("response", new JSONObject().put("block", String.valueOf(tip))));
        assertNull(err[0]);
        return out[0];
    }
    private static boolean shown(Map<String, Order> book, int signer) { return book.containsKey(pk(signer)); }

    // ---- the window ----

    @Test public void windowIsCeilKaOverBlockTimePlusGrace() {
        assertEquals(24, Order.liveWindowBlocks(Order.KEEPALIVE_SECS));
        assertEquals(60, Order.liveWindowBlocks(0));                    // no ka: every maker before 0.2.51 (0.2.54: grace 24)
        assertEquals(42, Order.liveWindowBlocks(1800));                 // a valid ka keeps the grace of 6
        assertEquals(24, Order.LEGACY_FRESH_GRACE_BLOCKS);
        assertTrue("the scan reaches past the longest window", SwapOrderBook.SCAN_DEPTH >= Order.liveWindowBlocks(0));
        assertEquals(72, SwapOrderBook.SCAN_DEPTH);
        assertEquals(12, Order.liveWindowBlocks(300));                  // ceil(300/50)=6, +6
        assertEquals(19, Order.liveWindowBlocks(601));                  // ceil(601/50)=13, +6: rounds UP
        for (int outside : new int[]{-900, 1, 299, 1801, 3600, Integer.MAX_VALUE})
            assertEquals("ka " + outside + " is judged as legacy", 60, Order.liveWindowBlocks(outside));
    }

    @Test public void newCadenceOrderIsLiveAt24BlocksAndGoneAt25() throws Exception {
        assertTrue(shown(scan(TIP, coin(1, 1, 900, TIP - 24, true)), 1));
        assertFalse(shown(scan(TIP, coin(1, 1, 900, TIP - 25, true)), 1));
    }

    @Test public void legacyOrderIsLiveAt60BlocksAndGoneAt61() throws Exception {
        assertTrue("a dozing legacy maker's ~54-block gap", shown(scan(TIP, coin(1, 1, 0, TIP - 54, true)), 1));
        assertTrue(shown(scan(TIP, coin(1, 1, 0, TIP - 60, true)), 1));
        assertFalse(shown(scan(TIP, coin(1, 1, 0, TIP - 61, true)), 1));
        assertTrue("ka 1800 keeps 42", shown(scan(TIP, coin(1, 1, 1800, TIP - 42, true)), 1));
        assertFalse(shown(scan(TIP, coin(1, 1, 1800, TIP - 43, true)), 1));
    }

    @Test public void kaOutOfRangeFallsBackToLegacy() throws Exception {
        for (int ka : new int[]{60, 299, 1801, 86400}) {
            assertTrue("ka " + ka, shown(scan(TIP, coin(1, 1, ka, TIP - 60, true)), 1));
            assertFalse("ka " + ka, shown(scan(TIP, coin(1, 1, ka, TIP - 61, true)), 1));
        }
        // a non-numeric ka is absent
        JSONObject odd = local(1, 0, true).toJson().put("ka", "soon");
        assertEquals(0, Order.fromJson(odd).keepAliveSecs);
        assertTrue(shown(scan(TIP, coin(1, odd, TIP - 60)), 1));
        assertFalse(shown(scan(TIP, coin(1, odd, TIP - 61)), 1));
    }

    @Test public void theIncidentMakerIsNotLive() throws Exception {
        // published at 2447118, taken at 2447190: 72 blocks, inside the old 72-block depth, outside every window now
        for (int ka : new int[]{0, 900, 1800})
            assertFalse("ka " + ka, shown(scan(2447190, coin(1, 1, ka, 2447118, true)), 1));
        Order o = Order.fromJson(local(1, 0, true).toJson()); o.createdBlock = 2447118;
        assertFalse(SwapOrderBook.makerLive(o, "USDT", true, 2447190));
        assertFalse(SwapOrderBook.makerLive(o, "USDT", false, 2447190));
    }

    @Test public void undatedCoinOrUnknownTipIsNeverLive() throws Exception {
        assertFalse(shown(scan(TIP, coin(1, local(1, 900, true).toJson(), null)), 1));
        assertFalse(shown(scan(TIP, coin(1, local(1, 900, true).toJson(), "12x")), 1));
        Order o = Order.fromJson(local(1, 900, true).toJson()); o.createdBlock = TIP;
        assertFalse(SwapOrderBook.liveAt(o, 0));
        assertTrue(SwapOrderBook.liveAt(o, TIP));
        assertTrue("a coin just above the tip read is age 0", SwapOrderBook.liveAt(o, TIP - 1));
    }

    @Test public void noTipNoBook() throws Exception {
        NodeApi node = mock(NodeApi.class); LazySodium sodium = mock(LazySodium.class);
        List<NodeApi.Cb> cbs = new ArrayList<>();
        doAnswer(i -> { cbs.add(i.getArgument(1)); return null; }).when(node).cmd(anyString(), any());
        for (int mode = 0; mode < 3; mode++) {
            cbs.clear(); Object[] out = new Object[1]; String[] err = new String[1];
            SwapOrderBook.scan(node, sodium, b -> out[0] = b, e -> err[0] = e);
            cbs.get(0).onResult(new JSONObject());
            cbs.get(1).onResult(new JSONObject().put("response", new JSONArray().put(coin(1, 1, 900, TIP, true))));
            if (mode == 0) cbs.get(2).onError("node gone");
            else if (mode == 1) cbs.get(2).onResult(new JSONObject().put("status", false));
            else cbs.get(2).onResult(new JSONObject().put("response", new JSONObject().put("block", "-3")));
            assertNull(out[0]); assertEquals(SwapOrderBook.TIP_ERROR, err[0]);
        }
    }

    @Test public void aFreshRepublishBringsTheMakerBack() throws Exception {
        assertFalse(shown(scan(TIP, coin(1, 1, 900, TIP - 30, true)), 1));
        Map<String, Order> book = scan(TIP, coin(1, 1, 900, TIP - 30, true), coin(1, 2, 900, TIP - 1, true));
        assertTrue(shown(book, 1)); assertEquals(2, book.get(pk(1)).ts);
        assertEquals(TIP - 1, book.get(pk(1)).createdBlock); assertEquals(TIP, book.get(pk(1)).scanTip);
    }

    @Test public void theNewestCoinDecidesAndATombstoneStillWins() throws Exception {
        // a fresh tombstone over an older live order: the tombstone is what the book holds; the maker is not live
        Map<String, Order> book = scan(TIP, coin(1, 1, 900, TIP - 10, true), coin(1, 2, 900, TIP - 2, false));
        assertTrue(shown(book, 1)); assertFalse(book.get(pk(1)).hasLiquidity());
        assertFalse(SwapOrderBook.makerLive(book.get(pk(1)), "USDT", true, TIP));
        // newest coin aged out (new cadence) while an OLDER-ts coin sits in a younger block under the legacy window:
        // the newest decides, so the maker is gone — the older order never resurfaces
        book = scan(TIP, coin(1, 2, 900, TIP - 30, true), coin(1, 1, 0, TIP - 5, true));
        assertFalse(shown(book, 1));
        // …and an aged-out tombstone takes the older live order down with it
        book = scan(TIP, coin(1, 2, 900, TIP - 30, false), coin(1, 1, 900, TIP - 20, true));
        assertFalse(shown(book, 1));
        // other makers are judged on their own coins
        book = scan(TIP, coin(1, 1, 900, TIP - 40, true), coin(2, 1, 0, TIP - 40, true), coin(3, 1, 900, TIP, true));
        assertFalse(shown(book, 1)); assertTrue(shown(book, 2)); assertTrue(shown(book, 3));
    }

    @Test public void takeTimeRecheckRefusesAMakerThatAgedOutAfterDisplay() throws Exception {
        Map<String, Order> book = scan(TIP, coin(1, 1, 900, TIP - 20, true));
        Order shownMaker = book.get(pk(1));
        assertEquals("Maker last seen ~16 min ago: 20 blocks × 50 s, truncated", 16, shownMaker.seenMinutesAgo());
        assertTrue(SwapOrderBook.makerLive(shownMaker, "USDT", true, TIP));
        assertTrue(SwapOrderBook.makerLive(shownMaker, "USDT", false, TIP + 4));   // age 24
        assertFalse(SwapOrderBook.makerLive(shownMaker, "USDT", true, TIP + 5));   // age 25 at Start
        assertFalse(SwapOrderBook.makerLive(shownMaker, "USDT", false, TIP + 5));
        assertFalse("no tip, no lock", SwapOrderBook.makerLive(shownMaker, "USDT", true, 0));
        assertFalse(SwapOrderBook.makerLive(null, "USDT", true, TIP));
    }

    @Test public void lastSeenMinutesTruncate() {
        Order o = new Order(); assertEquals(-1, o.seenMinutesAgo());
        o.createdBlock = 100; o.scanTip = 100; assertEquals(0, o.seenMinutesAgo());
        o.scanTip = 101; assertEquals(0, o.seenMinutesAgo());    // 50 s
        o.scanTip = 102; assertEquals(1, o.seenMinutesAgo());    // 100 s
        o.scanTip = 172; assertEquals(60, o.seenMinutesAgo());   // 72 blocks = 3600 s
    }

    // ---- the wire: what is signed, and who can still read it ----

    @Test public void publishedOrderCarriesKaItsSignatureVerifiesAndAnOldReaderStillParsesIt() throws Exception {
        LazySodium ls = new LazySodiumJava(new SodiumJava());
        CommsIdentity id = CommsIdentity.fromSeed(ls, new byte[32], "stale-maker-test");
        Order o = local(0, 0, true);   // ka unset: publish stamps the promise
        String[] hex = new String[1]; JSONObject[] extra = new JSONObject[1];
        CommsTransport.SendCb cb = mock(CommsTransport.SendCb.class);
        try (MockedStatic<CommsTransport> transport = mockStatic(CommsTransport.class)) {
            transport.when(() -> CommsTransport.postBlob(any(), anyString(), anyString(), anyString(), anyString(), any(), any(), any()))
                    .thenAnswer(i -> { hex[0] = i.getArgument(4); extra[0] = i.getArgument(5); ((CommsTransport.SendCb) i.getArgument(7)).onSent("tx"); return null; });
            SwapOrderBook.publish(mock(NodeApi.class), ls, id, o, cb);
        }
        verify(cb).onSent("tx");
        String signed = new String(Hex.from(hex[0]), StandardCharsets.UTF_8);
        JSONObject wire = new JSONObject(signed);
        assertEquals(Order.KEEPALIVE_SECS, wire.getInt("ka"));
        assertEquals(Order.KEEPALIVE_SECS, o.keepAliveSecs);

        // the signature covers the posted bytes of state 99 exactly; verifyCoin checks those bytes, then parses
        JSONObject c = new JSONObject().put("coinid", "0x" + "ab".repeat(32)).put("created", String.valueOf(TIP))
                .put("state", new JSONObject().put("99", hex[0]).put("1", extra[0].getString("1")).put("2", extra[0].getString("2")));
        Order read = SwapOrderBook.verifyCoin(ls, c);
        assertNotNull("a real Ed25519 signature over the bytes carrying ka verifies", read);
        assertEquals(Order.KEEPALIVE_SECS, read.keepAliveSecs);
        assertEquals("0x" + Hex.to(id.signPk), read.signerPk);
        assertEquals(TIP, read.createdBlock);
        // one changed byte of the posted JSON fails it: the bytes, not a re-serialisation, are what is verified
        c.getJSONObject("state").put("99", Hex.to(signed.replace("\"ka\":900", "\"ka\":901").getBytes(StandardCharsets.UTF_8)));
        assertNull(SwapOrderBook.verifyCoin(ls, c));

        // an old reader reads keys by name and never looks at ka: the same order with ka stripped parses identically
        JSONObject legacyView = new JSONObject(signed); legacyView.remove("ka");
        Order withKa = Order.fromJson(wire), without = Order.fromJson(legacyView);
        assertEquals(withKa.minimaPublicKey, without.minimaPublicKey);
        assertEquals(withKa.ethAddress, without.ethAddress);
        assertEquals(withKa.commsPublicId, without.commsPublicId);
        assertEquals(withKa.ts, without.ts);
        assertEquals(withKa.minimaAvail, without.minimaAvail, 0);
        assertEquals(withKa.usdtAvail, without.usdtAvail, 0);
        assertEquals(withKa.effectiveAsks("USDT").get(0).price, without.effectiveAsks("USDT").get(0).price, 0);
        assertEquals(withKa.effectiveBids("USDT").get(0).price, without.effectiveBids("USDT").get(0).price, 0);
        assertEquals(0, without.keepAliveSecs);
        // a new reader re-serialises ka only when the maker sent it
        assertFalse(without.toJson().has("ka"));
        assertEquals(Order.KEEPALIVE_SECS, withKa.toJson().getInt("ka"));
    }

    @Test public void aTombstoneCarriesKaToo() throws Exception {
        LazySodium ls = new LazySodiumJava(new SodiumJava());
        CommsIdentity id = CommsIdentity.fromSeed(ls, new byte[32], "stale-maker-test");
        Order t = local(0, 0, false);
        String[] hex = new String[1];
        try (MockedStatic<CommsTransport> transport = mockStatic(CommsTransport.class)) {
            transport.when(() -> CommsTransport.postBlob(any(), anyString(), anyString(), anyString(), anyString(), any(), any(), any()))
                    .thenAnswer(i -> { hex[0] = i.getArgument(4); return null; });
            SwapOrderBook.publish(mock(NodeApi.class), ls, id, t, mock(CommsTransport.SendCb.class));
        }
        assertEquals(Order.KEEPALIVE_SECS, new JSONObject(new String(Hex.from(hex[0]), StandardCharsets.UTF_8)).getInt("ka"));
    }
}
