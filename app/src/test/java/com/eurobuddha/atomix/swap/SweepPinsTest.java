// VENDORED VERBATIM from apks/atomix 0.2.74 app/src/test/java/com/eurobuddha/atomix/swap/SweepPinsTest.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
package com.eurobuddha.atomix.swap;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.eurobuddha.atomix.TradingContext;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** 0.2.73, forced change (a): a sweep's split inputs, its split's exact outputs and its notice coins are pinned in 0.2.72's
 *  own SELL_PINNED (which expires), and neither the responder lock (lockMinimaCounterLeg, which excludes pinnedCoins())
 *  nor the coin keeper (beginConsolidate, which refuses while anything is pinned) can take them. Each case runs the real
 *  sweep code that pins, then the real responder lock on a coin read that offers the pinned coins first; a control run
 *  shows the responder would have taken the first pinned coin. MINIMA market: notice coins are native MINIMA, the very
 *  coins a MINIMA-market responder locks. */
@RunWith(RobolectricTestRunner.class) @Config(sdk = 33, manifest = Config.NONE)
public class SweepPinsTest {
    static final String HASH = "0x" + "AB".repeat(32);
    static final String BIG = "0x" + "B1".repeat(32), N1 = "0x" + "C1".repeat(32), N2 = "0x" + "C2".repeat(32);
    static final String FREE = "0x" + "F1".repeat(32);
    TradingContext saved;

    @Before public void before() throws Exception { saved = TradingContext.active(); ResponderContextTest.clear(); SwapEngine.clearPinnedForTest(); }
    @After public void after() throws Exception {
        ResponderContextTest.clear(); SwapEngine.clearPinnedForTest(); SwapEngine.endConsolidate();
        com.eurobuddha.atomix.MainActivity.SWEEP_ACTIVE = false;
        TradingContext.setActive(saved, null);
    }

    static JSONObject coin(String id, String amount) throws Exception {
        return new JSONObject().put("coinid", id).put("amount", amount).put("tokenamount", amount);
    }

    /** The responder lock's coin read is answered with {@code offered}; returns the coins its lock was built from. */
    @SuppressWarnings("unchecked")
    static String responderTakes(ResponderContextTest.Fixture f, JSONObject... offered) throws Exception {
        f.start(); f.runUi();
        JSONArray read = new JSONArray();
        for (JSONObject c : offered) read.put(c);
        f.reads.get(f.reads.size() - 1).accept(read);
        assertEquals("the responder locked", 1, f.posts.size());
        return (String) ResponderContextTest.map("cpInFlight").get(HASH);
    }

    /** What lockMinimaCounterLeg picks from this read with nothing pinned: the first coin. The cases below prove only the pin
     *  keeps it away. */
    @Test public void control_withNothingPinnedTheResponderTakesTheFirstCoinItIsOffered() throws Exception {
        try (ResponderContextTest.Fixture f = new ResponderContextTest.Fixture(TradingContext.MINIMA)) {
            assertEquals(BIG, responderTakes(f, coin(BIG, "5"), coin(FREE, "5")));
        }
    }

    @Test public void aNoticeSplitsInputAndExactOutputsAreNeverTakenByTheResponderOrTheCoinKeeper() throws Exception {
        try (ResponderContextTest.Fixture f = new ResponderContextTest.Fixture(TradingContext.MINIMA)) {
            doAnswer(i -> { ((Consumer<JSONArray>) i.getArgument(0)).accept(new JSONArray().put(coin(BIG, "5"))); return null; })
                    .when(f.minima).myNoticeCoins(any(), any());
            List<Object[]> splits = new ArrayList<>();
            doAnswer(i -> { splits.add(new Object[]{i.getArgument(0)}); return null; })   // posted, not yet answered
                    .when(f.minima).splitExact(anyList(), any(), anyList(), any(), any(), any());
            f.engine.noticeCoins(2, () -> true, mock(SwapEngine.NoticeCoinsCb.class));
            assertEquals("one coin, two parts: the wallet is split", 1, splits.size());
            List<String> outputs = SwapEngine.splitOutputIds(BIG, 2);
            assertTrue(SwapEngine.pinnedForTest().containsAll(Arrays.asList(BIG, outputs.get(0), outputs.get(1))));
            assertFalse("the coin keeper's consolidation waits", SwapEngine.beginConsolidate());
            assertEquals("the responder takes neither the split's input nor its outputs", FREE,
                    responderTakes(f, coin(BIG, "5"), coin(outputs.get(0), "5"), coin(outputs.get(1), "5"), coin(FREE, "5")));
        }
    }

