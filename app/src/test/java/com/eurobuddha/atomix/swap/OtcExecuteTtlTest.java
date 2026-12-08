// VENDORED VERBATIM from apks/atomix 0.2.75 app/src/test/java/com/eurobuddha/atomix/swap/OtcExecuteTtlTest.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
package com.eurobuddha.atomix.swap;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** 0.2.73, forced change (f): the LP registers an OTC EXECUTE's hash as OTC (never dropped by the take notice's no-lock
 *  TTL, as the JS), not as a take notice. Real OtcController (OtcConsentTest's harness). */
@RunWith(RobolectricTestRunner.class) @Config(sdk=33,manifest=Config.NONE)
public class OtcExecuteTtlTest {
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
}
