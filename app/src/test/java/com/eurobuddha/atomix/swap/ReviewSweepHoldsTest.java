// VENDORED VERBATIM from apks/atomix 0.2.73 app/src/test/java/com/eurobuddha/atomix/swap/ReviewSweepHoldsTest.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
package com.eurobuddha.atomix.swap;

import static org.junit.Assert.*;

import com.eurobuddha.atomix.TradingContext;

import org.bouncycastle.crypto.digests.SHA3Digest;
import org.bouncycastle.util.encoders.Hex;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

/**
 * Review of 0.2.73, findings 9, 10 and 11 (medium): the holds a sweep puts on coins. Driven through the real sell sweep
 * (ParallelSellSweepTest's harness: mocked node, real SwapEngine).
 */
public class ReviewSweepHoldsTest {
    final ParallelSellSweepTest h = new ParallelSellSweepTest();

    @Before public void setup() { h.setup(); }
    @After public void cleanup() { h.cleanup(); }

    /** A Minima output's coin id, derived independently of the app: SHA3-256 over the first input's id (as MiniData:
     *  4-byte length, bytes) and the output index (as MiniNumber: scale 0, length, two's-complement bytes). */
    static String outputId(String firstInput, int k) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] in = Hex.decode(firstInput.substring(2));
        b.write(0); b.write(0); b.write(0); b.write(in.length); b.write(in, 0, in.length);
        byte[] n = BigInteger.valueOf(k).toByteArray();
        b.write(0); b.write(n.length); b.write(n, 0, n.length);
        SHA3Digest d = new SHA3Digest(256); byte[] all = b.toByteArray(); d.update(all, 0, all.length);
        byte[] out = new byte[32]; d.doFinal(out, 0);
        return "0x" + Hex.toHexString(out).toUpperCase();
    }

    @Test public void theDerivationMatchesARealNode() {
        // a real node's split of this input made these two outputs, in this order
        String in = "0x6EFEB2DBE01CAB3EB62FB57CAA993599440FFE82BCD027F07D439380B9D8355C";
        assertEquals("0x59DFFF1D0AA4488DB3E95DA2E4053B88897AAEC6FBB6D1463600A5C92191307D", outputId(in, 0));
        assertEquals("0x433196F8848C6361C4E921B97B679AD53B7D929F623156E0B2ECFEFCD970BF29", outputId(in, 1));
    }

    private static JSONArray coinsWithIds(List<String> ids, String amount) throws Exception {
        JSONArray a = new JSONArray();
        for (String id : ids)
            a.put(new JSONObject().put("coinid", id).put("tokenid", TradingContext.MXUSDT.tokenId).put("amount", "0.0000001").put("tokenamount", amount));
        return a;
    }

    /** Finding 9, the reviewer's scenario: a sell sweep splits its funding; responders answer during the sweep and take
     *  coins at depth one. The split's exact outputs must be held for the sweep from the moment it is built (an incoming
     *  buy skips every SWEEP_HELD coin), and still reach the sweep's own parts at depth three. */
    @Test public void aSplitsExactOutputsAreHeldForItsPartsFromTheMomentItIsBuilt() throws Exception {
        List<String> outs = Arrays.asList(outputId(ParallelSellSweepTest.coin(1), 0), outputId(ParallelSellSweepTest.coin(1), 1),
                outputId(ParallelSellSweepTest.coin(1), 2));
        h.coinReads.add(ParallelSellSweepTest.coins("30"));
        h.coinReads.add(new JSONArray());
        h.coinReads.add(coinsWithIds(outs, "10"));
        h.depthReads = Collections.singletonList(1);
        List<Runnable> polls = h.heldPolls();
        h.sweep("10", "10", "10");
        assertEquals(1, h.splits.size());
        assertTrue("the three outputs are held as soon as the split is built: " + SwapEngine.sweepHeldForTest(),
                SwapEngine.sweepHeldForTest().containsAll(outs));
        h.splitCb(0).ok(ParallelSellSweepTest.SPLIT_TX);
        polls.remove(0).run();   // mined, 1 deep: a responder reading now skips all three
        assertTrue(SwapEngine.sweepHeldForTest().containsAll(outs));
        polls.remove(0).run();   // 3 deep: the sweep's own parts take them
        assertEquals(3, h.locks.size());
        assertEquals(new HashSet<>(outs), new HashSet<>(Arrays.asList(h.coinsOf(0).get(0), h.coinsOf(1).get(0), h.coinsOf(2).get(0))));
        for (int k = 0; k < 3; k++) h.cbOf(k).ok("0x" + "ee".repeat(32));
        assertTrue("nothing stays held", SwapEngine.sweepHeldForTest().isEmpty());
    }

    /** Finding 10: a coin any sweep holds (here a buy part's notice coin) keeps wallet maintenance out. */
    @Test public void aCoinASweepHoldsKeepsTheConsolidationOut() {
        com.eurobuddha.atomix.MainActivity.SWEEP_ACTIVE = false;
        SwapEngine.SWEEP_HELD.add("0x" + "9A".repeat(32));
        boolean admitted = SwapEngine.beginConsolidate();
        if (admitted) SwapEngine.endConsolidate();
        assertFalse("beginConsolidate must refuse while a sweep holds a coin", admitted);
    }

    /** Finding 11, the reviewer's scenario: the engine is torn down while a sell split awaits mining. No callback remains
     *  to release the holds, which never expire: the split's input must go to the bounded pins, its outputs (nothing
     *  signed them) free at once. */
    @Test public void anEngineTornDownWhileItsSplitAwaitsMiningGivesBackItsHolds() throws Exception {
        h.coinReads.add(ParallelSellSweepTest.coins("30"));
        h.coinReads.add(new JSONArray());
        List<Runnable> polls = h.heldPolls();
        h.sweep("10", "10", "10");
        h.splitCb(0).ok(ParallelSellSweepTest.SPLIT_TX);
        assertTrue(SwapEngine.sweepHeldForTest().contains(ParallelSellSweepTest.coin(1)));
        h.engine.shutdown();
        assertTrue("no static hold survives the engine: " + SwapEngine.sweepHeldForTest(), SwapEngine.sweepHeldForTest().isEmpty());
        assertTrue("the input may be in the posted split: pinned, for CP_LOCK_TIMEOUT_SECS only",
                SwapEngine.pinnedForTest().contains(ParallelSellSweepTest.coin(1)));
        int reads = h.coinReadCount;
        for (Runnable p : new ArrayList<>(polls)) p.run();   // a delayed step of the dead sweep
        assertEquals("a stopped sweep reads and locks nothing", reads, h.coinReadCount);
        assertEquals(0, h.locks.size());
    }

    /** Re-review of 0.2.73 (N3), the reviewer's scenario: the Activity is destroyed while the sweep's first coin read is
     *  outstanding. Shutdown finds no holds; the read's callback then arrives (NodeApi keeps callback chains alive) and must
     *  not plan, split or hold — no later step would ever release what it held. */
    @Test public void aCoinReadAnsweredAfterTeardownHoldsNothing() throws Exception {
        final List<java.util.function.Consumer<JSONArray>> pending = new ArrayList<>();
        org.mockito.Mockito.doAnswer(i -> { pending.add(i.getArgument(0)); return null; })
                .when(h.minima).mySpendableCoins(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        h.sweep("10", "10", "10");
        assertEquals("the read is out", 1, pending.size());
        h.engine.shutdown();
        pending.get(0).accept(ParallelSellSweepTest.coins("30"));   // one coin: the plan would split it three ways
        assertTrue("nothing held after teardown: " + SwapEngine.sweepHeldForTest(), SwapEngine.sweepHeldForTest().isEmpty());
        assertTrue("no split built", h.splits.isEmpty());
        assertTrue("no lock", h.locks.isEmpty());
    }

    /** N3, the buy side: a notice-coin read answered after teardown picks and holds nothing. */
    @Test public void aNoticeCoinReadAnsweredAfterTeardownHoldsNothing() throws Exception {
        final List<java.util.function.Consumer<JSONArray>> pending = new ArrayList<>();
        org.mockito.Mockito.doAnswer(i -> { pending.add(i.getArgument(0)); return null; })
                .when(h.minima).myNoticeCoins(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        final List<List<String[]>> ready = new ArrayList<>();
        h.engine.noticeCoins(2, () -> true, new SwapEngine.NoticeCoinsCb() {
            public void ready(List<String[]> perPart) { ready.add(perPart); }
            public void waiting(String why) { }
        });
        assertEquals(1, pending.size());
        h.engine.shutdown();
        JSONArray minimaCoins = new JSONArray();
        for (int k = 1; k <= 3; k++) minimaCoins.put(new JSONObject().put("coinid", ParallelSellSweepTest.coin(k)).put("tokenid", "0x00").put("amount", "1"));
        pending.get(0).accept(minimaCoins);
        assertTrue("nothing held after teardown: " + SwapEngine.sweepHeldForTest(), SwapEngine.sweepHeldForTest().isEmpty());
        assertTrue("no coins handed out", ready.isEmpty());
    }

    /** Re-review of 0.2.73 (11): a release gives back only the releasing engine's own holds. Here the foreground engine
     *  ends its sweep and releases a coin the service engine's running sweep holds. */
    @Test public void anEngineReleasesOnlyItsOwnHolds() throws Exception {
        final List<java.util.function.Consumer<JSONArray>> pending = new ArrayList<>();
        org.mockito.Mockito.doAnswer(i -> { pending.add(i.getArgument(0)); return null; })
                .when(h.minima).myNoticeCoins(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        final List<List<String[]>> ready = new ArrayList<>();
        h.engine.noticeCoins(1, () -> true, new SwapEngine.NoticeCoinsCb() {
            public void ready(List<String[]> perPart) { ready.add(perPart); }
            public void waiting(String why) { }
        });
        pending.get(0).accept(new JSONArray().put(new JSONObject().put("coinid", ParallelSellSweepTest.coin(1)).put("tokenid", "0x00").put("amount", "1")));
        assertEquals(1, ready.size());
        String held = ready.get(0).get(0)[0];
        assertTrue(SwapEngine.sweepHeldForTest().contains(held));
        SwapEngine other = new SwapEngine(org.mockito.Mockito.mock(com.eurobuddha.comms.NodeApi.class), h.minima, h.db,
                org.mockito.Mockito.mock(com.eurobuddha.atomix.eth.EthWallet.class), org.mockito.Mockito.mock(android.os.Handler.class),
                org.mockito.Mockito.mock(SwapEngine.Notifier.class));
        try {
            other.releaseSweepHeld(Collections.singleton(held));
            assertTrue("another engine's hold stays: " + SwapEngine.sweepHeldForTest(), SwapEngine.sweepHeldForTest().contains(held));
            h.engine.releaseSweepHeld(Collections.singleton(held));
            assertFalse("its own engine gives it back", SwapEngine.sweepHeldForTest().contains(held));
        } finally { other.shutdown(); }
    }
}