    @Test public void pickedNoticeCoinsAreNeverTakenByTheResponderOrTheCoinKeeper() throws Exception {
        try (ResponderContextTest.Fixture f = new ResponderContextTest.Fixture(TradingContext.MINIMA)) {
            doAnswer(i -> { ((Consumer<JSONArray>) i.getArgument(0)).accept(new JSONArray().put(coin(N1, "5")).put(coin(N2, "5"))); return null; })
                    .when(f.minima).myNoticeCoins(any(), any());
            List<List<String[]>> ready = new ArrayList<>();
            f.engine.noticeCoins(2, () -> true, new SwapEngine.NoticeCoinsCb() {
                public void ready(List<String[]> perPart) { ready.add(perPart); }
                public void waiting(String why) { }
            });
            assertEquals(N1, ready.get(0).get(0)[0]);
            assertEquals(N2, ready.get(0).get(1)[0]);
            assertEquals(new java.util.HashSet<>(Arrays.asList(N1, N2)), SwapEngine.pinnedForTest());
            assertFalse("the coin keeper's consolidation waits", SwapEngine.beginConsolidate());
            assertEquals(FREE, responderTakes(f, coin(N1, "5"), coin(N2, "5"), coin(FREE, "5")));
            SwapEngine.releaseNoticeCoins(Arrays.asList(N1, N2));   // both parts answered
            assertTrue(SwapEngine.pinnedForTest().isEmpty());
            ResponderContextTest.clear();   // the responder's own lock is done too
            assertTrue("released: the keeper may run again", SwapEngine.beginConsolidate());
        }
    }

    @Test public void aSellSplitsInputExactOutputsAndQueuedPartsCoinsAreNeverTakenByTheResponderOrTheCoinKeeper() throws Exception {
        try (ResponderContextTest.Fixture f = new ResponderContextTest.Fixture(TradingContext.MINIMA)) {
            // one 5 coin funds part 1; the 30 coin is split for parts 2 and 3 (posted, not yet answered)
            String five = "0x" + "D5".repeat(32), thirty = "0x" + "D3".repeat(32);
            doAnswer(i -> { ((Consumer<JSONArray>) i.getArgument(0)).accept(new JSONArray().put(coin(five, "5")).put(coin(thirty, "30"))); return null; })
                    .when(f.minima).mySpendableCoins(any(), any());
            doAnswer(i -> { ((Consumer<MinimaHtlc.TokenBalance>) i.getArgument(0)).accept(new MinimaHtlc.TokenBalance(2, "35", "35", "0")); return null; })
                    .when(f.minima).tokenBalance(any(), any());
            List<List<String>> splitInputs = new ArrayList<>();
            doAnswer(i -> { splitInputs.add(i.getArgument(0)); return null; })
                    .when(f.minima).splitExact(anyList(), any(), anyList(), any(), any(), any());
            Order m = new Order(); m.market = TradingContext.MINIMA; m.minimaPublicKey = "0x5678"; m.ethAddress = "0x" + "12".repeat(20);
            List<Integer> started = new ArrayList<>();
            f.engine.sellSweep(Arrays.asList(new SwapEngine.SellPart(m, "5", "USDT", "5"), new SwapEngine.SellPart(m, "10", "USDT", "10"),
                    new SwapEngine.SellPart(m, "10", "USDT", "10")), new SwapEngine.SellSweepHost() {
                public void start(int part, SwapEngine.SellPart p, List<String> c, String total, SwapEngine.StartCb cb) { started.add(part); }
                public void report(List<String> lines, boolean done) { }
            });
            assertEquals(Collections.singletonList(thirty), splitInputs.get(0));
            List<String> outputs = SwapEngine.splitOutputIds(thirty, 2);
            assertTrue("the split's input and both exact outputs are pinned before it posts",
                    SwapEngine.pinnedForTest().containsAll(Arrays.asList(thirty, outputs.get(0), outputs.get(1))));
            assertFalse("the coin keeper's consolidation waits", SwapEngine.beginConsolidate());
            assertEquals(FREE, responderTakes(f, coin(thirty, "30"), coin(outputs.get(0), "10"), coin(outputs.get(1), "10"), coin(FREE, "5")));
            assertEquals(Collections.singletonList(0), started);
        }
    }

