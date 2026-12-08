// VENDORED VERBATIM from apks/atomix 0.2.73 app/src/test/java/com/eurobuddha/atomix/swap/SweepFixTest.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
package com.eurobuddha.atomix.swap;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import android.os.Handler;

import com.eurobuddha.atomix.TradingContext;
import com.eurobuddha.atomix.eth.EthHtlc;
import com.eurobuddha.atomix.eth.EthNet;
import com.eurobuddha.atomix.eth.EthRpc;
import com.eurobuddha.atomix.eth.EthTx;
import com.eurobuddha.atomix.eth.EthWallet;
import com.eurobuddha.comms.NodeApi;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Method;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/** 0.2.73, the Android sweep fix (owner, 7 Dec 2026): notice before lock, the one gas check and
 *  the maker's notice TTL. */
public class SweepFixTest {
    static final String HASH = "0x" + "4e".repeat(32), LOCK_TX = "0x" + "70".repeat(32), NOTICE_TX = "0x" + "71".repeat(32);
    static final String ETH_ADDRESS = "0x" + "3c".repeat(20);
    SwapDb db; SwapEngine engine; TradingContext saved;
    final List<String> order = new ArrayList<>();

    @Before public void setup() {
        saved = TradingContext.active();
        TradingContext.setActive(TradingContext.MXUSDT, null);
        com.eurobuddha.atomix.IdentityWatch.resetForTest();
        db = mock(SwapDb.class);
        Handler ui = mock(Handler.class);
        when(ui.post(any())).thenAnswer(i -> { ((Runnable) i.getArgument(0)).run(); return true; });
        MinimaHtlc minima = mock(MinimaHtlc.class);
        when(minima.activeToken()).thenReturn(TradingContext.MXUSDT.tokenId);
        engine = new SwapEngine(mock(NodeApi.class), minima, db, mock(EthWallet.class), ui, mock(SwapEngine.Notifier.class));
        engine.setNetwork(mock(EthRpc.class), EthNet.MAINNET);
    }

    @After public void cleanup() {
        SwapEngine.noticeClock = System::currentTimeMillis;
        engine.shutdown();
        TradingContext.setActive(saved, null);
    }

    private String lock() { order.add("lock"); return LOCK_TX; }

    // ------------------------------------------------------------------ notice before lock (item 2)

    @Test public void theUsdtLocksOnlyAfterItsNoticeWasAccepted() throws Exception {
        String tx = engine.tellThenLock((h, sent, failed) -> { order.add("notice " + h); sent.accept(NOTICE_TX); },
                HASH, TradingContext.MXUSDT, auth -> this::lock);
        assertEquals(LOCK_TX, tx);
        assertEquals(java.util.Arrays.asList("notice " + HASH, "lock"), order);
        verify(db, never()).setSwapStatus(anyString(), anyString());
    }

    /** A maker that cannot be told means no lock: the row closes as never locked and the person is told why. A pending
     *  or uncertain node reply is not an acceptance. */
    @Test public void aMakerThatCannotBeToldMeansNothingIsLocked() throws Exception {
        for (String why : new String[]{"send: Insufficient funds", NodeApi.ERR_WRITE_UNCERTAIN, "the node gave no transaction id for the notice"}) {
            order.clear(); reset(db);
            try {
                engine.tellThenLock((h, sent, failed) -> failed.accept(why), HASH, TradingContext.MXUSDT, auth -> this::lock);
                fail("must not lock");
            } catch (SwapEngine.Untold untold) {
                assertTrue(untold.getMessage(), untold.getMessage().startsWith(SwapEngine.NOT_STARTED_PREFIX));
                assertTrue(untold.getMessage(), untold.getMessage().contains(why));
            }
            assertTrue("no lock", order.isEmpty());
            verify(db).logEvent(eq(HASH), eq(SwapDb.EV_NEVER_LOCKED), eq("eth"), eq(""), eq(SwapEngine.UNTOLD_NOTE + why));
            verify(db).setSwapStatus(HASH, SwapDb.ST_ERROR);
        }
        SwapDb.Event e = new SwapDb.Event(); e.event = SwapDb.EV_NEVER_LOCKED; e.note = SwapEngine.UNTOLD_NOTE + "send: Insufficient funds";
        assertTrue(SwapEngine.neverLockedReason(Collections.singletonList(e)).contains("The maker could not be told about this buy"));
    }

