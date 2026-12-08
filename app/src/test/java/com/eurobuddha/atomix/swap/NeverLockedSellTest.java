// VENDORED VERBATIM from apks/atomix 0.2.75 app/src/test/java/com/eurobuddha/atomix/swap/NeverLockedSellTest.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
package com.eurobuddha.atomix.swap;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import android.content.SharedPreferences;
import android.os.Handler;

import com.eurobuddha.atomix.Handover;
import com.eurobuddha.atomix.TradingContext;
import com.eurobuddha.atomix.eth.EthHtlc;
import com.eurobuddha.atomix.eth.EthNet;
import com.eurobuddha.atomix.eth.EthRpc;
import com.eurobuddha.atomix.eth.EthWallet;
import com.eurobuddha.comms.NodeApi;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;

/** 0.2.52, the 30 Nov 2026 two-part sell: part 2 (110.092292 MxUSD) was refused by the node because part 1's change
 *  (95.68826522 spendable) was not spendable yet, and its row waited "for the maker" forever. Three rules: a sell part
 *  waits for SPENDABLE funds; a DEFINITE refusal closes the row at once in the node's words; an existing ghost row is
 *  cleared from chain evidence only. */
public class NeverLockedSellTest {
    static final String HASH = "0x" + "5b".repeat(32);
    static final String MY_PK = "0x" + "bb".repeat(32);
    static final String EVIDENCE_WORDS = "Insufficient funds.. you only have 95.68826522 require:110.092292";

    MinimaHtlc minima; SwapDb db; SwapEngine engine; TradingContext saved;
    final List<SwapDb.Event> events = new ArrayList<>();
    final List<Long> delays = new ArrayList<>();
    SwapDb.Swap row;

    @Before public void setup() {
        saved = TradingContext.active();
        TradingContext.setActive(TradingContext.MXUSDT, null);
        Handover.load(mock(SharedPreferences.class));
        com.eurobuddha.atomix.IdentityWatch.resetForTest();
        SwapEngine.resetIdentityAlarmForTest();
        SwapEngine.clearRetryMarkersForTest();
        minima = mock(MinimaHtlc.class);
        when(minima.ready()).thenReturn(true);
        when(minima.activeToken()).thenReturn(TradingContext.MXUSDT.tokenId);
        EthWallet wallet = mock(EthWallet.class);
        when(wallet.ready()).thenReturn(true);
        when(wallet.address()).thenReturn("0x" + "34".repeat(20));
        db = mock(SwapDb.class);
        Handler ui = mock(Handler.class);
        when(ui.post(any())).thenAnswer(i -> { ((Runnable) i.getArgument(0)).run(); return true; });
        when(ui.postDelayed(any(), anyLong())).thenAnswer(i -> { delays.add(i.getArgument(1)); ((Runnable) i.getArgument(0)).run(); return true; });
        engine = new SwapEngine(mock(NodeApi.class), minima, db, wallet, ui, mock(SwapEngine.Notifier.class));
        engine.gasReadingForTest(java.math.BigInteger.TEN.pow(18));
        engine.setMyMinimaPk(MY_PK);
        engine.setMyPubkeys(Collections.singleton(MY_PK));
        engine.setNetwork(mock(EthRpc.class), EthNet.MAINNET);
        // the db keeps its events newest first and its row's status, like SwapDb
        doAnswer(i -> {
            SwapDb.Event e = new SwapDb.Event();
            e.event = i.getArgument(1); e.token = i.getArgument(2); e.amount = i.getArgument(3); e.note = i.getArgument(4);
            events.add(0, e);
            return null;
        }).when(db).logEvent(eq(HASH), any(), any(), any(), any());
        when(db.getEvents(HASH)).thenAnswer(i -> new ArrayList<>(events));
        when(db.hasEvent(eq(HASH), any())).thenAnswer(i -> events.stream().anyMatch(e -> e.event.equals(i.getArgument(1))));
        doAnswer(i -> { if (row != null) row.status = i.getArgument(1); return null; }).when(db).setSwapStatus(eq(HASH), any());
    }