    /** A queued sell part's planned coin stays pinned until that part takes it (its own start pins it again). */
    @Test public void aQueuedSellPartsCoinIsNeverTakenWhileItWaitsItsTurn() throws Exception {
        try (ResponderContextTest.Fixture f = new ResponderContextTest.Fixture(TradingContext.MINIMA)) {
            String a = "0x" + "E1".repeat(32), b = "0x" + "E2".repeat(32);
            doAnswer(i -> { ((Consumer<JSONArray>) i.getArgument(0)).accept(new JSONArray().put(coin(a, "5")).put(coin(b, "5"))); return null; })
                    .when(f.minima).mySpendableCoins(any(), any());
            doAnswer(i -> { ((Consumer<MinimaHtlc.TokenBalance>) i.getArgument(0)).accept(new MinimaHtlc.TokenBalance(2, "10", "10", "0")); return null; })
                    .when(f.minima).tokenBalance(any(), any());
            Order m = new Order(); m.market = TradingContext.MINIMA; m.minimaPublicKey = "0x5678"; m.ethAddress = "0x" + "12".repeat(20);
            List<List<String>> handed = new ArrayList<>();
            f.engine.sellSweep(Arrays.asList(new SwapEngine.SellPart(m, "5", "USDT", "5"), new SwapEngine.SellPart(m, "5", "USDT", "5")),
                    new SwapEngine.SellSweepHost() {
                        public void start(int part, SwapEngine.SellPart p, List<String> c, String total, SwapEngine.StartCb cb) { handed.add(c); }
                        public void report(List<String> lines, boolean done) { }
                    });
            assertEquals("part 2 waits for part 1's lock post", 1, handed.size());
            String queuedCoin = handed.get(0).get(0).equals(a) ? b : a;
            assertTrue(SwapEngine.pinnedForTest().contains(queuedCoin));
            assertEquals(FREE, responderTakes(f, coin(queuedCoin, "5"), coin(FREE, "5")));
        }
    }

    /** The pins expire: a sweep that is torn down never holds a coin for longer than its longest life. */
    @Test public void sweepPinsExpire() throws Exception {
        try (ResponderContextTest.Fixture f = new ResponderContextTest.Fixture(TradingContext.MINIMA)) {
            doAnswer(i -> { ((Consumer<JSONArray>) i.getArgument(0)).accept(new JSONArray().put(coin(N1, "5")).put(coin(N2, "5"))); return null; })
                    .when(f.minima).myNoticeCoins(any(), any());
            f.engine.noticeCoins(2, () -> true, mock(SwapEngine.NoticeCoinsCb.class));
            @SuppressWarnings("unchecked") Map<String, Long> pinned = (Map<String, Long>) field("SELL_PINNED");
            long now = System.currentTimeMillis();
            assertEquals("the notice coins are pinned in SELL_PINNED itself, which expires", new java.util.HashSet<>(Arrays.asList(N1, N2)), pinned.keySet());
            for (Long until : pinned.values()) assertTrue(until <= now + SwapEngine.NOTICE_PIN_MS && until > now);
            for (Map.Entry<String, Long> e : pinned.entrySet()) e.setValue(now - 1);
            assertTrue(SwapEngine.pinnedForTest().isEmpty());
        }
    }

    /** The split's output ids, which the pins rest on: a real node's split (the vector Dexicon's fill.outputCoinId was
     *  checked with), then this test's own independent derivation past a one-byte index. */
    @Test public void theSplitOutputIdsMatchARealNode() throws Exception {
        String in = "0x6EFEB2DBE01CAB3EB62FB57CAA993599440FFE82BCD027F07D439380B9D8355C";
        assertEquals(Arrays.asList("0x59DFFF1D0AA4488DB3E95DA2E4053B88897AAEC6FBB6D1463600A5C92191307D",
                "0x433196F8848C6361C4E921B97B679AD53B7D929F623156E0B2ECFEFCD970BF29"), SwapEngine.splitOutputIds(in, 2));
        for (int k = 0; k < 130; k++) assertEquals(outputId(in, k), SwapEngine.splitOutputIds(in, k + 1).get(k));
    }

    /** SHA3-256(MiniData(coin) || MiniNumber(k)) written out by hand: MiniData = 4-byte big-endian length then the bytes;
     *  MiniNumber = scale byte 0, a length byte, then the two's-complement magnitude. */
    static String outputId(String coin, int k) {
        byte[] id = new byte[32];
        String h = coin.substring(2);
        for (int i = 0; i < 32; i++) id[i] = (byte) Integer.parseInt(h.substring(2 * i, 2 * i + 2), 16);
        byte[] n = java.math.BigInteger.valueOf(k).toByteArray();
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        b.write(0); b.write(0); b.write(0); b.write(32); b.write(id, 0, 32);
        b.write(0); b.write(n.length); b.write(n, 0, n.length);
        byte[] all = b.toByteArray();
        org.bouncycastle.crypto.digests.SHA3Digest d = new org.bouncycastle.crypto.digests.SHA3Digest(256);
        d.update(all, 0, all.length);
        byte[] out = new byte[32]; d.doFinal(out, 0);
        StringBuilder s = new StringBuilder("0x");
        for (byte x : out) s.append(String.format("%02X", x));
        return s.toString();
    }

    static Object field(String name) throws Exception {
        java.lang.reflect.Field f = SwapEngine.class.getDeclaredField(name); f.setAccessible(true); return f.get(null);
    }
}
