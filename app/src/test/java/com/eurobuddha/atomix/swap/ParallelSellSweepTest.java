// VENDORED VERBATIM from apks/atomix 0.2.57 app/src/test/java/com/eurobuddha/atomix/swap/ParallelSellSweepTest.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
package com.eurobuddha.atomix.swap;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import android.content.SharedPreferences;
import android.os.Handler;

import com.eurobuddha.atomix.Handover;
import com.eurobuddha.atomix.TradingContext;
import com.eurobuddha.atomix.eth.EthNet;
import com.eurobuddha.atomix.eth.EthRpc;
import com.eurobuddha.atomix.eth.EthWallet;
import com.eurobuddha.comms.NodeApi;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.Consumer;

/** 0.2.53, the owner's rule (30 Nov 2026): the parts of a sweep are independent — best price first, then in parallel
 *  wherever the wallet's coins allow; one part failing, being refused or waiting never stops another. */
public class ParallelSellSweepTest {
    MinimaHtlc minima; SwapDb db; SwapEngine engine; TradingContext saved;
    final Map<String, SwapDb.Swap> rows = new HashMap<>();
    final Map<String, List<SwapDb.Event>> events = new HashMap<>();
    /** Each lockFromCoins call: its coins, amount, hash and callback (answered by the test). */
    final List<Object[]> locks = new ArrayList<>();
    final List<Integer> started = new ArrayList<>();
    List<String> lastLines; boolean finished;
    int secrets;
    /** What mySpendableCoins answers, read by read (the last one repeats). */
    List<JSONArray> coinReads = new ArrayList<>();
    String unconfirmed = "0";
    /** When non-empty, what `unconfirmed` reads at each coin read, read by read (the last one repeats): a real node,
     *  whose posted lock's change is in NO balance while in the mempool, then unconfirmed once mined, then a spendable
     *  coin at depth 3 (and no longer unconfirmed). */
    List<String> unconfirmedReads = new ArrayList<>();
    int coinReadCount;

    @Before public void setup() {
        saved = TradingContext.active();
        TradingContext.setActive(TradingContext.MXUSDT, null);
        Handover.load(mock(SharedPreferences.class));
        com.eurobuddha.atomix.IdentityWatch.resetForTest();
        SwapEngine.clearRetryMarkersForTest();
        SwapEngine.clearPinnedForTest();
        minima = mock(MinimaHtlc.class);
        when(minima.ready()).thenReturn(true);
        when(minima.activeToken()).thenReturn(TradingContext.MXUSDT.tokenId);
        EthWallet wallet = mock(EthWallet.class);
        when(wallet.ready()).thenReturn(true);
        when(wallet.address()).thenReturn("0x" + "34".repeat(20));
        db = mock(SwapDb.class);
        Handler ui = mock(Handler.class);
        when(ui.post(any())).thenAnswer(i -> { ((Runnable) i.getArgument(0)).run(); return true; });
        when(ui.postDelayed(any(), anyLong())).thenAnswer(i -> { ((Runnable) i.getArgument(0)).run(); return true; });
        engine = new SwapEngine(mock(NodeApi.class), minima, db, wallet, ui, mock(SwapEngine.Notifier.class));
        engine.setMyMinimaPk("0x" + "bb".repeat(32));
        engine.setMyPubkeys(Collections.singleton("0x" + "bb".repeat(32)));
        engine.setNetwork(mock(EthRpc.class), EthNet.MAINNET);
        doAnswer(i -> { ((MinimaHtlc.SecretCb) i.getArgument(0)).ok("0x" + "aa".repeat(32), hash(++secrets)); return null; }).when(minima).generateSecret(any());
        doAnswer(i -> { ((MinimaHtlc.BlockCb) i.getArgument(0)).ok(900); return null; }).when(minima).currentBlock(any());
        doAnswer(i -> { SwapDb.Swap s = i.getArgument(0); rows.put(s.hash, s); return null; }).when(db).prepareInitiator(any(), any(), any(), any());
        when(db.getSwap(anyString())).thenAnswer(i -> rows.get(i.<String>getArgument(0)));
        doAnswer(i -> { SwapDb.Swap s = rows.get(i.<String>getArgument(0)); if (s != null) s.status = i.getArgument(1); return null; }).when(db).setSwapStatus(anyString(), any());
        doAnswer(i -> {
            SwapDb.Event e = new SwapDb.Event(); e.event = i.getArgument(1); e.token = i.getArgument(2); e.note = i.getArgument(4);
            events.computeIfAbsent(i.getArgument(0), k -> new ArrayList<>()).add(0, e); return null;
        }).when(db).logEvent(anyString(), any(), any(), any(), any());
        when(db.getEvents(anyString())).thenAnswer(i -> new ArrayList<>(events.getOrDefault(i.<String>getArgument(0), Collections.emptyList())));
        when(db.hasEvent(anyString(), any())).thenAnswer(i -> events.getOrDefault(i.<String>getArgument(0), Collections.emptyList())
                .stream().anyMatch(e -> e.event.equals(i.getArgument(1))));
        doAnswer(i -> {
            locks.add(new Object[]{new ArrayList<>((List<String>) i.getArgument(0)), i.getArgument(1), i.getArgument(2), i.getArgument(7), i.getArgument(11)});
            return null;
        }).when(minima).lockFromCoins(anyList(), any(), any(), any(), any(), any(), any(), any(), anyInt(), any(),
                any(java.util.function.BooleanSupplier.class), any(MinimaHtlc.PostCb.class));
        doAnswer(i -> {
            JSONArray r = coinReads.get(Math.min(coinReadCount, coinReads.size() - 1));
            if (!unconfirmedReads.isEmpty()) unconfirmed = unconfirmedReads.get(Math.min(coinReadCount, unconfirmedReads.size() - 1));
            coinReadCount++;
            ((Consumer<JSONArray>) i.getArgument(0)).accept(r); return null;
        }).when(minima).mySpendableCoins(any(), any());
        doAnswer(i -> { ((Consumer<MinimaHtlc.TokenBalance>) i.getArgument(0)).accept(new MinimaHtlc.TokenBalance(1, "0", "0", unconfirmed)); return null; })
                .when(minima).tokenBalance(any(), any());
    }