    @After public void cleanup() {
        SwapEngine.ageStartMarkersForTest(SwapEngine.START_MARKER_TTL_MS + 1);
        SwapEngine.initiatorStarting();
        engine.shutdown();
        SwapEngine.clearRetryMarkersForTest();
        com.eurobuddha.atomix.IdentityWatch.resetForTest();
        TradingContext.setActive(saved, null);
    }

    private long count(String ev) { return events.stream().filter(e -> e.event.equals(ev)).count(); }

    // ================================================================ 1. wait for SPENDABLE funds

    private void sendable(String... readings) {
        final int[] n = {0};
        doAnswer(i -> {
            String r = readings[Math.min(n[0]++, readings.length - 1)];
            if (r == null) ((Consumer<String>) i.getArgument(1)).accept("node busy");
            else ((Consumer<MinimaHtlc.TokenBalance>) i.getArgument(0)).accept(new MinimaHtlc.TokenBalance(3, r, r, "0"));
            return null;
        }).when(minima).tokenBalance(any(), any());
    }

    @Test public void partTwoWaitsWhileItsChangeIsUnspendableAndGoesWhenItIs() {
        sendable("95.68826522", "95.68826522", "110.1");
        final String[] done = {"not called"};
        engine.awaitSendable("110.092292", SwapEngine.SENDABLE_WAIT_MS, () -> true, why -> done[0] = why);
        assertNull("covered on the third read: part 2 may lock", done[0]);
        verify(minima, times(3)).tokenBalance(any(), any());
        assertEquals("two waits, each one poll interval", java.util.Arrays.asList(SwapEngine.SENDABLE_POLL_MS, SwapEngine.SENDABLE_POLL_MS), delays);
    }

    @Test public void exactlyEnoughIsEnough() {
        sendable("110.092292");
        final String[] done = {"not called"};
        engine.awaitSendable("110.092292", SwapEngine.SENDABLE_WAIT_MS, () -> true, why -> done[0] = why);
        assertNull(done[0]);
        assertTrue(delays.isEmpty());
    }

    @Test public void theWaitIsBoundedAndSaysExactlyWhatWasSentAndWhy() {
        sendable("95.68826522");
        final String[] done = {null};
        engine.awaitSendable("110.092292", SwapEngine.SENDABLE_WAIT_MS, () -> true, why -> done[0] = why);
        assertEquals("have 95.68826522 MxUSD spendable, need 110.092292 MxUSD", done[0]);
        int reads = (int) (SwapEngine.SENDABLE_WAIT_MS / SwapEngine.SENDABLE_POLL_MS) + 1;
        verify(minima, times(reads)).tokenBalance(any(), any());
        assertEquals("about five minutes", SwapEngine.SENDABLE_WAIT_MS, delays.stream().mapToLong(Long::longValue).sum());
        assertEquals("Sweep stopped — 1 of 2 parts sent. Part 2 of 2 was NOT sent: the wallet's change from the last part"
                + " had not become spendable in time (have 95.68826522 MxUSD spendable, need 110.092292 MxUSD)."
                + " The parts sent continue; unmatched ones refund automatically.",
                SwapEngine.sweepStoppedForFunds(1, 2, done[0]));
        assertTrue(SwapEngine.sweepStoppedForFunds(1, 4, done[0]).contains("Parts 2 to 4 of 4 were NOT sent"));
    }

    @Test public void aFailedReadIsRetriedAndATornDownSweepStopsPolling() {
        sendable(null, "120");
        final String[] done = {"not called"};
        engine.awaitSendable("110.092292", SwapEngine.SENDABLE_WAIT_MS, () -> true, why -> done[0] = why);
        assertNull("a failed read is not a shortfall: read again", done[0]);
        sendable((String) null);
        engine.awaitSendable("1", 0, () -> true, why -> done[0] = why);
        assertTrue(done[0], done[0].startsWith("the wallet balance could not be read: node busy"));
        clearInvocations(minima);
        engine.awaitSendable("1", SwapEngine.SENDABLE_WAIT_MS, () -> false, why -> fail("a torn-down sweep is not answered"));
        verify(minima, never()).tokenBalance(any(), any());
    }