    @Test public void aNoticeThatThrowsLocksNothing() throws Exception {
        try {
            engine.tellThenLock((h, sent, failed) -> { throw new IllegalStateException("messaging key gone"); }, HASH, TradingContext.MXUSDT, auth -> this::lock);
            fail();
        } catch (SwapEngine.Untold expected) { assertTrue(expected.getMessage().contains("messaging key gone")); }
        assertTrue(order.isEmpty());
    }

    /** Only the first answer counts: a late "sent" after a failure never turns into a lock. */
    @Test public void aLateAcceptanceAfterAFailureChangesNothing() throws Exception {
        try {
            engine.tellThenLock((h, sent, failed) -> { failed.accept("refused"); sent.accept(NOTICE_TX); }, HASH, TradingContext.MXUSDT, auth -> this::lock);
            fail();
        } catch (SwapEngine.Untold expected) { assertTrue(expected.getMessage().contains("refused")); }
        assertTrue(order.isEmpty());
    }

    /** The agreed wire rule: a lock never goes out more than NOTICE_TO_LOCK_MAX_MS after its notice was accepted. */
    @Test public void aLockThatCannotFollowItsNoticeInTimeIsNotSent() throws Exception {
        AtomicInteger reads = new AtomicInteger();
        SwapEngine.noticeClock = () -> reads.getAndIncrement() == 0 ? 0 : SwapEngine.NOTICE_TO_LOCK_MAX_MS + 1;
        try {
            engine.tellThenLock((h, sent, failed) -> sent.accept(NOTICE_TX), HASH, TradingContext.MXUSDT, auth -> this::lock);
            fail();
        } catch (SwapEngine.Untold expected) { assertTrue(expected.getMessage().startsWith(SwapEngine.NOT_STARTED_PREFIX)); }
        assertTrue(order.isEmpty());
        assertTrue("the maker drops a lockless notice only well after the taker's own deadline",
                SwapEngine.NOTICE_NO_LOCK_TTL_MS >= 2 * SwapEngine.NOTICE_TO_LOCK_MAX_MS);
    }

    /** Forced change (e), review finding R1-5: the deadline runs from the moment the node's acceptance ARRIVED, sampled
     *  inside the notice callback — not from when the start thread got round to reading the clock after its wait. Here
     *  601 s pass between the acceptance and the thread reading on: the lock must not go out. */
    @Test public void theDeadlineRunsFromTheNoticesAcceptanceNotFromWhenItWasRead() throws Exception {
        long[] now = {0};
        SwapEngine.noticeClock = () -> now[0];
        try {
            engine.tellThenLock((h, sent, failed) -> { sent.accept(NOTICE_TX); now[0] += SwapEngine.NOTICE_TO_LOCK_MAX_MS + 1_000; },
                    HASH, TradingContext.MXUSDT, auth -> this::lock);
            fail("a lock 601 s after its notice was accepted went out");
        } catch (SwapEngine.Untold expected) { assertTrue(expected.getMessage().startsWith(SwapEngine.NOT_STARTED_PREFIX)); }
        assertTrue(order.isEmpty());
    }