    @After public void cleanup() {
        SwapEngine.ageStartMarkersForTest(SwapEngine.START_MARKER_TTL_MS + 1);
        SwapEngine.initiatorStarting();
        SwapEngine.clearPinnedForTest();
        engine.shutdown();
        com.eurobuddha.atomix.IdentityWatch.resetForTest();
        TradingContext.setActive(saved, null);
    }

    static String hash(int n) { return "0x" + String.format("%064x", n); }
    static String coin(int n) { return "0x" + String.format("%064X", 0xC0000 + n); }

    static JSONArray coins(String... amounts) throws Exception {
        JSONArray a = new JSONArray();
        for (int k = 0; k < amounts.length; k++)
            a.put(new JSONObject().put("coinid", coin(k + 1)).put("tokenid", TradingContext.MXUSDT.tokenId).put("amount", "0.0000001").put("tokenamount", amounts[k]));
        return a;
    }

    static Order maker() {
        Order m = new Order(); m.market = TradingContext.MXUSDT; m.minimaPublicKey = "0x5678"; m.ethAddress = "0x" + "12".repeat(20);
        return m;
    }

    private void sweep(String... sells) {
        List<SwapEngine.SellPart> parts = new ArrayList<>();
        for (String s : sells) parts.add(new SwapEngine.SellPart(maker(), s, "USDT", "5"));
        engine.sellSweep(parts, new SwapEngine.SellSweepHost() {
            public void start(int part, SwapEngine.SellPart p, List<String> c, String total, SwapEngine.StartCb cb) {
                started.add(part);
                engine.startMinimaToErc20(p.maker, p.sell, p.symbol, p.buy, c, total, cb);
            }
            public void report(List<String> lines, boolean done) { lastLines = lines; finished = done; }
        });
    }

    @SuppressWarnings("unchecked") private List<String> coinsOf(int lock) { return (List<String>) locks.get(lock)[0]; }
    private MinimaHtlc.PostCb cbOf(int lock) { return (MinimaHtlc.PostCb) locks.get(lock)[4]; }

