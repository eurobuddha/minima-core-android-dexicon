// VENDORED VERBATIM from apks/atomix 0.2.73 app/src/test/java/com/eurobuddha/atomix/swap/ReviewSplitOutputIdsTest.java by scripts/vendor-atomix.sh — do not edit here; re-vendor.
package com.eurobuddha.atomix.swap;

import static org.junit.Assert.*;

import java.util.Arrays;

import org.junit.Test;

/** Review of 0.2.73, finding 9: the app derives a split's output coin ids before posting it, to hold them. Checked
 *  against a real node's split and against the test's own independent derivation. */
public class ReviewSplitOutputIdsTest {
    @Test public void theAppsDerivationMatchesARealNode() {
        String in = "0x6EFEB2DBE01CAB3EB62FB57CAA993599440FFE82BCD027F07D439380B9D8355C";
        assertEquals(Arrays.asList("0x59DFFF1D0AA4488DB3E95DA2E4053B88897AAEC6FBB6D1463600A5C92191307D",
                "0x433196F8848C6361C4E921B97B679AD53B7D929F623156E0B2ECFEFCD970BF29"), MinimaHtlc.outputCoinIds(in, 2));
        for (int k = 0; k < 130; k++)   // past one byte of index (127 → 128 needs a sign byte)
            assertEquals(ReviewSweepHoldsTest.outputId(in, k), MinimaHtlc.outputCoinIds(in, k + 1).get(k));
    }
}