    /** Fifth review (major, SwapEngine :1162 / :1276): the 600 s deadline guarded only the entry into newContract. The lock
     *  then waited behind the Ethereum account's other sends (fee reads, the account lock, journal reconciliation) and
     *  went out after the maker had dropped the notice. The deadline is now the lock's own authorization, which the
     *  journal checks right before signing and right before broadcast: past 600 s nothing is signed or sent, and the row
     *  closes as never locked. */
    @Test public void aLockThatWaitedPastTheDeadlineInsideTheJournalIsNotSent() throws Exception {
        long[] now = {0};
        SwapEngine.noticeClock = () -> now[0];
        try {
            engine.tellThenLock((h, sent, failed) -> sent.accept(NOTICE_TX), HASH, TradingContext.MXUSDT,
                    auth -> journal(auth, () -> now[0] += SwapEngine.NOTICE_TO_LOCK_MAX_MS + 1));
            fail("a lock that waited past the deadline in the journal went out: " + order);
        } catch (SwapEngine.Untold expected) {
            assertTrue(expected.getMessage(), expected.getMessage().startsWith(SwapEngine.NOT_STARTED_PREFIX));
            assertTrue(expected.getMessage(), expected.getMessage().contains("its lock could not follow the notice in time"));
        }
        assertFalse("nothing signed or sent: " + order, order.contains("signed") || order.contains("broadcast"));
        verify(db).logEvent(eq(HASH), eq(SwapDb.EV_NEVER_LOCKED), eq("eth"), eq(""), contains("600 s of the notice"));
        verify(db).setSwapStatus(HASH, SwapDb.ST_ERROR);
    }