    // ------------------------------------------------------------------------------------------------ parallel locks

    @Test public void threePartsWithThreeCoinsLockAtOnceBestPriceFirst() throws Exception {
        coinReads.add(coins("9", "5", "7"));
        Handler ui = mock(Handler.class);   // no poll ever runs: everything below happens in the sweep's first step
        when(ui.post(any())).thenAnswer(i -> { ((Runnable) i.getArgument(0)).run(); return true; });
        engine = rebuild(ui);
        sweep("5", "7", "9");   // best price first, as the sweep planner orders them (never by size)
        assertEquals("all three locks are out at once, before any has answered and with no poll", 3, locks.size());
        assertEquals(1, coinReadCount);
        assertEquals(Arrays.asList(0, 1, 2), started);
        assertEquals(Collections.singletonList(coin(2)), coinsOf(0));   // the 5 coin for the 5 part
        assertEquals(Collections.singletonList(coin(3)), coinsOf(1));
        assertEquals(Collections.singletonList(coin(1)), coinsOf(2));
        assertEquals("5", locks.get(0)[1]);
        assertFalse(finished);
        assertEquals(new HashSet<>(Arrays.asList(coin(1), coin(2), coin(3))), SwapEngine.pinnedForTest());
        assertFalse("no consolidation while parts hold coins", SwapEngine.beginConsolidate());
        for (int k = 0; k < 3; k++) cbOf(k).ok("0x" + "ee".repeat(32));
        assertTrue(finished);
        for (int k = 0; k < 3; k++) assertEquals("Part " + (k + 1) + " of 3 (" + (5 + 2 * k) + " MxUSD): locked, swap " + locks.get(k)[3], lastLines.get(k));
        assertTrue("a posted lock's coins are spent in the mempool: released", SwapEngine.pinnedForTest().isEmpty());
    }

    private static JSONArray changeCoin(int n, String amount) throws Exception {
        return new JSONArray().put(new JSONObject().put("coinid", coin(n)).put("tokenid", TradingContext.MXUSDT.tokenId)
                .put("amount", "0.0000001").put("tokenamount", amount));
    }

    /** A test-held poll queue: each sweep poll is captured, run only when the test says. */
    private List<Runnable> heldPolls() {
        Handler ui = mock(Handler.class);
        when(ui.post(any())).thenAnswer(i -> { ((Runnable) i.getArgument(0)).run(); return true; });
        List<Runnable> polls = new ArrayList<>();
        when(ui.postDelayed(any(), anyLong())).thenAnswer(i -> { polls.add(i.getArgument(0)); return true; });
        engine = rebuild(ui);
        return polls;
    }

    /** 30 Nov 2026: one 110.1 coin; part 1 (0.007708, best price) takes it; part 2 (110.092292) needs part 1's change.
     *  0.2.54 (review of 0.2.53): the node modelled as it is — part 1's change is in NO balance while its lock sits in the
     *  mempool, then unconfirmed once mined, then a spendable coin at depth 3. 0.2.53 dropped part 1's change from what
     *  was still coming the moment part 1 answered, so the first poll found nothing coming and reported part 2 unfundable:
     *  the 30 Nov incident again. */
    @Test public void theThirtiethOfNovemberLocksTheBestPartFirstAndTheOtherWhenItsChangeIsSpendable() throws Exception {
        coinReads.add(coins("110.1"));                                   // read 1: the sweep's first plan
        coinReads.add(new JSONArray()); coinReads.add(new JSONArray());  // reads 2-3: the lock in the mempool
        coinReads.add(new JSONArray()); coinReads.add(new JSONArray());  // reads 4-5: mined, depth 1-2
        coinReads.add(changeCoin(9, "110.092292"));                      // read 6: depth 3, spendable
        unconfirmedReads.addAll(Arrays.asList("0", "0", "0", "110.092292", "110.092292", "0"));
        List<Runnable> polls = heldPolls();
        sweep("0.007708", "110.092292");
        assertEquals("only the best-priced part can be funded now", 1, locks.size());
        assertEquals(Collections.singletonList(coin(1)), coinsOf(0));
        assertTrue(lastLines.get(1), lastLines.get(1).contains("waiting for change to become spendable (have 0 MxUSD spendable, need 110.092292 MxUSD)"));
        cbOf(0).ok("0x" + "ee".repeat(32));
        polls.remove(0).run();   // the change is in the mempool: in no balance at all
        assertFalse("part 2 still waits for part 1's change", finished);
        assertTrue(lastLines.get(1), lastLines.get(1).contains("waiting for change to become spendable"));
        while (!polls.isEmpty() && locks.size() < 2) polls.remove(0).run();
        assertEquals(2, locks.size());
        assertEquals("part 2 locks from part 1's change, once spendable", Collections.singletonList(coin(9)), coinsOf(1));
        assertEquals("110.092292", locks.get(1)[1]);
        assertEquals("five polls: two in the mempool, two mined, then spendable", 6, coinReadCount);
        cbOf(1).ok("0x" + "ef".repeat(32));
        assertTrue(finished);
        assertTrue(lastLines.get(0).endsWith(": locked, swap " + hash(1)));
        assertTrue(lastLines.get(1).endsWith(": locked, swap " + hash(2)));
    }

