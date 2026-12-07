// VENDORED VERBATIM from apks/atomix 0.2.73 app/src/test/java/com/eurobuddha/atomix/swap/ReviewOtcExecuteTest.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
package com.eurobuddha.atomix.swap;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import android.os.Handler;

import com.eurobuddha.atomix.eth.EthNet;
import com.eurobuddha.atomix.eth.EthRpc;
import com.eurobuddha.atomix.eth.EthWallet;
import com.eurobuddha.comms.NodeApi;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** The OTC item of the 0.2.73 review round: the LP registers an EXECUTE's hash as OTC (never dropped by the buy
 *  notice's no-lock TTL, as the JS 0.1.89), not as a take notice. Real OtcController (OtcConsentTest's harness). */
@RunWith(RobolectricTestRunner.class) @Config(sdk=33,manifest=Config.NONE)
public class ReviewOtcExecuteTest {
    final OtcConsentTest h = new OtcConsentTest();
    @Before public void setup() { h.setup(); }
    @After public void cleanup() { h.cleanup(); }

    @Test public void theControllerRegistersAnExecuteAsOtc() {
        OtcDb.Deal lp = h.create("execute", OtcDb.ST_AGREED);
        h.sql("UPDATE otc_deals SET role=?,whoseturn=? WHERE ref=?", OtcDb.ROLE_LP, OtcDb.TURN_PEER, lp.ref);
        lp = h.db.getDeal(lp.ref);
        h.receive(h.message(lp, OtcMessage.EXECUTE));
        verify(h.engine).addOtcHashlock("ab".repeat(32));
        verify(h.engine, never()).addIncomingHashlock(anyString());
        verify(h.engine, never()).addIncomingHashlock(anyString(), any());
    }

    /** OTC: an EXECUTE hash is never dropped, however long the instigator's lock takes (the JS keeps it too). */
    @Test public void anOtcExecuteHashOutlivesTheNoticeTtl() {
        SwapEngine engine = new SwapEngine(mock(NodeApi.class), mock(MinimaHtlc.class), mock(SwapDb.class), mock(EthWallet.class),
                mock(Handler.class), mock(SwapEngine.Notifier.class));
        try {
            engine.setNetwork(mock(EthRpc.class), EthNet.MAINNET);
            String otc = "0x" + "0c".repeat(32), take = "0x" + "7a".repeat(32);
            engine.addOtcHashlock(otc);
            engine.addIncomingHashlock(take);
            engine.ageIncomingForTest(otc, SwapEngine.NOTICE_NO_LOCK_TTL_MS + 1);
            engine.ageIncomingForTest(take, SwapEngine.NOTICE_NO_LOCK_TTL_MS + 1);
            long now = System.currentTimeMillis();
            assertFalse("the OTC hash stays", engine.noticeExpired(otc, now));
            assertTrue("a take notice still expires", engine.noticeExpired(take, now));
        } finally { engine.shutdown(); }
    }

    /** Re-review of 0.2.73 (OTC residue): an executing deal whose first leg has no swap row yet was expired after one
     *  hour, so its LP stopped answering a lock that could still be answered. It now waits out the leg's timelock. */
    @Test public void anExecutingDealWithNoSwapRowOutlivesAnHour() {
        OtcDb.Deal d = h.create("waiting leg", OtcDb.ST_EXECUTING);
        h.change(d, x -> x.hash = "ab".repeat(32));
        when(h.engine.swapStatus(anyString())).thenReturn(null);
        long updated = h.db.getDeal(d.ref).updated;
        h.controller.expireStale(updated + 60 * 60 * 1000 + 1);
        assertEquals("still executing after an hour", OtcDb.ST_EXECUTING, h.db.getDeal(d.ref).status);
        h.controller.expireStale(updated + OtcController.EXECUTE_NO_ROW_MS + 1);
        assertEquals("abandoned once the leg cannot be answered", OtcDb.ST_EXPIRED, h.db.getDeal(d.ref).status);
    }
}