    @Test public void aSingleSellIsRefusedUpFrontInExactFigures() {
        sendable("95.68826522");
        final String[] got = {"not called"};
        engine.sendableShortfall("110.092292", s -> got[0] = s, e -> fail(e));
        assertEquals("Not started, nothing was locked. The wallet cannot send this sell now: have 95.68826522 MxUSD"
                + " spendable, need 110.092292 MxUSD.", SwapEngine.notSendableMessage(got[0]));
        assertTrue("no waiting on a single sell", delays.isEmpty());
        assertNull(SwapEngine.sendableShortfall("110.0922920", "110.092292", "MxUSD"));   // BigDecimal, not text
        assertNotNull(SwapEngine.sendableShortfall("garbage", "1", "MxUSD"));
    }

    // ================================================================ 2. a DEFINITE refusal closes the row

    private static JSONObject reply(Object status, String key, String words) throws Exception {
        JSONObject r = new JSONObject().put("command", "send");
        if (status != null) r.put("status", status);
        if (key != null) r.put(key, words);
        return r;
    }

    @Test public void onlyACleanStatusFalseWithWordsAndNothingPostedIsARefusal() throws Exception {
        assertTrue("the node's own send (\"message\")", MinimaHtlc.definiteRefusal(reply(false, "message", EVIDENCE_WORDS)));
        assertTrue("a command error", MinimaHtlc.definiteRefusal(reply(false, "error", "No Coins of tokenid:0x00 available!")));
        assertTrue("the Trading Account's pre-sign refusal", MinimaHtlc.definiteRefusal(reply(false, "error", "Insufficient funds")
                .put("pending", false)));
        // every unknown outcome: NOT a refusal
        assertFalse("success", MinimaHtlc.definiteRefusal(reply(true, null, null)));
        assertFalse("istransaction:false is async mining, a success", MinimaHtlc.definiteRefusal(reply(true, null, null)
                .put("response", new JSONObject().put("istransaction", false))));
        assertFalse("no status", MinimaHtlc.definiteRefusal(reply(null, "error", "x")));
        assertFalse("status as text", MinimaHtlc.definiteRefusal(reply("false", "error", "x")));
        assertFalse("pending", MinimaHtlc.definiteRefusal(reply(false, "error", "x").put("pending", true)));
        assertFalse("no words", MinimaHtlc.definiteRefusal(reply(false, null, null)));
        assertFalse("blank words", MinimaHtlc.definiteRefusal(reply(false, "error", "  ")));
        assertFalse("carries a txpowid", MinimaHtlc.definiteRefusal(reply(false, "error", "x")
                .put("response", new JSONObject().put("txpowid", "0x" + "12".repeat(32)))));
        assertFalse("names a transaction", MinimaHtlc.definiteRefusal(reply(false, "error", "bad 0x" + "ab".repeat(32))));
        assertFalse("uncertain", MinimaHtlc.definiteRefusal(reply(false, "error", "UNCERTAIN: the node has not confirmed that write")));
        assertFalse("did not accept (maybe a positive reply without an id)", MinimaHtlc.definiteRefusal(reply(false, "error",
                "The node did not accept the transaction. Nothing was spent.")));
        assertFalse("posted something else", MinimaHtlc.definiteRefusal(reply(false, "error", "The node posted a different transaction")));
        assertFalse("mining failed", MinimaHtlc.definiteRefusal(reply(false, "error", "FAILED TO MINE txn in 120 seconds !?")));
        assertFalse("timeout", MinimaHtlc.definiteRefusal(reply(false, "error", "write timed out")));
        assertFalse(MinimaHtlc.definiteRefusal(null));
    }