    /** The same through the real EthHtlc.newContract the buy start uses: the fee read takes the lock past the deadline,
     *  and EthTx refuses it before the journal signs anything. */
    @Test public void theRealLockIsRefusedOnceTheDeadlinePasses() throws Exception {
        long[] now = {0};
        SwapEngine.noticeClock = () -> now[0];
        EthRpc rpc = mock(EthRpc.class);
        when(rpc.callStr(eq("eth_gasPrice"), any())).thenAnswer(i -> { now[0] += SwapEngine.NOTICE_TO_LOCK_MAX_MS + 1; return "0x3b9aca00"; });
        org.web3j.crypto.Credentials creds = org.web3j.crypto.Credentials.create("0x" + "11".repeat(32));
        try {
            engine.tellThenLock((h, sent, failed) -> sent.accept(NOTICE_TX), HASH, TradingContext.MXUSDT,
                    auth -> () -> new EthHtlc(rpc, creds, EthNet.MAINNET, auth).newContract("0x" + "bb".repeat(32), ETH_ADDRESS, HASH,
                            BigInteger.valueOf(2_000_000_000L), EthNet.MAINNET.token("USDT").address,
                            BigInteger.ONE, BigInteger.ONE, false));
            fail("the lock went out past the deadline");
        } catch (SwapEngine.Untold expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("its lock could not follow the notice in time"));
        }
        verify(rpc, never()).call(eq("eth_sendRawTransaction"), any());
        verify(db).setSwapStatus(HASH, SwapDb.ST_ERROR);
    }

    /** Sixth review (S1): the durable POSTING write itself crossed the deadline (to 1,900,000 ms in the reviewer's repro)
     *  and the lock still went out. Through the real EthHtlc and the real journal: the lock is checked again after that
     *  write, as the last step before the bytes leave. Nothing is broadcast, the journal row is dropped (so the account's
     *  next send does not re-send it), and the swap closes as never locked. */
    @Test public void aPostingWriteThatCrossesTheDeadlineSendsNothing() throws Exception {
        long[] now = {0};
        SwapEngine.noticeClock = () -> now[0];
        java.util.Map<String, String> saved = new java.util.HashMap<>();
        java.lang.reflect.Field shared = com.eurobuddha.minimaapi.ethereum.EthereumTransactions.class.getDeclaredField("shared");
        shared.setAccessible(true);
        Object before = shared.get(null);
        shared.set(null, new com.eurobuddha.minimaapi.ethereum.EthereumTransactions(new com.eurobuddha.minimaapi.ethereum.EthereumTransactions.Store() {
            public String read(String key) { return saved.getOrDefault(key, "[]"); }
            public void write(String key, String value) {
                if (value.contains("POSTING") && now[0] < 1_900_000) now[0] = 1_900_000;   // a slow durable write
                saved.put(key, value);
            }
        }));
        try {
            EthRpc rpc = mock(EthRpc.class);
            com.eurobuddha.atomix.eth.JournalFixture.wire(rpc);
            when(rpc.callStr(eq("eth_gasPrice"), any())).thenReturn("0x3b9aca00");
            when(rpc.baseFeePerGasOrZero()).thenReturn(BigInteger.ZERO);
            when(rpc.getTransactionCount(anyString())).thenReturn(BigInteger.ZERO);
            org.web3j.crypto.Credentials creds = org.web3j.crypto.Credentials.create("0x" + "11".repeat(32));
            try {
                engine.tellThenLock((h, sent, failed) -> sent.accept(NOTICE_TX), HASH, TradingContext.MXUSDT,
                        auth -> () -> new EthHtlc(rpc, creds, EthNet.MAINNET, auth).newContract("0x" + "bb".repeat(32), ETH_ADDRESS, HASH,
                                BigInteger.valueOf(2_000_000_000L), EthNet.MAINNET.token("USDT").address,
                                BigInteger.ONE, BigInteger.ONE, false));
                fail("the lock went out after its POSTING write passed the deadline");
            } catch (SwapEngine.Untold expected) {
                assertTrue(expected.getMessage(), expected.getMessage().contains("its lock could not follow the notice in time"));
            }
            verify(rpc, never()).sendRawTransaction(anyString());
            verify(db).setSwapStatus(HASH, SwapDb.ST_ERROR);
            // the account's next send (a withdraw, say) goes out alone: the dropped lock is never re-sent
            EthTx.sendOperation(rpc, creds, EthNet.MAINNET.chainId, ETH_ADDRESS, "0x", BigInteger.ZERO, BigInteger.valueOf(21000),
                    () -> true, "pending");
            verify(rpc, times(1)).sendRawTransaction(anyString());
        } finally { shared.set(null, before); }
    }

    /** ...and a lock that leaves the journal inside the deadline is signed and broadcast as before. */
    @Test public void aLockInsideTheDeadlineIsSignedAndBroadcast() throws Exception {
        long[] now = {0};
        SwapEngine.noticeClock = () -> now[0];
        assertEquals(LOCK_TX, engine.tellThenLock((h, sent, failed) -> sent.accept(NOTICE_TX), HASH, TradingContext.MXUSDT,
                auth -> journal(auth, () -> now[0] += SwapEngine.NOTICE_TO_LOCK_MAX_MS - 1)));
        assertEquals(java.util.Arrays.asList("signed", "broadcast"), order);
        verify(db, never()).setSwapStatus(anyString(), anyString());
    }

    /** EthHtlc.newContract as far as its authorization goes (EthTx / EthereumTransactions.submit): the wait in the
     *  account's queue, then the check before signing, then the check before broadcast. */
    private java.util.concurrent.Callable<String> journal(java.util.function.BooleanSupplier auth, Runnable queued) {
        return () -> {
            queued.run();
            EthTx.requireAuthorized(auth); order.add("signed");
            EthTx.requireAuthorized(auth); order.add("broadcast");
            return LOCK_TX;
        };
    }

    @Test public void aMarketSwitchAfterTheNoticeLocksNothing() throws Exception {
        try {
            engine.tellThenLock((h, sent, failed) -> { TradingContext.setActive(TradingContext.MINIMA, null); sent.accept(NOTICE_TX); },
                    HASH, TradingContext.MXUSDT, auth -> this::lock);
            fail();
        } catch (SwapEngine.Untold expected) { assertTrue(expected.getMessage().startsWith(SwapEngine.NOT_STARTED_PREFIX)); }
        assertTrue(order.isEmpty());
    }

    /** An OTC first leg (no take notice: its LP is told by the deal) keeps the old order. */
    @Test public void withNoNoticeTheLockRunsAsBefore() throws Exception {
        assertEquals(LOCK_TX, engine.tellThenLock(null, HASH, TradingContext.MXUSDT, auth -> this::lock));
        assertEquals(Collections.singletonList("lock"), order);
    }

    // ------------------------------------------------------------------ the maker drops a lockless notice (item 2)

    @Test public void aNoticeWhoseLockNeverAppearsIsDroppedAfterTheTtl() throws Exception {
        List<String> dropped = new ArrayList<>();
        engine.setIncomingDropped(dropped::add);
        engine.addIncomingHashlock(HASH, "taker");
        EthHtlc eth = mock(EthHtlc.class);
        when(eth.getContract(anyString())).thenReturn(null);
        Method process = SwapEngine.class.getDeclaredMethod("processIncomingBuy", EthHtlc.class, String.class, String.class, int.class);
        process.setAccessible(true);
        assertFalse("young: kept, retried next poll", (Boolean) process.invoke(engine, eth, ETH_ADDRESS, HASH, 100));
        assertTrue(dropped.isEmpty());
        engine.ageIncomingForTest(HASH, SwapEngine.NOTICE_NO_LOCK_TTL_MS + 1);
        assertTrue(engine.noticeExpired(HASH, System.currentTimeMillis()));
        assertTrue("past the TTL: dropped", (Boolean) process.invoke(engine, eth, ETH_ADDRESS, HASH, 100));
        assertEquals(Collections.singletonList(HASH), dropped);
        assertFalse("forgotten", engine.noticeExpired(HASH, System.currentTimeMillis()));
    }

    /** Forced change (f), the agreed wire rule: an OTC EXECUTE's hash is never dropped by the take-notice TTL — the deal
     *  was agreed off the book and its lock may come later. */
    @Test public void anOtcExecuteIsNeverDroppedByTheNoticeTtl() throws Exception {
        engine.addOtcHashlock(HASH);
        engine.ageIncomingForTest(HASH, SwapEngine.NOTICE_NO_LOCK_TTL_MS * 10);
        assertFalse(engine.noticeExpired(HASH, System.currentTimeMillis()));
        EthHtlc eth = mock(EthHtlc.class);
        when(eth.getContract(anyString())).thenReturn(null);
        Method process = SwapEngine.class.getDeclaredMethod("processIncomingBuy", EthHtlc.class, String.class, String.class, int.class);
        process.setAccessible(true);
        assertFalse("kept, retried next poll", (Boolean) process.invoke(engine, eth, ETH_ADDRESS, HASH, 100));
    }

    @Test public void theHostForgetsADroppedNoticeWhateverItsCase() {
        String stored = SwapTake.edit("", TradingContext.MXUSDT, HASH.toLowerCase(), null);
        stored = SwapTake.edit(stored, TradingContext.MXUSDT, "0x" + "5f".repeat(32), null);
        String after = SwapTake.forget(stored, TradingContext.MXUSDT, MinimaHtlc.normKey(HASH));
        assertEquals(Collections.singleton("0x" + "5f".repeat(32)), SwapTake.pending(after, TradingContext.MXUSDT));
    }

    // ------------------------------------------------------------------ one gas check for the whole sweep (item 3)

    @Test public void theGasCoversOneStartPerPartFromOneRead() {
        BigInteger per = BigInteger.valueOf(1_000_000_000L);
        BigInteger buyStart = per.multiply(SwapEngine.startGasLimit(true));
        BigInteger have = buyStart.multiply(BigInteger.valueOf(3));
        assertEquals(3, SwapEngine.partsGasCovers(have, per, 5, true));
        assertEquals("one wei less: one part fewer", 2, SwapEngine.partsGasCovers(have.subtract(BigInteger.ONE), per, 5, true));
        assertEquals(5, SwapEngine.partsGasCovers(have.multiply(BigInteger.TEN), per, 5, true));
        assertEquals("a sell part needs its withdraw's gas", 3, SwapEngine.partsGasCovers(per.multiply(EthHtlc.GAS_WITHDRAW).multiply(BigInteger.valueOf(3)), per, 5, false));
        assertEquals("unreadable: each part's own check decides", 5, SwapEngine.partsGasCovers(null, per, 5, true));
        String why = SwapEngine.sweepGasMessage(3, 5, have, per, true, ETH_ADDRESS);
        assertTrue(why, why.startsWith("not sent, nothing was locked: the Ethereum wallet's ETH covers the gas of 3 of 5 parts"));
        assertTrue("short by two starts' gas", why.contains(new java.math.BigDecimal(buyStart.multiply(BigInteger.valueOf(2))).movePointLeft(18).stripTrailingZeros().toPlainString()));
        assertTrue("RULE 1: the address in full", why.contains(ETH_ADDRESS));
    }
}