    /** Review of 0.2.53: three parts on ONE coin. Each hop of change needs mining plus 3 blocks; here each takes 20 polls
     *  (200 s), two hops 400 s against a 300-s wait. Every lock restarts the wait of the parts still waiting. */
    @Test public void threePartsOnOneCoinEachLockRestartsTheWait() throws Exception {
        coinReads.add(coins("30"));
        for (int k = 0; k < 20; k++) coinReads.add(new JSONArray());
        coinReads.add(changeCoin(8, "20"));
        for (int k = 0; k < 20; k++) coinReads.add(new JSONArray());
        coinReads.add(changeCoin(9, "10"));
        List<Runnable> polls = heldPolls();
        sweep("10", "10", "10");
        cbOf(0).ok("0x" + "ee".repeat(32));
        int answered = 1;
        while (!polls.isEmpty() && !finished) {
            polls.remove(0).run();
            while (answered < locks.size()) cbOf(answered++).ok("0x" + "ee".repeat(32));
        }
        assertEquals("part 3 locks from part 2's change", 3, locks.size());
        assertEquals(Collections.singletonList(coin(8)), coinsOf(1));
        assertEquals(Collections.singletonList(coin(9)), coinsOf(2));
        assertTrue(finished);
        for (String l : lastLines) assertTrue(l, l.contains(": locked, swap "));
    }

    /** The restarted wait is bounded: a part that never becomes fundable is still not sent once a whole wait passes with
     *  no lock — the restart happens only when a part locks (or may have), and each part answers once. */
    @Test public void aWaitRestartedByALockStillEnds() throws Exception {
        coinReads.add(coins("30")); coinReads.add(new JSONArray());   // then spent in the mempool: never offered again
        List<Runnable> polls = heldPolls();
        sweep("10", "10");
        int waitPolls = (int) (SwapEngine.SENDABLE_WAIT_MS / SwapEngine.SENDABLE_POLL_MS);
        for (int k = 0; k < waitPolls - 2; k++) polls.remove(0).run();
        assertFalse(finished);
        cbOf(0).ok("0x" + "ee".repeat(32));   // late answer: the wait starts over
        for (int k = 0; k < waitPolls - 2; k++) { assertFalse("still inside the restarted wait", finished); polls.remove(0).run(); }
        assertFalse("still inside the restarted wait", finished);
        while (!polls.isEmpty() && !finished) polls.remove(0).run();
        assertTrue(finished);
        assertTrue(lastLines.get(1), lastLines.get(1).contains("not sent: its change did not become spendable in time"));
        assertEquals("the first plan, then two waits' worth of polls", 1 + (waitPolls - 2) + waitPolls + 1, coinReadCount);
    }