    /** MinimaHtlc.lock: only the send's definite refusal reaches PostCb.refused; a lost reply stays on err. */
    @Test public void lockReportsARefusalAndKeepsLostRepliesUnknown() throws Exception {
        com.eurobuddha.comms.SignGate.resetForTest();
        NodeApi node = mock(NodeApi.class);
        final JSONObject[] sendReply = {reply(false, "message", EVIDENCE_WORDS)};
        doAnswer(i -> {
            String c = i.getArgument(0); NodeApi.Cb cb = i.getArgument(1);
            if (c.startsWith("send ")) { if (sendReply[0] == null) cb.onError("timeout"); else cb.onResult(sendReply[0]); }
            else cb.onResult(new JSONObject().put("status", true).put("response", new JSONObject()));
            return null;
        }).when(node).cmd(anyString(), any(NodeApi.Cb.class));
        MinimaHtlc htlc = new MinimaHtlc(node);
        htlc.setup("MxMYADDR", MY_PK, new MinimaHtlc.SetupCb() { public void ok(String a, String p) {} public void err(String m) { fail(m); } });
        final List<String> refused = new ArrayList<>(), errs = new ArrayList<>();
        MinimaHtlc.PostCb cb = new MinimaHtlc.PostCb() {
            public void ok(String t) { fail("not posted"); }
            public void err(String m) { errs.add(m); }
            @Override public void refused(String m) { refused.add(m); }
        };
        htlc.lock("110.092292", "110", "0xdac17f958d2ee523a2206206994597c13d831ec7", "0xFEED", "0xBEEF", HASH, 1000, "FALSE", cb);
        assertEquals(Collections.singletonList("send: " + EVIDENCE_WORDS), refused);
        sendReply[0] = null;   // the reply is lost
        htlc.lock("110.092292", "110", "0xdac17f958d2ee523a2206206994597c13d831ec7", "0xFEED", "0xBEEF", HASH, 1000, "FALSE", cb);
        sendReply[0] = reply(false, "error", "UNCERTAIN: may still complete");
        htlc.lock("110.092292", "110", "0xdac17f958d2ee523a2206206994597c13d831ec7", "0xFEED", "0xBEEF", HASH, 1000, "FALSE", cb);
        assertEquals("both unknown outcomes on err, and the sign gate was freed each time", 2, errs.size());
        assertEquals(1, refused.size());
        // a PostCb that predates refused() still hears about it, on err
        final String[] old = {null};
        sendReply[0] = reply(false, "message", EVIDENCE_WORDS);
        htlc.lock("1", "1", "0xdac17f958d2ee523a2206206994597c13d831ec7", "0xFEED", "0xBEEF", HASH, 1000, "FALSE",
                new MinimaHtlc.PostCb() { public void ok(String t) {} public void err(String m) { old[0] = m; } });
        assertEquals("send: " + EVIDENCE_WORDS, old[0]);
    }

    /** Drives startMinimaToErc20 to the lock and hands back its PostCb. */
    private MinimaHtlc.PostCb startSell(String[] result) {
        row = null;
        doAnswer(i -> { ((MinimaHtlc.SecretCb) i.getArgument(0)).ok("0x" + "aa".repeat(32), HASH); return null; }).when(minima).generateSecret(any());
        doAnswer(i -> { ((MinimaHtlc.BlockCb) i.getArgument(0)).ok(900); return null; }).when(minima).currentBlock(any());
        doAnswer(i -> { row = i.getArgument(0); return null; }).when(db).prepareInitiator(any(), any(), any(), any());
        when(db.getSwap(HASH)).thenAnswer(i -> row);
        final MinimaHtlc.PostCb[] post = {null};
        doAnswer(i -> { post[0] = i.getArgument(8); return null; }).when(minima).lock(any(), any(), any(), any(), any(), any(), anyInt(), any(), any());
        Order maker = new Order();
        maker.market = TradingContext.MXUSDT; maker.minimaPublicKey = "0x5678"; maker.ethAddress = "0x" + "12".repeat(20);
        engine.startMinimaToErc20(maker, "110.092292", "USDT", "110", new SwapEngine.StartCb() {
            public void ok(String h) { result[0] = "ok"; }
            public void err(String m) { result[0] = m; }
        });
        assertNotNull("reached the lock", post[0]);
        assertEquals(SwapDb.ST_STARTED, row.status);
        assertFalse("the sell reservation is held while the lock is out", SwapEngine.beginConsolidate());
        return post[0];
    }

