// VENDORED VERBATIM from apks/atomix 0.2.73 app/src/test/java/com/eurobuddha/atomix/swap/ReviewNoticeDeadlineTest.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
package com.eurobuddha.atomix.swap;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import android.os.Handler;

import com.eurobuddha.atomix.TradingContext;
import com.eurobuddha.atomix.eth.EthNet;
import com.eurobuddha.atomix.eth.EthRpc;
import com.eurobuddha.atomix.eth.EthTx;
import com.eurobuddha.atomix.eth.EthWallet;
import com.eurobuddha.comms.NodeApi;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.function.BooleanSupplier;

/**
 * Review of 0.2.73, findings 5 and 7 (medium; SwapEngine :1148 / :1155 / :1267, MainActivity :2017 / :2036).
 * 5: the ten-minute notice-to-lock deadline was read once, right after the wait, and the lock ran with an always-true
 *    authorization: a lock queued behind the shared Ethereum journal still went out late, or after shutdown.
 * 7: the maker's level was checked before the allowance work and the notice, never after: a maker that withdrew while
 *    the notice posted still got the USDT.
 * Real SwapEngine.tellThenLock; the lock stands in for EthHtlc.newContract, checking its authorization where the journal
 * does (before signing; again before broadcast).
 */
public class ReviewNoticeDeadlineTest {
    static final String HASH = "0x" + "4e".repeat(32), LOCK_TX = "0x" + "70".repeat(32), NOTICE_TX = "0x" + "71".repeat(32);
    SwapDb db; SwapEngine engine; TradingContext saved;
    final long[] clock = {0};
    final List<String> order = new ArrayList<>();
    /** runs inside the lock, before the journal's check: the time the lock waited in the account's queue */
    Runnable queued = () -> {};

    @Before public void setup() {
        saved = TradingContext.active();
        TradingContext.setActive(TradingContext.MXUSDT, null);
        com.eurobuddha.atomix.IdentityWatch.resetForTest();
        SwapEngine.noticeClock = () -> clock[0];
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

    private Callable<String> lock(BooleanSupplier auth) {
        return () -> { queued.run(); EthTx.requireAuthorized(auth); order.add("signed"); EthTx.requireAuthorized(auth); order.add("broadcast"); return LOCK_TX; };
    }
    private SwapEngine.TakeNotice notice(String stillTakes) {
        return new SwapEngine.TakeNotice() {
            public void send(String h, java.util.function.Consumer<String> sent, java.util.function.Consumer<String> failed) { order.add("notice"); sent.accept(NOTICE_TX); }
            public String stillTakes() { order.add("recheck"); return stillTakes; }
        };
    }
    private void untold(SwapEngine.TakeNotice n, String expectedWords) throws Exception {
        try { engine.tellThenLock(n, HASH, TradingContext.MXUSDT, this::lock); fail("must not lock"); }
        catch (SwapEngine.Untold u) {
            assertTrue(u.getMessage(), u.getMessage().startsWith(SwapEngine.NOT_STARTED_PREFIX));
            assertTrue(u.getMessage(), u.getMessage().contains(expectedWords));
        }
        assertFalse("nothing signed: " + order, order.contains("signed"));
        verify(db).setSwapStatus(HASH, SwapDb.ST_ERROR);
    }

    /** Finding 5, the reviewer's scenario: the notice was accepted, then the lock waited over ten minutes in the shared
     *  Ethereum journal. It must not be signed or broadcast. */
    @Test public void aLockThatWaitedPastTheDeadlineInsideTheJournalIsNotSent() throws Exception {
        queued = () -> clock[0] += SwapEngine.NOTICE_TO_LOCK_MAX_MS + 1;
        untold(notice(null), "could not go out within 600 s of the notice");
    }

    /** ...and the deadline runs from the node's ACCEPTANCE of the notice, not from after the notice wait returned. */
    @Test public void theDeadlineRunsFromTheNoticesAcceptance() throws Exception {
        SwapEngine.TakeNotice slowReturn = new SwapEngine.TakeNotice() {
            public void send(String h, java.util.function.Consumer<String> sent, java.util.function.Consumer<String> failed) {
                sent.accept(NOTICE_TX);                                  // accepted at 0
                clock[0] += SwapEngine.NOTICE_TO_LOCK_MAX_MS + 1;      // ...the wait returned 10 minutes later
            }
        };
        untold(slowReturn, "could not go out within 600 s of the notice");
    }

    /** Re-review of 0.2.73 (7): the maker re-check is only as good as its age. A lock that waited in the journal past
     *  MAKER_RECHECK_MAX_MS after it (well inside the notice's ten minutes) is not sent: the maker may have withdrawn since. */
    @Test public void aLockThatWaitedPastTheMakerRecheckIsNotSent() throws Exception {
        queued = () -> clock[0] += SwapEngine.MAKER_RECHECK_MAX_MS + 1;
        untold(notice(null), "within 120 s of the maker's re-check");
    }

    /** Finding 5: the engine shut down (the Activity torn down) while the lock waited: nothing goes out. */
    @Test public void aLockStillQueuedWhenTheEngineStopsIsNotSent() throws Exception {
        queued = () -> engine.shutdown();
        untold(notice(null), "the app stopped before the lock went out");
    }

    /** Finding 5: a lock inside its deadlines goes out (signed, then broadcast). */
    @Test public void aLockInTimeGoesOut() throws Exception {
        queued = () -> clock[0] += SwapEngine.MAKER_RECHECK_MAX_MS - 1;
        assertEquals(LOCK_TX, engine.tellThenLock(notice(null), HASH, TradingContext.MXUSDT, this::lock));
        assertEquals(java.util.Arrays.asList("notice", "recheck", "signed", "broadcast"), order);
    }

    /** Finding 7, the reviewer's scenario: the maker withdrew its level while the notice posted. The re-check after the
     *  notice (fresh book, the maker live, its level still covering the part) refuses the lock. */
    @Test public void aMakerThatWithdrewWhileTheNoticePostedGetsNoUsdt() throws Exception {
        untold(notice("it no longer sells"), "The maker no longer takes this part: it no longer sells");
        assertEquals(java.util.Arrays.asList("notice", "recheck"), order);
        verify(db).logEvent(eq(HASH), eq(SwapDb.EV_NEVER_LOCKED), eq("eth"), eq(""), contains("no longer takes this part"));
    }
}
