// VENDORED VERBATIM from apks/atomix 0.2.73 app/src/test/java/com/eurobuddha/atomix/swap/ReviewMakerFreshnessTest.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
package com.eurobuddha.atomix.swap;

import com.eurobuddha.atomix.TradingContext;
import org.json.JSONObject;
import org.junit.*;
import static org.junit.Assert.*;

/**
 * Review of 0.2.73, finding 1 (high), second half: "keep a freshness/deadline guard through Ethereum submission". The
 * counter-leg's authorization — checked by the journal before signing and before broadcast — expires
 * {@link SwapEngine#COUNTER_LEG_FRESH_MS} after the maker re-read the taker's lock. A lock still queued past it is not sent.
 */
public class ReviewMakerFreshnessTest {
    TradingContext saved;
    @Before public void before() throws Exception {
        com.eurobuddha.atomix.eth.JournalFixture.install();   // re-review of 0.2.73 (6): a counter-leg reads the wallet's pending debits
        saved = TradingContext.active(); TradingContext.setActive(TradingContext.MINIMA, null);
        OrderHistory.resetForTest(); SwapEngine.resetDeclineNotifyForTest(); SwapEngine.setHostGate(null);
    }
    @After public void after() {
        SwapEngine.monoClock = () -> System.nanoTime() / 1_000_000L;
        TradingContext.setActive(saved, null); OrderHistory.resetForTest(); SwapEngine.resetDeclineNotifyForTest();
    }

    @Test public void aCounterLegStillQueuedPastItsFreshnessIsNotSentAndTheNextPollAnswersIt() throws Exception {
        final long[] now = {1_000};
        SwapEngine.monoClock = () -> now[0];
        JSONObject a = HonourReplacedOrderTest.lock("a1", 500, "15");
        try (HonourReplacedOrderTest.Maker m = new HonourReplacedOrderTest.Maker()) {
            m.see(499); HonourReplacedOrderTest.pub(m, 0.003);
            m.beforeLock = () -> now[0] += SwapEngine.COUNTER_LEG_FRESH_MS + 1;   // waited in the account's journal queue
            m.see(501, a);
            String h = MinimaHtlc.normKey(MinimaHtlc.stateAt(a, 5));
            assertEquals("the call reached the journal", 1, (int) m.attempts.get(h));
            assertEquals("...which refused it: nothing locked", 0, m.answered(a));
            assertNull("the row it wrote is gone (nothing went out)", m.rows.get(h));
            m.beforeLock = () -> {};
            m.see(502, a);
            assertEquals("answered on the next prompt poll, once", 1, m.answered(a));
        }
    }
}