    /** 0.2.55: however many locks restart the per-part wait, the sweep's waiting ends at SELL_SWEEP_MAX_WAIT_MS in total
     *  (settlement stands down while a sweep runs). Five parts chained on one coin, each change arriving 28 polls after
     *  its lock: the last part is not sent at the limit instead of getting a fifth five minutes. */
    @Test public void theWholeSweepsWaitingIsBoundedHoweverManyLocksRestartIt() throws Exception {
        coinReads.add(coins("50"));
        for (int part = 0; part < 4; part++) {
            for (int k = 0; k < 28; k++) coinReads.add(new JSONArray());
            coinReads.add(changeCoin(8 + part, String.valueOf(40 - 10 * part)));
        }
        for (int k = 0; k < 28; k++) coinReads.add(new JSONArray());   // part 5's change would need a fifth wait
        List<Runnable> polls = heldPolls();
        sweep("10", "10", "10", "10", "10");
        cbOf(0).ok("0x" + "ee".repeat(32));
        int answered = 1;
        while (!polls.isEmpty() && !finished) {
            polls.remove(0).run();
            while (answered < locks.size()) cbOf(answered++).ok("0x" + "ee".repeat(32));
        }
        int limit = (int) (SwapEngine.SELL_SWEEP_MAX_WAIT_MS / SwapEngine.SENDABLE_POLL_MS);
        assertTrue(finished);
        assertTrue("stopped at the total limit, read " + coinReadCount + " times", coinReadCount <= limit + 2);
        assertEquals("four parts locked inside the limit", 4, locks.size());
        assertTrue(lastLines.get(4), lastLines.get(4).contains("not sent: its change did not become spendable in time"));
    }

    /** A lock that MAY have gone out restarts the wait too (its change may come), and keeps its change counted. */
    @Test public void aLockThatMayHaveGoneOutRestartsTheWait() throws Exception {
        coinReads.add(coins("30")); coinReads.add(new JSONArray());
        List<Runnable> polls = heldPolls();
        sweep("10", "10");
        int waitPolls = (int) (SwapEngine.SENDABLE_WAIT_MS / SwapEngine.SENDABLE_POLL_MS);
        for (int k = 0; k < waitPolls - 2; k++) polls.remove(0).run();
        cbOf(0).err("POSTED:" + NodeApi.ERR_WRITE_UNCERTAIN);
        for (int k = 0; k < waitPolls - 2; k++) { assertFalse("still waiting: part 1's change may be coming", finished); polls.remove(0).run(); }
        assertFalse("still waiting: part 1's change may be coming", finished);
        assertTrue(lastLines.get(1), lastLines.get(1).contains("waiting for change"));
    }

    /** Review of 0.2.53: a part the Trading Account could not post in one transaction (more than SELL_PART_MAX_COINS
     *  coins) is not sent at once, saying why, instead of being handed coins the wallet refuses at the lock. */
    @Test public void aPartNeedingMoreCoinsThanOneTransactionCarriesIsNotSentWithTheReason() throws Exception {
        coinReads.add(coins("1", "1", "1", "1", "1", "1", "1", "1"));
        sweep("7.5");
        assertEquals("nothing was locked", 0, locks.size());
        assertTrue(finished);
        assertEquals("Part 1 of 1 (7.5 MxUSD): not sent: it needs more than 6 of the wallet's coins, more than one Trading Account"
                + " transaction can carry — consolidate first, the wallet screen's CONSOLIDATE (have 8 MxUSD spendable in 8 coins,"
                + " need 7.5 MxUSD)", lastLines.get(0));
        assertEquals(6, SwapEngine.SELL_PART_MAX_COINS);
        assertEquals(com.eurobuddha.account.VirtualWallet.MAX_CONSOLIDATE_INPUTS, SwapEngine.SELL_PART_MAX_COINS);
        // six coins do carry it
        locks.clear(); coinReads.clear(); coinReadCount = 0;
        coinReads.add(coins("1", "1", "1", "1", "1", "1", "1", "1"));
        sweep("6");
        assertEquals(1, locks.size());
        assertEquals(6, coinsOf(0).size());
    }