    @Test public void aDefiniteRefusalClosesTheRowInTheNodesWordsAndReleasesTheReservation() {
        String[] result = {null};
        startSell(result).refused("send: " + EVIDENCE_WORDS);
        assertEquals("send: " + EVIDENCE_WORDS, result[0]);
        assertEquals(SwapDb.ST_ERROR, row.status);
        SwapDb.Event e = events.get(events.size() - 1);
        assertEquals(SwapDb.EV_NEVER_LOCKED, e.event);
        assertEquals("minima", e.token);
        assertEquals(SwapEngine.REFUSED_NOTE + "send: " + EVIDENCE_WORDS, e.note);
        assertEquals("Nothing was ever locked. The node refused the lock: send: " + EVIDENCE_WORDS, SwapEngine.neverLockedReason(events));
        assertTrue("reservation released", SwapEngine.beginConsolidate());
        SwapEngine.endConsolidate();
        // no longer "waiting for the maker": no deadline, no refund button
        SwapEngine.StatusView v = SwapEngine.statusView(row, events, System.currentTimeMillis() / 1000, 5000);
        assertEquals("", v.deadline);
        assertEquals("", v.refundLabel);
        assertTrue(SwapVisibility.isTerminal(row));
    }

    @Test public void everyUnknownOutcomeLeavesTheRowOpenAndStillReleasesTheReservation() {
        for (String unknown : new String[]{NodeApi.ERR_WRITE_UNCERTAIN, "Can't reach Minima Core.", "send: UNCERTAIN: may still complete",
                "POSTED:timeout", NodeApi.ERR_COMMAND_CHANGED}) {
            events.clear();
            String[] result = {null};
            startSell(result).err(unknown);
            assertEquals(unknown, result[0]);
            assertEquals(unknown, SwapDb.ST_STARTED, row.status);
            assertEquals(unknown, 0, count(SwapDb.EV_NEVER_LOCKED));
            assertTrue(unknown, SwapEngine.beginConsolidate());
            SwapEngine.endConsolidate();
        }
    }

    // ================================================================ 3. existing ghosts, from chain evidence only

    private void ghost(long timelock) {
        row = new SwapDb.Swap();
        row.hash = HASH; row.role = "INITIATOR"; row.direction = "MINIMA_TO_ERC20"; row.status = SwapDb.ST_STARTED;
        row.myLegIsMinima = true; row.myTimelock = timelock; row.sellToken = "MxUSD"; row.sellAmount = "110.092292";
        when(db.allSwaps()).thenReturn(Collections.singletonList(row));
        when(db.getSwap(HASH)).thenAnswer(i -> row);
        doAnswer(i -> { ((Consumer<JSONArray>) i.getArgument(3)).accept(new JSONArray()); return null; })
                .when(minima).scanHtlcByHashDeep(eq(HASH), anyInt(), anyInt(), any(), any());
        doAnswer(i -> { MinimaHtlc.BlockCb cb = i.getArgument(0); cb.ok(tip); return null; }).when(minima).currentBlock(any());
        doAnswer(i -> { ((MinimaHtlc.KeysCb) i.getArgument(0)).ok(Collections.singleton(MY_PK)); return null; }).when(minima).loadMyKeys(any());
        relevantRead(new JSONArray());
    }

    private void relevantRead(JSONArray coins) {
        doAnswer(i -> {
            if (coins == null) ((Consumer<String>) i.getArgument(2)).accept("node busy");
            else ((Consumer<JSONArray>) i.getArgument(1)).accept(coins);
            return null;
        }).when(minima).findMyLockByHash(eq(HASH), any(), any());
    }

