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

/** 0.2.73, the Android sweep fix (owner, 7 Dec 2026): notice before lock, the one gas check, the level re-check, the
 *  maker's USDT check text and the maker's notice TTL. */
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

    /** The lock as the engine hands it its authorization; the journal checks it before signing, as here. */
    private java.util.concurrent.Callable<String> lock(java.util.function.BooleanSupplier auth) {
        return () -> { com.eurobuddha.atomix.eth.EthTx.requireAuthorized(auth); order.add("lock"); return LOCK_TX; };
    }

    // ------------------------------------------------------------------ notice before lock (item 2)

    @Test public void theUsdtLocksOnlyAfterItsNoticeWasAccepted() throws Exception {
        String tx = engine.tellThenLock((h, sent, failed) -> { order.add("notice " + h); sent.accept(NOTICE_TX); },
                HASH, TradingContext.MXUSDT, this::lock);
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
                engine.tellThenLock((h, sent, failed) -> failed.accept(why), HASH, TradingContext.MXUSDT, this::lock);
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
            engine.tellThenLock((h, sent, failed) -> { throw new IllegalStateException("messaging key gone"); }, HASH, TradingContext.MXUSDT, this::lock);
            fail();
        } catch (SwapEngine.Untold expected) { assertTrue(expected.getMessage().contains("messaging key gone")); }
        assertTrue(order.isEmpty());
    }

    /** Only the first answer counts: a late "sent" after a failure never turns into a lock. */
    @Test public void aLateAcceptanceAfterAFailureChangesNothing() throws Exception {
        try {
            engine.tellThenLock((h, sent, failed) -> { failed.accept("refused"); sent.accept(NOTICE_TX); }, HASH, TradingContext.MXUSDT, this::lock);
            fail();
        } catch (SwapEngine.Untold expected) { assertTrue(expected.getMessage().contains("refused")); }
        assertTrue(order.isEmpty());
    }

    /** The agreed wire rule: a lock never goes out more than NOTICE_TO_LOCK_MAX_MS after its notice was accepted. */
    @Test public void aLockThatCannotFollowItsNoticeInTimeIsNotSent() throws Exception {
        AtomicInteger reads = new AtomicInteger();
        SwapEngine.noticeClock = () -> reads.getAndIncrement() == 0 ? 0 : SwapEngine.NOTICE_TO_LOCK_MAX_MS + 1;
        try {
            engine.tellThenLock((h, sent, failed) -> sent.accept(NOTICE_TX), HASH, TradingContext.MXUSDT, this::lock);
            fail();
        } catch (SwapEngine.Untold expected) { assertTrue(expected.getMessage().startsWith(SwapEngine.NOT_STARTED_PREFIX)); }
        assertTrue(order.isEmpty());
        assertTrue("the maker drops a lockless notice only well after the taker's own deadline",
                SwapEngine.NOTICE_NO_LOCK_TTL_MS >= 2 * SwapEngine.NOTICE_TO_LOCK_MAX_MS);
    }

    @Test public void aMarketSwitchAfterTheNoticeLocksNothing() throws Exception {
        try {
            engine.tellThenLock((h, sent, failed) -> { TradingContext.setActive(TradingContext.MINIMA, null); sent.accept(NOTICE_TX); },
                    HASH, TradingContext.MXUSDT, this::lock);
            fail();
        } catch (SwapEngine.Untold expected) { assertTrue(expected.getMessage().startsWith(SwapEngine.NOT_STARTED_PREFIX)); }
        assertTrue(order.isEmpty());
    }

    /** An OTC first leg (no take notice: its LP is told by the deal) keeps the old order. */
    @Test public void withNoNoticeTheLockRunsAsBefore() throws Exception {
        assertEquals(LOCK_TX, engine.tellThenLock(null, HASH, TradingContext.MXUSDT, this::lock));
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

    @Test public void theHostForgetsADroppedNoticeWhateverItsCase() {
        String stored = SwapTake.edit("", TradingContext.MXUSDT, HASH.toLowerCase(), null);
        stored = SwapTake.edit(stored, TradingContext.MXUSDT, "0x" + "5f".repeat(32), null);
        String after = SwapTake.forget(stored, TradingContext.MXUSDT, MinimaHtlc.normKey(HASH));
        assertEquals(Collections.singleton("0x" + "5f".repeat(32)), SwapTake.pending(after, TradingContext.MXUSDT));
    }

    // ------------------------------------------------------------------ one gas check for the whole sweep (item 3)

    @Test public void theGasCoversStartsOnTopOfAWithdrawForEveryOpenSwap() {
        BigInteger per = BigInteger.valueOf(1_000_000_000L);
        BigInteger buyStart = per.multiply(SwapEngine.startGasLimit(true)), withdraw = per.multiply(EthHtlc.GAS_WITHDRAW);
        BigInteger have = buyStart.multiply(BigInteger.valueOf(3)).add(withdraw.multiply(BigInteger.valueOf(2)));
        assertEquals(3, SwapEngine.partsGasCovers(have, per, 5, true, 2));
        assertEquals("one wei less: one part fewer", 2, SwapEngine.partsGasCovers(have.subtract(BigInteger.ONE), per, 5, true, 2));
        assertEquals(5, SwapEngine.partsGasCovers(have.multiply(BigInteger.TEN), per, 5, true, 2));
        assertEquals("the open swaps' withdraws come first", 0, SwapEngine.partsGasCovers(withdraw, per, 5, true, 2));
        assertEquals("unreadable: each part's own check decides", 5, SwapEngine.partsGasCovers(null, per, 5, true, 2));
        assertEquals("0", SwapEngine.sweepGasShort(have, per, 3, true, 2));
        String why = SwapEngine.sweepGasMessage(3, 5, 2, SwapEngine.sweepGasShort(have, per, 5, true, 2), ETH_ADDRESS);
        assertTrue(why, why.startsWith("not sent, nothing was locked: the Ethereum wallet's ETH covers the gas of 3 of 5 parts"));
        assertTrue("RULE 1: the address in full", why.contains(ETH_ADDRESS));
    }

    // ------------------------------------------------------------------ the maker's level still takes the part (item 4)

    static Order maker(double[][] bids, double[][] asks, double min) {
        Order o = new Order(); o.market = TradingContext.MXUSDT;
        Order.Pair p = new Order.Pair(); p.enable = true; p.min = min;
        for (double[] b : bids) p.bids.add(new Order.Level(b[0], b[1]));
        for (double[] a : asks) p.asks.add(new Order.Level(a[0], a[1]));
        o.pairs.put("USDT", p);
        return o;
    }

    @Test public void aPartIsSentOnlyWhileItsMakersLevelStillTakesIt() {
        Order m = maker(new double[][]{{0.99, 50}}, new double[][]{{1.01, 50}}, 0);
        assertNull(SwapOrderBook.levelCovers(m, "USDT", true, "10", "9.9"));
        assertNull("exactly the price", SwapOrderBook.levelCovers(m, "USDT", false, "10", "10.1"));
        String moved = SwapOrderBook.levelCovers(maker(new double[][]{{0.98, 50}}, new double[0][], 0), "USDT", true, "10", "9.9");
        assertNotNull(moved);
        assertTrue(moved, moved.contains("its best bid is now 0.98"));
        assertNotNull("re-priced up", SwapOrderBook.levelCovers(maker(new double[0][], new double[][]{{1.02, 50}}, 0), "USDT", false, "10", "10.1"));
        assertNotNull("size cut below the part", SwapOrderBook.levelCovers(maker(new double[][]{{0.99, 5}}, new double[0][], 0), "USDT", true, "10", "9.9"));
        assertTrue(SwapOrderBook.levelCovers(maker(new double[][]{{0.99, 50}}, new double[0][], 20), "USDT", true, "10", "9.9").contains("minimum is now 20"));
        assertTrue(SwapOrderBook.levelCovers(maker(new double[0][], new double[][]{{1.01, 50}}, 0), "USDT", true, "10", "9.9").contains("no longer buys"));
        assertNotNull(SwapOrderBook.levelCovers(null, "USDT", true, "10", "9.9"));
    }

    // ------------------------------------------------------------------ the maker's USDT less its locks in flight (item 5)

    @Test public void theMakersUsdtCheckSaysWhatIsShort() {
        BigInteger need = BigInteger.valueOf(12_500_000);
        assertNull(SwapEngine.usdtShortText(need, need, 6));
        assertNull("unreadable: the chain decides", SwapEngine.usdtShortText(null, need, 6));
        String s = SwapEngine.usdtShortText(BigInteger.valueOf(7_000_000), need, 6);
        assertTrue(s, s.contains("(7 USDT, after its locks still in flight)") && s.contains("12.5 USDT this lock pays"));
    }
}
