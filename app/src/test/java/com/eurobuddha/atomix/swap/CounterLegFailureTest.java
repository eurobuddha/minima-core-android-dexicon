// VENDORED VERBATIM from apks/atomix 0.2.73 app/src/test/java/com/eurobuddha/atomix/swap/CounterLegFailureTest.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
package com.eurobuddha.atomix.swap;

import com.eurobuddha.atomix.TradingContext;
import com.eurobuddha.atomix.eth.EthTx;
import com.eurobuddha.minimaapi.ethereum.EthereumTransactions;
import java.lang.reflect.Constructor;
import java.util.*;
import org.json.JSONObject;
import org.junit.*;
import static org.junit.Assert.*;

/**
 * 0.2.56 — port of atomix-mds test/counterleg.test.js (0.1.83 / 0.1.84) onto the Android twin. Live 30 Nov 2026,
 * 20:10 UTC: three sell locks in 35 s; the third's newContract failed, its row stayed LOCKED with no CPTXN_SENT and no
 * contract, and nothing said why. Here the durable signed-attempt journal (EthereumTransactions: bytes saved before the
 * broadcast, the same bytes re-sent, never a second transaction for one "lock:" operation) already makes a retry safe;
 * what is ported is the record: an unknown outcome is CPTXN_TRY + a reason, a provable non-send drops the row this
 * attempt wrote and says why, a superseded attempt stays quiet, and the swap card shows the reason, never "locked".
 * Real SwapEngine responder; newContract is the stubbed boundary that throws what the journal throws.
 */
public class CounterLegFailureTest {
    TradingContext saved;
    @Before public void before() throws Exception {
        com.eurobuddha.atomix.eth.JournalFixture.install();   // re-review of 0.2.73 (6): a counter-leg reads the wallet's pending debits
        saved = TradingContext.active(); TradingContext.setActive(TradingContext.MINIMA, null);
        OrderHistory.resetForTest(); SwapEngine.resetDeclineNotifyForTest(); SwapEngine.setHostGate(null);
    }
    @After public void after() { TradingContext.setActive(saved, null); OrderHistory.resetForTest(); SwapEngine.resetDeclineNotifyForTest(); }

    static Exception uncertain(String hash) throws Exception {
        Constructor<EthereumTransactions.Uncertain> c = EthereumTransactions.Uncertain.class.getDeclaredConstructor(String.class);
        c.setAccessible(true); return c.newInstance(hash);
    }
    static final String ATTEMPT = "0x" + "9a".repeat(32);
    JSONObject A = HonourReplacedOrderTest.lock("a1", 500, "15"), B = HonourReplacedOrderTest.lock("a2", 500, "15");