    private int tip;
    private void pass(int block) { tip = block; SwapEngine.clearRetryMarkersForTest(); engine.sweepExpiredMinima(block); }

    /** The engine's own Ethereum pass for the row: getContract, then the never-locked rules when it reads no contract. */
    private void ethPass(EthHtlc.Contract contract, boolean readFails) throws Exception {
        EthHtlc eth = mock(EthHtlc.class);
        if (readFails) when(eth.getContract(anyString())).thenThrow(new java.io.IOException("rpc down"));
        else when(eth.getContract(anyString())).thenReturn(contract);
        java.lang.reflect.Method m = SwapEngine.class.getDeclaredMethod("checkEthContractFor", EthHtlc.class, SwapDb.Swap.class, String.class);
        m.setAccessible(true);
        try { m.invoke(engine, eth, row, "0x" + "34".repeat(20)); }
        catch (java.lang.reflect.InvocationTargetException failed) { if (!readFails) throw failed; }
    }

    private void twoEmptyReadings(int timelock) {
        pass(timelock + SwapEngine.REFUND_EVIDENCE_MARGIN_BLOCKS);
        pass(timelock + SwapEngine.REFUND_EVIDENCE_MARGIN_BLOCKS + SwapEngine.LOCK_GONE_CONFIRM_BLOCKS);
        assertEquals(1, count(SwapDb.EV_LOCK_ABSENT));
    }

    @Test public void aGhostWithNoCoinAtEitherAddressPastTheMarginIsMarkedNeverLocked() throws Exception {
        ghost(1000);
        twoEmptyReadings(1000);
        ethPass(null, false);
        assertEquals(SwapDb.ST_ERROR, row.status);
        SwapDb.Event e = events.get(0);
        assertEquals(SwapDb.EV_NEVER_LOCKED, e.event);
        assertEquals("minima", e.token);
        assertTrue(e.note, e.note.contains(MinimaHtlc.HTLC_ADDRESS) && e.note.contains(MinimaHtlc.HTLC_ADDRESS_V13)
                && e.note.contains("read at minima blocks 1072 and 1078") && e.note.contains(EthHtlc.contractId(HASH))
                && e.note.contains("no lock coin ever recorded"));
        assertEquals("Nothing was ever locked. No lock for this swap was found on chain, well past its timelock.", SwapEngine.neverLockedReason(events));
        verify(minima, never()).refund(any(), any());
        ethPass(null, false);
        assertEquals("written once", 1, count(SwapDb.EV_NEVER_LOCKED));
    }

    @Test public void aGhostIsNotTouchedBeforeTheMarginOrOnOneReading() throws Exception {
        ghost(1000);
        pass(1000 + SwapEngine.REFUND_EVIDENCE_MARGIN_BLOCKS - 1);   // before the margin: no reading at all
        pass(1000 + SwapEngine.REFUND_EVIDENCE_MARGIN_BLOCKS);       // one reading only
        ethPass(null, false);
        assertEquals(SwapDb.ST_STARTED, row.status);
        assertEquals(0, count(SwapDb.EV_NEVER_LOCKED));
    }

    @Test public void aLockThatExistsIsNeverNeverLocked() throws Exception {
        ghost(1000);
        JSONObject coin = new JSONObject().put("coinid", "0x" + "77".repeat(32)).put("tokenid", TradingContext.MXUSDT.tokenId)
                .put("amount", "110.092292").put("tokenamount", "110.092292")
                .put("state", new JSONObject().put("0", MY_PK).put("3", "1000").put("4", "0x" + "dd".repeat(32)).put("5", HASH));
        relevantRead(new JSONArray().put(coin));   // slow / old: only the depth-free read finds it
        pass(1072); pass(1078); pass(1084);
        ethPass(null, false);
        assertEquals(SwapDb.ST_STARTED, row.status);
        assertEquals(0, count(SwapDb.EV_LOCK_ABSENT));
        verify(db, atLeastOnce()).rememberLockCoin(eq(HASH), any(), any(), any(), eq(MY_PK), any());
    }