    private SwapEngine rebuild(Handler ui) {
        engine.shutdown();
        EthWallet wallet = mock(EthWallet.class);
        when(wallet.ready()).thenReturn(true);
        when(wallet.address()).thenReturn("0x" + "34".repeat(20));
        SwapEngine e = new SwapEngine(mock(NodeApi.class), minima, db, wallet, ui, mock(SwapEngine.Notifier.class));
        e.setMyMinimaPk("0x" + "bb".repeat(32));
        e.setMyPubkeys(Collections.singleton("0x" + "bb".repeat(32)));
        e.setNetwork(mock(EthRpc.class), EthNet.MAINNET);
        return e;
    }

    @Test public void aRefusedMiddlePartDoesNotStopThePartsAfterIt() throws Exception {
        coinReads.add(coins("5", "7", "9"));
        sweep("5", "7", "9");
        assertEquals(3, locks.size());
        cbOf(1).err("The node did not validate the complete transaction and signatures. Nothing was posted.");   // before txnpost
        cbOf(0).ok("0x01"); cbOf(2).ok("0x02");
        assertTrue(finished);
        assertTrue(lastLines.get(0), lastLines.get(0).contains(": locked"));
        assertEquals("Part 2 of 3 (7 MxUSD): failed: The node did not validate the complete transaction and signatures. Nothing was posted.", lastLines.get(1));
        assertTrue(lastLines.get(2), lastLines.get(2).contains(": locked"));
        String refusedHash = (String) locks.get(1)[3];
        assertEquals("the refused part's row is closed as never locked", SwapDb.ST_ERROR, rows.get(refusedHash).status);
        assertTrue(SwapEngine.neverLockedReason(events.get(refusedHash)).contains("Nothing was posted"));
        assertTrue("its coin is free at once", SwapEngine.pinnedForTest().isEmpty());
    }

    @Test public void aLockThatMayHavePostedKeepsItsRowOpenAndItsCoinsReserved() throws Exception {
        coinReads.add(coins("5", "7"));
        sweep("5", "7");
        cbOf(0).err("POSTED:" + NodeApi.ERR_WRITE_UNCERTAIN);
        cbOf(1).ok("0x02");
        assertTrue(finished);
        // 0.2.54: the internal tag never reaches the person; the line says the lock MAY have gone out and the card stays
        assertEquals("Part 1 of 2 (5 MxUSD): MAY have locked (" + NodeApi.ERR_WRITE_UNCERTAIN + "): its swap card stays open"
                + " until the lock is found or refunded", lastLines.get(0));
        assertFalse(lastLines.get(0).contains("POSTED:"));
        assertEquals(SwapDb.ST_STARTED, rows.get((String) locks.get(0)[3]).status);
        assertEquals("held until the timeout: never re-used while the lock may have landed", Collections.singleton(coin(1)), SwapEngine.pinnedForTest());
        String[] err = {null};
        engine.startMinimaToErc20(maker(), "5", "USDT", "5", Collections.singletonList(coin(1)), "5",
                new SwapEngine.StartCb() { public void ok(String h) { fail(); } public void err(String m) { err[0] = m; } });
        assertEquals("Wallet busy — wait for the current lock or consolidation", err[0]);
        err[0] = null;
        engine.startMinimaToErc20(maker(), "5", "USDT", "5", new SwapEngine.StartCb() { public void ok(String h) {} public void err(String m) { err[0] = m; } });
        assertEquals("the single sell's node coin choice waits too", "Wallet busy — wait for the current lock or consolidation", err[0]);
    }

    @Test public void aPartTheWalletCannotFundIsNotSentAtOnceAndTheRestCarryOn() throws Exception {
        coinReads.add(coins("5"));
        sweep("5", "50");
        assertEquals(1, locks.size());
        assertEquals("Part 2 of 2 (50 MxUSD): not sent: the wallet cannot fund it (have 0 MxUSD spendable, need 50 MxUSD,"
                + " and only 0 MxUSD is still confirming)", lastLines.get(1));
        cbOf(0).ok("0x01");
        assertTrue(finished);
    }

    @Test public void aWaitingPartTimesOutAloneWithExactFigures() throws Exception {
        coinReads.add(coins("5", "2"));
        unconfirmed = "100";   // something is confirming, but it never becomes spendable
        sweep("5", "50");
        cbOf(0).ok("0x01");
        assertTrue(finished);
        assertEquals("Part 2 of 2 (50 MxUSD): not sent: its change did not become spendable in time (have 2 MxUSD spendable, need 50 MxUSD)", lastLines.get(1));
        assertEquals("one read, then a read every poll for the whole wait", (int) (SwapEngine.SENDABLE_WAIT_MS / SwapEngine.SENDABLE_POLL_MS) + 1, coinReadCount);
    }

