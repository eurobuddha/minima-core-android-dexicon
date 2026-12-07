// VENDORED VERBATIM from apks/atomix 0.2.73 app/src/test/java/com/eurobuddha/atomix/swap/ReviewMakerRecheckTest.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
package com.eurobuddha.atomix.swap;

import com.eurobuddha.atomix.TradingContext;
import java.util.*;
import org.json.JSONObject;
import org.junit.*;
import static org.junit.Assert.*;

/**
 * Review of 0.2.73, finding 1 (high; REVIEW-SWEEP-ANDROID.md, SwapEngine :2612 / :2745 / :2808 / :2822): the half-window
 * check ran at the poll, before the maker's answer queued behind the USDT gate, and nothing re-read the chain after it. A
 * delayed answer could lock fresh USDT against a taker lock that was refunded (or whose window closed) meanwhile. Now the
 * answer re-reads, under the gate, the tip and the taker's coin itself. Real SwapEngine responder (the Maker harness).
 */
public class ReviewMakerRecheckTest {
    TradingContext saved;
    @Before public void before() throws Exception {
        com.eurobuddha.atomix.eth.JournalFixture.install();   // re-review of 0.2.73 (6): a counter-leg reads the wallet's pending debits
        saved = TradingContext.active(); TradingContext.setActive(TradingContext.MINIMA, null);
        OrderHistory.resetForTest(); SwapEngine.resetDeclineNotifyForTest(); SwapEngine.setHostGate(null);
    }
    @After public void after() { TradingContext.setActive(saved, null); OrderHistory.resetForTest(); SwapEngine.resetDeclineNotifyForTest(); }

    final JSONObject A = HonourReplacedOrderTest.lock("a1", 500, "15");
    static String h(JSONObject c) { return MinimaHtlc.normKey(MinimaHtlc.stateAt(c, 5)); }

    HonourReplacedOrderTest.Maker maker() throws Exception {
        HonourReplacedOrderTest.Maker m = new HonourReplacedOrderTest.Maker();
        m.see(499); HonourReplacedOrderTest.pub(m, 0.003);
        return m;
    }

    /** The reviewer's scenario: judged with 143 blocks left at the poll, the answer waits; the taker's coin is spent
     *  (refunded) before the answer runs. No USDT may lock. */
    @Test public void aTakerLockSpentWhileItsAnswerWaitedGetsNoCounterLeg() throws Exception {
        try (HonourReplacedOrderTest.Maker m = maker()) {
            m.engine.onTip(501);
            m.engine.checkCanSwapCoin(A, 501);        // the poll's judgement: in time, fits the order → queued
            m.tipNow = 501; m.unspent.clear();          // ...meanwhile the taker's lock left the chain
            while (!m.queue.isEmpty()) m.queue.remove(0).run();
            assertEquals("no newContract call at all", 0, (int) m.attempts.getOrDefault(h(A), 0));
            assertEquals(0, m.answered(A));
            assertNull("no row left behind", m.rows.get(h(A)));
            String why = m.declines(A).get(0);
            assertTrue(why, why.contains("the taker's lock coin " + A.getString("coinid") + " is no longer unspent on chain"));
        }
    }

    /** The answer waited long enough for the tip to pass the half window (72 blocks): the counter-leg would outlive the
     *  taker's refund. No USDT may lock. */
    @Test public void aTipPastTheHalfWindowWhenTheAnswerRunsGetsNoCounterLeg() throws Exception {
        try (HonourReplacedOrderTest.Maker m = maker()) {
            m.engine.onTip(501);
            m.engine.checkCanSwapCoin(A, 501);        // 143 blocks left at the poll
            m.tipNow = 500 + 144 - 71; m.unspent.clear(); m.unspent.add(A);   // 71 left when the answer runs
            while (!m.queue.isEmpty()) m.queue.remove(0).run();
            assertEquals(0, (int) m.attempts.getOrDefault(h(A), 0));
            String why = m.declines(A).get(0);
            assertTrue(why, why.contains("the taker's lock refunds at block 644, 71 blocks after the tip 573"));
        }
    }

    /** Unchanged: a lock still unspent with the window open is answered once. */
    @Test public void aLockStillThereIsAnswered() throws Exception {
        try (HonourReplacedOrderTest.Maker m = maker()) {
            m.see(501, A);
            assertEquals(1, m.answered(A));
            assertTrue(m.declines(A).isEmpty());
        }
    }
}