    @Test public void aReadFailureAnywhereLeavesTheRowAlone() throws Exception {
        ghost(1000);
        relevantRead(null);                       // the depth-free read fails
        pass(1072); pass(1078); pass(1090);
        ethPass(null, false);
        assertEquals(SwapDb.ST_STARTED, row.status);
        relevantRead(new JSONArray());
        twoEmptyReadingsAfter(1100);
        ethPass(null, true);                      // the Ethereum read fails
        assertEquals(SwapDb.ST_STARTED, row.status);
        assertEquals(0, count(SwapDb.EV_NEVER_LOCKED));
        ethPass(new EthHtlc.Contract(), false);   // a contract exists: the maker saw a lock
        assertEquals(SwapDb.ST_STARTED, row.status);
    }

    private void twoEmptyReadingsAfter(int b) { pass(b); pass(b + SwapEngine.LOCK_GONE_CONFIRM_BLOCKS); assertEquals(1, count(SwapDb.EV_LOCK_ABSENT)); }

    @Test public void theRuleItselfRefusesEveryOtherCase() throws Exception {
        String cid = EthHtlc.contractId(HASH);
        SwapDb.Swap s = new SwapDb.Swap();
        s.hash = HASH; s.role = "INITIATOR"; s.direction = "MINIMA_TO_ERC20"; s.status = SwapDb.ST_STARTED; s.myLegIsMinima = true; s.myTimelock = 1000;
        List<SwapDb.Event> ev = new ArrayList<>();
        SwapDb.Event absent = new SwapDb.Event(); absent.event = SwapDb.EV_LOCK_ABSENT;
        absent.note = "coins relevant:true ... returned no lock of mine; read at minima blocks 1072 and 1078; node keys re-read";
        ev.add(absent);
        assertNotNull(SwapEngine.minimaGhostEvidence(s, ev, null, cid));
        assertNull("a remembered lock coin", SwapEngine.minimaGhostEvidence(s, ev, new JSONObject().put("coinid", "0x01"), cid));
        for (String existed : new String[]{SwapDb.EV_STARTED, SwapDb.EV_COLLECT, SwapDb.EV_EXPIRED, SwapDb.EV_MINIMA_CLAIM_SUBMITTED,
                SwapDb.EV_MINIMA_REFUND_SUBMITTED, SwapDb.EV_SECRET_OUT, SwapDb.EV_LOCK_SPENT, SwapDb.EV_LOCK_PRESENT, SwapDb.EV_ETH_LEG_REFUNDED}) {
            List<SwapDb.Event> l = new ArrayList<>(ev);
            SwapDb.Event x = new SwapDb.Event(); x.event = existed; l.add(0, x);
            assertNull(existed, SwapEngine.minimaGhostEvidence(s, l, null, cid));
        }
        absent.note = "... read at minima blocks 1071 and 1078 ...";
        assertNull("first reading inside the margin", SwapEngine.minimaGhostEvidence(s, ev, null, cid));
        absent.note = "... read at minima blocks 1072 and 1077 ...";
        assertNull("readings under six blocks apart", SwapEngine.minimaGhostEvidence(s, ev, null, cid));
        absent.note = "... read at minima blocks 1072 and 1078 ...";
        for (String st : new String[]{SwapDb.ST_LOCKED, SwapDb.ST_CLAIMING, SwapDb.ST_ERROR}) {
            s.status = st; assertNull(st, SwapEngine.minimaGhostEvidence(s, ev, null, cid));
        }
        s.status = SwapDb.ST_STARTED; s.role = "RESPONDER";
        assertNull("not a sell I started", SwapEngine.minimaGhostEvidence(s, ev, null, cid));
        s.role = "INITIATOR"; s.direction = "ERC20_TO_MINIMA";
        assertNull(SwapEngine.minimaGhostEvidence(s, ev, null, cid));
    }
}