    HonourReplacedOrderTest.Maker maker() throws Exception {
        HonourReplacedOrderTest.Maker m = new HonourReplacedOrderTest.Maker();
        m.see(499); HonourReplacedOrderTest.pub(m, 0.003);
        return m;
    }
    static String h(JSONObject c) { return MinimaHtlc.normKey(MinimaHtlc.stateAt(c, 5)); }
    /** the invariant: no LOCKED counter-leg row without CPTXN_SENT or a recorded reason */
    static List<String> silentLocked(HonourReplacedOrderTest.Maker m) {
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, SwapDb.Swap> e : m.rows.entrySet())
            if (SwapDb.ST_LOCKED.equals(e.getValue().status) && m.eventsOf(e.getKey(), SwapDb.EV_CPSENT).isEmpty() && m.eventsOf(e.getKey(), SwapDb.EV_DECLINED).isEmpty()) out.add(e.getKey());
        return out;
    }

    @Test public void threeLocksInOnePollAllGetTheirCounterLeg() throws Exception {
        try (HonourReplacedOrderTest.Maker m = maker()) {
            JSONObject C = HonourReplacedOrderTest.lock("a3", 500, "15");
            m.see(501, A, B, C);
            assertEquals(Arrays.asList(1, 1, 1), Arrays.asList(m.answered(A), m.answered(B), m.answered(C)));
            for (JSONObject c : new JSONObject[]{A, B, C}) assertEquals(1, m.eventsOf(h(c), SwapDb.EV_CPSENT).size());
        }
    }

    @Test public void anUnknownOutcomeKeepsTheRowRecordsTheAttemptAndSaysWhyNeverLocked() throws Exception {
        try (HonourReplacedOrderTest.Maker m = maker()) {
            m.failures.add(uncertain(ATTEMPT));
            m.see(501, A);
            SwapDb.Swap row = m.rows.get(h(A));
            assertEquals("the row stays LOCKED (it is what stops a second lock)", SwapDb.ST_LOCKED, row.status);
            List<SwapDb.Event> tries = m.eventsOf(h(A), SwapDb.EV_CPTRY);
            assertEquals("the attempt is recorded with its full tx hash", Collections.singletonList(ATTEMPT), Arrays.asList(tries.get(0).note));
            assertEquals(Collections.singletonList("unknown"), m.kinds(A));
            assertTrue(m.declines(A).get(0).contains("got no clear answer from Ethereum (tx " + ATTEMPT + ")"));
            assertEquals("told once, with the full hashlock", 1, m.lockNotes().size());
            assertTrue(m.lockNotes().get(0).endsWith("Hashlock: " + MinimaHtlc.stateAt(A, 5)));
            assertTrue("never silently LOCKED", silentLocked(m).isEmpty());
            String card = SwapEngine.unansweredNote(row, m.db.getEvents(h(A)));
            assertEquals("the swap card shows the reason instead of 'locked'", m.declines(A).get(0), card);
            // the next poll: the journal re-sends the SAME signed bytes (same operation); still unknown → nothing new recorded
            m.failures.add(uncertain(ATTEMPT));
            m.see(502, A);
            assertEquals(Arrays.asList(2, 1, 1, 1), Arrays.asList(m.attempts.get(h(A)), m.eventsOf(h(A), SwapDb.EV_CPTRY).size(), m.declines(A).size(), m.lockNotes().size()));
            // then it reads back: CPTXN_SENT, once; the card says what it always said for a sent counter-leg
            m.see(503, A); m.see(504, A);
            assertEquals(Arrays.asList(3, 1, 1), Arrays.asList(m.attempts.get(h(A)), m.answered(A), m.eventsOf(h(A), SwapDb.EV_CPSENT).size()));
            assertNull(SwapEngine.unansweredNote(m.rows.get(h(A)), m.db.getEvents(h(A))));
        }
    }

    @Test public void aProvableNonSendDropsTheRowItWroteSaysWhyOnceAndRetriesNextPoll() throws Exception {
        try (HonourReplacedOrderTest.Maker m = maker()) {
            m.failures.add(new java.io.IOException("Ethereum RPC is connected to a different chain."));
            m.see(501, A);
            assertNull("nothing went out: no row is left behind", m.rows.get(h(A)));
            assertEquals(Collections.singletonList("retry"), m.kinds(A));
            assertTrue(m.declines(A).get(0), m.declines(A).get(0).startsWith("Not answered yet: the USDT counter-leg was not sent (Ethereum RPC is connected to a different chain.). Nothing went out"));
            m.failures.add(new java.io.IOException("Ethereum RPC is connected to a different chain."));
            m.see(502, A);
            assertEquals("still refused: tried again, the reason said once", Arrays.asList(2, 1, 1), Arrays.asList(m.attempts.get(h(A)), m.declines(A).size(), m.lockNotes().size()));
            m.see(503, A); m.see(504, A);
            assertEquals("answered on the next good poll, once", Arrays.asList(1, 1), Arrays.asList(m.answered(A), m.eventsOf(h(A), SwapDb.EV_CPSENT).size()));
            assertTrue(silentLocked(m).isEmpty());
        }
    }

    @Test public void aNonSendNeverDropsARowAnEarlierAttemptWroteOrOneWithAPossibleBroadcast() throws Exception {
        try (HonourReplacedOrderTest.Maker m = maker()) {
            m.failures.add(uncertain(ATTEMPT));
            m.see(501, A);                                                         // attempt 1: may be on chain
            m.failures.add(new java.io.IOException("pending read failed"));
            m.see(502, A);                                                         // attempt 2: sent nothing new
            assertNotNull("the row an unknown attempt wrote is kept", m.rows.get(h(A)));
            assertEquals(Arrays.asList("unknown", "retry"), m.kinds(A));
        }
    }

    @Test public void aSupersededAttemptStaysQuietAndLeavesNothingBehind() throws Exception {
        try (HonourReplacedOrderTest.Maker m = maker()) {
            m.failures.add(new IllegalStateException(EthTx.SESSION_CHANGED));
            m.see(501, A);
            assertEquals(Arrays.asList(null, 0, 0), Arrays.asList(m.rows.get(h(A)), m.declines(A).size(), m.lockNotes().size()));
        }
    }

    @Test public void tooLateAfterAnUnknownAttemptSaysSoOnce() throws Exception {
        try (HonourReplacedOrderTest.Maker m = maker()) {
            m.failures.add(uncertain(ATTEMPT));
            m.see(501, A);
            m.failures.add(uncertain(ATTEMPT));
            m.see(500 + 144 - 60, A); m.see(500 + 144 - 59, A);
            assertEquals(Arrays.asList("unknown", "gaveup"), m.kinds(A));
            assertTrue(m.declines(A).get(1), m.declines(A).get(1).startsWith("Not answered in time: this lock refunds at block 644, 60 blocks after the tip 584")
                    && m.declines(A).get(1).endsWith("The earlier USDT counter-leg attempt (tx " + ATTEMPT + ") may still land; if it does, this swap goes on as normal."));
            assertEquals("nothing sent past the margin", 1, (int) m.attempts.get(h(A)));
            assertEquals("the give-up is told", 2, m.lockNotes().size());
        }
    }
}