    @Test public void theSamePartChecksApplyToEveryPart() throws Exception {
        coinReads.add(coins("5", "7"));
        List<SwapEngine.SellPart> parts = Arrays.asList(new SwapEngine.SellPart(maker(), "5", "USDT", "0.5"),   // under $1
                new SwapEngine.SellPart(maker(), "7", "USDT", "7"));
        engine.sellSweep(parts, new SwapEngine.SellSweepHost() {
            public void start(int part, SwapEngine.SellPart p, List<String> c, String total, SwapEngine.StartCb cb) {
                engine.startMinimaToErc20(p.maker, p.sell, p.symbol, p.buy, c, total, cb);
            }
            public void report(List<String> lines, boolean done) { lastLines = lines; finished = done; }
        });
        assertEquals("only the part worth $1 or more locks", 1, locks.size());
        assertEquals(Collections.singletonList(coin(2)), coinsOf(0));
        assertTrue(lastLines.get(0), lastLines.get(0).contains("failed: Not started, nothing was locked. The smallest swap is $1"));
        assertEquals("the refused part's coin was released", Collections.singleton(coin(2)), SwapEngine.pinnedForTest());
    }

    /** The host's start is asynchronous (it re-reads the chain tip for the stale-maker check first): a coin handed to a part
     *  still starting is never offered to a waiting part on the next poll. */
    @Test public void aCoinHandedToAStartingPartIsNotOfferedAgain() throws Exception {
        coinReads.add(coins("10"));
        unconfirmed = "100";   // part 2 waits and polls while part 1 is still starting
        List<Runnable> pendingStarts = new ArrayList<>();
        List<List<String>> handed = new ArrayList<>();
        engine.sellSweep(Arrays.asList(new SwapEngine.SellPart(maker(), "5", "USDT", "5"), new SwapEngine.SellPart(maker(), "5", "USDT", "5")),
                new SwapEngine.SellSweepHost() {
                    public void start(int part, SwapEngine.SellPart p, List<String> c, String total, SwapEngine.StartCb cb) {
                        handed.add(c);
                        pendingStarts.add(() -> engine.startMinimaToErc20(p.maker, p.sell, p.symbol, p.buy, c, total, cb));
                    }
                    public void report(List<String> lines, boolean done) { lastLines = lines; finished = done; }
                });
        assertEquals("the one coin went to part 1 only, through every poll of part 2's wait", 1, handed.size());
        assertTrue(lastLines.get(1), lastLines.get(1).contains("not sent: its change did not become spendable in time"));
        pendingStarts.get(0).run();
        assertEquals(1, locks.size());
    }

    @Test public void twoPartsCanNeverReserveOneCoin() {
        String[] err = {null};
        engine.startMinimaToErc20(maker(), "5", "USDT", "5", Collections.singletonList(coin(1)), "5",
                new SwapEngine.StartCb() { public void ok(String h) {} public void err(String m) { err[0] = m; } });
        assertNull(err[0]);
        engine.startMinimaToErc20(maker(), "5", "USDT", "5", Arrays.asList(coin(2), coin(1)), "10",
                new SwapEngine.StartCb() { public void ok(String h) {} public void err(String m) { err[0] = m; } });
        assertEquals("Wallet busy — wait for the current lock or consolidation", err[0]);
        assertEquals(1, locks.size());
        err[0] = null;
        engine.startMinimaToErc20(maker(), "5", "USDT", "5", Arrays.asList(coin(3), coin(3)), "10",
                new SwapEngine.StartCb() { public void ok(String h) {} public void err(String m) { err[0] = m; } });
        assertNotNull("one coin twice in one part", err[0]);
    }

    // ------------------------------------------------------------------------------------------------ the plan itself

