// VENDORED VERBATIM from apks/atomix 0.2.73 app/src/test/java/com/eurobuddha/atomix/swap/ReviewReasonTest.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
package com.eurobuddha.atomix.swap;

import static org.junit.Assert.*;

import org.junit.Test;

/** Review of 0.2.73, finding 12 (low, pre-existing): cleanReason cut a maker's reason at character 240, inside an
 *  identifier, and that cut value was stored, logged and shown (RULE 1). */
public class ReviewReasonTest {
    static final String TX = "0x" + "9F3C".repeat(16);   // a full 66-character transaction hash

    /** Finding 12, the reviewer's scenario: 200 characters of prose, then a full 66-character hash. */
    @Test public void aMakersReasonKeepsAnIdentifierAtTheCutWhole() {
        String prose = "The maker could not answer this part because its USDT is held by other swaps still in flight, "
                + "and its node reported the following transaction as the one holding them right now, see";
        while (prose.length() < 200) prose += " more";
        String reason = SwapEngine.cleanReason(prose + " " + TX + " and the rest of a long explanation that goes on and on.");
        assertTrue(reason, reason.contains(TX));
        assertTrue("still capped: 240, plus the rest of the word at the cut: " + reason.length(), reason.length() <= 240 + TX.length() + 2);
        assertTrue("what was left out is marked", reason.endsWith(" …"));
        assertEquals("a short reason is untouched", "Not enough USDT.", SwapEngine.cleanReason("Not enough USDT."));
    }

}