    /** Randomised, property-style: whatever the coins and parts, no coin funds two parts, every funded part is covered by
     *  coins that exist, at most SELL_PART_MAX_COINS each, and the parts keep their order. */
    @Test public void noCoinIsEverAssignedToTwoParts() {
        Random r = new Random(30_11_2026L);
        for (int run = 0; run < 3000; run++) {
            LinkedHashMap<String, BigDecimal> coins = new LinkedHashMap<>();
            int n = r.nextInt(12);
            for (int k = 0; k < n; k++) coins.put(coin(k), BigDecimal.valueOf(r.nextInt(2_000_000) + 1, 6 - r.nextInt(3)));
            List<BigDecimal> parts = new ArrayList<>();
            int m = 1 + r.nextInt(6);
            for (int k = 0; k < m; k++) parts.add(BigDecimal.valueOf(r.nextInt(3_000_000), 6));
            List<List<String>> plan = SwapEngine.planSellFunding(coins, parts);
            assertEquals(m, plan.size());
            Set<String> seen = new HashSet<>();
            for (int k = 0; k < m; k++) {
                List<String> pick = plan.get(k);
                if (pick == null) continue;
                assertTrue(parts.get(k).signum() > 0);
                assertTrue(pick.size() <= SwapEngine.SELL_PART_MAX_COINS);
                BigDecimal sum = BigDecimal.ZERO;
                for (String c : pick) { assertTrue("coin given twice: " + c, seen.add(c)); assertTrue(coins.containsKey(c)); sum = sum.add(coins.get(c)); }
                assertTrue("covers its part", sum.compareTo(parts.get(k)) >= 0);
            }
            // an unfunded part could not have been funded from the coins left after the parts before it
            Set<String> before = new HashSet<>();
            for (int k = 0; k < m; k++) {
                if (plan.get(k) == null && parts.get(k).signum() > 0) {
                    BigDecimal left = BigDecimal.ZERO;
                    for (Map.Entry<String, BigDecimal> c : coins.entrySet()) if (!before.contains(c.getKey())) left = left.add(c.getValue());
                    List<BigDecimal> sorted = new ArrayList<>();
                    for (Map.Entry<String, BigDecimal> c : coins.entrySet()) if (!before.contains(c.getKey())) sorted.add(c.getValue());
                    sorted.sort(Collections.reverseOrder());
                    BigDecimal best = BigDecimal.ZERO;
                    for (int j = 0; j < Math.min(sorted.size(), SwapEngine.SELL_PART_MAX_COINS); j++) best = best.add(sorted.get(j));
                    assertTrue("unfunded only when the coins left cannot cover it", best.compareTo(parts.get(k)) < 0);
                }
                if (plan.get(k) != null) before.addAll(plan.get(k));
            }
        }
    }

    /** The same property through the engine: random wallets and sweeps, every lock's coins disjoint from every other's. */
    @Test public void noTwoLocksOfARandomSweepShareACoin() throws Exception {
        Random r = new Random(1_12_2026L);
        for (int run = 0; run < 200; run++) {
            locks.clear(); started.clear(); coinReads.clear(); coinReadCount = 0; rows.clear(); events.clear();
            SwapEngine.clearPinnedForTest();
            SwapEngine.ageStartMarkersForTest(SwapEngine.START_MARKER_TTL_MS + 1); SwapEngine.initiatorStarting();
            int n = 1 + r.nextInt(8);
            String[] amounts = new String[n];
            for (int k = 0; k < n; k++) amounts[k] = BigDecimal.valueOf(r.nextInt(30_000_000) + 1_000_000, 6).toPlainString();
            coinReads.add(coins(amounts));
            int m = 1 + r.nextInt(5);
            String[] sells = new String[m];
            for (int k = 0; k < m; k++) sells[k] = BigDecimal.valueOf(r.nextInt(40_000_000) + 1_000_000, 6).toPlainString();
            sweep(sells);
            Set<String> seen = new HashSet<>();
            for (int k = 0; k < locks.size(); k++) for (String c : coinsOf(k)) assertTrue("run " + run + ": " + c + " in two locks", seen.add(c));
            for (int k = 0; k < locks.size(); k++) cbOf(k).ok("0x01");
        }
    }
}
